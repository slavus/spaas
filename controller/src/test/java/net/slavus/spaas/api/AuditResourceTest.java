package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import net.slavus.spaas.auth.Audit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Uz testni repo: prava za prijavu čitaju se iz gita (početni rbac.yml zapisuje RbacBootstrap pri pokretanju). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class AuditResourceTest {

    @Inject
    Audit audit;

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
    void listFiltersAndPages() {
        // baza testova ostaje između pokretanja, a audit se ne može brisati: korisnik je jedinstven po pokretanju
        String u = "audit-" + System.nanoTime();
        audit.record(u, "audit-proba", "outline", "detalj", "10.1.2.3");
        audit.record(u, "audit-proba", "gitea");

        api().get("/api/audit?user=" + u + "&action=audit-proba").then().statusCode(200)
                .body("entries.size()", equalTo(2))
                .body("entries[0].object", equalTo("gitea"))
                .body("entries[1].detail", equalTo("detalj"))
                .body("entries[1].ip", equalTo("10.1.2.3"))
                .body("entries.username", everyItem(equalTo(u)))
                .body("next", nullValue());

        int newest = api().get("/api/audit?user=" + u + "&limit=1").then().statusCode(200)
                .body("entries.size()", equalTo(1)).body("next", notNullValue())
                .extract().path("next");
        api().get("/api/audit?user=" + u + "&limit=1&before=" + newest).then().statusCode(200)
                .body("entries[0].object", equalTo("outline"));
        api().get("/api/audit?q=GITEA&user=" + u).then().statusCode(200).body("entries.size()", equalTo(1));
        api().get("/api/audit?limit=1000").then().statusCode(200).body("entries.size()", lessThanOrEqualTo(200));
    }

    @Test
    void actionsAndVerify() {
        api().get("/api/audit/actions").then().statusCode(200).body("$", hasItem("prijava"));
        api().get("/api/audit/verify").then().statusCode(200)
                .body("ok", equalTo(true)).body("brokenAt", nullValue());
    }

    @Test
    void needsSession() {
        given().get("/api/audit").then().statusCode(401);
    }
}
