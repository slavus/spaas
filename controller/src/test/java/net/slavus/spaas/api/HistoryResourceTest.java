package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class HistoryResourceTest {

    private static final String COMPOSE = ServiceResourceTest.COMPOSE;

    @InjectMock
    NodeExecutors executors;

    @Inject
    ObjectMapper json;

    @Inject
    GitStore git;

    @Inject
    JobService jobs;

    String token;

    @BeforeEach
    void login() {
        Mockito.when(executors.forNode(Mockito.anyString()))
                .thenReturn(new RecordingExecutor().spaasCaddy("/services/caddy"));
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token);
    }

    @Test
    void guiCommitHasSourceTrailer() throws Exception {
        // servis postoji (PUT ga ne stvara); commit iz GUI-ja je spremanje izmjene
        TestServices.create(Map.of(
                "spec", Map.of("name", "hist-app", "node", "edge", "domain", "hist0.test.local",
                        "expose", Map.of("container", "web", "port", 5678)),
                "compose", COMPOSE,
                "env", List.of(Map.of("key", "N8N_HOST", "value", "hist.test.local", "secret", false),
                        Map.of("key", "POSTGRES_PASSWORD", "value", "SuperTajna-9871", "secret", true)),
                "message", "hist-app: novi", "apply", false,
                "expectedHead", api().get("/api/head").then().extract().<String>path("head")));
        String head = api().get("/api/head").then().extract().path("head");
        String body = json.writeValueAsString(Map.of(
                "spec", Map.of("name", "hist-app", "node", "edge", "domain", "hist.test.local",
                        "expose", Map.of("container", "web", "port", 5678)),
                "compose", COMPOSE,
                "env", List.of(Map.of("key", "N8N_HOST", "value", "hist.test.local", "secret", false),
                        Map.of("key", "POSTGRES_PASSWORD", "value", "SuperTajna-9871", "secret", true)),
                "message", "hist-app: test",
                "apply", false,
                "expectedHead", head));
        api().contentType(ContentType.JSON).body(body).put("/api/services/hist-app").then().statusCode(200);

        api().get("/api/history?limit=5&service=hist-app").then().statusCode(200)
                .body("commits[0].source", equalTo("gui"))
                .body("commits[0].message", equalTo("hist-app: test"))
                .body("commits[0].message", not(containsString("Spaas-Source")));
    }

    @Test
    void pushedCommitIsGitPush() {
        git.commit(Map.of("services/hist-push/ruka.txt", "x".getBytes(StandardCharsets.UTF_8)), Set.of(), "ručni commit", "ana");

        api().get("/api/history?limit=1").then().statusCode(200)
                .body("commits[0].message", equalTo("ručni commit"))
                .body("commits[0].source", equalTo("push"))
                .body("commits[0].service", equalTo("hist-push"));
    }

    /** Commit posla s trailerima backupa i nadogradnje: povijest ih vraća kao backupTs i upgrade. */
    @Test
    void commitCarriesBackupAndUpgrade() {
        Map<String, String> trailers = new java.util.LinkedHashMap<>();
        trailers.put("Spaas-Backup", "2026-11-10T03:03:00Z");
        trailers.put("Spaas-Upgrade", "web 1.0 1.1");
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(
                net.slavus.spaas.repo.CommitSource.JOB, git, git.head(),
                Map.of("services/hist-up/ruka.txt", "x".getBytes(StandardCharsets.UTF_8)), Set.of(),
                "hist-up: nadogradnja web 1.0 → 1.1", "spaas", trailers));

        api().get("/api/history?limit=1").then().statusCode(200)
                .body("commits[0].message", equalTo("hist-up: nadogradnja web 1.0 → 1.1"))
                .body("commits[0].source", equalTo("job"))
                .body("commits[0].backupTs", equalTo("2026-11-10T03:03:00Z"))
                .body("commits[0].upgrade.container", equalTo("web"))
                .body("commits[0].upgrade.from", equalTo("1.0"))
                .body("commits[0].upgrade.to", equalTo("1.1"))
                .body("commits[0].upgrade.pgMajor", equalTo(false));
        // obični commit nema ni jedno ni drugo
        git.commit(Map.of("services/hist-up/ruka.txt", "y".getBytes(StandardCharsets.UTF_8)), Set.of(), "ručno", "ana");
        api().get("/api/history?limit=1").then().statusCode(200)
                .body("commits[0].backupTs", nullValue())
                .body("commits[0].upgrade", nullValue());
    }

    /** „Vrati na stanje prije“: commit bez snimke se odbija (422), nepoznat commit je 404, potvrda je obavezna. */
    @Test
    void rollbackRefusedWithoutBackup() {
        git.commit(Map.of("services/hist-rb/ruka.txt", "x".getBytes(StandardCharsets.UTF_8)), Set.of(), "ručno", "ana");
        String id = git.head();

        api().get("/api/history/" + id + "/rollback").then().statusCode(422)
                .body("violations[0].code", equalTo("ROLLBACK_NO_BACKUP"));
        api().contentType(ContentType.JSON).body("{\"confirmName\":\"hist-rb\"}")
                .post("/api/history/" + id + "/rollback").then().statusCode(422)
                .body("violations[0].code", equalTo("ROLLBACK_NO_BACKUP"));
        api().get("/api/history/0000000/rollback").then().statusCode(404);
        api().get("/api/history/xyz/rollback").then().statusCode(422);
    }

    @Test
    void caddyAreaListsOnlyCaddyCommits() {
        git.commit(Map.of("caddy/conf/hist.caddy", "x {\n}\n".getBytes(StandardCharsets.UTF_8)), Set.of(),
                "caddy ručno", "ana");
        git.commit(Map.of("services/hist-other/ruka.txt", "x".getBytes(StandardCharsets.UTF_8)), Set.of(),
                "drugo", "ana");

        api().get("/api/history?limit=1&area=caddy").then().statusCode(200)
                .body("commits[0].message", equalTo("caddy ručno"));
        api().get("/api/history?area=nesto").then().statusCode(422);
    }

    @Test
    void runningJobsListed() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        String id = jobs.start("sporo-brisanje", "admin", job -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            api().get("/api/history?limit=1").then().statusCode(200)
                    .body("running.jobId", hasItem(id))
                    .body("running.find { it.jobId == '" + id + "' }.title", equalTo("sporo-brisanje"))
                    .body("running.find { it.jobId == '" + id + "' }.startedAt", notNullValue());
        } finally {
            release.countDown();
        }
        jobs.get(id).orElseThrow().await(java.time.Duration.ofSeconds(5));
        api().get("/api/history?limit=1").then().body("running.jobId", not(hasItem(id)));
    }
}
