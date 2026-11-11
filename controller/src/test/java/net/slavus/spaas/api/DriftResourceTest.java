package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class DriftResourceTest {

    @Inject
    DataSource ds;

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

    private void sql(String statement) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(statement)) {
            ps.executeUpdate();
        }
    }

    @Test
    void legacyEndpointsStillWork() throws Exception {
        // stari put /api/drift/{service}/... i novi /api/drift/service/{service}/... vode na isto
        api().post("/api/drift/nema-me/accept").then().statusCode(404).body(containsString("nema-me"));
        api().post("/api/drift/nema-me/accept?revertUnapplied=true").then().statusCode(404);
        api().post("/api/drift/nema-me/overwrite").then().statusCode(404);
        api().contentType(ContentType.JSON).body("{\"files\":[\".env\"],\"revertUnapplied\":false}")
                .post("/api/drift/service/nema-me/accept").then().statusCode(404).body(containsString("nema-me"));
        api().contentType(ContentType.JSON).body("{}").post("/api/drift/service/nema-me/accept").then()
                .statusCode(404);
        api().post("/api/drift/service/nema-me/overwrite").then().statusCode(404);
        api().contentType(ContentType.JSON).body("{}").post("/api/drift/nesto/x/accept").then().statusCode(422);
        api().post("/api/drift/nesto/x/overwrite").then().statusCode(422);
        api().contentType(ContentType.JSON).body("{}").post("/api/drift/service/Krivo..ime/accept").then()
                .statusCode(422);

        sql("INSERT INTO drift(kind, subject, node, detected_at, diff, files, accept_blocked) VALUES ('caddy', 'edge',"
                + " 'edge', '2026-11-10T10:00:00Z', '=== Caddyfile ===\n-a\n+b\n', 'Caddyfile', 'generirani dio')");
        try {
            api().get("/api/drift").then().statusCode(200)
                    .body("find { it.kind == 'caddy' }.subject", equalTo("edge"))
                    .body("find { it.kind == 'caddy' }.files", hasItem("Caddyfile"))
                    .body("find { it.kind == 'caddy' }.acceptBlocked", equalTo("generirani dio"));
            api().contentType(ContentType.JSON).body("{}").post("/api/drift/caddy/edge/accept").then().statusCode(422)
                    .body(containsString("DRIFT_NOT_ACCEPTABLE")).body(containsString("generirani dio"));
        } finally {
            sql("DELETE FROM drift WHERE kind = 'caddy'");
        }
    }
}
