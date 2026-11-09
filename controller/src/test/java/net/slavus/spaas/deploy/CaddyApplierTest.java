package net.slavus.spaas.deploy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class CaddyApplierTest {

    private static final byte[] CADDYFILE = "example.com { respond ok }\n".getBytes(StandardCharsets.UTF_8);

    @Test
    void validConfigIsMovedAndReloaded() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy");
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", CADDYFILE, Map.of());

        assertTrue(r.ok());
        assertEquals("/srv/spaas/caddy/conf/Caddyfile.new", ex.writes().get(0).path());
        assertArrayEquals(CADDYFILE, ex.writes().get(0).content());
        var cmds = ex.commands();
        assertEquals(3, cmds.size());
        assertEquals("docker compose -f /srv/spaas/caddy/compose.yml exec -T caddy caddy validate"
                + " --config /etc/caddy/Caddyfile.new --adapter caddyfile", cmds.get(0));
        assertEquals("mv /srv/spaas/caddy/conf/Caddyfile.new /srv/spaas/caddy/conf/Caddyfile", cmds.get(1));
        assertEquals("docker compose -f /srv/spaas/caddy/compose.yml exec -T caddy caddy reload"
                + " --config /etc/caddy/Caddyfile --adapter caddyfile", cmds.get(2));
    }

    @Test
    void caddyInvalidConfigKeepsOld() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy").when("caddy validate", new ExecResult(1, "", "syntax error at line 3"));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", CADDYFILE, Map.of());

        assertFalse(r.ok());
        assertTrue(r.error().contains("syntax error at line 3"));
        var cmds = ex.commands();
        assertEquals(2, cmds.size());
        assertEquals("rm -f /srv/spaas/caddy/conf/Caddyfile.new", cmds.get(1));
        assertTrue(cmds.stream().noneMatch(c -> c.startsWith("mv ") || c.contains("caddy reload")));
    }

    @Test
    void confFilesSyncedIntoCaddyDirBeforeValidate() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/spaas-caddy");
        byte[] extra = "header X 1\n".getBytes(StandardCharsets.UTF_8);
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "spaas-caddy", CADDYFILE,
                Map.of("sites/extra.caddy", extra));

        assertTrue(r.ok(), r.error());
        assertEquals("mkdir -p /srv/spaas/spaas-caddy/conf/sites", ex.commands().get(0));
        assertEquals("/srv/spaas/spaas-caddy/conf/sites/extra.caddy", ex.writes().get(0).path());
        assertArrayEquals(extra, ex.writes().get(0).content());
        assertEquals("/srv/spaas/spaas-caddy/conf/Caddyfile.new", ex.writes().get(1).path());
        assertTrue(ex.commands().get(1).startsWith("docker compose -f /srv/spaas/spaas-caddy/compose.yml exec -T caddy"
                + " caddy validate"), ex.commands().toString());
    }

    @Test
    void foreignOrMissingCaddyIsNeverTouched() {
        for (byte[] compose : List.of(new byte[0],
                "services:\n  caddy:\n    image: caddy:2.8\n    volumes: [./conf:/etc/caddy]\n"
                        .getBytes(StandardCharsets.UTF_8))) {
            var ex = new RecordingExecutor();
            if (compose.length > 0) ex.seed("/apps/caddy/compose.yml", compose);

            DeployResult r = new CaddyApplier().apply(ex, "/apps", "caddy", CADDYFILE, Map.of("x.caddy", new byte[1]));

            assertFalse(r.ok());
            assertTrue(r.error().startsWith(CaddyApplier.NOT_TAKEN_OVER), r.error());
            assertTrue(ex.writes().isEmpty(), "tuđi Caddy se ne dira: " + ex.writes());
            assertTrue(ex.commands().isEmpty(), ex.commands().toString());
        }
    }

    @Test
    void invalidConfigRestoresConfFiles() {
        byte[] old = "header X old\n".getBytes(StandardCharsets.UTF_8);
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy")
                .seed("/srv/spaas/caddy/conf/sites/a.caddy", old)
                .when("caddy validate", new ExecResult(1, "", "unknown directive"));

        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", CADDYFILE,
                Map.of("sites/a.caddy", "header X new\n".getBytes(StandardCharsets.UTF_8),
                        "b.caddy", "header Y 1\n".getBytes(StandardCharsets.UTF_8)));

        assertFalse(r.ok());
        assertArrayEquals(old, ex.read("/srv/spaas/caddy/conf/sites/a.caddy").orElseThrow(),
                "Caddy i dalje radi sa starim datotekama");
        assertTrue(ex.commands().contains("rm -f /srv/spaas/caddy/conf/b.caddy"), ex.commands().toString());
    }

    @Test
    void spaasCaddyImageWithRegistryAndTagIsAccepted() {
        var ex = new RecordingExecutor().seed("/apps/caddy/compose.yml",
                "services:\n  caddy:\n    image: \"ghcr.io/x/spaas/caddy:2.8\" # spaas\n".getBytes(StandardCharsets.UTF_8));

        assertTrue(new CaddyApplier().apply(ex, "/apps", "caddy", CADDYFILE, Map.of()).ok());
    }

    @Test
    void confFileOutsideConfDirIsRejected() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy");
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", CADDYFILE,
                Map.of("../compose.yml", new byte[0]));

        assertFalse(r.ok());
        assertTrue(ex.writes().isEmpty());
    }
}
