package net.slavus.spaas.adopt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.api.dto.NodeSummary;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.wg.WireguardService;
import org.jboss.logging.Logger;

/** Dodavanje noda u repo i čitanje popisa nodeova. */
@ApplicationScoped
public class NodeService {

    static final String AUDIT_ACTION = "node dodan";
    static final String AUDIT_BASE_PATH = "osnovna putanja noda promijenjena";
    static final String AUDIT_REMOVE = "node uklonjen";
    static final String AUDIT_EDGE_SYNC_FAILED = "WireGuard edge nije sinkroniziran";
    private static final Logger LOG = Logger.getLogger(NodeService.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Inject
    GitStore git;

    @Inject
    NodeExecutors executors;

    @Inject
    Audit audit;

    @Inject
    BackupInstaller backupInstaller;

    @Inject
    WireguardService wireguard;

    private volatile MemoryCache memory;

    /** Popis nodeova; memorija nedostupnog noda je null, a popis se uvijek vraća. */
    public List<NodeSummary> list() {
        ClusterState state = ClusterState.load(git);
        String edge = state.cluster().edgeNode();
        Map<String, Memory> mem = memory().get(List.copyOf(state.nodes().keySet()));
        return state.nodes().keySet().stream().map(name -> {
            NodeConfig n = state.nodes().get(name);
            List<String> services = state.services().entrySet().stream()
                    .filter(e -> name.equals(e.getValue().node())).map(Map.Entry::getKey).sorted().toList();
            Memory m = mem.getOrDefault(name, Memory.UNKNOWN);
            return new NodeSummary(name, n.address(), name.equals(edge), n.basePath(), services, m.totalMb(),
                    m.availableMb());
        }).toList();
    }

    private MemoryCache memory() {
        MemoryCache m = memory;
        if (m == null) {
            synchronized (this) {
                if (memory == null) {
                    memory = new MemoryCache(executors::forNode, Clock.systemUTC());
                }
                m = memory;
            }
        }
        return m;
    }

    /** Memorija noda u MB iz {@code /proc/meminfo}; {@link #UNKNOWN} (null, null) kad se ne može pročitati. */
    public record Memory(Long totalMb, Long availableMb) {

        public static final Memory UNKNOWN = new Memory(null, null);

        static Memory parse(String meminfo) {
            Long total = null;
            Long available = null;
            for (String line : meminfo.split("\n")) {
                String[] parts = line.strip().split("\\s+");
                if (parts.length < 2) {
                    continue;
                }
                try {
                    long mb = Long.parseLong(parts[1]) / 1024;
                    if (parts[0].equals("MemTotal:")) {
                        total = mb;
                    } else if (parts[0].equals("MemAvailable:")) {
                        available = mb;
                    }
                } catch (NumberFormatException e) {
                    // redak bez broja
                }
            }
            return total == null || available == null ? UNKNOWN : new Memory(total, available);
        }
    }

    /**
     * Memorija nodeova s kešom od 5 minuta po nodeu. Nodeovi se čitaju usporedno; nedostupan node (i neuspjelo
     * čitanje) daje {@link Memory#UNKNOWN}, koji se također kešira da popis ne čeka svaki put na isti timeout.
     */
    static final class MemoryCache {

        static final Duration TTL = Duration.ofMinutes(5);
        private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

        private record Entry(Memory memory, Instant at) {}

        private final java.util.function.Function<String, NodeExecutor> executors;
        private final Clock clock;
        private final Map<String, Entry> cache = new ConcurrentHashMap<>();

        MemoryCache(java.util.function.Function<String, NodeExecutor> executors, Clock clock) {
            this.executors = executors;
            this.clock = clock;
        }

        Map<String, Memory> get(List<String> nodes) {
            Instant now = clock.instant();
            Map<String, Memory> out = new ConcurrentHashMap<>();
            List<String> stale = new ArrayList<>();
            for (String n : nodes) {
                Entry e = cache.get(n);
                if (e != null && e.at().plus(TTL).isAfter(now)) {
                    out.put(n, e.memory());
                } else {
                    stale.add(n);
                }
            }
            if (!stale.isEmpty()) {
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    for (String n : stale) {
                        pool.submit(() -> {
                            Memory m = read(n);
                            cache.put(n, new Entry(m, now));
                            out.put(n, m);
                        });
                    }
                }
            }
            return out;
        }

        private Memory read(String node) {
            try (NodeExecutor ex = executors.apply(node)) {
                ExecResult r = ex.exec("cat /proc/meminfo", READ_TIMEOUT);
                return r.ok() ? Memory.parse(r.stdout()) : Memory.UNKNOWN;
            } catch (RuntimeException e) {
                LOG.debugf(e, "Memorija noda %s nije pročitana", node);
                return Memory.UNKNOWN;
            }
        }
    }

    public DiscoveryReport discover(String name) {
        ClusterState state = ClusterState.load(git);
        NodeConfig node = state.nodes().get(name);
        if (node == null) {
            throw new NotFoundException();
        }
        try (NodeExecutor ex = executors.forNode(name)) {
            return NodeDiscovery.discover(ex, exclusionsFor(state, name, node));
        }
    }

    /** Spaasovi projekti na nodeu: kontroler (HOSTNAME je ID njegova kontejnera), provjere vraćanja, spaas-*. */
    static DiscoveryExclusions exclusionsFor(ClusterState state, String name, NodeConfig node) {
        Set<String> managed = state.services().entrySet().stream()
                .filter(e -> name.equals(e.getValue().node())).map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toSet());
        return new DiscoveryExclusions(managed, node.basePath(), System.getenv("HOSTNAME"));
    }

    /** @return hash commita */
    public String add(AddNodeRequest r, String author) {
        if (r == null) {
            throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        }
        ServiceName.validate(r.name());
        require(r.address(), "adresa");
        require(r.hostKey(), "otisak host ključa");
        String basePath = r.basePath();
        if (basePath == null || basePath.isBlank() || !basePath.startsWith("/")
                || List.of(basePath.split("/")).contains("..")) {
            throw new IllegalArgumentException("Osnovna putanja mora biti apsolutna i ne smije sadržavati '..': "
                    + basePath);
        }
        int port = r.port() == null ? 22 : r.port();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Neispravan SSH port: " + port);
        }
        String user = r.user() == null || r.user().isBlank() ? "root" : r.user();
        NodeConfig node = new NodeConfig(r.name(), r.address(), port, user, r.hostKey(), null,
                r.labels() == null || r.labels().isEmpty() ? null : r.labels(), null, NodeConfig.Mode.SSH, basePath);

        String added = RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (ClusterState.load(git).nodes().containsKey(r.name())) {
                throw new IllegalArgumentException("Node već postoji: " + r.name());
            }
            checkConnection(node);
            String oldHead = git.head();
            String commit = CommitPush.run(git, oldHead, Map.of(RepoPaths.nodeYml(r.name()), RepoYaml.write(node)),
                    Set.of(), "nodeovi: dodan " + r.name(), author);
            audit.record(author, AUDIT_ACTION, r.name());
            return commit;
        });
        // spaas-node i vjerodajnice backupa; greška ne ruši dodavanje (bilježi je instalater)
        backupInstaller.installNode(r.name());
        return added;
    }

    /**
     * Nova osnovna putanja noda (npr. {@code /apps} za postojeći server). Dopuštena samo dok na nodeu nema
     * upravljanih servisa ni servisa u usklađivanju (njihovi direktoriji su ispod stare putanje), a na edge nodeu i
     * dok Caddy nije preuzet.
     *
     * @return hash commita
     * @throws ValidationException NODE_HAS_SERVICES, CADDY_TAKEN_OVER
     */
    public String updateBasePath(String name, String basePath, String author) {
        ServiceName.validate(name);
        if (!InitCommand.isValidBasePath(basePath)) {
            throw new IllegalArgumentException("Osnovna putanja mora biti apsolutna, bez '..' i ne smije biti '/': "
                    + basePath);
        }
        String path = basePath.replaceAll("/+$", "");
        String changed = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig n = state.nodes().get(name);
            if (n == null) {
                throw new NotFoundException();
            }
            List<String> blocking = state.services().values().stream()
                    .filter(s -> name.equals(s.node()) && s.isRouted()).map(ServiceSpec::name).sorted().toList();
            if (!blocking.isEmpty()) {
                throw new ValidationException(List.of(new Violation("NODE_HAS_SERVICES", null,
                        "Osnovna putanja se ne može mijenjati dok na nodeu " + name + " ima upravljanih servisa: "
                                + String.join(", ", blocking))));
            }
            if (name.equals(state.cluster().edgeNode()) && state.cluster().caddy() != null
                    && state.cluster().caddy().takenOver()) {
                throw new ValidationException(List.of(new Violation("CADDY_TAKEN_OVER", null,
                        "Osnovna putanja edge noda se ne može mijenjati nakon preuzimanja Caddyja")));
            }
            byte[] raw = git.read(RepoPaths.nodeYml(name)).orElseThrow();
            ObjectNode yml = RepoYaml.read(raw, ObjectNode.class);
            yml.put("basePath", path);
            String commit = CommitPush.run(git, git.head(), Map.of(RepoPaths.nodeYml(name), RepoYaml.write(yml)),
                    Set.of(), "nodeovi: " + name + " osnovna putanja " + path, author);
            audit.record(author, AUDIT_BASE_PATH, name + " " + path);
            return commit;
        });
        // SPAAS_BASE u .env spaas-nodea prati novu osnovnu putanju
        backupInstaller.installNode(name);
        return changed;
    }

    /** Rezultat uklanjanja; {@code warning} nije null kad peer nije maknut s edgea. */
    public record RemoveResult(String commit, String warning) {}

    /**
     * Uklanja node iz repoa jednim commitom: {@code nodes/<n>.yml}, javni WireGuard ključ i vjerodajnice backup cilja
     * noda. Nakon commita peer se miče s edgea ({@code syncconf}); greška te sinkronizacije ne poništava uklanjanje,
     * nego se vraća kao upozorenje i bilježi u audit (sljedeća sinkronizacija edgea je ispravlja).
     *
     * @throws ValidationException NODE_IS_EDGE, NODE_HAS_SERVICES (bilo koji servis s {@code node: <n>}, i nepreuzet)
     */
    public RemoveResult remove(String name, String author) {
        ServiceName.validate(name);
        String removed = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (!state.nodes().containsKey(name)) {
                throw new NotFoundException();
            }
            if (name.equals(state.cluster().edgeNode())) {
                throw new ValidationException(List.of(new Violation("NODE_IS_EDGE", null,
                        "Edge node " + name + " se ne može ukloniti")));
            }
            List<String> services = state.services().values().stream()
                    .filter(s -> name.equals(s.node())).map(ServiceSpec::name).sorted().toList();
            if (!services.isEmpty()) {
                throw new ValidationException(List.of(new Violation("NODE_HAS_SERVICES", null,
                        "Node " + name + " se ne može ukloniti dok na njemu ima servisa: "
                                + String.join(", ", services))));
            }
            Set<String> deletes = new LinkedHashSet<>();
            deletes.add(RepoPaths.nodeYml(name));
            for (String path : List.of(RepoPaths.wgPeer(name), RepoPaths.nodeBackupCreds(name))) {
                if (git.read(path).isPresent()) deletes.add(path);
            }
            String commit = CommitPush.run(git, git.head(), Map.of(), deletes, "nodeovi: uklonjen " + name, author);
            audit.record(author, AUDIT_REMOVE, name);
            return commit;
        });
        try {
            wireguard.removeNode(name);
            return new RemoveResult(removed, null);
        } catch (RuntimeException e) {
            LOG.warnf(e, "Uklanjanje peera %s s edgea nije uspjelo", name);
            String warning = "Node je uklonjen, ali peer nije maknut s edgea: " + e.getMessage();
            audit.record(author, AUDIT_EDGE_SYNC_FAILED, name + ": " + e.getMessage());
            return new RemoveResult(removed, warning);
        }
    }

    private void checkConnection(NodeConfig node) {
        ExecResult res;
        try (NodeExecutor ex = executors.forConfig(node)) {
            res = ex.exec("docker version --format '{{.Server.Version}}'", TIMEOUT);
        } catch (HostKeyMismatchException e) {
            throw new IllegalArgumentException("Otisak host ključa ne odgovara: očekivano " + e.expected()
                    + ", dobiveno " + e.actual(), e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Povezivanje na node " + node.name() + " nije uspjelo: "
                    + e.getMessage(), e);
        }
        if (!res.ok()) {
            throw new IllegalArgumentException("Docker nije dostupan na nodeu " + node.name() + ": "
                    + res.stderr().strip());
        }
    }

    private static void require(String v, String what) {
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Nedostaje " + what);
        }
    }
}
