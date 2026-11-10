package net.slavus.spaas.routes;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.caddy.EdgeFirewall;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.wg.ExternalPeer;
import net.slavus.spaas.wg.WgAddressing;
import net.slavus.spaas.wg.WgConfig;
import net.slavus.spaas.wg.WireguardService;
import org.jboss.logging.Logger;

/**
 * Vanjske rute ({@code routes/<ime>.yml}) i WireGuard peerovi izvan klastera ({@code wireguard/external/<ime>.yml}).
 *
 * <p>Ruta: provjera (domena nije servisa, druge rute, kontrolera ni ručnog dijela Caddyfilea; upstream je javan ili
 * izričito dopušten LAN, a kroz WireGuard unutar {@code allowedIps} peera) → commit ruta + Caddyfile → validacija i
 * reload Caddyja na edgeu → vlasnik domene {@code route:<ime>}. Lozinka za basic auth hashira se na edgeu
 * ({@code caddy hash-password}, lozinka samo kroz stdin); u git ide samo bcrypt hash.
 *
 * <p>Peer: adresa iz {@code wgSubnet}, podmreže iza peera ne preklapaju se s WireGuard podmrežom, drugim peerovima, Docker
 * mrežama ni rutama edgea → commit → {@link WireguardService#syncEdge} ({@code wg syncconf}, bez pada tunela).
 * Privatni ključ peera generira preglednik; kontroler dobiva samo javni.
 *
 * <p>Brave: {@link NodeOps} edgea pa {@link RepoLock} (za peer: NodeOps, pa RepoLock za commit, pa syncEdge izvan
 * RepoLocka).
 */
@ApplicationScoped
public class ExternalRouteService {

    static final String AUDIT_ROUTE = "vanjska ruta spremljena";
    static final String AUDIT_ROUTE_DELETED = "vanjska ruta obrisana";
    static final String AUDIT_PEER = "vanjski WireGuard peer spremljen";
    static final String AUDIT_PEER_DELETED = "vanjski WireGuard peer obrisan";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(20);
    /** Koliko dugo vrijede Docker mreže i rute edgea pročitane za provjeru podmreža. */
    static final Duration EDGE_NETWORKS_TTL = Duration.ofMinutes(10);
    static final String DOCKER_NETWORKS = WireguardService.DOCKER_NETWORKS;
    static final String EDGE_ROUTES = "ip -4 route show";
    static final String EDGE_ADDRESSES = "ip -4 -o addr show";
    static final int MIN_PASSWORD = 8;
    /** bcrypt uzima samo prva 72 bajta lozinke. */
    static final int MAX_PASSWORD_BYTES = 72;
    private static final Logger LOG = Logger.getLogger(ExternalRouteService.class);

    public record BasicAuthRequest(String user, String password) {}

    /**
     * {@code via}: {@code direct} ili {@code wg} (s {@code peer}). {@code basicAuth.password} null zadržava hash
     * postojeće rute za istog korisnika.
     */
    public record RouteRequest(String domain, String upstream, boolean tlsSkipVerify, String via, String peer,
            Map<String, String> headers, BasicAuthRequest basicAuth, boolean allowPrivate, String expectedHead,
            String kind, Integer listen, String tls, String sni) {

        /** HTTP ruta. */
        public RouteRequest(String domain, String upstream, boolean tlsSkipVerify, String via, String peer,
                Map<String, String> headers, BasicAuthRequest basicAuth, boolean allowPrivate, String expectedHead) {
            this(domain, upstream, tlsSkipVerify, via, peer, headers, basicAuth, allowPrivate, expectedHead, null,
                    null, null, null);
        }
    }

    /**
     * {@code applyError} null kad je Caddy primijenjen (commit je pushan i kad primjena ne uspije). {@code warnings}:
     * napomene koje ne blokiraju (port L4 koji na edgeu već sluša drugi proces, odgođen vatrozid edgea).
     */
    public record Saved(String commit, boolean applied, String applyError, List<String> warnings) {
        public Saved(String commit, boolean applied, String applyError) {
            this(commit, applied, applyError, List.of());
        }
    }

    /**
     * Odgovor dosega: samo HTTP kod ili vrsta greške ({@code dns}, {@code connect}, {@code timeout}, {@code tls}…);
     * za TCP rutu {@code open} kad se veza s edgea otvori ({@code udp}: UDP se ne može provjeriti).
     */
    public record Probe(Integer httpCode, String error, Boolean open) {
        public Probe(Integer httpCode, String error) {
            this(httpCode, error, null);
        }
    }

    /**
     * {@code subnets}: podmreže iza peera (bez njegove adrese); javne samo uz {@code allowPublic}
     * ({@link ExternalPeer#subnetProblem}).
     */
    public record PeerRequest(String publicKey, List<String> subnets, String endpoint, Integer keepalive,
            String expectedHead, boolean allowPublic) {
        public PeerRequest(String publicKey, List<String> subnets, String endpoint, Integer keepalive,
                String expectedHead) {
            this(publicKey, subnets, endpoint, keepalive, expectedHead, false);
        }
    }

    /** Što preglednik treba za {@code wg0.conf} uređaja: edge je jedini peer. */
    public record PeerSaved(ExternalPeer peer, String edgePublicKey, String edgeEndpoint, String edgeIp,
            String commit, String applyError) {}

    private record EdgeRoute(WgAddressing.Cidr cidr, String dev) {}

    /**
     * Mreža edgea za provjeru podmreža i upstreamova: Docker mreže, rute, vlastite adrese, gatewayi (via) i DNS
     * resolveri iz {@code /etc/resolv.conf}.
     */
    private record EdgeNetworks(Instant at, List<String> docker, List<EdgeRoute> routes, List<String> addresses,
            List<String> gateways, List<String> resolvers) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final ApplyState applyState;
    private final CaddyApplier caddy;
    private final NodeOps nodeOps;
    private final WireguardService wireguard;
    private final Map<String, EdgeNetworks> edgeNetworks = new HashMap<>();
    Supplier<Instant> now = Instant::now;
    /** Javni ključ kontrolera za skriptu edgea (vatrozid L4 portova), kao u {@code ProfileService}. */
    private final Supplier<String> controlKey;

    @Inject
    public ExternalRouteService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            NodeOps nodeOps, WireguardService wireguard,
            @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, audit, applyState, new CaddyApplier(nodeOps), nodeOps, wireguard,
                () -> net.slavus.spaas.node.SshKeys.publicOpenSsh(java.nio.file.Path.of(keysDir, "id_ed25519")) + " "
                        + net.slavus.spaas.provision.ClusterKeys.CONTROL);
    }

    public ExternalRouteService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            CaddyApplier caddy, NodeOps nodeOps, WireguardService wireguard) {
        this(git, executors, audit, applyState, caddy, nodeOps, wireguard,
                () -> "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJzZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0 "
                        + net.slavus.spaas.provision.ClusterKeys.CONTROL);
    }

    public ExternalRouteService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            CaddyApplier caddy, NodeOps nodeOps, WireguardService wireguard, Supplier<String> controlKey) {
        this.controlKey = controlKey;
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.applyState = applyState;
        this.caddy = caddy;
        this.nodeOps = nodeOps;
        this.wireguard = wireguard;
    }

    // ---------------------------------------------------------------- provjere (i za Caddyfile)

    /**
     * Kršenja rute uz stanje repoa, bez sudara domena (njih rješava {@link ChangeChecks#renderableRoutes}) i bez
     * Docker mreža edgea (samo pri spremanju): polja ({@link ExternalRoute#violations}), peer i upstream unutar njegovih
     * {@code allowedIps} za {@code via: wg}, a za izravan upstream zabranjene adrese ({@link #forbidden}).
     */
    public static List<Violation> violations(ExternalRoute r, ClusterState state) {
        List<Violation> v = new ArrayList<>(r.violations());
        ExternalRoute.Upstream u;
        try {
            u = r.parsed();
        } catch (IllegalArgumentException e) {
            return v;
        }
        if (r.via() == ExternalRoute.Via.WG) {
            String never = u.ipv4() ? never(WgAddressing.address(u.host())) : null;
            if (never != null) {
                v.add(new Violation("UPSTREAM_FORBIDDEN", null, "Upstream " + r.upstream() + " nije dopušten: "
                        + never));
            }
            ExternalPeer peer = r.peer() == null ? null : state.externalPeers().get(r.peer());
            if (peer == null) {
                if (v.stream().noneMatch(x -> x.code().equals("PEER_NOT_FOUND"))) {
                    v.add(new Violation("PEER_NOT_FOUND", null, "Vanjski WireGuard peer ne postoji: " + r.peer()));
                }
            } else if (!insidePeer(u, peer)) {
                v.add(new Violation("UPSTREAM_NOT_IN_PEER", null, "Upstream kroz WireGuard mora biti IPv4 adresa unutar"
                        + " allowedIps peera " + peer.name() + " (" + String.join(", ", peer.allowedIps()) + ")"));
            }
        } else if (r.via() == ExternalRoute.Via.DIRECT) {
            String reason = forbidden(u, state, r.allowPrivate());
            if (reason == null && u.hostname() && ExternalRoute.isIpLiteral(r.resolved())) {
                reason = forbiddenAddress(r.resolved(), state, r.allowPrivate());
                if (reason != null) reason = "adresa " + r.resolved() + ": " + reason;
            }
            if (reason == null && r.allowPrivate()) {
                String ip = u.hostname() ? r.resolved() : u.host();
                String net = ip == null ? null : knownDockerNetworks.stream().filter(n -> containsAddress(n, ip))
                        .findFirst().orElse(null);
                if (net != null) reason = dockerReason(ip, net);
            }
            if (reason != null) {
                v.add(new Violation("UPSTREAM_FORBIDDEN", null, "Upstream " + r.upstream() + " nije dopušten: "
                        + reason));
            }
        }
        return v;
    }

    /**
     * Docker mreže edgea zadnji put pročitane ({@link #networks}); njima se pri svakom iscrtavanju Caddyfilea
     * ponovno provjeravaju i rute gurnute mimo kontrolera. Statično jer je {@link #violations} statična provjera
     * koju zovu svi pisci Caddyfilea.
     */
    private static volatile List<String> knownDockerNetworks = List.of();
    /** Adrese edgea ({@code ip -4 addr} i razriješena adresa noda) iz zadnjeg čitanja mreže edgea. */
    private static volatile List<String> knownEdgeAddresses = List.of();

    /** Zaboravlja zapamćene činjenice o edgeu (testovi, da jedan ne vidi mrežu drugoga). */
    public static void forgetEdgeFacts() {
        knownDockerNetworks = List.of();
        knownEdgeAddresses = List.of();
        WireguardService.rememberEdgeResolvers(List.of());
    }

    /** Pri startu kontrolera jedno čitanje mreže edgea u pozadini (najbolji pokušaj), za provjeru gurnutih ruta. */
    void onStart(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent ev) {
        Thread.ofVirtual().name("spaas-edge-networks").start(this::warmUp);
    }

    /** Čita Docker mreže, adrese i resolvere edgea u keš; greška se samo bilježi. */
    public void warmUp() {
        try {
            String edge = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
            if (edge != null && !edge.isBlank()) networks(edge);
        } catch (RuntimeException e) {
            LOG.infof("Mreža edgea nije pročitana pri startu: %s", e.getMessage());
        }
    }

    private static String dockerReason(String ip, String net) {
        return "adresa " + ip + " je u Docker mreži edgea " + net + " (kontejneri, uključujući kontroler)";
    }

    /** Razlog zašto adresa ({@code ip}) nije dopuštena kao izravan upstream ili null. */
    static String forbiddenAddress(String ip, ClusterState state, boolean allowPrivate) {
        String host = ip.contains(":") ? ExternalRoute.canonicalIpv6(ip) : ip;
        return forbidden(new ExternalRoute.Upstream("http", host, null), state, allowPrivate);
    }

    /** Za IPv4 iz raspona koji nikad nisu upstream (ni kroz WireGuard): razlog, inače null. */
    private static String never(int ip) {
        return NEVER_V4.stream().anyMatch(x -> x.contains(ip))
                ? "loopback, link-local (metapodaci), multicast ili rezervirana adresa" : null;
    }

    private static boolean insidePeer(ExternalRoute.Upstream u, ExternalPeer peer) {
        if (!u.ipv4() || peer.allowedIps() == null) return false;
        int ip = WgAddressing.address(u.host());
        for (String a : peer.allowedIps()) {
            try {
                if (WgAddressing.parseCidr(a, 1).contains(ip)) return true;
            } catch (IllegalArgumentException e) {
                // neispravan zapis u repou: ne pokriva ništa
            }
        }
        return false;
    }

    private static final List<WgAddressing.Cidr> NEVER_V4 = cidrs("0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16",
            "224.0.0.0/4", "240.0.0.0/4");
    private static final List<WgAddressing.Cidr> PRIVATE_V4 = cidrs("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
            "100.64.0.0/10", "192.0.0.0/24", "198.18.0.0/15");

    private static List<WgAddressing.Cidr> cidrs(String... c) {
        return java.util.Arrays.stream(c).map(x -> WgAddressing.parseCidr(x, 1)).toList();
    }

    /**
     * Razlog zašto izravan upstream nije dopušten ili null. Nikad: loopback, link-local (i metapodaci
     * {@code 169.254.169.254}), multicast, WireGuard podmreža (za nju je {@code via: wg}), adresa edgea i kontroler
     * ({@code spaas.<bazna>}), kratka imena (Docker DNS na edgeu vodi do kontejnera, i kontrolera), {@code localhost}
     * i {@code *.internal}. Privatne mreže ({@code 10/8}, {@code 172.16/12}, {@code 192.168/16}, CGNAT, ULA) samo uz
     * {@code allowPrivate}.
     */
    static String forbidden(ExternalRoute.Upstream u, ClusterState state, boolean allowPrivate) {
        ClusterConfig c = state.cluster();
        NodeConfig edge = state.nodes().get(c.edgeNode());
        String host = u.host();
        if (edge != null && host.equalsIgnoreCase(String.valueOf(edge.address())) || knownEdgeAddresses.contains(host)) {
            return "adresa edge noda (kontroler i Caddy)";
        }
        if (u.ipv4()) {
            int ip = WgAddressing.address(host);
            String never = never(ip);
            if (never != null) return never;
            if (c.wgSubnet() != null && WgAddressing.isValidSubnet(c.wgSubnet())
                    && WgAddressing.subnet(c.wgSubnet()).contains(ip)) {
                return "adresa iz WireGuard podmreže klastera; za uređaj kroz WireGuard odaberi način wg i peer";
            }
            if (!allowPrivate && PRIVATE_V4.stream().anyMatch(x -> x.contains(ip))) {
                return "privatna adresa; za LAN dostupan s edgea izričito dopusti privatnu mrežu";
            }
            return null;
        }
        if (u.ipv6()) {
            byte[] b = ExternalRoute.ipv6Bytes(host);
            if (b == null) return "neispravna IPv6 adresa";
            boolean zero = true;
            for (int i = 0; i < 15; i++) zero &= b[i] == 0;
            boolean mapped = true;
            for (int i = 0; i < 10; i++) mapped &= b[i] == 0;
            mapped &= (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
            if ((zero && (b[15] == 0 || b[15] == 1)) || mapped || (b[0] & 0xff) == 0xff
                    || ((b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0x80)) {
                return "loopback, link-local, multicast ili IPv4-mapirana adresa";
            }
            // NAT64 (64:ff9b::/96) i 6to4 (2002::/16) nose IPv4 adresu: vrijede ista pravila kao za nju
            String embedded = null;
            boolean nat64 = b[0] == 0 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b;
            for (int i = 4; i < 12 && nat64; i++) nat64 = b[i] == 0;
            if (nat64) embedded = (b[12] & 0xff) + "." + (b[13] & 0xff) + "." + (b[14] & 0xff) + "." + (b[15] & 0xff);
            if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) {
                embedded = (b[2] & 0xff) + "." + (b[3] & 0xff) + "." + (b[4] & 0xff) + "." + (b[5] & 0xff);
            }
            if (embedded != null) {
                String reason = forbidden(new ExternalRoute.Upstream("http", embedded, null), state, allowPrivate);
                if (reason != null) return "ugrađena IPv4 adresa " + embedded + ": " + reason;
            }
            boolean ula = (b[0] & 0xfe) == 0xfc;
            boolean siteLocal = (b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0xc0;
            if (!allowPrivate && (ula || siteLocal)) {
                return "privatna IPv6 adresa; za LAN dostupan s edgea izričito dopusti privatnu mrežu";
            }
            return null;
        }
        if (!host.contains(".")) {
            return "kratko ime hosta (na edgeu ga razrješava Docker DNS: kontejneri, uključujući kontroler)";
        }
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".internal")) {
            return "localhost ili interno ime (metapodaci)";
        }
        if (host.equals(("spaas." + c.baseDomain()).toLowerCase(Locale.ROOT))) {
            return "kontroler";
        }
        return null;
    }

    // ---------------------------------------------------------------- rute

    /**
     * Sprema i primjenjuje rutu. Lozinka basic autha hashira se na edgeu prije commita (samo stdin).
     *
     * @throws ConflictException kad se HEAD pomaknuo od {@code expectedHead}
     * @throws ValidationException za neispravnu rutu ili sudar domene (ništa nije commitano)
     */
    public Saved save(String name, RouteRequest req, String author) {
        return save(name, req, author, null);
    }

    /**
     * Kao {@link #save(String, RouteRequest, String)}, uz izmjenu ručnog dijela Caddyfilea u istom commitu
     * ({@code manualEdit}: stari ručni dio → novi; null bez izmjene), npr. ručni blok koji postaje ova ruta. Sudar
     * domene i iscrtavanje vide izmijenjeni ručni dio.
     */
    public Saved save(String name, RouteRequest req, String author, java.util.function.UnaryOperator<String> manualEdit) {
        requireName(name, "ROUTE_NAME_INVALID", "Ime rute");
        if (req == null) throw new IllegalArgumentException("Nedostaje ruta");
        String edgeName = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        ExternalRoute.BasicAuth auth = basicAuth(name, req.basicAuth(), edgeName);
        ExternalRoute built = build(name, req, auth);
        // ime hosta se razrješava u Caddy kontejneru na edgeu (isti resolver kao Caddy) i adresa se zakucava
        List<Violation> resolution = new ArrayList<>();
        ExternalRoute route = pin(built, edgeName, resolution);
        // Docker mreže edgea: privatni izravni upstream ne smije pogoditi kontejnere (ni kontroler)
        String docker = dockerHit(route, edgeName);
        // L4 port koji na edgeu već sluša drugi proces: upozorenje (Docker bi pri objavi javio zauzet port)
        PortCheck ports = route.isL4() ? portCheck(edgeName, name, route) : new PortCheck(List.of(), List.of());
        List<String> inUse = ports.warnings();
        return nodeOps.hold(edgeName, "primjena vanjske rute " + name, () -> RepoLock.run(() -> {
            String oldHead = sync(author);
            if (!Objects.equals(oldHead, req.expectedHead())) throw new ConflictException(oldHead);
            ClusterState state = ClusterState.load(git);
            byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
            byte[] existing = manualEdit == null ? gitCaddyfile
                    : CaddyfileBlocks.withManual(manualEdit.apply(CaddyfileBlocks.manualPart(gitCaddyfile)));
            List<Violation> v = new ArrayList<>(resolution);
            for (Violation x : violations(route, state)) {
                // nezakucano ime već ima razlog iz razrješavanja
                if (!(x.code().equals("UPSTREAM_NOT_PINNED") && !resolution.isEmpty())) v.add(x);
            }
            if (docker != null) v.add(new Violation("UPSTREAM_FORBIDDEN", null, docker));
            v.addAll(ports.violations());
            if (route.domain() != null) {
                String dup = domainTaken(route, state);
                if (dup != null) v.add(new Violation("DOMAIN_DUPLICATE", null, dup));
                try {
                    String manual = manualDomainTaken(route.domain(), existing);
                    if (manual != null) v.add(new Violation("DOMAIN_IN_MANUAL", null, manual));
                } catch (IllegalArgumentException e) {
                    v.add(new Violation("CADDYFILE_MANUAL_INVALID", null, e.getMessage()));
                }
            }
            if (!v.isEmpty()) throw new ValidationException(v);
            ClusterState next = state.withRoute(name, route);
            Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
            writes.put(RepoPaths.route(name), RepoYaml.write(route));
            // korisnik ponovno sprema L4 rutu: port koji Docker prije nije mogao objaviti pokušava se opet
            if (route.isL4()) EdgeCaddyState.retry(Set.of(route.listen() + "/" + route.kind()));
            Rendered r = render(next, route.name(), existing);
            if (route.isL4()) l4Taken(name, state, next, r, existing);
            writes.put(RepoPaths.caddyfile(), r.caddyfile());
            List<String> warnings = new ArrayList<>(inUse);
            EdgeFirewall.Plan fw = firewall(next, r, writes, warnings);
            String commit = CommitPush.run(CommitSource.GUI, git, oldHead, writes, Set.of(),
                    "rute: " + name + " → " + (route.isL4() ? route.listen() + "/" + route.kind() : route.domain())
                            + (manualEdit == null ? "" : " (iz ručnog dijela Caddyfilea)"),
                    author);
            audit.record(author, AUDIT_ROUTE, name + " " + (route.isL4() ? route.listen() + "/" + route.kind()
                    : route.domain()));
            String err = applyCaddyAndFirewall(next, r, fw);
            return new Saved(commit, err == null, err, warnings);
        }));
    }

    /** Briše rutu i njezin blok iz Caddyfilea; vlasnik domene nestaje nakon primjene Caddyja. */
    public Saved delete(String name, String expectedHead, String author) {
        requireName(name, "ROUTE_NAME_INVALID", "Ime rute");
        String edgeName = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        return nodeOps.hold(edgeName, "brisanje vanjske rute " + name, () -> RepoLock.run(() -> {
            String oldHead = sync(author);
            if (!Objects.equals(oldHead, expectedHead)) throw new ConflictException(oldHead);
            ClusterState state = ClusterState.load(git);
            if (git.read(RepoPaths.route(name)).isEmpty()) throw new NotFoundException("Ruta ne postoji: " + name);
            ClusterState next = state.withRoute(name, null);
            Rendered r = render(next, null, git.read(RepoPaths.caddyfile()).orElse(null));
            Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
            writes.put(RepoPaths.caddyfile(), r.caddyfile());
            List<String> warnings = new ArrayList<>();
            EdgeFirewall.Plan fw = firewall(next, r, writes, warnings);
            String commit = CommitPush.run(CommitSource.GUI, git, oldHead, writes,
                    Set.of(RepoPaths.route(name)), "rute: " + name + " obrisana", author);
            audit.record(author, AUDIT_ROUTE_DELETED, name);
            String err = applyCaddyAndFirewall(next, r, fw);
            return new Saved(commit, err == null, err, warnings);
        }));
    }

    /**
     * L4 ruta mora ući u Caddyfile i ne smije istisnuti slušatelja koji već postoji (sudar porta s drugim servisom
     * ili rutom, rezervirani port edgea, terminate bez certifikata).
     */
    private static void l4Taken(String name, ClusterState state, ClusterState next, Rendered r, byte[] existing) {
        Map<String, String> excluded = new TreeMap<>();
        List<net.slavus.spaas.caddy.L4Ports.Listener> all = net.slavus.spaas.caddy.L4Ports.listeners(next.cluster(),
                r.routable(), r.routes(), next.nodes(), excluded, net.slavus.spaas.caddy.L4Ports.blocked(existing));
        String own = ChangeChecks.ROUTE_OWNER + name;
        if (excluded.containsKey(own)) {
            throw new ValidationException(List.of(new Violation("L4_PORT_TAKEN", null, "L4 ruta " + name
                    + " ne može u Caddy: " + excluded.get(own))));
        }
        net.slavus.spaas.caddy.L4Ports.Listener mine = all.stream().filter(l -> l.owner().equals(own)).findFirst()
                .orElseThrow();
        List<ExternalRoute> others = r.routes().stream().filter(x -> !x.name().equals(name)).toList();
        for (net.slavus.spaas.caddy.L4Ports.Listener o : net.slavus.spaas.caddy.L4Ports.listeners(state.cluster(),
                r.routable(), others, state.nodes(), new HashMap<>())) {
            String clash = net.slavus.spaas.caddy.L4Ports.clash(mine, o);
            if (clash != null) {
                throw new ValidationException(List.of(new Violation("L4_PORT_TAKEN", null, "L4 ruta " + name + ": "
                        + clash)));
            }
        }
    }

    /**
     * Vatrozid edgea za novi skup L4 portova ({@link EdgeFirewall#plan}) u {@code writes}; napomena (odgođen
     * vatrozid) i najava rekreacije Caddyja idu u {@code warnings}.
     */
    private EdgeFirewall.Plan firewall(ClusterState next, Rendered r, Map<String, byte[]> writes,
            List<String> warnings) {
        byte[] old = git.read(RepoPaths.caddyfile()).orElse(null);
        EdgeFirewall.Plan fw = EdgeFirewall.plan(git, next, old, r.caddyfile(),
                () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes);
        if (!fw.added().isEmpty() || !fw.removed().isEmpty()) {
            warnings.add("Skup L4 portova Caddyja se mijenja (" + (fw.added().isEmpty() ? ""
                    : "+" + String.join(", +", fw.added())) + (fw.added().isEmpty() || fw.removed().isEmpty() ? ""
                    : ", ") + (fw.removed().isEmpty() ? "" : "-" + String.join(", -", fw.removed()))
                    + "): Caddy se rekreira, pa je HTTP kratko nedostupan");
        }
        if (fw.note() != null) warnings.add(fw.note());
        return fw;
    }

    /**
     * Caddy pa (nakon uspjeha) vatrozid edgea koji čeka ({@link EdgeFirewall#applyPending}, skripta iz gita); null
     * kad je oboje primijenjeno. Neuspio Caddy ostavlja vatrozid na čekanju (watcher ga primjenjuje poslije Caddyja).
     */
    private String applyCaddyAndFirewall(ClusterState next, Rendered r, EdgeFirewall.Plan fw) {
        if (fw.changed()) applyState.setEdgeFirewallPending(true);
        String err = applyCaddy(next, r);
        if (err != null) {
            return applyState.edgeFirewallPending() ? err + "; vatrozid edgea čeka primjenu nakon Caddyja" : err;
        }
        if (!applyState.edgeFirewallPending()) return null;
        String edgeName = next.cluster().edgeNode();
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            String fwErr = EdgeFirewall.applyPending(git, ex, edgeName);
            if (fwErr == null) applyState.setEdgeFirewallPending(false);
            return fwErr;
        } catch (RuntimeException e) {
            return "Vatrozid edgea nije primijenjen: " + e.getMessage();
        }
    }

    /** Ishod provjere novog L4 porta na edgeu: kršenja, ili upozorenje kad edge nije pročitan. */
    private record PortCheck(List<Violation> violations, List<String> warnings) {}

    /**
     * Novi L4 port rute na samom edgeu ({@link net.slavus.spaas.caddy.EdgePortCheck}): ne smije ga već objavljivati
     * compose Caddyja izvan L4 bloka, slušati drugi proces ili kontejner, ni biti port sshd-a. Port koji ruta već drži
     * se ne provjerava; edge koji ne odgovori daje samo upozorenje.
     */
    private PortCheck portCheck(String edgeName, String name, ExternalRoute route) {
        if (route.listen() == null) return new PortCheck(List.of(), List.of());
        record Edge(int ssh, String compose, String caddy, boolean same) {}
        try {
            Edge e = RepoLock.run(() -> {
                ClusterState s = ClusterState.load(git);
                NodeConfig n = s.nodes().get(edgeName);
                ExternalRoute old = s.routes().get(name);
                boolean same = old != null && old.isL4() && Objects.equals(old.listen(), route.listen())
                        && Objects.equals(old.kind(), route.kind());
                String root = (n == null ? "" : n.basePath()) + "/" + s.cluster().caddyDir();
                return new Edge(n == null || n.sshPort() == 0 ? 22 : n.sshPort(), root + "/compose.yml",
                        s.cluster().caddyDir() + "-caddy-1", same);
            });
            if (e.same()) return new PortCheck(List.of(), List.of());
            try (NodeExecutor ex = executors.forNode(edgeName)) {
                return new PortCheck(net.slavus.spaas.caddy.EdgePortCheck.check(ex, e.ssh(), e.compose(), e.caddy(),
                        List.of(route.listen() + "/" + route.kind())), List.of());
            }
        } catch (RuntimeException ex) {
            LOG.infof("Portovi edgea nisu pročitani za L4 rutu %s: %s", name, ex.getMessage());
            return new PortCheck(List.of(), List.of("Portovi edgea nisu pročitani (" + ex.getMessage() + "); ako je port "
                    + route.listen() + "/" + route.kind() + " zauzet, Caddy se vraća na prethodno stanje"));
        }
    }

    /**
     * Doseg upstreama s edgea: {@code curl} s fiksnim argumentima (URL je kanonski i u navodnicima), 5 s. Vraća samo
     * HTTP kod ili vrstu greške, nikad izlaz ni tijelo odgovora.
     */
    public Probe probe(String name) {
        requireName(name, "ROUTE_NAME_INVALID", "Ime rute");
        record Target(String edge, ExternalRoute route, boolean valid) {}
        Target t = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            ExternalRoute r = state.routes().get(name);
            if (r == null) throw new NotFoundException("Ruta ne postoji: " + name);
            // ruta gurnuta mimo kontrolera prolazi iste provjere prije nego edge išta pozove
            return new Target(state.cluster().edgeNode(), r, violations(r, state).isEmpty());
        });
        if (!t.valid()) return new Probe(null, "invalid");
        if (t.route().isL4()) return probeL4(t.edge(), t.route());
        ExternalRoute.Upstream u = ExternalRoute.parseUpstream(t.route().upstream());
        ExecResult res;
        try (NodeExecutor ex = executors.forNode(t.edge())) {
            res = ex.exec(probeCommand(u, u.hostname() ? t.route().resolved() : null), PROBE_TIMEOUT);
        } catch (RuntimeException e) {
            return new Probe(null, "edge");
        }
        if (res.exitCode() == 0) {
            String code = res.stdout().strip();
            if (code.matches("^[1-5]\\d\\d$")) return new Probe(Integer.parseInt(code), null);
            return new Probe(null, "no-response");
        }
        return new Probe(null, curlError(res.exitCode()));
    }

    /**
     * TCP doseg L4 upstreama s edgea: otvaranje veze na adresu kojom ide i Caddy (zakucana za ime), 5 s; UDP se ne
     * može provjeriti bez protokola ({@code error: udp}).
     */
    private Probe probeL4(String edgeName, ExternalRoute r) {
        if (ExternalRoute.UDP.equals(r.kind())) return new Probe(null, "udp");
        ExternalRoute.Upstream u = r.parsed();
        String ip = u.hostname() ? r.resolved() : u.host();
        if (!ExternalRoute.isIpLiteral(ip)) return new Probe(null, "invalid");
        String addr = ip.contains(":") ? ExternalRoute.canonicalIpv6(ip) : ip;
        ExecResult res;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            res = ex.exec("timeout 5 bash -c '</dev/tcp/" + addr + "/" + u.effectivePort() + "'", PROBE_TIMEOUT);
        } catch (RuntimeException e) {
            return new Probe(null, "edge");
        }
        if (res.exitCode() == 0) return new Probe(null, null, true);
        return new Probe(null, res.exitCode() == 124 ? "timeout" : "connect", false);
    }

    /** Varijable proxyja koje curl inače poštuje; doseg ide izravno s edgea, kao Caddy. */
    private static final String NO_PROXY_ENV = "env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY"
            + " -u ALL_PROXY -u all_proxy";

    /**
     * URL je kanonski ({@link ExternalRoute.Upstream#url}, bez navodnika i razmaka) i uvijek u navodnicima. {@code -q}
     * (prvi argument) isključuje {@code ~/.curlrc}; {@code pinned}: ime ide na adresu koju koristi i Caddy
     * ({@code --resolve}).
     */
    static String probeCommand(ExternalRoute.Upstream u, String pinned) {
        String url = u.url();
        if (url.contains("'") || pinned != null && !ExternalRoute.isIpLiteral(pinned)) {
            throw new IllegalArgumentException("Upstream nije kanonski: " + url);
        }
        String resolve = pinned == null ? "" : " --resolve '" + u.host() + ":" + u.effectivePort() + ":"
                + (pinned.contains(":") ? "[" + ExternalRoute.canonicalIpv6(pinned) + "]" : pinned) + "'";
        return NO_PROXY_ENV + " curl -q -sk -o /dev/null -w '%{http_code}' --max-time 5 --proto '=http,https'"
                + " --max-redirs 0" + resolve + " '" + url + "'";
    }

    /** Vrsta greške po izlaznom kodu curla (https://curl.se/libcurl/c/libcurl-errors.html). */
    static String curlError(int exit) {
        return switch (exit) {
            case 6 -> "dns";
            case 7 -> "connect";
            case 28 -> "timeout";
            case 35, 51, 53, 54, 58, 59, 60, 64, 66, 77, 80, 82, 83, 90, 91 -> "tls";
            case 52, 56 -> "no-response";
            default -> "error";
        };
    }

    private record Rendered(byte[] caddyfile, List<ServiceSpec> routable, List<ExternalRoute> routes) {}

    /**
     * Caddyfile za stanje {@code state} uz ručni dio iz {@code existing}; {@code required} (ruta koja se sprema) mora
     * ući, inače kršenje s razlogom. Zovi unutar {@link RepoLock}.
     */
    private Rendered render(ClusterState state, String required, byte[] existing) {
        List<ServiceSpec> routable = ChangeChecks.renderable(state, state.services(), state::compose,
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of()), new HashMap<>());
        Map<String, String> excluded = new TreeMap<>();
        List<ExternalRoute> routes = ChangeChecks.renderableRoutes(state, routable, existing,
                applyState.domainOwners(), excluded);
        recordExcluded(edgeProblems(), excluded);
        if (required != null && routes.stream().noneMatch(r -> r.name().equals(required))) {
            throw new ValidationException(List.of(new Violation("ROUTE_NOT_RENDERABLE", null, "Ruta " + required
                    + " ne može u Caddyfile: " + excluded.getOrDefault(ChangeChecks.ROUTE_OWNER + required, "?"))));
        }
        return new Rendered(CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(), existing),
                routable, routes);
    }

    /**
     * Rute izostavljene iz Caddyfilea ({@code route:<ime>} → razlog, iz {@link ChangeChecks#renderableRoutes}) kao
     * pažnja edgea; prethodne se brišu.
     */
    public static void recordExcluded(net.slavus.spaas.wg.EdgeProblems problems, Map<String, String> excluded) {
        problems.clearPrefix(PROBLEM_EXCLUDED);
        excluded.forEach((key, reason) -> {
            if (key.startsWith(ChangeChecks.ROUTE_OWNER)) {
                problems.set(key, "Vanjska ruta " + key.substring(ChangeChecks.ROUTE_OWNER.length())
                        + " nije u Caddyfileu: " + reason);
            }
        });
    }

    /** Null kad je Caddyfile primijenjen; neuspjeh ponavlja watcher (Caddy na čekanju). */
    private String applyCaddy(ClusterState state, Rendered r) {
        ClusterConfig c = state.cluster();
        NodeConfig edge = state.nodes().get(c.edgeNode());
        if (edge == null) {
            applyState.setCaddyPending(true);
            return "Edge node ne postoji u nodes/: " + c.edgeNode();
        }
        DeployResult d;
        try (NodeExecutor ex = executors.forNode(edge.name())) {
            d = caddy.apply(ex, edge.name(), edge.basePath(), c.caddyDir(), r.caddyfile(), state.caddyConfFiles(),
                    true);
        } catch (RuntimeException e) {
            applyState.setCaddyPending(true);
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
        if (!d.ok()) {
            applyState.setCaddyPending(true);
            return d.error();
        }
        applyState.replaceDomainOwners(ChangeChecks.routeOwners(r.routable(), r.routes()));
        return null;
    }

    /**
     * Domena koju već ima stranica u ručnom dijelu {@code caddyfile}; null kad je nema.
     *
     * @throws IllegalArgumentException kad se ručni dio ne može raščlaniti
     */
    static String manualDomainTaken(String domain, byte[] caddyfile) {
        if (!CaddyTakeover.manualDomains(caddyfile).contains(domain.toLowerCase(Locale.ROOT))) return null;
        return "Domenu " + domain + " već ima ručni blok u Caddyfileu (ispod oznake „" + CaddyfileRenderer.MARKER
                + "“); pretvori taj blok u rutu u Postavke → Caddy ili ga ukloni iz ručnog dijela";
    }

    /** Sudar domene rute: servis, druga ruta ili kontroler; null kad je slobodna. */
    static String domainTaken(ExternalRoute route, ClusterState state) {
        String d = route.domain();
        for (ServiceSpec s : state.services().values()) {
            if (d.equalsIgnoreCase(String.valueOf(s.domain()))) {
                return "Domenu " + d + " već koristi servis " + s.name();
            }
        }
        for (ExternalRoute r : state.routes().values()) {
            if (!r.name().equals(route.name()) && d.equalsIgnoreCase(String.valueOf(r.domain()))) {
                return "Domenu " + d + " već koristi vanjska ruta " + r.name();
            }
        }
        if (d.equalsIgnoreCase("spaas." + state.cluster().baseDomain())) {
            return "Domena " + d + " je adresa kontrolera";
        }
        return null;
    }

    private static ExternalRoute build(String name, RouteRequest req, ExternalRoute.BasicAuth auth) {
        String kind = req.kind() == null || req.kind().isBlank() ? null : req.kind().strip().toLowerCase(Locale.ROOT);
        if (kind != null && !ExternalRoute.HTTP.equals(kind)) {
            return buildL4(name, kind, req);
        }
        String domain = req.domain() == null ? null : req.domain().strip().toLowerCase(Locale.ROOT);
        String upstream = req.upstream() == null ? null : req.upstream().strip();
        try {
            upstream = ExternalRoute.parseUpstream(upstream).url();
        } catch (IllegalArgumentException e) {
            // ostaje kakav jest; ExternalRoute.violations prijavljuje UPSTREAM_INVALID
        }
        ExternalRoute.Via via = switch (String.valueOf(req.via()).toLowerCase(Locale.ROOT)) {
            case "direct" -> ExternalRoute.Via.DIRECT;
            case "wg" -> ExternalRoute.Via.WG;
            default -> null;
        };
        Map<String, String> headers = req.headers() == null || req.headers().isEmpty() ? null
                : new TreeMap<>(req.headers());
        return new ExternalRoute(name, domain, upstream, req.tlsSkipVerify(), via,
                via == ExternalRoute.Via.WG ? req.peer() : null, headers, auth,
                via == ExternalRoute.Via.DIRECT && req.allowPrivate());
    }

    /** L4 ruta iz zahtjeva: kanonski {@code host:port}, TLS (zadano none) i SNI malim slovima; HTTP polja se ne čitaju. */
    private static ExternalRoute buildL4(String name, String kind, RouteRequest req) {
        String upstream = req.upstream() == null ? null : req.upstream().strip();
        try {
            upstream = ExternalRoute.parseL4Upstream(kind, upstream).hostPort();
        } catch (IllegalArgumentException e) {
            // ostaje kakav jest; ExternalRoute.violations prijavljuje UPSTREAM_INVALID
        }
        ExternalRoute.Via via = switch (String.valueOf(req.via()).toLowerCase(Locale.ROOT)) {
            case "direct" -> ExternalRoute.Via.DIRECT;
            case "wg" -> ExternalRoute.Via.WG;
            default -> null;
        };
        String tls = req.tls() == null || req.tls().isBlank() ? ExternalRoute.TLS_NONE
                : req.tls().strip().toLowerCase(Locale.ROOT);
        String sni = req.sni() == null || req.sni().isBlank() ? null : req.sni().strip().toLowerCase(Locale.ROOT);
        return new ExternalRoute(name, null, upstream, false, via, via == ExternalRoute.Via.WG ? req.peer() : null,
                null, null, via == ExternalRoute.Via.DIRECT && req.allowPrivate(), null, kind,
                req.listen() == null ? null : req.listen(), tls, sni);
    }

    /**
     * Basic auth rute: nova lozinka se hashira na edgeu, bez nove lozinke ostaje hash postojeće rute za istog
     * korisnika.
     */
    private ExternalRoute.BasicAuth basicAuth(String name, BasicAuthRequest req, String edgeName) {
        if (req == null) return null;
        String user = req.user() == null ? null : req.user().strip();
        String password = req.password();
        if (password == null || password.isEmpty()) {
            Optional<ExternalRoute.BasicAuth> old = RepoLock.run(() -> Optional.ofNullable(
                    ClusterState.load(git).routes().get(name)).map(ExternalRoute::basicAuth));
            if (old.isPresent() && old.get().user().equals(user)) return old.get();
            throw new ValidationException(List.of(new Violation("BASIC_AUTH_PASSWORD_MISSING", null,
                    "Upiši lozinku za korisnika " + user)));
        }
        if (password.length() < MIN_PASSWORD || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES
                || password.contains("\n") || password.contains("\r")) {
            throw new ValidationException(List.of(new Violation("BASIC_AUTH_INVALID", null, "Lozinka mora imati "
                    + MIN_PASSWORD + " do " + MAX_PASSWORD_BYTES + " bajta, bez novih redova")));
        }
        ExternalRoute.BasicAuth probe = new ExternalRoute.BasicAuth(user, "$2a$14$" + "a".repeat(53));
        List<Violation> v = new ExternalRoute(name, "x.hr", "http://192.0.2.1", false, ExternalRoute.Via.DIRECT, null,
                null, probe, false).violations();
        if (!v.isEmpty()) throw new ValidationException(v);
        return new ExternalRoute.BasicAuth(user, hashOnEdge(edgeName, password));
    }

    /** {@code caddy hash-password} u spaas Caddyju na edgeu; lozinka samo kroz stdin, nikad u argv-u ni logu. */
    private String hashOnEdge(String edgeName, String password) {
        record Caddy(String root) {}
        Caddy c = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            NodeConfig edge = state.nodes().get(edgeName);
            if (edge == null) throw new IllegalStateException("Edge node ne postoji u nodes/: " + edgeName);
            return new Caddy(edge.basePath() + "/" + state.cluster().caddyDir());
        });
        String cmd = "docker compose -f " + quote(c.root() + "/compose.yml")
                + " exec -T caddy caddy hash-password --algorithm bcrypt";
        ExecResult r;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            r = ex.exec(cmd, (password + "\n").getBytes(StandardCharsets.UTF_8), TIMEOUT);
        }
        String hash = r.stdout().strip();
        if (!r.ok() || !ExternalRoute.isBcrypt(hash)) {
            throw new IllegalStateException("caddy hash-password na edgeu nije uspio (izlaz " + r.exitCode() + ")");
        }
        return hash;
    }

    /** Za izravan privatni upstream: razlog ako je adresa (ili zakucana adresa imena) u Docker mreži edgea. */
    private String dockerHit(ExternalRoute route, String edgeName) {
        if (route.via() != ExternalRoute.Via.DIRECT || !route.allowPrivate()) return null;
        ExternalRoute.Upstream u;
        try {
            u = route.parsed();
        } catch (IllegalArgumentException e) {
            return null;
        }
        String ip = u.hostname() ? route.resolved() : u.host();
        if (ip == null) return null;
        for (String net : networks(edgeName).docker()) {
            if (containsAddress(net, ip)) {
                return "Upstream " + route.upstream() + " nije dopušten: " + dockerReason(ip, net);
            }
        }
        return null;
    }

    /**
     * Za izravan upstream s imenom hosta: razrješavanje u Caddy kontejneru na edgeu; svaka adresa mora biti
     * dopuštena (i izvan Docker mreža edgea), a zakucava se postojeća adresa ako je još među njima, inače prva IPv4
     * (ili prva). Kršenja idu u {@code out}.
     */
    private ExternalRoute pin(ExternalRoute route, String edgeName, List<Violation> out) {
        ExternalRoute.Upstream u;
        try {
            u = route.parsed();
        } catch (IllegalArgumentException e) {
            return route;
        }
        if (route.via() != ExternalRoute.Via.DIRECT || !u.hostname()) return route.withResolved(null);
        List<String> ips = resolveInCaddy(edgeName, u.host());
        if (ips.isEmpty()) {
            out.add(new Violation("UPSTREAM_UNRESOLVED", null, "Ime " + u.host()
                    + " se ne razrješava u Caddy kontejneru na edgeu"));
            return route;
        }
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        List<String> docker = route.allowPrivate() ? networks(edgeName).docker() : List.of();
        for (String ip : ips) {
            String reason = forbiddenAddress(ip, state, route.allowPrivate());
            if (reason == null) {
                reason = docker.stream().filter(n -> containsAddress(n, ip)).findFirst()
                        .map(n -> dockerReason(ip, n)).orElse(null);
            }
            if (reason != null) {
                out.add(new Violation("UPSTREAM_FORBIDDEN", null, "Upstream " + route.upstream()
                        + " se razrješava na " + ip + ", što nije dopušteno: " + reason));
            }
        }
        if (!out.isEmpty()) return route;
        ExternalRoute old = state.routes().get(route.name());
        String keep = old != null && route.upstream().equals(old.upstream()) && ips.contains(old.resolved())
                ? old.resolved() : null;
        String pinned = keep != null ? keep
                : ips.stream().filter(WgAddressing::isIpv4).findFirst().orElse(ips.get(0));
        return route.withResolved(pinned);
    }

    /**
     * Adrese imena iz Caddy kontejnera na edgeu ({@code getent ahosts}, isti resolver i /etc/hosts kao Caddy);
     * prazno kad se ime ne razrješava. Ime je već provjereno ({@link ExternalRoute#parseUpstream}).
     */
    List<String> resolveInCaddy(String edgeName, String host) {
        if (!host.matches("^[a-z0-9.-]{1,253}$")) throw new IllegalArgumentException("Neispravno ime: " + host);
        String root = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            NodeConfig edge = state.nodes().get(edgeName);
            if (edge == null) throw new IllegalStateException("Edge node ne postoji u nodes/: " + edgeName);
            return edge.basePath() + "/" + state.cluster().caddyDir();
        });
        ExecResult r;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            r = ex.exec("docker compose -f " + quote(root + "/compose.yml") + " exec -T caddy getent ahosts '"
                    + host + "'", TIMEOUT);
        }
        if (r.exitCode() == 2) return List.of();
        if (!r.ok()) {
            throw new IllegalStateException("Razrješavanje " + host + " u Caddy kontejneru nije uspjelo (izlaz "
                    + r.exitCode() + ")");
        }
        LinkedHashSet<String> ips = new LinkedHashSet<>();
        for (String line : r.stdout().split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length == 0 || t[0].isEmpty()) continue;
            if (WgAddressing.isIpv4(t[0])) ips.add(t[0]);
            else if (ExternalRoute.ipv6Bytes(t[0]) != null) ips.add(ExternalRoute.canonicalIpv6(t[0]));
        }
        return List.copyOf(ips);
    }

    /** Zajednička pažnja edgea (rute izostavljene iz Caddyfilea, promijenjen DNS upstreama). */
    public net.slavus.spaas.wg.EdgeProblems edgeProblems() {
        return wireguard.edgeProblems();
    }

    static final String PROBLEM_DNS = "route-dns:";
    static final String PROBLEM_EXCLUDED = "route:";

    /**
     * Ponovno razrješavanje zakucanih imena (svakih 6 h): adresa koja više nije među razriješenima ili nova
     * nedopuštena adresa postaje pažnja edgea; zakucana adresa se ne mijenja sama (promjena ide kroz spremanje).
     */
    @io.quarkus.scheduler.Scheduled(every = "6h", delayed = "10m",
            concurrentExecution = io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP)
    void scheduledRecheck() {
        try {
            recheckResolutions();
        } catch (RuntimeException e) {
            LOG.warn("Ponovno razrješavanje upstreamova vanjskih ruta nije uspjelo", e);
        }
    }

    public void recheckResolutions() {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        String edgeName = state.cluster().edgeNode();
        try {
            networks(edgeName); // svježe Docker mreže (iz keša dok vrijede)
        } catch (RuntimeException e) {
            LOG.infof("Mreža edgea nije pročitana za provjeru ruta: %s", e.getMessage());
        }
        Set<String> seen = new java.util.HashSet<>();
        for (ExternalRoute r : state.routes().values()) {
            ExternalRoute.Upstream u;
            try {
                u = r.parsed();
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (r.via() != ExternalRoute.Via.DIRECT || !u.hostname() || r.resolved() == null) continue;
            seen.add(PROBLEM_DNS + r.name());
            List<String> ips;
            try {
                ips = resolveInCaddy(edgeName, u.host());
            } catch (RuntimeException e) {
                edgeProblems().set(PROBLEM_DNS + r.name(), "Ruta " + r.name() + ": " + u.host()
                        + " nije ponovno razriješen: " + e.getMessage());
                continue;
            }
            List<String> docker = knownDockerNetworks;
            String bad = ips.stream().map(ip -> {
                String reason = forbiddenAddress(ip, state, r.allowPrivate());
                if (reason == null && r.allowPrivate()) {
                    reason = docker.stream().filter(n -> containsAddress(n, ip)).findFirst()
                            .map(n -> dockerReason(ip, n)).orElse(null);
                }
                return reason == null ? null : ip + " nije dopušten (" + reason + ")";
            }).filter(Objects::nonNull).findFirst().orElse(null);
            if (bad != null) {
                edgeProblems().set(PROBLEM_DNS + r.name(), "Ruta " + r.name() + ": " + u.host()
                        + " se sada razrješava na " + bad + "; Caddy i dalje ide na " + r.resolved());
            } else if (!ips.contains(r.resolved())) {
                edgeProblems().set(PROBLEM_DNS + r.name(), "Ruta " + r.name() + ": " + u.host()
                        + " se sada razrješava na " + String.join(", ", ips) + ", a Caddy ide na zakucanu "
                        + r.resolved() + "; provjeri i ponovno spremi rutu");
            } else {
                edgeProblems().clear(PROBLEM_DNS + r.name());
            }
        }
        edgeProblems().all().keySet().stream().filter(k -> k.startsWith(PROBLEM_DNS) && !seen.contains(k))
                .forEach(edgeProblems()::clear);
    }

    /** IPv4 ili IPv6 CIDR sadrži adresu. */
    static boolean containsAddress(String cidr, String ip) {
        int slash = cidr.indexOf('/');
        if (slash < 0) return false;
        if (WgAddressing.isIpv4(ip)) {
            try {
                return WgAddressing.parseCidr(cidr, 0).contains(WgAddressing.address(ip));
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        byte[] net = ExternalRoute.ipv6Bytes(cidr.substring(0, slash));
        byte[] a = ExternalRoute.ipv6Bytes(ip);
        if (net == null || a == null) return false;
        int prefix;
        try {
            prefix = Integer.parseInt(cidr.substring(slash + 1));
        } catch (NumberFormatException e) {
            return false;
        }
        if (prefix < 0 || prefix > 128) return false;
        for (int bit = 0; bit < prefix; bit++) {
            int mask = 0x80 >>> (bit % 8);
            if ((net[bit / 8] & mask) != (a[bit / 8] & mask)) return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- vanjski WireGuard peerovi

    /**
     * Sprema peer (nova adresa iz {@code wgSubnet}, postojeći zadržava svoju) i dodaje ga na edge kroz
     * {@code syncconf}. Odgovor nosi sve za {@code wg0.conf} uređaja osim privatnog ključa, koji je samo u pregledniku.
     */
    public PeerSaved savePeer(String name, PeerRequest req, String author) {
        requireName(name, "PEER_NAME_INVALID", "Ime peera");
        if (req == null) throw new IllegalArgumentException("Nedostaje peer");
        String publicKey = req.publicKey() == null ? null : req.publicKey().strip();
        List<String> subnets = new ArrayList<>(new LinkedHashSet<>(req.subnets() == null ? List.<String>of()
                : req.subnets().stream().map(String::strip).filter(s -> !s.isEmpty()).toList()));
        String endpoint = req.endpoint() == null || req.endpoint().isBlank() ? null : req.endpoint().strip();
        List<Violation> early = new ArrayList<>();
        if (!WgConfig.isPublicKey(publicKey)) {
            early.add(new Violation("PEER_KEY_INVALID", null, "Javni ključ mora biti WireGuard ključ (base64, 44 znaka)"));
        }
        List<WgAddressing.Cidr> parsed = new ArrayList<>();
        for (String s : subnets) {
            WgAddressing.Cidr c;
            try {
                c = WgAddressing.parseCidr(s, ExternalPeer.MIN_SUBNET_PREFIX);
            } catch (IllegalArgumentException e) {
                early.add(new Violation("PEER_SUBNET_INVALID", null, "Podmreža " + s + ": " + e.getMessage()
                        + " (npr. 192.168.5.0/24)"));
                continue;
            }
            ExternalPeer.SubnetProblem p = ExternalPeer.subnetProblem(c, req.allowPublic());
            if (p != null) {
                early.add(new Violation(p.code(), null, p.message()));
            } else {
                parsed.add(c);
            }
        }
        if (endpoint != null && !ExternalPeer.isValidEndpoint(endpoint)) {
            early.add(new Violation("PEER_ENDPOINT_INVALID", null, "Endpoint mora biti host:port: " + endpoint));
        }
        if (req.keepalive() != null && (req.keepalive() < 0 || req.keepalive() > 65535)) {
            early.add(new Violation("PEER_KEEPALIVE_INVALID", null, "Keepalive mora biti 0–65535 s"));
        }
        if (!early.isEmpty()) throw new ValidationException(early);
        record Pre(String edge, Set<String> hosts) {}
        Pre pre = RepoLock.run(() -> {
            ClusterState s = ClusterState.load(git);
            Set<String> hosts = new LinkedHashSet<>();
            s.nodes().values().forEach(n -> {
                if (n.address() != null) hosts.add(n.address());
            });
            s.externalPeers().values().forEach(o -> {
                if (!o.name().equals(name) && o.endpoint() != null) hosts.add(ExternalPeer.endpointHost(o.endpoint()));
            });
            if (endpoint != null) hosts.add(ExternalPeer.endpointHost(endpoint));
            return new Pre(s.cluster().edgeNode(), hosts);
        });
        String edgeName = pre.edge();
        EdgeNetworks edgeNets = parsed.isEmpty() ? null : networks(edgeName);
        // adrese nodeova i endpointa drugih peerova (imena se razrješavaju izvan RepoLocka)
        Map<String, List<String>> resolved = parsed.isEmpty() ? Map.of() : resolveAll(pre.hosts());

        record Committed(ExternalPeer peer, String edgePub, String edgeAddress, String edgeIp, String commit) {}
        return nodeOps.hold(edgeName, "vanjski WireGuard peer " + name, () -> {
            Committed c = RepoLock.run(() -> {
                String oldHead = sync(author);
                if (!Objects.equals(oldHead, req.expectedHead())) throw new ConflictException(oldHead);
                ClusterState state = ClusterState.load(git);
                String wgSubnet = state.cluster().wgSubnet();
                NodeConfig edge = state.nodes().get(edgeName);
                Optional<String> edgePub = peerKey(edgeName);
                if (edge == null || edgePub.isEmpty()) {
                    throw new ValidationException(List.of(new Violation("EDGE_NO_WG", null,
                            "Edge node još nema WireGuard; najprije pripremi edge")));
                }
                ExternalPeer existing = state.externalPeers().get(name);
                Set<String> usedIps = new java.util.HashSet<>();
                Map<String, String> keys = new HashMap<>();
                keys.put(edgePub.get(), "edge " + edgeName);
                for (NodeConfig n : state.nodes().values()) {
                    if (n.wgIp() != null) usedIps.add(n.wgIp());
                    if (!n.name().equals(edgeName)) peerKey(n.name()).ifPresent(k -> keys.put(k, "node " + n.name()));
                }
                List<Violation> v = new ArrayList<>();
                WgAddressing.Cidr wg = WgAddressing.subnet(wgSubnet);
                for (ExternalPeer o : state.externalPeers().values()) {
                    if (o.name().equals(name)) continue;
                    if (o.ip() != null) usedIps.add(o.ip());
                    if (o.publicKey() != null) keys.put(o.publicKey(), "vanjski peer " + o.name());
                    for (String os : o.subnets()) {
                        for (WgAddressing.Cidr p : parsed) {
                            if (overlaps(os, p)) v.add(overlap(p, "podmrežom " + os + " vanjskog peera " + o.name()));
                        }
                    }
                }
                if (keys.containsKey(publicKey)) {
                    v.add(new Violation("PEER_KEY_DUPLICATE", null, "Isti javni ključ ima " + keys.get(publicKey)
                            + "; svaki uređaj treba svoj par ključeva"));
                }
                for (WgAddressing.Cidr p : parsed) {
                    if (p.overlaps(wg)) v.add(overlap(p, "WireGuard podmrežom klastera " + wgSubnet));
                    for (String d : edgeNets.docker()) {
                        if (overlaps(d, p)) v.add(overlap(p, "Docker mrežom edgea " + d));
                    }
                    for (EdgeRoute r : edgeNets.routes()) {
                        // izuzete su samo rute na wg0: one unutar wgSubnet i vlastite rute ovog peera
                        boolean own = "wg0".equals(r.dev()) && (wg.contains(r.cidr())
                                || existing != null && existing.subnets().contains(r.cidr().toString()));
                        if (!own && r.cidr().overlaps(p)) {
                            v.add(overlap(p, "rutom edgea " + r.cidr() + (r.dev() == null ? "" : " (" + r.dev() + ")")));
                        }
                    }
                    infraHit(p, "adresu edgea", edgeNets.addresses()).ifPresent(v::add);
                    infraHit(p, "gateway edgea", edgeNets.gateways()).ifPresent(v::add);
                    infraHit(p, "DNS resolver edgea", edgeNets.resolvers()).ifPresent(v::add);
                    for (NodeConfig n : state.nodes().values()) {
                        infraHit(p, "adresu noda " + n.name(), resolved.getOrDefault(n.address(), List.of()))
                                .ifPresent(v::add);
                    }
                    if (endpoint != null) {
                        // vlastiti endpoint u vlastitoj podmreži: tunel bi išao sam u sebe
                        infraHit(p, "vlastiti endpoint",
                                resolved.getOrDefault(ExternalPeer.endpointHost(endpoint), List.of())).ifPresent(v::add);
                    }
                    for (ExternalPeer o : state.externalPeers().values()) {
                        if (o.name().equals(name) || o.endpoint() == null) continue;
                        infraHit(p, "endpoint vanjskog peera " + o.name(),
                                resolved.getOrDefault(ExternalPeer.endpointHost(o.endpoint()), List.of()))
                                .ifPresent(v::add);
                    }
                }
                String ip = existing != null && existing.ip() != null && !usedIps.contains(existing.ip())
                        ? existing.ip() : WgAddressing.allocate(wgSubnet, usedIps);
                List<String> allowed = new ArrayList<>(List.of(ip + "/32"));
                parsed.forEach(p -> allowed.add(p.toString()));
                ExternalPeer peer = new ExternalPeer(name, publicKey, ip, allowed, endpoint, req.keepalive(),
                        req.allowPublic() ? Boolean.TRUE : null);
                v.addAll(routesLosingPeer(state, peer));
                if (v.isEmpty()) {
                    String problem = peer.problem(wgSubnet);
                    if (problem != null) v.add(new Violation("PEER_INVALID", null, problem));
                }
                if (!v.isEmpty()) throw new ValidationException(v);
                String commit = CommitPush.run(CommitSource.GUI, git, oldHead,
                        Map.of(RepoPaths.wgExternal(name), RepoYaml.write(peer)), Set.of(),
                        "wireguard: vanjski peer " + name + " " + ip, author);
                audit.record(author, AUDIT_PEER, name + " " + ip);
                return new Committed(peer, edgePub.get(), edge.address(), WgAddressing.edgeIp(wgSubnet), commit);
            });
            String err = syncEdge();
            return new PeerSaved(c.peer(), c.edgePub(), c.edgeAddress(), c.edgeIp(), c.commit(), err);
        });
    }

    /** Briše peer s edgea ({@code syncconf}); ruta koja ga koristi to sprječava. */
    public Saved deletePeer(String name, String expectedHead, String author) {
        requireName(name, "PEER_NAME_INVALID", "Ime peera");
        String edgeName = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        return nodeOps.hold(edgeName, "brisanje vanjskog WireGuard peera " + name, () -> {
            String commit = RepoLock.run(() -> {
                String oldHead = sync(author);
                if (!Objects.equals(oldHead, expectedHead)) throw new ConflictException(oldHead);
                ClusterState state = ClusterState.load(git);
                if (git.read(RepoPaths.wgExternal(name)).isEmpty()) {
                    throw new NotFoundException("Vanjski peer ne postoji: " + name);
                }
                List<String> users = state.routes().values().stream()
                        .filter(r -> r.via() == ExternalRoute.Via.WG && name.equals(r.peer()))
                        .map(ExternalRoute::name).sorted().toList();
                if (!users.isEmpty()) {
                    throw new ValidationException(List.of(new Violation("PEER_IN_USE", null, "Peer " + name
                            + " koriste vanjske rute: " + String.join(", ", users) + "; najprije ih obriši ili promijeni")));
                }
                String id = CommitPush.run(CommitSource.GUI, git, oldHead, Map.of(), Set.of(RepoPaths.wgExternal(name)),
                        "wireguard: vanjski peer " + name + " obrisan", author);
                audit.record(author, AUDIT_PEER_DELETED, name);
                return id;
            });
            String err = syncEdge();
            return new Saved(commit, err == null, err);
        });
    }

    /** Rute kroz peer čiji upstream ne bi više bio unutar novih {@code allowedIps}. */
    private static List<Violation> routesLosingPeer(ClusterState state, ExternalPeer peer) {
        List<Violation> v = new ArrayList<>();
        for (ExternalRoute r : state.routes().values()) {
            if (r.via() != ExternalRoute.Via.WG || !peer.name().equals(r.peer())) continue;
            try {
                if (!insidePeer(r.parsed(), peer)) {
                    v.add(new Violation("PEER_IN_USE", null, "Ruta " + r.name() + " koristi " + r.upstream()
                            + ", koji ne bi više bio unutar allowedIps peera"));
                }
            } catch (IllegalArgumentException e) {
                // neispravna ruta ionako nije u Caddyfileu
            }
        }
        return v;
    }

    /** Kršenje kad podmreža sadrži neku od adresa ({@code what} opisuje čije su). */
    private static Optional<Violation> infraHit(WgAddressing.Cidr subnet, String what, List<String> addresses) {
        for (String a : addresses) {
            if (WgAddressing.isIpv4(a) && subnet.contains(WgAddressing.address(a))) {
                return Optional.of(overlap(subnet, what + " " + a + " (promet prema njoj otišao bi peeru)"));
            }
        }
        return Optional.empty();
    }

    /** IPv4 adrese hostova: literal ostaje, ime se razrješava na kontroleru; nerazrješivo ime nema adresa. */
    static Map<String, List<String>> resolveAll(Set<String> hosts) {
        Map<String, List<String>> out = new HashMap<>();
        for (String h : hosts) {
            if (WgAddressing.isIpv4(h)) {
                out.put(h, List.of(h));
                continue;
            }
            try {
                out.put(h, java.util.Arrays.stream(java.net.InetAddress.getAllByName(h))
                        .filter(a -> a instanceof java.net.Inet4Address).map(java.net.InetAddress::getHostAddress)
                        .toList());
            } catch (java.net.UnknownHostException | SecurityException e) {
                LOG.debugf("%s se ne razrješava: %s", h, e.getMessage());
            }
        }
        return out;
    }

    private static Violation overlap(WgAddressing.Cidr subnet, String with) {
        return new Violation("PEER_SUBNET_OVERLAP", null, "Podmreža " + subnet + " preklapa se s " + with);
    }

    private static boolean overlaps(String cidr, WgAddressing.Cidr with) {
        try {
            return WgAddressing.parseCidr(cidr, 0).overlaps(with);
        } catch (IllegalArgumentException e) {
            return false; // IPv6 Docker mreža ili neispravan zapis
        }
    }

    /** {@code wg syncconf} na edgeu; null kad je uspio, inače poruka (commit je već pushan). */
    private String syncEdge() {
        try {
            wireguard.syncEdge();
            return null;
        } catch (RuntimeException e) {
            LOG.warn("Sinkronizacija WireGuarda na edgeu nije uspjela", e);
            return "WireGuard na edgeu nije sinkroniziran: " + e.getMessage();
        }
    }

    /** Docker mreže i rute edgea, keširane {@link #EDGE_NETWORKS_TTL} (jedan SSH upit za više spremanja). */
    private EdgeNetworks networks(String edgeName) {
        synchronized (edgeNetworks) {
            EdgeNetworks cached = edgeNetworks.get(edgeName);
            if (cached != null && Duration.between(cached.at(), now.get()).compareTo(EDGE_NETWORKS_TTL) < 0) {
                return cached;
            }
        }
        ExecResult docker;
        ExecResult routes;
        ExecResult addrs;
        Optional<byte[]> resolv;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            docker = ex.exec(DOCKER_NETWORKS, TIMEOUT);
            routes = ex.exec(EDGE_ROUTES, TIMEOUT);
            addrs = ex.exec(EDGE_ADDRESSES, TIMEOUT);
            resolv = ex.read("/etc/resolv.conf");
        }
        if (!docker.ok() || !routes.ok() || !addrs.ok()) {
            throw new IllegalStateException("Docker mreže, rute i adrese edgea nisu pročitane: "
                    + (!docker.ok() ? docker.stderr() : !routes.ok() ? routes.stderr() : addrs.stderr()).strip());
        }
        List<String> addresses = new ArrayList<>();
        java.util.regex.Matcher am = java.util.regex.Pattern.compile("\\binet (\\d{1,3}(?:\\.\\d{1,3}){3})/")
                .matcher(addrs.stdout());
        while (am.find()) addresses.add(am.group(1));
        List<String> gateways = new ArrayList<>();
        java.util.regex.Matcher gm = java.util.regex.Pattern.compile("\\bvia (\\d{1,3}(?:\\.\\d{1,3}){3})\\b")
                .matcher(routes.stdout());
        while (gm.find()) gateways.add(gm.group(1));
        List<String> resolvers = new ArrayList<>();
        for (String line : resolv.map(b -> new String(b, StandardCharsets.UTF_8)).orElse("").split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length >= 2 && t[0].equals("nameserver") && WgAddressing.isIpv4(t[1])) resolvers.add(t[1]);
        }
        List<String> nets = new ArrayList<>();
        for (String t : docker.stdout().split("\\s+")) {
            if (t.contains("/")) nets.add(t);
        }
        List<EdgeRoute> rs = new ArrayList<>();
        for (String line : routes.stdout().split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length == 0 || t[0].isEmpty() || t[0].equals("default")) continue;
            String dst = t[0].contains("/") ? t[0] : t[0] + "/32";
            String dev = null;
            for (int i = 1; i + 1 < t.length; i++) {
                if (t[i].equals("dev")) dev = t[i + 1];
            }
            try {
                rs.add(new EdgeRoute(WgAddressing.parseCidr(dst, 0), dev));
            } catch (IllegalArgumentException e) {
                // npr. "unreachable", "blackhole": bez odredišta za usporedbu
            }
        }
        EdgeNetworks n = new EdgeNetworks(now.get(), List.copyOf(nets), List.copyOf(rs), List.copyOf(addresses),
                List.copyOf(gateways), List.copyOf(resolvers));
        knownDockerNetworks = n.docker();
        List<String> edgeAddrs = new ArrayList<>(addresses);
        String edgeAddress = RepoLock.run(() -> {
            NodeConfig edge = ClusterState.load(git).nodes().get(edgeName);
            return edge == null ? null : edge.address();
        });
        if (edgeAddress != null) edgeAddrs.addAll(WireguardService.resolveIpv4(edgeAddress));
        knownEdgeAddresses = List.copyOf(edgeAddrs);
        WireguardService.rememberEdgeResolvers(n.resolvers());
        synchronized (edgeNetworks) {
            edgeNetworks.put(edgeName, n);
        }
        return n;
    }

    // ---------------------------------------------------------------- zajedničko

    /** Fetch i fast-forward; razišla grana se vraća na remote (kao {@link ChangeService}). Zovi unutar RepoLocka. */
    private String sync(String author) {
        SyncResult s = git.fetchAndFastForward();
        if (s.diverged()) {
            SyncResult reset = git.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
            audit.record(author, ChangeService.AUDIT_DISCARDED, reset.oldHead());
        }
        return git.head();
    }

    private Optional<String> peerKey(String node) {
        return git.read(RepoPaths.wgPeer(node)).map(b -> new String(b, StandardCharsets.UTF_8).strip())
                .filter(WgConfig::isPublicKey);
    }

    private static void requireName(String name, String code, String what) {
        if (!ServiceName.isValid(name)) {
            throw new ValidationException(List.of(new Violation(code, null,
                    what + ": mala slova, brojke i crtice, 2–31 znak (" + name + ")")));
        }
    }
}
