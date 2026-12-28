package net.slavus.spaas.net;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.testsupport.MemGit;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NetworkPreflightTest {

    static final String INACTIVE = "{\"NodeID\":\"\",\"LocalNodeState\":\"inactive\",\"ControlAvailable\":false,"
            + "\"Cluster\":null}";

    final Map<String, RecordingExecutor> nodes = new HashMap<>();
    final NodeOps nodeOps = new NodeOps();
    final ServiceBusy busy = new ServiceBusy();
    final List<String> moves = new ArrayList<>();
    NetworkPreflight preflight;

    static RecordingExecutor node(String swarmInfo, String networks, String routes) {
        return new RecordingExecutor()
                .when("docker version", new ExecResult(0, "27.3.1\n", ""))
                .when("docker info --format '{{json .Swarm}}'", new ExecResult(0, swarmInfo + "\n", ""))
                .when("docker info --format '{{json .Swarm.RemoteManagers}}'", new ExecResult(0,
                        "[{\"NodeID\":\"m\",\"Addr\":\"10.10.0.1:2377\"}]\n", ""))
                .when("docker network ls", new ExecResult(0, networks, ""))
                .when("ip -4 route", new ExecResult(0, routes, ""));
    }

    /** Edge sa spaas Caddyjem. */
    static RecordingExecutor edge(String swarmInfo, String networks) {
        return node(swarmInfo, networks, ROUTES).spaasCaddy("/services/caddy")
                .when(c -> c.equals("docker node ls -q"), () -> new ExecResult(0, "e\nw\n", ""));
    }

    static final String NETS = "bridge local 172.17.0.0/16 \nhost local \nnone local \nedge local 172.18.0.0/16 \n";
    static final String ROUTES = "default via 203.0.113.1 dev eth0\n10.10.0.0/24 dev wg0 proto kernel scope link\n"
            + "172.17.0.0/16 dev docker0 proto kernel scope link src 172.17.0.1\n";

    @BeforeEach
    void setUp() {
        nodes.put("edge", edge(INACTIVE, NETS));
        nodes.put("n2", node(INACTIVE, NETS, ROUTES));
        preflight = new NetworkPreflight(nodes::get, nodeOps, busy, () -> moves);
    }

    static ClusterState state(String clusterExtra, String n2Extra) {
        return ClusterState.load(new MemGit()
                .put("cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"
                        + "allowServicesOnEdge: true\n" + clusterExtra)
                .put("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n"
                        + "firewallPolicy: deny\n")
                .put("nodes/n2.yml", "name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n"
                        + (n2Extra.contains("firewallPolicy") ? "" : "firewallPolicy: deny\n") + n2Extra)
                .put("services/app/app.yml", "name: app\nnode: n2\ndomain: app.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\nhostPort: 18000\n")
                .put("services/app/compose.yml", NetworkRewriteTest.GENERATED));
    }

    static List<String> codes(List<NetworkPreflight.Problem> ps) {
        return ps.stream().map(p -> p.code() + (p.node() == null ? "" : "@" + p.node())).toList();
    }

    @Test
    void cleanClusterHasPlan() {
        NetworkPreflight.Preflight p = preflight.check(state("", ""), Network.SWARM);
        assertEquals(List.of(), p.blockers());
        assertEquals(List.of(), p.warnings());
        assertEquals(List.of(new NetworkPreflight.NodePlan("n2", List.of("app"))), p.plan());
        // bez preuzetog Caddyja na edgeu overlay nema tko koristiti
        nodes.put("edge", node(INACTIVE, NETS, ROUTES));
        assertEquals(List.of("CADDY_NOT_TAKEN_OVER@edge"),
                codes(preflight.check(state("", ""), Network.SWARM).blockers()));
    }

    @Test
    void preflightRejectsOverlappingPool() {
        // Dockerova mreža u 10.0.0.0/8 (npr. stari compose s vlastitim poolom) i ruta prema overlayu
        nodes.put("n2", node(INACTIVE, NETS + "stari_default local 10.248.3.0/24 \n",
                ROUTES + "10.249.0.0/16 via 10.10.0.9 dev wg0\n"));
        NetworkPreflight.Preflight p = preflight.check(state("", ""), Network.SWARM);
        assertEquals(List.of("SUBNET_OVERLAP@n2", "SUBNET_OVERLAP@n2"), codes(p.blockers()));
        assertTrue(p.blockers().get(0).message().contains("stari_default"), p.blockers().get(0).message());
        assertTrue(p.blockers().get(1).message().contains("10.249.0.0/16"), p.blockers().get(1).message());
        // pool koji preklapa WireGuard
        NetworkPreflight.Preflight wg = preflight.check(state("wgSubnet: 10.248.5.0/24\n", ""), Network.SWARM);
        assertTrue(codes(wg.blockers()).contains("SUBNET_OVERLAP"), codes(wg.blockers()).toString());
        // prema WireGuardu podmreže nisu bitne
        assertEquals(List.of(), preflight.check(state("network: swarm\n", ""), Network.WIREGUARD).blockers());
    }

    @Test
    void foreignSwarmRefused() {
        nodes.put("n2", node("{\"NodeID\":\"x\",\"LocalNodeState\":\"active\",\"ControlAvailable\":true,"
                + "\"Cluster\":{\"ID\":\"tudji\"}}", NETS, ROUTES));
        NetworkPreflight.Preflight p = preflight.check(state("", ""), Network.SWARM);
        assertEquals(List.of("SWARM_FOREIGN@n2"), codes(p.blockers()));
        // i kad cluster.yml ima vlastiti ID, drugi ID je tuđi
        assertEquals(List.of("SWARM_FOREIGN@n2"),
                codes(preflight.check(state("swarm:\n  clusterId: nas\n", ""), Network.SWARM).blockers()));
        // provjera ništa ne mijenja na nodeu
        assertTrue(nodes.get("n2").commands().stream().noneMatch(c -> c.contains("swarm leave")
                || c.contains("swarm join") || c.contains("network create")), nodes.get("n2").commands().toString());
    }

    @Test
    void ownSwarmAccepted() {
        String ingress = "ingress swarm 10.248.0.0/24 \ndocker_gwbridge local 172.19.0.0/16 \n"
                + "spaas-overlay swarm 10.249.0.0/24 \n";
        nodes.put("edge", edge("{\"NodeID\":\"e\",\"LocalNodeState\":\"active\",\"ControlAvailable\":true,"
                + "\"Cluster\":{\"ID\":\"nas\"}}", NETS + ingress));
        // worker ne vidi ID swarma: manager je edge
        nodes.put("n2", node("{\"NodeID\":\"w\",\"LocalNodeState\":\"active\",\"ControlAvailable\":false,"
                + "\"Cluster\":null}", NETS + ingress, ROUTES));
        NetworkPreflight.Preflight p = preflight.check(state("swarm:\n  clusterId: nas\n", ""), Network.SWARM);
        assertEquals(List.of(), p.blockers());
    }

    @Test
    void deferredFirewallNeedsAcceptedRisk() {
        NetworkPreflight.Preflight p = preflight.check(state("", "firewallPolicy: deferred\n"), Network.SWARM);
        assertEquals(List.of(), p.blockers());
        assertEquals(List.of("FIREWALL_DEFERRED@n2"), codes(p.warnings()));
        assertEquals(List.of("FIREWALL_DEFERRED"), p.riskCodes());
        assertTrue(p.warnings().get(0).message().contains("4789/udp"));
    }

    @Test
    void busyServiceBlocks() {
        assertTrue(busy.claim("app", "vraćanje backupa"));
        moves.add("blog");
        nodeOps.claim("n2", "ažuriranje OS-a");
        ClusterState s = state("networkMigration:\n  from: wireguard\n  to: swarm\n  pending: [n2]\n", "");
        List<String> c = codes(preflight.check(s, Network.SWARM).blockers());
        assertTrue(c.containsAll(List.of("SERVICE_BUSY", "MOVE_IN_PROGRESS", "SERVICE_BUSY@n2")), c.toString());
        // stari Docker i node bez wg IP-a
        busy.release("app");
        moves.clear();
        nodeOps.release("n2");
        RecordingExecutor old = new RecordingExecutor().when("docker version", new ExecResult(0, "20.10.24\n", ""))
                .when("docker info --format '{{json .Swarm}}'", new ExecResult(0, INACTIVE, ""))
                .when("docker network ls", new ExecResult(0, NETS, ""));
        nodes.put("n2", old);
        assertEquals(List.of("DOCKER_TOO_OLD@n2"), codes(preflight.check(state("", ""), Network.SWARM).blockers()));
        nodes.put("n2", new RecordingExecutor().when("docker version", new ExecResult(255, "", "ssh: no route")));
        assertEquals(List.of("NODE_UNREACHABLE@n2"), codes(preflight.check(state("", ""), Network.SWARM).blockers()));
    }
    /** Swarm izlaže VXLAN na svim sučeljima: svaki vatrozid koji ne odbija dolazni promet je rizik za prihvatiti. */
    @Test
    void firewallNotDenyIsRisk() {
        assertEquals(List.of("FIREWALL_OPEN@n2"),
                codes(preflight.check(state("", "firewallPolicy: allow\n"), Network.SWARM).warnings()));
        // preuzeti server bez zapisane politike: vatrozid je odgođen
        assertEquals(List.of("FIREWALL_DEFERRED@n2"),
                codes(preflight.check(state("", "firewallPolicy: deferred\n"), Network.SWARM).warnings()));
        assertEquals(List.of(), preflight.check(state("", ""), Network.SWARM).warnings());
        // prema WireGuardu vatrozid nije bitan
        assertEquals(List.of(), preflight.check(state("network: swarm\n", "firewallPolicy: allow\n"),
                Network.WIREGUARD).warnings());
    }

    static final String MIGRATION = "network: swarm\nnetworkMigration:\n  from: wireguard\n  to: swarm\n"
            + "  pending: [n2]\n";

    /**
     * Ni povratak (prema {@code from}) ni nastavak (prema {@code to}) nisu blokirani prijelazom u tijeku: oba se
     * potvrđuju kroz ovu provjeru (start i resume sami odbijaju krivi slučaj).
     */
    @Test
    void migrationIsNotABlockerForRevertOrResume() {
        assertEquals(List.of(), codes(preflight.check(state(MIGRATION, ""), Network.WIREGUARD).blockers()));
        assertEquals(List.of(), codes(preflight.check(state(MIGRATION, ""), Network.SWARM).blockers()));
    }

    /** Worker čiji NodeID manager ne zna (stari swarm s istim managerom) je tuđi. */
    @Test
    void staleWorkerIsForeign() {
        nodes.put("edge", edge("{\"NodeID\":\"e\",\"LocalNodeState\":\"active\",\"ControlAvailable\":true,"
                + "\"Cluster\":{\"ID\":\"nas\"}}", NETS));
        nodes.put("n2", node("{\"NodeID\":\"stari\",\"LocalNodeState\":\"active\",\"ControlAvailable\":false,"
                + "\"Cluster\":null}", NETS, ROUTES));
        assertEquals(List.of("SWARM_FOREIGN@n2"),
                codes(preflight.check(state("swarm:\n  clusterId: nas\n", ""), Network.SWARM).blockers()));
    }

    /** Nedostupan node je pri prijelazu na WireGuard rizik (preskakanje), i iz dovršenog Swarma; prema Swarmu blokada. */
    @Test
    void unreachableNodeIsRiskOnlyTowardsWireguard() {
        nodes.put("n2", new RecordingExecutor().when("docker version", new ExecResult(255, "", "ssh: no route")));
        NetworkPreflight.Preflight back = preflight.check(state(MIGRATION, ""), Network.WIREGUARD);
        assertEquals(List.of(), back.blockers());
        assertEquals(List.of("NODE_UNREACHABLE"), back.riskCodes());
        assertEquals(List.of("NODE_UNREACHABLE@n2"), codes(preflight.check(state("", ""), Network.SWARM).blockers()));
        // i nakon dovršenog prijelaza na Swarm: povratak na WireGuard radi u svakom trenutku (node se preskače)
        NetworkPreflight.Preflight done = preflight.check(state("network: swarm\n", ""), Network.WIREGUARD);
        assertEquals(List.of(), done.blockers());
        assertEquals(List.of("NODE_UNREACHABLE"), done.riskCodes());
    }

    /** Ruta prema jednom hostu (bez prefiksa) u podmreži overlaya je sudar. */
    @Test
    void hostRouteWithoutPrefixIsChecked() {
        nodes.put("n2", node(INACTIVE, NETS, ROUTES + "10.249.0.5 via 10.10.0.9 dev wg0\n"));
        assertEquals(List.of("SUBNET_OVERLAP@n2"), codes(preflight.check(state("", ""), Network.SWARM).blockers()));
    }

    /** Korisnikov Caddy: Swarm nije podržan ni kad je na gatewayu ostao compose spaas Caddyja. */
    @Test
    void externalCaddyBlocksSwarm() {
        assertEquals(List.of("CADDY_EXTERNAL@edge"), codes(preflight.check(state(
                "caddy:\n  takenOver: false\n  mode: external\n  container: moj-caddy\n", ""), Network.SWARM)
                .blockers()));
    }
}
