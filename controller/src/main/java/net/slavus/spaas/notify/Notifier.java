package net.slavus.spaas.notify;

import io.quarkus.scheduler.Scheduled;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.slavus.spaas.attention.AttentionFeed;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.metrics.MonitoringConfig;
import net.slavus.spaas.metrics.MonitoringYaml;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import org.jboss.logging.Logger;

/**
 * Šalje promjene popisa pažnje ({@link AttentionFeed#all()}) e-poštom i webhookom, svakih 60 s:
 * <ul>
 *   <li>stavka ide u obavijest kad je {@code severity >= minSeverity} ili je njezin {@code kind} u {@code kinds};</li>
 *   <li><b>otvaranje:</b> nova stavka se šalje kad je viđena u dvije uzastopne procjene (barem {@value #CONFIRM_SECONDS}
 *       s razmaka, uz toleranciju rasporeda); stavka koja nestane prije toga se ne šalje (prag ima i vlastitu
 *       histerezu i trajanje);</li>
 *   <li><b>podsjetnik:</b> svakih {@code repeatHours} dok je stavka tu;</li>
 *   <li><b>riješeno:</b> kad poslana stavka nestane i ne vrati se u sljedećoj procjeni (uz {@code resolved: true});
 *       ako se vrati prije toga, ništa se ne šalje;</li>
 *   <li>sve promjene jedne procjene idu u jednu poruku po kanalu;</li>
 *   <li>najviše {@value #MAX_PER_HOUR} poruka na sat po kanalu: dok je kanal na granici, promjene se ne označavaju kao
 *       poslane i idu zajedno u prvu sljedeću poruku;</li>
 *   <li>prvo uključivanje (prazan {@code notify_state}) šalje jednu zbirnu poruku s trenutnim stanjem; stanje je u
 *       bazi, pa restart kontrolera ne šalje ništa ponovno; kad nijedan kanal nije postavljen, stanje se briše;</li>
 *   <li>neuspjelo slanje se ponavlja nakon 1, 5 i 15 min, zatim svakih 15 min uz pažnju klastera {@code notify-failed}.
 *       Stanje stavki se označava kao poslano tek kad ih je primio barem jedan kanal (kanal koji je u međuvremenu bio
 *       nedostupan propušta ono što je drugi kanal već isporučio).</li>
 * </ul>
 * Mrežni pozivi su izvan RepoLocka; tajne ne idu u log.
 */
@ApplicationScoped
public class Notifier {

    private static final Logger LOG = Logger.getLogger(Notifier.class);
    /** Dvije procjene u razmaku od 60 s (5 s tolerancije za raspored). */
    static final long CONFIRM_SECONDS = 55;
    static final int MAX_PER_HOUR = 20;
    static final List<Duration> RETRY = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15));
    static final Duration TEST_INTERVAL = Duration.ofSeconds(10);

    /** Kanal obavijesti (e-pošta, webhook). */
    public interface Channel {
        String name();

        void send(Message m) throws SendFailed;
    }

    /** Slanje nije uspjelo; {@code reason} je klasa greške ili status (nikad URL, tijelo odgovora ni tajna). */
    public static final class SendFailed extends Exception {
        private final String reason;

        public SendFailed(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }

        /** Samo ime klase (poruka iznimke može sadržavati adresu ili odgovor poslužitelja). */
        public static String className(Throwable t) {
            return t == null ? "nepoznata greška" : t.getClass().getSimpleName();
        }
    }

    /** Postavke jedne procjene: {@code monitoring.yml} i klaster (ime, domena za poveznicu na GUI, wg mreža). */
    public record Settings(MonitoringConfig config, String configError, String cluster, String baseDomain,
            String wgSubnet) {

        /** Poveznica na GUI ili null kad domena nije poznata. */
        public String guiUrl() {
            return baseDomain == null || baseDomain.isBlank() ? null : "https://spaas." + baseDomain + "/";
        }
    }

    /** Postavljeni kanali (e-pošta kad je u {@code monitoring.yml}, webhook kad je URL u {@code notify.age}). */
    @FunctionalInterface
    public interface Channels {
        List<Channel> of(Settings settings, NotifySecrets.Values secrets);
    }

    public record TestResult(boolean ok, String error) {}

    private record Backoff(int failures, Instant next) {}

    private final Supplier<List<AttentionItem>> items;
    private final Supplier<Settings> settings;
    private final Supplier<NotifySecrets.Values> secrets;
    private final Channels channels;
    private final NotifyState state;
    private final Clock clock;
    private final Map<String, Backoff> backoff = new HashMap<>();
    private Instant lastTest;

    @Inject
    public Notifier(AttentionFeed feed, GitStore git, NotifySecrets secrets, NotifyState state, Vertx vertx) {
        this(feed::all, () -> settings(git), secrets::read, production(vertx), state, Clock.systemUTC());
    }

    Notifier(Supplier<List<AttentionItem>> items, Supplier<Settings> settings, Supplier<NotifySecrets.Values> secrets,
            Channels channels, NotifyState state, Clock clock) {
        this.items = items;
        this.settings = settings;
        this.secrets = secrets;
        this.channels = channels;
        this.state = state;
        this.clock = clock;
    }

    /** Postavke iz HEAD-a; neispravan {@code monitoring.yml} daje grešku (obavijesti tada miruju). */
    public static Settings settings(GitStore git) {
        MonitoringYaml.Loaded l = MonitoringYaml.load(git.read(RepoPaths.monitoringYml()));
        ClusterConfig c = git.read(RepoPaths.clusterYml()).map(b -> RepoYaml.read(b, ClusterConfig.class))
                .orElse(null);
        return new Settings(l.config(), l.error(), c == null ? null : c.name(), c == null ? null : c.baseDomain(),
                c == null ? null : c.wgSubnet());
    }

    /** Pravi kanali: Vert.x MailClient i HttpClient, provjera odredišta s DNS-om. */
    public static Channels production(Vertx vertx) {
        return (s, v) -> {
            List<Channel> out = new ArrayList<>();
            MonitoringConfig.Notify n = s.config().notifications();
            if (n.email() != null) {
                out.add(new EmailChannel(n.email(), v.smtpPassword(), s.guiUrl(), n.allowHosts(), s.wgSubnet(),
                        EmailChannel.vertx(vertx), NotifyGuard.DNS));
            }
            if (v.webhookUrl() != null) {
                out.add(new WebhookChannel(v.webhookUrl(), v.webhookSecret(),
                        n.webhook() == null ? "generic" : n.webhook().format(), s.cluster(), s.guiUrl(),
                        n.allowHosts(), s.wgSubnet(), vertx, NotifyGuard.DNS));
            }
            return out;
        };
    }

    @Scheduled(every = "60s", delayed = "90s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        try {
            evaluate();
        } catch (NotifySecrets.Unavailable e) {
            LOG.warnf("Obavijesti: %s", e.getMessage());
        } catch (RuntimeException e) {
            // poruka iznimke se ne piše (može sadržavati odgovor primatelja)
            LOG.warnf("Obavijesti: procjena nije uspjela (%s)", e.getClass().getSimpleName());
        }
    }

    /** Jedna procjena: stanje stavki, zbirna poruka i slanje. */
    public synchronized void evaluate() {
        Instant now = clock.instant();
        long t = now.getEpochSecond();
        Settings s = settings.get();
        if (s.configError() != null) {
            return; // neispravan monitoring.yml: pažnja monitoring-invalid; stanje obavijesti se ne dira
        }
        List<Channel> chans = channels.of(s, secrets.get());
        if (chans.isEmpty()) {
            state.clear();
            backoff.clear();
            return;
        }
        MonitoringConfig.Notify n = s.config().notifications();
        Map<String, AttentionItem> eligible = new LinkedHashMap<>();
        for (AttentionItem i : items.get()) {
            if (eligible(n, i)) eligible.put(i.key(), i);
        }
        Map<String, NotifyState.Row> rows = state.rows();
        boolean snapshot = rows.isEmpty();
        if (snapshot) state.markSnapshot(t);

        List<AttentionItem> due = new ArrayList<>();
        Map<String, String> events = new LinkedHashMap<>();
        for (AttentionItem i : eligible.values()) {
            NotifyState.Row r = rows.get(i.key());
            if (r == null) {
                state.upsert(row(i, t, null, null));
                if (snapshot) due(due, events, i, Message.OPEN);
            } else if (r.lastSent() == null) {
                state.upsert(row(i, r.firstSeen(), null, null));
                if (t - r.firstSeen() >= CONFIRM_SECONDS) due(due, events, i, Message.OPEN);
            } else {
                if (r.resolvedAt() != null || changed(r, i)) state.upsert(row(i, r.firstSeen(), r.lastSent(), null));
                if (n.repeatHours() > 0 && t - r.lastSent() >= n.repeatHours() * 3600L) {
                    due(due, events, i, Message.REMINDER);
                }
            }
        }
        for (NotifyState.Row r : rows.values()) {
            if (NotifyState.SNAPSHOT_MARKER.equals(r.key()) || eligible.containsKey(r.key())) continue;
            if (r.lastSent() == null) {
                state.delete(r.key()); // nestala prije potvrde: nikad najavljena
            } else if (r.resolvedAt() == null) {
                state.upsert(new NotifyState.Row(r.key(), r.kind(), r.subject(), r.severity(), r.message(),
                        r.firstSeen(), r.lastSent(), t));
            } else if (t - r.resolvedAt() >= CONFIRM_SECONDS) {
                if (n.resolved()) due(due, events, item(r), Message.RESOLVED);
                else state.delete(r.key());
            }
        }
        if (due.isEmpty()) return;

        Message m = new Message(s.cluster(), Message.strongest(List.copyOf(events.values())), due, now, events);
        if (!deliver(chans, m, now)) return;
        for (AttentionItem i : due) {
            if (Message.RESOLVED.equals(events.get(i.key()))) {
                state.delete(i.key());
            } else {
                NotifyState.Row r = rows.get(i.key());
                state.upsert(row(i, r == null ? t : r.firstSeen(), t, null));
            }
        }
    }

    /** Šalje poruku svim kanalima koji nisu u odgodi ni na satnoj granici; true kad ju je primio barem jedan. */
    private boolean deliver(List<Channel> chans, Message m, Instant now) {
        long t = now.getEpochSecond();
        boolean delivered = false;
        for (Channel c : chans) {
            Backoff b = backoff.get(c.name());
            if (b != null && now.isBefore(b.next())) continue;
            if (state.sentSince(c.name(), t - 3600) >= MAX_PER_HOUR) continue;
            String error = send(c, m);
            state.log(t, c.name(), m.event(), m.items().size(), error == null, error);
            if (error == null) {
                backoff.remove(c.name());
                state.recovered(c.name());
                delivered = true;
                continue;
            }
            int failures = b == null ? 1 : b.failures() + 1;
            Duration wait = RETRY.get(Math.min(failures, RETRY.size()) - 1);
            backoff.put(c.name(), new Backoff(failures, now.plus(wait)));
            if (failures > RETRY.size()) state.failed(c.name(), error);
            LOG.warnf("Obavijest kanalom %s nije poslana (%s); ponovno za %d min", c.name(), error, wait.toMinutes());
        }
        return delivered;
    }

    /** null kad je poslano, inače razlog bez tajni. */
    private static String send(Channel c, Message m) {
        try {
            c.send(m);
            return null;
        } catch (SendFailed e) {
            return e.reason();
        } catch (RuntimeException e) {
            return SendFailed.className(e);
        }
    }

    /**
     * Probna poruka ({@code event: test}) kanalu, izvan redovnog stanja; najviše jedna u {@link #TEST_INTERVAL}.
     *
     * @return null kad kanal nije postavljen
     * @throws TestThrottled prečesto
     */
    public TestResult test(String channel) {
        Instant now = clock.instant();
        synchronized (this) {
            if (lastTest != null && now.isBefore(lastTest.plus(TEST_INTERVAL))) {
                throw new TestThrottled(Duration.between(now, lastTest.plus(TEST_INTERVAL)));
            }
            lastTest = now;
        }
        Settings s = settings.get();
        Channel c = channels.of(s, secrets.get()).stream().filter(x -> x.name().equals(channel)).findFirst()
                .orElse(null);
        if (c == null) return null;
        String error = send(c, new Message(s.cluster(), Message.TEST, List.of(), now));
        state.log(now.getEpochSecond(), c.name(), Message.TEST, 0, error == null, error);
        return new TestResult(error == null, error);
    }

    /** Probna obavijest prečesto; {@code retryAfter} do sljedeće dopuštene. */
    public static final class TestThrottled extends RuntimeException {
        private final Duration retryAfter;

        TestThrottled(Duration retryAfter) {
            super("probna obavijest prečesto", null, false, false);
            this.retryAfter = retryAfter;
        }

        public Duration retryAfter() {
            return retryAfter;
        }
    }

    /** Postavke su promijenjene: kanali kreću bez odgode, a stare greške kanala se zaboravljaju. */
    public synchronized void settingsChanged() {
        backoff.clear();
        state.clearFailures();
    }

    static boolean eligible(MonitoringConfig.Notify n, AttentionItem i) {
        if (n.kinds().contains(i.kind())) return true;
        return switch (n.minSeverity()) {
            case "warn" -> "warn".equals(i.severity()) || "error".equals(i.severity());
            case "error" -> "error".equals(i.severity());
            default -> false;
        };
    }

    private static void due(List<AttentionItem> due, Map<String, String> events, AttentionItem i, String event) {
        due.add(i);
        events.put(i.key(), event);
    }

    private static boolean changed(NotifyState.Row r, AttentionItem i) {
        return !java.util.Objects.equals(r.severity(), i.severity()) || !java.util.Objects.equals(r.message(),
                i.message());
    }

    private static NotifyState.Row row(AttentionItem i, long firstSeen, Long lastSent, Long resolvedAt) {
        return new NotifyState.Row(i.key(), i.kind(), i.subject(), i.severity(), i.message(), firstSeen, lastSent,
                resolvedAt);
    }

    /** Riješena stavka iz zapisanog stanja (u popisu je više nema). */
    private static AttentionItem item(NotifyState.Row r) {
        int colon = r.key().indexOf(':');
        String source = colon > 0 ? r.key().substring(0, colon) : null;
        return new AttentionItem(r.key(), source, r.kind(), r.severity(), r.subject(), null, null, null, r.message(),
                Instant.ofEpochSecond(r.firstSeen()));
    }
}
