package net.slavus.spaas.notify;

import io.quarkus.scheduler.Scheduled;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.slavus.spaas.attention.AttentionFeed;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.metrics.MonitoringConfig;
import net.slavus.spaas.metrics.MonitoringYaml;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Šalje promjene popisa pažnje ({@link AttentionFeed#all()}) e-poštom i webhookom, svakih 60 s:
 * <ul>
 *   <li>stavka ide u obavijest kad je {@code severity >= minSeverity} ili je njezin {@code kind} u {@code kinds};</li>
 *   <li><b>otvaranje:</b> nova stavka se šalje kad je viđena u dvije uzastopne procjene (barem {@value #CONFIRM_SECONDS}
 *       s razmaka); stavka koja nestane prije nego što ju je primio ijedan kanal se zaboravlja;</li>
 *   <li><b>eskalacija:</b> poslana stavka koja postane teža (warn → error) šalje se ponovno ({@code escalated});
 *       lakša težina ili druga poruka ne šalju ništa;</li>
 *   <li><b>podsjetnik:</b> svakih {@code repeatHours} dok je stavka tu;</li>
 *   <li><b>riješeno:</b> kad poslana stavka nestane i ne vrati se barem {@value #RESOLVE_AFTER_SECONDS} s (uz
 *       {@code resolved: true}); prvih {@link #WARMUP} nakon pokretanja kontrolera nestanak se ne broji, jer se
 *       izvori pažnje tek pune (nema lažnog „riješeno“ pa ponovnog otvaranja nakon restarta). Stavka koja je i dalje
 *       u popisu, ali više nije za obavijest (viši {@code minSeverity}, uklonjena vrsta), zaboravlja se bez poruke;</li>
 *   <li>neispravan {@code monitoring.yml}: obavijesti rade sa zadnjim ispravnim postavkama (u bazi), a
 *       {@code monitoring-invalid} ide u obavijest uvijek;</li>
 *   <li>stanje slanja je po kanalu ({@code notify_sent}): kanal koji je bio nedostupan ili na satnoj granici dobiva
 *       sve propušteno u prvoj sljedećoj poruci; sve promjene jedne procjene idu u jednu poruku po kanalu;</li>
 *   <li>najviše {@value #MAX_PER_HOUR} poruka na sat po kanalu;</li>
 *   <li>kanal koji prvi put radi (nema oznake u {@code notify_sent}) dobiva jednu zbirnu poruku s trenutnim stanjem;
 *       stanje je u bazi, pa restart kontrolera ne šalje ništa ponovno; uklonjeni kanal zaboravlja svoje stanje;</li>
 *   <li>neuspjelo slanje se ponavlja nakon 1, 5 i 15 min, zatim svakih 15 min uz pažnju klastera {@code notify-failed}
 *       (stanje kanala je u bazi, pa pažnja ostaje i nakon restarta); greška same procjene (npr. {@code notify.age}
 *       se ne može dešifrirati) također daje {@code notify-failed}.</li>
 * </ul>
 * Mrežni pozivi su izvan RepoLocka; tajne ne idu u log.
 */
@ApplicationScoped
public class Notifier {

    private static final Logger LOG = Logger.getLogger(Notifier.class);
    /** Dvije procjene u razmaku od 60 s (5 s tolerancije za raspored). */
    static final long CONFIRM_SECONDS = 55;
    /** Stavka mora nestati barem toliko prije „riješeno“ (titranje, i s više kanala). */
    static final long RESOLVE_AFTER_SECONDS = 300;
    /** Nakon pokretanja kontrolera nestanak stavki se ne broji (izvori pažnje se tek pune). */
    static final Duration WARMUP = Duration.ofMinutes(5);
    /** Vrsta koja ide u obavijest uvijek (neispravan monitoring.yml ide kroz zadnje ispravne postavke). */
    static final String MONITORING_INVALID = "monitoring-invalid";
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

    private final Supplier<List<AttentionItem>> items;
    private final Supplier<Settings> settings;
    private final Supplier<NotifySecrets.Values> secrets;
    private final Channels channels;
    private final NotifyState state;
    private final Clock clock;
    /** Pokretanje kontrolera (početak {@link #WARMUP}); testovi ga pomiču. */
    Instant startedAt;
    /** {@link #WARMUP}, odnosno {@code spaas.notify.warmup} (E2E ga skraćuje). */
    Duration warmup = WARMUP;
    /** {@link #RESOLVE_AFTER_SECONDS}, odnosno {@code spaas.notify.resolve-after}. */
    long resolveAfterSeconds = RESOLVE_AFTER_SECONDS;
    /** Procjena ne drži monitor objekta: probna poruka i {@link #settingsChanged} je ne čekaju. */
    private final ReentrantLock evaluating = new ReentrantLock();
    private final Map<String, Instant> lastTest = new ConcurrentHashMap<>();

    @Inject
    public Notifier(AttentionFeed feed, GitStore git, NotifySecrets secrets, NotifyState state, Vertx vertx,
            @ConfigProperty(name = "spaas.notify.allow-loopback", defaultValue = "false") boolean allowLoopback,
            @ConfigProperty(name = "spaas.notify.warmup", defaultValue = "5m") Duration warmup,
            @ConfigProperty(name = "spaas.notify.resolve-after", defaultValue = "300s") Duration resolveAfter) {
        this(feed::all, () -> settings(git), secrets::read, production(vertx, allowLoopback), state,
                Clock.systemUTC());
        this.warmup = warmup;
        this.resolveAfterSeconds = resolveAfter.toSeconds();
    }

    Notifier(Supplier<List<AttentionItem>> items, Supplier<Settings> settings, Supplier<NotifySecrets.Values> secrets,
            Channels channels, NotifyState state, Clock clock) {
        this.items = items;
        this.settings = settings;
        this.secrets = secrets;
        this.channels = channels;
        this.state = state;
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    /** Postavke iz HEAD-a; neispravan {@code monitoring.yml} daje grešku (obavijesti tada miruju). */
    public static Settings settings(GitStore git) {
        MonitoringYaml.Loaded l = MonitoringYaml.load(git.read(RepoPaths.monitoringYml()));
        ClusterConfig c = git.read(RepoPaths.clusterYml()).map(b -> RepoYaml.read(b, ClusterConfig.class))
                .orElse(null);
        return new Settings(l.config(), l.error(), c == null ? null : c.name(), c == null ? null : c.baseDomain(),
                c == null ? null : c.wgSubnet());
    }

    /**
     * Pravi kanali: Vert.x MailClient i HttpClient, provjera odredišta s DNS-om.
     *
     * @param allowLoopback samo testovi ({@code spaas.notify.allow-loopback})
     */
    public static Channels production(Vertx vertx, boolean allowLoopback) {
        return (s, v) -> {
            List<Channel> out = new ArrayList<>();
            MonitoringConfig.Notify n = s.config().notifications();
            if (n.email() != null) {
                out.add(new EmailChannel(n.email(), v.smtpPassword(), s.guiUrl(), n.allowHosts(), s.wgSubnet(),
                        EmailChannel.vertx(vertx), NotifyGuard.DNS, allowLoopback));
            }
            if (v.webhookUrl() != null) {
                out.add(new WebhookChannel(v.webhookUrl(), v.webhookSecret(),
                        n.webhook() == null ? "generic" : n.webhook().format(), s.cluster(), s.guiUrl(),
                        n.allowHosts(), s.wgSubnet(), vertx, NotifyGuard.DNS, allowLoopback));
            }
            return out;
        };
    }

    @Scheduled(every = "60s", delayed = "90s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        run();
    }

    /** Procjena s greškama Notifiera kao pažnjom {@code notify-failed} (umjesto da obavijesti tiho prestanu). */
    void run() {
        try {
            evaluate();
            state.internalRecovered();
        } catch (NotifySecrets.Unavailable e) {
            state.internalFailed(NotifyState.SECRETS, e.getMessage());
            LOG.warnf("Obavijesti: %s", e.getMessage());
        } catch (RuntimeException e) {
            // poruka iznimke se ne piše (može sadržavati odgovor primatelja)
            state.internalFailed(NotifyState.NOTIFIER, e.getClass().getSimpleName());
            LOG.warnf("Obavijesti: procjena nije uspjela (%s)", e.getClass().getSimpleName());
        }
    }

    /** Jedna procjena: viđeno stanje, zatim zbirna poruka i slanje po kanalu. */
    public void evaluate() {
        evaluating.lock();
        try {
            evaluateLocked();
        } finally {
            evaluating.unlock();
        }
    }

    private void evaluateLocked() {
        Instant now = clock.instant();
        long t = now.getEpochSecond();
        Settings s = settings.get();
        if (s.configError() != null) {
            // neispravan monitoring.yml: obavijesti rade dalje sa zadnjim ispravnim postavkama (iz baze, pa i nakon
            // restarta), a monitoring-invalid ide kroz njih; bez ijednih ispravnih postavki obavijesti miruju
            MonitoringConfig last = state.lastValidConfig();
            if (last == null) return;
            s = new Settings(last, null, s.cluster(), s.baseDomain(), s.wgSubnet());
        } else {
            state.rememberValidConfig(s.config());
        }
        List<Channel> chans = channels.of(s, secrets.get());
        state.retainChannels(chans.stream().map(Channel::name).toList());
        if (chans.isEmpty()) {
            return;
        }
        MonitoringConfig.Notify n = s.config().notifications();
        Map<String, AttentionItem> eligible = new LinkedHashMap<>();
        Set<String> present = new HashSet<>();
        for (AttentionItem i : items.get()) {
            present.add(i.key());
            if (eligible(n, i)) eligible.put(i.key(), i);
        }
        boolean warmingUp = now.isBefore(startedAt.plus(warmup));

        // 1. viđeno stanje: potvrđene stavke (u dvije procjene) i potvrđeno nestale
        Map<String, NotifyState.Row> rows = state.rows();
        Set<String> sentAnywhere = state.sentKeys();
        Set<String> confirmed = new HashSet<>();
        Map<String, NotifyState.Row> gone = new LinkedHashMap<>();
        for (AttentionItem i : eligible.values()) {
            NotifyState.Row r = rows.get(i.key());
            if (r == null) {
                state.upsert(row(i, t));
            } else {
                if (r.resolvedAt() != null || changed(r, i)) state.upsert(row(i, r.firstSeen()));
                if (t - r.firstSeen() >= CONFIRM_SECONDS) confirmed.add(i.key());
            }
        }
        for (NotifyState.Row r : rows.values()) {
            if (eligible.containsKey(r.key())) continue;
            if (present.contains(r.key())) {
                // stavka je još tu, ali više nije za obavijest (viši minSeverity, uklonjena vrsta): bez „riješeno“
                state.forget(r.key());
            } else if (!sentAnywhere.contains(r.key())) {
                state.delete(r.key()); // nestala prije nego što ju je primio ijedan kanal: nikad najavljena
            } else if (warmingUp) {
                // nakon pokretanja kontrolera izvori se tek pune (stanje primjene, certifikati, nedostupni nodeovi,
                // histereza pragova): nestanak se ne broji dok ne prođe WARMUP
                continue;
            } else if (r.resolvedAt() == null) {
                state.upsert(new NotifyState.Row(r.key(), r.kind(), r.subject(), r.severity(), r.message(),
                        r.firstSeen(), t));
            } else if (t - r.resolvedAt() >= resolveAfterSeconds) {
                gone.put(r.key(), r);
            }
        }

        // 2. po kanalu: što taj kanal još nije primio
        for (Channel c : chans) {
            Map<String, NotifyState.Sent> sent = state.sent(c.name());
            boolean snapshot = !sent.containsKey(NotifyState.SNAPSHOT_MARKER);
            if (snapshot) state.markSent(c.name(), NotifyState.SNAPSHOT_MARKER, null, t);
            List<AttentionItem> due = new ArrayList<>();
            Map<String, String> events = new LinkedHashMap<>();
            for (AttentionItem i : eligible.values()) {
                NotifyState.Sent x = sent.get(i.key());
                if (x == null) {
                    if (snapshot || confirmed.contains(i.key())) due(due, events, i, Message.OPEN);
                } else if (rank(i.severity()) > rank(x.severity())) {
                    due(due, events, i, Message.ESCALATED);
                } else if (n.repeatHours() > 0 && t - x.lastSent() >= n.repeatHours() * 3600L) {
                    due(due, events, i, Message.REMINDER);
                }
            }
            for (Map.Entry<String, NotifyState.Sent> e : sent.entrySet()) {
                String key = e.getKey();
                if (NotifyState.SNAPSHOT_MARKER.equals(key) || eligible.containsKey(key)) continue;
                NotifyState.Row r = gone.get(key);
                if (r == null && rows.containsKey(key)) continue; // nestala, čeka potvrdu
                if (r != null && n.resolved()) {
                    due(due, events, item(r), Message.RESOLVED);
                } else {
                    state.unmarkSent(c.name(), key);
                }
            }
            if (due.isEmpty() || !deliver(c, new Message(s.cluster(), Message.strongest(List.copyOf(
                    events.values())), due, now, events), now)) {
                continue;
            }
            for (AttentionItem i : due) {
                String ev = events.get(i.key());
                if (Message.RESOLVED.equals(ev)) {
                    state.unmarkSent(c.name(), i.key());
                } else {
                    // eskalacija pamti najtežu poslanu težinu (titranje warn/error ne šalje ponovno); podsjetnik
                    // i otvaranje pamte trenutnu
                    NotifyState.Sent x = sent.get(i.key());
                    String sev = Message.REMINDER.equals(ev) || x == null || rank(i.severity()) > rank(x.severity())
                            ? i.severity() : x.severity();
                    state.markSent(c.name(), i.key(), sev, t);
                }
            }
        }

        // 3. potvrđeno nestale stavke koje više nijedan kanal ne čeka
        if (!gone.isEmpty()) {
            Set<String> still = state.sentKeys();
            for (String key : gone.keySet()) {
                if (!still.contains(key)) state.delete(key);
            }
        }
    }

    /** Šalje poruku kanalu ako nije u odgodi ni na satnoj granici; true kad je primljena. */
    private boolean deliver(Channel c, Message m, Instant now) {
        long t = now.getEpochSecond();
        NotifyState.ChannelFailure f = state.channel(c.name());
        if (f != null && t < f.nextAt()) return false;
        if (state.sentSince(c.name(), t - 3600) >= MAX_PER_HOUR) return false;
        String error = send(c, m);
        state.log(t, c.name(), m.event(), m.items().size(), error == null, error);
        if (error == null) {
            if (f != null) state.channelOk(c.name());
            return true;
        }
        int failures = f == null ? 1 : f.failures() + 1;
        Duration wait = RETRY.get(Math.min(failures, RETRY.size()) - 1);
        state.channelFailed(c.name(), new NotifyState.ChannelFailure(failures, t + wait.toSeconds(), error));
        LOG.warnf("Obavijest kanalom %s nije poslana (%s); ponovno za %d min", c.name(), error, wait.toMinutes());
        return false;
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
     * Probna poruka ({@code event: test}) kanalu, izvan redovnog stanja; najviše jedna u {@link #TEST_INTERVAL} po
     * kanalu (nepostavljen kanal ne troši tu granicu).
     *
     * @return null kad kanal nije postavljen
     * @throws TestThrottled prečesto
     */
    public TestResult test(String channel) {
        Settings s = settings.get();
        Channel c = channels.of(s, secrets.get()).stream().filter(x -> x.name().equals(channel)).findFirst()
                .orElse(null);
        if (c == null) return null;
        Instant now = clock.instant();
        synchronized (lastTest) {
            Instant last = lastTest.get(channel);
            if (last != null && now.isBefore(last.plus(TEST_INTERVAL))) {
                throw new TestThrottled(Duration.between(now, last.plus(TEST_INTERVAL)));
            }
            lastTest.put(channel, now);
        }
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

    /**
     * Postavke kanala su promijenjene (odredište, tajna, allowHosts): ti kanali kreću bez odgode, a njihove stare
     * greške se zaboravljaju; ostali kanali zadržavaju odgodu (ne čeka procjenu koja upravo šalje).
     */
    public void settingsChanged(java.util.Collection<String> changedChannels) {
        state.resetChannels(changedChannels);
        state.internalRecovered();
    }

    static boolean eligible(MonitoringConfig.Notify n, AttentionItem i) {
        if (MONITORING_INVALID.equals(i.kind()) || n.kinds().contains(i.kind())) return true;
        return switch (n.minSeverity()) {
            case "warn" -> "warn".equals(i.severity()) || "error".equals(i.severity());
            case "error" -> "error".equals(i.severity());
            default -> false;
        };
    }

    /** info 0, warn 1, error 2 (nepoznato kao info). */
    static int rank(String severity) {
        if (severity == null) return 0;
        return switch (severity) {
            case "error" -> 2;
            case "warn" -> 1;
            default -> 0;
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

    private static NotifyState.Row row(AttentionItem i, long firstSeen) {
        return new NotifyState.Row(i.key(), i.kind(), i.subject(), i.severity(), i.message(), firstSeen, null);
    }

    /** Riješena stavka iz zapisanog stanja (u popisu je više nema). */
    private static AttentionItem item(NotifyState.Row r) {
        int colon = r.key().indexOf(':');
        String source = colon > 0 ? r.key().substring(0, colon) : null;
        return new AttentionItem(r.key(), source, r.kind(), r.severity(), r.subject(), null, null, null, r.message(),
                Instant.ofEpochSecond(r.firstSeen()));
    }
}
