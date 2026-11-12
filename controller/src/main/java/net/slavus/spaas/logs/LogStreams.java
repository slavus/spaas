package net.slavus.spaas.logs;

import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.subscription.BackPressureStrategy;
import io.smallrye.mutiny.subscription.MultiEmitter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.BufferedReader;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeExecutor.LineStream;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Praćenje logova servisa uživo: {@code docker compose logs -f} na nodeu servisa, redak po redak u {@link Multi}
 * (SSE). Čita se u virtualnoj niti; reci čekaju preglednik u maloj ograničenoj redici ({@value #MAX_QUEUE} redaka,
 * {@value #MAX_QUEUE_CHARS} znakova), a redak preko nje ili preko {@value #RATE} redaka u sekundi se preskače i broji,
 * pa ide jedan {@code gap}. Prava se ponovno provjeravaju ({@link StreamAuth}) svakih {@code spaas.logs.recheck}; bez
 * njih ide {@code end forbidden} (reci koji još čekaju se odbacuju). Kraj toka (bilo koji, i otkazivanje kad
 * preglednik zatvori vezu) zatvara SSH tok, što gasi udaljeni proces, i izvršitelja. Tok ne zauzima NodeOps i ne drži
 * RepoLock.
 */
@ApplicationScoped
public class LogStreams {

    private static final Logger LOG = Logger.getLogger(LogStreams.class);

    public static final String AUDIT_ACTION = "praćenje logova";
    public static final String LIMIT_CODE = "LOG_STREAMS_LIMIT";
    public static final int DEFAULT_TAIL = 100;
    static final int MAX_TAIL = 1000;
    /** Najdulji redak (znakova); dulji se reže. */
    static final int MAX_LINE = 8192;
    /** Najviše redaka u sekundi po toku. */
    static final int RATE = 200;
    static final int MAX_FILTER = 200;
    /** Reci koji čekaju preglednik: najviše toliko redaka i znakova po toku. */
    static final int MAX_QUEUE = 500;
    static final int MAX_QUEUE_CHARS = 256 * 1024;
    /** Nakon kraja toka preostali reci i {@code end} smiju čekati preglednik najdulje ovoliko. */
    static final Duration DRAIN_GRACE = Duration.ofSeconds(10);
    /** Rezervacija koju nitko nije pretplatio (npr. veza je pukla prije početka) oslobađa se nakon ovoga. */
    Duration unstartedTtl = Duration.ofMinutes(1);
    private static final Pattern CONTAINER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern TS = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:\\d{2}))(?: |$)");
    private static final long SECOND = 1_000_000_000L;

    /** Granice i intervali (iz {@code spaas.logs.*}). */
    public record Settings(Duration recheck, Duration maxDuration, Duration ping, int maxStreams, int maxPerUser) {}

    /**
     * Zahtjev za tok: {@code token} je sesija (za ponovnu provjeru), {@code principal} prijavljeni korisnik (granica
     * po korisniku i audit), {@code container} compose servis ili null za sve, {@code filter} tekst (bez razlike
     * velikih i malih slova) ili null.
     */
    public record Request(String token, Principal principal, String service, String container, int tail,
            String filter, String ip) {}

    @Inject
    GitStore git;

    @Inject
    NodeExecutors executors;

    @Inject
    StreamAuth auth;

    @Inject
    Audit audit;

    @ConfigProperty(name = "spaas.logs.recheck", defaultValue = "10s")
    Duration recheck;

    @ConfigProperty(name = "spaas.logs.max-duration", defaultValue = "30m")
    Duration maxDuration;

    @ConfigProperty(name = "spaas.logs.ping", defaultValue = "15s")
    Duration ping;

    @ConfigProperty(name = "spaas.logs.max-streams", defaultValue = "10")
    int maxStreams;

    @ConfigProperty(name = "spaas.logs.max-streams-per-user", defaultValue = "3")
    int maxPerUser;

    private volatile Settings settings;
    private final Set<Stream> open = ConcurrentHashMap.newKeySet();

    public LogStreams() {}

    /** Izvan CDI-ja (testovi). */
    LogStreams(GitStore git, NodeExecutors executors, StreamAuth auth, Audit audit, Settings settings) {
        this.git = git;
        this.executors = executors;
        this.auth = auth;
        this.audit = audit;
        this.settings = settings;
    }

    private Settings settings() {
        Settings s = settings;
        if (s == null) {
            s = new Settings(recheck, maxDuration, ping, maxStreams, maxPerUser);
            settings = s;
        }
        return s;
    }

    /** Broj otvorenih (i rezerviranih) tokova. */
    public int openCount() {
        return open.size();
    }

    /**
     * Provjerava zahtjev, rezervira mjesto i bilježi audit; SSH se otvara tek pri pretplati.
     *
     * @throws ServiceNotFoundException servis ne postoji
     * @throws WebApplicationException 400 neispravan {@code tail} ili filter, 404 kontejner nije u composeu servisa,
     *     429 {@value #LIMIT_CODE}
     */
    public Multi<LogEvent> open(Request r) {
        if (r.tail() < 0 || r.tail() > MAX_TAIL) {
            throw error(400, "BAD_REQUEST", "tail mora biti od 0 do " + MAX_TAIL);
        }
        if (r.filter() != null && r.filter().length() > MAX_FILTER) {
            throw error(400, "BAD_REQUEST", "Filter je dulji od " + MAX_FILTER + " znakova");
        }
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(r.service());
        if (spec == null) {
            throw new ServiceNotFoundException(r.service());
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + spec.node());
        }
        String container = r.container() == null || r.container().isBlank() ? null : r.container();
        if (container != null && !(CONTAINER.matcher(container).matches()
                && containers(state.compose(r.service())).contains(container))) {
            throw error(404, "CONTAINER_NOT_FOUND", "Servis " + r.service() + " nema takav kontejner");
        }
        Settings s = settings();
        String cmd = command(ComposeCmd.forService(node.basePath(), spec), r.tail(), container,
                s.maxDuration().toSeconds() + 30);
        String filter = r.filter() == null || r.filter().isEmpty() ? null : r.filter().toLowerCase(Locale.ROOT);
        Stream stream = reserve(r, spec.node(), cmd, filter);
        Principal p = r.principal();
        try {
            audit.record(p.username(), AUDIT_ACTION, r.service(),
                    (container == null ? "svi kontejneri" : "kontejner " + container)
                            + (p.viewAs() != null ? ", kao " + p.viewAs() : ""), r.ip());
        } catch (RuntimeException e) {
            // bez zapisa u auditu nema toka; mjesto se odmah oslobađa
            open.remove(stream);
            throw e;
        }
        return Multi.createFrom().<LogEvent>emitter(stream::start, BackPressureStrategy.DROP);
    }

    /**
     * {@code exec timeout -k 10 <s> <compose> logs -f --no-color --timestamps --tail <n> [<kontejner>]}:
     * {@code timeout} gasi udaljeni proces i kad kanal ne bi bio uredno zatvoren (malo nakon najduljeg trajanja toka,
     * da kontroler prvi pošalje {@code end timeout}), a {@code -k} ga ubija ako TERM ne pomogne.
     */
    static String command(String composePrefix, int tail, String container, long timeoutSeconds) {
        return "exec timeout -k 10 " + timeoutSeconds + " " + composePrefix + " logs -f --no-color --timestamps --tail "
                + tail + (container == null ? "" : " " + ComposeCmd.quote(container));
    }

    private static List<String> containers(byte[] compose) {
        if (compose == null) {
            return List.of();
        }
        try {
            return ComposeFile.parse(compose).containers();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private synchronized Stream reserve(Request r, String node, String cmd, String filter) {
        long now = System.nanoTime();
        open.removeIf(x -> !x.started && now - x.created > unstartedTtl.toNanos());
        Settings s = settings();
        String user = r.principal().username();
        if (open.size() >= s.maxStreams()) {
            throw error(429, LIMIT_CODE, "Otvoreno je previše tokova logova (najviše " + s.maxStreams()
                    + "). Pokušaj kasnije.");
        }
        if (open.stream().filter(x -> x.user.equals(user)).count() >= s.maxPerUser()) {
            throw error(429, LIMIT_CODE, "Imaš otvoreno previše tokova logova (najviše " + s.maxPerUser()
                    + "). Zatvori neki pa pokušaj ponovno.");
        }
        Stream stream = new Stream(user, r.token(), r.service(), r.principal().viewAs(), node, cmd, filter, now);
        open.add(stream);
        return stream;
    }

    private static WebApplicationException error(int status, String code, String message) {
        return new WebApplicationException(message, Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", message, "code", code)).build());
    }

    /** Redak iz {@code docker compose logs --timestamps}: {@code <kontejner> | <ts> <tekst>}. */
    static LogEvent parse(String line) {
        String c = "";
        String rest = line;
        int bar = line.indexOf(" | ");
        if (bar > 0) {
            String name = line.substring(0, bar).strip();
            if (CONTAINER.matcher(name).matches()) {
                c = name;
                rest = line.substring(bar + 3);
            }
        }
        String ts = "";
        Matcher m = TS.matcher(rest);
        if (m.lookingAt()) {
            ts = m.group(1);
            rest = rest.substring(m.end());
        }
        return LogEvent.line(c, ts, rest);
    }

    /**
     * Sljedeći redak, najviše {@value #MAX_LINE} znakova (ostatak retka se čita i odbacuje, a skraćeni redak završava
     * s „…“); null na kraju toka.
     */
    static String readLine(BufferedReader r, StringBuilder sb) throws IOException {
        sb.setLength(0);
        boolean truncated = false;
        int ch;
        while ((ch = r.read()) >= 0) {
            if (ch == '\n') {
                break;
            }
            if (sb.length() < MAX_LINE) {
                sb.append((char) ch);
            } else {
                truncated = true;
            }
        }
        if (ch < 0 && sb.isEmpty() && !truncated) {
            return null;
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\r') {
            sb.setLength(len - 1);
        }
        return truncated ? sb.append('…').toString() : sb.toString();
    }

    private static int size(LogEvent e) {
        return e.text() == null ? 16 : e.text().length() + 64;
    }

    /**
     * Jedan tok: nit čitanja (SSH) i nit nadzora (ping, provjera prava, najdulje trajanje, rok za pražnjenje redice).
     * Stanje je pod {@link #lock}: {@code ending} znači da se ništa novo ne prima (SSH je zatvoren), a
     * {@code terminated} da je {@link Multi} završen ili otkazan.
     */
    final class Stream {
        final String user;
        final String token;
        final String service;
        final String viewAs;
        final String node;
        final String cmd;
        final String filter;
        final long created;
        volatile boolean started;

        private final Object lock = new Object();
        private final AtomicBoolean released = new AtomicBoolean();
        private final ArrayDeque<LogEvent> queue = new ArrayDeque<>();
        private long queuedChars;
        private MultiEmitter<? super LogEvent> em;
        private boolean ending;
        private boolean terminated;
        private long forceAt;
        private long dropped;
        private long windowStart;
        private int windowCount;
        private NodeExecutor executor;
        private LineStream lines;
        private Thread watchdog;

        Stream(String user, String token, String service, String viewAs, String node, String cmd, String filter,
                long created) {
            this.user = user;
            this.token = token;
            this.service = service;
            this.viewAs = viewAs;
            this.node = node;
            this.cmd = cmd;
            this.filter = filter;
            this.created = created;
        }

        void start(MultiEmitter<? super LogEvent> emitter) {
            boolean evicted;
            synchronized (LogStreams.this) {
                // isto zaključavanje kao reserve(): rezervacija se ne može izbaciti između provjere i početka
                synchronized (lock) {
                    if (started) {
                        // isti Multi pretplaćen drugi put: tok je jedan
                        emitter.complete();
                        return;
                    }
                    started = true;
                    evicted = !open.contains(this);
                    em = emitter;
                    windowStart = System.nanoTime();
                }
            }
            if (evicted) {
                // rezervacija je istekla i oslobođena: tok bi bio izvan granica
                if (emitter.requested() > 0) {
                    emitter.emit(LogEvent.end(LogEvent.LIMIT));
                }
                emitter.complete();
                return;
            }
            emitter.onTermination(this::terminated);
            emitter.onRequest(n -> {
                synchronized (lock) {
                    drainLocked();
                }
            });
            Thread w = Thread.ofVirtual().name("logovi-nadzor-" + service).unstarted(this::watch);
            synchronized (lock) {
                watchdog = w;
            }
            w.start();
            Thread.ofVirtual().name("logovi-" + service).start(this::read);
        }

        private void read() {
            NodeExecutor ex;
            try {
                ex = executors.forNode(node);
            } catch (RuntimeException e) {
                LOG.debugf(e, "Tok logova %s: node %s nije dostupan", service, node);
                finish(LogEvent.NODE_UNAVAILABLE);
                return;
            }
            synchronized (lock) {
                if (ending) {
                    closeQuietly(ex);
                    return;
                }
                executor = ex;
            }
            LineStream ls;
            try {
                ls = ex.stream(cmd);
            } catch (RuntimeException e) {
                LOG.debugf(e, "Tok logova %s: naredba na nodeu %s nije pokrenuta", service, node);
                finish(LogEvent.NODE_UNAVAILABLE);
                return;
            }
            synchronized (lock) {
                if (ending) {
                    closeQuietly(ls);
                    return;
                }
                lines = ls;
            }
            StringBuilder sb = new StringBuilder();
            try {
                BufferedReader r = ls.reader();
                String line;
                while ((line = readLine(r, sb)) != null) {
                    if (filter == null || line.toLowerCase(Locale.ROOT).contains(filter)) {
                        if (!offer(parse(line))) {
                            return;
                        }
                    }
                }
                // EOF: naredba je završila, ili je veza s nodeom pukla (bez izlaznog koda)
                finish(ls.exitedNormally() ? LogEvent.EXITED : LogEvent.NODE_UNAVAILABLE);
            } catch (IOException | RuntimeException e) {
                // i tok zatvoren nakon kraja ili otkazivanja: finish je tada bez učinka
                finish(LogEvent.NODE_UNAVAILABLE);
            }
        }

        private void watch() {
            Settings s = settings();
            long start = System.nanoTime();
            long deadline = start + s.maxDuration().toNanos();
            long nextCheck = start + s.recheck().toNanos();
            long nextPing = start + s.ping().toNanos();
            try {
                while (true) {
                    long now = System.nanoTime();
                    long wake;
                    synchronized (lock) {
                        if (terminated) {
                            return;
                        }
                        if (ending) {
                            if (now - forceAt >= 0) {
                                // preglednik ne prima: kraj bez preostalih redaka
                                terminateLocked();
                                return;
                            }
                            wake = forceAt;
                        } else {
                            wake = Math.min(Math.min(deadline, nextCheck), Math.min(nextPing, now + SECOND));
                        }
                    }
                    if (!isEnding()) {
                        if (now - deadline >= 0) {
                            finish(LogEvent.TIMEOUT);
                            continue;
                        }
                        if (now - nextCheck >= 0) {
                            if (!auth.allowed(token, service, Perm.SVC_LOGS, viewAs)) {
                                finish(LogEvent.FORBIDDEN);
                                continue;
                            }
                            nextCheck = System.nanoTime() + s.recheck().toNanos();
                        }
                        synchronized (lock) {
                            if (!ending) {
                                if (now - nextPing >= 0) {
                                    if (queue.isEmpty() && em.requested() > 0) {
                                        em.emit(LogEvent.ping());
                                    }
                                    nextPing = now + s.ping().toNanos();
                                }
                                // preskočeni reci bez novih redaka iza njih
                                if (dropped > 0 && queue.size() < MAX_QUEUE) {
                                    queue.add(LogEvent.gap(dropped));
                                    dropped = 0;
                                    drainLocked();
                                }
                            }
                        }
                        wake = Math.min(Math.min(deadline, nextCheck), Math.min(nextPing, now + SECOND));
                    }
                    long sleep = Math.max(1_000_000, wake - System.nanoTime());
                    Thread.sleep(sleep / 1_000_000, (int) (sleep % 1_000_000));
                }
            } catch (InterruptedException e) {
                // tok je završen
            }
        }

        private boolean isEnding() {
            synchronized (lock) {
                return ending;
            }
        }

        /**
         * Redak uz granicu u sekundi i ograničenu redicu; višak se broji za {@code gap}. False kad tok više ne prima
         * retke.
         */
        private boolean offer(LogEvent e) {
            synchronized (lock) {
                if (ending) {
                    return false;
                }
                long now = System.nanoTime();
                if (now - windowStart >= SECOND) {
                    windowStart = now;
                    windowCount = 0;
                }
                if (windowCount >= RATE || queue.size() >= MAX_QUEUE
                        || queuedChars + size(e) > MAX_QUEUE_CHARS) {
                    dropped++;
                    return true;
                }
                windowCount++;
                if (dropped > 0) {
                    queue.add(LogEvent.gap(dropped));
                    dropped = 0;
                }
                queue.add(e);
                queuedChars += size(e);
                drainLocked();
                return true;
            }
        }

        /** Šalje iz redice koliko preglednik traži; nakon kraja i prazne redice završava {@link Multi}. */
        private void drainLocked() {
            if (terminated || em == null) {
                return;
            }
            while (!queue.isEmpty() && em.requested() > 0) {
                LogEvent e = queue.poll();
                if (e.text() != null) {
                    queuedChars -= size(e);
                }
                em.emit(e);
            }
            if (ending && queue.isEmpty()) {
                terminateLocked();
            }
        }

        private void terminateLocked() {
            if (!terminated) {
                terminated = true;
                queue.clear();
                queuedChars = 0;
                em.complete();
            }
        }

        /**
         * Kraj toka s razlogom: zatvara SSH i oslobađa mjesto odmah, a {@code end} ide nakon redaka koji već čekaju
         * (bez prava ili nakon isteka trajanja oni se odbacuju). Drugi i kasniji pozivi nemaju učinka.
         */
        void finish(String reason) {
            synchronized (lock) {
                if (ending) {
                    return;
                }
                ending = true;
                if (LogEvent.FORBIDDEN.equals(reason) || LogEvent.TIMEOUT.equals(reason)) {
                    queue.clear();
                    queuedChars = 0;
                } else if (dropped > 0) {
                    queue.add(LogEvent.gap(dropped));
                }
                dropped = 0;
                queue.add(LogEvent.end(reason));
                forceAt = System.nanoTime() + DRAIN_GRACE.toNanos();
                drainLocked();
            }
            release();
        }

        /** {@link Multi} je završen ili otkazan (preglednik je zatvorio vezu). */
        private void terminated() {
            Thread w;
            synchronized (lock) {
                ending = true;
                terminated = true;
                queue.clear();
                queuedChars = 0;
                w = watchdog;
            }
            if (w != null && w != Thread.currentThread()) {
                w.interrupt();
            }
            release();
        }

        /**
         * Oslobađa mjesto i zatvara SSH tok (gasi udaljeni proces) i izvršitelja, u zasebnoj niti jer otkazivanje
         * stiže s event loopa.
         */
        private void release() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            LineStream ls;
            NodeExecutor ex;
            synchronized (lock) {
                ending = true;
                ls = lines;
                ex = executor;
                lines = null;
                executor = null;
            }
            open.remove(this);
            Thread.ofVirtual().name("logovi-zatvaranje-" + service).start(() -> {
                closeQuietly(ls);
                closeQuietly(ex);
            });
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception e) {
            LOG.debugf(e, "Zatvaranje toka logova");
        }
    }
}
