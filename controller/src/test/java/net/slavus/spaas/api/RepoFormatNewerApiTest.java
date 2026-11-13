package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Repo u novijem formatu: kontroler radi samo za čitanje. Čitanja prolaze (i s poljima koja ovaj kontroler ne zna),
 * a svaka izmjena kroz API, ne samo commit, daje 409 {@code REPO_FORMAT_NEWER}; prijava, jezik, „prikaži kao“ i
 * nadogradnja spaasa (izlaz iz tog stanja) prolaze.
 */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class RepoFormatNewerApiTest {

    @Inject
    GitStore git;

    @InjectMock
    NodeExecutors executors;

    @Inject
    JobService jobs;

    RecordingExecutor edge;
    String token;
    byte[] originalCluster;
    byte[] originalEdge;

    @BeforeEach
    void setUp() {
        edge = new RecordingExecutor();
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(edge);
        token = login();
        originalCluster = git.read(RepoPaths.clusterYml()).orElseThrow();
        originalEdge = git.read(RepoPaths.nodeYml("edge")).orElseThrow();
    }

    @AfterEach
    void restore() {
        awaitJobs();
        RepoLock.run(() -> CommitPush.runFormatChange(git, git.head(),
                Map.of(RepoPaths.clusterYml(), originalCluster, RepoPaths.nodeYml("edge"), originalEdge), Set.of(),
                "test: vraćen format repoa", "test", Map.of()));
    }

    private static String login() {
        return given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    private void awaitJobs() {
        for (var j : jobs.runningJobs()) {
            assertTrue(j.await(Duration.ofSeconds(60)), "posao " + j.title() + " nije završio");
        }
    }

    /** Noviji kontroler je repo podigao na format 3 i dodao polja koja ovaj ne zna. */
    private void pushNewerFormat() {
        String cluster = new String(originalCluster, StandardCharsets.UTF_8)
                .replace("formatVersion: 2", "formatVersion: 3") + "novoPolje: {a: 1}\n";
        String node = new String(originalEdge, StandardCharsets.UTF_8) + "novoPoljeNoda: x\n";
        RepoLock.run(() -> CommitPush.runFormatChange(git, git.head(),
                Map.of(RepoPaths.clusterYml(), cluster.getBytes(StandardCharsets.UTF_8), RepoPaths.nodeYml("edge"),
                        node.getBytes(StandardCharsets.UTF_8)),
                Set.of(), "noviji kontroler: format 3", "test", Map.of()));
    }

    @Test
    void newerFormatRejectsNodeAndServiceActions409() {
        // podržani format: radnja nad nepoznatim servisom ide do resursa (404), ne do vrata formata
        api().post("/api/services/nema/actions/restart").then().statusCode(not(equalTo(409)));

        pushNewerFormat();

        // čitanja rade i s nepoznatim poljima
        api().get("/api/status").then().statusCode(200);
        api().get("/api/nodes").then().statusCode(200);

        // radnje nad servisima i nodeovima se odbijaju prije bilo kakvog rada na nodeu
        api().post("/api/services/nema/actions/restart").then().statusCode(409)
                .body("code", equalTo("REPO_FORMAT_NEWER"));
        api().post("/api/nodes/edge/install").then().statusCode(409).body("code", equalTo("REPO_FORMAT_NEWER"));
        api().post("/api/nodes/install-all").then().statusCode(409).body("code", equalTo("REPO_FORMAT_NEWER"));
        // (pozadinsko čitanje metrika smije čitati; ništa se ne piše ni ne pokreće posao)
        assertTrue(edge.writes().isEmpty(), "ništa nije zapisano na nodeu: " + edge.commands());
        assertTrue(jobs.runningJobs().isEmpty(), "nijedan posao nije pokrenut");

        // jezik, odjava i ponovna prijava prolaze
        api().body(Map.of("lang", "en")).put("/api/auth/lang").then().statusCode(not(equalTo(409)));
        api().body(Map.of("lang", "hr")).put("/api/auth/lang").then().statusCode(not(equalTo(409)));
        api().post("/api/auth/logout").then().statusCode(not(equalTo(409)));
        token = login();
    }

    /** Iznimke vrata formata su metode resursa koje postoje (preimenovanje bi tiho zatvorilo izlaz). */
    @Test
    void repoFormatAllowedMethodsExist() {
        assertTrue(RepoFormatNewerFilter.ALLOWED.containsAll(RestartPendingFilter.ALLOWED));
        assertTrue(RepoFormatNewerFilter.ALLOWED.contains(RestartPendingFilter.key(SystemResource.class, "start")));
        for (String k : RepoFormatNewerFilter.ALLOWED) {
            String cls = k.substring(0, k.indexOf('#'));
            String method = k.substring(k.indexOf('#') + 1);
            try {
                assertTrue(java.util.Arrays.stream(Class.forName(cls).getMethods())
                        .anyMatch(m -> m.getName().equals(method)), k);
            } catch (ClassNotFoundException e) {
                throw new AssertionError(k, e);
            }
        }
    }
}
