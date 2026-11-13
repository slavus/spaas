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
import net.slavus.spaas.agent.DockerEvent;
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
 * noda je iz njih i zaseban {@code docker ps} otpada; bez svježeg uzorka 3 min opet radi {@code docker ps}. U agent
 * načinu događaji kontejnera ({@link #apply(String, DockerEvent)}) mijenjaju to stanje odmah, između uzoraka.
 */
@ApplicationScoped
public class ContainerStatusCache {

    /**
     * Broj kontejnera koji rade i svih kontejnera (i zaustavljenih) servisa te kontejnera koji rade, a healthcheck
     * ih javlja kao {@code unhealthy} (samo iz događaja agenta, {@link #apply(String, DockerEvent)}; inače 0).
     */
    public record Running(int up, int total, int unhealthy) {

        public Running(int up, int total) {
            this(up, total, 0);
        }
    }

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

    /** Kontejner iz uzorka ili događaja: projekt, radi li i zadnje zdravlje iz događaja (null: nepoznato). */
    private record Ctr(String project, boolean running, String health) {}

    /** Kontejneri noda (ključ: kratki ID) iz zadnjeg uzorka metrika i događaja nakon njega; ts je prijem uzorka. */
    private record Fed(long ts, Map<String, Ctr> containers) {

        /** projekt → {radi, ukupno, unhealthy} */
        Map<String, int[]> projects() {
            Map<String, int[]> out = new HashMap<>();
            for (Ctr c : containers.values()) {
                if (c.project() == null) continue;
                int[] n = out.computeIfAbsent(c.project(), k -> new int[3]);
                n[1]++;
                if (c.running()) {
                    n[0]++;
                    if ("unhealthy".equals(c.health())) n[2]++;
                }
            }
            return out;
        }
    }

    /** Kratki ID kontejnera ({@code docker ps}); događaji nose puni. */
    private static String shortId(String id) {
        return id == null ? null : id.length() > 12 ? id.substring(0, 12) : id;
    }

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

    /** Način postavljanja: bez repoa nema što osvježiti (null izvan CDI-ja). */
    @Inject
    net.slavus.spaas.setup.SetupState setup;

    @Scheduled(every = "60s", delayed = "20s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledRefresh() {
        if (setup != null && setup.required()) return;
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
        Fed now = fed.compute(node, (k, before) -> {
            if (before != null && before.ts() > ts) return before;
            Map<String, Ctr> containers = new HashMap<>();
            for (net.slavus.spaas.metrics.Sample.Ps p : ps) {
                if (p.project() == null) continue;
                String id = shortId(p.id());
                boolean running = "running".equals(p.state());
                // docker ps ne daje zdravlje: ostaje ono iz zadnjeg događaja istog kontejnera koji još radi
                Ctr old = before == null ? null : before.containers().get(id);
                containers.put(id, new Ctr(p.project(), running, running && old != null ? old.health() : null));
            }
            return new Fed(ts, containers);
        });
        if (now.ts() != ts) return;
        applyFed(node, now);
    }

    /**
     * Događaj kontejnera iz agenta ({@code start}, {@code die}, {@code oom}, {@code health_status}) mijenja stanje
     * noda iz zadnjeg uzorka, odmah. Bez uzorka noda (npr. odmah nakon pokretanja kontrolera) se zanemaruje: stanje
     * daje sljedeći uzorak ili {@code docker ps}. Svježinu uzorka događaj ne mijenja. Pozivatelj ne šalje događaje
     * zauzetog noda.
     */
    public void apply(String node, DockerEvent e) {
        String id = shortId(e.containerId());
        if (id == null) return;
        Fed now = fed.computeIfPresent(node, (k, before) -> {
            Map<String, Ctr> containers = new HashMap<>(before.containers());
            Ctr old = containers.get(id);
            String project = old != null ? old.project() : e.project();
            if (project == null) return before;
            Ctr updated = switch (e.action()) {
                case "start" -> new Ctr(project, true, null);
                case "die", "oom" -> new Ctr(project, false, null);
                case "health_status" -> old == null ? null : new Ctr(project, old.running(), e.health());
                default -> old;
            };
            if (updated == null || updated.equals(old)) return before;
            containers.put(id, updated);
            return new Fed(before.ts(), containers);
        });
        if (now != null) applyFed(node, now);
    }

    /** Servisi noda iz zadnjeg osvježavanja dobivaju stanje iz {@code f}, ali samo dok je HEAD isti. */
    private void applyFed(String node, Fed f) {
        List<ServiceSpec> specs = specsByNode.get(node);
        if (specs != null && java.util.Objects.equals(git.head(), specsHead)) apply(specs, f.projects());
    }

    /** Je li zadnji uzorak noda dovoljno svjež da zamijeni {@code docker ps}. */
    private Map<String, int[]> freshFeed(String node) {
        Fed f = fed.get(node);
        return f != null && clock.instant().getEpochSecond() - f.ts() < FEED_FRESH.toSeconds() ? f.projects() : null;
    }

    private void apply(List<ServiceSpec> specs, Map<String, int[]> projects) {
        for (ServiceSpec s : specs) {
            int[] c = projects.getOrDefault(project(s), new int[3]);
            byService.put(s.name(), new Running(c[0], c[1], c.length > 2 ? c[2] : 0));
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
