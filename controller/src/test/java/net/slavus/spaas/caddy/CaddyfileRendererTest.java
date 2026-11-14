package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.ClusterConfig.TlsMode;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import org.junit.jupiter.api.Test;

class CaddyfileRendererTest {

    private static final String MARKER = "# --- ručno ---";

    private static ClusterConfig cluster(TlsMode tls, Network net) {
        return new ClusterConfig(
                "c1", "apps.example.hr", "ops@example.hr", "cloudflare", tls, net,
                "n1", null, false, null, null, 0);
    }

    private static NodeConfig node(String name, String wgIp) {
        return new NodeConfig(name, "1.2.3.4", 22, "root", "SHA256:x", wgIp, Map.of(), List.of(),
                NodeConfig.Mode.SSH, null);
    }

    private static ServiceSpec svc(String name, String node, String domain, Integer hostPort) {
        return new ServiceSpec(name, node, Map.of(), domain,
                domain == null ? null : new ServiceSpec.Expose("web", 3000),
                hostPort, null, List.of());
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private final Map<String, NodeConfig> nodes =
            Map.of("n1", node("n1", "10.10.0.1"), "n2", node("n2", "10.10.0.2"));

    /**
     * cluster.yml gurnut mimo kontrolera (ACME e-mail, bazna domena, DNS provider) ne smije ubaciti Caddy direktive:
     * iscrtavanje odbija, umjesto da tiho napiše npr. drugi admin endpoint.
     */
    @Test
    void injectedClusterValuesRefused() {
        for (String[] bad : new String[][] {
                {"apps.example.hr", "ops@example.hr\n\tadmin 0.0.0.0:2019", "cloudflare"},
                {"apps.example.hr {\n}\nevil.hr", "ops@example.hr", "cloudflare"},
                {"*.apps.example.hr", "ops@example.hr", "cloudflare"},
                {"apps.example.hr", "ops@example.hr", "cloudflare {env.X}\n}\n"}}) {
            ClusterConfig c = new ClusterConfig("c1", bad[0], bad[1], bad[2], TlsMode.DNS, Network.WIREGUARD, "n1",
                    null, false, null, null, 0);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> CaddyfileRenderer.render(c, List.of(), nodes, null), String.join("|", bad));
            assertTrue(e.getMessage().contains("cluster.yml"), e.getMessage());
        }
        // ispravne vrijednosti (i bez DNS providera) se iscrtavaju
        assertFalse(CaddyfileRenderer.clusterViolations(cluster(TlsMode.DNS, Network.WIREGUARD)).iterator().hasNext());
    }

    @Test
    void skipsUnmanagedServices() {
        var adopted = new ServiceSpec("stari", "n1", Map.of(), "stari.apps.example.hr",
                new ServiceSpec.Expose("web", 3000), null, null, List.of(),
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/apps/stari", "stari",
                        List.of("compose.yml"), List.of()));
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL, Network.WIREGUARD),
                List.of(adopted, svc("dobar", "n1", "dobar.apps.example.hr", null)), nodes, null));
        assertTrue(out.contains("@dobar host dobar.apps.example.hr"), out);
        assertFalse(out.contains("stari"), out);
    }

    @Test
    void rendersServiceInConversion() {
        var converting = new ServiceSpec("novi", "n1", Map.of(), "novi.apps.example.hr",
                new ServiceSpec.Expose("web", 3000), null, null, List.of(),
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/apps/novi", "novi-old",
                        List.of("compose.yml"), List.of("8080:3000")));
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL, Network.WIREGUARD),
                List.of(converting), nodes, null));
        assertTrue(out.contains("@novi host novi.apps.example.hr"), out);
        assertTrue(out.contains("reverse_proxy novi-web-1:3000"), out);
    }

    @Test
    void unrenderableServicesAreSkippedNotFatal() {
        var noExpose = new ServiceSpec("bez", "n1", Map.of(), "bez.apps.example.hr", null, null, null, List.of());
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.INTERNAL, Network.WIREGUARD),
                List.of(svc("zlo", "n1", "x.apps.example.hr\n}\nevil.apps.example.hr {", null),
                        svc("razmak", "n1", "a b.apps.example.hr", null),
                        svc("nepoznat", "nema", "n.apps.example.hr", null),
                        noExpose,
                        svc("dobar", "n1", "dobar.apps.example.hr", null)),
                nodes, null));
        assertTrue(out.contains("@dobar host dobar.apps.example.hr"), out);
        assertFalse(out.contains("evil"), out);
        assertFalse(out.contains("razmak"), out);
        assertFalse(out.contains("nepoznat"), out);
        assertFalse(out.contains("@bez"), out);
    }

    @Test
    void rendersServicesSortedWithUpstreams() {
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.DNS, Network.WIREGUARD),
                List.of(svc("zeta", "n1", "z.apps.example.hr", 18001),
                        svc("interni", "n1", null, 18002),
                        svc("gitea", "n1", "git.apps.example.hr", 18000)),
                nodes, null));
        assertTrue(out.contains("@gitea host git.apps.example.hr"), out);
        assertTrue(out.contains("reverse_proxy gitea-web-1:3000"), out);
        assertFalse(out.contains("interni"), out);
        assertTrue(out.indexOf("@gitea") < out.indexOf("@zeta"));
        assertTrue(out.contains("@spaas host spaas.apps.example.hr"), out);
        // adresa klijenta i tajna proxyja (iz datoteke u kontejneru Caddyja, ne iz gita) za kontroler
        assertTrue(out.contains("\t\treverse_proxy spaas-controller-1:8080 {\n"
                + "\t\t\theader_up X-Spaas-Client-IP {remote_host}\n"
                + "\t\t\theader_up X-Spaas-Proxy {file./data/spaas-proxy.secret}\n"
                + "\t\t}\n"), out);
        assertTrue(out.contains("email ops@example.hr"), out);
        assertTrue(out.contains("dns cloudflare {env.DNS_API_TOKEN}"), out);
        assertTrue(out.endsWith(MARKER + "\n"), out);
    }

    /** {@code dns} blok wildcard stranice po provideru (sintaksa iz README-a pluginova, {@link DnsProviders}). */
    @Test
    void dnsBlockPerProvider() {
        java.util.function.Function<String, String> render = p -> str(CaddyfileRenderer.render(new ClusterConfig(
                "c1", "apps.example.hr", "ops@example.hr", p, TlsMode.DNS, Network.WIREGUARD, "n1", null, false,
                null, null, 0), List.of(), nodes, null));
        assertTrue(render.apply("hetzner").contains("*.apps.example.hr {\n\ttls {\n"
                + "\t\tdns hetzner {env.DNS_API_TOKEN}\n\t}\n"), render.apply("hetzner"));
        assertTrue(render.apply("cloudflare").contains("*.apps.example.hr {\n\ttls {\n"
                + "\t\tdns cloudflare {env.DNS_API_TOKEN}\n\t}\n"), render.apply("cloudflare"));
        String r53 = render.apply("route53");
        assertTrue(r53.contains("*.apps.example.hr {\n\ttls {\n\t\tdns route53 {\n"
                + "\t\t\taccess_key_id {env.AWS_ACCESS_KEY_ID}\n"
                + "\t\t\tsecret_access_key {env.AWS_SECRET_ACCESS_KEY}\n"
                + "\t\t\tregion {env.AWS_REGION}\n"
                + "\t\t}\n\t}\n"), r53);
        assertFalse(r53.contains("DNS_API_TOKEN"), r53);
        // interni CA: nijedan provider
        assertFalse(str(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL, Network.WIREGUARD), List.of(), nodes,
                null)).contains("dns "));
    }

    /** Webhook kontrolera: tijelo najviše 1 MiB već na Caddyju (kao u kontroleru), zaglavlja u 10 s. */
    @Test
    void spaasHostLimitsWebhookBodyAndHeaderReadTime() {
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(), nodes, null));
        String spaas = out.substring(out.indexOf("handle @spaas {"), out.indexOf("reverse_proxy spaas-controller-1"));
        assertTrue(spaas.contains("request_body /api/webhook/* {\n\t\t\tmax_size 1MiB\n\t\t}"), out);
        assertTrue(out.contains("\tservers {\n\t\ttimeouts {\n\t\t\tread_header 10s\n\t\t}\n\t}\n"), out);
        // globalne opcije su u prvom bloku, prije web bloka
        assertTrue(out.indexOf("read_header") < out.indexOf("*.apps.example.hr {"), out);
    }

    @Test
    void preservesManualSectionByteForByte() {
        String manual = "\tstari.example.hr {\r\n\t\trespond \"čćžšđ ✓\"\r\n\t}\r\n\n  bez-novog-retka";
        byte[] existing = ("# generirano\nnesto\n" + MARKER + "\n" + manual).getBytes(StandardCharsets.UTF_8);
        byte[] out = CaddyfileRenderer.render(
                cluster(TlsMode.DNS, Network.WIREGUARD), List.of(), nodes, existing);
        byte[] expectedTail = (MARKER + "\n" + manual).getBytes(StandardCharsets.UTF_8);
        byte[] tail = java.util.Arrays.copyOfRange(out, out.length - expectedTail.length, out.length);
        assertArrayEquals(expectedTail, tail);
        assertFalse(str(out).contains("nesto"));
    }

    @Test
    void crlfMarkerLineIsRecognisedAndRenderIsStable() {
        String manual = "ruc.example.hr {\r\n\trespond hi\r\n}\r\n";
        byte[] existing = ("# staro zaglavlje\r\n" + MARKER + "\r\n" + manual).getBytes(StandardCharsets.UTF_8);
        var cfg = cluster(TlsMode.DNS, Network.WIREGUARD);

        byte[] once = CaddyfileRenderer.render(cfg, List.of(), nodes, existing);
        byte[] twice = CaddyfileRenderer.render(cfg, List.of(), nodes, once);

        assertTrue(str(once).endsWith(MARKER + "\n" + manual), str(once));
        assertFalse(str(once).contains("staro zaglavlje"), str(once));
        assertArrayEquals(once, twice);
        assertEquals(1, str(twice).split("# spaas: generirano", -1).length - 1, str(twice));
    }

    @Test
    void existingWithoutMarkerBecomesManual() {
        String old = "stari.example.hr {\n\trespond hi\n}\n";
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.DNS, Network.WIREGUARD), List.of(), nodes, old.getBytes(StandardCharsets.UTF_8)));
        assertTrue(out.endsWith(MARKER + "\n" + old), out);
    }

    @Test
    void internalTlsMode() {
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.INTERNAL, Network.WIREGUARD),
                List.of(svc("gitea", "n1", "git.apps.example.hr", 18000)), nodes, null));
        assertTrue(out.contains("tls internal"), out);
        assertFalse(out.contains("dns"), out);
    }

    @Test
    void customAndMultiLabelDomainsGetOwnSiteBlocks() {
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.DNS, Network.WIREGUARD),
                List.of(svc("vlastita", "n1", "www.drugi.hr", null),
                        svc("dublja", "n2", "a.b.apps.example.hr", 18003),
                        svc("obicna", "n1", "obicna.apps.example.hr", null)),
                nodes, null));
        int start = out.indexOf("*.apps.example.hr {");
        String wildcard = out.substring(start, out.indexOf("\n}\n", start) + 3);
        assertTrue(wildcard.contains("@obicna host obicna.apps.example.hr"), wildcard);
        assertFalse(wildcard.contains("drugi.hr") || wildcard.contains("a.b.apps"), wildcard);
        // vlastiti blok: isti reverse_proxy, certifikat automatski (HTTP-01/TLS-ALPN), bez DNS izazova
        assertTrue(out.contains("""
                a.b.apps.example.hr {
                \treverse_proxy 10.10.0.2:18003
                }
                """), out);
        assertTrue(out.contains("""
                www.drugi.hr {
                \treverse_proxy vlastita-web-1:3000
                }
                """), out);
        assertTrue(out.indexOf("a.b.apps.example.hr {") < out.indexOf("www.drugi.hr {"), "redoslijed po imenu servisa");
        assertTrue(out.indexOf("www.drugi.hr {") < out.lastIndexOf(MARKER), out);
        assertEquals(1, out.split("dns cloudflare", -1).length - 1, "DNS izazov samo za wildcard");
    }

    @Test
    void customDomainInInternalTlsMode() {
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.INTERNAL, Network.WIREGUARD),
                List.of(svc("vlastita", "n1", "www.drugi.hr", null)), nodes, null));
        assertTrue(out.contains("www.drugi.hr {\n\ttls internal\n\treverse_proxy vlastita-web-1:3000\n}\n"), out);
    }

    @Test
    void externalRouteRendersCaddyBlock() {
        var plain = new ExternalRoute("stari-vps", "vps.apps.example.hr", "http://198.51.100.7:8080", false,
                ExternalRoute.Via.DIRECT, null, null, null, false);
        var full = new ExternalRoute("nas", "nas.drugi.hr", "https://192.168.7.20:5001", true, ExternalRoute.Via.WG,
                "kucni-nas", new java.util.TreeMap<>(Map.of("X-B", "2", "X-A", "{upstream_hostport}")),
                new ExternalRoute.BasicAuth("ana", "$2a$14$" + "a".repeat(53)), false);
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD),
                List.of(svc("obicna", "n1", "obicna.apps.example.hr", null)), List.of(plain, full), nodes,
                (MARKER + "\nrucno.hr {\n\trespond 200\n}\n").getBytes(StandardCharsets.UTF_8)));
        int start = out.indexOf("*.apps.example.hr {");
        String wildcard = out.substring(start, out.indexOf("\n}\n", start) + 3);
        // ruta pod baznom domenom: matcher u wildcard bloku (prefiks route_ ne može se sudariti s imenom servisa)
        assertTrue(wildcard.contains("\t@route_stari-vps host vps.apps.example.hr\n"
                + "\thandle @route_stari-vps {\n\t\treverse_proxy http://198.51.100.7:8080\n\t}\n"), wildcard);
        assertTrue(wildcard.indexOf("@obicna") < wildcard.indexOf("@route_stari-vps"), wildcard);
        assertTrue(wildcard.indexOf("@route_stari-vps") < wildcard.indexOf("handle {\n\t\tabort"), wildcard);
        // vlastita domena: svoj blok s basic_auth, zaglavljima i preskakanjem provjere TLS-a
        assertTrue(out.contains("""
                nas.drugi.hr {
                \tbasic_auth {
                \t\tana $2a$14$%s
                \t}
                \treverse_proxy https://192.168.7.20:5001 {
                \t\theader_up X-A "{upstream_hostport}"
                \t\theader_up X-B "2"
                \t\ttransport http {
                \t\t\ttls_insecure_skip_verify
                \t\t}
                \t}
                }
                """.formatted("a".repeat(53))), out);
        assertTrue(out.indexOf("nas.drugi.hr {") < out.lastIndexOf(MARKER), out);
        assertTrue(out.endsWith(MARKER + "\nrucno.hr {\n\trespond 200\n}\n"), out);
    }

    @Test
    void unrenderableExternalRoutesAreSkipped() {
        var evil = new ExternalRoute("zlo", "x.apps.example.hr", "http://1.2.3.4\n}\nevil.hr {", false,
                ExternalRoute.Via.DIRECT, null, null, null, false);
        var badHeader = new ExternalRoute("zaglavlje", "z.apps.example.hr", "http://1.2.3.4", false,
                ExternalRoute.Via.DIRECT, null, Map.of("X-A", "\"\n}\nevil.hr {"), null, false);
        var badDomain = new ExternalRoute("domena", "a b.hr", "http://1.2.3.4", false,
                ExternalRoute.Via.DIRECT, null, null, null, false);
        // ime hosta bez adrese provjerene na edgeu, zaglavlje Host i ime zaglavlja koje počinje crticom
        var unpinned = new ExternalRoute("nepin", "np.apps.example.hr", "http://vps.example.org", false,
                ExternalRoute.Via.DIRECT, null, null, null, false);
        var host = new ExternalRoute("host", "h.apps.example.hr", "http://1.2.3.4", false,
                ExternalRoute.Via.DIRECT, null, Map.of("Host", "evil.hr"), null, false);
        var dash = new ExternalRoute("crtica", "c.apps.example.hr", "http://1.2.3.4", false,
                ExternalRoute.Via.DIRECT, null, Map.of("-X", "1"), null, false);
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL, Network.WIREGUARD), List.of(),
                List.of(evil, badHeader, badDomain, unpinned, host, dash), nodes, null));
        assertFalse(out.contains("evil"), out);
        assertFalse(out.contains("route_"), out);
        assertFalse(out.contains("a b.hr"), out);
    }

    @Test
    void pinnedHostnameUpstreamRendersAddressWithHostAndServerName() {
        var https = new ExternalRoute("vps", "vps.apps.example.hr", "https://vps.example.org:8443", true,
                ExternalRoute.Via.DIRECT, null, Map.of("X-A", "1"), null, false, "198.51.100.20");
        var http = new ExternalRoute("stari", "stari.drugi.hr", "http://old.example.org", false,
                ExternalRoute.Via.DIRECT, null, null, null, false, "2001:db8::7");
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL, Network.WIREGUARD), List.of(),
                List.of(https, http), nodes, null));
        // Caddy ide na adresu provjerenu pri spremanju, ne razrješava ime sam (DNS ne može preusmjeriti rutu)
        assertTrue(out.contains("\t\treverse_proxy https://198.51.100.20:8443 {\n"
                + "\t\t\theader_up Host vps.example.org:8443\n"
                + "\t\t\theader_up X-A \"1\"\n"
                + "\t\t\ttransport http {\n\t\t\t\ttls_server_name vps.example.org\n"
                + "\t\t\t\ttls_insecure_skip_verify\n\t\t\t}\n\t\t}\n"), out);
        assertTrue(out.contains("stari.drugi.hr {\n\ttls internal\n\treverse_proxy http://[2001:db8::7]:80 {\n"
                + "\t\theader_up Host old.example.org\n\t}\n}\n"), out);
        assertFalse(out.contains("old.example.org:80"), out);
    }

    @Test
    void ipv6UpstreamIsCanonicalisedOnRender() {
        var r = new ExternalRoute("v6", "v6.apps.example.hr", "http://[2001:DB8:0:0:0:0:0:5]:8080", false,
                ExternalRoute.Via.DIRECT, null, null, null, false);
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL, Network.WIREGUARD), List.of(), List.of(r),
                nodes, null));
        assertTrue(out.contains("reverse_proxy http://[2001:db8::5]:8080\n"), out);
    }

    @Test
    void wireguardRemoteUpstream() {
        var out = str(CaddyfileRenderer.render(
                cluster(TlsMode.DNS, Network.WIREGUARD),
                List.of(svc("remote", "n2", "r.apps.example.hr", 18007)), nodes, null));
        assertTrue(out.contains("reverse_proxy 10.10.0.2:18007"), out);
    }

    // ---- L4 (Task 11b)

    private static ExternalRoute l4(String name, String kind, int listen, String upstream, String tls, String sni) {
        return ExternalRoute.l4(name, kind, listen, upstream, tls, sni, ExternalRoute.Via.DIRECT, null, true);
    }

    /** Generirani globalni blok do prvog praznog retka. */
    private static String global(String out) {
        return out.substring(0, out.indexOf("\n}\n") + 3);
    }

    @Test
    void layer4BlockRenderedForTcpAndUdp() {
        var git = svc("git", "n2", null, null).withL4(List.of(
                new ServiceSpec.L4(2223, "tcp", "gitea", 22, "none", null, 20001)));
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(git),
                List.of(l4("dns", "udp", 53, "[2001:db8::53]:53", "none", null),
                        l4("mqtt", "tcp", 1883, "192.168.1.20:1883", null, null)),
                nodes, null));
        String g = global(out);
        assertTrue(g.contains("\tlayer4 {\n"), g);
        assertTrue(g.contains("\t\ttcp/:2223 {\n\t\t\troute {\n\t\t\t\tproxy tcp/10.10.0.2:20001\n\t\t\t}\n\t\t}\n"), g);
        assertTrue(g.contains("\t\tudp/:53 {\n\t\t\troute {\n\t\t\t\tproxy udp/[2001:db8::53]:53\n\t\t\t}\n\t\t}\n"), g);
        assertTrue(g.contains("\t\ttcp/:1883 {"), g);
        // redoslijed po portu, stabilno
        assertTrue(g.indexOf("udp/:53") < g.indexOf("tcp/:1883") && g.indexOf("tcp/:1883") < g.indexOf("tcp/:2223"),
                g);
        assertEquals(List.of("53:53/udp", "1883:1883/tcp", "2223:2223/tcp"),
                CaddyfileRenderer.l4Publishes(out.getBytes(StandardCharsets.UTF_8)));
        // bez L4 ruta nema bloka
        var plain = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(), nodes, null));
        assertFalse(plain.contains("layer4"), plain);
        assertEquals(List.of(), CaddyfileRenderer.l4Publishes(plain.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void ldapsTerminateRoutesToLdap389() {
        var ldap = svc("ldap", "n1", null, null).withL4(List.of(
                new ServiceSpec.L4(636, "tcp", "slapd", 389, "terminate", "ldap.apps.example.hr", null)));
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(ldap), nodes, null));
        assertTrue(global(out).contains("\t\ttcp/:636 {\n"
                + "\t\t\t@l4_s_ldap_0 tls sni ldap.apps.example.hr\n"
                + "\t\t\troute @l4_s_ldap_0 {\n"
                + "\t\t\t\ttls\n"
                + "\t\t\t\tproxy tcp/ldap-slapd-1:389\n"
                + "\t\t\t}\n\t\t}\n"), out);
    }

    @Test
    void passthroughSharesPortBySni() {
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(), List.of(
                l4("aa", "tcp", 8443, "192.168.1.5:443", "passthrough", "a.example.org"),
                l4("bb", "tcp", 8443, "192.168.1.6:443", "passthrough", "b.example.org"),
                l4("dup", "tcp", 8443, "192.168.1.7:443", "none", null)), nodes, null));
        String g = global(out);
        assertEquals(1, g.split("tcp/:8443 \\{", -1).length - 1, g);
        assertTrue(g.contains("\t\t\t@l4_r_aa tls sni a.example.org\n\t\t\troute @l4_r_aa {\n"
                + "\t\t\t\tproxy tcp/192.168.1.5:443\n\t\t\t}\n"), g);
        assertTrue(g.contains("@l4_r_bb tls sni b.example.org"), g);
        assertFalse(g.contains("192.168.1.7"), "sudar porta se ne iscrtava: " + g);
        assertFalse(g.contains("\t\t\t\ttls\n"), "passthrough ne dešifrira: " + g);
        // isječak za GUI
        assertEquals("tcp/:8443 {\n\t@l4_r_aa tls sni a.example.org\n\troute @l4_r_aa {\n"
                + "\t\tproxy tcp/192.168.1.5:443\n\t}\n}\n", CaddyfileRenderer.routeSnippet(
                        cluster(TlsMode.DNS, Network.WIREGUARD),
                        l4("aa", "tcp", 8443, "192.168.1.5:443", "passthrough", "a.example.org")));
    }

    @Test
    void pinnedL4HostnameRendersAddress() {
        var r = l4("db", "tcp", 5432, "db.example.org:5432", "none", null).withResolved("203.0.113.7");
        var out = str(CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(), List.of(r), nodes,
                null));
        assertTrue(out.contains("proxy tcp/203.0.113.7:5432"), out);
        assertFalse(out.contains("db.example.org"), out);
    }

    @Test
    void withoutLayer4DropsOnlyTheGlobalLayer4Option() {
        byte[] existing = (MARKER + "\nx.example.org {\n\tlayer4 {\n\t}\n}\n").getBytes(StandardCharsets.UTF_8);
        var web = svc("web", "n1", "web.apps.example.hr", null);
        byte[] plain = CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(web), nodes,
                existing);
        byte[] l4 = CaddyfileRenderer.render(cluster(TlsMode.DNS, Network.WIREGUARD), List.of(web),
                List.of(l4("mqtt", "tcp", 1883, "192.168.1.20:1883", null, null)), nodes, existing);
        assertTrue(str(l4).contains("\tlayer4 {"));
        // bez layer4 je bajt po bajt isti kao Caddyfile bez L4 ruta (ručni dio s riječju layer4 ostaje)
        assertArrayEquals(plain, CaddyfileRenderer.withoutLayer4(l4));
        assertArrayEquals(plain, CaddyfileRenderer.withoutLayer4(plain));
        assertEquals(List.of(), CaddyfileRenderer.l4Publishes(CaddyfileRenderer.withoutLayer4(l4)));
    }

    @Test
    void manualPortsReadMultiLineAddressLists() {
        byte[] existing = (MARKER + "\na.example.org:8443,\n\t:7000 {\n\trespond ok\n}\n"
                + "c.example.org:9001 d.example.org:9002 {\n}\n").getBytes(StandardCharsets.UTF_8);
        assertEquals(java.util.Set.of(7000, 8443, 9001, 9002), CaddyfileRenderer.manualPorts(existing));
    }
    /** Za vrijeme prijelaza na Swarm ruta nodea koji još nije prebačen ima overlay pa wg upstream. */
    @Test
    void lbFirstWithTwoUpstreams() {
        var m = new ClusterConfig.NetworkMigration("wireguard", "swarm", List.of("n2"), List.of(), null, null, "ana",
                "2026-11-16T10:00:00Z");
        var c = new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", "cloudflare", TlsMode.INTERNAL,
                Network.SWARM, "n1", null, false, null, null, 0, null, null, null, null, null, null, null, m, null);
        var out = str(CaddyfileRenderer.render(c, List.of(svc("gitea", "n2", "git.apps.example.hr", 18000),
                svc("lokalni", "n1", "lok.apps.example.hr", null)), nodes, null));
        assertTrue(out.contains("\t\treverse_proxy gitea-web-1:3000 10.10.0.2:18000 {\n"
                + "\t\t\tlb_policy first\n"
                + "\t\t\tlb_try_duration 5s\n"
                + "\t\t\tfail_duration 10s\n"
                + "\t\t}\n"), out);
        assertTrue(out.contains("\t\treverse_proxy lokalni-web-1:3000\n"), out);
    }

    // ---------------------------------------------------------------- certifikati bez rute (plan 12)

    private String withCerts(ClusterConfig c, java.util.SortedSet<String> names) {
        return str(CaddyfileRenderer.render(c, List.of(), List.of(), nodes, null, names));
    }

    @Test
    void namesWithoutRouteAreManaged() {
        // tls_automate_names (Caddy >= 2.11.6): certifikat bez rute, Caddy za ta imena ne odgovara
        String out = withCerts(cluster(TlsMode.DNS, Network.WIREGUARD),
                new java.util.TreeSet<>(List.of("mail.example.org", "ldap.apps.example.hr")));
        String global = out.substring(0, out.indexOf("\n}\n") + 1);
        assertTrue(global.contains("\ttls_automate_names ldap.apps.example.hr mail.example.org\n"), out);
        assertFalse(global.contains("local_certs"), out);
        assertFalse(out.contains("mail.example.org {"), out);
        // interni CA: imena bez rute također iz internog CA-a
        String internal = withCerts(cluster(TlsMode.INTERNAL, Network.WIREGUARD),
                new java.util.TreeSet<>(List.of("mail.example.org")));
        String g = internal.substring(0, internal.indexOf("\n}\n") + 1);
        assertTrue(g.contains("\tlocal_certs\n") && g.contains("\ttls_automate_names mail.example.org\n"), internal);
    }

    @Test
    void wildcardUsesDnsChallenge() {
        String out = withCerts(cluster(TlsMode.DNS, Network.WIREGUARD),
                new java.util.TreeSet<>(List.of("*.mail.example.org", "mail.example.org")));
        assertTrue(out.contains("\ttls_automate_names mail.example.org\n"), out);
        // wildcard traži DNS-01: vlastiti blok s DNS providerom koji ne poslužuje ništa
        assertTrue(out.contains("*.mail.example.org {\n\ttls {\n\t\tdns cloudflare {env.DNS_API_TOKEN}\n\t}\n"
                + "\thandle {\n\t\tabort\n\t}\n}\n"), out);
        assertFalse(out.contains("tls_automate_names *.mail"), out);
        // wildcard bazne domene već ima svoj blok: nema dvostruke stranice
        String base = withCerts(cluster(TlsMode.DNS, Network.WIREGUARD),
                new java.util.TreeSet<>(List.of("*.apps.example.hr")));
        assertEquals(1, base.split("\\*\\.apps\\.example\\.hr \\{", -1).length - 1, base);
        // neispravno ime (npr. push mimo kontrolera) ne ulazi u Caddyfile
        String bad = withCerts(cluster(TlsMode.DNS, Network.WIREGUARD),
                new java.util.TreeSet<>(List.of("a.example.org\n\tadmin :2019")));
        assertFalse(bad.contains("tls_automate_names"), bad);
    }

    @Test
    void noBlockWhenNoRequests() {
        ClusterConfig c = cluster(TlsMode.INTERNAL, Network.WIREGUARD);
        String plain = str(CaddyfileRenderer.render(c, List.of(), List.of(), nodes, null));
        assertEquals(plain, withCerts(c, new java.util.TreeSet<>()));
        assertFalse(plain.contains("tls_automate_names") || plain.contains("local_certs"), plain);
    }
}
