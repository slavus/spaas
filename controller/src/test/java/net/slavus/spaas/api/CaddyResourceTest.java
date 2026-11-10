package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.util.Map;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class CaddyResourceTest {

    @InjectMock
    NodeExecutors executors;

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
    void manualPartViewAndSaveThroughApi() {
        String head = api().get("/api/caddy/manual").then().statusCode(200)
                .body("generatedPreview", notNullValue())
                .extract().path("head");

        api().contentType(ContentType.JSON).body(Map.of("text", "api.example.org {\n\trespond ok\n}\n",
                "expectedHead", "0".repeat(40))).put("/api/caddy/manual").then().statusCode(409);
        api().contentType(ContentType.JSON).body(Map.of("text", "{\n\tdebug\n}\n", "expectedHead", head))
                .put("/api/caddy/manual").then().statusCode(422)
                .body("violations[0].code", equalTo("CADDYFILE_MANUAL_GLOBAL"));
        api().contentType(ContentType.JSON).body(Map.of("text", "api.example.org {\n\trespond ok\n}\n",
                "expectedHead", head)).put("/api/caddy/manual").then().statusCode(200)
                .body("commit", notNullValue());

        api().get("/api/caddy/manual").then().statusCode(200)
                .body("blocks.addresses", hasItem(java.util.List.of("api.example.org")));
        api().get("/api/history?area=caddy&limit=1").then().statusCode(200)
                .body("commits[0].message", equalTo("caddy: ručni dio Caddyfilea"));
        api().get("/api/caddy/conf?path=../cluster.yml").then().statusCode(422);
    }

    @Test
    void caddyDownGives503NotInvalid() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .spaasCaddy("/services/caddy").when(c -> c.contains("caddy validate"),
                        () -> new net.slavus.spaas.node.ExecResult(1, "", "service \"caddy\" is not running")));
        String head = api().get("/api/caddy/manual").then().statusCode(200).extract().path("head");

        api().contentType(ContentType.JSON).body(Map.of("text", "dolje.example.org {\n\trespond ok\n}\n",
                "expectedHead", head)).put("/api/caddy/manual").then().statusCode(503)
                .body("code", equalTo("CADDY_VALIDATE_UNAVAILABLE"));
        api().get("/api/caddy/manual").then().statusCode(200).body("head", equalTo(head));
    }
}
