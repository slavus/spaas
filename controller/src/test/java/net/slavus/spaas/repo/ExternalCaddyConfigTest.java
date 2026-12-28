package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.caddy.CaddyTarget;
import net.slavus.spaas.repo.ClusterConfig.CaddyMode;
import net.slavus.spaas.repo.ClusterConfig.CaddyState;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.ClusterConfig.TlsMode;
import org.junit.jupiter.api.Test;

/** Način {@code external} u cluster.yml: korisnikov Caddy ostaje njegov, a spaas samo pamti ime kontejnera. */
class ExternalCaddyConfigTest {

    private static ClusterConfig cluster(CaddyState caddy) {
        return new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", null, TlsMode.INTERNAL, Network.WIREGUARD,
                "n1", "/apps", false, null, null, 0, caddy);
    }

    private static String write(Object o) {
        return new String(RepoYaml.write(o), StandardCharsets.UTF_8);
    }

    private static CaddyState read(String yaml) {
        return RepoYaml.read(yaml.getBytes(StandardCharsets.UTF_8), CaddyState.class);
    }

    @Test
    void managedYamlIsUnchanged() {
        CaddyState s = new CaddyState(true, "proxy", null, List.of("web"), "caddy");
        String yaml = write(s);
        assertFalse(yaml.contains("mode"), yaml);
        assertFalse(yaml.contains("container:"), yaml);
        assertNull(s.mode());
        // izričit managed je isto što i izostavljen
        CaddyState explicit = read(yaml + "mode: managed\n");
        assertEquals(s, explicit);
        assertEquals(yaml, write(explicit));
        ClusterConfig c = cluster(s);
        assertFalse(c.externalCaddy());
        assertFalse(cluster(null).externalCaddy());
        assertEquals(CaddyTarget.managed("caddy"), c.caddyTarget());
        assertFalse(c.caddyTarget().external());
        assertEquals("caddy/Caddyfile", RepoPaths.caddyfile(c));
        assertEquals(RepoPaths.caddyfile(), RepoPaths.caddyfile(cluster(null)));
    }

    @Test
    void externalRoundTrip() {
        ClusterConfig c = cluster(CaddyState.external("moj-caddy"));
        String yaml = write(c);
        assertTrue(yaml.contains("  mode: external\n"), yaml);
        assertTrue(yaml.contains("  container: moj-caddy\n"), yaml);
        ClusterConfig back = RepoYaml.read(yaml.getBytes(StandardCharsets.UTF_8), ClusterConfig.class);
        assertEquals(c, back);
        assertEquals(yaml, write(back));
        assertTrue(back.externalCaddy());
        assertFalse(back.caddy().takenOver());
        assertEquals(CaddyMode.EXTERNAL, back.caddy().mode());
        assertEquals(new CaddyTarget("caddy", "moj-caddy", "edge"), back.caddyTarget());
        assertTrue(back.caddyTarget().external());
        assertEquals("caddy/external/sites.caddy", RepoPaths.caddyfile(back));
        assertEquals("caddy/external/global.caddy", RepoPaths.externalGlobal());
    }

    @Test
    void badContainerRefused() {
        for (String bad : new String[] {"a b; rm", null, "", "-f", "$(id)", "a\nb", "a".repeat(129)}) {
            assertThrows(IllegalArgumentException.class, () -> CaddyState.external(bad), String.valueOf(bad));
        }
        assertEquals("Moj_caddy.1-a", CaddyState.external("Moj_caddy.1-a").container());
    }

    @Test
    void containerWithoutExternalRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> new CaddyState(false, null, null, List.of(), "caddy", null, "moj-caddy"));
        assertThrows(IllegalArgumentException.class,
                () -> new CaddyState(true, null, null, List.of(), "caddy", CaddyMode.EXTERNAL, "moj-caddy"));
    }
}
