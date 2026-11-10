package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.ClusterConfig.TlsMode;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import org.junit.jupiter.api.Test;

class L4PortsTest {

    private static final ClusterConfig C = new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", "cloudflare",
            TlsMode.DNS, Network.WIREGUARD, "edge", null, true, null, null, 0);

    private static NodeConfig node(String name, int sshPort, String wgIp) {
        return new NodeConfig(name, "1.2.3.4", sshPort, "root", "SHA256:x", wgIp, Map.of(), List.of(),
                NodeConfig.Mode.SSH, "/srv/spaas");
    }

    private final Map<String, NodeConfig> nodes = Map.of("edge", node("edge", 2222, "10.10.0.1"),
            "n2", node("n2", 22, "10.10.0.2"));

    private static ServiceSpec svc(String name, String node, ServiceSpec.L4... l4) {
        return new ServiceSpec(name, node, Map.of(), null, null, null, null, List.of()).withL4(List.of(l4));
    }

    private static ExternalRoute tcp(String name, int listen, String upstream, String tls, String sni) {
        return ExternalRoute.l4(name, "tcp", listen, upstream, tls, sni, ExternalRoute.Via.DIRECT, null, true);
    }

    private static List<String> codes(List<Violation> v) {
        return v.stream().map(Violation::code).toList();
    }

    @Test
    void reservedPortsRejected() {
        for (int p : List.of(22, 80, 443, 2019, 51820, 0, 65536)) {
            assertTrue(codes(L4Ports.entryViolations(p, "tcp", "none", null, null)).contains("L4_PORT_RESERVED")
                    || codes(L4Ports.entryViolations(p, "tcp", "none", null, null)).contains("L4_PORT_INVALID"),
                    "port " + p);
        }
        // sshd port edgea (2222) je rezerviran, na drugom nodeu nije bitan
        assertEquals(List.of("L4_PORT_RESERVED"), codes(L4Ports.edgeViolations(2222, nodes.get("edge"))));
        assertTrue(L4Ports.edgeViolations(636, nodes.get("edge")).isEmpty());
        // ruta s rezerviranim portom ne ulazi u Caddy
        Map<String, String> excluded = new HashMap<>();
        var out = L4Ports.listeners(C, List.of(), List.of(tcp("ssh", 2222, "192.168.1.5:22", "none", null)),
                nodes, excluded);
        assertTrue(out.isEmpty());
        assertTrue(excluded.get("route:ssh").contains("2222"), excluded.toString());
        assertTrue(L4Ports.entryViolations(636, "tcp", "terminate", "ldap.apps.example.hr", null).isEmpty());
    }

    @Test
    void udpOnlyPlainAndTlsModesChecked() {
        assertEquals(List.of("L4_TLS_UDP"), codes(L4Ports.entryViolations(53, "udp", "terminate", "a.apps.example.hr",
                null)));
        assertEquals(List.of("L4_SNI_REQUIRED"), codes(L4Ports.entryViolations(636, "tcp", "terminate", null, null)));
        assertEquals(List.of("L4_PROTOCOL_INVALID"), codes(L4Ports.entryViolations(53, "sctp", "none", null, null)));
        assertEquals(List.of("L4_TLS_INVALID"), codes(L4Ports.entryViolations(53, "tcp", "maybe", null, null)));
        assertEquals(List.of("L4_SNI_INVALID"), codes(L4Ports.entryViolations(636, "tcp", "passthrough",
                "a b\n}", null)));
    }

    @Test
    void passthroughSharesPortBySni() {
        Map<String, String> excluded = new HashMap<>();
        var out = L4Ports.listeners(C, List.of(), List.of(
                tcp("aa", 8443, "192.168.1.5:443", "passthrough", "a.example.org"),
                tcp("bb", 8443, "192.168.1.6:443", "passthrough", "b.example.org"),
                tcp("cc", 8443, "192.168.1.7:443", "passthrough", "a.example.org"),
                tcp("dd", 8443, "192.168.1.8:443", "none", null)), nodes, excluded);
        assertEquals(List.of("route:aa", "route:bb"), out.stream().map(L4Ports.Listener::owner).toList());
        assertTrue(excluded.get("route:cc").contains("a.example.org"), excluded.toString());
        assertTrue(excluded.get("route:dd").contains("8443/tcp"), excluded.toString());
        // isti port drugim protokolom nije sudar
        assertTrue(L4Ports.clash(out.get(0), new L4Ports.Listener("route:u", 8443, "udp", "none", null,
                "udp/192.168.1.9:8443")) == null);
    }

    @Test
    void terminateNeedsCertificateCaddyHolds() {
        Map<String, String> excluded = new HashMap<>();
        var out = L4Ports.listeners(C, List.of(), List.of(
                tcp("ldaps", 636, "192.168.1.5:389", "terminate", "ldap.apps.example.hr"),
                tcp("tudji", 637, "192.168.1.5:389", "terminate", "ldap.example.org")), nodes, excluded);
        assertEquals(List.of("route:ldaps"), out.stream().map(L4Ports.Listener::owner).toList());
        assertTrue(excluded.get("route:tudji").contains("certifikat"), excluded.toString());
        // domena koju ima HTTP ruta servisa: certifikat postoji
        var web = new ServiceSpec("web", "edge", Map.of(), "ldap.example.org", new ServiceSpec.Expose("web", 80), null,
                null, List.of());
        assertTrue(L4Ports.certificateProblem("ldap.example.org", C, List.of(web), List.of()) == null);
    }

    @Test
    void serviceListenerUpstreamsOnEdgeAndRemoteNode() {
        Map<String, String> excluded = new HashMap<>();
        var out = L4Ports.listeners(C, List.of(
                svc("ldap", "edge", new ServiceSpec.L4(636, "tcp", "slapd", 389, "terminate", "ldap.apps.example.hr",
                        null)),
                svc("git", "n2", new ServiceSpec.L4(2223, "tcp", "gitea", 22, "none", null, 20001)),
                svc("bez", "n2", new ServiceSpec.L4(2224, "tcp", "gitea", 22, "none", null, null))),
                List.of(), nodes, excluded);
        assertEquals(List.of("tcp/ldap-slapd-1:389", "tcp/10.10.0.2:20001"),
                out.stream().map(L4Ports.Listener::target).toList());
        assertTrue(excluded.get("bez").contains("hostPort"), excluded.toString());
        assertEquals(List.of("636:636/tcp", "2223:2223/tcp"), L4Ports.publishes(out));
        assertEquals(List.of("636/tcp", "2223/tcp"), List.copyOf(L4Ports.keys(out)));
    }

    @Test
    void manualSitePortsAndUnbindablePortsAreBlocked() {
        EdgeCaddyState.reset();
        byte[] existing = ("# generirano\n" + CaddyfileRenderer.MARKER + "\n:8080 {\n\trespond ok\n}\n"
                + "stari.example.org:8443, http://a.example.org:81 {\n\treverse_proxy 192.168.1.5\n}\n"
                + "(snip) {\n\theader X 1\n}\n# :9999 {\nb.example.org {\n}\n").getBytes(StandardCharsets.UTF_8);
        assertEquals(java.util.Set.of(81, 8080, 8443), CaddyfileRenderer.manualPorts(existing));
        EdgeCaddyState.markUnbindable(java.util.Set.of("1883/tcp"), "port is already allocated");
        try {
            Map<String, String> excluded = new HashMap<>();
            var out = L4Ports.listeners(C, List.of(), List.of(tcp("web", 8080, "192.168.1.5:80", "none", null),
                    tcp("mqtt", 1883, "192.168.1.6:1883", "none", null),
                    tcp("ok", 5432, "192.168.1.7:5432", "none", null)), nodes, excluded, L4Ports.blocked(existing));
            assertEquals(List.of("route:ok"), out.stream().map(L4Ports.Listener::owner).toList());
            assertTrue(excluded.get("route:web").contains("ručni dio"), excluded.toString());
            assertTrue(excluded.get("route:mqtt").contains("nije mogao objaviti"), excluded.toString());
            // renderer: blokirani port nije u layer4 bloku
            String rendered = new String(CaddyfileRenderer.render(C, List.of(),
                    List.of(tcp("mqtt", 1883, "192.168.1.6:1883", "none", null)), nodes, existing),
                    StandardCharsets.UTF_8);
            assertFalse(rendered.contains("tcp/:1883"), rendered);
        } finally {
            EdgeCaddyState.reset();
        }
    }

    @Test
    void certificateOnlyFromOwnersThatGetAnHttpSite() {
        var unrouted = new ServiceSpec("web", "edge", Map.of(), "ldap.example.org", null, null, null, List.of());
        assertNotNull(L4Ports.certificateProblem("ldap.example.org", C, List.of(unrouted), List.of()));
        var broken = new ExternalRoute("bad", "ldap.example.org", "nije-url", false, ExternalRoute.Via.DIRECT, null,
                null, null, false);
        assertNotNull(L4Ports.certificateProblem("ldap.example.org", C, List.of(), List.of(broken)));
    }

    @Test
    void firewallAllowKeepsAuditedPortsAndSwapsL4Ports() {
        List<String> current = List.of("8080/tcp", "636/tcp", "20000-30000/udp");
        assertEquals(List.of("8080/tcp", "20000-30000/udp", "2223/tcp"),
                L4Ports.firewallAllow(current, java.util.Set.of("636/tcp"), java.util.Set.of("2223/tcp")));
        assertNull(L4Ports.firewallAllow(List.of("636/tcp"), java.util.Set.of("636/tcp"), java.util.Set.of()));
        assertEquals(List.of("636/tcp"), L4Ports.firewallAllow(null, java.util.Set.of(), java.util.Set.of("636/tcp")));
    }
}
