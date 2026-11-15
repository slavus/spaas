package net.slavus.spaas.adopt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import net.slavus.spaas.agent.AgentKeys;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.agent.AgentListener;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.NodeBusyException;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;

/**
 * Način rada noda ({@code PUT /api/nodes/<n>/mode}): {@code ssh} (kontroler čita metrike SSH-om) ili {@code agent}
 * (kolektor noda šalje uzorke i događaje kontejnera preko wg0 na {@code <wg IP edgea>:7080}). Naredbe u oba načina
 * idu SSH-om.
 *
 * <p>Redoslijed brava je NodeOps pa RepoLock: node se zauzme, pa jedan commit pod RepoLockom mijenja
 * {@code nodes/<n>.yml} ({@code mode}) i {@code secrets/agent/<n>.age} (novi ključ za agent, brisanje za ssh), a
 * posao (koji drži node do kraja) instalira {@code spaas-node} i na kraju provjerava da node doseže slušatelj
 * ({@link #probe}): ključ ide na node kroz stdin u
 * {@code /etc/spaas/agent/key} (0600) ili se briše, novi {@code .env} i {@code docker compose up -d metrics}. Mijenja se
 * samo kontejner {@code spaas-metrics} (osim kad je image {@code spaas/node} star, kao kod svake instalacije).
 *
 * <p>Edge ne može u agent način ({@code AGENT_NOT_ON_EDGE}: na njemu je kontroler); node i edge moraju imati wg IP
 * ({@code NO_WG_IP}). Upozorenje {@code AGENT_PORT_PUBLIC}: vatrozid edgea ne odbija nove veze ({@code deferred} ili
 * {@code allow}), pa je port agenta dostupan i izvana (zahtjeve i dalje štite potpis i provjera izvorne adrese).
 */
@ApplicationScoped
public class NodeModeService {

    static final String HOLDER = "promjena načina rada noda";
    static final String AUDIT_AGENT = "node u agent način";
    static final String AUDIT_SSH = "node u SSH način";
    /** Kod posla: node u agent načinu ne doseže slušatelj agenata na edgeu (metrike i dalje idu SSH-om). */
    public static final String AGENT_UNREACHABLE = "AGENT_UNREACHABLE";
    private static final java.time.Duration PROBE_TIMEOUT = java.time.Duration.ofSeconds(20);
    private static final java.util.regex.Pattern IPV4 = java.util.regex.Pattern.compile(
            "^(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])){3}$");
    /** Pokušaji provjere dosega (snimka adresa na slušatelju osvježava se svake 2 s) i razmak. */
    static final int PROBE_ATTEMPTS = 3;
    static final java.time.Duration PROBE_GAP = java.time.Duration.ofSeconds(2);
    /** Koliko se nakon provjere porta čeka prvi push agenta ({@code spaas.agent.push-wait}). */
    volatile java.time.Duration pushWait = java.time.Duration.ZERO;
    /** Zadnji push agenta noda (MetricsCollector.health) ili null. */
    volatile java.util.function.Function<String, java.time.Instant> lastPush = n -> null;

    public record Warning(String code, String message) {}

    /** {@code commit}: novi commit ili HEAD kad se ništa nije promijenilo; {@code jobId}: posao na nodeu. */
    public record Result(String commit, String jobId, List<Warning> warnings) {}

    /** {@code probeUrl}: adresa slušatelja na edgeu za provjeru s noda (samo agent), inače null. */
    private record Planned(String commit, boolean agent, List<Warning> warnings, String probeUrl) {}

    private final GitStore git;
    private final NodeOps ops;
    private final JobService jobs;
    private final BackupInstaller installer;
    private final NodeExecutors executors;
    private final Audit audit;
    private final int publicPort;

    @Inject
    public NodeModeService(GitStore git, NodeOps ops, JobService jobs, BackupInstaller installer,
            NodeExecutors executors, Audit audit,
            @ConfigProperty(name = "spaas.agent.public-port", defaultValue = "7080") int publicPort,
            @ConfigProperty(name = "spaas.agent.push-wait", defaultValue = "15s") java.time.Duration pushWait,
            jakarta.enterprise.inject.Instance<net.slavus.spaas.metrics.MetricsCollector> collector) {
        this(git, ops, jobs, installer, executors, audit, publicPort);
        this.pushWait = pushWait;
        this.lastPush = n -> {
            if (!collector.isResolvable()) return null;
            var h = collector.get().health().get(n);
            return h == null ? null : h.agentLastPush();
        };
    }

    /** Bez čekanja prvog pusha (testovi s vlastitim {@link #lastPush}). */
    public NodeModeService(GitStore git, NodeOps ops, JobService jobs, BackupInstaller installer,
            NodeExecutors executors, Audit audit, int publicPort) {
        this.git = git;
        this.ops = ops;
        this.jobs = jobs;
        this.installer = installer;
        this.executors = executors;
        this.audit = audit;
        this.publicPort = publicPort;
    }

    /**
     * @throws NotFoundException nepoznat node
     * @throws ConflictException HEAD nije {@code expectedHead}
     * @throws ValidationException AGENT_NOT_ON_EDGE, NO_WG_IP
     * @throws NodeBusyException na nodeu radi druga operacija
     */
    public Result setMode(String name, String mode, String expectedHead, String author) {
        ServiceName.validate(name);
        NodeConfig.Mode target = parse(mode);
        if (!ops.tryClaim(name, HOLDER)) {
            throw new NodeBusyException(name, ops.busy(name).orElse(HOLDER));
        }
        Planned p;
        try {
            p = RepoLock.run(() -> commit(name, target, expectedHead, author));
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
        String job;
        try {
            job = jobs.start("Način rada noda " + name + ": " + target.yamlValue(), author, j -> {
                try {
                    ops.asOwner(name, () -> {
                        java.time.Instant started = java.time.Instant.now();
                        if (installer.installNode(name, j.step("spaas-node i backup na " + name))
                                && p.probeUrl() != null && probe(j, name, p.probeUrl())) {
                            awaitPush(j, name, started);
                        }
                    });
                } finally {
                    ops.release(name);
                }
            });
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
        return new Result(p.commit(), job, p.warnings());
    }

    private Planned commit(String name, NodeConfig.Mode target, String expectedHead, String author) {
        git.fetchAndFastForward();
        String head = git.head();
        ClusterState state = ClusterState.load(git);
        NodeConfig node = state.nodes().get(name);
        if (node == null) throw new NotFoundException();
        if (!Objects.equals(head, expectedHead)) throw new ConflictException(head);
        boolean agent = target == NodeConfig.Mode.AGENT;
        List<Warning> warnings = new ArrayList<>();
        String edgeName = state.cluster().edgeNode();
        if (agent) {
            if (name.equals(edgeName)) throw agentNotOnEdge(name);
            NodeConfig edge = state.nodes().get(edgeName);
            // wg IP edgea ide u naredbu provjere na nodeu (i u .env kolektora): samo IPv4
            if (node.wgIp() == null || edge == null || edge.wgIp() == null || !IPV4.matcher(edge.wgIp()).matches()) {
                String which = node.wgIp() == null ? "node " + name : "gateway " + edgeName;
                throw new ValidationException(List.of(new Violation("NO_WG_IP", null, which + " nema wg IP; agent "
                        + "šalje metrike preko wg0, pa najprije treba WireGuard")));
            }
            warnings.addAll(portWarnings(state));
        }
        Map<String, byte[]> writes = new LinkedHashMap<>();
        Set<String> deletes = new TreeSet<>();
        String keyPath = RepoPaths.agentKey(name);
        boolean hasKey = git.read(keyPath).isPresent();
        ObjectNode yml = RepoYaml.read(git.read(RepoPaths.nodeYml(name)).orElseThrow(), ObjectNode.class);
        boolean isAgent = node.mode() == NodeConfig.Mode.AGENT;
        if (agent) {
            if (!isAgent) {
                yml.put("mode", NodeConfig.Mode.AGENT.yamlValue());
                writes.put(RepoPaths.nodeYml(name), RepoYaml.write(yml));
            }
            if (!hasKey) writes.put(keyPath, AgentKeys.newEncrypted(git));
        } else {
            if (yml.has("mode")) {
                yml.remove("mode");
                writes.put(RepoPaths.nodeYml(name), RepoYaml.write(yml));
            }
            if (hasKey) deletes.add(keyPath);
        }
        String probeUrl = agent ? "http://" + state.nodes().get(edgeName).wgIp() + ":" + publicPort
                + AgentListener.EVENTS : null;
        if (writes.isEmpty() && deletes.isEmpty()) {
            return new Planned(head, agent, warnings, probeUrl);
        }
        String commit = CommitPush.run(git, head, writes, deletes,
                "nodeovi: " + name + (agent ? " u agent načinu" : " u SSH načinu"), author);
        audit.record(author, agent ? AUDIT_AGENT : AUDIT_SSH, name);
        return new Planned(commit, agent, warnings, probeUrl);
    }

    /**
     * {@code AGENT_PORT_PUBLIC} kad vatrozid edgea ne odbija nove veze ({@code deferred} ili {@code allow}): port
     * agenta je tada dostupan i izvana (štite ga provjera izvora, ključ noda i granice). Za PUT načina i čarobnjak.
     */
    public static List<Warning> portWarnings(ClusterState state) {
        String edgeName = state.cluster().edgeNode();
        NodeConfig edge = edgeName == null ? null : state.nodes().get(edgeName);
        if (edge == null || NodeConfig.FIREWALL_DENY.equals(edge.effectiveFirewallPolicy())) return List.of();
        return List.of(new Warning("AGENT_PORT_PUBLIC", "Vatrozid gatewaya " + edgeName + " ne odbija nove veze ("
                + edge.effectiveFirewallPolicy() + "), pa je port agenta dostupan i izvana; zahtjeve agenta i dalje "
                + "štite provjera wg adrese i ključ noda"));
    }

    /**
     * Zadnji korak posla: kolektor na nodeu (busybox wget u {@code spaas-metrics}, mreža hosta) šalje prazan POST na
     * slušatelj edgea. Odgovor 401 (bez potpisa) znači da port radi; odbijena veza ili istek znači da push ne prolazi
     * (npr. stara instalacija kontrolera bez objave porta, port zauzet ili blokiran): korak ne uspije, posao dobiva
     * kod {@value #AGENT_UNREACHABLE}, a node radi dalje uz SSH čitanje metrika.
     */
    boolean probe(Job j, String name, String url) {
        JobStep step = j.step("Veza noda sa slušateljem agenata na gatewayu (" + url + ")");
        String reason = "nema odgovora";
        for (int attempt = 1; attempt <= PROBE_ATTEMPTS; attempt++) {
            try (NodeExecutor ex = executors.forNode(name)) {
                ExecResult r = ex.exec(probeCommand(url), PROBE_TIMEOUT);
                String out = (r.stdout() + "\n" + r.stderr()).strip();
                if (r.ok() || out.matches("(?s).*\\b401\\b.*")) {
                    step.ok("slušatelj odgovara");
                    return true;
                }
                reason = out.isEmpty() ? "izlaz " + r.exitCode() : out.lines().reduce((a, b) -> b).orElse(out);
            } catch (RuntimeException e) {
                reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            if (attempt < PROBE_ATTEMPTS && !sleep(PROBE_GAP)) break;
        }
        unreachable(j, step, reason);
        return false;
    }

    /**
     * Port odgovara, ali to ne dokazuje cijeli put (drugi servis na portu, izvor nakon NAT-a nije wg IP noda, pomaknut
     * sat): čeka se prvi push agenta nakon početka posla, najviše {@link #pushWait}.
     */
    void awaitPush(Job j, String name, java.time.Instant since) {
        if (pushWait.isZero()) return;
        JobStep step = j.step("Prvi push agenta");
        long end = System.nanoTime() + pushWait.toNanos();
        while (true) {
            java.time.Instant last = lastPush.apply(name);
            if (last != null && !last.isBefore(since)) {
                step.ok("uzorak stigao " + last);
                return;
            }
            if (System.nanoTime() >= end || !sleep(java.time.Duration.ofMillis(250))) break;
        }
        unreachable(j, step, "nijedan push agenta u " + pushWait.toSeconds() + " s (izvor nakon NAT-a nije wg IP noda, "
                + "sat noda pomaknut ili ključ ne odgovara)");
    }

    private static void unreachable(Job j, JobStep step, String reason) {
        j.code(AGENT_UNREACHABLE);
        step.fail(AGENT_UNREACHABLE + ": " + (reason.length() > 300 ? reason.substring(0, 300) : reason)
                + "; metrike noda i dalje idu SSH-om");
    }

    private static boolean sleep(java.time.Duration d) {
        try {
            Thread.sleep(d.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static String probeCommand(String url) {
        return "docker exec " + BackupInstaller.METRICS_CONTAINER + " timeout 8 wget -T 5 -O /dev/null --post-data= '"
                + url + "' 2>&1";
    }

    static NodeConfig.Mode parse(String mode) {
        if (NodeConfig.Mode.SSH.yamlValue().equals(mode)) return NodeConfig.Mode.SSH;
        if (NodeConfig.Mode.AGENT.yamlValue().equals(mode)) return NodeConfig.Mode.AGENT;
        throw new IllegalArgumentException("Način rada mora biti ssh ili agent");
    }

    /** 422: edge ne može u agent način (na njemu radi kontroler, kojem agent šalje). */
    public static ValidationException agentNotOnEdge(String node) {
        return new ValidationException(List.of(new Violation("AGENT_NOT_ON_EDGE", null, "Gateway " + node
                + " ne može u agent način: na njemu je kontroler")));
    }
}
