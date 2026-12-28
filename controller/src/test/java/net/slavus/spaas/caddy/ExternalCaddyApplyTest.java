package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.FakeUserCaddy;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Primjena ruta na korisnikov Caddy: samo datoteke u {@code spaas/}, a neuspjeh vraća prijašnje. */
class ExternalCaddyApplyTest {

    private static final CaddyTarget TARGET = new CaddyTarget("caddy", FakeUserCaddy.NAME, "edge");
    private static final String DIR = FakeUserCaddy.CONF + "/spaas/";

    private final FakeUserCaddy user = new FakeUserCaddy().enabled();

    @BeforeEach
    @AfterEach
    void reset() {
        EdgeCaddyState.reset();
    }

    private static byte[] sites(String... domains) {
        StringBuilder sb = new StringBuilder(new String(CaddyfileRenderer.emptyExternal(), StandardCharsets.UTF_8));
        for (String d : domains) sb.append("\n").append(d).append(" {\n\treverse_proxy x-web-1:80\n}\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private DeployResult apply(byte[] sites) {
        return new CaddyApplier().apply(user.ex, "n1", "/apps", TARGET, sites, Map.of("ostalo", new byte[] {1}), true);
    }

    @Test
    void writesOnlyInsideSpaasDir() {
        DeployResult r = apply(sites("a.test.local"));
        assertTrue(r.ok(), r.error());
        assertEquals("", r.error());
        assertEquals(List.of("a.test.local"), user.spaasDomains());
        assertTrue(user.loaded.contains("a.test.local"));
        assertFalse(user.ex.writes().isEmpty());
        user.ex.writes().forEach(w -> assertTrue(w.path().startsWith(DIR), w.path()));
        for (String c : user.ex.commands()) {
            for (String no : List.of("docker compose", "restart", "docker stop", "docker rm", "up -d", "docker kill")) {
                assertFalse(c.contains(no), c);
            }
        }
        assertEquals(Map.of("sites.caddy", CaddyApplier.sha256(user.file("sites.caddy")), "global.caddy",
                CaddyApplier.sha256(user.file("global.caddy"))), r.applied());
    }

    @Test
    void failedValidateRestoresFiles() {
        assertTrue(apply(sites("a.test.local")).ok());
        byte[] before = user.file("sites.caddy");
        String loaded = user.loaded;
        DeployResult r = apply(sites("a.test.local", FakeUserCaddy.BROKEN));
        assertFalse(r.ok());
        assertTrue(r.error().contains("spaas/sites.caddy") && r.error().contains("3"), r.error());
        assertFalse(r.error().contains("tvom Caddyfileu"), r.error());
        assertArrayEquals(before, user.file("sites.caddy"));
        assertEquals(loaded, user.loaded);
        assertTrue(EdgeCaddyState.attention().containsKey("caddy-external"));
        assertTrue(apply(sites("a.test.local")).ok());
        assertFalse(EdgeCaddyState.attention().containsKey("caddy-external"));
    }

    @Test
    void failedReloadRestoresFiles() {
        byte[] before = user.file("sites.caddy");
        user.reloadFails = true;
        DeployResult r = apply(sites("a.test.local"));
        assertFalse(r.ok());
        assertArrayEquals(before, user.file("sites.caddy"));
    }

    @Test
    void newFilesAreRemovedWhenTheyDidNotExist() {
        user.ex.remove(DIR + "sites.caddy").remove(DIR + "global.caddy");
        user.reloadFails = true;
        assertFalse(apply(sites("a.test.local")).ok());
        // import datoteke koje nema ruši korisnikov Caddy: ostaje prazna datoteka, a ne nikakva
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), user.file("sites.caddy"));
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), user.file("global.caddy"));
    }

    @Test
    void userErrorIsNamedAsUsers() {
        byte[] before = user.file("sites.caddy");
        user.userError = "/etc/caddy/Caddyfile:7";
        DeployResult r = apply(sites("a.test.local"));
        assertFalse(r.ok());
        assertTrue(r.error().startsWith("Greška je u tvom Caddyfileu"), r.error());
        assertTrue(r.error().contains("Caddyfile") && r.error().contains("7"), r.error());
        assertArrayEquals(before, user.file("sites.caddy"));
    }

    @Test
    void userSiteAddedLaterDropsOnlyThatRoute() {
        assertTrue(apply(sites("a.test.local", "b.test.local", "c.test.local")).ok());
        user.sites.add("B.test.local");
        DeployResult r = apply(sites("a.test.local", "b.test.local", "c.test.local"));
        assertTrue(r.ok(), r.error());
        assertTrue(r.error().contains("b.test.local"), r.error());
        assertEquals(List.of("a.test.local", "c.test.local"), user.spaasDomains());
        assertEquals(Set.of("b.test.local"), EdgeCaddyState.userDomains());
        assertTrue(EdgeCaddyState.attention().containsKey("caddy-user-domain:b.test.local"));
        assertEquals(CaddyApplier.sha256(user.file("sites.caddy")), r.applied().get("sites.caddy"));
        // korisnikov vlastiti reload opet prolazi
        assertTrue(user.ex.exec("docker exec moj-caddy caddy reload --x", java.time.Duration.ofSeconds(1)).ok());
    }

    @Test
    void leftoverInvalidFileIsReplaced() {
        user.ex.seed(DIR + "sites.caddy", (FakeUserCaddy.BROKEN + "\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(apply(sites("a.test.local")).ok());
        assertEquals(List.of("a.test.local"), user.spaasDomains());
        // neispravan ostatak i neispravna nova datoteka: korisnikov Caddy mora moći krenuti
        user.ex.seed(DIR + "sites.caddy", (FakeUserCaddy.BROKEN + "\n").getBytes(StandardCharsets.UTF_8));
        DeployResult r = apply(sites(FakeUserCaddy.BROKEN));
        assertFalse(r.ok());
        assertFalse(r.error().contains("tvom Caddyfileu"), r.error());
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), user.file("sites.caddy"));
    }

    @Test
    void unmetConditionBlocksWithoutWriting() {
        for (Runnable breakIt : List.<Runnable>of(() -> user.networks = List.of("druga"), () -> user.running = false,
                () -> user.mounts = "[]", () -> user.exists = false)) {
            FakeUserCaddy u = user;
            u.networks = List.of("edge");
            u.running = true;
            u.exists = true;
            breakIt.run();
            u.ex.events().clear();
            DeployResult r = apply(sites("a.test.local"));
            assertFalse(r.ok());
            assertFalse(r.error().isBlank());
            assertEquals(List.of(), u.ex.writes());
            assertTrue(EdgeCaddyState.attention().get("caddy-external").contains(r.error()));
        }
    }

    @Test
    void missingNetworkBlocksWithoutWriting() {
        user.networks = List.of("druga");
        DeployResult r = apply(sites("a.test.local"));
        assertFalse(r.ok());
        assertTrue(r.error().contains("edge"), r.error());
        assertEquals(List.of(), user.ex.writes());
    }

    @Test
    void refusedDirectoryWritesNothing() {
        RecordingExecutor ex = new RecordingExecutor().when(c -> c.startsWith("op="), () -> new ExecResult(45, "", ""));
        FakeUserCaddy u = new FakeUserCaddy(ex).enabled();
        DeployResult r = new CaddyApplier().apply(u.ex, "n1", "/apps", TARGET, sites("a.test.local"), Map.of(), true);
        assertFalse(r.ok());
        assertEquals(List.of(), u.ex.writes());
        assertTrue(u.ex.commands().stream().noneMatch(c -> c.contains("caddy reload")));
    }

    @Test
    void proxySecretIsPrivateToTheCaddyUser() throws Exception {
        var field = net.slavus.spaas.auth.ProxySecret.class.getDeclaredField("forCaddy");
        field.setAccessible(true);
        Object before = field.get(null);
        field.set(null, "s3cr3t-proxy".getBytes(StandardCharsets.UTF_8));
        try {
            DeployResult r = apply(sites("a.test.local"));
            assertTrue(r.ok(), r.error());
            assertEquals("s3cr3t-proxy", new String(user.file("proxy.secret"), StandardCharsets.UTF_8));
            assertEquals("0600", user.ex.writes().stream().filter(w -> w.path().equals(DIR + "proxy.secret"))
                    .findFirst().orElseThrow().mode());
            assertTrue(user.ex.commands().stream().anyMatch(c -> c.contains("name=proxy.secret mode=0600 uid=1000 ")));
            assertTrue(user.ex.commands().stream().noneMatch(c -> c.contains("s3cr3t")));
            assertFalse(r.log().contains("s3cr3t"));
        } finally {
            field.set(null, before);
        }
    }

    @Test
    void foreignContentIsNeverWrittenBack() {
        // npr. datoteka gatewaya podmetnuta u spaas/ iz kontejnera
        user.ex.seed(DIR + "sites.caddy", "root:$6$hash:1::\n".getBytes(StandardCharsets.UTF_8));
        user.userError = "/etc/caddy/Caddyfile:7";
        assertFalse(apply(sites("a.test.local")).ok());
        assertTrue(user.ex.writes().stream().noneMatch(w -> new String(w.content(), StandardCharsets.UTF_8)
                .contains("hash")));
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), user.file("sites.caddy"));
    }

    @Test
    void duplicateInUserFileKeepsSpaasRoutes() {
        assertTrue(apply(sites("a.test.local", "b.test.local")).ok());
        user.sites.addAll(List.of("x.example.hr", "x.example.hr"));
        DeployResult r = apply(sites("a.test.local", "b.test.local", "c.test.local"));
        assertFalse(r.ok());
        assertTrue(r.error().startsWith("Greška je u tvom Caddyfileu"), r.error());
        assertEquals(List.of("a.test.local", "b.test.local"), user.spaasDomains());
        assertEquals(Set.of(), EdgeCaddyState.userDomains());
    }

    @Test
    void conflictInOldFilesDropsOnlyThatSite() {
        assertTrue(apply(sites("a.test.local", "b.test.local")).ok());
        user.sites.add("b.test.local");
        DeployResult r = apply(sites("a.test.local", FakeUserCaddy.BROKEN));
        assertFalse(r.ok());
        assertEquals(List.of("a.test.local"), user.spaasDomains());
    }

    @Test
    void failedReloadDoesNotRestoreTheConflict() {
        assertTrue(apply(sites("a.test.local", "b.test.local")).ok());
        user.sites.add("b.test.local");
        user.reloadFails = true;
        assertFalse(apply(sites("a.test.local", "b.test.local", "c.test.local")).ok());
        assertEquals(List.of("a.test.local"), user.spaasDomains());
    }

    @Test
    void droppedConnectionIsRepairedByTheNextApply() {
        assertTrue(apply(sites("a.test.local")).ok());
        user.beforeValidate = () -> {
            user.dropWrites = true;
            throw new IllegalStateException("veza prekinuta");
        };
        DeployResult r = apply(sites("a.test.local", "b.test.local"));
        assertFalse(r.ok());
        assertTrue(r.error().contains("vraćanje prijašnjih datoteka nije uspjelo"), r.error());
        user.beforeValidate = () -> {};
        user.dropWrites = false;
        assertTrue(apply(sites("a.test.local", "b.test.local")).ok());
        assertEquals(List.of("a.test.local", "b.test.local"), user.spaasDomains());
    }

    @Test
    void logHasNoCaddyOutput() {
        user.userError = "/etc/caddy/Caddyfile:7";
        DeployResult bad = apply(sites("a.test.local"));
        user.userError = null;
        DeployResult good = apply(sites("a.test.local"));
        for (DeployResult r : List.of(bad, good)) {
            assertFalse((r.log() + r.error()).contains(FakeUserCaddy.SECRET), r.log() + r.error());
            assertFalse(r.log().contains("\"apps\""), r.log());
        }
        assertTrue(EdgeCaddyState.attention().values().stream().noneMatch(m -> m.contains(FakeUserCaddy.SECRET)));
    }

    @Test
    void managedCommandsAreUnchanged() {
        RecordingExecutor ex = new RecordingExecutor().spaasCaddy("/apps/caddy");
        byte[] file = "{\n}\n".getBytes(StandardCharsets.UTF_8);
        assertTrue(new CaddyApplier().apply(ex, "n1", "/apps", CaddyTarget.managed("caddy"), file, Map.of(), true)
                .ok());
        String compose = "docker compose -f /apps/caddy/compose.yml exec -T caddy caddy ";
        assertEquals(List.of(compose + "validate --config /etc/caddy/Caddyfile.new --adapter caddyfile",
                "mv /apps/caddy/conf/Caddyfile.new /apps/caddy/conf/Caddyfile",
                compose + "reload --config /etc/caddy/Caddyfile --adapter caddyfile"), ex.commands());
        assertEquals(List.of("/apps/caddy/conf/Caddyfile.new"),
                ex.writes().stream().map(RecordingExecutor.Event::path).toList());
    }
}
