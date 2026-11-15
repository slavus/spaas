package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.Y;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.tls.CertDeliveryService;
import net.slavus.spaas.tls.CertDeliveryStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** {@code /api/services/{s}/tls}: stanje isporuke (svc.view, bez ključa) i „isporuči sada“ (svc.deploy, posao). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceTlsResourceTest {

    static final String NAME = "ldap.rbac-x.test.local";

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    CertDeliveryStore store;

    @InjectMock
    CertDeliveryService delivery;

    byte[] original;

    @BeforeEach
    void setUp() {
        RbacFixture.ensure(users, git);
        original = git.read(RepoPaths.composeYml(X)).orElseThrow();
        String compose = RbacFixture.COMPOSE.replace("    labels:\n      spaas.backup: files\n",
                "    labels:\n      spaas.backup: files\n      spaas.tls.name: " + NAME + "\n"
                        + "      spaas.tls.format: pkcs12\n      spaas.tls.dir: /certs\n")
                .replace("volumes: [\"./_data/web:/home/node/.n8n\"]",
                        "volumes: [\"./_data/web:/home/node/.n8n\", \"./_data/certs/" + NAME + ":/certs:ro\"]");
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(RepoPaths.composeYml(X),
                compose.getBytes(StandardCharsets.UTF_8)), Set.of(), "test: tls labela", "test"));
        store.put(new CertDeliveryStore.Row(X, NAME, "edge", "sha-isporuceno", Instant.parse("2027-01-01T00:00:00Z"),
                "acme-v02.api.letsencrypt.org-directory", Instant.parse("2026-11-01T00:00:00Z"),
                "Isporuka certifikata nije uspjela: veza", null));
    }

    @AfterEach
    void cleanUp() {
        store.deleteService(X);
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(RepoPaths.composeYml(X), original), Set.of(),
                "test: bez tls labele", "test"));
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    @Test
    void viewerSeesStateWithoutKeyMaterial() {
        String body = as(login("viewer")).get("/api/services/" + X + "/tls").then().statusCode(200)
                .body("certs[0].names[0]", equalTo(NAME))
                .body("certs[0].container", equalTo("web"))
                .body("certs[0].format", equalTo("pkcs12"))
                .body("certs[0].node", equalTo("edge"))
                .body("certs[0].issuer", equalTo("acme-v02.api.letsencrypt.org-directory"))
                .body("certs[0].notAfter", equalTo("2027-01-01T00:00:00Z"))
                .body("certs[0].deliveredAt", equalTo("2026-11-01T00:00:00Z"))
                .body("certs[0].error", containsString("veza"))
                .body(not(containsString("PRIVATE")))
                .body(not(containsString("sha-isporuceno")))
                .extract().asString();
        org.junit.jupiter.api.Assertions.assertFalse(body.contains("hash") || body.contains("password"), body);
    }

    @Test
    void foreignServiceAndUnknownService() {
        // servis koji korisnik ne vidi je kao nepostojeći (AuthorizationFilter)
        as(login("viewer")).get("/api/services/" + Y + "/tls").then().statusCode(404);
        as(login("owner-x")).post("/api/services/" + Y + "/tls/deliver").then().statusCode(403);
        as(login("admin", RbacFixture.ADMIN_PASSWORD)).get("/api/services/nema-me/tls").then().statusCode(404);
    }

    @Test
    void deliverNeedsDeployAndStartsJob() {
        as(login("viewer")).post("/api/services/" + X + "/tls/deliver").then().statusCode(403);
        as(login("deployer-x")).post("/api/services/" + X + "/tls/deliver").then().statusCode(200)
                .body("jobId", notNullValue());
        Mockito.verify(delivery, Mockito.timeout(5000)).deliverNow(X);
    }

    @Test
    void viewAsCannotDeliver() {
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("username", "deployer-x")).post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).get("/api/services/" + X + "/tls").then().statusCode(200);
            as(admin).post("/api/services/" + X + "/tls/deliver").then().statusCode(403)
                    .body(containsString("VIEW_AS_READ_ONLY"));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }
}
