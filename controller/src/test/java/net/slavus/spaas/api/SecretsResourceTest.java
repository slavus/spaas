package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class SecretsResourceTest {

    private static final String VALUE = "VRLO-TAJNA-VRIJEDNOST-42";

    @Inject
    GitStore git;

    @Inject
    UserStore users;

    @Inject
    AgeIdentity identity;

    @AfterEach
    void reset() {
        RbacFixture.resetRbac(git);
    }

    @Test
    void overviewListsFilesAndRecipientsWithoutValues() {
        byte[] cipher = new JaggedAgeCrypto().encrypt(("PASSWORD=" + VALUE + "\n").getBytes(StandardCharsets.UTF_8),
                Recipients.read(git));
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of("secrets/webhook.age", cipher), Set.of(),
                "test: tajna", "test"));

        String body = as(login("admin", RbacFixture.ADMIN_PASSWORD)).get("/api/secrets").then().statusCode(200)
                .body("recipients[0].kind", equalTo("CLUSTER"))
                .body("recipients[0].recipient", equalTo(identity.recipient()))
                .body("files.path", hasItem("secrets/webhook.age"))
                .body("files.find { it.path == 'secrets/webhook.age' }.kind", equalTo("webhook"))
                .body("files.find { it.path == 'secrets/webhook.age' }.usedWhere", equalTo("controller"))
                .body("files.find { it.path == 'secrets/webhook.age' }.stanzas", equalTo(1))
                .body("files.find { it.path == 'secrets/webhook.age' }.expected", equalTo(1))
                .body("files.find { it.path == 'secrets/webhook.age' }.decryptable", equalTo(true))
                .extract().asString();
        assertFalse(body.contains(VALUE), body);
        assertFalse(body.contains(identity.current()), "ključ klastera nikad u odgovoru");
    }

    @Test
    void needsClusterSettings() {
        if (!users.exists("operator")) {
            users.create("operator", RbacFixture.PASSWORD.toCharArray());
        }
        RbacFixture.writeRbac(git, RbacFixture.BOOTSTRAP_RBAC + "- {user: operator, role: operator, scope: cluster}\n");
        as(login("operator")).get("/api/secrets").then().statusCode(403)
                .body("perm", equalTo("cluster.settings"));
        given().get("/api/secrets").then().statusCode(401);
    }
}
