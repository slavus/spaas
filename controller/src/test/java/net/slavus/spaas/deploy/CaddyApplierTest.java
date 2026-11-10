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

    // ---- L4 portovi (Task 11b)

    private static final String ROOT = "/srv/spaas/caddy";
    private static final byte[] OLD_CADDYFILE = "{\n}\nold.example.com { respond ok }\n".getBytes(StandardCharsets.UTF_8);

    private static byte[] compose(String image, String... l4) {
        StringBuilder sb = new StringBuilder("name: caddy\nservices:\n  caddy:\n    image: " + image
                + "\n    restart: unless-stopped\n    ports:\n      - \"80:80\"\n      - \"443:443\"\n"
                + "      - \"443:443/udp\"\n");
        if (l4.length > 0) {
            sb.append("      ").append(net.slavus.spaas.caddy.CaddyCompose.BEGIN).append('\n');
            for (String p : l4) sb.append("      - \"").append(p).append("\"\n");
            sb.append("      ").append(net.slavus.spaas.caddy.CaddyCompose.END).append('\n');
        }
        sb.append("    networks:\n      - edge\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] l4Caddyfile(String... servers) {
        StringBuilder sb = new StringBuilder("{\n\tadmin localhost:2019\n\tlayer4 {\n");
        for (String s : servers) sb.append("\t\t").append(s).append(" {\n\t\t\troute {\n\t\t\t\techo\n\t\t\t}\n\t\t}\n");
        sb.append("\t}\n}\n\n").append(net.slavus.spaas.caddy.CaddyfileRenderer.MARKER).append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String up() {
        return "docker compose -f /srv/spaas/caddy/compose.yml up -d --pull never --wait --wait-timeout 60 caddy";
    }

    @Test
    void l4PortChangeRecreatesCaddyAndWaitsHealthy() {
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.CADDY))
                .seed(ROOT + "/conf/Caddyfile", OLD_CADDYFILE);
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", l4Caddyfile("tcp/:636", "udp/:53"),
                Map.of());

        assertTrue(r.ok(), r.error());
        String written = new String(ex.read(ROOT + "/compose.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(written.contains("      - \"443:443/udp\"\n      " + net.slavus.spaas.caddy.CaddyCompose.BEGIN
                + "\n      - \"53:53/udp\"\n      - \"636:636/tcp\"\n      " + net.slavus.spaas.caddy.CaddyCompose.END
                + "\n    networks:"), written);
        var cmds = ex.commands();
        assertTrue(cmds.contains(up()), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains("caddy reload")), "rekreacija čita novi Caddyfile: " + cmds);
        assertTrue(cmds.indexOf("mv /srv/spaas/caddy/conf/Caddyfile.new /srv/spaas/caddy/conf/Caddyfile")
                < cmds.indexOf(up()), cmds.toString());
        assertTrue(cmds.get(0).contains("caddy validate"), "validacija prije ikakve promjene: " + cmds);
        assertEquals(List.of("53:53/udp", "636:636/tcp"),
                net.slavus.spaas.caddy.CaddyCompose.l4Ports(written));
    }

    @Test
    void samePortSetOnlyReloads() {
        var ex = new RecordingExecutor()
                .seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.CADDY, "636:636/tcp"));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", l4Caddyfile("tcp/:636"), Map.of());

        assertTrue(r.ok(), r.error());
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("caddy reload")), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(" up -d")), ex.commands().toString());
        assertTrue(ex.writes().stream().noneMatch(w -> w.path().endsWith("compose.yml")));
    }

    @Test
    void failedRecreateRollsBackComposeAndCaddyfile() {
        byte[] oldCompose = compose(net.slavus.spaas.SpaasImages.CADDY);
        int[] ups = {0};
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", oldCompose)
                .seed(ROOT + "/conf/Caddyfile", OLD_CADDYFILE)
                .when(c -> c.contains(" up -d"), () -> ++ups[0] == 1
                        ? new net.slavus.spaas.node.ExecResult(1, "", "Bind for 0.0.0.0:636 failed: port is already allocated")
                        : new net.slavus.spaas.node.ExecResult(0, "", ""));
        CaddyApplier applier = new CaddyApplier();
        byte[] next = l4Caddyfile("tcp/:636");
        DeployResult r = applier.apply(ex, "/srv/spaas", "caddy", next, Map.of());

        assertFalse(r.ok());
        assertTrue(r.error().contains("port is already allocated"), r.error());
        assertTrue(r.error().contains("vraćen"), r.error());
        assertArrayEquals(oldCompose, ex.read(ROOT + "/compose.yml").orElseThrow());
        assertArrayEquals(OLD_CADDYFILE, ex.read(ROOT + "/conf/Caddyfile").orElseThrow());
        assertEquals(2, ups[0], "stari Caddy ponovno pokrenut: " + ex.commands());

        // watcher (automatski pokušaj) ne ponavlja istu neuspjelu promjenu portova: nema novog prekida HTTP-a
        DeployResult again = applier.apply(ex, "/srv/spaas", "caddy", next, Map.of(), false);
        assertFalse(again.ok());
        assertEquals(2, ups[0], ex.commands().toString());
        // spremanje iz GUI-ja pokušava ponovno
        applier.apply(ex, "/srv/spaas", "caddy", next, Map.of(), true);
        assertEquals(3, ups[0]);
    }

    @Test
    void layer4OnOldImageRefusedBeforeAnyChange() {
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", compose("spaas/caddy"));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", "caddy", l4Caddyfile("tcp/:636"), Map.of());

        assertFalse(r.ok());
        assertTrue(r.error().startsWith(CaddyApplier.IMAGE_OUTDATED), r.error());
        assertTrue(ex.writes().isEmpty(), ex.writes().toString());
        assertTrue(ex.commands().isEmpty(), ex.commands().toString());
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
