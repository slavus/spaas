package net.slavus.spaas.net;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;

/**
 * Članstvo ne-edge noda u spaasovom swarmu ({@code swarm.members} u cluster.yml): pridruživanje (prijelaz mreže,
 * zadnji korak pripreme noda u Swarm načinu), odlazak i uklanjanje s managera (uklanjanje noda). Tuđi swarm se nikad
 * ne mijenja.
 */
public final class SwarmMembership {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private SwarmMembership() {}

    /** {@code swarm.members} u korijenu cluster.yml s ({@code member}) ili bez noda; prazan popis nestaje. */
    public static void set(ObjectNode root, String node, boolean member) {
        ObjectNode sw = root.get("swarm") instanceof ObjectNode o ? o : null;
        if (sw == null) {
            if (!member) return;
            sw = root.putObject("swarm");
        }
        List<String> members = new ArrayList<>();
        if (sw.get("members") instanceof ArrayNode a) a.forEach(n -> members.add(n.asText()));
        members.remove(node);
        if (member) members.add(node);
        if (members.isEmpty()) {
            sw.remove("members");
        } else {
            ArrayNode a = sw.putArray("members");
            members.stream().sorted().forEach(a::add);
        }
        if (sw.isEmpty()) root.remove("swarm");
    }

    /** Node je u swarmu koji je stvorio spaas: isti ID (manager) ili, za workera, edge kao manager. */
    public static boolean inOurSwarm(NodeExecutor ex, SwarmOps.SwarmInfo info, ClusterState s) {
        String known = s.cluster().swarmSettings().clusterId();
        if (known == null || info.inactive()) return false;
        if (info.clusterId() != null) return known.equals(info.clusterId());
        NodeConfig edge = s.nodes().get(s.cluster().edgeNode());
        if (edge == null || edge.wgIp() == null) return false;
        ExecResult r = ex.exec("docker info --format '{{json .Swarm.RemoteManagers}}'", TIMEOUT);
        return r.ok() && r.stdout().contains("\"" + edge.wgIp() + ":2377\"");
    }

    /**
     * Pridružuje node spaasovom swarmu (join token s edgea, samo u memoriji); node koji je već član ostaje kakav jest.
     * Vraća opis za korak posla.
     *
     * @throws SwarmOps.SwarmException tuđi swarm, edge nije manager spaasovog swarma, neuspio join
     */
    public static String join(NodeExecutors executors, ClusterState s, String node) {
        NodeConfig n = s.nodes().get(node);
        NodeConfig edge = s.nodes().get(s.cluster().edgeNode());
        if (n == null || n.wgIp() == null) throw new SwarmOps.SwarmException("Node " + node + " nema wg IP");
        if (edge == null || edge.wgIp() == null) throw new SwarmOps.SwarmException("Edge nema wg IP");
        try (NodeExecutor ex = executors.forNode(node)) {
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            if (!info.inactive()) {
                if (inOurSwarm(ex, info, s)) return "već član swarma";
                throw new SwarmOps.SwarmException("Node " + node + " je u drugom swarmu; spaas ga ne mijenja");
            }
            String token;
            try (NodeExecutor e = executors.forNode(edge.name())) {
                SwarmOps.SwarmInfo m = SwarmOps.info(e);
                String known = s.cluster().swarmSettings().clusterId();
                if (!m.manager() || known == null || !known.equals(m.clusterId())) {
                    throw new SwarmOps.SwarmException("Edge nije manager spaasovog swarma");
                }
                token = SwarmOps.joinToken(e);
            }
            SwarmOps.join(ex, token, edge.wgIp(), n.wgIp());
            return "pridružen swarmu (worker, " + n.wgIp() + ")";
        }
    }

    /**
     * Uklanjanje noda iz swarma: {@code docker swarm leave} na nodeu (najbolje što može: node može biti nedostupan) pa
     * {@code docker node rm --force} na manageru za svaki node swarma s tim wg IP-om. Null kad je uspjelo, inače
     * upozorenje.
     */
    public static String remove(NodeExecutors executors, ClusterState s, NodeConfig n) {
        List<String> problems = new ArrayList<>();
        try (NodeExecutor ex = executors.forNode(n.name())) {
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            if (inOurSwarm(ex, info, s)) SwarmOps.leave(ex, false);
        } catch (RuntimeException e) {
            problems.add("swarm leave na " + n.name() + ": " + SwarmOps.redact(String.valueOf(e.getMessage())));
        }
        NodeConfig edge = s.nodes().get(s.cluster().edgeNode());
        if (edge != null && n.wgIp() != null) {
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                ExecResult r = ex.exec("for id in $(docker node ls -q); do [ \"$(docker node inspect --format "
                        + "'{{.Status.Addr}}' \"$id\")\" = " + quote(n.wgIp()) + " ] && docker node rm --force \"$id\";"
                        + " done; true", TIMEOUT);
                if (!r.ok()) problems.add("docker node rm na " + edge.name() + ": " + SwarmOps.output(r));
            } catch (RuntimeException e) {
                problems.add("docker node rm na " + edge.name() + ": " + SwarmOps.redact(String.valueOf(e.getMessage())));
            }
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }
}
