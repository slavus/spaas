package net.slavus.spaas.deploy;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceSpec;
import org.jboss.logging.Logger;

/**
 * Predmemorija broja kontejnera koji rade, po servisu, za popis servisa. Popis ima 100+ servisa pa u zahtjevu nema
 * SSH-a: svakih 60 s jedan {@code docker ps -a --format json} po nodeu, grupiran po compose projektu (labela
 * {@code com.docker.compose.project}).
 *
 * <p>Samo čita: ne zauzima node ({@link NodeOps} se samo pita je li zauzet) i preskače zauzete nodeove jer na njima
 * operacija koja zaustavlja kontejnere upravo mijenja stanje; stare vrijednosti ostaju. Nedostupan node gubi svoje
 * vrijednosti (nepoznato, ne zastarjelo), a ostali nodeovi se osvježavaju.
 *
 * <p>Dok stižu uzorci kolektora metrika ({@link #feed}, svaku minutu iz {@code metrics.MetricsCollector}), stanje
 * noda je iz njih i zaseban {@code docker ps} otpada; bez svježeg uzorka 3 min opet radi {@code docker ps}.
 */
@ApplicationScoped
public class ContainerStatusCache {

    /** Broj kontejnera koji rade i svih kontejnera (i zaustavljenih) servisa. */
    public record Running(int up, int total) {}

    private static final Logger LOG = Logger.getLogger(ContainerStatusCache.class);
    private static final Duration PS_TIMEOUT = Duration.ofSeconds(30);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Pattern PROJECT = Pattern.compile("(?:^|,)com\\.docker\\.compose\\.project=([^,]*)");

    private final GitStore git;
    private final NodeExecutors executors;
    private final NodeOps nodeOps;
    private final Map<String, Running> byService = new ConcurrentHashMap<>();

    /** Uzorak metrika zamjenjuje {@code docker ps} dok je mlađi od ovoga. */
    static final Duration FEED_FRESH = Duration.ofMinutes(3);

    /** Projekti noda iz zadnjeg uzorka metrika (ts uzorka). */
    private record Fed(long ts, Map<String, int[]> projects) {}

    private final Map<String, Fed> fed = new ConcurrentHashMap<>();
    /** Servisi po nodeu iz zadnjeg {@link #refresh} (za {@link #feed} bez čitanja repoa). */
    private volatile Map<String, List<ServiceSpec>> specsByNode = Map.of();
    /** HEAD repoa pri zadnjem {@link #refresh} (specsByNode vrijedi samo uz njega). */
    private volatile String specsHead;
    private final java.time.Clock clock;

    @Inject
    public ContainerStatusCache(GitStore git, NodeExecutors executors, NodeOps nodeOps) {
        this(git, executors, nodeOps, java.time.Clock.systemUTC());
    }

    /** {@code clock}: svježina uzoraka iz {@link #feed} (testovi). */
    public ContainerStatusCache(GitStore git, NodeExecutors executors, NodeOps nodeOps, java.time.Clock clock) {
        this.git = git;
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.clock = clock;
    }

    @Scheduled(every = "60s", delayed = "20s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledRefresh() {
        try {
            refresh();
        } catch (RuntimeException e) {
            LOG.warn("Osvježavanje stanja kontejnera nije uspjelo", e);
        }
    }

    /** Zadnje poznato stanje servisa; null dok nije osvježeno ili kad je node nedostupan. */
    public Running running(String svc) {
        return byService.get(svc);
    }

    /**
     * Kontejneri noda iz uzorka metrika ({@code @ps} kolektora {@code spaas-metrics}); {@code ts} je trenutak prijema
     * po satu kontrolera (ne sat noda). Dok je zadnji takav uzorak mlađi od {@link #FEED_FRESH}, {@link #refresh} na tom
     * nodeu ne pokreće {@code docker ps}. Pozivatelj ne hrani zauzet node (kao {@link #refresh}) ni uzorak s
     * {@code @err ps}. Servisi noda iz zadnjeg osvježavanja odmah dobivaju novo stanje, ali samo dok je HEAD isti kao
     * pri tom osvježavanju (inače, npr. nakon premještanja servisa, čeka se sljedeći {@link #refresh}).
     */
    public void feed(String node, List<net.slavus.spaas.metrics.Sample.Ps> ps, long ts) {
        Map<String, int[]> projects = new HashMap<>();
        for (net.slavus.spaas.metrics.Sample.Ps p : ps) {
            if (p.project() == null) continue;
            int[] c = projects.computeIfAbsent(p.project(), k -> new int[2]);
            c[1]++;
            if ("running".equals(p.state())) c[0]++;
        }
        Fed before = fed.get(node);
        if (before != null && before.ts() > ts) return;
        fed.put(node, new Fed(ts, projects));
        List<ServiceSpec> specs = specsByNode.get(node);
        if (specs != null && java.util.Objects.equals(git.head(), specsHead)) apply(specs, projects);
    }

    /** Je li zadnji uzorak noda dovoljno svjež da zamijeni {@code docker ps}. */
    private Map<String, int[]> freshFeed(String node) {
        Fed f = fed.get(node);
        return f != null && clock.instant().getEpochSecond() - f.ts() < FEED_FRESH.toSeconds() ? f.projects() : null;
    }

    private void apply(List<ServiceSpec> specs, Map<String, int[]> projects) {
        for (ServiceSpec s : specs) {
            int[] c = projects.getOrDefault(project(s), new int[2]);
            byService.put(s.name(), new Running(c[0], c[1]));
        }
    }

    /**
     * Jedan {@code docker ps} po nodeu koji ima servise i nije zauzet, osim nodeova sa svježim uzorkom metrika
     * ({@link #feed}); kad uzorci prestanu stizati, nakon {@link #FEED_FRESH} opet radi {@code docker ps}.
     */
    public void refresh() {
        String head = git.head();
        ClusterState state = ClusterState.load(git);
        Map<String, List<ServiceSpec>> byNode = new TreeMap<>();
        state.services().values().stream()
                .filter(s -> s.node() != null)
                .forEach(s -> byNode.computeIfAbsent(s.node(), k -> new java.util.ArrayList<>()).add(s));
        specsByNode = Map.copyOf(byNode);
        specsHead = head;
        fed.keySet().retainAll(state.nodes().keySet());
        byService.keySet().retainAll(state.services().keySet());
        state.services().values().stream().filter(s -> s.node() == null).forEach(s -> byService.remove(s.name()));
        byNode.forEach((node, specs) -> {
            if (nodeOps.busy(node).isPresent()) {
                return;
            }
            Map<String, int[]> fresh = freshFeed(node);
            if (fresh != null) {
                apply(specs, fresh);
                return;
            }
            try {
                apply(specs, projects(node));
            } catch (RuntimeException e) {
                LOG.debugf("Stanje kontejnera na nodeu %s nije dostupno: %s", node, e.getMessage());
                specs.forEach(s -> byService.remove(s.name()));
            }
        });
    }

    /** Isto ime projekta kao {@link ComposeCmd}: izvorni projekt samo dok je servis neusklađen, inače ime servisa. */
    private static String project(ServiceSpec s) {
        return ComposeCmd.isAdopted(s) ? s.adoption().project() : s.name();
    }

    /** projekt → {radi, ukupno} */
    private Map<String, int[]> projects(String node) {
        try (NodeExecutor ex = executors.forNode(node)) {
            ExecResult r = ex.exec("docker ps -a --format json", PS_TIMEOUT);
            if (!r.ok()) {
                throw new IllegalStateException("docker ps: izlaz " + r.exitCode());
            }
            Map<String, int[]> out = new HashMap<>();
            for (String line : r.stdout().split("\\R")) {
                if (line.isBlank()) continue;
                com.fasterxml.jackson.databind.JsonNode n;
                try {
                    n = JSON.readTree(line);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("Neispravan izlaz docker ps", e);
                }
                Matcher m = PROJECT.matcher(n.path("Labels").asText(""));
                if (!m.find()) continue;
                int[] c = out.computeIfAbsent(m.group(1), k -> new int[2]);
                c[1]++;
                if ("running".equals(n.path("State").asText(""))) c[0]++;
            }
            return out;
        }
    }
}
