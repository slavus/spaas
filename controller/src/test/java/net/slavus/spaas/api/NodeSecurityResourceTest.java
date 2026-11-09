package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestKeys;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** API Taska 8: fail2ban, profili i ključevi klastera (ožičenje, statusni kodovi i provjere prije noda). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class NodeSecurityResourceTest {

    @InjectMock
    NodeExecutors executors;

    @ConfigProperty(name = "spaas.keys-dir")
    String keysDir;

    String token;

    @BeforeEach
    void login() throws Exception {
        // ključ kontrolera (spaas-control) za popis ključeva klastera; stalan, ne generira se u Quarkusu
        Path key = Path.of(keysDir, "id_ed25519");
        if (!Files.exists(key)) Files.writeString(key, TestKeys.PRIVATE);
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    @Test
    void unbanRejectsInjectedIpBeforeAnyCommand() {
        RecordingExecutor ex = new RecordingExecutor()
                .when("fail2ban-client status", new ExecResult(0, "`- Jail list:\tsshd\n", ""));
        Mockito.when(executors.forNode("edge")).thenReturn(ex);

        api().body(Map.of("jail", "sshd", "ip", "1.2.3.4; rm -rf /")).post("/api/nodes/edge/fail2ban/unban")
                .then().statusCode(422).body("error", containsString("IP"));
        api().body(Map.of("jail", "sshd", "ip", "198.51.100.7")).post("/api/nodes/edge/fail2ban/unban")
                .then().statusCode(204);

        assertTrue(ex.commands().contains("fail2ban-client set 'sshd' unbanip '198.51.100.7'"), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("rm -rf")));
    }

    @Test
    void profilePutValidatesYaml() {
        given().cookie("spaas_session", token).contentType("text/plain").body("packages: nije-popis\n")
                .put("/api/profiles/custom").then().statusCode(422)
                .body("violations.message", hasItem(containsString("packages")));
        api().get("/api/profiles").then().statusCode(200).body("name", hasItem("base"));
        api().delete("/api/profiles/base").then().statusCode(422);
    }

    @Test
    void controlKeyListedAndNotRemovable() {
        api().get("/api/cluster/ssh-keys").then().statusCode(200).body("name", hasItem("spaas-control"));
        api().delete("/api/cluster/ssh-keys/spaas-control").then().statusCode(422)
                .body("error", containsString("spaas-control"));
        api().body(Map.of("key", "ssh-rsa AAAA kratak")).put("/api/cluster/ssh-keys/bob").then().statusCode(422);
    }

    @Test
    void unknownNodeProfileIs404() {
        api().get("/api/nodes/nema/profile").then().statusCode(404);
    }

    @Test
    void attentionRouteUnderApiAttention() {
        api().get("/api/attention/nodes").then().statusCode(200).body("edge", org.hamcrest.Matchers.notNullValue());
        api().get("/api/attention/nodes/edge").then().statusCode(200);
        api().get("/api/attention/nodes/nema").then().statusCode(404);
    }
}
