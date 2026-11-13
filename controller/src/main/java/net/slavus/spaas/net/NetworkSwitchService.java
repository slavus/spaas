package net.slavus.spaas.net;

import com.fasterxml.jackson.databind.node.ObjectNode;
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
    /** Koliko posao čeka node koji drži druga operacija. */
    private static final Duration NODE_WAIT = Duration.ofMinutes(10);

    public record SwitchRequest(String to, String expectedHead, List<String> acceptRisks) {}

    public record ResumeRequest(String expectedHead) {}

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
        NetworkPreflight.Preflight pf = preflight.check(before, to);
        List<Violation> blockers = pf.blockers().stream()
                .filter(p -> !(revert && "MIGRATION_ACTIVE".equals(p.code())))
                .map(p -> new Violation(p.code(), p.node(), p.message())).toList();
        if (!blockers.isEmpty()) throw new ValidationException(blockers);
        List<String> accepted = acceptRisks == null ? List.of() : acceptRisks;
        List<Violation> risks = pf.warnings().stream().filter(w -> !accepted.contains(w.code()))
                .map(w -> new Violation("RISK_NOT_ACCEPTED", w.node(), w.message() + " (prihvati rizik "
                        + w.code() + ")")).toList();
        if (!risks.isEmpty()) throw new ValidationException(risks);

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
            String id = startJob("Mreža: prijelaz na " + to.yamlValue(), user);
            handedOver = true;
            return id;
        } finally {
            if (!handedOver) clearRun();
        }
    }

    /** Nastavlja prijelaz iz {@code networkMigration} (nakon greške ili restarta kontrolera); vraća id posla. */
    public String resume(String expectedHead, String user) {
        claimRun();
        boolean handedOver = false;
        try {
            NetworkMigration m = RepoLock.run(() -> {
                String head = edgeCaddy.sync(user);
                if (!Objects.equals(head, expectedHead)) throw new ConflictException(head);
                NetworkMigration cur = ClusterState.load(git).cluster().networkMigration();
                if (cur == null) throw invalid("MIGRATION_NONE", "Nema prebacivanja mreže koje bi se nastavilo");
                return cur;
            });
            audit.record(user, AUDIT, "nastavak prijelaza na " + m.to());
            String id = startJob("Mreža: nastavak prijelaza na " + m.to(), user);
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
        NetworkMigration m = RepoLock.run(() -> ClusterState.load(git).cluster().networkMigration());
        if (m == null) return List.of();
        if (m.failedNode() != null) {
            return List.of(new Attention(KIND_FAILED, "error", "Prebacivanje mreže na " + m.to() + " stalo je na nodeu "
                    + m.failedNode() + ": " + m.error() + ". Nastavi ili vrati na " + m.from() + " (Postavke → Klaster"
                    + " → Mreža)."));
        }
        return List.of(new Attention(KIND_INTERRUPTED, "warn", "Prebacivanje mreže na " + m.to() + " je prekinuto"
                + " (prebačeno " + m.done().size() + " od " + (m.done().size() + m.pending().size()) + " nodeova)."
                + " Nastavi ili vrati na " + m.from() + " (Postavke → Klaster → Mreža)."));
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

        byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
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
        if (!Arrays.equals(gitCaddyfile, now.caddyfile())) writes.put(RepoPaths.caddyfile(), now.caddyfile());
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

    private String startJob(String title, String user) {
        String id = jobs.start(title, user, job -> {
            try {
                run(job, user);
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

    private void run(Job job, String user) {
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
                runWireguard(job, user, m);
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
        String token;
        JobStep st = job.step("Swarm na edgeu " + edge);
        claim(edge);
        try (NodeExecutor ex = executors.forNode(edge)) {
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            String known = swarm.clusterId();
            if (info.inactive()) {
                token = SwarmOps.init(ex, edgeNode.wgIp(), swarm.addrPool());
                info = SwarmOps.info(ex);
                String id = info.clusterId();
                RepoLock.run(() -> commitCluster(root -> {
                    ObjectNode sw = root.has("swarm") && root.get("swarm").isObject() ? (ObjectNode) root.get("swarm")
                            : root.putObject("swarm");
                    sw.put("clusterId", id);
                }, "mreža: swarm na " + edge + " (" + id + ")", user));
            } else if (known != null && known.equals(info.clusterId()) && info.manager()) {
                token = SwarmOps.joinToken(ex);
            } else {
                throw new StepFailed(edge, "Edge je u drugom swarmu (" + info.clusterId() + "); spaas ga ne mijenja");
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
            applyNode(job, node, token, true, user);
        }
        finish(job, user, "Swarm");
    }

    private void runWireguard(Job job, String user, NetworkMigration m) {
        ClusterState s = load();
        String edge = s.cluster().edgeNode();
        // wg upstreami rade odmah (objava na wg0 nikad ne nestaje): Caddy prvi, prije nego kontejneri napuste overlay
        applyCaddy(job, edge);
        for (String node : m.pending()) {
            applyNode(job, node, null, false, user);
        }
        NodeConfig edgeNode = s.nodes().get(edge);
        ClusterConfig.Swarm swarm = s.cluster().swarmSettings();
        JobStep st = job.step("Swarm na edgeu " + edge + " se gasi");
        claim(edge);
        try (NodeExecutor ex = executors.forNode(edge)) {
            DeployResult d = caddy.setOverlay(ex, edgeNode.basePath(), s.cluster().caddyDir(), swarm.overlay(), false);
            if (!d.ok() && !d.error().startsWith(CaddyApplier.NOT_TAKEN_OVER)) throw new StepFailed(edge, d.error());
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            if (!info.inactive() && swarm.clusterId() != null && swarm.clusterId().equals(info.clusterId())) {
                SwarmOps.removeOverlay(ex, swarm.overlay());
                SwarmOps.leave(ex, true);
                st.ok("overlay obrisan, edge napustio swarm");
            } else {
                st.ok(info.inactive() ? "edge nije u swarmu" : "edge je u swarmu koji nije spaasov; ne dira se");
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
     * Jedan node pod NodeOps: swarm ({@code join} ili {@code leave}), {@code up -d} servisa čiji se compose promijenio,
     * zdravlje, dosezanje preko overlaya (Swarm) i HTTPS proba kroz edge; zatim commit {@code done} i primjena
     * Caddyfilea (node bez wg upstreama).
     */
    private void applyNode(Job job, String node, String token, boolean toSwarm, String user) {
        JobStep st = job.step("Node " + node);
        claim(node);
        try {
            ClusterState s = load();
            NodeConfig n = s.nodes().get(node);
            if (n == null) throw new StepFailed(node, "Node " + node + " više ne postoji u nodes/");
            NodeConfig edge = s.nodes().get(s.cluster().edgeNode());
            String overlay = s.cluster().swarmSettings().overlay();
            List<String> applied = new ArrayList<>();
            try (NodeExecutor ex = executors.forNode(node)) {
                SwarmOps.SwarmInfo info = SwarmOps.info(ex);
                boolean ours = !info.inactive() && inOurSwarm(ex, info, s);
                if (toSwarm) {
                    if (info.inactive()) {
                        SwarmOps.join(ex, token, edge.wgIp(), n.wgIp());
                    } else if (!ours) {
                        throw new StepFailed(node, "Node " + node + " je u drugom swarmu; spaas ga ne mijenja");
                    }
                }
                for (ServiceSpec spec : s.services().values()) {
                    if (!node.equals(spec.node()) || !spec.isManaged() || s.compose(spec.name()) == null) continue;
                    if (redeploy(ex, n, spec, s.compose(spec.name()), overlay)) applied.add(spec.name());
                }
                if (!toSwarm && ours) {
                    SwarmOps.leave(ex, false);
                }
            }
            for (String svc : applied) {
                ServiceSpec spec = s.services().get(svc);
                if (spec.domain() == null || spec.expose() == null) continue;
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
            RepoLock.run(() -> commitMigration(mm -> {
                List<String> pending = new ArrayList<>(mm.pending());
                pending.remove(node);
                List<String> done = new ArrayList<>(mm.done());
                if (!done.contains(node)) done.add(node);
                return new NetworkMigration(mm.from(), mm.to(), pending, done, null, null, mm.startedBy(),
                        mm.startedAt());
            }, "mreža: " + node + " prebačen", user));
            st.ok(applied.isEmpty() ? "bez servisa za ponovno pokretanje" : "servisi: " + String.join(", ", applied));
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

    /**
     * Compose servisa iz gita na node i {@code up -d}, kad se mreža overlaya u njemu razlikuje od onoga na nodeu
     * (servis koji još nije na nodeu se preskače). Vraća je li servis ponovno pokrenut.
     */
    private boolean redeploy(NodeExecutor ex, NodeConfig n, ServiceSpec spec, byte[] compose, String overlay) {
        String path = n.basePath() + "/" + spec.name() + "/compose.yml";
        Optional<byte[]> onNode = ex.read(path);
        if (onNode.isEmpty() || Arrays.equals(onNode.get(), compose)
                || overlayOf(onNode.get(), overlay).equals(overlayOf(compose, overlay))) {
            return false;
        }
        ex.write(path, compose, "0644");
        String cmd = ComposeCmd.of(n.basePath(), spec.name());
        ExecResult up = ex.exec(cmd + " up -d --remove-orphans", Duration.ofMinutes(5));
        if (!up.ok()) {
            throw new StepFailed(n.name(), spec.name() + ": docker compose up nije uspio: " + SwarmOps.output(up));
        }
        DeployResult ready = deployer.waitReady(ex, cmd, ComposeFile.parse(compose).containers());
        if (!ready.ok()) throw new StepFailed(n.name(), spec.name() + ": " + ready.error());
        return true;
    }

    /** Kontejneri na overlayu; nečitljiv compose je prazan skup. */
    private static List<String> overlayOf(byte[] compose, String overlay) {
        try {
            ComposeFile f = ComposeFile.parse(compose);
            return f.containers().stream().filter(c -> f.networks(c).contains(overlay)).sorted().toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** Node je u swarmu koji je stvorio spaas: isti ID (manager) ili, za workera, edge kao manager. */
    private static boolean inOurSwarm(NodeExecutor ex, SwarmOps.SwarmInfo info, ClusterState s) {
        String known = s.cluster().swarmSettings().clusterId();
        if (known == null) return false;
        if (info.clusterId() != null) return known.equals(info.clusterId());
        NodeConfig edge = s.nodes().get(s.cluster().edgeNode());
        if (edge == null || edge.wgIp() == null) return false;
        ExecResult r = ex.exec("docker info --format '{{json .Swarm.RemoteManagers}}'", Duration.ofSeconds(30));
        return r.ok() && r.stdout().contains("\"" + edge.wgIp() + ":2377\"");
    }

    /** Caddyfile iz HEAD-a na edge; neuspjeh zaustavlja posao (Caddy mora pratiti stanje prije idućeg noda). */
    private void applyCaddy(Job job, String node) {
        JobStep st = job.step("Caddy na edgeu");
        record Snap(ClusterState state, EdgeCaddyChange.Rendered r) {}
        try {
            Snap snap = RepoLock.run(() -> {
                ClusterState s = ClusterState.load(git);
                return new Snap(s, edgeCaddy.render(s, git.read(RepoPaths.caddyfile()).orElse(null),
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

    /** Završni commit: bez {@code networkMigration} (prema WireGuardu i bez {@code swarm.clusterId}), Caddyfile. */
    private void finish(Job job, String user, String what) {
        JobStep st = job.step("Završetak");
        String edge;
        try {
            edge = RepoLock.run(() -> {
                commitCluster(root -> {
                    boolean toWg = root.path("networkMigration").path("to").asText().equals(
                            Network.WIREGUARD.yamlValue());
                    root.remove("networkMigration");
                    if (toWg && root.get("swarm") instanceof ObjectNode sw) {
                        sw.remove("clusterId");
                        if (sw.isEmpty()) root.remove("swarm");
                    }
                }, "mreža: prijelaz na " + what + " dovršen", user);
                return ClusterState.load(git).cluster().edgeNode();
            });
            st.ok("");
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
        byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
        byte[] caddyfile = edgeCaddy.render(next, gitCaddyfile, new HashMap<>()).caddyfile();
        if (!Arrays.equals(gitCaddyfile, caddyfile)) writes.put(RepoPaths.caddyfile(), caddyfile);
        return CommitPush.run(CommitSource.JOB, git, head, writes, Set.of(), message, user);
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
