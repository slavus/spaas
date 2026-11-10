package net.slavus.spaas.sync;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import net.slavus.spaas.api.ApiTestResource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class WebhookResourceTest {

    static final String HOOK = "/api/webhook/git";
    static final String BODY = "{\"ref\":\"refs/heads/main\",\"repository\":{\"clone_url\":\"https://evil.example/x.git\"}}";

    @InjectMock
    RepoWatcher watcher;

    @Inject
    GitStore git;

    String token;
    String secret;

    @BeforeEach
    void setUp() throws InterruptedException {
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
        secret = api().post("/api/webhook/secret").then().statusCode(200)
                .body("commit", not(nullValue()))
                .extract().path("secret");
        clearInvocations(watcher);
        Thread.sleep(1100); // ograničenje (1/s) iz prethodnog testa ističe
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    private static String sig(String secret, String body) {
        return "sha256=" + WebhookVerifierTest.hmacHex(secret, body.getBytes(StandardCharsets.UTF_8));
    }

    private static RequestSpecification hook() {
        return given().contentType(ContentType.JSON).body(BODY);
    }

    @Test
    void invalidSignatureRejected() {
        String wrong = sig("kriva-tajna", BODY);
        String body401 = hook().header("X-Hub-Signature-256", wrong).post(HOOK).then().statusCode(401)
                .extract().asString();
        hook().post(HOOK).then().statusCode(401); // bez potpisa
        hook().header("X-Gitea-Signature", wrong.substring(7)).post(HOOK).then().statusCode(401);
        hook().header("X-Gitlab-Token", secret + "x").post(HOOK).then().statusCode(401);
        // potpis drugog tijela
        given().contentType(ContentType.JSON).body(BODY + " ").header("X-Hub-Signature-256", sig(secret, BODY))
                .post(HOOK).then().statusCode(401);
        // odgovor ne otkriva koji dio provjere nije prošao
        String missing = hook().post(HOOK).then().statusCode(401).extract().asString();
        assertEquals(body401, missing);
        assertFalse(body401.contains(secret));

        verify(watcher, never()).syncNow();
        verify(watcher, never()).sync();
        api().get("/api/webhook").then().statusCode(200)
                .body("enabled", equalTo(true))
                .body("lastDelivery.result", equalTo("rejected"));

        // 401 ne troši ograničenje: ispravan poziv odmah nakon njih prolazi
        hook().header("X-Hub-Signature-256", sig(secret, BODY)).post(HOOK).then().statusCode(202);
    }

    @Test
    void missingSecretDisablesWebhook() {
        String commit = api().delete("/api/webhook/secret").then().statusCode(200).extract().path("commit");
        assertEquals(commit, git.head());
        assertTrue(git.read(RepoPaths.webhookSecret()).isEmpty());

        hook().header("X-Hub-Signature-256", sig(secret, BODY)).post(HOOK).then().statusCode(404);
        hook().header("X-Gitlab-Token", secret).post(HOOK).then().statusCode(404);
        hook().post(HOOK).then().statusCode(404);
        verify(watcher, never()).syncNow();
        api().get("/api/webhook").then().statusCode(200).body("enabled", equalTo(false));

        // ponovno isključivanje ne commita ništa
        api().delete("/api/webhook/secret").then().statusCode(204);
        assertEquals(commit, git.head());
    }

    @Test
    void validCallTriggersSingleSync() {
        hook().header("X-Hub-Signature-256", sig(secret, BODY)).post(HOOK).then().statusCode(202);
        verify(watcher, times(1)).syncNow();
        verify(watcher, never()).sync(); // nikad sinkrono u HTTP zahtjevu
        api().get("/api/webhook").then().statusCode(200)
                .body("enabled", equalTo(true))
                .body("lastDelivery.result", equalTo("accepted"))
                .body("lastDelivery.at", not(nullValue()));
    }

    @Test
    void giteaAndGitlabFormatsAccepted() throws InterruptedException {
        hook().header("X-Gitea-Signature", sig(secret, BODY).substring(7)).post(HOOK).then().statusCode(202);
        Thread.sleep(1100);
        hook().header("X-Gitlab-Token", secret).post(HOOK).then().statusCode(202);
        Thread.sleep(1100);
        // GitHub šalje i form-urlencoded tijelo; potpis je nad sirovim bajtovima
        String form = "payload=%7B%22ref%22%3A%22main%22%7D";
        given().contentType("application/x-www-form-urlencoded; charset=utf-8").body(form)
                .header("X-Hub-Signature-256", sig(secret, form)).post(HOOK).then().statusCode(202);
        verify(watcher, times(3)).syncNow();
    }

    @Test
    void rateLimited() {
        hook().header("X-Hub-Signature-256", sig(secret, BODY)).post(HOOK).then().statusCode(202);
        hook().header("X-Hub-Signature-256", sig(secret, BODY)).post(HOOK).then().statusCode(429);
        hook().header("X-Gitlab-Token", secret).post(HOOK).then().statusCode(429);
        verify(watcher, times(1)).syncNow();
        api().get("/api/webhook").then().statusCode(200).body("lastDelivery.result", equalTo("rateLimited"));
    }

    @Test
    void tooLargeBodyRejected() {
        String big = "x".repeat(1024 * 1024 + 1);
        given().contentType(ContentType.JSON).body(big).header("X-Hub-Signature-256", sig(secret, big))
                .post(HOOK).then().statusCode(413);
        verify(watcher, never()).syncNow();
    }

    @Test
    void secretShownOnceAndRotationInvalidatesOld() {
        String status = api().get("/api/webhook").then().statusCode(200).extract().asString();
        assertFalse(status.contains(secret));
        assertEquals(32, secret.length());
        assertTrue(secret.matches("[A-Za-z0-9]{32}"));
        // u gitu samo šifrirano
        String stored = new String(git.read(RepoPaths.webhookSecret()).orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(stored.contains(secret));

        String rotated = api().post("/api/webhook/secret").then().statusCode(200).extract().path("secret");
        assertNotEquals(secret, rotated);
        hook().header("X-Hub-Signature-256", sig(secret, BODY)).post(HOOK).then().statusCode(401);
        hook().header("X-Hub-Signature-256", sig(rotated, BODY)).post(HOOK).then().statusCode(202);
    }

    /** Bez sesije prolazi samo točno POST /api/webhook/git; upravljanje tajnom i ostale putanje traže prijavu. */
    @Test
    void sessionBypassIsExact() {
        given().get("/api/webhook").then().statusCode(401);
        given().post("/api/webhook/secret").then().statusCode(401);
        given().delete("/api/webhook/secret").then().statusCode(401);
        given().get(HOOK).then().statusCode(401);
        given().contentType(ContentType.JSON).body(BODY).post(HOOK + "/").then().statusCode(401);
        given().contentType(ContentType.JSON).body(BODY).post(HOOK + "x").then().statusCode(401);
        given().contentType(ContentType.JSON).body(BODY).post("/api/webhook/git/../secret").then().statusCode(401);
        given().get("/api/services").then().statusCode(401);
        verify(watcher, never()).syncNow();
    }
}
