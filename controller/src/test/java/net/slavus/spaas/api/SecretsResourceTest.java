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

    @Test
    void addAndRemoveRecoveryKey() {
        var admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        net.slavus.spaas.secrets.AgeKeys.KeyPair safe = net.slavus.spaas.secrets.AgeKeys.generate();
        String before = git.head();

        String commit = as(admin).contentType("application/json")
                .body(Map.of("label", "sef", "recipient", safe.recipient()))
                .post("/api/secrets/recipients").then().statusCode(200)
                .extract().path("commit");
        org.junit.jupiter.api.Assertions.assertNotEquals(before, commit);
        as(admin).get("/api/secrets").then().statusCode(200)
                .body("recipients.find { it.recipient == '" + safe.recipient() + "' }.label", equalTo("sef"))
                .body("recipientsState", equalTo("CURRENT"))
                .body("cluster", org.hamcrest.Matchers.notNullValue());

        as(admin).delete("/api/secrets/recipients/" + identity.recipient()).then().statusCode(422)
                .body("violations[0].code", equalTo("CLUSTER_RECIPIENT_NOT_REMOVABLE"));
        as(admin).delete("/api/secrets/recipients/" + safe.recipient()).then().statusCode(200);
        as(admin).get("/api/secrets").then().statusCode(200)
                .body("recipients.recipient", org.hamcrest.Matchers.not(hasItem(safe.recipient())));
    }

    @Test
    void pluginRecipientAndBadConfirmRejected() {
        var admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).contentType("application/json")
                .body(Map.of("label", "yubi",
                        "recipient", "age1yubikey1qwt50d05nh5vutpdzmlg5wn80xq5negm4uj9ghv0snvdd3yysf5yw3rhl3t"))
                .post("/api/secrets/recipients").then().statusCode(422)
                .body("violations[0].code", equalTo("PLUGIN_RECIPIENT_UNSUPPORTED"));
        as(admin).contentType("application/json").body(Map.of("confirm", "nije-ime"))
                .post("/api/secrets/rotate").then().statusCode(422)
                .body("violations[0].code", equalTo("CONFIRM_MISMATCH"));
    }

    @Test
    void writesNeedClusterSettings() {
        if (!users.exists("operator")) {
            users.create("operator", RbacFixture.PASSWORD.toCharArray());
        }
        RbacFixture.writeRbac(git, RbacFixture.BOOTSTRAP_RBAC + "- {user: operator, role: operator, scope: cluster}\n");
        var op = login("operator");
        as(op).contentType("application/json").body(Map.of("label", "x", "recipient", identity.recipient()))
                .post("/api/secrets/recipients").then().statusCode(403).body("perm", equalTo("cluster.settings"));
        as(op).delete("/api/secrets/recipients/" + identity.recipient()).then().statusCode(403);
        as(op).contentType("application/json").body(Map.of("confirm", "x"))
                .post("/api/secrets/rotate").then().statusCode(403);
    }

    @Test
    void viewAsCannotChangeKeys() {
        if (!users.exists("operator")) {
            users.create("operator", RbacFixture.PASSWORD.toCharArray());
        }
        var admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("username", "operator")).post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).contentType("application/json")
                    .body(Map.of("label", "x", "recipient", net.slavus.spaas.secrets.AgeKeys.generate().recipient()))
                    .post("/api/secrets/recipients").then().statusCode(403).body("code", equalTo("VIEW_AS_READ_ONLY"));
            as(admin).delete("/api/secrets/recipients/" + identity.recipient()).then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
            as(admin).contentType("application/json").body(Map.of("confirm", "x"))
                    .post("/api/secrets/rotate").then().statusCode(403).body("code", equalTo("VIEW_AS_READ_ONLY"));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }
}
