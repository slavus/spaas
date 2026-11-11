package net.slavus.spaas.auth;

import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.api.ApiTestResource;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** „Prikaži kao“: prava gledanog korisnika, samo čitanje, samo uz {@code users.manage}, zapisano u auditu. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ViewAsTest {

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    Audit audit;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString()))
                .thenReturn(new RecordingExecutor().spaasCaddy("/services/caddy"));
        RbacFixture.ensure(users, git);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.removeRbac(git);
    }

    private static String admin() {
        return login("admin", RbacFixture.ADMIN_PASSWORD);
    }

    private static List<String> services(String token) {
        return as(token).get("/api/services").then().statusCode(200).extract().jsonPath().getList("name");
    }

    @Test
    void viewAsIsReadOnly() {
        String admin = admin();
        assertTrue(services(admin).size() > 1);
        as(admin).body(Map.of("username", "dev-x")).post("/api/auth/view-as").then().statusCode(204);

        assertEquals(List.of(X), services(admin));
        as(admin).get("/api/auth/me").then().statusCode(200).body("username", equalTo("admin"))
                .body("viewAs", equalTo("dev-x")).body("cluster", equalTo(List.of()))
                .body("services." + X, hasItem("svc.deploy"));
        // prava gledanog korisnika i za čitanje: ono što dev ne vidi je 404 i u načinu „prikaži kao“
        as(admin).get("/api/services/" + RbacFixture.Y).then().statusCode(404);
        as(admin).get("/api/audit").then().statusCode(403);

        Map<String, Object> body = RbacFixture.saveBody(X, Map.of(), RbacFixture.COMPOSE, null,
                RbacFixture.head(admin));
        as(admin).body(body).put("/api/services/" + X).then().statusCode(403)
                .body("code", equalTo("VIEW_AS_READ_ONLY"));
        // ni drugi „prikaži kao“ ni izlaz drugim putem
        as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(403)
                .body("code", equalTo("VIEW_AS_READ_ONLY"));

        as(admin).delete("/api/auth/view-as").then().statusCode(204);
        as(admin).get("/api/auth/me").then().statusCode(200).body("viewAs", equalTo(null))
                .body("cluster", hasItem("users.manage"));
        assertTrue(services(admin).size() > 1);
        as(admin).body(body).put("/api/services/" + X).then().statusCode(200);
    }

    @Test
    void viewAsNeedsUsersManage() {
        // operater ima sva prava osim users.manage, cluster.settings i svc.access
        as(login("operator")).body(Map.of("username", "dev-x")).post("/api/auth/view-as").then().statusCode(403)
                .body("perm", equalTo("users.manage"));
        as(login("dev-x")).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(403);
    }

    @Test
    void viewAsBreakglassRefused() {
        String admin = admin();
        as(admin).body(Map.of("username", "breakglass")).post("/api/auth/view-as").then().statusCode(422)
                .body("code", equalTo("VIEW_AS_BREAKGLASS"));
        as(admin).body(Map.of("username", "BreakGlass")).post("/api/auth/view-as").then().statusCode(422)
                .body("code", equalTo("VIEW_AS_BREAKGLASS"));
        as(admin).body(Map.of("username", "admin")).post("/api/auth/view-as").then().statusCode(422)
                .body("code", equalTo("VIEW_AS_SELF"));
        as(admin).body(Map.of("username", "nema-ga-" + System.nanoTime())).post("/api/auth/view-as").then()
                .statusCode(404).body("code", equalTo("USER_NOT_FOUND"));
        as(admin).body(Map.of()).post("/api/auth/view-as").then().statusCode(404);
        as(admin).get("/api/auth/me").then().statusCode(200).body("viewAs", equalTo(null));
        // breakglass gledan izravno kroz sesiju (npr. stari zapis): bez ikakvih prava, ne kao admin
        String token = sessions.create(new Principal("admin", Principal.LOCAL, java.util.Set.of(), "breakglass"));
        as(token).get("/api/services").then().statusCode(200).body("size()", equalTo(0));
        as(token).get("/api/auth/me").then().statusCode(200).body("cluster", equalTo(List.of()));
    }

    @Inject
    SessionStore sessions;

    @Test
    void viewAsAudited() {
        // audit se ne briše: ciljni korisnik jedinstven po pokretanju
        String target = "va-" + System.nanoTime();
        users.create(target, RbacFixture.PASSWORD.toCharArray());
        String admin = admin();
        as(admin).body(Map.of("username", target)).post("/api/auth/view-as").then().statusCode(204);
        as(admin).get("/api/auth/me").then().statusCode(200).body("viewAs", equalTo(target))
                .body("services", equalTo(Map.of()));
        as(admin).delete("/api/auth/view-as").then().statusCode(204);
        List<AuditEntry> rows = audit.query("admin", "prikaz kao", target, null, 10).entries();
        assertEquals(1, rows.size(), rows.toString());
        assertEquals(target, rows.getFirst().object());
    }
}
