package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class UpgradeResourceTest {

    String token;

    @BeforeEach
    void login() {
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token);
    }

    @Test
    void registryPasswordNeverReturned() {
        api().contentType(ContentType.JSON)
                .body("{\"username\":\"ana\",\"password\":\"Tajna-Registry-77\",\"insecure\":false}")
                .put("/api/registries/ghcr.io").then().statusCode(200);
        String body = api().get("/api/registries").then().statusCode(200)
                .body("host", hasItem("ghcr.io"))
                .body("find { it.host == 'ghcr.io' }.hasCredentials", equalTo(true))
                .extract().asString();
        org.junit.jupiter.api.Assertions.assertFalse(body.contains("Tajna-Registry-77"), body);
        org.junit.jupiter.api.Assertions.assertFalse(body.contains("ana"), body);

        api().contentType(ContentType.JSON).body("{\"insecure\":true}")
                .put("/api/registries/bad..host").then().statusCode(422)
                .body(containsString("REGISTRY_INVALID")).body(not(containsString("Tajna")));
        api().delete("/api/registries/ghcr.io").then().statusCode(200);
        api().delete("/api/registries/ghcr.io").then().statusCode(404);
    }

    @Test
    void insecureRegistryWithCredentialsRejectedAndCredentialsRemovable() {
        api().contentType(ContentType.JSON)
                .body("{\"username\":\"ana\",\"password\":\"Tajna-Http-88\",\"insecure\":true}")
                .put("/api/registries/http.example.hr").then().statusCode(422)
                .body(containsString("REGISTRY_INSECURE_CREDENTIALS")).body(not(containsString("Tajna")));
        api().contentType(ContentType.JSON)
                .body("{\"username\":\"ana\",\"password\":\"Tajna-Http-88\",\"insecure\":false}")
                .put("/api/registries/http.example.hr").then().statusCode(200);
        api().delete("/api/registries/http.example.hr/credentials").then().statusCode(200);
        api().get("/api/registries").then().statusCode(200)
                .body("find { it.host == 'http.example.hr' }.hasCredentials", equalTo(false));
        api().delete("/api/registries/http.example.hr/credentials").then().statusCode(404);
        api().delete("/api/registries/http.example.hr").then().statusCode(200);
    }

    @Test
    void upgradesOfUnknownServiceIs404() {
        api().get("/api/services/nema-ga/upgrades").then().statusCode(404);
        api().post("/api/services/nema-ga/upgrades/refresh").then().statusCode(404);
    }
}
