package net.slavus.spaas.setup;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.stream.Stream;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.TestKeys;
import net.slavus.spaas.repo.GitRemoteCheck;
import net.slavus.spaas.repo.GitStoreProducer;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Način postavljanja ({@code /api/setup}): kontroler bez repoa, jednokratni token, samo kroz SSH tunel. Vlastita baza i
 * stanje (lozinka admina iz čarobnjaka ne smije dirati zajedničku testnu bazu).
 */
@QuarkusTest
@TestProfile(SetupResourceTest.SetupMode.class)
class SetupResourceTest {

    static final Path ROOT = Path.of("target", "setup-test").toAbsolutePath();
    static final String TOKEN = "Zr3kq0lU8rB9_eP2w-QmVtYxN4cH7aJdLs6fGiK1oT0";
    static final String HEADER = "X-Spaas-Setup-Token";
    static final String DNS_SECRET = "tajna-dns-postavljanje-41c9e";
    static final String ADMIN_PASSWORD = "Admin-lozinka-postavljanja-77";

    public static class SetupMode implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            deleteTree(ROOT);
            try {
                // ključ kontrolera kao da ga je stvorio install.sh (keygen); generiranje kroz MINA u Quarkusu bi
                // registriralo EdDSA provider iz Quarkusova classloadera (testsupport/TestKeys)
                Files.createDirectories(ROOT.resolve("keys"));
                Files.writeString(ROOT.resolve("keys/id_ed25519"), TestKeys.PRIVATE);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return Map.ofEntries(
                    Map.entry("spaas.repo-url", ""),
                    Map.entry("spaas.admin-password", ""),
                    Map.entry("spaas.state-dir", ROOT.resolve("state").toString()),
                    Map.entry("spaas.keys-dir", ROOT.resolve("keys").toString()),
                    Map.entry("quarkus.datasource.jdbc.url", "jdbc:sqlite:" + ROOT.resolve("spaas.db")),
                    Map.entry("quarkus.datasource.metricsdb.jdbc.url", "jdbc:sqlite:" + ROOT.resolve("metrics.db")),
                    Map.entry("spaas.setup.token", TOKEN),
                    Map.entry("spaas.setup.exit", "false"),
                    // otisci host ključeva edgea koje je install.sh pročitao iz /etc/ssh (bez TOFU-a)
                    Map.entry("spaas.setup.edge-hostkeys", EDGE_FINGERPRINT + ",SHA256:drugi-kljuc-hosta"),
                    // javna adresa edgea koju je install.sh prepoznao (izvor zadane rute); čarobnjak je nudi
                    Map.entry("spaas.setup.public-address", "198.51.100.20"));
        }
    }

    @InjectMock
    NodeExecutors executors;

    @Inject
    SetupState state;

    @Inject
    SetupService service;

    @Inject
    SetupResource resource;

    @Inject
    Audit audit;

    @Inject
    net.slavus.spaas.auth.UserStore users;

    static final String EDGE_FINGERPRINT = "SHA256:edge-otisak-test";

    RecordingExecutor edge;
    Path bare;

    @BeforeEach
    void setUp() throws Exception {
        state.resetForTests();
        resource.resetLimitForTests();
        edge = new RecordingExecutor().seed("/apps/caddy/compose.yml", RecordingExecutor.SPAAS_CADDY_COMPOSE);
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(edge);
        service.hostKeys = (h, p) -> new SetupService.HostKey(TestKeys.PUBLIC, EDGE_FINGERPRINT);
        service.remoteCheck = SetupService.REAL_REMOTE_CHECK;
        bare = ROOT.resolve("remote-" + System.nanoTime() + ".git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
    }

    @AfterEach
    void tearDown() {
        state.resetForTests();
        resource.resetLimitForTests();
    }

    private RequestSpecification api() {
        return given().header(HEADER, TOKEN).contentType(ContentType.JSON);
    }

    private Map<String, Object> request() {
        Map<String, Object> b = new HashMap<>();
        b.put("baseDomain", "apps.example.hr");
        b.put("acmeEmail", "admin@example.hr");
        b.put("tls", "dns");
        b.put("dnsProvider", "hetzner");
        b.put("dnsValues", Map.of("DNS_API_TOKEN", DNS_SECRET));
        b.put("repo", bare.toUri().toString());
        b.put("repoHostKey", null);
        b.put("adminPassword", ADMIN_PASSWORD);
        b.put("language", "en");
        b.put("publicAddress", "203.0.113.10");
        return b;
    }

    @Test
    void infoWithTokenAndPublicSetupRequired() {
        given().get("/api/public").then().statusCode(200).body("setupRequired", equalTo(true));
        api().get("/api/setup").then().statusCode(200)
                .body("sshPublicKey", notNullValue())
                .body("basePath", equalTo("/apps"))
                .body("edgeAddress", equalTo("host.docker.internal"))
                .body("dnsProviders.id", org.hamcrest.Matchers.hasItem("hetzner"));
        // ključ koji je stvorio install.sh (keygen)
        String key = api().get("/api/setup").then().statusCode(200).extract().path("sshPublicKey");
        assertEquals(TestKeys.PUBLIC, key);
    }

    @Test
    void setupModeIsReady() {
        given().get("/q/health/ready").then().statusCode(200);
    }

    @Test
    void notFoundWhenConfigured() throws Exception {
        Files.createDirectories(ROOT.resolve("state"));
        Files.writeString(ROOT.resolve("state/setup.done"), "");
        api().get("/api/setup").then().statusCode(404);
        api().body(Map.of("repo", "ssh://git@example.com/x.git")).post("/api/setup/repo-probe").then().statusCode(404);
        api().body(request()).post("/api/setup").then().statusCode(404);
        given().get("/api/public").then().statusCode(200).body("setupRequired", equalTo(false));

        state.resetForTests();
        Files.writeString(ROOT.resolve("state").resolve(GitStoreProducer.REPO_URL_FILE), "ssh://git@h/r.git\n");
        api().get("/api/setup").then().statusCode(404);
    }

    @Test
    void wrongToken401() {
        String noHeader = given().get("/api/setup").then().statusCode(401)
                .body("code", equalTo("SETUP_TOKEN_INVALID")).extract().asString();
        String wrong = given().header(HEADER, TOKEN.substring(1) + "x").get("/api/setup").then().statusCode(401)
                .body("code", equalTo("SETUP_TOKEN_INVALID")).extract().asString();
        given().header(HEADER, TOKEN).contentType(ContentType.JSON).body(request())
                .header(HEADER, "kriv").post("/api/setup").then().statusCode(401);
        assertFalse(noHeader.contains(TOKEN) || wrong.contains(TOKEN));
        assertFalse(Files.exists(ROOT.resolve("state/setup.done")));
    }

    /** Setup nikad kroz proxy (Caddy dodaje X-Forwarded-For): samo SSH tunel na 127.0.0.1:8080. */
    @Test
    void viaProxyNotFound() {
        api().header("X-Forwarded-For", "203.0.113.9").get("/api/setup").then().statusCode(404);
        api().header("X-Spaas-Proxy", "x").get("/api/setup").then().statusCode(404);
    }

    /** Ograničenje broji samo pogrešne tokene: normalan rad čarobnjaka (ponovna učitavanja, probe) ne dobiva 429. */
    @Test
    void validRequestsNotRateLimited() {
        for (int i = 0; i < SetupResource.MAX_PER_MINUTE + 3; i++) {
            api().get("/api/setup").then().statusCode(200);
        }
    }

    /** Edge s ključem kojeg nema među otiscima iz /etc/ssh: ništa se ne zapisuje (bez TOFU-a). */
    @Test
    void edgeHostKeyMismatch422() throws Exception {
        service.hostKeys = (h, p) -> new SetupService.HostKey(TestKeys.PUBLIC, "SHA256:tudji-kljuc");

        api().body(request()).post("/api/setup").then().statusCode(422)
                .body("violations[0].code", equalTo("NODE_HOST_KEY_MISMATCH"));

        assertTrue(edge.events().isEmpty(), String.valueOf(edge.events()));
        assertFalse(Files.exists(ROOT.resolve("state/setup.done")));
        try (Git g = Git.open(bare.toFile())) {
            assertTrue(g.getRepository().resolve("HEAD") == null, "repo mora ostati prazan");
        }
    }

    @Test
    void secondSetupWhileRunning409() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        service.remoteCheck = (workDir, url, sshKey, hostKey, allowFile) -> {
            entered.countDown();
            try {
                release.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new GitRemoteCheck.Result(false, false, false, false, true, "Auth fail");
        };
        var first = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> api().body(request()).post("/api/setup").statusCode());
        assertTrue(entered.await(30, java.util.concurrent.TimeUnit.SECONDS));
        try {
            api().body(request()).post("/api/setup").then().statusCode(409).body("code", equalTo("SETUP_RUNNING"));
        } finally {
            release.countDown();
        }
        assertEquals(422, first.get(30, java.util.concurrent.TimeUnit.SECONDS));
    }

    /** Svaki proces ima svoj bootId: GUI nakon postavljanja čeka novi proces, ne odgovor starog. */
    @Test
    void publicHasStableBootId() {
        String a = given().get("/api/public").then().statusCode(200).extract().path("bootId");
        String b = given().get("/api/public").then().statusCode(200).extract().path("bootId");
        assertNotNull(a);
        assertEquals(a, b);
    }

    @Test
    void rateLimited429() {
        for (int i = 0; i < SetupResource.MAX_PER_MINUTE; i++) {
            given().header(HEADER, "kriv-" + i).get("/api/setup").then().statusCode(401);
        }
        given().header(HEADER, TOKEN).get("/api/setup").then().statusCode(429)
                .header("Retry-After", notNullValue()).body("code", equalTo("SETUP_RATE_LIMITED"));
    }

    @Test
    void repoProbeReturnsFingerprint() {
        List<String> probed = new ArrayList<>();
        service.hostKeys = (h, p) -> {
            probed.add(h + ":" + p);
            return new SetupService.HostKey(TestKeys.PUBLIC, "SHA256:git-otisak");
        };
        api().body(Map.of("repo", "git@git.example.hr:infra/klaster.git")).post("/api/setup/repo-probe")
                .then().statusCode(200)
                .body("fingerprint", equalTo("SHA256:git-otisak"))
                .body("hostKey", equalTo(TestKeys.PUBLIC))
                .body("reachable", org.hamcrest.Matchers.nullValue());
        assertEquals(List.of("git.example.hr:22"), probed);
        // ništa se ne pamti: known_hosts kontrolera ostaje bez ključa dok se postavljanje ne potvrdi
        assertFalse(Files.exists(ROOT.resolve("keys/known_hosts")));

        api().body(Map.of("repo", "https://github.com/x/y.git")).post("/api/setup/repo-probe").then().statusCode(422)
                .body("violations[0].code", equalTo("REMOTE_URL_INVALID"));
    }

    @Test
    void setupWritesRepoUrlEdgeFilesAndPassword() throws Exception {
        ExtractableResponse<Response> r = api().body(request()).post("/api/setup").then().statusCode(202)
                .body("restart", equalTo(true)).body("caddy", equalTo("started")).extract();
        assertNotNull(r);

        Path repoUrl = ROOT.resolve("state").resolve(GitStoreProducer.REPO_URL_FILE);
        assertEquals(bare.toUri().toString(), Files.readString(repoUrl).strip());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(repoUrl)));
        assertTrue(Files.exists(ROOT.resolve("state/setup.done")));

        // repo: klaster s jezikom iz čarobnjaka i edge s probanim ključem
        Path clone = ROOT.resolve("check-" + System.nanoTime());
        try (Git g = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(clone.toFile()).call()) {
            String cluster = Files.readString(clone.resolve("cluster.yml"));
            assertTrue(cluster.contains("defaultLanguage: en"), cluster);
            assertTrue(cluster.contains("baseDomain: apps.example.hr"), cluster);
            String edgeYml = Files.readString(clone.resolve("nodes/gateway.yml"));
            assertTrue(edgeYml.contains("basePath: /apps"), edgeYml);
            // isti (provjereni) otisak kojim se čarobnjak spojio na edge
            assertTrue(edgeYml.contains("hostKey: " + EDGE_FINGERPRINT), edgeYml);
            // SSH iz kontrolera ide na host kontejnera, a ostali nodeovi edge dosežu na javnoj adresi (wg endpoint)
            assertTrue(edgeYml.contains("address: host.docker.internal"), edgeYml);
            assertTrue(edgeYml.contains("publicAddress: 203.0.113.10"), edgeYml);
        }

        // edge: .env Caddyja (0600) s DNS varijablom, početni Caddyfile, pa compose up
        RecordingExecutor.Event env = edge.events().stream()
                .filter(e -> e.isWrite() && e.path().equals("/apps/caddy/.env")).findFirst().orElseThrow();
        assertEquals("0600", env.mode());
        String envText = new String(env.content(), StandardCharsets.UTF_8);
        assertTrue(envText.contains("DNS_API_TOKEN='" + DNS_SECRET + "'"), envText);
        // prefiks registryja za ${SPAAS_IMAGES_PREFIX:-…} u compose.yml Caddyja, isti kao za kontroler i node
        assertTrue(envText.contains("SPAAS_IMAGES_PREFIX=" + net.slavus.spaas.SpaasImages.prefix() + "\n"), envText);
        assertTrue(edge.events().stream().anyMatch(e -> e.isWrite()
                && e.path().equals("/apps/caddy/conf/Caddyfile")
                && new String(e.content(), StandardCharsets.UTF_8).contains("*.apps.example.hr {")));
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("/apps/caddy/compose.yml") && c.contains(" up -d")),
                String.valueOf(edge.commands()));
        // token se briše iz /apps/spaas/.env (i stare /opt/spaas/.env), po imenu varijable, vrijednost nije u naredbi
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("SPAAS_SETUP_TOKEN") && c.contains("/apps/spaas/.env")
                && c.contains("/opt/spaas/.env")),
                String.valueOf(edge.commands()));

        // lozinka admina iz čarobnjaka (ulogu admin mu nakon restarta daje RbacBootstrap, kad repo postoji)
        assertTrue(net.slavus.spaas.auth.PasswordHasher.verify(ADMIN_PASSWORD.toCharArray(),
                users.passwordHash("admin").orElseThrow()));

        assertTrue(audit.query(null, null, null, null, 50).entries().stream().anyMatch(a -> a.action().equals(SetupService.AUDIT)),
                String.valueOf(audit.query(null, null, null, null, 50).entries()));
    }

    @Test
    void existingCaddyIsNotTouched() {
        // stari Caddy (ili ništa) u <base>/caddy: install.sh nije pripremio spaas Caddy, pa ga ni postavljanje ne dira
        edge.remove("/apps/caddy/compose.yml");
        edge.seed("/apps/caddy/compose.yml", "services:\n  caddy:\n    image: caddy:2\n".getBytes(StandardCharsets.UTF_8));

        api().body(request()).post("/api/setup").then().statusCode(202).body("caddy", equalTo("skipped"));

        assertTrue(edge.events().stream().noneMatch(e -> e.isWrite() && e.path().startsWith("/apps/caddy")),
                String.valueOf(edge.events()));
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains(" up -d")), String.valueOf(edge.commands()));
        assertTrue(Files.exists(ROOT.resolve("state/setup.done")));
    }

    @Test
    void repoAuthFailure422() {
        service.remoteCheck = (workDir, url, sshKey, hostKey, allowFile) -> new GitRemoteCheck.Result(false, false,
                false, false, true, "Auth fail");

        api().body(request()).post("/api/setup").then().statusCode(422)
                .body("violations[0].code", equalTo("REPO_AUTH"));

        assertFalse(Files.exists(ROOT.resolve("state/setup.done")));
        assertFalse(Files.exists(ROOT.resolve("state").resolve(GitStoreProducer.REPO_URL_FILE)));
        assertTrue(edge.events().isEmpty(), String.valueOf(edge.events()));
        // token i dalje vrijedi: deploy ključ se doda pa se ponovi
        api().get("/api/setup").then().statusCode(200);
    }

    @Test
    void sshRepoNeedsConfirmedHostKey() {
        Map<String, Object> b = request();
        b.put("repo", "git@git.example.hr:infra/klaster.git");
        b.put("repoHostKey", null);
        api().body(b).post("/api/setup").then().statusCode(422)
                .body("violations[0].code", equalTo("REMOTE_HOST_KEY_INVALID"));
    }

    @Test
    void invalidInputRejectedBeforeAnything() throws Exception {
        Map<String, Object> b = request();
        b.put("adminPassword", "kratka");
        api().body(b).post("/api/setup").then().statusCode(422).body("violations[0].code", equalTo("PASSWORD_TOO_SHORT"));
        b = request();
        b.put("language", "xx");
        api().body(b).post("/api/setup").then().statusCode(422).body("violations[0].code", equalTo("LANG_UNKNOWN"));
        b = request();
        b.put("dnsValues", Map.of());
        api().body(b).post("/api/setup").then().statusCode(422).body("violations[0].code", equalTo("DNS_VALUES_INVALID"));
        for (String bad : java.util.Arrays.asList(null, "", "host.docker.internal", "127.0.0.1", "edge:51820")) {
            b = request();
            b.put("publicAddress", bad);
            api().body(b).post("/api/setup").then().statusCode(422)
                    .body("violations[0].code", equalTo("PUBLIC_ADDRESS_INVALID"));
        }
        assertTrue(edge.events().isEmpty());
        try (Git g = Git.open(bare.toFile())) {
            assertTrue(g.getRepository().resolve("HEAD") == null, "repo mora ostati prazan");
        }
    }

    @Test
    void tokenSingleUse() {
        api().body(request()).post("/api/setup").then().statusCode(202);

        api().get("/api/setup").then().statusCode(404);
        api().body(request()).post("/api/setup").then().statusCode(404);
        given().get("/api/public").then().statusCode(200).body("setupRequired", equalTo(false));
    }

    @Test
    void dnsValuesNeverInAuditOrLog() throws Exception {
        List<String> logs = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord r) {
                logs.add(String.valueOf(r.getMessage()) + " " + java.util.Arrays.toString(r.getParameters())
                        + " " + (r.getThrown() == null ? "" : String.valueOf(r.getThrown())));
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        root.addHandler(capture);
        String body;
        try {
            body = api().body(request()).post("/api/setup").then().statusCode(202).extract().asString();
        } finally {
            root.removeHandler(capture);
        }
        for (String secret : List.of(DNS_SECRET, ADMIN_PASSWORD, TOKEN)) {
            assertFalse(body.contains(secret), body);
            assertFalse(String.join("\n", logs).contains(secret), String.join("\n", logs));
            assertFalse(String.valueOf(audit.query(null, null, null, null, 50).entries()).contains(secret), String.valueOf(audit.query(null, null, null, null, 50).entries()));
            for (String c : edge.commands()) assertFalse(c.contains(secret), c);
        }
        Path clone = ROOT.resolve("check-" + System.nanoTime());
        try (Git g = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(clone.toFile()).call();
                Stream<Path> files = Files.walk(clone)) {
            for (Path f : files.filter(Files::isRegularFile).filter(p -> !p.toString().contains("/.git/")).toList()) {
                String text = Files.readString(f, StandardCharsets.ISO_8859_1);
                assertFalse(text.contains(DNS_SECRET) || text.contains(ADMIN_PASSWORD), f.toString());
            }
        }
    }

    @Test
    void caddyStartFailureStillCompletes() {
        edge.when(c -> c.contains(" up -d"), () -> new ExecResult(1, "", "port 443 je zauzet"));

        api().body(request()).post("/api/setup").then().statusCode(202).body("caddy", equalTo("failed"))
                .body("caddyError", org.hamcrest.Matchers.containsString("443"));
        assertTrue(Files.exists(ROOT.resolve("state/setup.done")));
    }

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
