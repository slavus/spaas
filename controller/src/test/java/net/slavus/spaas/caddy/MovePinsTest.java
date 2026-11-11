package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.ClusterConfig.TlsMode;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Prikvačene rute servisa s nepoznatim stanjem commita premještanja ({@link MovePins}): format koji provjera čita mora
 * odgovarati {@link CaddyfileRenderer}u (HTTP u wildcard bloku i u vlastitom bloku domene, L4 slušatelji).
 */
class MovePinsTest {

    private static final ClusterConfig C = new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", "cloudflare",
            TlsMode.DNS, Network.WIREGUARD, "n1", null, false, null, null, 0);
    private static final Map<String, NodeConfig> NODES = Map.of("n1", node("n1", "10.10.0.1"), "n2",
            node("n2", "10.10.0.2"), "n3", node("n3", "10.10.0.3"));

    private static NodeConfig node(String name, String wgIp) {
        return new NodeConfig(name, "1.2.3.4", 22, "root", "SHA256:x", wgIp, Map.of(), List.of(),
                NodeConfig.Mode.SSH, null);
    }

    private static ServiceSpec svc(String name, String node, String domain, Integer hostPort) {
        return new ServiceSpec(name, node, Map.of(), domain, domain == null ? null : new ServiceSpec.Expose("web",
                3000), hostPort, null, List.of());
    }

    private static String render(ServiceSpec... services) {
        return new String(CaddyfileRenderer.render(C, List.of(services), NODES, null), StandardCharsets.UTF_8);
    }

    @AfterEach
    void clear() {
        MovePins.clear();
    }

    /** Minor 9: provjera čita upstream iz stvarnog formata renderera (wildcard i vlastita domena). */
    @Test
    void upstreamReadFromRendererFormat() {
        ServiceSpec wild = svc("app", "n2", "app.apps.example.hr", 18000);
        ServiceSpec own = svc("shop", "n3", "shop.example.com", 18001);
        String out = render(wild, own, svc("drugi", "n2", "drugi.apps.example.hr", 18002));

        assertEquals("10.10.0.2:18000", MovePins.upstreamOf(out, "app", "app.apps.example.hr"));
        assertEquals("10.10.0.3:18001", MovePins.upstreamOf(out, "shop", "shop.example.com"));
        assertEquals("10.10.0.2:18002", MovePins.upstreamOf(out, "drugi", "drugi.apps.example.hr"));
        assertNull(MovePins.upstreamOf(out, "nema", "nema.apps.example.hr"));
    }

    /** Renderer iscrtava prikvačeni servis sa smještajem prije premještanja; provjera odbija rutu na cilj. */
    @Test
    void pinnedRenderAndCheckForHttpRoute() {
        ServiceSpec before = svc("app", "n2", "app.apps.example.hr", 18000);
        ServiceSpec moved = svc("app", "n3", "app.apps.example.hr", 18005);
        String toTarget = render(moved);
        MovePins.pin(MovePins.of("app", "app.apps.example.hr", before, C, NODES));

        assertEquals("10.10.0.2:18000", MovePins.upstreamOf(render(moved), "app", "app.apps.example.hr"));
        assertNull(MovePins.check(render(moved).getBytes(StandardCharsets.UTF_8)));
        String refused = MovePins.check(toTarget.getBytes(StandardCharsets.UTF_8));
        assertNotNull(refused);
        assertTrue(refused.contains("10.10.0.3:18005"), refused);
        // posao povratka (vlasnik) iscrtava i primjenjuje stvarni smještaj
        MovePins.asOwner("app", () -> {
            assertEquals("10.10.0.3:18005", MovePins.upstreamOf(render(moved), "app", "app.apps.example.hr"));
            assertNull(MovePins.check(toTarget.getBytes(StandardCharsets.UTF_8)));
            return null;
        });
    }

    /** I5: servis samo s L4 rutom (bez expose) je prikvačen i za L4 slušatelje. */
    @Test
    void l4OnlyServiceIsPinned() {
        ServiceSpec before = svc("git", "n2", null, null).withL4(List.of(
                new ServiceSpec.L4(2223, "tcp", "gitea", 22, "none", null, 20001)));
        ServiceSpec moved = svc("git", "n3", null, null).withL4(List.of(
                new ServiceSpec.L4(2223, "tcp", "gitea", 22, "none", null, 20009)));
        String toTarget = render(moved);
        assertTrue(toTarget.contains("proxy tcp/10.10.0.3:20009"), toTarget);
        MovePins.pin(MovePins.of("git", null, before, C, NODES));

        assertTrue(MovePins.get("git").orElseThrow().known(), "spec je poznat i bez HTTP rute");
        String pinned = render(moved);
        assertTrue(pinned.contains("proxy tcp/10.10.0.2:20001") && !pinned.contains("10.10.0.3"), pinned);
        assertNull(MovePins.check(pinned.getBytes(StandardCharsets.UTF_8)));
        String refused = MovePins.check(toTarget.getBytes(StandardCharsets.UTF_8));
        assertNotNull(refused);
        assertTrue(refused.contains("tcp/:2223"), refused);
    }

    /** Bez poznatog speca: odbija se svaki Caddyfile s rutom servisa, ostali prolaze. */
    @Test
    void unknownSpecRefusesOnlyCaddyfilesWithThatRoute() {
        MovePins.pin(MovePins.of("app", "app.apps.example.hr", null, C, NODES));

        assertNotNull(MovePins.check(render(svc("app", "n2", "app.apps.example.hr", 18000))
                .getBytes(StandardCharsets.UTF_8)));
        assertNull(MovePins.check(render(svc("drugi", "n2", "drugi.apps.example.hr", 18002))
                .getBytes(StandardCharsets.UTF_8)));
    }
}
