package net.slavus.spaas.deploy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class CaddyApplierTest {

    private static final byte[] CADDYFILE = "example.com { respond ok }\n".getBytes(StandardCharsets.UTF_8);

    @Test
    void validConfigIsMovedAndReloaded() {
        var ex = new RecordingExecutor();
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", CADDYFILE);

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
        var ex = new RecordingExecutor().when("caddy validate", new ExecResult(1, "", "syntax error at line 3"));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", CADDYFILE);

        assertFalse(r.ok());
        assertTrue(r.error().contains("syntax error at line 3"));
        var cmds = ex.commands();
        assertEquals(2, cmds.size());
        assertEquals("rm -f /srv/spaas/caddy/conf/Caddyfile.new", cmds.get(1));
        assertTrue(cmds.stream().noneMatch(c -> c.startsWith("mv ") || c.contains("caddy reload")));
    }
}
