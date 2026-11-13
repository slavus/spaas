package net.slavus.spaas.routes;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExternalRouteServiceTest {

    static final String EDGE_PUB = "E".repeat(43) + "=";
    static final String NAS_PUB = "N".repeat(43) + "=";
    static final String CAM_PUB = "K".repeat(43) + "=";
    static final String HASH = "$2a$14$" + "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0";
    static final String CADDY_ROOT = "/services/caddy";

    static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    final List<String> audits = new ArrayList<>();
    final AtomicInteger clones = new AtomicInteger();
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    ExternalRouteService routes;

    @BeforeEach
    void setUp() throws Exception {
        ExternalRouteService.forgetEdgeFacts();
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
        applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        remoteCommit(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        wgSubnet: 10.10.0.0/24
                        """,
                "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n",
                "wireguard/peers/edge.pub", EDGE_PUB + "\n",
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n",
                "services/alfa/app.yml", """
                        name: alfa
                        node: edge
                        domain: alfa.test.local
                        expose: {container: web, port: 80}
                        """,
                "services/alfa/compose.yml", COMPOSE,
                "caddy/Caddyfile", "# --- ručno ---\nstari.example.org {\n\treverse_proxy 192.168.1.5:80\n}\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        edge = new RecordingExecutor().spaasCaddy(CADDY_ROOT)
                .when(c -> c.equals("ip link show dev wg0"), () -> new ExecResult(0, "", ""))
                .when(c -> c.contains("docker network inspect"),
                        () -> new ExecResult(0, "172.17.0.0/16 \n172.18.0.0/16 fd00:1::/64 \n", ""))
                .when(c -> c.equals("ip -4 route show"), () -> new ExecResult(0,
                        "default via 203.0.113.254 dev eth0\n203.0.113.0/24 dev eth0 proto kernel scope link\n"
                                + "10.10.0.0/24 dev wg0 proto kernel scope link src 10.10.0.1\n"
                                + "192.168.5.0/24 dev wg0 scope link\n"
                                + "192.168.80.0/24 via 192.168.81.1 dev eth0\n"
                                + "10.0.0.0/8 dev eth3 scope link\n", ""))
                .when(c -> c.equals("ip -4 -o addr show"), () -> new ExecResult(0,
                        "1: lo    inet 127.0.0.1/8 scope host lo\n"
                                + "2: eth0    inet 203.0.113.1/24 brd 203.0.113.255 scope global eth0\n"
                                + "3: eth1    inet 192.168.60.2/24 brd 192.168.60.255 scope global eth1\n", ""))
                .seed("/etc/resolv.conf", "# resolv\nnameserver 192.168.50.53\noptions edns0\n"
                        .getBytes(StandardCharsets.UTF_8));
        dns.put("vps.example.org", List.of("198.51.100.20"));
        edge.when(c -> {
            if (!c.contains("getent ahosts")) return false;
            lastGetent = c;
            return true;
        }, () -> {
            String host = lastGetent.substring(lastGetent.lastIndexOf("ahosts ") + 7).replace("'", "").strip();
            List<String> ips = dns.get(host);
            if (ips == null) return new ExecResult(2, "", "");
            StringBuilder sb = new StringBuilder();
            ips.forEach(ip -> sb.append(ip).append("   STREAM ").append(host).append("\n").append(ip)
                    .append("   DGRAM  \n"));
            return new ExecResult(0, sb.toString(), "");
        });
        routes = service();
    }

    /** Odgovori getent ahosts u Caddy kontejneru na edgeu (ime → adrese). */
    final Map<String, List<String>> dns = new java.util.concurrent.ConcurrentHashMap<>();
    volatile String lastGetent;

    private ExternalRouteService service() {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        WireguardService wg = new WireguardService(store, n -> edge, audit);
        return new ExternalRouteService(store, n -> edge, audit, applyState, new CaddyApplier(), new NodeOps(), wg);
    }

    private String remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return g.getRepository().resolve("HEAD").name();
        }
    }

    private String repo(String path) {
        return store.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    private static ExternalRouteService.RouteRequest direct(String domain, String upstream, String head) {
        return new ExternalRouteService.RouteRequest(domain, upstream, false, "direct", null, null, null, false,
                head);
    }

    private static ExternalRouteService.RouteRequest viaWg(String domain, String upstream, String peer,
            String head) {
        return new ExternalRouteService.RouteRequest(domain, upstream, false, "wg", peer, null, null, false, head);
    }

    private static List<String> codes(ValidationException e) {
        return e.violations().stream().map(Violation::code).toList();
    }

    private ExternalRouteService.PeerSaved nasPeer(List<String> subnets) {
        return routes.savePeer("nas", new ExternalRouteService.PeerRequest(NAS_PUB, subnets, null, 25,
                store.head()), "ana");
    }

    // ---- rute ----

    @Test
    void savedRouteIsCommittedRenderedAppliedAndOwnsDomain() {
        String before = store.head();
        ExternalRouteService.Saved s = routes.save("stari-vps",
                direct("vps.test.local", "https://198.51.100.7:8443", before), "ana");
        assertTrue(s.applied(), String.valueOf(s.applyError()));
        String yml = repo(RepoPaths.route("stari-vps"));
        assertTrue(yml.contains("domain: vps.test.local"), yml);
        assertTrue(yml.contains("upstream: https://198.51.100.7:8443"), yml);
        assertTrue(yml.contains("via: direct"), yml);
        String caddyfile = repo(RepoPaths.caddyfile());
        assertTrue(caddyfile.contains("@route_stari-vps host vps.test.local"), caddyfile);
        assertTrue(caddyfile.contains("reverse_proxy https://198.51.100.7:8443"), caddyfile);
        // servis i ručni dio ostaju
        assertTrue(caddyfile.contains("@alfa host alfa.test.local"), caddyfile);
        assertTrue(caddyfile.contains("stari.example.org {"), caddyfile);
        assertEquals("route:stari-vps", applyState.domainOwners().get("vps.test.local"));
        assertEquals("alfa", applyState.domainOwners().get("alfa.test.local"));
        // caddy validate i reload na edgeu
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy validate")), edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        assertEquals(net.slavus.spaas.repo.CommitSource.GUI, store.log(1, null).get(0).source());
    }

    @Test
    void routeDomainCollidesWithServiceRejected() {
        String head = store.head();
        ValidationException svc = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("alfa.test.local", "http://198.51.100.7", head), "ana"));
        assertEquals(List.of("DOMAIN_DUPLICATE"), codes(svc));
        assertTrue(svc.getMessage().contains("alfa"), svc.getMessage());
        // ručni dio Caddyfilea
        ValidationException manual = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("Stari.example.org", "http://198.51.100.7", head), "ana"));
        assertEquals(List.of("DOMAIN_IN_MANUAL"), codes(manual));
        // controller
        ValidationException ctl = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("spaas.test.local", "http://198.51.100.7", head), "ana"));
        assertEquals(List.of("DOMAIN_DUPLICATE"), codes(ctl));
        assertEquals(head, store.head(), "ništa nije commitano");

        // druga ruta
        routes.save("r1", direct("r1.test.local", "http://198.51.100.7", head), "ana");
        ValidationException other = assertThrows(ValidationException.class,
                () -> routes.save("r2", direct("r1.test.local", "http://198.51.100.8", store.head()), "ana"));
        assertEquals(List.of("DOMAIN_DUPLICATE"), codes(other));
        assertTrue(other.getMessage().contains("r1"), other.getMessage());
    }

    private ChangeService changes() {
        Audit quiet = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        return new ChangeService(store, n -> edge, quiet, crypto, age::identity,
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)), new CaddyApplier(),
                applyState);
    }

    @Test
    void serviceDomainCollidingWithRouteRejected() {
        routes.save("r1", direct("beta.test.local", "http://198.51.100.7", store.head()), "ana");
        ChangeService changes = changes();
        ServiceSpec beta = new ServiceSpec("beta", "edge", null, "beta.test.local",
                new ServiceSpec.Expose("web", 80), null, null, null);
        ValidationException e = assertThrows(ValidationException.class, () -> changes.save(new ChangeRequest("beta",
                COMPOSE.getBytes(StandardCharsets.UTF_8), beta, List.of(), "beta", false, store.head(), "ana")));
        assertTrue(codes(e).contains("DOMAIN_DUPLICATE"), e.getMessage());
        assertTrue(e.getMessage().contains("r1"), e.getMessage());
    }

    @Test
    void serviceSaveKeepsRoutesInCaddyfileAndDomainOwners() {
        routes.save("r1", direct("r1.test.local", "http://198.51.100.7", store.head()), "ana");
        ChangeService changes = changes();
        ServiceSpec beta = new ServiceSpec("beta", "edge", null, "beta.test.local",
                new ServiceSpec.Expose("web", 80), null, null, null);
        changes.save(new ChangeRequest("beta", COMPOSE.getBytes(StandardCharsets.UTF_8), beta, List.of(), "beta",
                false, store.head(), "ana"));
        String caddyfile = repo(RepoPaths.caddyfile());
        assertTrue(caddyfile.contains("@route_r1 host r1.test.local"), caddyfile);
        assertTrue(caddyfile.contains("@beta host beta.test.local"), caddyfile);
    }

    @Test
    void directUpstreamRejectsPrivateAndMetadataUnlessAllowed() {
        String head = store.head();
        for (String bad : List.of("http://169.254.169.254", "http://127.0.0.1:8080", "http://[::1]:80",
                "http://[fd00::5]:80", "http://localhost:80", "http://spaas-controller-1:8080",
                "http://10.10.0.7:80", "http://203.0.113.1:8080", "http://spaas.test.local",
                "http://192.168.1.10")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> routes.save("r1", direct("r1.test.local", bad, head), "ana"), bad);
            assertTrue(codes(e).contains("UPSTREAM_FORBIDDEN"), bad + " " + e.getMessage());
        }
        for (String malformed : List.of("ftp://x.example.org", "http://x.example.org/put", "http://u@x.example.org",
                "http://x.example.org:0", "http://x.example.org:70000", "http://x\n.example.org", "x.example.org")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> routes.save("r1", direct("r1.test.local", malformed, head), "ana"), malformed);
            assertTrue(codes(e).contains("UPSTREAM_INVALID"), malformed + " " + e.getMessage());
        }
        // LAN iza edgea uz izričito dopuštenje; metapodaci, loopback i kontroler nikad
        var lan = new ExternalRouteService.RouteRequest("r1.test.local", "http://192.168.1.10:8080", false,
                "direct", null, null, null, true, head);
        assertTrue(routes.save("r1", lan, "ana").applied());
        for (String never : List.of("http://169.254.169.254", "http://127.0.0.1:8080", "http://10.10.0.7:80",
                "http://spaas-controller-1:8080")) {
            var req = new ExternalRouteService.RouteRequest("r2.test.local", never, false, "direct", null, null,
                    null, true, store.head());
            ValidationException e = assertThrows(ValidationException.class, () -> routes.save("r2", req, "ana"),
                    never);
            assertTrue(codes(e).contains("UPSTREAM_FORBIDDEN"), never + " " + e.getMessage());
        }
    }

    @Test
    void tlsSkipVerifyOnlyForHttpsAndHeadersAreSafe() {
        String head = store.head();
        var skipHttp = new ExternalRouteService.RouteRequest("r1.test.local", "http://198.51.100.7", true, "direct",
                null, null, null, false, head);
        assertTrue(codes(assertThrows(ValidationException.class, () -> routes.save("r1", skipHttp, "ana")))
                .contains("TLS_SKIP_VERIFY_HTTP"));
        for (Map<String, String> bad : List.of(Map.of("X-A", "{env.DNS_API_TOKEN}"), Map.of("X-A", "a\"b"),
                Map.of("X A", "b"), Map.of("X-A", "a\nb"), Map.of("Host", "evil.hr"), Map.of("host", "x"),
                Map.of("-X", "1"))) {
            var req = new ExternalRouteService.RouteRequest("r1.test.local", "http://198.51.100.7", false, "direct",
                    null, bad, null, false, head);
            assertTrue(codes(assertThrows(ValidationException.class, () -> routes.save("r1", req, "ana")))
                    .contains("HEADER_INVALID"), bad.toString());
        }
        var ok = new ExternalRouteService.RouteRequest("r1.test.local", "https://vps.example.org:8443", true,
                "direct", null, Map.of("X-Real-Host", "{host}", "X-Env", "prod"), null, false, head);
        assertTrue(routes.save("r1", ok, "ana").applied());
        String caddyfile = repo(RepoPaths.caddyfile());
        assertTrue(caddyfile.contains("\t\treverse_proxy https://198.51.100.20:8443 {\n"
                + "\t\t\theader_up Host vps.example.org:8443\n"
                + "\t\t\theader_up X-Env \"prod\"\n\t\t\theader_up X-Real-Host \"{host}\"\n"
                + "\t\t\ttransport http {\n\t\t\t\ttls_server_name vps.example.org\n"
                + "\t\t\t\ttls_insecure_skip_verify\n\t\t\t}\n\t\t}\n"), caddyfile);
    }

    @Test
    void hostnameUpstreamResolvedInCaddyContainerAndPinned() {
        routes.save("r1", direct("r1.test.local", "http://vps.example.org", store.head()), "ana");
        String getent = edge.commands().stream().filter(c -> c.contains("getent ahosts")).findFirst().orElseThrow();
        assertEquals("docker compose -f /services/caddy/compose.yml exec -T caddy getent ahosts 'vps.example.org'",
                getent);
        assertTrue(repo(RepoPaths.route("r1")).contains("resolved: 198.51.100.20"), repo(RepoPaths.route("r1")));
        assertTrue(repo(RepoPaths.caddyfile()).contains("reverse_proxy http://198.51.100.20:80 {\n"
                + "\t\t\theader_up Host vps.example.org\n"), repo(RepoPaths.caddyfile()));
    }

    @Test
    void hostnameResolvingToForbiddenOrDockerAddressRejected() {
        String head = store.head();
        dns.put("meta.example.org", List.of("198.51.100.30", "169.254.169.254"));
        ValidationException meta = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("r1.test.local", "http://meta.example.org", head), "ana"));
        assertTrue(codes(meta).contains("UPSTREAM_FORBIDDEN") && meta.getMessage().contains("169.254.169.254"),
                meta.getMessage());
        dns.put("lan.example.org", List.of("192.168.1.20"));
        ValidationException lan = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("r1.test.local", "http://lan.example.org", head), "ana"));
        assertTrue(codes(lan).contains("UPSTREAM_FORBIDDEN"), lan.getMessage());
        // uz allowPrivate LAN smije, ali ne Docker mreža edgea (kontejneri, kontroler)
        dns.put("ctl.example.org", List.of("172.18.0.5"));
        var ctl = new ExternalRouteService.RouteRequest("r1.test.local", "http://ctl.example.org:8080", false,
                "direct", null, null, null, true, head);
        ValidationException docker = assertThrows(ValidationException.class, () -> routes.save("r1", ctl, "ana"));
        assertTrue(codes(docker).contains("UPSTREAM_FORBIDDEN") && docker.getMessage().contains("Docker"),
                docker.getMessage());
        ValidationException unknown = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("r1.test.local", "http://nema.example.org", head), "ana"));
        assertTrue(codes(unknown).contains("UPSTREAM_UNRESOLVED"), unknown.getMessage());
        assertEquals(head, store.head());
    }

    @Test
    void wgUpstreamInNeverRangeRejectedEvenIfPeerCoversIt() throws Exception {
        // peer gurnut mimo kontrolera s loopbackom u allowedIps
        remoteCommit(Map.of("wireguard/external/los.yml", """
                name: los
                publicKey: %s
                ip: 10.10.0.40
                allowedIps: [10.10.0.40/32, 127.0.0.0/24]
                allowPublic: true
                """.formatted(NAS_PUB)));
        store.fetchAndFastForward();
        ValidationException e = assertThrows(ValidationException.class,
                () -> routes.save("r1", viaWg("r1.test.local", "http://127.0.0.5:80", "los", store.head()), "ana"));
        assertTrue(codes(e).contains("UPSTREAM_FORBIDDEN"), e.getMessage());
    }

    @Test
    void pushedRoutesRevalidatedWhenRendering() throws Exception {
        // Docker mreže edgea u kešu (čita ih spremanje s allowPrivate)
        routes.save("r0", new ExternalRouteService.RouteRequest("r0.test.local", "http://192.168.1.10", false,
                "direct", null, null, null, true, store.head()), "ana");
        remoteCommit(Map.of(
                "routes/meta.yml", """
                        name: meta
                        domain: meta.test.local
                        upstream: http://meta.example.org
                        via: direct
                        resolved: 169.254.169.254
                        """,
                "routes/nepin.yml", """
                        name: nepin
                        domain: nepin.test.local
                        upstream: http://nepin.example.org
                        via: direct
                        """,
                "routes/kont.yml", """
                        name: kont
                        domain: kont.test.local
                        upstream: http://172.18.0.5:8080
                        via: direct
                        allowPrivate: true
                        """));
        store.fetchAndFastForward();
        var state = net.slavus.spaas.change.ClusterState.load(store);
        Map<String, String> excluded = new java.util.TreeMap<>();
        var rendered = net.slavus.spaas.change.ChangeChecks.renderableRoutes(state, List.of(),
                store.read(RepoPaths.caddyfile()).orElse(null), Map.of(), excluded);
        assertEquals(List.of("r0"), rendered.stream().map(ExternalRoute::name).toList());
        assertEquals(Set.of("route:meta", "route:nepin", "route:kont"), excluded.keySet());
    }

    @Test
    void recheckFlagsChangedResolution() {
        routes.save("r1", direct("r1.test.local", "http://vps.example.org", store.head()), "ana");
        routes.recheckResolutions();
        assertTrue(routes.edgeProblems().all().keySet().stream().noneMatch(k -> k.startsWith("route-dns:")));
        dns.put("vps.example.org", List.of("198.51.100.99"));
        routes.recheckResolutions();
        String msg = routes.edgeProblems().all().get("route-dns:r1");
        assertNotNull(msg, routes.edgeProblems().all().toString());
        assertTrue(msg.contains("198.51.100.99") && msg.contains("198.51.100.20"), msg);
        dns.put("vps.example.org", List.of("169.254.169.254"));
        routes.recheckResolutions();
        assertTrue(routes.edgeProblems().all().get("route-dns:r1").contains("nije dopušten"),
                routes.edgeProblems().all().toString());
    }

    @Test
    void unparsableManualCaddyfileIsReportedNotIgnored() throws Exception {
        remoteCommit(Map.of("caddy/Caddyfile", "# --- ručno ---\n{\n\tdebug\n"));
        store.fetchAndFastForward();
        ValidationException e = assertThrows(ValidationException.class,
                () -> routes.save("r1", direct("r1.test.local", "http://198.51.100.7", store.head()), "ana"));
        assertTrue(codes(e).contains("CADDYFILE_MANUAL_INVALID"), e.getMessage());
    }

    @Test
    void peerOwnEndpointInsideOwnSubnetRejected() {
        ValidationException e = assertThrows(ValidationException.class, () -> routes.savePeer("nas",
                new ExternalRouteService.PeerRequest(NAS_PUB, List.of("192.168.70.0/24"), "192.168.70.9:51820", null,
                        store.head()), "ana"));
        assertTrue(codes(e).contains("PEER_SUBNET_OVERLAP") && e.getMessage().contains("192.168.70.9"),
                e.getMessage());
    }

    @Test
    void dockerNetworksReadAtStartupForPushedRoutes() throws Exception {
        remoteCommit(Map.of("routes/kont.yml", """
                name: kont
                domain: kont.test.local
                upstream: http://172.18.0.5:8080
                via: direct
                allowPrivate: true
                """));
        store.fetchAndFastForward();
        routes.warmUp();
        var state = net.slavus.spaas.change.ClusterState.load(store);
        Map<String, String> excluded = new java.util.TreeMap<>();
        var rendered = net.slavus.spaas.change.ChangeChecks.renderableRoutes(state, List.of(),
                store.read(RepoPaths.caddyfile()).orElse(null), Map.of(), excluded);
        assertTrue(rendered.isEmpty(), rendered.toString());
        assertTrue(excluded.get("route:kont").contains("Docker"), excluded.toString());
    }

    @Test
    void recheckIncludesDockerNetworks() {
        dns.put("lan.example.org", List.of("192.168.1.20"));
        routes.save("r1", new ExternalRouteService.RouteRequest("r1.test.local", "http://lan.example.org", false,
                "direct", null, null, null, true, store.head()), "ana");
        routes.recheckResolutions();
        assertNull(routes.edgeProblems().all().get("route-dns:r1"));
        dns.put("lan.example.org", List.of("172.18.0.9"));
        routes.recheckResolutions();
        String msg = routes.edgeProblems().all().get("route-dns:r1");
        assertNotNull(msg);
        assertTrue(msg.contains("Docker"), msg);
    }

    @Test
    void edgeOwnAddressesAndEmbeddedV4InIpv6Forbidden() {
        // druga adresa edgea (ip -4 addr), i uz allowPrivate
        routes.save("r0", new ExternalRouteService.RouteRequest("r0.test.local", "http://192.168.1.10", false,
                "direct", null, null, null, true, store.head()), "ana");
        var own = new ExternalRouteService.RouteRequest("r1.test.local", "http://192.168.60.2:8080", false,
                "direct", null, null, null, true, store.head());
        ValidationException e = assertThrows(ValidationException.class, () -> routes.save("r1", own, "ana"));
        assertTrue(codes(e).contains("UPSTREAM_FORBIDDEN"), e.getMessage());
        // NAT64 i 6to4 s ugrađenom zabranjenom IPv4 adresom
        for (String bad : List.of("http://[64:ff9b::a9fe:a9fe]", "http://[2002:7f00:1::1]")) {
            ValidationException v = assertThrows(ValidationException.class,
                    () -> routes.save("r2", direct("r2.test.local", bad, store.head()), "ana"), bad);
            assertTrue(codes(v).contains("UPSTREAM_FORBIDDEN"), bad + " " + v.getMessage());
        }
        assertTrue(routes.save("r3", direct("r3.test.local", "http://[64:ff9b::c633:6407]", store.head()), "ana")
                .applied());
    }

    @Test
    void ipv6UpstreamStoredCanonical() {
        routes.save("r1", direct("r1.test.local", "http://[2001:DB8:0:0::5]:8080", store.head()), "ana");
        assertEquals("http://[2001:db8::5]:8080",
                net.slavus.spaas.change.ClusterState.load(store).routes().get("r1").upstream(),
                repo(RepoPaths.route("r1")));
    }

    @Test
    void basicAuthHashedOnEdgeViaStdinAndPasswordNeverStored() {
        edge.when(c -> c.contains("caddy hash-password"), () -> new ExecResult(0, HASH + "\n", ""));
        var req = new ExternalRouteService.RouteRequest("r1.test.local", "http://198.51.100.7", false, "direct",
                null, null, new ExternalRouteService.BasicAuthRequest("ana", "tajna-lozinka-123"), false,
                store.head());
        assertTrue(routes.save("r1", req, "ana").applied());
        String hashCmd = edge.commands().stream().filter(c -> c.contains("caddy hash-password")).findFirst()
                .orElseThrow();
        assertFalse(hashCmd.contains("tajna-lozinka-123"), hashCmd);
        assertFalse(hashCmd.contains("--plaintext") || hashCmd.contains(" -p "), hashCmd);
        assertTrue(edge.stdins().stream().anyMatch(e -> e.getKey().equals(hashCmd)
                && new String(e.getValue(), StandardCharsets.UTF_8).equals("tajna-lozinka-123\n")));
        String yml = repo(RepoPaths.route("r1"));
        assertFalse(yml.contains("tajna-lozinka-123"), yml);
        assertTrue(yml.contains(HASH), yml);
        String caddyfile = repo(RepoPaths.caddyfile());
        assertFalse(caddyfile.contains("tajna-lozinka-123"), caddyfile);
        assertTrue(caddyfile.contains("basic_auth {\n\t\t\tana " + HASH + "\n\t\t}\n"), caddyfile);
        // izmjena bez nove lozinke zadržava hash
        int before = (int) edge.commands().stream().filter(c -> c.contains("caddy hash-password")).count();
        var keep = new ExternalRouteService.RouteRequest("r1.test.local", "http://198.51.100.8", false, "direct",
                null, null, new ExternalRouteService.BasicAuthRequest("ana", null), false, store.head());
        routes.save("r1", keep, "ana");
        assertEquals(before, edge.commands().stream().filter(c -> c.contains("caddy hash-password")).count());
        assertTrue(repo(RepoPaths.route("r1")).contains(HASH));
        // drugi korisnik bez lozinke: greška
        var other = new ExternalRouteService.RouteRequest("r1.test.local", "http://198.51.100.8", false, "direct",
                null, null, new ExternalRouteService.BasicAuthRequest("ivo", null), false, store.head());
        assertTrue(codes(assertThrows(ValidationException.class, () -> routes.save("r1", other, "ana")))
                .contains("BASIC_AUTH_PASSWORD_MISSING"));
    }

    @Test
    void staleHeadIsConflict() {
        String head = store.head();
        routes.save("r1", direct("r1.test.local", "http://198.51.100.7", head), "ana");
        assertThrows(net.slavus.spaas.change.ConflictException.class,
                () -> routes.save("r2", direct("r2.test.local", "http://198.51.100.7", head), "ana"));
    }

    @Test
    void deleteRouteRemovesBlockAndOwner() {
        routes.save("r1", direct("r1.test.local", "http://198.51.100.7", store.head()), "ana");
        ExternalRouteService.Saved d = routes.delete("r1", store.head(), "ana");
        assertTrue(d.applied(), String.valueOf(d.applyError()));
        assertNull(repo(RepoPaths.route("r1")));
        assertFalse(repo(RepoPaths.caddyfile()).contains("r1.test.local"));
        assertNull(applyState.domainOwners().get("r1.test.local"));
        assertEquals("alfa", applyState.domainOwners().get("alfa.test.local"));
    }

    @Test
    void probeRunsFixedCurlOnEdgeAndReturnsOnlyCode() {
        routes.save("r1", direct("r1.test.local", "https://vps.example.org:8443", store.head()), "ana");
        edge.when(c -> c.contains(" curl "), () -> new ExecResult(0, "302", ""));
        ExternalRouteService.Probe p = routes.probe("r1");
        assertEquals(302, p.httpCode());
        assertNull(p.error());
        String curl = edge.commands().stream().filter(c -> c.contains(" curl ")).findFirst().orElseThrow();
        // bez proxyja iz okoline i bez ~/.curlrc (-q prvi), na adresu koju koristi i Caddy
        assertEquals("env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY -u ALL_PROXY -u all_proxy"
                + " curl -q -sk -o /dev/null -w '%{http_code}' --max-time 5 --proto '=http,https' --max-redirs 0"
                + " --resolve 'vps.example.org:8443:198.51.100.20' 'https://vps.example.org:8443'", curl);
    }

    @Test
    void probeRevalidatesRouteBeforeCurl() throws Exception {
        remoteCommit(Map.of("routes/meta.yml", """
                name: meta
                domain: meta.test.local
                upstream: http://169.254.169.254
                via: direct
                """));
        store.fetchAndFastForward();
        ExternalRouteService.Probe p = routes.probe("meta");
        assertEquals("invalid", p.error());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("curl")));
    }

    @Test
    void probeErrorIsOnlyAClass() {
        routes.save("r1", direct("r1.test.local", "http://198.51.100.7", store.head()), "ana");
        edge.when(c -> c.contains(" curl "), () -> new ExecResult(28, "000", "curl: (28) secret details"));
        ExternalRouteService.Probe p = routes.probe("r1");
        assertNull(p.httpCode());
        assertEquals("timeout", p.error());
    }

    // ---- vanjski WireGuard peerovi ----

    @Test
    void peerGetsAddressCommitAndEdgeSync() {
        ExternalRouteService.PeerSaved s = nasPeer(List.of("192.168.7.0/24"));
        assertEquals("10.10.0.2", s.peer().ip());
        assertEquals(List.of("10.10.0.2/32", "192.168.7.0/24"), s.peer().allowedIps());
        assertEquals(EDGE_PUB, s.edgePublicKey());
        assertEquals("203.0.113.1", s.edgeEndpoint());
        assertEquals("10.10.0.1", s.edgeIp());
        String yml = repo(RepoPaths.wgExternal("nas"));
        assertTrue(yml.contains("publicKey: " + NAS_PUB), yml);
        String conf = edge.writes().stream().filter(w -> w.path().equals("/etc/wireguard/wg0.conf"))
                .reduce((a, b) -> b).map(w -> new String(w.content(), StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(conf.contains("PublicKey = " + NAS_PUB + "\nAllowedIPs = 10.10.0.2/32, 192.168.7.0/24"), conf);
        assertFalse(edge.commands().contains("systemctl enable --now wg-quick@wg0"));
        // izmjena zadržava adresu
        assertEquals("10.10.0.2", routes.savePeer("nas", new ExternalRouteService.PeerRequest(NAS_PUB, List.of(),
                null, null, store.head()), "ana").peer().ip());
    }

    @Test
    void peerSubnetOverlapRejected() {
        String head = store.head();
        for (String bad : List.of("10.10.0.0/25", "10.0.0.0/8", "172.18.5.0/24", "192.168.5.0/24",
                "203.0.113.128/25", "0.0.0.0/0", "192.168.7.1/24", "nije-cidr")) {
            ValidationException e = assertThrows(ValidationException.class, () -> routes.savePeer("nas",
                    new ExternalRouteService.PeerRequest(NAS_PUB, List.of(bad), null, null, head), "ana"), bad);
            assertTrue(codes(e).contains("PEER_SUBNET_OVERLAP") || codes(e).contains("PEER_SUBNET_INVALID")
                    || codes(e).contains("PEER_SUBNET_PUBLIC"), bad + " " + e.getMessage());
        }
        assertEquals(head, store.head());
        // docker mreže edgea čitaju se jednom (keš), ne pri svakom spremanju
        assertEquals(1, edge.commands().stream().filter(c -> c.contains("docker network inspect")).count());
        nasPeer(List.of("192.168.7.0/24"));
        ValidationException other = assertThrows(ValidationException.class, () -> routes.savePeer("cam",
                new ExternalRouteService.PeerRequest(CAM_PUB, List.of("192.168.7.128/25"), null, null,
                        store.head()), "ana"));
        assertTrue(codes(other).contains("PEER_SUBNET_OVERLAP"), other.getMessage());
        assertTrue(other.getMessage().contains("nas"), other.getMessage());
        // isti javni ključ kao drugi peer
        ValidationException key = assertThrows(ValidationException.class, () -> routes.savePeer("cam",
                new ExternalRouteService.PeerRequest(NAS_PUB, List.of(), null, null, store.head()), "ana"));
        assertTrue(codes(key).contains("PEER_KEY_DUPLICATE"), key.getMessage());
    }

    private ValidationException peerRejected(String subnet, boolean allowPublic) {
        return assertThrows(ValidationException.class, () -> routes.savePeer("nas",
                new ExternalRouteService.PeerRequest(NAS_PUB, List.of(subnet), null, null, store.head(),
                        allowPublic), "ana"), subnet);
    }

    @Test
    void peerSubnetMustBePrivateAndNotContainInfrastructure() {
        String head = store.head();
        assertTrue(codes(peerRejected("8.8.8.0/24", false)).contains("PEER_SUBNET_PUBLIC"));
        // privatna podmreža najviše /16, javna najviše /24
        assertTrue(codes(peerRejected("10.0.0.0/12", false)).contains("PEER_SUBNET_INVALID"));
        assertTrue(codes(peerRejected("198.51.0.0/16", true)).contains("PEER_SUBNET_INVALID"));
        // nikad: loopback, link-local, multicast, rezervirano (ni uz allowPublic)
        for (String never : List.of("127.0.0.0/24", "169.254.169.0/24", "224.0.0.0/24", "255.255.255.0/24")) {
            assertTrue(codes(peerRejected(never, true)).contains("PEER_SUBNET_FORBIDDEN"), never);
        }
        // adresa edgea, druga adresa edgea, gateway edgea, DNS resolver edgea
        for (String infra : List.of("203.0.113.0/24", "192.168.60.0/24", "192.168.81.0/24", "192.168.50.0/24")) {
            ValidationException e = peerRejected(infra, true);
            assertTrue(codes(e).contains("PEER_SUBNET_OVERLAP"), infra + " " + e.getMessage());
        }
        assertEquals(head, store.head());
        // endpoint drugog peera
        routes.savePeer("cam", new ExternalRouteService.PeerRequest(CAM_PUB, List.of(), "192.168.70.9:51820", null,
                store.head()), "ana");
        ValidationException ep = peerRejected("192.168.70.0/24", false);
        assertTrue(codes(ep).contains("PEER_SUBNET_OVERLAP") && ep.getMessage().contains("cam"), ep.getMessage());
        // javna podmreža izričito dopuštena
        var ok = routes.savePeer("nas", new ExternalRouteService.PeerRequest(NAS_PUB, List.of("198.51.100.0/24"),
                null, null, store.head(), true), "ana");
        assertTrue(ok.peer().allowPublic());
        assertTrue(repo(RepoPaths.wgExternal("nas")).contains("allowPublic: true"));
    }

    @Test
    void edgeRouteOverlappingWgSubnetButNotOnWg0StillCounts() {
        // 10.0.0.0/8 na eth3 sadrži i wgSubnet; izuzimaju se samo rute na wg0 unutar wgSubnet
        ValidationException e = peerRejected("10.20.0.0/16", false);
        assertTrue(codes(e).contains("PEER_SUBNET_OVERLAP") && e.getMessage().contains("10.0.0.0/8"), e.getMessage());
        // ruta na wg0 koja nije vlastita (bez proto spaasa) također
        assertTrue(codes(peerRejected("192.168.5.0/24", false)).contains("PEER_SUBNET_OVERLAP"));
    }

    @Test
    void wgUpstreamMustBeInsidePeerAllowedIps() {
        nasPeer(List.of("192.168.7.0/24"));
        String head = store.head();
        for (String bad : List.of("http://10.10.0.3:80", "http://192.168.8.1:80", "http://nas.example.org:80")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> routes.save("nas-web", viaWg("nas.test.local", bad, "nas", head), "ana"), bad);
            assertTrue(codes(e).contains("UPSTREAM_NOT_IN_PEER"), bad + " " + e.getMessage());
        }
        ValidationException missing = assertThrows(ValidationException.class,
                () -> routes.save("nas-web", viaWg("nas.test.local", "http://10.10.0.2:80", "nema", head), "ana"));
        assertTrue(codes(missing).contains("PEER_NOT_FOUND"), missing.getMessage());

        assertTrue(routes.save("nas-web", viaWg("nas.test.local", "http://192.168.7.20:5000", "nas", head), "ana")
                .applied());
        assertTrue(routes.save("nas-ui", viaWg("ui.nas.example.org", "http://10.10.0.2:80", "nas", store.head()),
                "ana").applied());
        String caddyfile = repo(RepoPaths.caddyfile());
        assertTrue(caddyfile.contains("reverse_proxy http://192.168.7.20:5000"), caddyfile);
        assertTrue(caddyfile.contains("ui.nas.example.org {\n\ttls internal\n\treverse_proxy http://10.10.0.2:80\n}"),
                caddyfile);
    }

    @Test
    void peerInUseCannotBeDeleted() {
        nasPeer(List.of());
        routes.save("nas-web", viaWg("nas.test.local", "http://10.10.0.2:80", "nas", store.head()), "ana");
        ValidationException e = assertThrows(ValidationException.class,
                () -> routes.deletePeer("nas", store.head(), "ana"));
        assertTrue(codes(e).contains("PEER_IN_USE"), e.getMessage());
        routes.delete("nas-web", store.head(), "ana");
        routes.deletePeer("nas", store.head(), "ana");
        assertNull(repo(RepoPaths.wgExternal("nas")));
        String conf = edge.writes().stream().filter(w -> w.path().equals("/etc/wireguard/wg0.conf"))
                .reduce((a, b) -> b).map(w -> new String(w.content(), StandardCharsets.UTF_8)).orElseThrow();
        assertFalse(conf.contains(NAS_PUB), conf);
    }

    // ---- L4 rute (Task 11b) ----

    /** Compose spaas Caddyja s imageom koji ima L4 modul (prazan L4 blok). */
    private void currentCaddy() {
        edge.seed(CADDY_ROOT + "/compose.yml", net.slavus.spaas.caddy.CaddyCompose.withL4Ports(
                "name: caddy\nservices:\n  caddy:\n    image: " + net.slavus.spaas.SpaasImages.caddy()
                        + "\n    ports:\n      - \"80:80\"\n      - \"443:443\"\n    networks:\n      - edge\n",
                List.of()).getBytes(StandardCharsets.UTF_8));
        // Caddy radi s prethodnim Caddyfileom (rekreacija ga treba za vraćanje)
        edge.seed(CADDY_ROOT + "/conf/Caddyfile", "{\n}\n".getBytes(StandardCharsets.UTF_8));
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Edge iz čarobnjaka (vatrozid deny) sa skriptom u repou i jednim portom iz revizije u firewallAllow. */
    private void spaasEdgeWithDenyFirewall() throws Exception {
        remoteCommit(Map.of("nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n"
                        + "origin: spaas\nos: {id: debian, version: \"12\", family: debian}\n"
                        + "firewallAllow: [8080/tcp]\n",
                "bootstrap/edge.sh", "#!/usr/bin/env bash\n# stara skripta\n"));
        store.fetchAndFastForward();
    }

    private static ExternalRouteService.RouteRequest l4(String kind, int listen, String upstream, String tls,
            String sni, String head) {
        return new ExternalRouteService.RouteRequest(null, upstream, false, "direct", null, null, null, true, head,
                kind, listen, tls, sni);
    }

    /** Putanje promijenjene zadnjim commitom radne kopije. */
    private Set<String> headPaths() throws Exception {
        try (Git g = Git.open(tmp.resolve("work").toFile())) {
            var repo = g.getRepository();
            var head = repo.parseCommit(repo.resolve("HEAD"));
            var reader = repo.newObjectReader();
            var a = new org.eclipse.jgit.treewalk.CanonicalTreeParser(null, reader,
                    repo.parseCommit(head.getParent(0)).getTree());
            var b = new org.eclipse.jgit.treewalk.CanonicalTreeParser(null, reader, head.getTree());
            Set<String> out = new java.util.TreeSet<>();
            g.diff().setOldTree(a).setNewTree(b).call().forEach(d -> out.add(
                    d.getChangeType() == org.eclipse.jgit.diff.DiffEntry.ChangeType.DELETE ? d.getOldPath()
                            : d.getNewPath()));
            return out;
        }
    }

    private String edgeFile(String path) {
        return edge.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    @Test
    void l4PortPublishedOnCaddyAndAllowedInEdgeFirewall() throws Exception {
        spaasEdgeWithDenyFirewall();
        currentCaddy();
        var saved = routes.save("ldaps", l4("tcp", 636, "192.168.1.10:389", "terminate", "ldap.test.local",
                store.head()), "ana");

        assertTrue(saved.applied(), saved.applyError());
        // jedan commit: ruta, Caddyfile, firewallAllow i skripta edgea
        assertEquals(Set.of("routes/ldaps.yml", "caddy/Caddyfile", "nodes/edge.yml", "bootstrap/edge.sh"),
                headPaths());
        assertTrue(repo("routes/ldaps.yml").contains("kind: tcp"), repo("routes/ldaps.yml"));
        String caddyfile = repo(RepoPaths.caddyfile());
        assertTrue(caddyfile.contains("\t\ttcp/:636 {\n\t\t\t@l4_r_ldaps tls sni ldap.test.local\n"), caddyfile);
        assertTrue(caddyfile.contains("\t\t\t\ttls\n\t\t\t\tproxy tcp/192.168.1.10:389\n"), caddyfile);
        String node = repo("nodes/edge.yml");
        // L4 port je u l4Allow (vlasništvo kontrolera); firewallAllow iz revizije se ne dira
        assertTrue(node.contains("firewallAllow: [8080/tcp]") || node.contains("firewallAllow:\n- 8080/tcp\n"), node);
        assertTrue(node.contains("l4Allow:\n- 636/tcp"), node);
        assertFalse(applyState.edgeFirewallPending(), "vatrozid primijenjen nakon Caddyja");
        String script = repo("bootstrap/edge.sh");
        assertTrue(script.contains("636"), "skripta edgea dopušta 636/tcp");
        // edge: compose objavljuje port, Caddy rekreiran i zdrav, pa vatrozid iz nove skripte
        assertEquals(List.of("636:636/tcp"), net.slavus.spaas.caddy.CaddyCompose.l4Ports(
                edgeFile(CADDY_ROOT + "/compose.yml")));
        List<String> cmds = edge.commands();
        int up = cmds.indexOf("docker compose -f /services/caddy/compose.yml up -d --pull never --wait"
                + " --wait-timeout 60 caddy");
        int fw = cmds.indexOf("bash /etc/spaas/bootstrap.sh --step firewall");
        assertTrue(up >= 0 && fw > up, cmds.toString());
        assertEquals(script, edgeFile("/etc/spaas/bootstrap.sh"));
        assertTrue(saved.warnings().stream().anyMatch(w -> w.contains("rekreira")), saved.warnings().toString());

        // brisanje vraća firewallAllow i compose; ručni port iz revizije ostaje
        var deleted = routes.delete("ldaps", store.head(), "ana");
        assertTrue(deleted.applied(), deleted.applyError());
        assertTrue(repo("nodes/edge.yml").contains("8080/tcp"), repo("nodes/edge.yml"));
        assertFalse(repo("nodes/edge.yml").contains("636"), repo("nodes/edge.yml"));
        assertFalse(repo("nodes/edge.yml").contains("l4Allow"), repo("nodes/edge.yml"));
        assertEquals(List.of(), net.slavus.spaas.caddy.CaddyCompose.l4Ports(edgeFile(CADDY_ROOT + "/compose.yml")));
    }

    @Test
    void l4PortUsedOnEdgeByHostDaemonRejectedBeforeCommit() {
        currentCaddy();
        edge.when(c -> c.equals(net.slavus.spaas.adopt.FirewallAudit.LISTENERS), () -> new ExecResult(0,
                "tcp LISTEN 0 4096 0.0.0.0:5432 0.0.0.0:* users:((\"postgres\",pid=10,fd=3))\n", ""));
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class, () -> routes.save("baza",
                l4("tcp", 5432, "192.168.1.20:5432", null, null, head), "ana"));
        assertTrue(codes(e).contains("L4_PORT_IN_USE"), e.getMessage());
        assertEquals(head, store.head(), "ništa nije commitano");
    }

    @Test
    void bindFailureDropsOnlyThatListenerSoLaterHttpChangesApply() {
        currentCaddy();
        int[] ups = {0};
        edge.when(c -> c.contains(" up -d"), () -> ++ups[0] == 1 ? new ExecResult(1, "",
                "Error response from daemon: Bind for 0.0.0.0:1883 failed: port is already allocated")
                : new ExecResult(0, "", ""));
        var first = routes.save("mqtt", l4("tcp", 1883, "192.168.1.20:1883", null, null, store.head()), "ana");
        assertFalse(first.applied());
        assertTrue(net.slavus.spaas.caddy.EdgeCaddyState.attention().containsKey("l4-unbindable:1883/tcp"),
                net.slavus.spaas.caddy.EdgeCaddyState.attention().toString());

        // HTTP ruta poslije: Caddyfile bez nedostupnog L4 slušatelja, samo reload (bez nove rekreacije)
        var http = routes.save("web", direct("web.test.local", "http://198.51.100.9", store.head()), "ana");
        assertTrue(http.applied(), http.applyError());
        assertFalse(repo(RepoPaths.caddyfile()).contains("tcp/:1883"), repo(RepoPaths.caddyfile()));
        assertEquals(2, ups[0], "samo prvi pokušaj i vraćanje: " + edge.commands());

        // ponovno spremanje L4 rute pokušava port opet
        routes.save("mqtt", l4("tcp", 1883, "192.168.1.20:1883", null, null, store.head()), "ana");
        assertTrue(repo(RepoPaths.caddyfile()).contains("tcp/:1883"), repo(RepoPaths.caddyfile()));
        assertEquals(3, ups[0]);
    }

    @Test
    void l4OnDeferredEdgeFirewallOnlyNoted() {
        currentCaddy();
        var saved = routes.save("mqtt", l4("tcp", 1883, "192.168.1.20:1883", null, null, store.head()), "ana");

        assertTrue(saved.applied(), saved.applyError());
        assertFalse(repo("nodes/edge.yml").contains("1883"), repo("nodes/edge.yml"));
        assertTrue(saved.warnings().stream().anyMatch(w -> w.contains("odgođen")), saved.warnings().toString());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--step firewall")), edge.commands().toString());
    }

    @Test
    void l4UpstreamUsesSameSsrfRulesAndReservedPortsRejected() {
        currentCaddy();
        String head = store.head();
        for (String up : List.of("127.0.0.1:389", "169.254.169.254:80", "spaas-controller-1:8080", "10.10.0.5:22",
                "203.0.113.1:2222", "198.51.100.7:2019", "198.51.100.7:8080", "localhost:389")) {
            ValidationException e = assertThrows(ValidationException.class, () -> routes.save("bad",
                    new ExternalRouteService.RouteRequest(null, up, false, "direct", null, null, null, false, head,
                            "tcp", 7000, "none", null), "ana"), up);
            assertTrue(codes(e).contains("UPSTREAM_FORBIDDEN"), up + ": " + e.getMessage());
        }
        // privatna adresa samo uz allowPrivate, i nikad u Docker mreži edgea
        ValidationException docker = assertThrows(ValidationException.class, () -> routes.save("bad",
                l4("tcp", 7000, "172.18.0.5:5432", "none", null, head), "ana"));
        assertTrue(codes(docker).contains("UPSTREAM_FORBIDDEN"), docker.getMessage());
        for (int port : List.of(22, 80, 443, 2019, 51820)) {
            ValidationException e = assertThrows(ValidationException.class, () -> routes.save("bad",
                    l4("tcp", port, "192.168.1.20:1883", "none", null, head), "ana"));
            assertTrue(codes(e).contains("L4_PORT_RESERVED"), port + ": " + e.getMessage());
        }
        ValidationException udp = assertThrows(ValidationException.class, () -> routes.save("bad",
                l4("udp", 5353, "192.168.1.20:53", "passthrough", "a.test.local", head), "ana"));
        assertTrue(codes(udp).contains("L4_TLS_UDP"), udp.getMessage());
        assertEquals(head, store.head(), "ništa nije commitano");
    }

    @Test
    void l4PortClashRejectedButPassthroughSharesBySni() {
        currentCaddy();
        routes.save("prvi", l4("tcp", 8443, "192.168.1.5:443", "passthrough", "a.example.org", store.head()), "ana");
        var second = routes.save("drugi", l4("tcp", 8443, "192.168.1.6:443", "passthrough", "b.example.org",
                store.head()), "ana");
        assertTrue(second.applied(), second.applyError());
        // isti port bez SNI-ja (i abecedno raniji vlasnik) ne istiskuje postojeće rute
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class, () -> routes.save("aaa",
                l4("tcp", 8443, "192.168.1.7:443", "none", null, head), "ana"));
        assertTrue(codes(e).contains("L4_PORT_TAKEN"), e.getMessage());
        ValidationException sameSni = assertThrows(ValidationException.class, () -> routes.save("aab",
                l4("tcp", 8443, "192.168.1.7:443", "passthrough", "b.example.org", head), "ana"));
        assertTrue(codes(sameSni).contains("L4_PORT_TAKEN"), sameSni.getMessage());
        // druga ruta na istom skupu portova: samo reload, bez rekreacije
        long ups = edge.commands().stream().filter(c -> c.contains(" up -d")).count();
        assertEquals(1, ups, edge.commands().toString());
    }

    @Test
    void l4RouteOnOldCaddyImageIsCommittedButNotAppliedWithUpgradeHint() {
        var saved = routes.save("mqtt", l4("tcp", 1883, "192.168.1.20:1883", null, null, store.head()), "ana");
        assertFalse(saved.applied());
        assertTrue(saved.applyError().startsWith(CaddyApplier.IMAGE_OUTDATED), saved.applyError());
        assertTrue(repo("caddy/Caddyfile").contains("tcp/:1883"), "L4 ostaje u gitu za nadogradnju");
        // HTTP dio Caddyfilea je primijenjen bez layer4 (stari image ga ne zna), bez rekreacije Caddyja
        String live = new String(edge.read(CADDY_ROOT + "/conf/Caddyfile.new").orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(live.contains("layer4"), live);
        assertTrue(live.contains("stari.example.org"), live);
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains(" up -d")), edge.commands().toString());
        assertFalse(applyState.caddyPending(), "ponavljanje ne pomaže dok se Caddy ne nadogradi");

        // edge je sada poznat kao stari: nova L4 ruta se odbija prije commita
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class, () -> routes.save("dns",
                l4("udp", 5353, "192.168.1.20:53", null, null, head), "ana"));
        assertTrue(codes(e).contains("L4_IMAGE_OUTDATED"), e.getMessage());
        assertEquals(head, store.head());
        // HTTP ruta i dalje prolazi i primjenjuje se
        var http = routes.save("nas", direct("nas.test.local", "http://198.51.100.7", store.head()), "ana");
        assertTrue(http.applied(), http.applyError());
    }

    @Test
    void httpRouteDeleteRefusedWhileOtherL4TerminateNeedsItsCertificate() {
        currentCaddy();
        var nas = routes.save("nas", direct("nas.example.org", "http://198.51.100.7", store.head()), "ana");
        assertTrue(nas.applied(), nas.applyError());
        var ldaps = routes.save("ldaps", l4("tcp", 636, "192.168.1.20:389", "terminate", "nas.example.org",
                store.head()), "ana");
        assertTrue(ldaps.applied(), ldaps.applyError());
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> routes.delete("nas", head, "ana"));
        assertEquals(List.of(net.slavus.spaas.caddy.L4ListenerGuard.CODE), codes(e));
        assertTrue(e.getMessage().contains("636/tcp L4 rute ldaps") && e.getMessage().contains("certifikat"),
                e.getMessage());
        assertEquals(head, store.head());
        // i promjena domene rute bi maknula certifikat
        ValidationException moved = assertThrows(ValidationException.class, () -> routes.save("nas",
                direct("nas2.example.org", "http://198.51.100.7", head), "ana"));
        assertEquals(List.of(net.slavus.spaas.caddy.L4ListenerGuard.CODE), codes(moved));

        // vlasnik L4 slušatelja ga smije obrisati, a onda i HTTP rutu
        assertNotNull(routes.delete("ldaps", head, "ana").commit());
        assertNotNull(routes.delete("nas", store.head(), "ana").commit());
    }

    @Test
    void refusedL4SaveKeepsUnbindablePortMarked() {
        currentCaddy();
        net.slavus.spaas.caddy.EdgeCaddyState.markUnbindable(Set.of("1883/tcp"), "port is already allocated");
        String head = store.head();
        // terminate bez certifikata se odbija tek pri iscrtavanju (nakon ponovnog pokušaja porta)
        ValidationException e = assertThrows(ValidationException.class, () -> routes.save("mqtt",
                l4("tcp", 1883, "192.168.1.20:8883", "terminate", "nema.example.org", head), "ana"));
        assertTrue(e.getMessage().contains("certifikat"), e.getMessage());
        assertEquals(head, store.head());
        assertTrue(net.slavus.spaas.caddy.EdgeCaddyState.unbindable().containsKey("1883/tcp"),
                "odbijeno spremanje ne briše oznaku nedostupnog porta");
        // ispravno spremanje pokušava port ponovno
        var ok = routes.save("mqtt", l4("tcp", 1883, "192.168.1.20:1883", null, null, head), "ana");
        assertTrue(ok.applied(), ok.applyError());
        assertFalse(net.slavus.spaas.caddy.EdgeCaddyState.unbindable().containsKey("1883/tcp"));
    }

    @Test
    void l4ProbeOpensTcpFromEdge() {
        currentCaddy();
        routes.save("mqtt", l4("tcp", 1883, "192.168.1.20:1883", null, null, store.head()), "ana");
        edge.when("/dev/tcp/192.168.1.20/1883", new ExecResult(0, "", ""));
        assertEquals(new ExternalRouteService.Probe(null, null, true), routes.probe("mqtt"));
        routes.save("dns", l4("udp", 5353, "192.168.1.20:53", null, null, store.head()), "ana");
        assertEquals("udp", routes.probe("dns").error());
    }

    @Test
    void invalidPublicKeyAndEndpointRejected() {
        String head = store.head();
        ValidationException key = assertThrows(ValidationException.class, () -> routes.savePeer("nas",
                new ExternalRouteService.PeerRequest("nije-kljuc", List.of(), null, null, head), "ana"));
        assertTrue(codes(key).contains("PEER_KEY_INVALID"));
        ValidationException ep = assertThrows(ValidationException.class, () -> routes.savePeer("nas",
                new ExternalRouteService.PeerRequest(NAS_PUB, List.of(), "x.example.org:51820\nEndpoint", null,
                        head), "ana"));
        assertTrue(codes(ep).contains("PEER_ENDPOINT_INVALID"));
        assertEquals(Set.of(), Set.copyOf(store.list("wireguard/external")));
    }
}
