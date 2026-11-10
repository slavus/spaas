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

    @Inject
    public ContainerStatusCache(GitStore git, NodeExecutors executors, NodeOps nodeOps) {
        this.git = git;
        this.executors = executors;
        this.nodeOps = nodeOps;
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

    /** Jedan {@code docker ps} po nodeu koji ima servise i nije zauzet. */
    public void refresh() {
        ClusterState state = ClusterState.load(git);
        Map<String, List<ServiceSpec>> byNode = new TreeMap<>();
        state.services().values().stream()
                .filter(s -> s.node() != null)
                .forEach(s -> byNode.computeIfAbsent(s.node(), k -> new java.util.ArrayList<>()).add(s));
        byService.keySet().retainAll(state.services().keySet());
        state.services().values().stream().filter(s -> s.node() == null).forEach(s -> byService.remove(s.name()));
        byNode.forEach((node, specs) -> {
            if (nodeOps.busy(node).isPresent()) {
                return;
            }
            try {
                Map<String, int[]> projects = projects(node);
                for (ServiceSpec s : specs) {
                    int[] c = projects.getOrDefault(project(s), new int[2]);
                    byService.put(s.name(), new Running(c[0], c[1]));
                }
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
