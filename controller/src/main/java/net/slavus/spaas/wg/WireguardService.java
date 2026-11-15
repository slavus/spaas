package net.slavus.spaas.wg;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import org.jboss.logging.Logger;

/**
 * WireGuard zvijezda prema edge nodeu. Privatni ključ generira se na nodeu ({@value #KEY}, 0600) i nikad ga ne
 * napušta: kontroler čita samo izlaz {@code wg pubkey}. U git idu wg IP ({@code nodes/<n>.yml wgIp}) i javni ključ
 * ({@code wireguard/peers/<n>.pub}). Edge ima peer za svaki node; promjene peerova na edgeu idu isključivo kroz
 * {@code wg syncconf}, a sučelje se podiže ({@code systemctl enable --now}) samo kad ne postoji, nikad se ne
 * restartira ni spušta, da postojeći tuneli ne padnu.
 */
@ApplicationScoped
public class WireguardService {

    static final String AUDIT_SETUP = "WireGuard postavljen";
    static final String DIR = "/etc/wireguard";
    static final String KEY = DIR + "/wg0.key";
    static final String CONF = DIR + "/wg0.conf";
    static final String ENSURE_KEY = "umask 077 && mkdir -p -m 700 " + DIR + " && chmod 700 " + DIR + " && { [ -s " + KEY + " ] || wg genkey > "
            + KEY + "; } && chmod 600 " + KEY + " && wg pubkey < " + KEY;
    static final String INTERFACE_EXISTS = "ip link show dev wg0";
    static final String SYNC = syncCommand(DIR, "wg-quick");
    static final String ENABLE = "systemctl enable --now wg-quick@wg0";
    /** Idempotentno: jedinica se pokreće pri bootu; ne dira sučelje koje radi. */
    static final String ENABLE_BOOT = "systemctl enable wg-quick@wg0";
    static final String HANDSHAKES = "wg show wg0 latest-handshakes";
    /** Oznaka ({@code ip route ... proto}) ruta koje spaas drži na wg0 edgea za podmreže iza vanjskih peerova. */
    static final String ROUTE_PROTO = WgConfig.ROUTE_PROTO;
    static final String ROUTES_MAIN = "ip -4 route show table main";
    static final String ROUTES_LOCAL = "ip -4 route show table local";
    /** Podmreže svih Docker mreža na nodeu, odvojene razmakom (fiksna naredba). */
    public static final String DOCKER_NETWORKS =
            "docker network ls -q | xargs -r docker network inspect --format '{{range .IPAM.Config}}{{.Subnet}} {{end}}'";
    static final String PROBLEM_SYNC = "wg-sync";
    static final String PROBLEM_ROUTE = "wg-route:";
    static final String PROBLEM_PEER = "wg-peer:";
    /**
     * Naredba za {@code wg syncconf}. {@code wg-quick strip} izbacuje {@code PostUp} koji učitava ključ, a syncconf
     * bez {@code PrivateKey} briše ključ sučelja; zato awk na nodeu odmah iza {@code [Interface]} umeće
     * {@code PrivateKey = } pročitan iz datoteke ključa. Ključ ide samo cjevovodom u {@code wg} na nodeu: nije u
     * argv-u, a izlaz naredbe se ne koristi. {@code ListenPort} ostaje iz strip izlaza. {@code dir} i {@code wgQuick}
     * su parametri samo zbog testa sa stvarnim wg.
     */
    static String syncCommand(String dir, String wgQuick) {
        return "bash -c 'wg syncconf wg0 <(" + wgQuick + " strip " + dir + "/wg0.conf | awk -v f=" + dir
                + "/wg0.key \"{print} /^\\[Interface\\]\\$/{getline k < f; print \\\"PrivateKey = \\\" k}\")'";
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Logger LOG = Logger.getLogger(WireguardService.class);

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    /** Izračun, zapis i syncconf konfiguracije edgea jedan za drugim, da zastarjela ne prepiše noviju. */
    private final ReentrantLock edgeLock = new ReentrantLock();
    Supplier<Instant> now = Instant::now;
    private volatile EdgeProblems problems = new EdgeProblems();

    /** Zajednička pažnja edgea (u testovima vlastita instanca). */
    @Inject
    void setEdgeProblems(EdgeProblems problems) {
        this.problems = problems;
    }

    /** Preskočeni peerovi i rute te zadnja greška sinkronizacije, za pažnju edgea. */
    public EdgeProblems edgeProblems() {
        return problems;
    }

    @Inject
    public WireguardService(GitStore git, NodeExecutors executors, Audit audit) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
    }

    /** Ključ na nodeu (postojeći se ne mijenja); vraća samo javni ključ. */
    public String ensureKey(NodeExecutor ex) {
        ExecResult r = ex.exec(ENSURE_KEY, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("WireGuard ključ na nodeu nije dostupan: " + r.stderr().strip());
        }
        String pub = r.stdout().strip();
        if (!WgConfig.isPublicKey(pub)) {
            throw new IllegalStateException("wg pubkey nije vratio ispravan javni ključ");
        }
        return pub;
    }

    /**
     * Ključ i wg IP noda, commit ({@code nodes/<n>.yml wgIp} i {@code wireguard/peers/<n>.pub}), {@code wg0.conf}
     * na nodeu i sinkronizacija edgea. Edge se postavlja prvi (dobiva prvu adresu podmreže); ostali nodeovi zadržavaju
     * IP iz gita ili dobivaju prvi slobodni. Idempotentno: drugo pokretanje ne radi novi commit ni restart.
     *
     * @param step korak posla koji se završava s ok/fail; može biti null
     * @return wg IP noda
     */
    public String setupNode(String node, JobStep step, String author) {
        try {
            String ip = setup(node, author);
            if (step != null) step.ok("wg IP " + ip);
            return ip;
        } catch (RuntimeException e) {
            if (step != null) step.fail(e.getMessage());
            throw e;
        }
    }

    private record Setup(String ip, boolean edge, String config) {}

    /** Ulazi za {@code wg0.conf} edgea; konfiguracija se slaže nakon plana ruta na edgeu. */
    private record EdgeConfig(String node, String edgeIp, String subnet, List<WgConfig.Peer> peers,
            List<ExternalPeer> external) {}

    private record PeerLookup(String edge, String key) {}

    private String setup(String node, String author) {
        ServiceName.validate(node);
        // provjere prije spajanja na node (ponavljaju se uz commit, nakon novog dohvata)
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (!state.nodes().containsKey(node)) {
                throw new IllegalArgumentException("Node ne postoji u nodes/: " + node);
            }
            requireEdgeReady(state, node);
        });
        String pub;
        try (NodeExecutor ex = executors.forNode(node)) {
            pub = ensureKey(ex);
        }
        Setup s = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig n = state.nodes().get(node);
            if (n == null) {
                throw new IllegalArgumentException("Node ne postoji u nodes/: " + node);
            }
            String subnet = state.cluster().wgSubnet();
            String edgeName = edgeName(state);
            boolean isEdge = node.equals(edgeName);
            String ip;
            String config = null;
            if (isEdge) {
                ip = WgAddressing.edgeIp(subnet);
                if (n.wgIp() != null && !n.wgIp().equals(ip)) {
                    throw new IllegalStateException("Gateway " + node + " ima wgIp " + n.wgIp()
                            + ", a mora imati prvu adresu podmreže " + ip);
                }
            } else {
                String edgePub = requireEdgeReady(state, node);
                List<String> used = state.nodes().values().stream()
                        .filter(o -> !o.name().equals(node) && o.wgIp() != null).map(NodeConfig::wgIp).toList();
                if (n.wgIp() != null && used.contains(n.wgIp())) {
                    throw new IllegalStateException("wgIp " + n.wgIp() + " noda " + node + " ima i drugi node");
                }
                ip = n.wgIp() != null ? n.wgIp() : WgAddressing.allocate(subnet, used);
                // endpoint je javna adresa edgea (address je adresa za SSH iz kontrolera, npr. host.docker.internal)
                config = WgConfig.node(ip, subnet, edgePub, state.nodes().get(edgeName).publicEndpoint());
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            if (!ip.equals(n.wgIp())) {
                ObjectNode yml = RepoYaml.read(git.read(RepoPaths.nodeYml(node)).orElseThrow(), ObjectNode.class);
                yml.put("wgIp", ip);
                writes.put(RepoPaths.nodeYml(node), RepoYaml.write(yml));
            }
            if (!Optional.of(pub).equals(peerKey(node))) {
                writes.put(RepoPaths.wgPeer(node), (pub + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (!writes.isEmpty()) {
                CommitPush.run(git, git.head(), writes, Set.of(), "nodeovi: " + node + " WireGuard " + ip, author);
                audit.record(author, AUDIT_SETUP, node + " " + ip);
            }
            return new Setup(ip, isEdge, config);
        });
        if (!s.edge()) {
            try (NodeExecutor ex = executors.forNode(node)) {
                apply(ex, s.config());
            }
        }
        syncEdge();
        return s.ip();
    }

    /**
     * {@code wg0.conf} edgea iz svih peerova u gitu pa {@code wg syncconf}; sučelje se podiže samo ako ne postoji.
     * Ne radi ništa dok edge nema WireGuard (nema javnog ključa u gitu).
     */
    public void syncEdge() {
        if (RepoLock.heldByCurrentThread()) {
            // redoslijed brava je edgeLock pa RepoLock
            throw new IllegalStateException("syncEdge se ne smije zvati unutar RepoLocka");
        }
        edgeLock.lock();
        try {
            syncEdgeLocked();
        } finally {
            edgeLock.unlock();
        }
    }

    private void syncEdgeLocked() {
        Optional<Snapshot> target = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            String edgeName = edgeName(state);
            if (!state.nodes().containsKey(edgeName)) {
                throw new IllegalStateException("Gateway " + edgeName + " iz cluster.yml ne postoji u nodes/");
            }
            if (peerKey(edgeName).isEmpty()) {
                return Optional.<Snapshot>empty();
            }
            String subnet = state.cluster().wgSubnet();
            List<WgConfig.Peer> peers = new ArrayList<>();
            Set<String> keys = new java.util.HashSet<>();
            Set<String> ips = new java.util.HashSet<>(Set.of(WgAddressing.edgeIp(subnet)));
            peerKey(edgeName).ifPresent(keys::add);
            for (NodeConfig n : state.nodes().values()) {
                if (n.name().equals(edgeName) || n.wgIp() == null) continue;
                Optional<String> key = peerKey(n.name());
                if (key.isEmpty()) {
                    LOG.warnf("Node %s ima wgIp, ali nema javnog ključa u gitu; nije peer na gatewayu", n.name());
                    continue;
                }
                peers.add(new WgConfig.Peer(n.name(), key.get(), n.wgIp()));
                keys.add(key.get());
                ips.add(n.wgIp());
            }
            return Optional.of(new Snapshot(edgeName, subnet, peers, keys, ips, state));
        });
        if (target.isEmpty()) return;
        Snapshot s = target.get();
        // izvan RepoLocka: razrješavanje imena nodeova i endpointa (snimka stanja je nepromjenjiva)
        List<ExternalPeer> external = usableExternal(s.state(), s.subnet(), s.keys(), s.ips(), infrastructure(s.state()),
                problems);
        EdgeConfig t = new EdgeConfig(s.edge(), WgAddressing.edgeIp(s.subnet()), s.subnet(), s.peers(), external);
        try (NodeExecutor ex = executors.forNode(t.node())) {
            List<String> wanted = t.external().stream().flatMap(p -> p.subnets().stream()).toList();
            RoutePlan plan = planRoutes(ex, wanted);
            List<String> routed = new ArrayList<>(plan.replace());
            routed.addAll(plan.add());
            apply(ex, WgConfig.edge(t.edgeIp(), t.subnet(), t.peers(), t.external(), routed));
            Set<String> skipped = applyRoutes(ex, plan);
            if (!skipped.isEmpty()) {
                // boot ne smije dodati rutu koju runtime nije postavio; PostUp nije u syncconf, dovoljan je zapis
                routed.removeAll(skipped);
                ex.write(CONF, WgConfig.edge(t.edgeIp(), t.subnet(), t.peers(), t.external(), routed)
                        .getBytes(StandardCharsets.UTF_8), "600");
            }
            problems.clear(PROBLEM_SYNC);
        } catch (RuntimeException e) {
            problems.set(PROBLEM_SYNC, "WireGuard na gatewayu nije sinkroniziran: " + e.getMessage());
            throw e;
        }
    }

    /** Razlog ako podmreža sadrži neku od adresa (opis → adrese), inače null. */
    private static String infraHit(WgAddressing.Cidr c, String subnet, Map<String, List<String>> addresses) {
        for (var e : addresses.entrySet()) {
            for (String a : e.getValue()) {
                if (WgAddressing.isIpv4(a) && c.contains(WgAddressing.address(a))) {
                    return "podmreža " + subnet + " sadrži " + e.getKey() + " " + a;
                }
            }
        }
        return null;
    }

    /** Stanje za sinkronizaciju edgea pročitano pod RepoLockom. */
    private record Snapshot(String edge, String subnet, List<WgConfig.Peer> peers, Set<String> keys, Set<String> ips,
            ClusterState state) {}

    /** Adrese koje podmreža iza peera ne smije sadržavati, s opisom (npr. „adresu noda n2“) → IPv4 adrese. */
    private record Infra(Map<String, List<String>> addresses, Map<String, List<String>> endpoints) {}

    /**
     * Razrješava imena noda i endpointe vanjskih peerova ({@link #resolver}) i dodaje DNS resolvere edgea zapamćene
     * pri zadnjem čitanju mreže edgea ({@link #rememberEdgeResolvers}).
     */
    private Infra infrastructure(ClusterState state) {
        Map<String, List<String>> addresses = new LinkedHashMap<>();
        if (state.externalPeers().isEmpty()) return new Infra(addresses, Map.of()); // bez DNS upita
        for (NodeConfig n : state.nodes().values()) {
            if (n.address() != null) addresses.put("adresu noda " + n.name(), lookup(n.address()));
            if (n.publicAddress() != null) addresses.put("javnu adresu noda " + n.name(), lookup(n.publicAddress()));
        }
        if (!knownEdgeResolvers.isEmpty()) addresses.put("DNS resolver gatewaya", knownEdgeResolvers);
        Map<String, List<String>> endpoints = new LinkedHashMap<>();
        for (ExternalPeer p : state.externalPeers().values()) {
            if (p.endpoint() != null && ExternalPeer.isValidEndpoint(p.endpoint())) {
                endpoints.put(p.name(), lookup(ExternalPeer.endpointHost(p.endpoint())));
            }
        }
        return new Infra(addresses, endpoints);
    }

    private List<String> lookup(String host) {
        if (WgAddressing.isIpv4(host)) return List.of(host);
        try {
            return resolver.apply(host);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** Razrješavanje imena hosta u IPv4 adrese (u testovima zamjenjivo). */
    java.util.function.Function<String, List<String>> resolver = WireguardService::resolveIpv4;

    /** IPv4 adrese imena (literal ostaje); prazno kad se ne razrješava. */
    public static List<String> resolveIpv4(String host) {
        if (WgAddressing.isIpv4(host)) return List.of(host);
        try {
            return java.util.Arrays.stream(java.net.InetAddress.getAllByName(host))
                    .filter(a -> a instanceof java.net.Inet4Address).map(java.net.InetAddress::getHostAddress)
                    .distinct().toList();
        } catch (java.net.UnknownHostException | SecurityException e) {
            return List.of();
        }
    }

    /** DNS resolveri edgea ({@code /etc/resolv.conf}) iz zadnjeg čitanja mreže edgea (spremanje peera ili rute). */
    private static volatile List<String> knownEdgeResolvers = List.of();

    public static void rememberEdgeResolvers(List<String> resolvers) {
        knownEdgeResolvers = List.copyOf(resolvers);
    }

    /** Što napraviti s rutama na wg0: zamijeniti vlastite, dodati nove, obrisati vlastite viška. */
    private record RoutePlan(List<String> replace, List<String> add, List<String> delete) {}

    /** Ruta iz {@code ip route show}: odredište, uređaj i {@code proto} (null kad ih nema). */
    private record Route(WgAddressing.Cidr dst, String dev, String proto) {
        boolean own() {
            return "wg0".equals(dev) && WgConfig.ROUTE_PROTO.equals(proto);
        }
    }

    private static final Set<String> ROUTE_TYPES = Set.of("unicast", "local", "broadcast", "multicast", "anycast",
            "unreachable", "blackhole", "prohibit", "throw", "nat");

    /** Rute iz izlaza {@code ip -4 route show table …}; {@code default} i neraščlanjivo se preskaču. */
    static List<Route> parseRoutes(String out) {
        List<Route> rs = new ArrayList<>();
        for (String line : out.split("\n")) {
            String[] t = line.strip().split("\\s+");
            int i = 0;
            if (t.length > 1 && ROUTE_TYPES.contains(t[0])) i = 1;
            if (t.length <= i || t[i].isEmpty() || t[i].equals("default")) continue;
            String dst = t[i].contains("/") ? t[i] : t[i] + "/32";
            String dev = null;
            String proto = null;
            for (int j = i + 1; j + 1 < t.length; j++) {
                if (t[j].equals("dev")) dev = t[j + 1];
                if (t[j].equals("proto")) proto = t[j + 1];
            }
            try {
                rs.add(new Route(WgAddressing.parseCidr(dst, 0), dev, proto));
            } catch (IllegalArgumentException e) {
                LOG.debugf("Ruta se ne uspoređuje: %s", line);
            }
        }
        return rs;
    }

    /**
     * Plan ruta za podmreže iza vanjskih peerova. Čitaju se tablice {@code main} i {@code local} te Docker mreže
     * edgea; podmreža koja se preklapa s tuđom rutom (nije {@code dev wg0 proto} {@value WgConfig#ROUTE_PROTO}),
     * lokalnom adresom ili Docker mrežom se preskače (upozorenje i pažnja edgea), da peer ne otme promet edgea.
     * Vlastita ruta s istim odredištem dobiva {@code replace}, nova {@code add}; vlastite kojih više nema se brišu.
     */
    private RoutePlan planRoutes(NodeExecutor ex, List<String> wanted) {
        problems.clearPrefix(PROBLEM_ROUTE);
        List<Route> main = parseRoutes(read(ex, ROUTES_MAIN));
        // ruta na wg0 s točno traženim odredištem (npr. wg-quick ju je dodao pri bootu sa starom konfiguracijom) se
        // preuzima kao vlastita (replace dobiva oznaku proto); briše se samo ono što ima našu oznaku
        java.util.function.Predicate<Route> adoptable = r -> r.own()
                || "wg0".equals(r.dev()) && wanted.contains(r.dst().toString());
        List<Route> foreign = new ArrayList<>(main.stream().filter(adoptable.negate()).toList());
        List<String> docker = new ArrayList<>();
        if (!wanted.isEmpty()) {
            foreign.addAll(parseRoutes(read(ex, ROUTES_LOCAL)).stream().filter(adoptable.negate()).toList());
            for (String tok : read(ex, DOCKER_NETWORKS).split("\\s+")) {
                if (tok.contains("/") && !tok.contains(":")) docker.add(tok);
            }
        }
        Set<String> own = new java.util.LinkedHashSet<>();
        main.stream().filter(adoptable).forEach(r -> own.add(r.dst().toString()));
        List<String> replace = new ArrayList<>();
        List<String> add = new ArrayList<>();
        for (String w : wanted) {
            WgAddressing.Cidr c = WgAddressing.parseCidr(w, ExternalPeer.MIN_SUBNET_PREFIX);
            String clash = foreign.stream().filter(r -> r.dst().overlaps(c)).findFirst()
                    .map(r -> "rutom gatewaya " + r.dst() + (r.dev() == null ? "" : " (" + r.dev() + ")")).orElse(null);
            if (clash == null) {
                clash = docker.stream().filter(d -> {
                    try {
                        return WgAddressing.parseCidr(d, 0).overlaps(c);
                    } catch (IllegalArgumentException e) {
                        return false;
                    }
                }).findFirst().map(d -> "Docker mrežom gatewaya " + d).orElse(null);
            }
            if (clash != null) {
                String msg = "Podmreža " + w + " iza vanjskog peera nema rutu na gatewayu: preklapa se s " + clash;
                LOG.warn(msg);
                problems.set(PROBLEM_ROUTE + w, msg);
            } else if (own.contains(w)) {
                replace.add(w);
            } else {
                add.add(w);
            }
        }
        List<String> delete = main.stream().filter(Route::own).map(r -> r.dst().toString())
                .filter(o -> !wanted.contains(o)).distinct().toList();
        return new RoutePlan(replace, add, delete);
    }

    /**
     * Provodi plan; {@code add} koji javi „File exists“ se preskače uz pažnju (tuđa ruta koja nije bila vidljiva).
     * Vraća preskočene podmreže.
     */
    private Set<String> applyRoutes(NodeExecutor ex, RoutePlan plan) {
        Set<String> skipped = new java.util.LinkedHashSet<>();
        for (String c : plan.replace()) {
            must(ex, "ip -4 route replace " + c + " dev wg0 proto " + WgConfig.ROUTE_PROTO);
        }
        for (String c : plan.add()) {
            ExecResult r = ex.exec("ip -4 route add " + c + " dev wg0 proto " + WgConfig.ROUTE_PROTO, TIMEOUT);
            if (r.ok()) continue;
            if (r.stderr().contains("File exists")) {
                String msg = "Podmreža " + c + " iza vanjskog peera nema rutu na gatewayu: ruta već postoji";
                LOG.warn(msg);
                problems.set(PROBLEM_ROUTE + c, msg);
                skipped.add(c);
                continue;
            }
            throw new IllegalStateException("Ruta " + c + " na wg0 nije dodana: " + r.stderr().strip());
        }
        for (String c : plan.delete()) {
            must(ex, "ip -4 route del " + c + " dev wg0 proto " + WgConfig.ROUTE_PROTO);
        }
        return skipped;
    }

    private static String read(NodeExecutor ex, String command) {
        ExecResult r = ex.exec(command, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Naredba '" + command + "' nije uspjela: " + r.stderr().strip());
        }
        return r.stdout();
    }

    /**
     * Vanjski peerovi koji smiju na edge: ispravni ({@link ExternalPeer#problem}), s adresom i ključem koje nema
     * nijedan node ni raniji vanjski peer i bez preklapanja podmreža. Ostali (npr. gurnuti mimo kontrolera) se
     * preskaču uz upozorenje, da jedan loš peer ne pokvari tunele svih nodeova.
     */
    private static List<ExternalPeer> usableExternal(ClusterState state, String subnet, Set<String> keys,
            Set<String> ips, Infra infra, EdgeProblems problems) {
        problems.clearPrefix(PROBLEM_PEER);
        List<ExternalPeer> out = new ArrayList<>();
        List<WgAddressing.Cidr> subnets = new ArrayList<>();
        for (ExternalPeer p : state.externalPeers().values()) {
            String problem = p.problem(subnet);
            if (problem == null && ips.contains(p.ip())) problem = "adresu " + p.ip() + " već ima drugi peer";
            if (problem == null && keys.contains(p.publicKey())) problem = "javni ključ već ima drugi peer";
            if (problem == null) {
                for (String s : p.subnets()) {
                    WgAddressing.Cidr c = WgAddressing.parseCidr(s, ExternalPeer.MIN_SUBNET_PREFIX);
                    if (subnets.stream().anyMatch(c::overlaps)) {
                        problem = "podmreža " + s + " preklapa se s drugim vanjskim peerom";
                        break;
                    }
                    problem = infraHit(c, s, infra.addresses());
                    if (problem != null) break;
                    for (var e : infra.endpoints().entrySet()) {
                        String what = e.getKey().equals(p.name()) ? "vlastiti endpoint"
                                : "endpoint vanjskog peera " + e.getKey();
                        problem = infraHit(c, s, Map.of(what, e.getValue()));
                        if (problem != null) break;
                    }
                    if (problem != null) break;
                }
            }
            if (problem != null) {
                LOG.warnf("Vanjski WireGuard peer %s se preskače: %s", p.name(), problem);
                problems.set(PROBLEM_PEER + p.name(), "Vanjski WireGuard peer " + p.name() + " nije na gatewayu: "
                        + problem);
                continue;
            }
            p.subnets().forEach(s -> subnets.add(WgAddressing.parseCidr(s, ExternalPeer.MIN_SUBNET_PREFIX)));
            keys.add(p.publicKey());
            ips.add(p.ip());
            out.add(p);
        }
        return out;
    }

    /** Javni ključ edgea iz gita (prazno dok edge nema WireGuard). */
    public Optional<String> edgePublicKey() {
        return RepoLock.run(() -> peerKey(edgeName(ClusterState.load(git))));
    }

    /**
     * Starost zadnjeg handshakea noda s edgeom ({@code wg show wg0 latest-handshakes} na edgeu). Prazno ako node
     * nema javni ključ u gitu, nije peer na edgeu ili handshakea još nije bilo.
     */
    public Optional<Duration> handshakeAge(String node) {
        ServiceName.validate(node);
        PeerLookup lookup = RepoLock.run(() -> {
            String edgeName = edgeName(ClusterState.load(git));
            if (node.equals(edgeName)) {
                throw new IllegalArgumentException("Gateway nema handshake sa samim sobom");
            }
            return new PeerLookup(edgeName, peerKey(node).orElse(null));
        });
        String key = lookup.key();
        if (key == null) return Optional.empty();
        Optional<Duration> age = edgeHandshakes(lookup.edge()).get(key);
        return age == null ? Optional.empty() : age;
    }

    /**
     * Starost zadnjeg handshakea svih peerova edgea jednom naredbom ({@code wg show wg0 latest-handshakes}): javni
     * ključ peera → starost (prazno ako handshakea još nije bilo).
     */
    public Map<String, Optional<Duration>> handshakeAges() {
        String edge = RepoLock.run(() -> edgeName(ClusterState.load(git)));
        return edgeHandshakes(edge);
    }

    private Map<String, Optional<Duration>> edgeHandshakes(String edge) {
        ExecResult r;
        try (NodeExecutor ex = executors.forNode(edge)) {
            r = ex.exec(HANDSHAKES, TIMEOUT);
        }
        if (!r.ok()) {
            throw new IllegalStateException("wg show na gatewayu nije uspio: " + r.stderr().strip());
        }
        Map<String, Optional<Duration>> out = new LinkedHashMap<>();
        for (String line : r.stdout().split("\n")) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length != 2) continue;
            long ts;
            try {
                ts = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) {
                throw new IllegalStateException("Neispravan izlaz wg show latest-handshakes: " + parts[1]);
            }
            if (ts == 0) {
                out.put(parts[0], Optional.empty());
                continue;
            }
            Duration age = Duration.between(Instant.ofEpochSecond(ts), now.get());
            out.put(parts[0], Optional.of(age.isNegative() ? Duration.ZERO : age));
        }
        return out;
    }

    /**
     * Miče peer uklonjenog noda s edgea ({@code syncconf}, bez restarta). Zovi nakon commita koji je obrisao
     * {@code nodes/<n>.yml} i {@code wireguard/peers/<n>.pub} (vidi {@code NodeService.remove}).
     */
    public void removeNode(String node) {
        ServiceName.validate(node);
        if (RepoLock.run(() -> git.read(RepoPaths.wgPeer(node)).isPresent())) {
            throw new IllegalStateException("Javni ključ noda " + node + " je još u gitu");
        }
        syncEdge();
    }

    /**
     * Za node koji nije edge: javni ključ edgea iz gita (edge se postavlja prvi). Za edge null. Zovi unutar
     * {@link RepoLock}.
     */
    private String requireEdgeReady(ClusterState state, String node) {
        String edgeName = edgeName(state);
        if (node.equals(edgeName)) return null;
        String edgePub = !state.nodes().containsKey(edgeName) ? null : peerKey(edgeName).orElse(null);
        if (edgePub == null) {
            throw new IllegalStateException("Gateway " + edgeName + " još nema WireGuard; prvo postavi gateway");
        }
        return edgePub;
    }

    private static String edgeName(ClusterState state) {
        String edge = state.cluster().edgeNode();
        if (edge == null || edge.isBlank()) {
            throw new IllegalStateException("cluster.yml nema edgeNode; WireGuard zvijezda treba gateway");
        }
        return edge;
    }

    /** Javni ključ noda iz gita. Zovi unutar {@link RepoLock}. */
    private Optional<String> peerKey(String node) {
        return git.read(RepoPaths.wgPeer(node)).map(b -> new String(b, StandardCharsets.UTF_8).strip())
                .filter(WgConfig::isPublicKey);
    }

    /** Zapis konfiguracije (0600); postojeće sučelje dobiva samo {@code syncconf}, nepostojeće se podiže. */
    private static void apply(NodeExecutor ex, String config) {
        must(ex, "mkdir -p -m 700 " + DIR + " && chmod 700 " + DIR);
        ex.write(CONF, config.getBytes(StandardCharsets.UTF_8), "600");
        if (ex.exec(INTERFACE_EXISTS, TIMEOUT).ok()) {
            must(ex, SYNC);
            must(ex, ENABLE_BOOT);
        } else {
            must(ex, ENABLE);
        }
    }

    private static void must(NodeExecutor ex, String command) {
        ExecResult r = ex.exec(command, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Naredba '" + command + "' nije uspjela: " + r.stderr().strip());
        }
    }
}
