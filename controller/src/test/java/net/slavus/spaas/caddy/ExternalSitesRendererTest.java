package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.CaddyState;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.ClusterConfig.TlsMode;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import org.junit.jupiter.api.Test;

/** Stranice za korisnikov Caddy ({@code caddy.mode: external}): samo blokovi, bez globalnih opcija i wildcarda. */
class ExternalSitesRendererTest {

    private static final List<String> DOMAINS =
            List.of("spaas.apps.example.hr", "a.apps.example.hr", "b.example.org", "r.apps.example.hr");

    private static ClusterConfig cluster(TlsMode tls) {
        return new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", "cloudflare", tls, Network.WIREGUARD, "n1",
                null, false, null, null, 0, CaddyState.external("moj-caddy"));
    }

    private final Map<String, NodeConfig> nodes = Map.of("n1", new NodeConfig("n1", "1.2.3.4", 22, "root", "SHA256:x",
            "10.10.0.1", Map.of(), List.of(), NodeConfig.Mode.SSH, null));

    private static ServiceSpec svc(String name, String domain) {
        return new ServiceSpec(name, "n1", Map.of(), domain, new ServiceSpec.Expose("web", 3000), null, null,
                List.of());
    }

    private static final ServiceSpec A = svc("aa", "a.apps.example.hr");
    private static final ServiceSpec B = svc("bb", "b.example.org");
    private static final ExternalRoute ROUTE = new ExternalRoute("nas", "r.apps.example.hr", "https://203.0.113.9:5001",
            true, ExternalRoute.Via.DIRECT, null, Map.of("X-Test", "da"), null, false);

    private byte[] render(TlsMode tls, byte[] existing) {
        return CaddyfileRenderer.render(cluster(tls), List.of(B, A), List.of(ROUTE), nodes, existing);
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void oneBlockPerDomain() {
        byte[] out = render(TlsMode.DNS, null);
        assertTrue(str(out).startsWith(
                "# spaas: generated from git. Do not edit; add your own sites to your Caddyfile.\n"), str(out));
        assertEquals(DOMAINS, CaddyfileRenderer.siteDomains(out));
        assertTrue(str(out).contains("\na.apps.example.hr {\n\treverse_proxy aa-web-1:3000\n}\n"), str(out));
    }

    @Test
    void noGlobalWildcardOrAbort() {
        byte[] out = CaddyfileRenderer.render(cluster(TlsMode.DNS), List.of(A, B), List.of(ROUTE), nodes, null,
                new java.util.TreeSet<>(List.of("mail.example.org", "*.example.net")));
        for (String line : str(out).split("\n")) assertFalse(line.startsWith("{"), line);
        for (String no : List.of("*.", "abort", "admin", "email", "layer4", "metrics", "mail.example.org", "ručno")) {
            assertFalse(str(out).contains(no), no + "\n" + str(out));
        }
    }

    @Test
    void tlsOnlyInInternalMode() {
        String internal = str(render(TlsMode.INTERNAL, null));
        assertEquals(DOMAINS.size(), internal.split("\\{\n\ttls internal\n", -1).length - 1, internal);
        String dns = str(render(TlsMode.DNS, null));
        assertFalse(dns.contains("\ttls "), dns);
        assertFalse(dns.contains("\ttls{"), dns);
    }

    @Test
    void secretComesFromSpaasDir() {
        String gui = str(render(TlsMode.DNS, null)).split("\n}\n")[0];
        assertTrue(gui.contains("spaas.apps.example.hr {"), gui);
        assertTrue(gui.contains("{file./etc/caddy/spaas/proxy.secret}"), gui);
        assertTrue(gui.contains("request_body /api/webhook/* {"), gui);
        assertTrue(gui.contains("reverse_proxy spaas-controller-1:8080 {"), gui);
        assertFalse(gui.contains("/data/spaas-proxy.secret"), gui);
    }

    @Test
    void withoutSiteRemovesExactlyOneBlock() {
        byte[] all = render(TlsMode.INTERNAL, null);
        byte[] some = CaddyfileRenderer.withoutSite(all, "A.apps.example.hr");
        assertEquals(List.of("spaas.apps.example.hr", "b.example.org", "r.apps.example.hr"),
                CaddyfileRenderer.siteDomains(some));
        assertArrayEquals(CaddyfileRenderer.render(cluster(TlsMode.INTERNAL), List.of(B), List.of(ROUTE), nodes, null),
                some);
        assertArrayEquals(all, CaddyfileRenderer.withoutSite(all, "nema.example.hr"));
        assertArrayEquals(all, CaddyfileRenderer.withoutSite(all, "apps.example.hr"));
        byte[] none = all;
        for (String d : DOMAINS) none = CaddyfileRenderer.withoutSite(none, d);
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), none);
    }

    @Test
    void existingManualPartIsIgnored() {
        byte[] manual = "# --- ručno ---\nmoja.example.hr {\n\trespond 200\n}\n".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(render(TlsMode.DNS, null), render(TlsMode.DNS, manual));
    }

    @Test
    void snippetsMatchRenderedBlock() {
        for (TlsMode tls : TlsMode.values()) {
            String out = str(render(tls, null));
            for (ServiceSpec s : List.of(A, B)) {
                String snippet = CaddyfileRenderer.snippet(cluster(tls), s, nodes);
                assertTrue(snippet.startsWith(s.domain() + " {\n"), snippet);
                assertTrue(out.contains(snippet), snippet);
            }
            String route = CaddyfileRenderer.routeSnippet(cluster(tls), ROUTE);
            assertTrue(route.startsWith("r.apps.example.hr {\n"), route);
            assertTrue(out.contains(route), route);
        }
    }

    @Test
    void generatedFileHasNoManualPart() {
        byte[] file = (new String(CaddyfileRenderer.emptyExternal(), StandardCharsets.UTF_8)
                + "\napp.test.local:8443 {\n\treverse_proxy x-web-1:80\n}\n").getBytes(StandardCharsets.UTF_8);
        assertEquals("", CaddyfileBlocks.manualPart(file));
        assertEquals(java.util.Set.of(), CaddyfileRenderer.manualPorts(file));
    }
}
