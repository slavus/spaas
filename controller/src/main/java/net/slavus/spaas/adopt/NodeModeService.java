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
import net.slavus.spaas.backup.BackupInstallJobs;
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
 * posao (koji drži node do kraja) instalira {@code spaas-node}: ključ ide na node kroz stdin u
 * {@code /etc/spaas/agent/key} (0600) ili se briše, novi {@code .env} i {@code docker compose up -d metrics}. Mijenja se
 * samo kontejner {@code spaas-metrics} (osim kad je image {@code spaas/node} star, kao kod svake instalacije).
 *
 * <p>Edge ne može u agent način ({@code AGENT_NOT_ON_EDGE}: na njemu je kontroler); node i edge moraju imati wg IP
 * ({@code NO_WG_IP}). Upozorenje {@code AGENT_PORT_PUBLIC}: vatrozid edgea ne odbija nove veze ({@code deferred} ili
 * {@code allow}), pa je port 7080 dostupan i izvana (zahtjeve i dalje štite potpis i provjera izvorne adrese).
 */
@ApplicationScoped
public class NodeModeService {

    static final String HOLDER = "promjena načina rada noda";
    static final String AUDIT_AGENT = "node u agent način";
    static final String AUDIT_SSH = "node u SSH način";
    static final int AGENT_PORT = 7080;

    public record Warning(String code, String message) {}

    /** {@code commit}: novi commit ili HEAD kad se ništa nije promijenilo; {@code jobId}: posao na nodeu. */
    public record Result(String commit, String jobId, List<Warning> warnings) {}

    private record Planned(String commit, boolean agent, List<Warning> warnings) {}

    private final GitStore git;
    private final NodeOps ops;
    private final BackupInstallJobs jobs;
    private final Audit audit;

    @Inject
    public NodeModeService(GitStore git, NodeOps ops, BackupInstallJobs jobs, Audit audit) {
        this.git = git;
        this.ops = ops;
        this.jobs = jobs;
        this.audit = audit;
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
            job = jobs.node(name, author, ops, () -> ops.release(name));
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
            if (node.wgIp() == null || edge == null || edge.wgIp() == null) {
                String which = node.wgIp() == null ? "node " + name : "edge " + edgeName;
                throw new ValidationException(List.of(new Violation("NO_WG_IP", null, which + " nema wg IP; agent "
                        + "šalje metrike preko wg0, pa najprije treba WireGuard")));
            }
            if (!NodeConfig.FIREWALL_DENY.equals(edge.effectiveFirewallPolicy())) {
                warnings.add(new Warning("AGENT_PORT_PUBLIC", "Vatrozid edgea " + edgeName + " ne odbija nove veze ("
                        + edge.effectiveFirewallPolicy() + "), pa je port " + AGENT_PORT + " dostupan i izvana; "
                        + "zahtjeve agenta i dalje štite ključ noda i provjera wg adrese"));
            }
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
        if (writes.isEmpty() && deletes.isEmpty()) {
            return new Planned(head, agent, warnings);
        }
        String commit = CommitPush.run(git, head, writes, deletes,
                "nodeovi: " + name + (agent ? " u agent načinu" : " u SSH načinu"), author);
        audit.record(author, agent ? AUDIT_AGENT : AUDIT_SSH, name);
        return new Planned(commit, agent, warnings);
    }

    static NodeConfig.Mode parse(String mode) {
        if (NodeConfig.Mode.SSH.yamlValue().equals(mode)) return NodeConfig.Mode.SSH;
        if (NodeConfig.Mode.AGENT.yamlValue().equals(mode)) return NodeConfig.Mode.AGENT;
        throw new IllegalArgumentException("Način rada mora biti ssh ili agent");
    }

    /** 422: edge ne može u agent način (na njemu radi kontroler, kojem agent šalje). */
    public static ValidationException agentNotOnEdge(String node) {
        return new ValidationException(List.of(new Violation("AGENT_NOT_ON_EDGE", null, "Edge " + node
                + " ne može u agent način: na njemu je kontroler")));
    }
}
