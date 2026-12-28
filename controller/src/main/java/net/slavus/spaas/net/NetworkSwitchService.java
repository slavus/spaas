package net.slavus.spaas.net;

import tools.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.HttpsProbe;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.ClusterConfig.NetworkMigration;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Prebacivanje mreže klastera WireGuard ↔ Swarm overlay, node po node (spec 8, plan 9).
 *
 * <p><b>Prema Swarmu:</b> commit A ({@code network: swarm}, {@code networkMigration}, composeovi sa overlayem i
 * objavom na wg0, Caddyfile s dvostrukim upstreamima) → {@code swarm init} na edgeu i overlay → Caddy na overlayu
 * (spajanje bez rekreacije) i primjena Caddyfilea → za svaki node pod NodeOps: {@code join}, {@code up -d} servisa,
 * zdravlje kontejnera, dosezanje preko overlaya i HTTPS proba kroz edge, mali commit ({@code done}) → završni commit bez
 * {@code networkMigration}. Dok node nije u {@code done}, Caddy ima i wg upstream ({@code lb_policy first}), pa servis
 * ne pada ni kad overlay ne radi.
 *
 * <p><b>Prema WireGuardu</b> (i iz pola prijelaza): commit A ({@code network: wireguard}, composeovi bez overlaya,
 * Caddyfile s wg upstreamima, koji rade odmah jer objava na wg0 nikad ne nestaje) → primjena Caddyfilea → po nodeu
 * {@code up -d} pa {@code swarm leave} → edge: Caddy s overlaya, overlay se briše, {@code swarm leave --force} →
 * završni commit. Tuđi swarm (drugi ID) se nikad ne napušta.
 *
 * <p>Greška na nodeu zaustavlja posao; {@code failedNode} i {@code error} idu u commit, a pažnja
 * {@code network-switch-failed} nudi „Nastavi“ i „Vrati“. Nakon restarta kontrolera prijelaz se ne nastavlja sam
 * (pažnja {@code network-switch-interrupted}). Brave: NodeOps → RepoLock; RepoLock se nikad ne drži za SSH.
 */
@ApplicationScoped
public class NetworkSwitchService {

    static final String AUDIT = "mreža klastera";
    static final String KIND_FAILED = "network-switch-failed";
    static final String KIND_INTERRUPTED = "network-switch-interrupted";
    static final String KIND_TOKEN = "network-switch-token";
    /** Koliko posao čeka node koji drži druga operacija. */
    private static final Duration NODE_WAIT = Duration.ofMinutes(10);

    public record SwitchRequest(String to, String expectedHead, List<String> acceptRisks) {}

    /** {@code acceptRisks}: upozorenja provjere koja se pri nastavku ponovno prihvaćaju (kao pri pokretanju). */
    public record ResumeRequest(String expectedHead, List<String> acceptRisks) {}

    public record Started(String jobId) {}

    /** Stanje mreže za GUI: mreža iz gita, prijelaz u tijeku (ili null) i posao koji ga provodi (ili null). */
    public record Status(String head, String network, NetworkMigration migration, String jobId) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final NodeOps nodeOps;
    private final JobService jobs;
    private final Audit audit;
    private final ApplyState applyState;
    private final NetworkPreflight preflight;
    private final ServiceDeployer deployer;
    private final CaddyApplier caddy;
    private final EdgeCaddyChange edgeCaddy;
    private final Clock clock;
    /** HTTPS proba i dosezanje preko overlaya: pokušaji i razmak (testovi ih skraćuju). */
    int probeAttempts = 5;
    Duration probeDelay = Duration.ofSeconds(3);

    /** Neuspjela rotacija join tokena nakon prijelaza (pažnja dok se ne uspije), ili null. */
    private volatile String tokenWarning;

    /** Posao prebacivanja koji upravo radi (najviše jedan). */
    private volatile String runningJob;

    @Inject
    public NetworkSwitchService(GitStore git, NodeExecutors executors, NodeOps nodeOps, JobService jobs, Audit audit,
            ApplyState applyState, NetworkPreflight preflight) {
        this(git, executors, nodeOps, jobs, audit, applyState, preflight, new ServiceDeployer(), Clock.systemUTC());
    }

    public NetworkSwitchService(GitStore git, NodeExecutors executors, NodeOps nodeOps, JobService jobs, Audit audit,
            ApplyState applyState, NetworkPreflight preflight, ServiceDeployer deployer, Clock clock) {
        this.git = git;
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.jobs = jobs;
        this.audit = audit;
        this.applyState = applyState;
        this.preflight = preflight;
        this.deployer = deployer;
        this.clock = clock;
        this.caddy = new CaddyApplier(nodeOps);
        this.edgeCaddy = new EdgeCaddyChange(git, executors, audit, applyState, caddy, () -> null);
    }

    // ---------------------------------------------------------------- API

    public Status status() {
        record Snap(String head, ClusterConfig c) {}
        Snap s = RepoLock.run(() -> new Snap(git.head(), ClusterState.load(git).cluster()));
        String job = runningJob;
        return new Status(s.head(), s.c().network().yamlValue(), s.c().networkMigration(),
                job == null || job.isEmpty() ? null : job);
    }

    public NetworkPreflight.Preflight preflight(Network to) {
        if (to == null) throw invalid("NETWORK_INVALID", "Mreža mora biti wireguard ili swarm");
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        return preflight.check(state, to);
    }

    public static Network parse(String to) {
        if (to == null) return null;
        for (Network n : Network.values()) {
            if (n.yamlValue().equals(to)) return n;
        }
        return null;
    }

    /**
     * Pokreće prebacivanje na {@code to}; vraća id posla. Povratak na mrežu s koje je nedovršeni prijelaz krenuo
     * ({@code networkMigration.from}, npr. WireGuard iz pola prijelaza na Swarm) je dopušten iz svakog međustanja.
     *
     * @throws ConflictException zastarjeli {@code expectedHead}
     * @throws ValidationException 422: blokade provjere, neprihvaćen rizik ({@code RISK_NOT_ACCEPTED}), mreža već
     *     jest {@code to} ({@code NETWORK_UNCHANGED}), posao prebacivanja već radi ({@code MIGRATION_ACTIVE})
     */
    public String start(Network to, String expectedHead, List<String> acceptRisks, String user) {
        if (to == null) throw invalid("NETWORK_INVALID", "Mreža mora biti wireguard ili swarm");
        ClusterState before = RepoLock.run(() -> {
            if (!Objects.equals(git.head(), expectedHead)) throw new ConflictException(git.head());
            return ClusterState.load(git);
        });
        if (to == Network.SWARM) {
            net.slavus.spaas.caddy.CaddyExternalException.requireManaged(before.cluster(), "Prijelaz na Swarm");
        }
        NetworkMigration active = before.cluster().networkMigration();
        // povratak na mrežu s koje je nedovršeni prijelaz krenuo (najčešće WireGuard iz pola prijelaza na Swarm)
        boolean revert = active != null && to.yamlValue().equals(active.from());
        if (active != null && !revert) {
            throw invalid("MIGRATION_ACTIVE", "Prebacivanje mreže (" + active.from() + " → " + active.to()
                    + ") nije dovršeno: nastavi ga ili ga vrati na " + active.from());
        }
        if (!revert && before.cluster().network() == to) {
            throw invalid("NETWORK_UNCHANGED", "Klaster već koristi mrežu " + to.yamlValue());
        }
        Set<String> skip = checked(preflight.check(before, to), acceptRisks);

        claimRun();
        boolean handedOver = false;
        try {
            String commit = RepoLock.run(() -> {
                String head = edgeCaddy.sync(user);
                if (!Objects.equals(head, expectedHead)) throw new ConflictException(head);
                ClusterState state = ClusterState.load(git);
                if (!Objects.equals(state.cluster().networkMigration(), active)) throw new ConflictException(head);
                NetworkMigration m = new NetworkMigration(
                        revert ? active.to() : state.cluster().network().yamlValue(), to.yamlValue(),
                        NetworkPreflight.remoteNodes(state), List.of(), null, null, user, Instant.now(clock).toString());
                Map<String, byte[]> writes = switchWrites(state, to, m);
                return CommitPush.run(CommitSource.GUI, git, head, writes, Set.of(), "mreža: prijelaz na "
                        + to.yamlValue(), user);
            });
            audit.record(user, AUDIT, "prijelaz na " + to.yamlValue() + " (" + commit + ")");
            String id = startJob("Mreža: prijelaz na " + to.yamlValue(), user, skip);
            handedOver = true;
            return id;
        } finally {
            if (!handedOver) clearRun();
        }
    }

    /**
     * Blokade provjere (bez {@code MIGRATION_ACTIVE}: prijelaz u tijeku je ono što se pokreće ili nastavlja) odbijaju s
     * 422, a svako upozorenje mora biti u {@code acceptRisks} ({@code RISK_NOT_ACCEPTED}). Vraća nodeove koji se
     * preskaču: nedostupni pri prijelazu na WireGuard, uz prihvaćen rizik {@code NODE_UNREACHABLE}.
     */
    private static Set<String> checked(NetworkPreflight.Preflight pf, List<String> acceptRisks) {
        List<Violation> blockers = pf.blockers().stream().filter(p -> !"MIGRATION_ACTIVE".equals(p.code()))
                .map(p -> new Violation(p.code(), p.node(), p.message())).toList();
        if (!blockers.isEmpty()) throw new ValidationException(blockers);
        List<String> accepted = acceptRisks == null ? List.of() : acceptRisks;
        List<Violation> risks = pf.warnings().stream().filter(w -> !accepted.contains(w.code()))
                .map(w -> new Violation("RISK_NOT_ACCEPTED", w.node(), w.message() + " (prihvati rizik "
                        + w.code() + ")")).toList();
        if (!risks.isEmpty()) throw new ValidationException(risks);
        Set<String> skip = new java.util.TreeSet<>();
        pf.warnings().stream().filter(w -> "NODE_UNREACHABLE".equals(w.code()) && w.node() != null)
                .forEach(w -> skip.add(w.node()));
        return skip;
    }

    /**
     * Nastavlja prijelaz iz {@code networkMigration} (nakon greške ili restarta kontrolera); vraća id posla. Provjera
     * prije prebacivanja se ponavlja (stanje nodeova se moglo promijeniti), a njezina upozorenja treba ponovno
     * prihvatiti.
     */
    public String resume(String expectedHead, List<String> acceptRisks, String user) {
        ClusterState before = RepoLock.run(() -> {
            if (!Objects.equals(git.head(), expectedHead)) throw new ConflictException(git.head());
            return ClusterState.load(git);
        });
        NetworkMigration cur = before.cluster().networkMigration();
        if (cur == null) throw invalid("MIGRATION_NONE", "Nema prebacivanja mreže koje bi se nastavilo");
        Set<String> skip = checked(preflight.check(before, parse(cur.to())), acceptRisks);
        claimRun();
        boolean handedOver = false;
        try {
            NetworkMigration m = RepoLock.run(() -> {
                String head = edgeCaddy.sync(user);
                if (!Objects.equals(head, expectedHead)) throw new ConflictException(head);
                NetworkMigration now = ClusterState.load(git).cluster().networkMigration();
                if (!Objects.equals(now, cur)) throw new ConflictException(head);
                return now;
            });
            audit.record(user, AUDIT, "nastavak prijelaza na " + m.to());
            String id = startJob("Mreža: nastavak prijelaza na " + m.to(), user, skip);
            handedOver = true;
            return id;
        } finally {
            if (!handedOver) clearRun();
        }
    }

    /**
     * Pažnja klastera iz {@code networkMigration} u gitu kad posao ne radi: {@code network-switch-failed} (zapisana
     * greška noda) ili {@code network-switch-interrupted} (posao prekinut, npr. restart kontrolera; ne nastavlja se
     * sam).
     */
    public List<Attention> attention() {
        if (runningJob != null) return List.of();
        List<Attention> out = new ArrayList<>();
        // samo u memoriji: nakon restarta kontrolera upozorenje nestaje (token se ručno rotira na edgeu)
        String token = tokenWarning;
        if (token != null) {
            out.add(new Attention(KIND_TOKEN, "warn", "Prebacivanje na Swarm je dovršeno, ali worker join token"
                    + " nije rotiran (" + token + "); na gatewayu pokreni docker swarm join-token --rotate worker."));
        }
        NetworkMigration m = RepoLock.run(() -> ClusterState.load(git).cluster().networkMigration());
        if (m == null) return out;
        if (m.failedNode() != null) {
            out.add(new Attention(KIND_FAILED, "error", "Prebacivanje mreže na " + m.to() + " stalo je na nodeu "
                    + m.failedNode() + ": " + m.error() + ". Nastavi ili vrati na " + m.from() + " (Postavke → Klaster"
                    + " → Mreža)."));
        } else {
            out.add(new Attention(KIND_INTERRUPTED, "warn", "Prebacivanje mreže na " + m.to() + " je prekinuto"
                    + " (prebačeno " + m.done().size() + " od " + (m.done().size() + m.pending().size()) + " nodeova)."
                    + " Nastavi ili vrati na " + m.from() + " (Postavke → Klaster → Mreža)."));
        }
        return out;
    }

    // ---------------------------------------------------------------- commit A

    /**
     * Datoteke commita A: {@code cluster.yml} ({@code network}, {@code networkMigration}), prepisani composeovi i
     * Caddyfile za novo stanje. Servis koji bi prijelazom ispao iz Caddyfilea (compose koji se ne može prepisati u
     * ispravan oblik) odbija prijelaz, da nijedna ruta ne nestane.
     */
    Map<String, byte[]> switchWrites(ClusterState state, Network to, NetworkMigration m) {
        ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
        root.put("network", to.yamlValue());
        root.set("networkMigration", RepoYaml.read(RepoYaml.write(m), ObjectNode.class));
        byte[] clusterYml = RepoYaml.write(root);
        ClusterConfig next = RepoYaml.read(clusterYml, ClusterConfig.class);
        Map<String, byte[]> composes = NetworkRewrite.rewrite(state.withCluster(next), to);
        Map<String, byte[]> bySvc = new LinkedHashMap<>();
        composes.forEach((path, b) -> bySvc.put(path.split("/")[1], b));
        ClusterState after = state.withCluster(next).withComposes(bySvc);

        byte[] gitCaddyfile = git.read(RepoPaths.caddyfile(next)).orElse(null);
        EdgeCaddyChange.Rendered was = edgeCaddy.render(state, gitCaddyfile, new HashMap<>());
        EdgeCaddyChange.Rendered now = edgeCaddy.render(after, gitCaddyfile, new HashMap<>());
        List<String> lost = was.routable().stream().map(ServiceSpec::name)
                .filter(n -> now.routable().stream().noneMatch(s -> s.name().equals(n))).toList();
        if (!lost.isEmpty()) {
            throw invalid("COMPOSE_NOT_EDITABLE", "Prijelaz bi uklonio rute servisa " + String.join(", ", lost)
                    + " iz Caddyfilea (compose se ne može prepisati za mrežu " + to.yamlValue() + "); uredi ih na"
                    + " kartici Compose");
        }
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put(RepoPaths.clusterYml(), clusterYml);
        writes.putAll(composes);
        if (!Arrays.equals(gitCaddyfile, now.caddyfile())) writes.put(RepoPaths.caddyfile(next), now.caddyfile());
        return writes;
    }

    // ---------------------------------------------------------------- posao

    /** Zauzima jedino mjesto posla prebacivanja ({@code ""} dok posao nema id). */
    private synchronized void claimRun() {
        if (runningJob != null) {
            throw invalid("MIGRATION_ACTIVE", "Posao prebacivanja mreže već radi");
        }
        runningJob = "";
    }

    private synchronized void clearRun() {
        runningJob = null;
    }

    /** Id posla, osim kad je posao već završio (tada je mjesto već oslobođeno). */
    private synchronized void running(String id) {
        if ("".equals(runningJob)) runningJob = id;
    }

    private String startJob(String title, String user, Set<String> skip) {
        String id = jobs.start(title, user, job -> {
            try {
                run(job, user, skip);
            } finally {
                clearRun();
            }
        });
        running(id);
        return id;
    }

    /** Greška koraka koja zaustavlja posao; poruka je već bez tajni. */
    private static final class StepFailed extends RuntimeException {
        final String node;

        StepFailed(String node, String message) {
            super(SwarmOps.redact(message));
            this.node = node;
        }
    }

    private void run(Job job, String user, Set<String> skip) {
        NetworkMigration m = RepoLock.run(() -> ClusterState.load(git).cluster().networkMigration());
        if (m == null) {
            job.step("Prebacivanje mreže").ok("nema prijelaza u tijeku");
            return;
        }
        if (m.failedNode() != null) clearFailure(user);
        try {
            if (m.toSwarm()) {
                runSwarm(job, user, m);
            } else {
                runWireguard(job, user, m, skip);
            }
        } catch (StepFailed e) {
            recordFailure(e.node, e.getMessage(), user);
            job.log("Prebacivanje je stalo; pažnja " + KIND_FAILED + ": Nastavi ili Vrati");
        }
    }

    private void runSwarm(Job job, String user, NetworkMigration m) {
        ClusterState s = load();
        String edge = s.cluster().edgeNode();
        NodeConfig edgeNode = s.nodes().get(edge);
        ClusterConfig.Swarm swarm = s.cluster().swarmSettings();
        JobStep st = job.step("Swarm na gatewayu " + edge);
        claim(edge);
        try (NodeExecutor ex = executors.forNode(edge)) {
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            String known = swarm.clusterId();
            if (info.inactive()) {
                SwarmOps.init(ex, edgeNode.wgIp(), swarm.addrPool());
                info = SwarmOps.info(ex);
                String id = info.clusterId();
                try {
                    RepoLock.run(() -> commitCluster(root -> {
                        ObjectNode sw = root.get("swarm") instanceof ObjectNode o ? o : root.putObject("swarm");
                        sw.put("clusterId", id);
                    }, "mreža: swarm na " + edge + " (" + id + ")", user));
                } catch (RuntimeException e) {
                    // swarm je upravo stvoren i na njemu nema ničega: bez zapisa u gitu bio bi „tuđi“ zauvijek
                    String left;
                    try {
                        SwarmOps.leave(ex, true);
                        left = "swarm na gatewayu je ugašen";
                    } catch (RuntimeException le) {
                        left = "ni swarm na gatewayu nije ugašen (" + le.getMessage() + "): ručno docker swarm leave"
                                + " --force na " + edge;
                    }
                    throw new StepFailed(edge, "ID swarma nije zapisan u git (" + e.getMessage() + "); " + left);
                }
            } else if (known != null && known.equals(info.clusterId()) && info.manager()) {
                // već postoji (nastavak): ništa
            } else {
                throw new StepFailed(edge, "Gateway je u drugom swarmu (" + info.clusterId() + "); spaas ga ne mijenja");
            }
            SwarmOps.ensureOverlay(ex, swarm);
            DeployResult d = caddy.setOverlay(ex, edgeNode.basePath(), s.cluster().caddyDir(), swarm.overlay(), true);
            if (!d.ok()) throw new StepFailed(edge, d.error());
            st.ok("swarm i overlay " + swarm.overlay() + " (" + swarm.overlaySubnet() + ", MTU " + swarm.mtu()
                    + "), Caddy na overlayu");
        } catch (StepFailed e) {
            st.fail(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            st.fail(SwarmOps.redact(e.getMessage()));
            throw new StepFailed(edge, String.valueOf(e.getMessage()));
        } finally {
            nodeOps.release(edge);
        }
        applyCaddy(job, edge);
        for (String node : m.pending()) {
            applyNode(job, node, true, false, user);
        }
        finish(job, user, "Swarm");
    }

    private void runWireguard(Job job, String user, NetworkMigration m, Set<String> skip) {
        ClusterState s = load();
        String edge = s.cluster().edgeNode();
        // wg upstreami rade odmah (objava na wg0 nikad ne nestaje): Caddy prvi, prije nego kontejneri napuste overlay
        applyCaddy(job, edge);
        for (String node : m.pending()) {
            applyNode(job, node, false, skip.contains(node), user);
        }
        NodeConfig edgeNode = s.nodes().get(edge);
        ClusterConfig.Swarm swarm = s.cluster().swarmSettings();
        JobStep st = job.step("Swarm na gatewayu " + edge + " se gasi");
        claim(edge);
        try (NodeExecutor ex = executors.forNode(edge)) {
            DeployResult d = caddy.setOverlay(ex, edgeNode.basePath(), s.cluster().caddyDir(), swarm.overlay(), false);
            if (!d.ok() && !d.error().startsWith(CaddyApplier.NOT_TAKEN_OVER)) throw new StepFailed(edge, d.error());
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            if (!info.inactive() && swarm.clusterId() != null && swarm.clusterId().equals(info.clusterId())) {
                List<String> notes = new ArrayList<>();
                // preskočeni (nedostupni) nodeovi drže zadatke na overlayu: manager ih prvo briše s popisa
                for (String n : skip) {
                    NodeConfig nc = s.nodes().get(n);
                    if (nc == null || nc.wgIp() == null) continue;
                    String err = SwarmMembership.removeFromManager(ex, nc.wgIp());
                    if (err != null) notes.add(err);
                }
                try {
                    SwarmOps.removeOverlay(ex, swarm.overlay());
                } catch (SwarmOps.SwarmException e) {
                    // leave --force jedinog managera ionako briše swarm i njegove mreže
                    notes.add("overlay nije obrisan prije gašenja swarma (" + e.getMessage() + ")");
                }
                SwarmOps.leave(ex, true);
                st.ok("gateway napustio swarm" + (notes.isEmpty() ? ", overlay obrisan" : "; " + String.join("; ", notes)));
            } else {
                st.ok(info.inactive() ? "gateway nije u swarmu" : "gateway je u swarmu koji nije spaasov; ne dira se");
            }
        } catch (StepFailed e) {
            st.fail(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            st.fail(SwarmOps.redact(e.getMessage()));
            throw new StepFailed(edge, String.valueOf(e.getMessage()));
        } finally {
            nodeOps.release(edge);
        }
        finish(job, user, "WireGuard");
    }

    /**
     * Jedan node pod NodeOps: swarm ({@code join} ili {@code leave}), servisi kojima pokrenuti kontejneri nisu na mreži
     * kakvu traži git ({@link #converge}), pa za <b>svaki</b> pokrenut servis s domenom na nodeu dosezanje preko overlaya
     * (Swarm) i HTTPS proba kroz edge, bez obzira je li ovaj prolaz išta mijenjao (nastavak nakon greške ili restarta
     * mora ponovno provjeriti). Tek zatim commit {@code done} (i {@code swarm.members}) i primjena Caddyfilea (node bez
     * wg upstreama). Node u {@code skip} (nedostupan, prihvaćen rizik pri prijelazu na WireGuard) se ne dira: na njemu
     * ostaju članstvo u swarmu (radnik bez managera nakon gašenja swarma na edgeu), compose s overlayem i kontejneri
     * spojeni na nj, dok ga netko ručno ne očisti ({@code docker swarm leave --force}, ponovna primjena servisa).
     */
    private void applyNode(Job job, String node, boolean toSwarm, boolean skip, String user) {
        JobStep st = job.step("Node " + node);
        if (skip) {
            RepoLock.run(() -> commitDone(node, toSwarm, "mreža: " + node + " preskočen (nedostupan)", user));
            st.ok("preskočen (nedostupan, prihvaćen rizik): na nodeu ostaju članstvo u swarmu, compose s overlayem i"
                    + " kontejneri na njemu do ručnog čišćenja");
            applyCaddy(job, node);
            return;
        }
        claim(node);
        try {
            ClusterState s = load();
            NodeConfig n = s.nodes().get(node);
            if (n == null) throw new StepFailed(node, "Node " + node + " više ne postoji u nodes/");
            NodeConfig edge = s.nodes().get(s.cluster().edgeNode());
            String overlay = s.cluster().swarmSettings().overlay();
            List<String> applied = new ArrayList<>();
            List<ServiceSpec> verify = new ArrayList<>();
            List<String> exposedDown = new ArrayList<>();
            try (NodeExecutor ex = executors.forNode(node)) {
                SwarmOps.SwarmInfo info = SwarmOps.info(ex);
                boolean ours = SwarmMembership.inOurSwarm(executors, info, s);
                if (toSwarm && !info.inactive() && !ours) {
                    throw new StepFailed(node, "Node " + node + " je u drugom swarmu; spaas ga ne mijenja");
                }
                if (toSwarm && info.inactive()) SwarmMembership.join(executors, s, node);
                for (ServiceSpec spec : s.services().values()) {
                    if (!node.equals(spec.node()) || !spec.isManaged() || s.compose(spec.name()) == null) continue;
                    Converged c = converge(ex, n, spec, overlay, toSwarm);
                    if (c.redeployed()) applied.add(spec.name());
                    if (c.running() && spec.domain() != null && spec.expose() != null) {
                        verify.add(spec);
                        if (!c.exposedRunning()) exposedDown.add(spec.name());
                    }
                }
                if (!toSwarm && ours) {
                    SwarmOps.leave(ex, false);
                }
            }
            for (ServiceSpec spec : verify) {
                String svc = spec.name();
                if (exposedDown.contains(svc)) {
                    // ostali kontejneri servisa rade, a izloženi ne (npr. srušio se): dosezanje ne bi ništa reklo
                    throw new StepFailed(node, svc + ": izloženi kontejner " + spec.expose().container() + " ne radi"
                            + " (servis je već bio nedostupan); pokreni ga pa nastavi ili vrati prebacivanje");
                }
                if (toSwarm) {
                    try (NodeExecutor ex = executors.forNode(edge.name())) {
                        String err = CaddyApplier.reach(ex, edge.basePath(), s.cluster().caddyDir(),
                                svc + "-" + spec.expose().container() + "-1", spec.expose().port(), probeAttempts,
                                probeDelay);
                        if (err != null) throw new StepFailed(node, svc + ": " + err);
                    }
                }
                HttpsProbe.Result r = HttpsProbe.check(executors, s, spec.domain(), probeAttempts, probeDelay);
                if (!(r instanceof HttpsProbe.Ok)) throw new StepFailed(node, svc + ": " + r.message());
            }
            RepoLock.run(() -> commitDone(node, toSwarm, "mreža: " + node + " prebačen", user));
            st.ok((applied.isEmpty() ? "bez ponovnog pokretanja" : "ponovno pokrenuti: " + String.join(", ", applied))
                    + (verify.isEmpty() ? "" : "; provjereni: " + String.join(", ",
                            verify.stream().map(ServiceSpec::name).toList())));
        } catch (StepFailed e) {
            st.fail(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            st.fail(SwarmOps.redact(String.valueOf(e.getMessage())));
            throw new StepFailed(node, String.valueOf(e.getMessage()));
        } finally {
            nodeOps.release(node);
        }
        applyCaddy(job, node);
    }

    /** Ishod {@link #converge}: je li servis ponovno pokrenut i radi li (zaustavljen se ne provjerava). */
    private record Converged(boolean redeployed, boolean running, boolean exposedRunning) {}

    /**
     * Servis na nodeu na mrežu za {@code toSwarm}: compose koji je <b>na nodeu</b> dobiva (gubi) samo overlay
     * ({@link NetworkRewrite}), pa ostale razlike prema gitu („samo commitaj“) ostaju kakve jesu. Odlučuje pokrenuti
     * kontejner ({@code docker inspect}: je li na overlayu), ne usporedba datoteka: compose zapisan prije prekida ili
     * neuspjelog {@code up} ne znači da kontejner radi na novoj mreži. Namjerno zaustavljen servis dobiva samo novi
     * compose (pokreće se kad ga netko pokrene). Neuspio {@code up} ili zdravlje vraća prijašnji compose i
     * {@code up -d}, pa greška.
     */
    private Converged converge(NodeExecutor ex, NodeConfig n, ServiceSpec spec, String overlay, boolean toSwarm) {
        String path = n.basePath() + "/" + spec.name() + "/compose.yml";
        Optional<byte[]> onNode = ex.read(path);
        if (onNode.isEmpty()) return new Converged(false, false, false); // servis još nije na nodeu
        byte[] before = onNode.get();
        byte[] wanted;
        try {
            wanted = toSwarm ? NetworkRewrite.toSwarm(before, spec, overlay) : NetworkRewrite.toWireguard(before, overlay);
        } catch (RuntimeException e) {
            throw new StepFailed(n.name(), spec.name() + ": compose na nodeu nije čitljiv: " + e.getMessage());
        }
        String cmd = ComposeCmd.of(n.basePath(), spec.name());
        ExecResult ps = ex.exec(cmd + " ps -a --format json", Duration.ofSeconds(60));
        if (!ps.ok()) {
            // nepoznato stanje nije „zaustavljen“: bez provjere node se ne smije označiti prebačenim
            throw new StepFailed(n.name(), spec.name() + ": docker compose ps nije uspio: " + SwarmOps.output(ps));
        }
        List<String> running = ServiceDeployer.running(ps.stdout());
        boolean changed = !Arrays.equals(before, wanted);
        if (running.isEmpty() && !restarting(ps.stdout())) {
            if (changed) ex.write(path, wanted, "0644");
            return new Converged(false, false, false);
        }
        ComposeFile f = ComposeFile.parse(wanted);
        boolean attachedRight = true;
        for (String c : f.containers()) {
            if (!running.contains(c)) continue;
            boolean want = f.networks(c).contains(overlay);
            if (attached(ex, spec.name() + "-" + c + "-1", overlay) != want) attachedRight = false;
        }
        boolean exposedRunning = spec.expose() == null || running.contains(spec.expose().container());
        if (!changed && attachedRight) return new Converged(false, true, exposedRunning);
        if (changed) ex.write(path, wanted, "0644");
        ExecResult up = ex.exec(cmd + " up -d --remove-orphans", Duration.ofMinutes(5));
        String error = up.ok() ? null : "docker compose up nije uspio: " + SwarmOps.output(up);
        if (error == null) {
            DeployResult ready = deployer.waitReady(ex, cmd, f.containers());
            if (!ready.ok()) error = ready.error();
        }
        if (error != null) {
            // natrag na mrežu na kojoj je kontejner radio: prijašnji compose, a kad je compose već bio u novom obliku
            // (prekid između zapisa i up), njegov oblik za drugu mrežu
            byte[] restore = changed ? before : otherForm(before, spec, overlay, toSwarm);
            String back = "";
            if (!Arrays.equals(restore, wanted)) {
                ex.write(path, restore, "0644");
                ExecResult again = ex.exec(cmd + " up -d --remove-orphans", Duration.ofMinutes(5));
                back = again.ok() ? "; vraćen prijašnji compose i pokrenut"
                        : "; vraćen prijašnji compose, ali ni on se nije pokrenuo: " + SwarmOps.output(again);
            }
            throw new StepFailed(n.name(), spec.name() + ": " + error + back);
        }
        return new Converged(true, true, true); // up i zdravlje: svi kontejneri rade
    }

    /** Compose u obliku za mrežu s koje se prelazi (WireGuard pri prijelazu na Swarm i obratno). */
    private static byte[] otherForm(byte[] compose, ServiceSpec spec, String overlay, boolean toSwarm) {
        try {
            return toSwarm ? NetworkRewrite.toWireguard(compose, overlay) : NetworkRewrite.toSwarm(compose, spec, overlay);
        } catch (RuntimeException e) {
            return compose;
        }
    }

    /** Ima li u {@code ps -a} kontejnera koji se ponovno pokreću (nije zaustavljen servis). */
    private static boolean restarting(String psStdout) {
        return psStdout.lines().anyMatch(l -> l.replace(" ", "").contains("\"State\":\"restarting\""));
    }

    /** Je li kontejner {@code container} spojen na mrežu {@code network} (nepostojeći kontejner nije). */
    private static boolean attached(NodeExecutor ex, String container, String network) {
        ExecResult r = ex.exec("docker inspect -f '{{json .NetworkSettings.Networks}}' " + ComposeCmd.quote(container)
                + " 2>/dev/null", Duration.ofSeconds(30));
        return r.ok() && r.stdout().contains("\"" + network + "\"");
    }

    /** Caddyfile iz HEAD-a na edge; neuspjeh zaustavlja posao (Caddy mora pratiti stanje prije idućeg noda). */
    private void applyCaddy(Job job, String node) {
        JobStep st = job.step("Caddy na gatewayu");
        record Snap(ClusterState state, EdgeCaddyChange.Rendered r) {}
        try {
            Snap snap = RepoLock.run(() -> {
                ClusterState s = ClusterState.load(git);
                return new Snap(s, edgeCaddy.render(s, git.read(RepoPaths.caddyfile(s.cluster())).orElse(null),
                        new HashMap<>()));
            });
            String[] notice = {null};
            String err = edgeCaddy.applyCaddy(snap.state(), snap.r(), snap.state().caddyConfFiles(), notice);
            if (err != null) throw new StepFailed(node, "Caddyfile nije primijenjen: " + err);
            st.ok(notice[0] == null ? "" : notice[0]);
        } catch (StepFailed e) {
            st.fail(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            st.fail(String.valueOf(e.getMessage()));
            throw new StepFailed(node, "Caddyfile nije primijenjen: " + e.getMessage());
        }
    }

    /**
     * Završni commit: bez {@code networkMigration} (prema WireGuardu i bez {@code swarm.clusterId} i
     * {@code swarm.members}), Caddyfile. Prema Swarmu se worker join token rotira (token koji je bio u argumentima
     * procesa na nodeovima više ne vrijedi).
     */
    private void finish(Job job, String user, String what) {
        JobStep st = job.step("Završetak");
        String edge;
        boolean toSwarm;
        try {
            toSwarm = RepoLock.run(() -> ClusterState.load(git).cluster().networkMigration().toSwarm());
            edge = RepoLock.run(() -> {
                commitCluster(root -> {
                    boolean toWg = root.path("networkMigration").path("to").asString("").equals(
                            Network.WIREGUARD.yamlValue());
                    root.remove("networkMigration");
                    if (toWg && root.get("swarm") instanceof ObjectNode sw) {
                        sw.remove("clusterId");
                        sw.remove("members");
                        if (sw.isEmpty()) root.remove("swarm");
                    }
                }, "mreža: prijelaz na " + what + " dovršen", user);
                return ClusterState.load(git).cluster().edgeNode();
            });
            String rotated = "";
            // swarm je ugašen: stari token više ništa ne otvara
            if (!toSwarm) tokenWarning = null;
            if (toSwarm) {
                try (NodeExecutor ex = executors.forNode(edge)) {
                    SwarmOps.rotateJoinToken(ex);
                    rotated = "worker join token rotiran";
                    tokenWarning = null;
                } catch (RuntimeException e) {
                    // prijelaz je dovršen; stari token vrijedi dok se ne rotira (pažnja)
                    tokenWarning = SwarmOps.redact(String.valueOf(e.getMessage()));
                    rotated = "worker join token nije rotiran: " + tokenWarning;
                }
            }
            st.ok(rotated);
        } catch (RuntimeException e) {
            st.fail(String.valueOf(e.getMessage()));
            throw new StepFailed(null, "Završni commit nije uspio: " + e.getMessage());
        }
        applyCaddy(job, edge);
    }

    // ---------------------------------------------------------------- commitovi (pod RepoLockom)

    private interface RootEdit {
        void apply(ObjectNode root);
    }

    /** Commit {@code cluster.yml} (uz ponovno iscrtan Caddyfile); bez promjene ništa. Zovi pod RepoLockom. */
    private String commitCluster(RootEdit edit, String message, String user) {
        String head = edgeCaddy.sync(user);
        ClusterState state = ClusterState.load(git);
        ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
        edit.apply(root);
        byte[] clusterYml = RepoYaml.write(root);
        if (Arrays.equals(clusterYml, git.read(RepoPaths.clusterYml()).orElseThrow())) return head;
        ClusterState next = state.withCluster(RepoYaml.read(clusterYml, ClusterConfig.class));
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put(RepoPaths.clusterYml(), clusterYml);
        byte[] gitCaddyfile = git.read(RepoPaths.caddyfile(next.cluster())).orElse(null);
        byte[] caddyfile = edgeCaddy.render(next, gitCaddyfile, new HashMap<>()).caddyfile();
        if (!Arrays.equals(gitCaddyfile, caddyfile)) writes.put(RepoPaths.caddyfile(next.cluster()), caddyfile);
        return CommitPush.run(CommitSource.JOB, git, head, writes, Set.of(), message, user);
    }

    /** Node prebačen: iz {@code pending} u {@code done}, a u Swarmu i u {@code swarm.members} (prema WG izvan). */
    private String commitDone(String node, boolean toSwarm, String message, String user) {
        return commitCluster(root -> {
            NetworkMigration mm = RepoYaml.read(RepoYaml.write(root.get("networkMigration")), NetworkMigration.class);
            List<String> pending = new ArrayList<>(mm.pending());
            pending.remove(node);
            List<String> done = new ArrayList<>(mm.done());
            if (!done.contains(node)) done.add(node);
            root.set("networkMigration", RepoYaml.read(RepoYaml.write(new NetworkMigration(mm.from(), mm.to(), pending,
                    done, null, null, mm.startedBy(), mm.startedAt())), ObjectNode.class));
            SwarmMembership.set(root, node, toSwarm);
        }, message, user);
    }

    private interface MigrationEdit {
        NetworkMigration apply(NetworkMigration m);
    }

    private String commitMigration(MigrationEdit edit, String message, String user) {
        return commitCluster(root -> {
            NetworkMigration cur = RepoYaml.read(RepoYaml.write(root.get("networkMigration")),
                    NetworkMigration.class);
            root.set("networkMigration", RepoYaml.read(RepoYaml.write(edit.apply(cur)), ObjectNode.class));
        }, message, user);
    }

    private void recordFailure(String node, String error, String user) {
        String text = SwarmOps.redact(error == null ? "nepoznata greška" : error);
        String shortText = text.length() <= 500 ? text : text.substring(0, 500) + "…";
        try {
            RepoLock.run(() -> commitMigration(mm -> new NetworkMigration(mm.from(), mm.to(), mm.pending(), mm.done(),
                    node == null ? "-" : node, shortText, mm.startedBy(), mm.startedAt()),
                    "mreža: prijelaz stao na " + (node == null ? "završetku" : node), user));
        } catch (RuntimeException e) {
            // zapis greške nije uspio: pažnja i dalje kaže „prekinuto“ (networkMigration bez failedNode)
            org.jboss.logging.Logger.getLogger(NetworkSwitchService.class).warnf("Greška prijelaza mreže nije"
                    + " zapisana u git: %s", SwarmOps.redact(e.getMessage()));
        }
    }

    private void clearFailure(String user) {
        RepoLock.run(() -> commitMigration(mm -> new NetworkMigration(mm.from(), mm.to(), mm.pending(), mm.done(),
                null, null, mm.startedBy(), mm.startedAt()), "mreža: nastavak prijelaza", user));
    }

    // ---------------------------------------------------------------- pomoćno

    private ClusterState load() {
        return RepoLock.run(() -> ClusterState.load(git));
    }

    private void claim(String node) {
        nodeOps.claim(node, "prebacivanje mreže", NODE_WAIT);
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
