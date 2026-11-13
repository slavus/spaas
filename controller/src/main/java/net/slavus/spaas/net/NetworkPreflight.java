package net.slavus.spaas.net;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.MoveRuns;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Provjera prije prebacivanja mreže ({@code GET /api/cluster/network/preflight}): samo čita (SSH na svaki node), ništa
 * ne mijenja. Blokade sprečavaju prebacivanje, a upozorenja ({@code FIREWALL_DEFERRED}, {@code FIREWALL_OPEN}; pri
 * povratku na WireGuard i {@code NODE_UNREACHABLE}: node se preskače) admin mora izričito prihvatiti.
 * Prema Swarmu se provjeravaju svi nodeovi (i edge, gdje ide {@code swarm init}); prema WireGuardu samo dostupnost i
 * zauzetost (povratak mora raditi uvijek, i iz pola prijelaza).
 */
@ApplicationScoped
public class NetworkPreflight {

    public static final int MIN_DOCKER_MAJOR = 24;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern CIDR = Pattern.compile("([0-9]{1,3}(?:\\.[0-9]{1,3}){3})/([0-9]{1,2})");

    /** Jedan nalaz provjere; {@code node} je null za nalaz klastera. */
    public record Problem(String code, String node, String message) {}

    /** Što se na nodeu mijenja: servisi kojima se compose prepisuje (kratki prekid izloženog kontejnera). */
    public record NodePlan(String node, List<String> services) {}

    public record Preflight(List<Problem> blockers, List<Problem> warnings, List<NodePlan> plan) {

        /** Kodovi upozorenja koja treba prihvatiti. */
        public List<String> riskCodes() {
            return warnings.stream().map(Problem::code).distinct().toList();
        }
    }

    private NodeExecutors executors;
    private NodeOps nodeOps;
    private ServiceBusy serviceBusy;
    /** Premještanja servisa u tijeku (stanje {@code running} ili {@code commit-unknown}). */
    private Supplier<List<String>> movesRunning;

    NetworkPreflight() {}

    @Inject
    public NetworkPreflight(NodeExecutors executors, NodeOps nodeOps, ServiceBusy serviceBusy, MoveRuns moveRuns) {
        this(executors, nodeOps, serviceBusy, () -> {
            List<String> out = new ArrayList<>();
            moveRuns.inState(MoveRuns.RUNNING).forEach(r -> out.add(r.service()));
            moveRuns.inState(MoveRuns.COMMIT_UNKNOWN).forEach(r -> out.add(r.service()));
            return out;
        });
    }

    public NetworkPreflight(NodeExecutors executors, NodeOps nodeOps, ServiceBusy serviceBusy,
            Supplier<List<String>> movesRunning) {
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.serviceBusy = serviceBusy;
        this.movesRunning = movesRunning;
    }

    /** Ne-edge nodeovi klastera po imenu: redoslijed primjene. */
    public static List<String> remoteNodes(ClusterState state) {
        return state.nodes().keySet().stream().filter(n -> !n.equals(state.cluster().edgeNode())).sorted().toList();
    }

    /** Servisi po nodeu kojima se compose za mrežu {@code to} mijenja. */
    public static List<NodePlan> plan(ClusterState state, ClusterConfig.Network to) {
        Map<String, List<String>> byNode = new LinkedHashMap<>();
        for (String n : remoteNodes(state)) byNode.put(n, new ArrayList<>());
        for (String path : NetworkRewrite.rewrite(state, to).keySet()) {
            String svc = path.split("/")[1];
            ServiceSpec spec = state.services().get(svc);
            byNode.computeIfAbsent(spec.node(), k -> new ArrayList<>()).add(svc);
        }
        return byNode.entrySet().stream().map(e -> new NodePlan(e.getKey(), List.copyOf(e.getValue()))).toList();
    }

    public Preflight check(ClusterState state, ClusterConfig.Network to) {
        List<Problem> blockers = new ArrayList<>();
        List<Problem> warnings = new ArrayList<>();
        ClusterConfig c = state.cluster();
        ClusterConfig.Swarm swarm = c.swarmSettings();
        boolean toSwarm = to == ClusterConfig.Network.SWARM;
        // povratak na mrežu s koje je nedovršeni prijelaz krenuo: prijelaz u tijeku nije blokada
        boolean revert = c.networkMigration() != null && to.yamlValue().equals(c.networkMigration().from());
        // prijelaz na WireGuard (povratak ili nastavak) mora moći i bez trajno nedostupnog noda: nedostupnost je tada
        // rizik koji admin izričito prihvaća, a node se preskače
        List<Problem> unreachable = !toSwarm && c.networkMigration() != null ? warnings : blockers;

        if (c.networkMigration() != null && !revert) {
            blockers.add(new Problem("MIGRATION_ACTIVE", null, "Prebacivanje mreže (" + c.networkMigration().from()
                    + " → " + c.networkMigration().to() + ") nije dovršeno: nastavi ga ili ga vrati"));
        }
        if (toSwarm) {
            for (String cidr : List.of(swarm.addrPool(), swarm.overlaySubnet())) {
                if (overlaps(cidr, c.wgSubnet())) {
                    blockers.add(new Problem("SUBNET_OVERLAP", null, "Podmreža " + cidr + " preklapa WireGuard "
                            + c.wgSubnet() + "; promijeni swarm u cluster.yml"));
                }
            }
        }
        for (String svc : serviceBusy.claimed()) {
            blockers.add(new Problem("SERVICE_BUSY", null, "Servis " + svc + " je zauzet: "
                    + serviceBusy.reason(svc).orElse("posao u tijeku")));
        }
        for (String svc : movesRunning.get()) {
            blockers.add(new Problem("MOVE_IN_PROGRESS", null, "Premještanje servisa " + svc + " nije dovršeno"));
        }
        for (ServiceSpec s : state.services().values()) {
            if (s.adoption() != null && s.adoption().state() == ServiceSpec.Adoption.State.CONVERTING) {
                blockers.add(new Problem("CONVERSION_IN_PROGRESS", null, "Usklađivanje preuzetog servisa " + s.name()
                        + " nije dovršeno: dovrši ga ili ga vrati prije prebacivanja mreže"));
            }
        }

        List<String> nodes = new ArrayList<>();
        if (toSwarm) nodes.add(c.edgeNode());
        nodes.addAll(remoteNodes(state));
        for (String name : nodes) {
            NodeConfig node = state.nodes().get(name);
            if (node == null) {
                blockers.add(new Problem("NODE_UNREACHABLE", name, "Node " + name + " ne postoji u nodes/"));
                continue;
            }
            nodeOps.busy(name).ifPresent(what -> blockers.add(new Problem("SERVICE_BUSY", name, "Na nodeu " + name
                    + " radi druga operacija: " + what)));
            if (toSwarm && (node.wgIp() == null || node.wgIp().isBlank())) {
                blockers.add(new Problem("NO_WG_IP", name, "Node " + name + " nema WireGuard adresu; swarm ide samo"
                        + " preko wg0"));
            }
            String policy = node.effectiveFirewallPolicy();
            if (toSwarm && NodeConfig.FIREWALL_DEFERRED.equals(policy)) {
                warnings.add(new Problem("FIREWALL_DEFERRED", name, "Vatrozid noda " + name + " nije primijenjen"
                        + " (odgođen): VXLAN 4789/udp swarma sluša na svim sučeljima i mogao bi biti otvoren prema"
                        + " internetu"));
            } else if (toSwarm && !NodeConfig.FIREWALL_DENY.equals(policy)) {
                warnings.add(new Problem("FIREWALL_OPEN", name, "Vatrozid noda " + name + " ne odbija dolazni promet"
                        + " (politika " + policy + "): VXLAN 4789/udp swarma sluša na svim sučeljima i mogao bi biti otvoren prema internetu"));
            }
            checkNode(state, node, toSwarm, blockers, unreachable);
        }
        return new Preflight(List.copyOf(blockers), List.copyOf(warnings), plan(state, to));
    }

    /** SSH provjere jednog noda: dostupnost, verzija Dockera, swarm i (prema Swarmu) podmreže. */
    private void checkNode(ClusterState state, NodeConfig node, boolean toSwarm, List<Problem> blockers,
            List<Problem> unreachable) {
        String name = node.name();
        ClusterConfig.Swarm swarm = state.cluster().swarmSettings();
        try (NodeExecutor ex = executors.forNode(name)) {
            ExecResult v = ex.exec("docker version --format '{{.Server.Version}}'", TIMEOUT);
            if (!v.ok()) {
                unreachable.add(new Problem("NODE_UNREACHABLE", name, "Docker na nodeu " + name + " ne odgovara: "
                        + SwarmOps.output(v)));
                return;
            }
            if (!toSwarm) return;
            if (name.equals(state.cluster().edgeNode())) {
                // upstreami preko overlaya trebaju Caddy kojim spaas upravlja (spaja se na overlay)
                String compose = node.basePath() + "/" + state.cluster().caddyDir() + "/compose.yml";
                if (!net.slavus.spaas.caddy.CaddyApplier.isSpaasCaddy(ex.read(compose).orElse(null))) {
                    blockers.add(new Problem("CADDY_NOT_TAKEN_OVER", name, compose + " ne pokreće spaas/caddy: Swarm"
                            + " traži preuzet Caddy na edgeu"));
                }
            }
            int major = major(v.stdout().strip());
            if (major < MIN_DOCKER_MAJOR) {
                blockers.add(new Problem("DOCKER_TOO_OLD", name, "Docker " + v.stdout().strip() + " na nodeu " + name
                        + " je prestar za swarm overlay (treba " + MIN_DOCKER_MAJOR + " ili noviji)"));
            }
            SwarmOps.SwarmInfo info = SwarmOps.info(ex);
            boolean ours = false;
            if (!info.inactive()) {
                String known = swarm.clusterId();
                // worker ne vidi ID swarma: pripadnost se onda prepoznaje po adresi managera (edge wg IP)
                ours = known != null && (Objects.equals(known, info.clusterId())
                        || (info.clusterId() == null && managerIsEdge(ex, state)));
                if (!ours) {
                    blockers.add(new Problem("SWARM_FOREIGN", name, "Node " + name + " je već u drugom swarmu ("
                            + (info.clusterId() == null ? info.state() : info.clusterId()) + "); spaas ga ne"
                            + " napušta ni ne mijenja"));
                }
            }
            for (String[] net : networks(ex)) {
                // vlastiti swarm (ingress, docker_gwbridge, overlay) pri nastavku nije sudar
                if (ours && ("swarm".equals(net[1]) || "docker_gwbridge".equals(net[0]))) continue;
                for (int i = 2; i < net.length; i++) {
                    for (String cidr : List.of(swarm.addrPool(), swarm.overlaySubnet())) {
                        if (overlaps(cidr, net[i])) {
                            blockers.add(new Problem("SUBNET_OVERLAP", name, "Dockerova mreža " + net[0] + " ("
                                    + net[i] + ") na nodeu " + name + " preklapa " + cidr));
                        }
                    }
                }
            }
            ExecResult routes = ex.exec("ip -4 route", TIMEOUT);
            if (routes.ok()) {
                for (String line : routes.stdout().split("\n")) {
                    String[] t = line.strip().split("\\s+");
                    // ruta prema jednom hostu nema prefiks (10.249.0.5 via …): /32
                    if (t.length > 0 && t[0].matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) t[0] = t[0] + "/32";
                    // rute Dockerovih bridge mreža su već provjerene kao mreže
                    if (t.length == 0 || !CIDR.matcher(t[0]).matches() || dockerBridgeRoute(line)) continue;
                    for (String cidr : List.of(swarm.addrPool(), swarm.overlaySubnet())) {
                        if (overlaps(cidr, t[0])) {
                            blockers.add(new Problem("SUBNET_OVERLAP", name, "Ruta " + t[0] + " na nodeu " + name
                                    + " preklapa " + cidr));
                        }
                    }
                }
            }
        } catch (SwarmOps.SwarmException e) {
            unreachable.add(new Problem("NODE_UNREACHABLE", name, e.getMessage()));
        } catch (RuntimeException e) {
            unreachable.add(new Problem("NODE_UNREACHABLE", name, "Node " + name + " nije dostupan: "
                    + SwarmOps.redact(String.valueOf(e.getMessage()))));
        }
    }

    /** Ruta Dockerove bridge mreže je već provjerena kao mreža ({@link #networks}); ne broji se dvaput. */
    private static boolean dockerBridgeRoute(String line) {
        return line.contains(" dev br-") || line.contains(" dev docker0") || line.contains(" dev docker_gwbridge");
    }

    /** Worker u swarmu čiji je manager edge ({@code RemoteManagers} sadrži wg IP edgea). */
    private static boolean managerIsEdge(NodeExecutor ex, ClusterState state) {
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        if (edge == null || edge.wgIp() == null) return false;
        ExecResult r = ex.exec("docker info --format '{{json .Swarm.RemoteManagers}}'", TIMEOUT);
        return r.ok() && r.stdout().contains("\"" + edge.wgIp() + ":2377\"");
    }

    /** Dockerove mreže noda: {@code [ime, scope, podmreže…]}. */
    private static List<String[]> networks(NodeExecutor ex) {
        ExecResult r = ex.exec("docker network ls -q | xargs -r docker network inspect --format "
                + "'{{.Name}} {{.Scope}} {{range .IPAM.Config}}{{.Subnet}} {{end}}'", TIMEOUT);
        if (!r.ok()) throw new SwarmOps.SwarmException("docker network inspect: " + SwarmOps.output(r));
        List<String[]> out = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            if (!line.isBlank()) out.add(line.strip().split("\\s+"));
        }
        return out;
    }

    static int major(String version) {
        Matcher m = Pattern.compile("^v?([0-9]+)").matcher(version);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** Dijele li dva IPv4 CIDR-a ijednu adresu; ne-IPv4 zapis (npr. IPv6 podmreža) se ne preklapa. */
    static boolean overlaps(String a, String b) {
        long[] x = range(a);
        long[] y = range(b);
        return x != null && y != null && x[0] <= y[1] && y[0] <= x[1];
    }

    private static long[] range(String cidr) {
        Matcher m = cidr == null ? null : CIDR.matcher(cidr.strip());
        if (m == null || !m.matches()) return null;
        long ip = 0;
        for (String p : m.group(1).split("\\.")) {
            int o = Integer.parseInt(p);
            if (o > 255) return null;
            ip = ip << 8 | o;
        }
        int prefix = Integer.parseInt(m.group(2));
        if (prefix > 32) return null;
        long size = 1L << (32 - prefix);
        long start = ip & ~(size - 1) & 0xFFFFFFFFL;
        return new long[] {start, start + size - 1};
    }
}
