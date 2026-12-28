package net.slavus.spaas.system;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import net.slavus.spaas.api.ApiTestResource;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import net.slavus.spaas.upgrade.TagCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Nadogradnja samog spaasa ({@code /api/system/upgrade}): tagovi iz predmemorije, blokade plana i posao (pull i labela
 * formata, portovi, backup, zapis, pomoćni kontejner). Edge je lažni izvršitelj; kontroler u testu je
 * {@code 0.9.0} ({@code %test.spaas.version}).
 */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class SelfUpgradeServiceTest {

    static final String REPO = "ghcr.io/slavus/spaas-controller";
    static final String TO = REPO + ":0.9.1";
    static final String TO_ID = "sha256:" + "b".repeat(64);

    @InjectMock
    NodeExecutors executors;

    @Inject
    TagCache tags;

    @Inject
    JobService jobs;

    @Inject
    GitStore git;

    @Inject
    UserStore users;

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.state-dir")
    String stateDir;

    Path STATE;

    String token;
    RecordingExecutor edge;
    /** Stanje u trenutku pokretanja pomoćnog kontejnera: postoji li backup baze, ključeva i zapis. */
    final List<String> atHelper = new ArrayList<>();
    String repoFormatLabel = "2";
    /** Izlaz {@code docker run} pomoćnog kontejnera. */
    int helperExit = 0;
    /** Pri pokretanju pomoćnog kontejnera zapis postaje direktorij (zapis failed tada baca, npr. pun disk). */
    boolean breakMarkerAtHelper = false;

    @BeforeEach
    void setUp() throws Exception {
        STATE = Path.of(stateDir);
        clean();
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
        tags.store(REPO, new TagList.Ok(
                List.of("0.8.0", "0.9.0", "0.9.1", "0.9.2-rc1", "0.10.0", "latest", "nesto")), Instant.now());
        edge = new RecordingExecutor()
                .when(c -> c.startsWith("docker image inspect --format"), () -> new ExecResult(0,
                        TO_ID + " " + repoFormatLabel + "\n", ""))
                .when(c -> c.startsWith("docker image inspect 'ghcr.io/slavus/spaas-node:"), () -> {
                    atHelper.add("nodeImage backup=" + Files.exists(backupDir().resolve("spaas.db")));
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.startsWith("docker run -d --rm --name spaas-self-upgrade"), () -> {
                    if (breakMarkerAtHelper) breakMarker();
                    atHelper.add("db=" + Files.exists(backupDir().resolve("spaas.db")));
                    atHelper.add("keys=" + Files.isDirectory(backupDir().resolve("keys")));
                    atHelper.add("marker=" + marker().map(SelfUpgradeMarker.Marker::status).orElse(null));
                    return helperExit == 0 ? new ExecResult(0, "c0ffee\n", "")
                            : new ExecResult(helperExit, "", "Conflict. The container name is already in use");
                });
        Mockito.when(executors.forNode("edge")).thenReturn(edge);
    }

    void breakMarker() {
        try {
            Path f = STATE.resolve(SelfUpgradeMarker.FILE);
            Files.deleteIfExists(f);
            Files.createDirectories(f.resolve("x"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @AfterEach
    void clean() throws Exception {
        Path markerFile = STATE.resolve(SelfUpgradeMarker.FILE);
        if (Files.isDirectory(markerFile)) {
            try (Stream<Path> s = Files.walk(markerFile)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
        Files.deleteIfExists(markerFile);
        Path up = STATE.resolve("upgrade");
        if (Files.exists(up)) {
            try (Stream<Path> s = Files.walk(up)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }

    RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    java.util.Optional<SelfUpgradeMarker.Marker> marker() {
        try {
            Path f = STATE.resolve(SelfUpgradeMarker.FILE);
            if (!Files.exists(f)) return java.util.Optional.empty();
            return java.util.Optional.of(net.slavus.spaas.Mappers.json()
                    .readValue(f.toFile(), SelfUpgradeMarker.Marker.class));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    Path backupDir() {
        try (Stream<Path> s = Files.list(STATE.resolve("upgrade"))) {
            return s.filter(Files::isDirectory).findFirst().orElse(STATE.resolve("upgrade/nema"));
        } catch (java.io.IOException e) {
            return STATE.resolve("upgrade/nema");
        }
    }

    Job.Snapshot runUpgrade(String tag) {
        String jobId = api().body(Map.of("tag", tag, "expectedHead", git.head())).post("/api/system/upgrade")
                .then().statusCode(200).extract().path("jobId");
        Job job = jobs.get(jobId).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job.snapshot();
    }

    @Test
    void optionsFromCacheOnlyNewerReleases() {
        api().get("/api/system/upgrade").then().statusCode(200)
                .body("current", equalTo("0.9.0"))
                .body("options.image", equalTo(REPO + ":0.9.0"))
                .body("options.tags", contains("0.9.1", "0.10.0"))
                .body("head", equalTo(git.head()));
        assertTrue(edge.commands().isEmpty(), "GET ne ide na edge: " + edge.commands());
    }

    @Test
    void refusesNotNewerTag() {
        for (String tag : List.of("0.9.0", "0.8.0", "0.9.2-rc1", "latest", "0.9.1;reboot")) {
            api().queryParam("tag", tag).get("/api/system/upgrade/plan").then().statusCode(200)
                    .body("blockers.code", hasItem("NOT_NEWER"));
            api().body(Map.of("tag", tag, "expectedHead", git.head())).post("/api/system/upgrade")
                    .then().statusCode(422).body("code", equalTo("NOT_NEWER"));
        }
        api().queryParam("tag", "0.9.1").get("/api/system/upgrade/plan").then().statusCode(200)
                .body("blockers", org.hamcrest.Matchers.empty())
                .body("toImage", equalTo(TO))
                .body("fromImage", equalTo(REPO + ":0.9.0"));
        assertTrue(edge.commands().isEmpty(), edge.commands().toString());
        assertTrue(marker().isEmpty());
    }

    @Test
    void refusesWhileJobsRunning() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        String other = jobs.start("Dugi posao", "admin", j -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            api().queryParam("tag", "0.9.1").get("/api/system/upgrade/plan").then().statusCode(200)
                    .body("blockers.code", contains("JOBS_RUNNING"));
            api().body(Map.of("tag", "0.9.1", "expectedHead", git.head())).post("/api/system/upgrade")
                    .then().statusCode(409).body("code", equalTo("JOBS_RUNNING"));
        } finally {
            release.countDown();
            jobs.get(other).orElseThrow().await(Duration.ofSeconds(10));
        }
        assertTrue(edge.commands().isEmpty(), edge.commands().toString());
        assertTrue(marker().isEmpty());
        // zastarjeli HEAD: 409 bez posla
        api().body(Map.of("tag", "0.9.1", "expectedHead", "0".repeat(40))).post("/api/system/upgrade")
                .then().statusCode(409);
        assertTrue(edge.commands().isEmpty());
    }

    @Test
    void backupBeforeHelper() {
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("ok", job.status(), job.log() + job.steps());
        List<String> c = edge.commands();
        int pull = indexOf(c, "docker pull");
        int label = indexOf(c, "docker image inspect --format");
        int helper = indexOf(c, "docker run -d --rm --name spaas-self-upgrade");
        assertTrue(pull >= 0 && pull < label && label < helper, c.toString());
        // u trenutku pokretanja pomoćnog kontejnera backup i zapis već postoje
        // spaas-node image se osigurava prije backupa (može se graditi minutama), a pomoćni kontejner tek nakon njega
        assertEquals(List.of("nodeImage backup=false", "db=true", "keys=true", "marker=pending"), atHelper,
                edge.commands().toString());
        SelfUpgradeMarker.Marker m = marker().orElseThrow();
        assertEquals("0.9.0", m.from());
        assertEquals("0.9.1", m.to());
        assertEquals(REPO + ":0.9.0", m.fromImage());
        assertEquals(TO, m.toImage());
        assertEquals(git.head(), m.headBefore());
        assertEquals("admin", m.user());
        assertEquals("upgrade/" + m.id(), m.backupDir());
        Path dir = STATE.resolve(m.backupDir());
        assertTrue(Files.isRegularFile(dir.resolve("spaas.db")));
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                assertDoesNotThrow(() -> Files.getPosixFilePermissions(dir.resolve("keys")))));
        assertTrue(job.steps().getLast().name().contains("ponovno pokreće"), job.steps().toString());
        // GET pokazuje zapis
        api().get("/api/system/upgrade").then().statusCode(200).body("marker.status", equalTo("pending"))
                .body("marker.to", equalTo("0.9.1"));
        // dok je zapis pending, nova nadogradnja je blokirana
        api().queryParam("tag", "0.10.0").get("/api/system/upgrade/plan").then().statusCode(200)
                .body("blockers.code", hasItem("SELF_UPGRADE_RUNNING"));
    }

    static <T> T assertDoesNotThrow(java.util.concurrent.Callable<T> c) {
        try {
            return c.call();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static int indexOf(List<String> commands, String prefix) {
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains(prefix)) return i;
        }
        return -1;
    }

    @Test
    void helperCommandExact() {
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("ok", job.status(), job.log());
        String id = marker().orElseThrow().id();
        assertTrue(id.matches("\\d{8}-\\d{6}-[0-9a-f]{6}"), id);
        String helper = edge.commands().stream().filter(c -> c.startsWith("docker run -d --rm --name spaas-self"))
                .findFirst().orElseThrow();
        assertEquals("docker run -d --rm --name spaas-self-upgrade --network edge"
                + " -v /var/run/docker.sock:/var/run/docker.sock -v /opt/spaas:/opt/spaas"
                + " ghcr.io/slavus/spaas-node:" + net.slavus.spaas.SpaasImages.NODE_TAG
                + " spaas-self-upgrade /opt/spaas " + id + " " + TO + " " + TO_ID,
                helper);
        assertTrue(edge.commands().stream().anyMatch(c -> c.equals("timeout 300 docker pull -q " + TO)),
                edge.commands().toString());
    }

    @Test
    void olderRepoFormatImageRefused() {
        repoFormatLabel = "1";
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("failed", job.status());
        assertEquals("REPO_FORMAT_OLDER", job.code());
        assertTrue(marker().isEmpty());
        assertFalse(Files.exists(STATE.resolve("upgrade")), "bez backupa");
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("spaas-self-upgrade") && !c.startsWith("docker ps -aq")), edge.commands().toString());
    }

    /**
     * Kontroler sam označi {@code done} prije nego pomoćni kontejner prethodne nadogradnje završi (3 × UP); nova
     * nadogradnja dok on postoji se odbija s 409 {@code SELF_UPGRADE_RUNNING}, prije posla i backupa (E2E nalaz).
     */
    @Test
    void refusedWhilePreviousHelperExists() {
        edge.when(c -> c.startsWith("docker ps -aq --filter name=^spaas-self-upgrade$"),
                () -> new ExecResult(0, "4f2df540b907\n", ""));
        api().body(Map.of("tag", "0.9.1", "expectedHead", git.head())).post("/api/system/upgrade")
                .then().statusCode(409).body("code", equalTo("SELF_UPGRADE_RUNNING"));
        assertTrue(marker().isEmpty());
        assertFalse(Files.exists(STATE.resolve("upgrade")), "bez backupa");
        assertTrue(edge.commands().stream().noneMatch(c -> c.startsWith("docker run")), edge.commands().toString());
    }

    @Test
    void portInUseRefusedBeforeBackup() {
        // port GUI-ja (iz .env) zauzet je nečim što nije trenutni kontroler
        edge.when(c -> c.contains("ss -Hltn"), () -> new ExecResult(0, "busy 8080\n", ""));
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("failed", job.status());
        assertEquals("PORT_IN_USE", job.code());
        assertTrue(job.log().contains("8080") || job.steps().toString().contains("8080"), job.steps().toString());
        assertTrue(marker().isEmpty());
        String check = edge.commands().stream().filter(c -> c.contains("ss -Hltn")).findFirst().orElseThrow();
        for (String key : List.of("SPAAS_GUI_PORT", "SPAAS_AGENT_PORT", "/opt/spaas/.env")) {
            assertTrue(check.contains(key), check);
        }
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("spaas-self-upgrade") && !c.startsWith("docker ps -aq")));
    }

    @Test
    void viewAs403() {
        RbacFixture.ensure(users, git);
        try {
            String admin = RbacFixture.login("admin", RbacFixture.ADMIN_PASSWORD);
            RbacFixture.as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
            RbacFixture.as(admin).body(Map.of("tag", "0.9.1", "expectedHead", git.head()))
                    .post("/api/system/upgrade").then().statusCode(403).body("code", equalTo("VIEW_AS_READ_ONLY"));
            RbacFixture.as(admin).post("/api/system/upgrade/refresh").then().statusCode(403);
            RbacFixture.as(admin).delete("/api/auth/view-as").then().statusCode(204);
            // bez cluster.settings: 403 i za čitanje
            String viewer = RbacFixture.login("viewer");
            RbacFixture.as(viewer).get("/api/system/upgrade").then().statusCode(403);
        } finally {
            RbacFixture.resetRbac(git);
        }
        assertTrue(marker().isEmpty());
        assertTrue(edge.commands().isEmpty());
    }

    @Inject
    SelfUpgradeService selfUpgrade;

    /** Nova instalacija: pomoćni kontejner ide na mrežu gatewaya klastera (spaas-network), stara ostaje na edge. */
    @Test
    void helperUsesGatewayNetworkOfCluster() {
        assertTrue(selfUpgrade.helperCommand("x", TO, TO_ID, "spaas-network").contains(" --network spaas-network "));
        assertTrue(selfUpgrade.helperCommand("x", TO, TO_ID, "edge").contains(" --network edge "));
    }

    @Inject
    net.slavus.spaas.node.NodeOps nodeOps;

    /** I1: od ponovne provjere do restarta izmjene i novi poslovi dobivaju 409 RESTART_PENDING. */
    @Test
    void writesAndJobsRefusedUntilRestart() {
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("ok", job.status(), job.log());
        write().statusCode(409).body("code", equalTo("RESTART_PENDING"));
        org.junit.jupiter.api.Assertions.assertThrows(net.slavus.spaas.change.RestartPendingException.class,
                () -> jobs.start("Novi posao", "admin", j -> {}));
        // čitanja i dalje rade
        api().get("/api/system/upgrade").then().statusCode(200);
        // pomoćni kontejner je odustao prije ikakve izmjene (zapis failed): kontroler radi dalje i prima izmjene
        SelfUpgradeMarker.Marker m = marker().orElseThrow();
        writeMarker(m.withStatus(SelfUpgradeMarker.FAILED, "test", m.startedAt()));
        write().statusCode(org.hamcrest.Matchers.not(409));
    }

    @Inject
    SelfUpgradeMarker markers;

    /** Izmjena koja ne ide na edge ni u registry (pažnja nepostojećeg servisa). */
    io.restassured.response.ValidatableResponse write() {
        return api().delete("/api/services/nema-servisa/upgrade/attention").then();
    }

    void writeMarker(SelfUpgradeMarker.Marker m) {
        markers.write(m);
    }

    /** I1: pomoćni kontejner nije pokrenut → zapis failed i izmjene su odmah opet moguće. */
    @Test
    void helperStartFailureClearsRestartPending() {
        helperExit = 125;
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("failed", job.status());
        assertEquals(SelfUpgradeMarker.FAILED, marker().orElseThrow().status());
        write().statusCode(org.hamcrest.Matchers.not(409));
        String other = jobs.start("Novi posao", "admin", j -> {});
        assertTrue(jobs.get(other).orElseThrow().await(Duration.ofSeconds(10)));
    }

    /** I1: operacija na nodeu pokrenuta za vrijeme pulla → JOBS_RUNNING prije backupa, bez zamrzavanja. */
    @Test
    void otherWorkBeforeBackupRefused() {
        edge.when(c -> c.contains("ss -Hltn"), () -> {
            nodeOps.claim("w9", "test operacija");
            return new ExecResult(0, "", "");
        });
        try {
            Job.Snapshot job = runUpgrade("0.9.1");
            assertEquals("failed", job.status());
            assertEquals("JOBS_RUNNING", job.code());
            assertFalse(Files.exists(STATE.resolve("upgrade")), "bez backupa");
            assertTrue(marker().isEmpty());
        } finally {
            nodeOps.release("w9");
        }
        write().statusCode(org.hamcrest.Matchers.not(409));
    }

    /** N1: neočekivana greška nakon zamrzavanja (zapis failed baca) ne ostavlja kontroler zamrznut. */
    @Test
    void unexpectedFailureClearsFreeze() {
        helperExit = 125;
        breakMarkerAtHelper = true;
        Job.Snapshot job = runUpgrade("0.9.1");
        assertEquals("failed", job.status());
        write().statusCode(org.hamcrest.Matchers.not(409));
        String other = jobs.start("Novi posao", "admin", j -> {});
        assertTrue(jobs.get(other).orElseThrow().await(Duration.ofSeconds(10)));
    }
}
