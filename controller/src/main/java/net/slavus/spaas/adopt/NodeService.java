package net.slavus.spaas.adopt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.api.dto.NodeSummary;
import net.slavus.spaas.auth.Audit;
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
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.NodeRemoved;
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
    static final String AUDIT_SCHEDULABLE_OFF = "node: smještaj novih servisa isključen";
    static final String AUDIT_SCHEDULABLE_ON = "node: smještaj novih servisa uključen";
    static final String AUDIT_REMOVE ="node uklonjen";
    static final String AUDIT_EDGE_SYNC_FAILED = "WireGuard gateway nije sinkroniziran";
    private static final Logger LOG = Logger.getLogger(NodeService.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Inject
    GitStore git;

    @Inject
    NodeExecutors executors;

    @Inject
    Audit audit;

    @Inject
    WireguardService wireguard;

    @Inject
    NodeOps nodeOps;

    /** Stanje kontrolera po nodeu koje uklanjanje briše (ojačavanje, profil, ažuriranja OS-a, keševi). */
    @Inject
    @io.quarkus.arc.All
    List<NodeRemoved> removedListeners;

    /** Zadnji uzorci metrika: dok su svježi, RAM noda je iz njih (bez SSH-a). */
    @Inject
    net.slavus.spaas.metrics.LatestMetrics latestMetrics;

    private volatile MemoryCache memory;

    /**
     * Popis nodeova. Memorija je iz keša (osvježava se u pozadini) i null dok nije pročitana ili kad node nije dostupan;
     * popis nikad ne čeka SSH.
     */
    public List<NodeSummary> list() {
        ClusterState state = ClusterState.load(git);
        String edge = state.cluster().edgeNode();
        Map<String, Memory> mem = memory().snapshot(List.copyOf(state.nodes().keySet()));
        return state.nodes().keySet().stream().map(name -> {
            NodeConfig n = state.nodes().get(name);
            List<String> services = state.services().entrySet().stream()
                    .filter(e -> name.equals(e.getValue().node())).map(Map.Entry::getKey).sorted().toList();
            Memory m = mem.getOrDefault(name, Memory.UNKNOWN);
            return NodeSummary.of(name, n, name.equals(edge), services, m.totalMb(), m.availableMb());
        }).toList();
    }

    /** RAM noda iz keša /proc/meminfo (bez čekanja SSH-a); null dok nije pročitan. */
    public Long cachedMemTotalMb(String node) {
        return memory().peek(node).totalMb();
    }

    /** Ukupni i slobodni RAM noda iz keša /proc/meminfo (bez čekanja SSH-a); {@link Memory#UNKNOWN} dok nije pročitan. */
    public Memory cachedMemory(String node) {
        return memory().peek(node);
    }

    private MemoryCache memory() {
        MemoryCache m = memory;
        if (m == null) {
            synchronized (this) {
                if (memory == null) {
                    MemoryCache c = new MemoryCache(executors::forNode, Clock.systemUTC(),
                            Executors.newVirtualThreadPerTaskExecutor(), 16, Duration.ofSeconds(60));
                    if (latestMetrics != null) {
                        c.fromSamples = n -> MemoryCache.fromSample(latestMetrics.node(n), Clock.systemUTC());
                    }
                    memory = c;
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
     * Memorija nodeova u pozadini. {@link #snapshot} nikad ne čeka SSH: vraća keš (nepoznato je {@link Memory#UNKNOWN}),
     * izbacuje nodeove kojih više nema i pokreće osvježavanje zastarjelih. Uspješno čitanje vrijedi 5 minuta, neuspjelo
     * 30 sekundi. Čita se najviše {@code maxConcurrent} nodeova odjednom, isti node se ne čita dvaput istodobno, a
     * čitanje koje ne započne do roka skupine preskače se (sljedeći popis ga ponovno pokreće).
     */
    static final class MemoryCache {

        static final Duration TTL = Duration.ofMinutes(5);
        static final Duration FAILURE_TTL = Duration.ofSeconds(30);
        /** Uzorak metrika zamjenjuje čitanje {@code /proc/meminfo} dok je mlađi od ovoga. */
        static final Duration SAMPLE_FRESH = Duration.ofMinutes(3);

        /** Memorija u MB iz zadnjeg uzorka noda kad je svjež i ima RAM; inače prazno. */
        static Optional<Memory> fromSample(Optional<net.slavus.spaas.metrics.LatestMetrics.NodeNow> now, Clock clock) {
            return now.filter(n -> n.memTotal() > 0 && n.memAvailable() >= 0
                            && clock.instant().getEpochSecond() - n.receivedAt() < SAMPLE_FRESH.toSeconds())
                    .map(n -> new Memory(n.memTotal() / (1024 * 1024), n.memAvailable() / (1024 * 1024)));
        }

        private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

        private record Entry(Memory memory, Instant expires) {}

        private final java.util.function.Function<String, NodeExecutor> executors;
        private final Clock clock;
        private final ExecutorService runner;
        private final Semaphore permits;
        private final Duration batchDeadline;
        private final Map<String, Entry> cache = new ConcurrentHashMap<>();
        private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

        MemoryCache(java.util.function.Function<String, NodeExecutor> executors, Clock clock, ExecutorService runner,
                int maxConcurrent, Duration batchDeadline) {
            this.executors = executors;
            this.clock = clock;
            this.runner = runner;
            this.permits = new Semaphore(maxConcurrent);
            this.batchDeadline = batchDeadline;
        }

        /**
         * Memorija iz svježeg uzorka metrika (mlađeg od {@link #SAMPLE_FRESH}); dok je ima, {@code /proc/meminfo} se
         * ne čita preko SSH-a.
         */
        volatile java.util.function.Function<String, Optional<Memory>> fromSamples = n -> Optional.empty();

        /** Keširana memorija zadanih nodeova, bez čekanja; zastarjele osvježava u pozadini. */
        Map<String, Memory> snapshot(List<String> nodes) {
            cache.keySet().retainAll(Set.copyOf(nodes));
            Map<String, Memory> out = new LinkedHashMap<>();
            List<String> stale = new ArrayList<>();
            for (String n : nodes) {
                Optional<Memory> sampled = fromSamples.apply(n);
                if (sampled.isPresent()) {
                    out.put(n, sampled.get());
                    continue;
                }
                Entry e = cache.get(n);
                out.put(n, e == null ? Memory.UNKNOWN : e.memory());
                stale.add(n);
            }
            refresh(stale);
            return out;
        }

        /** Keširana memorija jednog noda (i istekla), bez osvježavanja i bez izbacivanja ostalih nodeova. */
        Memory peek(String node) {
            Optional<Memory> sampled = fromSamples.apply(node);
            if (sampled.isPresent()) return sampled.get();
            Entry e = cache.get(node);
            return e == null ? Memory.UNKNOWN : e.memory();
        }

        Set<String> cachedNodes() {
            return Set.copyOf(cache.keySet());
        }

        /** Uklonjeni node: keširana memorija se odbacuje. */
        void forget(String node) {
            cache.remove(node);
        }

        /** Pokreće čitanje zastarjelih nodeova koji se već ne čitaju; budućnost završava kad ova skupina završi. */
        CompletableFuture<Void> refresh(List<String> nodes) {
            Instant now = clock.instant();
            long deadline = System.nanoTime() + batchDeadline.toNanos();
            List<CompletableFuture<Void>> started = new ArrayList<>();
            for (String n : nodes) {
                Entry e = cache.get(n);
                if ((e != null && e.expires().isAfter(now)) || !inFlight.add(n)) {
                    continue;
                }
                started.add(CompletableFuture.runAsync(() -> {
                    try {
                        read(n, deadline);
                    } finally {
                        inFlight.remove(n);
                    }
                }, runner));
            }
            return CompletableFuture.allOf(started.toArray(CompletableFuture[]::new));
        }

        private void read(String node, long deadline) {
            try {
                if (!permits.tryAcquire(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    return; // rok skupine je prošao: bez upisa, sljedeći popis pokušava ponovno
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Memory m = fetch(node);
                Duration ttl = m == Memory.UNKNOWN ? FAILURE_TTL : TTL;
                cache.put(node, new Entry(m, clock.instant().plus(ttl)));
            } finally {
                permits.release();
            }
        }

        private Memory fetch(String node) {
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

    /**
     * Dodavanje već pripremljenog noda ({@code mode: existing}; ključ {@code spaas-control} je na nodeu, npr.
     * preuzeti server ili dev stack): provjera veze i commit {@code nodes/<n>.yml} bez {@code origin}. Instalaciju
     * {@code spaas-node} pozivatelj pokreće kao posao ({@code BackupInstallJobs}). Novi node kroz čarobnjak ide kroz
     * {@code provision.ProvisionService}.
     *
     * @return hash commita
     */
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

        return RepoLock.run(() -> {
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
    }

    /**
     * Cordon: {@code value=false} isključuje node iz preporuke smještaja novih servisa ({@code schedulable: false} u
     * {@code nodes/<n>.yml}), {@code true} vraća zadano (ključ se briše). Postojeći servisi ostaju gdje jesu.
     *
     * @return hash commita
     */
    public String setSchedulable(String name, boolean value, String author) {
        ServiceName.validate(name);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (!ClusterState.load(git).nodes().containsKey(name)) {
                throw new NotFoundException();
            }
            ObjectNode yml = RepoYaml.read(git.read(RepoPaths.nodeYml(name)).orElseThrow(), ObjectNode.class);
            if (value) {
                yml.remove("schedulable");
            } else {
                yml.put("schedulable", false);
            }
            String commit = CommitPush.run(git, git.head(), Map.of(RepoPaths.nodeYml(name), RepoYaml.write(yml)),
                    Set.of(), "nodeovi: " + name + (value ? " prima nove servise" : " ne prima nove servise"), author);
            audit.record(author, value ? AUDIT_SCHEDULABLE_ON : AUDIT_SCHEDULABLE_OFF, name);
            return commit;
        });
    }

    /**
     * Nova osnovna putanja noda (npr. {@code /apps} za postojeći server). Dopuštena samo dok na nodeu nema
     * upravljanih servisa ni servisa u usklađivanju (njihovi direktoriji su ispod stare putanje), a na edge nodeu i
     * dok Caddy nije preuzet. {@code SPAAS_BASE} u {@code .env} spaas-nodea pozivatelj osvježava poslom
     * ({@code BackupInstallJobs}).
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
        return RepoLock.run(() -> {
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
                        "Osnovna putanja gatewaya se ne može mijenjati nakon preuzimanja Caddyja")));
            }
            byte[] raw = git.read(RepoPaths.nodeYml(name)).orElseThrow();
            ObjectNode yml = RepoYaml.read(raw, ObjectNode.class);
            yml.put("basePath", path);
            String commit = CommitPush.run(git, git.head(), Map.of(RepoPaths.nodeYml(name), RepoYaml.write(yml)),
                    Set.of(), "nodeovi: " + name + " osnovna putanja " + path, author);
            audit.record(author, AUDIT_BASE_PATH, name + " " + path);
            return commit;
        });
    }

    /** Rezultat uklanjanja; {@code warning} nije null kad peer nije maknut s edgea. */
    public record RemoveResult(String commit, String warning) {}

    /**
     * Uklanja node iz repoa jednim commitom: {@code nodes/<n>.yml}, javni WireGuard ključ i vjerodajnice backup cilja
     * noda. Nakon commita peer se miče s edgea ({@code syncconf}); greška te sinkronizacije ne poništava uklanjanje,
     * nego se vraća kao upozorenje i bilježi u audit (sljedeća sinkronizacija edgea je ispravlja).
     *
     * <p>Uklanjanje drži node ({@link NodeOps}): dok na njemu radi druga operacija (priprema, ojačavanje, ažuriranje,
     * vraćanje...) odbija se s 409 NODE_BUSY. Nakon commita se briše stanje kontrolera vezano uz node
     * ({@link NodeRemoved}: ojačavanje, provjera profila, ažuriranja OS-a i otvoreni planovi restarta, keševi), pa node
     * dodan ponovno pod istim imenom kreće čist.
     *
     * @throws ValidationException NODE_IS_EDGE, NODE_HAS_SERVICES (bilo koji servis s {@code node: <n>}, i nepreuzet)
     * @throws net.slavus.spaas.node.NodeBusyException dok na nodeu radi druga operacija
     */
    public RemoveResult remove(String name, String author) {
        ServiceName.validate(name);
        nodeOps.claimWaiting(name, "uklanjanje noda");
        try {
            return removeHeld(name, author);
        } finally {
            nodeOps.release(name);
        }
    }

    private RemoveResult removeHeld(String name, String author) {
        ClusterState[] before = {null};
        String removed = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (!state.nodes().containsKey(name)) {
                throw new NotFoundException();
            }
            if (name.equals(state.cluster().edgeNode())) {
                throw new ValidationException(List.of(new Violation("NODE_IS_EDGE", null,
                        "Gateway " + name + " se ne može ukloniti")));
            }
            if (state.cluster().networkMigration() != null) {
                // node je u planu prijelaza (pending/done): uklanjanje usred prijelaza bi zaustavilo i nastavak i povratak
                throw new net.slavus.spaas.node.NodeBusyException(name, "prebacivanje mreže na "
                        + state.cluster().networkMigration().to() + " (dovrši ga ili vrati prije uklanjanja noda)");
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
            for (String path : List.of(RepoPaths.wgPeer(name), RepoPaths.nodeBackupCreds(name),
                    RepoPaths.agentKey(name))) {
                if (git.read(path).isPresent()) deletes.add(path);
            }
            Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
            if (state.cluster().swarmSettings().isMember(name)) {
                ObjectNode cluster = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
                net.slavus.spaas.net.SwarmMembership.set(cluster, name, false);
                writes.put(RepoPaths.clusterYml(), RepoYaml.write(cluster));
            }
            before[0] = state;
            String commit = CommitPush.run(git, git.head(), writes, deletes, "nodeovi: uklonjen " + name, author);
            audit.record(author, AUDIT_REMOVE, name);
            return commit;
        });
        for (NodeRemoved r : removedListeners) {
            try {
                r.forget(name);
            } catch (RuntimeException e) {
                LOG.warnf(e, "Stanje uklonjenog noda %s nije obrisano (%s)", name, r.getClass().getSimpleName());
            }
        }
        if (memory != null) memory.forget(name);
        // Swarm: node napušta swarm, a manager ga briše s popisa (nedostupan node: samo s managera)
        String swarmWarning = null;
        ClusterState s = before[0];
        if (s != null && s.cluster().swarmSettings().clusterId() != null && s.nodes().get(name) != null
                && !name.equals(s.cluster().edgeNode())) {
            swarmWarning = net.slavus.spaas.net.SwarmMembership.remove(executors, s, s.nodes().get(name));
            if (swarmWarning != null) LOG.warnf("Uklanjanje noda %s iz swarma: %s", name, swarmWarning);
        }
        try {
            wireguard.removeNode(name);
            return new RemoveResult(removed, swarmWarning == null ? null
                    : "Node je uklonjen, ali swarm nije očišćen: " + swarmWarning);
        } catch (RuntimeException e) {
            LOG.warnf(e, "Uklanjanje peera %s s gatewaya nije uspjelo", name);
            String warning = "Node je uklonjen, ali peer nije maknut s gatewaya: " + e.getMessage();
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
