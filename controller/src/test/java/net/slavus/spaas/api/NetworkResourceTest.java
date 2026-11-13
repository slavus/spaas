package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.net.NetworkPreflight;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** Postavke → Klaster → Mreža: provjera, prebacivanje i nastavak ({@code cluster.settings}). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class NetworkResourceTest {

    @Inject
    GitStore git;

    @Inject
    UserStore users;

    @InjectMock
    NodeExecutors executors;

    @InjectMock
    NetworkPreflight preflight;

    String token;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor());
        Mockito.when(preflight.check(Mockito.any(), Mockito.any())).thenReturn(new NetworkPreflight.Preflight(
                List.of(), List.of(new NetworkPreflight.Problem("FIREWALL_DEFERRED", "edge", "vatrozid odgođen")),
                List.of()));
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    @Test
    void statusAndPreflight() {
        api().get("/api/cluster/network").then().statusCode(200)
                .body("network", equalTo("wireguard"))
                .body("migration", nullValue())
                .body("head", equalTo(git.head()));
        api().get("/api/cluster/network/preflight?to=swarm").then().statusCode(200)
                .body("blockers.size()", equalTo(0))
                .body("warnings[0].code", equalTo("FIREWALL_DEFERRED"));
        api().get("/api/cluster/network/preflight?to=ipsec").then().statusCode(422)
                .body("violations[0].code", equalTo("NETWORK_INVALID"));
    }

    @Test
    void staleHead409() {
        api().body(Map.of("to", "swarm", "expectedHead", "stari", "acceptRisks", List.of("FIREWALL_DEFERRED")))
                .post("/api/cluster/network").then().statusCode(409)
                .body("currentHead", equalTo(git.head()));
        api().body(Map.of("expectedHead", git.head())).post("/api/cluster/network/resume").then().statusCode(422)
                .body("violations[0].code", equalTo("MIGRATION_NONE"));
    }

    @Test
    void unacceptedRisk422() {
        String head = git.head();
        api().body(Map.of("to", "swarm", "expectedHead", head, "acceptRisks", List.of()))
                .post("/api/cluster/network").then().statusCode(422)
                .body("violations[0].code", equalTo("RISK_NOT_ACCEPTED"))
                .body("violations[0].container", equalTo("edge"));
        assertEquals(head, git.head(), "ništa nije commitano");
        // mreža koju klaster već ima
        api().body(Map.of("to", "wireguard", "expectedHead", head)).post("/api/cluster/network").then()
                .statusCode(422).body("violations[0].code", equalTo("NETWORK_UNCHANGED"));
    }

    @Test
    void viewAs403() {
        RbacFixture.ensure(users, git);
        try {
            String admin = RbacFixture.login("admin", RbacFixture.ADMIN_PASSWORD);
            RbacFixture.as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
            RbacFixture.as(admin).body(Map.of("to", "swarm", "expectedHead", git.head()))
                    .post("/api/cluster/network").then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
            RbacFixture.as(admin).body(Map.of("expectedHead", git.head()))
                    .post("/api/cluster/network/resume").then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
            RbacFixture.as(admin).delete("/api/auth/view-as").then().statusCode(204);
            // čitanje i provjera traže cluster.settings
            String viewer = RbacFixture.login("viewer");
            RbacFixture.as(viewer).get("/api/cluster/network").then().statusCode(403);
            RbacFixture.as(viewer).get("/api/cluster/network/preflight?to=swarm").then().statusCode(403);
        } finally {
            RbacFixture.resetRbac(git);
        }
    }
}
