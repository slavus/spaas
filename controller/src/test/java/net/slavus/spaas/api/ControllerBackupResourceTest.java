package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.util.Map;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.backup.ControllerBackupService;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** Backup kontrolera kroz API: samo {@code cluster.settings}, view-as ne pokreće, JVM bez restica kaže zašto. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ControllerBackupResourceTest {

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @BeforeEach
    void setUp() {
        RbacFixture.ensure(users, git);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    @Test
    void statusNeedsClusterSettingsAndSaysWhyItIsOff() {
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        Response r = as(admin).get("/api/system/controller-backup");
        r.then().statusCode(200);
        // u testu nema restica (kao JVM image)
        assertEquals(Boolean.FALSE, r.path("available"));
        assertEquals(ControllerBackupService.UNAVAILABLE, r.path("unavailableCode"));
        assertEquals(Boolean.FALSE, r.path("running"));
        assertFalse(r.asString().contains("RESTIC_"), r.asString());
        as(login("operator")).get("/api/system/controller-backup").then().statusCode(403);
        as(login("viewer")).get("/api/system/controller-backup").then().statusCode(403);
    }

    @Test
    void runIsRefusedWithoutResticWithoutRightsAndInViewAs() {
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        Response r = as(admin).post("/api/system/controller-backup/run");
        r.then().statusCode(422);
        assertEquals(ControllerBackupService.UNAVAILABLE, r.path("code"));
        as(login("operator")).post("/api/system/controller-backup/run").then().statusCode(403);

        as(admin).body(Map.of("username", "operator")).post("/api/auth/view-as").then().statusCode(204);
        try {
            Response v = as(admin).post("/api/system/controller-backup/run");
            v.then().statusCode(403);
            assertEquals("VIEW_AS_READ_ONLY", v.path("code"));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }
}
