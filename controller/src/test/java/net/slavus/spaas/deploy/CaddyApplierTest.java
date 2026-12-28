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
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE, Map.of());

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
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE, Map.of());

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
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("spaas-caddy"), CADDYFILE,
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

            DeployResult r = new CaddyApplier().apply(ex, "/apps", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE, Map.of("x.caddy", new byte[1]));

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

        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE,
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

        assertTrue(new CaddyApplier().apply(ex, "/apps", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE, Map.of()).ok());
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
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.caddy()))
                .seed(ROOT + "/conf/Caddyfile", OLD_CADDYFILE);
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636", "udp/:53"),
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
                .seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.caddy(), "636:636/tcp"));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"), Map.of());

        assertTrue(r.ok(), r.error());
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("caddy reload")), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(" up -d")), ex.commands().toString());
        assertTrue(ex.writes().stream().noneMatch(w -> w.path().endsWith("compose.yml")));
    }

    @Test
    void failedRecreateRollsBackComposeAndCaddyfile() {
        byte[] oldCompose = compose(net.slavus.spaas.SpaasImages.caddy());
        int[] ups = {0};
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", oldCompose)
                .seed(ROOT + "/conf/Caddyfile", OLD_CADDYFILE)
                .when(c -> c.contains(" up -d"), () -> ++ups[0] == 1
                        ? new net.slavus.spaas.node.ExecResult(1, "", "Bind for 0.0.0.0:636 failed: port is already allocated")
                        : new net.slavus.spaas.node.ExecResult(0, "", ""));
        CaddyApplier applier = new CaddyApplier();
        byte[] next = l4Caddyfile("tcp/:636");
        DeployResult r = applier.apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), next, Map.of());

        assertFalse(r.ok());
        assertTrue(r.error().contains("port is already allocated"), r.error());
        assertTrue(r.error().contains("vraćen"), r.error());
        assertArrayEquals(oldCompose, ex.read(ROOT + "/compose.yml").orElseThrow());
        assertArrayEquals(OLD_CADDYFILE, ex.read(ROOT + "/conf/Caddyfile").orElseThrow());
        assertEquals(2, ups[0], "stari Caddy ponovno pokrenut: " + ex.commands());

        // watcher (automatski pokušaj) ne ponavlja istu neuspjelu promjenu portova: nema novog prekida HTTP-a
        DeployResult again = applier.apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), next, Map.of(), false);
        assertFalse(again.ok());
        assertEquals(2, ups[0], ex.commands().toString());
        // spremanje iz GUI-ja pokušava ponovno
        applier.apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), next, Map.of(), true);
        assertEquals(3, ups[0]);
    }

    @Test
    void layer4OnOldImageAppliesHttpWithoutLayer4AndNotes() {
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", compose("spaas/caddy"));
        byte[] caddyfile = l4Caddyfile("tcp/:636");
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), caddyfile, Map.of());

        // HTTP dio se primjenjuje (reload, bez rekreacije), L4 čeka nadogradnju Caddyja
        assertTrue(r.ok(), r.error());
        assertTrue(r.error().startsWith(CaddyApplier.IMAGE_OUTDATED), r.error());
        assertTrue(r.error().contains("636/tcp"), r.error());
        String written = new String(ex.writes().get(0).content(), StandardCharsets.UTF_8);
        assertFalse(written.contains("layer4"), written);
        assertTrue(written.startsWith("{\n\tadmin localhost:2019\n}\n"), written);
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("caddy reload")), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(" up -d")), ex.commands().toString());
        assertTrue(ex.writes().stream().noneMatch(w -> w.path().endsWith("compose.yml")));
        assertEquals(java.util.Optional.of("spaas/caddy"), net.slavus.spaas.caddy.EdgeCaddyState.noL4Image());
        assertTrue(net.slavus.spaas.caddy.EdgeCaddyState.attention().get("caddy-no-l4").contains("636/tcp"));

        // isti Caddyfile na imageu s L4 modulom: L4 se primjenjuje, napomena nestaje
        ex.seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.caddy())).seed(ROOT + "/conf/Caddyfile",
                OLD_CADDYFILE);
        DeployResult upgraded = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), caddyfile, Map.of());
        assertTrue(upgraded.ok(), upgraded.error());
        assertEquals("", upgraded.error());
        assertTrue(net.slavus.spaas.caddy.EdgeCaddyState.noL4Image().isEmpty());
        assertNull(net.slavus.spaas.caddy.EdgeCaddyState.attention().get("caddy-no-l4"));
    }

    @Test
    void newerTaggedImageStillHasLayer4() {
        // budući tag (npr. 0.6.0) i stariji 0.5.x s L4 modulom: L4 se primjenjuje, bez IMAGE_OUTDATED
        for (String image : List.of("spaas/caddy:0.6.0", "spaas/caddy:0.5.1", "registry.local/spaas/caddy:1.0")) {
            net.slavus.spaas.caddy.EdgeCaddyState.reset();
            var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", compose(image, "636:636/tcp"));
            DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"), Map.of());
            assertTrue(r.ok(), image + ": " + r.error());
            assertEquals("", r.error(), image);
            assertTrue(new String(ex.writes().get(0).content(), StandardCharsets.UTF_8).contains("layer4"), image);
        }
    }

    // ---- Fix round 1: brave, vraćanje, Caddy ne radi, nedostupni portovi

    @org.junit.jupiter.api.BeforeEach
    void resetEdgeState() {
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    private RecordingExecutor l4Edge() {
        return new RecordingExecutor().seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.caddy()))
                .seed(ROOT + "/conf/Caddyfile", OLD_CADDYFILE);
    }

    private static <T> T inOtherThread(java.util.concurrent.Callable<T> c) throws Exception {
        var f = new java.util.concurrent.FutureTask<>(c);
        Thread.ofPlatform().start(f);
        return f.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void portChangeTakesEdgeNodeOpsAndIsBusyInsideRepoLock() throws Exception {
        var ops = new net.slavus.spaas.node.NodeOps();
        var ex = l4Edge();
        // drugi posao (npr. nadogradnja Caddyja) drži edge
        assertTrue(inOtherThread(() -> ops.tryClaim("edge", "nadogradnja Caddyja")));
        DeployResult r = net.slavus.spaas.change.RepoLock.run(() -> new CaddyApplier(ops).apply(ex, "edge",
                "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"), Map.of(), true));
        assertFalse(r.ok());
        assertTrue(r.error().startsWith(CaddyApplier.BUSY), r.error());
        assertTrue(ex.writes().isEmpty() && ex.commands().isEmpty(), ex.events().toString());
        ops.release("edge");

        // bez promjene portova edge brava nije potrebna (reload)
        assertTrue(inOtherThread(() -> ops.tryClaim("edge", "drugo")));
        var same = new RecordingExecutor().seed(ROOT + "/compose.yml",
                compose(net.slavus.spaas.SpaasImages.caddy(), "636:636/tcp"));
        assertTrue(net.slavus.spaas.change.RepoLock.run(() -> new CaddyApplier(ops).apply(same, "edge", "/srv/spaas",
                net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"), Map.of(), true)).ok());
        ops.release("edge");

        // slobodan edge: zauzima ga za primjenu i otpušta
        assertTrue(net.slavus.spaas.change.RepoLock.run(() -> new CaddyApplier(ops).apply(ex, "edge", "/srv/spaas",
                net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"), Map.of(), true)).ok());
        assertTrue(ops.busy("edge").isEmpty());
    }

    @Test
    void appliesAreSerialisedOnEdgeCaddyLock() throws Exception {
        var ex = l4Edge();
        var started = new java.util.concurrent.CountDownLatch(1);
        var finish = new java.util.concurrent.CountDownLatch(1);
        var slow = new RecordingExecutor().spaasCaddy(ROOT).when(c -> c.contains("caddy validate"), () -> {
            started.countDown();
            try {
                finish.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "", "");
        });
        Thread t = Thread.ofPlatform().start(() -> new CaddyApplier().apply(slow, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE,
                Map.of()));
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
        // pod RepoLockom se ne čeka: zauzeto, ništa se ne piše
        DeployResult r = net.slavus.spaas.change.RepoLock.run(() -> new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"),
                CADDYFILE, Map.of()));
        assertFalse(r.ok());
        assertTrue(r.error().startsWith(CaddyApplier.BUSY), r.error());
        assertTrue(ex.writes().isEmpty(), ex.writes().toString());
        finish.countDown();
        t.join(10_000);
        // bez RepoLocka čeka i prolazi
        assertTrue(new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE, Map.of()).ok());
    }

    @Test
    void rollbackAlsoFailsRaisesCaddyDownAndWatcherRestartsWithBackoff() {
        int[] ups = {0};
        var ex = l4Edge().when(c -> c.contains(" up -d"), () -> {
            ups[0]++;
            return ups[0] <= 2 ? new ExecResult(1, "", "container caddy exited (1)") : new ExecResult(0, "", "");
        });
        java.time.Instant[] now = {java.time.Instant.parse("2026-11-10T10:00:00Z")};
        net.slavus.spaas.caddy.EdgeCaddyState.useClock(() -> now[0]);
        byte[] next = l4Caddyfile("tcp/:636");
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), next, Map.of());

        assertFalse(r.ok());
        assertTrue(r.error().contains("stari Caddy se nije pokrenuo"), r.error());
        assertTrue(net.slavus.spaas.caddy.EdgeCaddyState.attention().containsKey("caddy-down"),
                net.slavus.spaas.caddy.EdgeCaddyState.attention().toString());
        assertEquals(2, ups[0]);

        // watcher odmah: odgoda još traje, nema novog up
        assertFalse(new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), next, Map.of(), false).ok());
        assertEquals(2, ups[0]);
        // nakon odgode watcher pokreće trenutni compose (stari, vraćen) i Caddy radi
        now[0] = now[0].plus(java.time.Duration.ofMinutes(2));
        DeployResult again = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), OLD_CADDYFILE_GENERATED, Map.of(),
                false);
        assertEquals(3, ups[0], ex.commands().toString());
        assertTrue(again.ok(), again.error());
        assertFalse(net.slavus.spaas.caddy.EdgeCaddyState.attention().containsKey("caddy-down"));
    }

    /** Caddyfile bez L4 (isti skup portova kao vraćeni compose): poslije oporavka samo reload. */
    private static final byte[] OLD_CADDYFILE_GENERATED = ("{\n}\n\n" + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER
            + "\n").getBytes(StandardCharsets.UTF_8);

    @Test
    void rollbackRestoresConfFilesToo() {
        byte[] old = "header X old\n".getBytes(StandardCharsets.UTF_8);
        int[] ups = {0};
        var ex = l4Edge().seed(ROOT + "/conf/sites/a.caddy", old)
                .when(c -> c.contains(" up -d"), () -> ++ups[0] == 1 ? new ExecResult(1, "", "unhealthy")
                        : new ExecResult(0, "", ""));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"),
                Map.of("sites/a.caddy", "header X new\n".getBytes(StandardCharsets.UTF_8),
                        "b.caddy", "x\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(r.ok());
        assertArrayEquals(old, ex.read(ROOT + "/conf/sites/a.caddy").orElseThrow());
        assertTrue(ex.commands().contains("rm -f /srv/spaas/caddy/conf/b.caddy"), ex.commands().toString());
    }

    @Test
    void portBindFailureMarksOnlyThatListenerUnbindable() {
        int[] ups = {0};
        var ex = l4Edge().when(c -> c.contains(" up -d"), () -> ++ups[0] == 1
                ? new ExecResult(1, "", "Error response from daemon: driver failed programming external connectivity:"
                        + " Bind for 0.0.0.0:636 failed: port is already allocated")
                : new ExecResult(0, "", ""));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636", "udp/:53"),
                Map.of());
        assertFalse(r.ok());
        assertEquals(java.util.Set.of("636/tcp"), net.slavus.spaas.caddy.EdgeCaddyState.unbindable().keySet());
        net.slavus.spaas.caddy.EdgeCaddyState.retry(java.util.Set.of("636/tcp"));
        assertTrue(net.slavus.spaas.caddy.EdgeCaddyState.unbindable().isEmpty());
    }

    @Test
    void portChangeWithoutCurrentCaddyfileIsRefused() {
        var ex = new RecordingExecutor().seed(ROOT + "/compose.yml", compose(net.slavus.spaas.SpaasImages.caddy()));
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), l4Caddyfile("tcp/:636"), Map.of());
        assertFalse(r.ok());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(" up -d") || c.startsWith("mv ")),
                ex.commands().toString());
        assertTrue(ex.writes().stream().noneMatch(w -> w.path().endsWith("compose.yml")));
    }

    @Test
    void confFileOutsideConfDirIsRejected() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy");
        DeployResult r = new CaddyApplier().apply(ex, "/srv/spaas", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), CADDYFILE,
                Map.of("../compose.yml", new byte[0]));

        assertFalse(r.ok());
        assertTrue(ex.writes().isEmpty());
    }

    // ---------------------------------------------------------------- validate (ručni dio, Postavke → Caddy)

    private static final String VALIDATE = "exec -T caddy sh -c";

    private static String validateDir(RecordingExecutor ex) {
        String cmd = ex.commands().stream().filter(c -> c.contains(VALIDATE)).findFirst().orElseThrow();
        return cmd.replaceAll(".*--config /etc/caddy/(\\.spaas-validate-[0-9a-f]+)/Caddyfile.*", "$1");
    }

    @Test
    void validateCopiesFilesSweepsStaleDirsAndCleansUp() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy");
        byte[] binary = {(byte) 0xff, (byte) 0xfe, 'i', 'm', 'p', 'o', 'r', 't', ' ', '/', 'e', 't', 'c', '/'};
        byte[] imports = "import /etc/caddy/sites/*.caddy\n".getBytes(StandardCharsets.UTF_8);

        CaddyApplier.Validation v = new CaddyApplier().validate(ex, "/srv/spaas", "caddy", imports,
                Map.of("sites/a.bin", binary));

        assertEquals(CaddyApplier.ValidationKind.VALID, v.kind(), String.valueOf(v.message()));
        List<String> cmds = ex.commands();
        assertEquals("find /srv/spaas/caddy/conf -mindepth 1 -maxdepth 1 -type d -name '.spaas-validate-*' -mmin +10"
                + " -exec rm -rf {} +", cmds.get(0), "ostaci ranijih provjera brišu se prvi");
        String dir = validateDir(ex);
        String host = "/srv/spaas/caddy/conf/" + dir;
        // datoteka koja nije UTF-8 ide bajt po bajt (bez preusmjeravanja importa)
        assertArrayEquals(binary, ex.writes().stream().filter(w -> w.path().equals(host + "/sites/a.bin"))
                .findFirst().orElseThrow().content());
        assertEquals("import /etc/caddy/" + dir + "/sites/*.caddy\n", new String(ex.writes().stream()
                .filter(w -> w.path().equals(host + "/Caddyfile")).findFirst().orElseThrow().content(),
                StandardCharsets.UTF_8));
        assertEquals("rm -rf " + host, cmds.get(cmds.size() - 1));
        assertTrue(ex.writes().stream().noneMatch(w -> w.path().equals("/srv/spaas/caddy/conf/Caddyfile")),
                "aktivna konfiguracija se ne dira");
    }

    @Test
    void validateUnsafeConfNameIsUnavailableWithoutTouchingEdge() {
        var ex = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy");
        for (String bad : List.of("../x.caddy", "a/../../x", "/etc/passwd", "Caddyfile", "a//b")) {
            CaddyApplier.Validation v = new CaddyApplier().validate(ex, "/srv/spaas", "caddy", CADDYFILE,
                    Map.of(bad, CADDYFILE));
            assertEquals(CaddyApplier.ValidationKind.UNAVAILABLE, v.kind(), bad);
            assertTrue(v.message().contains(bad), v.message());
        }
        assertTrue(ex.commands().isEmpty() && ex.writes().isEmpty(), ex.events().toString());
    }

    @Test
    void validateOnlyCaddyRejectionIsInvalid() {
        // Caddy se pokrenuo i odbio konfiguraciju
        var rejected = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy").when(c -> c.contains(VALIDATE),
                () -> new ExecResult(1, CaddyApplier.VALIDATE_RAN + "\n",
                        "Error: /etc/caddy/.spaas-validate-00aa/Caddyfile:2: unrecognized directive: bogus"));
        CaddyApplier.Validation invalid = new CaddyApplier().validate(rejected, "/srv/spaas", "caddy", CADDYFILE,
                Map.of());
        assertEquals(CaddyApplier.ValidationKind.INVALID, invalid.kind());
        assertEquals("Error: Caddyfile:2: unrecognized directive: bogus", invalid.message());

        // kontejner ne radi: compose exec ne pokreće ništa u kontejneru
        var down = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy").when(c -> c.contains(VALIDATE),
                () -> new ExecResult(1, "", "service \"caddy\" is not running"));
        CaddyApplier.Validation unavailable = new CaddyApplier().validate(down, "/srv/spaas", "caddy", CADDYFILE,
                Map.of());
        assertEquals(CaddyApplier.ValidationKind.UNAVAILABLE, unavailable.kind());
        assertTrue(unavailable.message().contains("is not running"), unavailable.message());

        // privremeni direktorij nije stvoren
        var mkdir = new RecordingExecutor().spaasCaddy("/srv/spaas/caddy").when(c -> c.startsWith("mkdir -p "),
                () -> new ExecResult(1, "", "Permission denied"));
        CaddyApplier.Validation noDir = new CaddyApplier().validate(mkdir, "/srv/spaas", "caddy", CADDYFILE,
                Map.of());
        assertEquals(CaddyApplier.ValidationKind.UNAVAILABLE, noDir.kind());
        assertTrue(mkdir.commands().stream().noneMatch(c -> c.contains(VALIDATE)), mkdir.commands().toString());

        // Caddy nije preuzet
        CaddyApplier.Validation notTaken = new CaddyApplier().validate(new RecordingExecutor(), "/srv/spaas",
                "caddy", CADDYFILE, Map.of());
        assertEquals(CaddyApplier.ValidationKind.UNAVAILABLE, notTaken.kind());
        assertTrue(notTaken.message().startsWith(CaddyApplier.NOT_TAKEN_OVER), notTaken.message());
    }

    /** Brišu se samo vrijednosti od barem 4 znaka (kraće, npr. regija, nisu tajne), dulje prve. */
    @Test
    void redactSkipsShortValues() {
        String log = "token abcdef12 u eu regiji eu; ključ abcdef1234";
        assertEquals("token *** u eu regiji eu; ključ ***",
                CaddyApplier.redact(log, List.of("eu", "abcdef12", "abcdef1234", "")));
        assertEquals("x", CaddyApplier.redact("x", List.of("x", "abc")));
        assertNull(CaddyApplier.redact(null, List.of("abcd")));
    }
}
