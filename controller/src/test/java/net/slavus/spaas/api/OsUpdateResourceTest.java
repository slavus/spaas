package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.NodeExecutors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** API ažuriranja OS-a (Task 9): ožičenje i provjere prije posla; nijedna naredba ne ide na node. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class OsUpdateResourceTest {

    @InjectMock
    NodeExecutors executors;

    String token;

    @BeforeEach
    void login() {
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    @Test
    void endpointsValidateBeforeAnyJob() {
        api().get("/api/nodes/edge/os-updates").then().statusCode(200).body("status", nullValue());
        api().get("/api/nodes/nema/os-updates").then().statusCode(404);
        api().body(Map.of("reboot", "ponekad")).post("/api/nodes/edge/update").then().statusCode(422)
                .body("error", containsString("if-needed"));
        api().body(Map.of("reboot", "window")).post("/api/nodes/edge/update").then().statusCode(422)
                .body("error", containsString("updates.window"));
        api().post("/api/nodes/nema/reboot").then().statusCode(404);
        api().body(Map.of("nodes", List.of())).post("/api/nodes/update").then().statusCode(422);
        api().body(Map.of("nodes", List.of("edge"), "parallel", 3)).post("/api/nodes/update").then().statusCode(422)
                .body("error", containsString("parallel"));
        Mockito.verifyNoInteractions(executors);
    }
}
