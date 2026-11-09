package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class TemplateResourceTest {

    private static String login() {
        return given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
    }

    @Test
    void listsOnlyBuiltinTemplatesWithContainers() {
        given().cookie("spaas_session", login()).get("/api/templates").then().statusCode(200)
                .body("id", contains("garage", "openldap"))
                .body("find { it.id == 'openldap' }.containers.backup", contains("files"))
                .body("find { it.id == 'openldap' }.exposed", equalTo(false))
                .body("find { it.id == 'garage' }.exposed", equalTo(true));
    }

    @Test
    void getReturnsTemplateWithoutGeneratedSecrets() {
        given().cookie("spaas_session", login()).get("/api/templates/openldap").then().statusCode(200)
                .body("backup.mode", equalTo("app-stop"))
                .body("secrets", hasItem("LDAP_ADMIN_PASSWORD"))
                .body("env.LDAP_INIT_ROOT_USER_PW", equalTo("${secret:LDAP_ADMIN_PASSWORD}"))
                .body("compose", not(containsString("${secret:")));
    }

    @Test
    void unknownTemplateIs404AndAuthIsRequired() {
        given().cookie("spaas_session", login()).get("/api/templates/nema").then().statusCode(404);
        given().get("/api/templates").then().statusCode(401);
    }
}
