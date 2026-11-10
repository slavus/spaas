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

    /** Izvori kataloga: samo HTTPS (file: nema u CDI beanu), izmjena je commit; bez dohvata nema unosa. */
    @Test
    void catalogSourcesAreValidatedAndCommitted() {
        String s = login();
        given().cookie("spaas_session", s).get("/api/templates/catalogs").then().statusCode(200)
                .body("size()", equalTo(0));
        for (String url : java.util.List.of("http://example.com/k.git", "file:///srv/katalog",
                "ssh://git@example.com/k.git")) {
            given().cookie("spaas_session", s).contentType(ContentType.JSON)
                    .body(java.util.Map.of("url", url, "ref", "v1"))
                    .put("/api/templates/catalogs/glavni").then().statusCode(422)
                    .body("violations[0].code", equalTo("CATALOG_SOURCE_INVALID"));
        }
        given().cookie("spaas_session", s).contentType(ContentType.JSON)
                .body(java.util.Map.of("url", "https://example.com/k.git", "ref", "main~1"))
                .put("/api/templates/catalogs/glavni").then().statusCode(422);

        given().cookie("spaas_session", s).contentType(ContentType.JSON)
                .body(java.util.Map.of("url", "https://example.com/k.git", "ref", "v1.0.0"))
                .put("/api/templates/catalogs/glavni").then().statusCode(200).body("commit", org.hamcrest.Matchers
                        .matchesPattern("[0-9a-f]{40}"));
        given().cookie("spaas_session", s).get("/api/templates/catalogs").then().statusCode(200)
                .body("name", contains("glavni"))
                .body("[0].ref", equalTo("v1.0.0"))
                .body("[0].commit", org.hamcrest.Matchers.nullValue())
                .body("[0].entries.size()", equalTo(0));
        given().cookie("spaas_session", s).contentType(ContentType.JSON)
                .body(java.util.Map.of("expectedHead", "x"))
                .post("/api/templates/catalogs/glavni/entries/demo/vendor").then().statusCode(422)
                .body("violations[0].code", equalTo("CATALOG_NOT_FETCHED"));
        given().cookie("spaas_session", s).contentType(ContentType.JSON).body(java.util.Map.of("commit", "abc"))
                .post("/api/templates/catalogs/glavni/pin").then().statusCode(422)
                .body("violations[0].code", equalTo("CATALOG_SOURCE_INVALID"));
        given().cookie("spaas_session", s).post("/api/templates/catalogs/nema/refresh").then().statusCode(404);
        given().cookie("spaas_session", s).delete("/api/templates/catalogs/glavni").then().statusCode(200);
        given().cookie("spaas_session", s).delete("/api/templates/catalogs/glavni").then().statusCode(404);
        given().get("/api/templates/catalogs").then().statusCode(401);
    }

    @Test
    void unknownTemplateIs404AndAuthIsRequired() {
        given().cookie("spaas_session", login()).get("/api/templates/nema").then().statusCode(404);
        given().get("/api/templates").then().statusCode(401);
    }
}
