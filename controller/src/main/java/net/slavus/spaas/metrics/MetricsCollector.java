package net.slavus.spaas.metrics;

import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.NodeRemoved;
import net.slavus.spaas.node.OutputTooLargeException;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceSpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Čitanje uzoraka kolektora {@code spaas-metrics} s nodeova i upis u {@link MetricsStore}.
 *
 * <p>Svakih 5 s bira nodeove kojima je čitanje dospjelo (svakih {@code spaas.metrics.read-interval}; prvo čitanje
 * noda pomaknuto je za stabilan pomak iz imena, a po ticku se pokreće najviše {@code ⌈n·5 s/interval⌉ + 1} čitanja,
 * pa se nodeovi raspodijele kroz interval). Čita se paralelno, najviše {@code spaas.metrics.read-concurrency}
 * istodobno, svaki node najviše jednom istodobno. Jedno čitanje je jedan SSH poziv ({@link #readCommand}): sat noda,
 * provjera da je {@code spaas-metrics} kontejner projekta {@code spaas-node} (tuđi kontejner istog imena se ne dira) i
 * {@code spaas-metrics read <kursor>}, koji vraća najviše 40 uzoraka (base64 gzip) i broj preostalih. Ostatak se čita u
 * sljedećem ticku.
 *
 * <p>Čitanje ne zauzima NodeOps i ne drži RepoLock (samo čita). Zauzet node se čita, ali tada ne hrani
 * {@link ContainerStatusCache}.
 *
 * <p>Kursor: pomiče se tek nakon uspješnog upisa svih točaka paketa (ponovljeni paket je idempotentan). Uzorak više od
 * 60 s u budućnosti se odbacuje (node dobiva {@code skewSeconds}), a stariji od 24 h se preskače; kursor ide preko
 * oba. Kad je kursor ispred sata noda više od 60 s (sat vraćen unatrag, npr. NTP), skripta čita od
 * {@code sat noda − 15 min} (ponovno čitanje je idempotentno), pa uzorci nakon vraćanja sata nisu izgubljeni.
 *
 * <p>Agent način (plan 9): kolektor noda sam šalje svaki uzorak na {@code POST /agent/v1/samples}
 * ({@code agent.AgentListener}), a to ide u {@link #ingest(String, BufferedReader, String)}, isti upis kao za SSH.
 * Push ne pomiče kursor SSH čitanja: uzorci koje agent nije uspio poslati ostaju na nodeu i čita ih SSH rezerva, koja
 * se dok push stiže (zadnji unutar 2 min) pokreće tek svakih {@code spaas.agent.ssh-fallback} (zadano 10 min), a bez
 * pusha kao za SSH node. Kad push nastavi s rupom u vremenima uzoraka većom od 1,5 intervala uzorkovanja
 * ({@code spaas.metrics.sample-interval}), neposlani uzorci čekaju na nodeu: node se tada čita SSH-om odmah (i dok
 * čitanje ne uspije), a ne tek nakon rezervnog intervala. Preklapanje pusha i SSH-a je bezopasno (upis je
 * idempotentan); upis jednog noda je serijaliziran.
 *
 * <p>U heapu je samo prethodni uzorak po nodeu (za brzine; nakon rupe u pushu i uzorak prije rupe, dok SSH ne pročita
 * zaostatak; uzorak bez {@code @caddy} prekida niz domena), zadnje
 * očitanje ({@link LatestMetrics}) i stanje noda. Izlaz SSH-a dekodira se u toku (base64 → gzip → parser redak po
 * redak), a točke se upisuju u dijelovima.
 */
@ApplicationScoped
public class MetricsCollector implements NodeRemoved {

    private static final Logger LOG = Logger.getLogger(MetricsCollector.class);

    /** Ishod čitanja: upisani uzorci, preostali na nodeu i greška (null kad je uspjelo). */
    public record ReadResult(int samples, int remaining, String error) {}

    /**
     * Stanje čitanja noda. {@code state}: {@code ok}, {@code no-collector} (SSH radi, {@code spaas-metrics} ne),
     * {@code unreachable} (tri uzastopne SSH greške) ili {@code stale} (SSH radi, a uzorka nema 5 min).
     * {@code lastOk} je zadnji uspješan SSH poziv. {@code skewSeconds}: sat noda odstupa više od 60 s (ili se uzorci
     * odbacuju kao uzorci iz budućnosti). {@code caddy}: edge dulje od 10 min ne daje promet Caddyja (razlog), inače
     * null.
     */
    public record NodeHealth(Instant lastOk, int failures, String state, Long skewSeconds, String caddy, String mode,
            Instant agentLastPush) {

        /** Bez načina rada (SSH node). */
        public NodeHealth(Instant lastOk, int failures, String state, Long skewSeconds, String caddy) {
            this(lastOk, failures, state, skewSeconds, caddy, null, null);
        }
    }

    /** Izvor uzoraka za {@link #ingest(String, BufferedReader, String)}. */
    public static final String SOURCE_SSH = "ssh";
    public static final String SOURCE_AGENT = "agent";
    /** Push agenta mlađi od ovoga: SSH rezerva samo svakih {@link #agentFallback} s. */
    static final Duration AGENT_FRESH = Duration.ofMinutes(2);

    static final int FORMAT = 1;
    static final int UNREACHABLE_AFTER = 3;
    static final Duration STALE_AFTER = Duration.ofMinutes(5);
    static final long FUTURE_TOLERANCE = 60;
    static final long MAX_AGE = 86_400;
    static final long SKEW_TOLERANCE = 60;
    /** Nakon vraćanja sata noda unatrag čita se ovoliko unatrag od sata noda. */
    static final long STEP_BACK_REREAD = 900;
    static final Duration CADDY_MISSING_AFTER = Duration.ofMinutes(10);
    static final Duration REINSTALL_EVERY = Duration.ofHours(6);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(30);
    static final Duration TICK = Duration.ofSeconds(5);
    static final Duration TARGET_REFRESH = Duration.ofSeconds(60);
    static final Duration TOPOLOGY_MAX_AGE = Duration.ofSeconds(60);
    static final Duration DROPPED_WINDOW = Duration.ofHours(1);
    /** Točke kontejnera i domena u jednom upisu; više ide u sljedeći upis istog paketa. */
    static final int FLUSH_POINTS = 2000;
    /** Najveća odgoda čitanja nedostupnog noda. */
    static final Duration MAX_BACKOFF = Duration.ofMinutes(10);
    /** Node bez kolektora čita se ovako rijetko. */
    static final Duration NO_COLLECTOR_RETRY = Duration.ofMinutes(5);
    /** Najveći izlaz čitanja (base64 paketa); veći prekida naredbu. */
    static final long MAX_OUTPUT = 8L * 1024 * 1024;
    /** Rokovi unutar naredbe čitanja na nodeu ({@code timeout}, kad postoji): provjera kontejnera i čitanje. */
    static final int INSPECT_TIMEOUT = 10;
    static final int EXEC_TIMEOUT = 20;
    /** Toliko uzastopnih neuspjelih upisa istog paketa daje pažnju. */
    static final int INSERT_FAILURES_ATTENTION = 3;
    /** Upozorenje o neuspjelom čitanju repoa najviše jednom u ovoliko. */
    static final Duration TOPOLOGY_WARN_EVERY = Duration.ofMinutes(10);

    /** Stanje noda; mijenja ga samo čitanje tog noda (najviše jedno istodobno). */
    private static final class NodeState {
        volatile long nextDue;
        volatile Sample prev;
        volatile Instant lastOk;
        volatile Instant firstOk;
        volatile Instant lastSample;
        volatile int failures;
        volatile String collectorError;
        volatile Long skew;
        volatile Instant caddyMissingSince;
        volatile String caddyError;
        volatile Instant lastReinstall;
        volatile int insertFailures;
        /** SSH greška dok je node bio zauzet (NodeOps): po završetku operacije čita se odmah. */
        volatile boolean busySeen;
        /** Zadnji primljeni push agenta (sat kontrolera), null: nikad. */
        volatile Instant agentLastPush;
        /** Zadnji pokušaj SSH čitanja (epoch s) i broj uzoraka koji su tada ostali na nodeu. */
        volatile long lastSshRead;
        volatile int lastRest;
        /** Najveće vrijeme primljenog uzorka, pushem ili SSH-om (sat noda), 0: još nijedan. */
        volatile long lastTs;
        /**
         * Zadnji uzorak prije pusha koji je stigao preko rupe: prethodnik prvog uzorka zaostatka koji SSH čita kasnije
         * (tada je {@link #prev} već noviji uzorak pusha); null: nema rupe.
         */
        volatile Sample beforeGap;
        /**
         * Push je nastavio s rupom (prijem tog pusha): neposlani uzorci čekaju na nodeu do uspješnog SSH čitanja koje je
         * počelo nakon toga; null: nema rupe.
         */
        volatile Instant pushGap;
    }

    /** Snimka repoa za čitanja: edge, upravlja li spaas Caddyjem i compose projekt → servis po nodeu. */
    record Topology(long at, String head, Set<String> nodes, String edge, boolean caddyManaged,
            Map<String, Map<String, String>> services, Set<String> agents) {}

    private final MetricsStore store;
    private final LatestMetrics latest;
    private final ContainerStatusCache containers;
    private final NodeExecutors executors;
    private final GitStore git;
    private final NodeOps nodeOps;
    private final Supplier<Set<String>> domains;
    private final boolean enabled;
    private final long interval;
    private final Executor runner;
    private final ExecutorService ownRunner;
    Clock clock = Clock.systemUTC();
    /** Ponovna instalacija {@code spaas-node} na edgeu (u pozadini). */
    Consumer<String> reinstall = n -> {};
    /** {@code BackupInstaller.refreshCollectorTarget} (i bez remotea). */
    Runnable refreshTarget = () -> {};
    /** SSH rezerva agent noda dok push stiže, u sekundama ({@code spaas.agent.ssh-fallback}). */
    volatile long agentFallback = Duration.ofMinutes(10).toSeconds();

    /** Interval uzorkovanja kolektora u sekundama ({@code spaas.metrics.sample-interval}); mjera rupe u pushu. */
    volatile long sampleInterval = 15;

    @Inject
    void sampleInterval(@ConfigProperty(name = "spaas.metrics.sample-interval", defaultValue = "15") int seconds) {
        this.sampleInterval = Math.max(5, seconds);
    }

    @Inject
    void agentFallback(@ConfigProperty(name = "spaas.agent.ssh-fallback", defaultValue = "10m") Duration fallback) {
        this.agentFallback = Math.max(TICK.toSeconds(), fallback.toSeconds());
    }

    private final Map<String, NodeState> nodes = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Deque<long[]> dropped = new ArrayDeque<>();
    private volatile Topology topology;
    private final Object topologyLock = new Object();
    /** Najviše toliko istodobnih čitanja nodeova sa SSH greškom (pola čitača). */
    volatile int suspectSlots = 2;
    private final java.util.concurrent.atomic.AtomicInteger suspectInFlight =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long lastTopologyWarn = 0;
    /** Nodeovi kojih nije bilo u repou pri prošlom rollupu (brišu se tek kad ih nema dvaput zaredom). */
    private volatile Set<String> staleOnce = Set.of();
    /** Zadnje osvježavanje cilja kolektora (epoch s); 0: još nije (bez preljeva u razlici). */
    private volatile long lastTargetRefresh = 0;

    @Inject
    public MetricsCollector(MetricsStore store, LatestMetrics latest, ContainerStatusCache containers,
            NodeExecutors executors, GitStore git, NodeOps nodeOps, ConfiguredHosts hosts,
            Instance<BackupInstaller> installer,
            @ConfigProperty(name = "spaas.metrics.enabled", defaultValue = "true") boolean enabled,
            @ConfigProperty(name = "spaas.metrics.read-interval", defaultValue = "60s") Duration readInterval,
            @ConfigProperty(name = "spaas.metrics.read-concurrency", defaultValue = "4") int concurrency) {
        this(store, latest, containers, executors, git, nodeOps, hosts::domains, enabled, readInterval,
                pool(concurrency));
        this.suspectSlots = Math.max(1, concurrency / 2);
        this.reinstall = n -> {
            if (installer.isResolvable()) {
                Thread.ofVirtual().name("spaas-metrics-reinstall-" + n).start(() -> installer.get().installNode(n));
            }
        };
        this.refreshTarget = () -> {
            if (installer.isResolvable()) installer.get().refreshCollectorTarget();
        };
    }

    MetricsCollector(MetricsStore store, LatestMetrics latest, ContainerStatusCache containers,
            NodeExecutors executors, GitStore git, NodeOps nodeOps, Supplier<Set<String>> domains, boolean enabled,
            Duration readInterval, Executor runner) {
        this.store = store;
        this.latest = latest;
        this.containers = containers;
        this.executors = executors;
        this.git = git;
        this.nodeOps = nodeOps;
        this.domains = domains;
        this.enabled = enabled;
        this.interval = Math.max(TICK.toSeconds(), readInterval.toSeconds());
        this.runner = runner;
        this.ownRunner = runner instanceof ExecutorService es ? es : null;
    }

    private static ExecutorService pool(int concurrency) {
        return Executors.newFixedThreadPool(Math.max(1, concurrency),
                Thread.ofVirtual().name("spaas-metrics-read-", 0).factory());
    }

    @PreDestroy
    void shutdown() {
        if (ownRunner != null) ownRunner.shutdownNow();
    }

    // ---------------------------------------------------------------- raspored

    @Scheduled(every = "5s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledTick() {
        if (!enabled) return;
        try {
            tick();
        } catch (RuntimeException e) {
            // npr. repo još nije spreman (prije inita): upozorenje najviše jednom u 10 min, ne svakih 5 s
            long now = clock.instant().getEpochSecond();
            if (now - lastTickWarn >= TOPOLOGY_WARN_EVERY.toSeconds()) {
                lastTickWarn = now;
                LOG.warn("Raspored čitanja metrika nije uspio", e);
            } else {
                LOG.debugf("Raspored čitanja metrika nije uspio: %s", message(e));
            }
        }
    }

    private volatile long lastTickWarn = Long.MIN_VALUE / 2;

    /** Rollup i brisanje starih točaka; stanje uklonjenih nodeova (i dok kontroler nije radio). */
    @Scheduled(every = "5m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledRollup() {
        if (!enabled) return;
        try {
            store.rollup(clock.instant().getEpochSecond());
            forgetGoneNodes();
        } catch (RuntimeException e) {
            LOG.warn("Rollup metrika nije uspio", e);
        }
    }

    /**
     * Kursor i zauzeće diska nodeova kojih nema u repou dva rollupa zaredom (npr. uklonjenih dok kontroler nije radio).
     * Jedno čitanje bez noda (npr. radna kopija usred toka) ga ne briše.
     */
    void forgetGoneNodes() {
        Set<String> stale = store.staleNodes(topology().nodes());
        Set<String> before = staleOnce;
        for (String gone : stale) {
            if (before.contains(gone)) forget(gone);
        }
        staleOnce = Set.copyOf(stale);
    }

    /**
     * Pokreće čitanja dospjelih nodeova (ne čeka ih) i vraća te nodeove. Periodično (i bez remotea) osvježava cilj
     * kolektora na edgeu ({@code BackupInstaller.refreshCollectorTarget}).
     */
    List<String> tick() {
        long now = clock.instant().getEpochSecond();
        Topology t = topology();
        nodes.keySet().retainAll(t.nodes());
        int cap = (int) Math.ceilDiv(t.nodes().size() * TICK.toSeconds(), interval) + 1;
        for (String n : t.nodes()) {
            NodeState st = state(n, now);
            if (st.busySeen && nodeOps.busy(n).isEmpty()) {
                st.busySeen = false;
                st.nextDue = Math.min(st.nextDue, now);
            }
        }
        List<String> candidates = t.nodes().stream()
                .filter(n -> !inFlight.contains(n))
                .filter(n -> state(n, now).nextDue <= now)
                .filter(n -> !pushCovers(t, n, state(n, now), now))
                .sorted(Comparator.comparingLong((String n) -> state(n, now).nextDue).thenComparing(n -> n))
                .toList();
        List<String> due = new ArrayList<>();
        for (String n : candidates) {
            if (due.size() >= cap) break;
            boolean suspect = state(n, now).failures >= UNREACHABLE_AFTER;
            // nedostupni nodeovi (često istek od 30 s) zauzimaju najviše pola čitača, pa zdravi ne čekaju; jedna
            // prolazna greška ne ograničava ponovni pokušaj
            if (suspect && suspectInFlight.get() >= suspectSlots) continue;
            if (suspect) suspectInFlight.incrementAndGet();
            due.add(n);
            inFlight.add(n);
            try {
                runner.execute(() -> {
                    try {
                        readNode(n);
                    } catch (RuntimeException e) {
                        LOG.warnf(e, "Čitanje metrika noda %s nije uspjelo", n);
                    } finally {
                        if (suspect) suspectInFlight.decrementAndGet();
                        inFlight.remove(n);
                    }
                });
            } catch (RuntimeException e) {
                if (suspect) suspectInFlight.decrementAndGet();
                inFlight.remove(n);
                throw e;
            }
        }
        if (now - lastTargetRefresh >= TARGET_REFRESH.toSeconds()) {
            lastTargetRefresh = now;
            try {
                refreshTarget.run();
            } catch (RuntimeException e) {
                LOG.debugf("Cilj kolektora na gatewayu nije osvježen: %s", e.getMessage());
            }
        }
        return due;
    }

    /**
     * Agent node čiji push stiže (zadnji unutar {@link #AGENT_FRESH}), na kojem nije ostao zaostatak i čiji push nije
     * nastavio s rupom čita se SSH-om tek {@link #agentFallback} s nakon zadnjeg SSH čitanja.
     */
    private boolean pushCovers(Topology t, String node, NodeState st, long now) {
        Instant push = st.agentLastPush;
        return t.agents().contains(node) && push != null && now - push.getEpochSecond() < AGENT_FRESH.toSeconds()
                && st.lastRest == 0 && st.pushGap == null && now - st.lastSshRead < agentFallback;
    }

    private NodeState state(String node, long now) {
        return nodes.computeIfAbsent(node, n -> {
            NodeState s = new NodeState();
            s.nextDue = now + Math.floorMod(n.hashCode(), interval);
            return s;
        });
    }

    /**
     * Snimka repoa: ponovno se čita kad se HEAD promijeni, a inače najviše jednom u {@link #TOPOLOGY_MAX_AGE} (radna
     * kopija se mijenja i bez commita, npr. tijekom toka pod RepoLockom; čita se bez RepoLocka, kao
     * {@link ContainerStatusCache}).
     */
    private Topology topology() {
        long now = clock.instant().getEpochSecond();
        String head = git.head();
        Topology t = topology;
        if (fresh(t, head, now)) return t;
        synchronized (topologyLock) {
            // jedno čitanje repoa odjednom; ostali čekaju i uzimaju njegov rezultat
            t = topology;
            if (fresh(t, head, now)) return t;
            try {
                t = loadTopology(now, head);
            } catch (RuntimeException e) {
                if (t == null) throw e;
                // zadnja dobra snimka ostaje (pokušaj ponovno za minutu), upozorenje najviše jednom u 10 min
                if (now - lastTopologyWarn >= TOPOLOGY_WARN_EVERY.toSeconds()) {
                    lastTopologyWarn = now;
                    LOG.warnf("Metrike: repo se ne može pročitati (%s); ostaje zadnja poznata snimka", message(e));
                }
                t = new Topology(now, t.head(), t.nodes(), t.edge(), t.caddyManaged(), t.services(), t.agents());
            }
            topology = t;
            return t;
        }
    }

    private static boolean fresh(Topology t, String head, long now) {
        return t != null && Objects.equals(head, t.head()) && now - t.at() < TOPOLOGY_MAX_AGE.toSeconds();
    }

    private Topology loadTopology(long now, String head) {
        Topology t;
        ClusterState state = ClusterState.load(git);
        Map<String, Map<String, String>> services = new HashMap<>();
        for (ServiceSpec s : state.services().values()) {
            if (s.node() == null) continue;
            String project = ComposeCmd.isAdopted(s) ? s.adoption().project() : s.name();
            services.computeIfAbsent(s.node(), k -> new HashMap<>()).put(project, s.name());
        }
        ClusterConfig c = state.cluster();
        Set<String> agents = new java.util.HashSet<>();
        state.nodes().forEach((n, cfg) -> {
            if (cfg.mode() == net.slavus.spaas.repo.NodeConfig.Mode.AGENT) agents.add(n);
        });
        t = new Topology(now, head, Set.copyOf(state.nodes().keySet()), c.edgeNode(),
                c.caddy() == null || c.caddy().takenOver(), services, Set.copyOf(agents));
        return t;
    }

    // ---------------------------------------------------------------- čitanje

    /**
     * Jedan SSH poziv: ispisuje {@code @now <sat noda> <after>}, pa {@code @nocollector <razlog>} ili izlaz
     * {@code spaas-metrics read <after>}. {@code after} je kursor, osim kad je kursor više od 60 s ispred sata noda
     * (sat vraćen unatrag): tada je {@code sat noda − 15 min}. U {@code exec} se ulazi samo u kontejner koji radi i ima
     * oznaku {@code com.docker.compose.project=spaas-node}, po ID-u.
     */
    static String readCommand(long cursor) {
        return "now=$(date +%s); after=" + cursor + "; "
                + "if [ \"$after\" -gt $((now + " + FUTURE_TOLERANCE + ")) ]; then after=$((now - "
                + STEP_BACK_REREAD + ")); fi; "
                + "echo \"@now $now $after\"; "
                + "t1=; t2=; if command -v timeout >/dev/null 2>&1; then t1='timeout " + INSPECT_TIMEOUT
                + "'; t2='timeout " + EXEC_TIMEOUT + "'; fi; "
                + "s=$($t1 docker inspect --type container -f '{{.Id}} {{.State.Running}} "
                + "{{index .Config.Labels \"com.docker.compose.project\"}}' spaas-metrics 2>&1) || { rc=$?; "
                + "[ -n \"$s\" ] || s=\"docker inspect: izlaz $rc\"; "
                + "printf '@nocollector %s\\n' \"$(printf %s \"$s\" | tr -c '[:print:]' ' ' | head -c 200)\"; exit 0; }; "
                + "set -- $s; "
                + "if [ \"$2\" != true ]; then echo '@nocollector kontejner spaas-metrics ne radi'; exit 0; fi; "
                + "if [ \"$3\" != spaas-node ]; then "
                + "echo '@nocollector kontejner spaas-metrics nije iz projekta spaas-node'; exit 0; fi; "
                + "exec $t2 docker exec \"$1\" spaas-metrics read \"$after\"";
    }

    /** Čita nove uzorke noda, upisuje ih i tek onda pomiče kursor. Ne baca zbog noda; greška je u rezultatu. */
    public ReadResult readNode(String node) {
        Instant started = clock.instant();
        long now = started.getEpochSecond();
        NodeState st = state(node, now);
        st.nextDue = now + interval;
        st.lastSshRead = now;
        st.lastRest = 0;
        long cursor = store.cursor(node).orElse(0);
        ExecResult r;
        try (NodeExecutor ex = executors.forNode(node)) {
            r = ex.exec(readCommand(cursor), READ_TIMEOUT, MAX_OUTPUT);
        } catch (OutputTooLargeException e) {
            // SSH radi, ali paket je neočekivano velik: kolektor nije ispravan, ne node
            st.failures = 0;
            st.lastOk = started;
            if (st.firstOk == null) st.firstOk = started;
            return noCollector(st, now, "paket uzoraka veći od " + MAX_OUTPUT / (1024 * 1024) + " MB");
        } catch (RuntimeException e) {
            if (nodeOps.busy(node).isPresent()) {
                // planirani restart ili ažuriranje OS-a drže node: greška se ne broji i nema odgode; kad operacija
                // završi, node se čita odmah (tick)
                st.busySeen = true;
                LOG.debugf("Metrike noda %s: node je zauzet (%s)", node, message(e));
                return new ReadResult(0, 0, "node je zauzet: " + message(e));
            }
            st.failures++;
            if (st.failures >= UNREACHABLE_AFTER) {
                // nedostupan ili spor node ne zauzima čitače svaku minutu: odgoda raste do 10 min
                st.nextDue = now + backoff(st.failures);
            }
            String msg = "SSH: " + message(e);
            LOG.debugf("Metrike noda %s: %s", node, msg);
            return new ReadResult(0, 0, msg);
        }
        st.failures = 0;
        st.lastOk = started;
        if (st.firstOk == null) st.firstOk = started;

        String out = r.stdout();
        int nl1 = out.indexOf('\n');
        String head = nl1 < 0 ? out : out.substring(0, nl1);
        String[] now3 = head.strip().split(" ");
        Long nodeNow = now3.length == 3 && now3[0].equals("@now") ? parseLong(now3[1]) : null;
        Long after = now3.length == 3 ? parseLong(now3[2]) : null;
        if (nodeNow == null || after == null) {
            return noCollector(st, now, output(r));
        }
        long skew = nodeNow - now;
        st.skew = Math.abs(skew) > SKEW_TOLERANCE ? skew : null;
        int nl2 = out.indexOf('\n', nl1 + 1);
        String header = (nl2 < 0 ? out.substring(nl1 + 1) : out.substring(nl1 + 1, nl2)).strip();
        if (header.startsWith("@nocollector")) {
            String why = header.substring("@nocollector".length()).strip();
            return noCollector(st, now, why.isEmpty() ? "spaas-metrics ne radi" : why);
        }
        String[] h = header.split(" ");
        Long version = h.length == 3 && h[0].equals("spaas-metrics") ? parseLong(h[1]) : null;
        Long remaining = h.length == 3 ? parseLong(h[2]) : null;
        if (version == null || remaining == null) {
            return noCollector(st, now, output(r));
        }
        if (version != FORMAT) {
            return noCollector(st, now, "nepoznat format uzoraka " + version + " (očekuje se " + FORMAT + ")");
        }
        st.collectorError = null;
        int rest = (int) Math.min(Integer.MAX_VALUE, Math.max(0, remaining));
        st.lastRest = rest;
        if (rest > 0) st.nextDue = now;
        BufferedReader in = nl2 < 0 ? null : base64Gzip(out, nl2 + 1);
        synchronized (st) {
            return ingest(node, st, started, now, in, after, cursor, rest, SOURCE_SSH);
        }
    }

    /**
     * Uzorci koje je agent noda poslao ({@code POST /agent/v1/samples}): isti upis kao SSH čitanje, ali bez pomaka
     * kursora (uzorci koje agent nije poslao ostaju na nodeu za SSH rezervu). Ne baca zbog sadržaja; greška je u
     * rezultatu.
     */
    public ReadResult ingest(String node, BufferedReader samples, String source) {
        Instant started = clock.instant();
        long now = started.getEpochSecond();
        NodeState st = state(node, now);
        synchronized (st) {
            long[] range = new long[] {Long.MAX_VALUE};
            Sample before = st.prev;
            long lastTs = st.lastTs;
            ReadResult r = ingest(node, st, started, now, samples, null, 0, 0, source, range);
            if (r.error() == null && SOURCE_AGENT.equals(source)) {
                st.agentLastPush = started;
                st.collectorError = null;
                pushRange(st, started, now, range[0], lastTs, before);
            }
            return r;
        }
    }

    /**
     * Najstariji uzorak pusha {@code minTs} i zadnji uzorak primljen prije njega {@code last} (sat noda): rupa veća od 1,5 intervala uzorkovanja od zadnjeg
     * primljenog uzorka znači da agent neke uzorke nije poslao (prekid veze, zaustavljen push), pa se node čita u
     * sljedećem ticku umjesto nakon {@link #agentFallback}. {@code before} (uzorak prije ovog pusha) ostaje prethodnik
     * prvog uzorka zaostatka.
     */
    private void pushRange(NodeState st, Instant started, long now, long minTs, long last, Sample before) {
        if (minTs == Long.MAX_VALUE) return;
        if (last > 0 && 2 * (minTs - last) > 3 * sampleInterval) {
            if (st.pushGap == null) st.beforeGap = before;
            st.pushGap = started;
            st.nextDue = Math.min(st.nextDue, now);
        }
    }

    private ReadResult ingest(String node, NodeState st, Instant started, long now, BufferedReader in, Long after,
            long cursor, int rest, String source) {
        return ingest(node, st, started, now, in, after, cursor, rest, source, null);
    }

    /**
     * Upis paketa uzoraka noda ({@code in} null: prazan paket). Samo SSH ({@code after} nije null) pomiče kursor, i to
     * tek nakon uspješnog upisa svih točaka. Zovi s bravom {@code st}.
     */
    private ReadResult ingest(String node, NodeState st, Instant started, long now, BufferedReader in, Long after,
            long cursor, int rest, String source, long[] range) {
        Batch b = new Batch(node, now);
        // pomaknut sat noda: točke idu na sat kontrolera (inače bi bile u budućnosti ili prošlosti i vukle rollup
        // unatrag); odstupanje ostaje pažnja clock-skew
        b.shift = st.skew == null ? 0 : -st.skew;
        b.edge = node.equals(topology().edge());
        b.lowDisk = lowDisk();
        Sample before = st.prev;
        try {
            if (in != null) {
                parse(in, st, b);
            }
            b.flush();
            if (b.du != null && !b.lowDisk) {
                Set<String> onNode = Set.copyOf(topology().services().getOrDefault(node, Map.of()).values());
                store.putDu(node, "data", keepMissing(node, "data", b.du.data(), onNode), b.du.ts());
                store.putDu(node, "backups", keepMissing(node, "backups", b.du.backups(), onNode), b.du.ts());
            }
            if (after != null) {
                // sat vraćen unatrag (after < kursor): novi kursor smije biti manji od starog
                long newCursor = after < cursor ? Math.max(after, b.maxTs) : Math.max(cursor, b.maxTs);
                if (newCursor != cursor) {
                    store.setCursor(node, newCursor);
                }
            }
        } catch (IOException | RuntimeException e) {
            // kursor ostaje: isti paket se čita ponovno (upis je idempotentan); niz brzina kreće od istog uzorka
            st.prev = before;
            if (SOURCE_SSH.equals(source)) st.nextDue = now + interval;
            st.insertFailures++;
            String msg = "upis uzoraka: " + message(e);
            if (st.insertFailures >= INSERT_FAILURES_ATTENTION) {
                // isti paket ne prolazi više puta zaredom (npr. oštećen uzorak ili baza): pažnja metrics-unavailable
                st.collectorError = msg + " (" + st.insertFailures + " puta zaredom)";
            }
            LOG.warnf("Metrike noda %s (%s): %s", node, source, msg);
            return new ReadResult(0, rest, msg);
        }
        st.insertFailures = 0;
        // uspješno SSH čitanje koje je počelo nakon rupe u pushu pokupilo je zaostatak (ostatak vodi lastRest)
        Instant gap = st.pushGap;
        if (after != null && gap != null && !gap.isAfter(started)) {
            st.pushGap = null;
            st.beforeGap = null;
        }
        if (b.maxTs > st.lastTs) st.lastTs = b.maxTs;
        if (range != null) range[0] = b.minTs;
        // odbijene serije broje se tek kad je cijeli paket upisan (ponovljeni paket ih ne broji dvaput)
        if (b.dropped > 0) recordDropped(b.dropped);
        if (b.future > 0 && st.skew == null) {
            st.skew = b.maxFuture - now;
        }
        // prijem po satu kontrolera kad je zaostatak pročitan; inače ts uzorka (stari podaci nisu „svježi“)
        long receivedAt = b.last == null ? now : rest == 0 ? now : Math.min(b.last.ts(), now);
        if (b.last != null) {
            latest.node(node, b.last, b.lastPoint, receivedAt);
            caddy(node, st, b.last, started);
        }
        if (b.lastPs != null) {
            // uzorak s @err ps ne znači „nema kontejnera“: koristi se zadnji uzorak s ispravnim popisom
            long psReceived = rest == 0 && b.lastPs == b.last ? now : Math.min(b.lastPs.ts(), now);
            latest.containers(node, b.lastPs, serviceOf(node), psReceived);
            // stanje kontejnera samo iz pročitanog zaostatka (inače bi stari popis zamijenio docker ps)
            if (nodeOps.busy(node).isEmpty() && rest == 0) {
                containers.feed(node, b.lastPs.ps(), psReceived);
            }
        }
        if (b.accepted > 0) st.lastSample = started;
        return new ReadResult(b.accepted, rest, null);
    }

    /** Odgoda čitanja nakon {@code failures} uzastopnih SSH grešaka (od trećeg): interval·2^(n−3), najviše 10 min. */
    long backoff(int failures) {
        int shift = Math.min(10, Math.max(0, failures - UNREACHABLE_AFTER));
        return Math.min(interval << shift, Math.max(interval, MAX_BACKOFF.toSeconds()));
    }

    private ReadResult noCollector(NodeState st, long now, String why) {
        st.collectorError = why;
        // bez kolektora se node čita rjeđe (stari image, neuspjela instalacija): svakih 5 min
        st.nextDue = now + Math.max(interval, NO_COLLECTOR_RETRY.toSeconds());
        return new ReadResult(0, 0, "spaas-metrics: " + why);
    }

    /** Točke paketa: upisuju se u dijelovima od {@value #FLUSH_POINTS}. */
    private final class Batch {
        final String node;
        final long now;
        final List<NodePoint> nodePoints = new ArrayList<>();
        final List<CtrPoint> ctrPoints = new ArrayList<>();
        final List<HostPoint> hostPoints = new ArrayList<>();
        long maxTs = -1;
        /** Najmanje vrijeme uzorka paketa (sat noda), {@code Long.MAX_VALUE}: nijedan. */
        long minTs = Long.MAX_VALUE;
        int accepted;
        int future;
        long maxFuture;
        Sample last;
        /** Najnoviji uzorak bez {@code @err ps}. */
        Sample lastPs;
        NodePoint lastPoint;
        Sample.Du du;
        int dropped;
        /** Pomak ts uzoraka (−odstupanje sata noda) kad sat noda odstupa više od 60 s; inače 0. */
        long shift;
        /** Samo uzorci edgea nose promet Caddyja (drugi node s @caddy se zanemaruje). */
        boolean edge;
        /** Malo slobodnog mjesta za bazu metrika: točke se ne upisuju. */
        boolean lowDisk;

        Batch(String node, long now) {
            this.node = node;
            this.now = now;
        }

        void flush() {
            if (nodePoints.isEmpty() && ctrPoints.isEmpty() && hostPoints.isEmpty()) return;
            if (lowDisk) {
                nodePoints.clear();
                ctrPoints.clear();
                hostPoints.clear();
                return;
            }
            // isti odbijeni ključevi dolaze u svakom dijelu paketa: broji se najveći broj, ne zbroj
            dropped = Math.max(dropped, store.insert(nodePoints, ctrPoints, hostPoints));
            nodePoints.clear();
            ctrPoints.clear();
            hostPoints.clear();
        }
    }

    /** Uzorak s ts (i ts mjerenja diska) pomaknutim za {@code by} sekundi. */
    static Sample shifted(Sample s, long by) {
        Sample.Du du = s.du() == null ? null : new Sample.Du(s.du().ts() + by, s.du().data(), s.du().backups());
        return new Sample(s.ts() + by, s.cpu(), s.load1(), s.memTotal(), s.memAvailable(), s.fs(), s.net(), s.ps(),
                s.stats(), s.caddy(), du, s.errors());
    }

    private static Sample withoutCaddy(Sample s) {
        return new Sample(s.ts(), s.cpu(), s.load1(), s.memTotal(), s.memAvailable(), s.fs(), s.net(), s.ps(),
                s.stats(), null, s.du(), s.errors());
    }

    /**
     * base64(gzip(uzorci)) od {@code start} do kraja izlaza, dekodira se u toku (tek pri čitanju); null kad nema
     * ničega.
     */
    private static BufferedReader base64Gzip(String out, int start) {
        int end = out.length();
        while (end > start && Character.isWhitespace(out.charAt(end - 1))) end--;
        if (end <= start) return null;
        InputStream chars = new CharsInputStream(out, start, end);
        return new BufferedReader(new InputStreamReader(new LazyGzip(Base64.getDecoder().wrap(chars)),
                StandardCharsets.UTF_8));
    }

    /** Uzorci iz {@code in} u paket {@code b}. */
    private void parse(BufferedReader in, NodeState st, Batch b) throws IOException {
        Set<String> known = domains.get();
        SampleParser parser = SampleParser.keyed(h -> ConfiguredHosts.key(known, h));
        Function<Sample.Ps, String> serviceOf = serviceOf(b.node);
        try (in) {
            parser.parse(in, s -> sample(s, st, b, serviceOf));
        }
        b.maxTs = Math.max(b.maxTs, parser.maxTs());
    }

    /** {@link GZIPInputStream} koji zaglavlje čita tek pri prvom čitanju (greška ide u upis, ne u stvaranje). */
    private static final class LazyGzip extends InputStream {
        private final InputStream raw;
        private InputStream gz;

        LazyGzip(InputStream raw) {
            this.raw = raw;
        }

        private InputStream gz() throws IOException {
            if (gz == null) gz = new GZIPInputStream(raw);
            return gz;
        }

        @Override
        public int read() throws IOException {
            return gz().read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return gz().read(b, off, len);
        }

        @Override
        public void close() throws IOException {
            if (gz != null) gz.close();
            else raw.close();
        }
    }

    private void sample(Sample s, NodeState st, Batch b, Function<Sample.Ps, String> serviceOf) {
        // kursor je u satu noda; točke se pomiču na sat kontrolera
        b.maxTs = Math.max(b.maxTs, s.ts());
        b.minTs = Math.min(b.minTs, s.ts());
        if (b.shift != 0) s = shifted(s, b.shift);
        if (!b.edge && s.caddy() != null) s = withoutCaddy(s);
        if (s.ts() > b.now + FUTURE_TOLERANCE) {
            b.future++;
            b.maxFuture = Math.max(b.maxFuture, s.ts());
            return;
        }
        if (s.ts() < b.now - MAX_AGE) {
            return;
        }
        b.accepted++;
        Sample prev = st.prev;
        Sample anchor = st.beforeGap;
        if (prev != null && s.ts() < prev.ts() && anchor != null && anchor.ts() < s.ts()) {
            // zaostatak nakon rupe u pushu: prethodnik je uzorak prije rupe, ne noviji uzorak pusha
            prev = anchor;
        }
        NodePoint np = Rates.node(b.node, prev, s).orElse(null);
        if (np != null) b.nodePoints.add(np);
        List<HostPoint> hp = Rates.hosts(prev, s);
        b.hostPoints.addAll(hp);
        latest.hosts(hp);
        b.ctrPoints.addAll(Rates.containers(b.node, s, serviceOf));
        if (s.du() != null) b.du = s.du();
        st.prev = s;
        if (b.last == null || s.ts() >= b.last.ts()) {
            b.last = s;
            b.lastPoint = np;
        }
        if (!s.errors().containsKey("ps") && (b.lastPs == null || s.ts() >= b.lastPs.ts())) {
            b.lastPs = s;
        }
        if (b.ctrPoints.size() + b.hostPoints.size() >= FLUSH_POINTS) b.flush();
    }

    /** Spaas servis kontejnera na nodeu: compose projekt je ime servisa ili projekt preuzetog neusklađenog servisa. */
    private Function<Sample.Ps, String> serviceOf(String node) {
        Map<String, String> byProject = topology().services().getOrDefault(node, Map.of());
        // jednokratni kontejneri (docker compose run: <projekt>-<servis>-run-<hash>) nisu dio servisa i ne
        // stvaraju serije
        return ps -> ps.project() == null || ONE_OFF.matcher(ps.name()).find() ? null : byProject.get(ps.project());
    }

    private static final java.util.regex.Pattern ONE_OFF = java.util.regex.Pattern.compile("-run-[0-9a-f]+$");

    /**
     * Mjerenje diska za koje {@code du} nije stigao (rok) izostavlja servis: za servise koji su još na nodeu ostaje
     * prethodna vrijednost, a servisi kojih više nema ispadaju.
     */
    private Map<String, Long> keepMissing(String node, String kind, Map<String, Long> fresh, Set<String> onNode) {
        Map<String, Long> out = new TreeMap<>(fresh);
        Map<String, Long> before = null;
        for (String svc : onNode) {
            if (out.containsKey(svc)) continue;
            if (before == null) before = store.du(node, kind);
            Long v = before.get(svc);
            if (v != null) out.put(svc, v);
        }
        return out;
    }

    /**
     * Edge bez prometa Caddyja ({@code @caddy} nema ili je {@code @err caddy}) dulje od 10 min: razlog ide u
     * {@link NodeHealth#caddy()}. Kad spaas upravlja Caddyjem, a kolektor nema (ispravnu) putanju njegova composea,
     * {@code spaas-node} se na edgeu ponovno instalira (novi {@code .env}), najviše jednom u 6 h.
     */
    private void caddy(String node, NodeState st, Sample last, Instant now) {
        Topology t = topology();
        if (!node.equals(t.edge()) || last.caddy() != null) {
            st.caddyMissingSince = null;
            st.caddyError = null;
            return;
        }
        if (st.caddyMissingSince == null) st.caddyMissingSince = now;
        String err = last.errors().get("caddy");
        st.caddyError = err;
        boolean pathProblem = err == null || err.startsWith("nije spaas caddy")
                || err.startsWith("nema compose datoteke");
        if (pathProblem && t.caddyManaged()
                && Duration.between(st.caddyMissingSince, now).compareTo(CADDY_MISSING_AFTER) >= 0
                && (st.lastReinstall == null
                        || Duration.between(st.lastReinstall, now).compareTo(REINSTALL_EVERY) >= 0)) {
            st.lastReinstall = now;
            LOG.infof("Gateway %s ne daje promet Caddyja (%s): spaas-node se ponovno instalira", node,
                    err == null ? "kolektor nema putanju Caddyja" : err);
            reinstall.accept(node);
        }
    }

    // ---------------------------------------------------------------- stanje

    /** Stanje čitanja nodeova (samo nodeovi koje je kontroler već pokušao čitati). */
    public Map<String, NodeHealth> health() {
        Instant now = clock.instant();
        Map<String, NodeHealth> out = new TreeMap<>();
        Topology t = topology;
        nodes.forEach((n, st) -> {
            if (st.firstOk == null && st.failures < UNREACHABLE_AFTER && st.agentLastPush == null) return;
            String state;
            if (st.failures >= UNREACHABLE_AFTER) {
                state = "unreachable";
            } else if (st.collectorError != null) {
                state = "no-collector";
            } else {
                Instant since = st.lastSample != null ? st.lastSample
                        : st.firstOk != null ? st.firstOk : st.agentLastPush;
                state = Duration.between(since, now).compareTo(STALE_AFTER) > 0 ? "stale" : "ok";
            }
            String caddy = null;
            if (st.caddyMissingSince != null
                    && Duration.between(st.caddyMissingSince, now).compareTo(CADDY_MISSING_AFTER) >= 0) {
                caddy = st.caddyError != null ? "Caddy: " + st.caddyError
                        : "kolektor nema putanju spaas Caddyja (SPAAS_CADDY_COMPOSE)";
            }
            String mode = t == null ? null : t.agents().contains(n) ? "agent" : "ssh";
            out.put(n, new NodeHealth(st.lastOk, st.failures, state, st.skew, caddy, mode, st.agentLastPush));
        });
        return out;
    }

    /** Node se čita u sljedećem ticku (npr. nakon instalacije kolektora), bez čekanja intervala ili odgode. */
    public void readSoon(String node) {
        NodeState st = nodes.get(node);
        if (st != null) st.nextDue = Math.min(st.nextDue, clock.instant().getEpochSecond());
    }

    /** Razlog zašto {@code spaas-metrics} na nodeu ne radi, ili null. */
    public String collectorError(String node) {
        NodeState st = nodes.get(node);
        return st == null ? null : st.collectorError;
    }

    /** Serije koje pohrana u zadnjem satu nije stvorila zbog granice kardinalnosti. */
    /** Slobodno mjesto na datotečnom sustavu baze metrika u bajtovima (−1: nepoznato). */
    java.util.function.LongSupplier freeBytes = () -> -1;
    /** Ispod ovoliko slobodnog mjesta točke se ne upisuju ({@code spaas.metrics.min-free-bytes}). */
    volatile long minFree = 2L * 1024 * 1024 * 1024;
    private volatile long freeCheckedAt = Long.MIN_VALUE / 2;
    private volatile long lastFree = -1;

    @Inject
    void diskGuard(@ConfigProperty(name = "quarkus.datasource.metricsdb.jdbc.url") java.util.Optional<String> url,
            @ConfigProperty(name = "spaas.metrics.min-free-bytes", defaultValue = "2147483648") long minFree) {
        this.minFree = minFree;
        url.filter(u -> u.startsWith("jdbc:sqlite:")).ifPresent(u -> {
            String file = u.substring("jdbc:sqlite:".length());
            int q = file.indexOf('?');
            java.nio.file.Path dir = java.nio.file.Path.of(q >= 0 ? file.substring(0, q) : file).toAbsolutePath()
                    .getParent();
            freeBytes = () -> {
                try {
                    return java.nio.file.Files.getFileStore(dir).getUsableSpace();
                } catch (IOException | RuntimeException e) {
                    return -1;
                }
            };
        });
    }

    /** Je li slobodnog mjesta za bazu metrika manje od granice (provjera najviše jednom u minuti). */
    boolean lowDisk() {
        long now = clock.instant().getEpochSecond();
        if (now - freeCheckedAt >= 60) {
            freeCheckedAt = now;
            lastFree = freeBytes.getAsLong();
        }
        return lastFree >= 0 && lastFree < minFree;
    }

    /** Poruka za pažnju kad se metrike ne upisuju zbog malo mjesta na disku, inače null. */
    public String diskLow() {
        if (!lowDisk()) return null;
        return "na disku baze metrika ostalo je " + lastFree / (1024 * 1024) + " MB (granica "
                + minFree / (1024 * 1024) + " MB): nove točke metrika se ne spremaju";
    }

    public long droppedSeries() {
        long cutoff = clock.instant().getEpochSecond() - DROPPED_WINDOW.toSeconds();
        synchronized (dropped) {
            while (!dropped.isEmpty() && dropped.peekFirst()[0] < cutoff) dropped.removeFirst();
            return dropped.stream().mapToLong(e -> e[1]).sum();
        }
    }

    private void recordDropped(int count) {
        synchronized (dropped) {
            dropped.addLast(new long[] {clock.instant().getEpochSecond(), count});
            while (dropped.size() > 10_000) dropped.removeFirst();
        }
    }

    @Override
    public void forget(String node) {
        nodes.remove(node);
        latest.forget(node);
        try {
            store.forgetNode(node);
        } catch (RuntimeException e) {
            LOG.warnf("Stanje metrika uklonjenog noda %s nije obrisano: %s", node, e.getMessage());
        }
    }

    // ---------------------------------------------------------------- pomoćno

    private static String output(ExecResult r) {
        String err = r.stderr().strip();
        String out = err.isEmpty() ? r.stdout().strip() : err;
        if (out.isEmpty()) out = "izlaz " + r.exitCode();
        return out.length() > 200 ? out.substring(0, 200) : out;
    }

    private static String message(Throwable e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    private static Long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** ASCII znakovi niza kao bajtovi (base64), bez kopije niza. */
    private static final class CharsInputStream extends InputStream {
        private final String s;
        private int i;
        private final int end;

        CharsInputStream(String s, int start, int end) {
            this.s = s;
            this.i = start;
            this.end = end;
        }

        @Override
        public int read() {
            return i < end ? s.charAt(i++) & 0xff : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) return 0;
            if (i >= end) return -1;
            int n = Math.min(len, end - i);
            for (int k = 0; k < n; k++) b[off + k] = (byte) s.charAt(i++);
            return n;
        }
    }
}
