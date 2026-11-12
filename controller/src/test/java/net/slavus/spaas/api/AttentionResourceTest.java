package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.Y;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.attention.ServiceAttention;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** {@code GET /api/attention}: jedan popis, filtriran po stavci prema pravima. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttentionResourceTest {

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @InjectMock
    NodeAttention nodes;

    @InjectMock
    ServiceAttention services;

    @BeforeEach
    void setUp() {
        RbacFixture.ensure(users, git);
        Mockito.when(nodes.all()).thenReturn(Map.of("edge", List.of(new NodeAttention.Issue("node-disk", "warn",
                "disk / 80 % (prag 75 %)", "/"))));
        Mockito.when(services.issues(Mockito.anyString(), Mockito.any())).thenAnswer(i -> List.of(
                new Attention("backup-late", "warn", "backup servisa " + i.getArgument(0) + " kasni")));
    }

    @AfterEach
    void cleanUp() {
        if (git.read(RepoPaths.monitoringYml()).isPresent()) {
            RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(), Set.of(RepoPaths.monitoringYml()),
                    "test: bez monitoring.yml", "test"));
        }
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    private static List<String> keys(String token) {
        return as(token).get("/api/attention").then().statusCode(200).extract().jsonPath().getList("key");
    }

    @Test
    void viewerSeesOnlyOwnServiceItems() {
        List<String> admin = keys(login("admin", RbacFixture.ADMIN_PASSWORD));
        assertTrue(admin.containsAll(List.of("service:backup-late:" + X, "service:backup-late:" + Y,
                "node:node-disk:edge:/")), admin.toString());

        List<String> viewer = keys(login("viewer"));
        assertTrue(viewer.contains("service:backup-late:" + X), viewer.toString());
        assertFalse(viewer.contains("service:backup-late:" + Y), viewer.toString());
        assertTrue(viewer.stream().noneMatch(k -> k.startsWith("node:") || k.startsWith("cluster:")
                || k.startsWith("upgrade:")), viewer.toString());
    }

    @Test
    void viewAsSeesViewedUsersItems() {
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
        try {
            List<String> seen = keys(admin);
            assertTrue(seen.contains("service:backup-late:" + X), seen.toString());
            assertFalse(seen.contains("service:backup-late:" + Y), seen.toString());
            assertTrue(seen.stream().noneMatch(k -> k.startsWith("node:")), seen.toString());
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }

    @Test
    void monitoringInvalidNeedsClusterSettings() {
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(RepoPaths.monitoringYml(),
                "thresholds: { disk: 80, diskCritical: 70 }\n".getBytes(StandardCharsets.UTF_8)), Set.of(),
                "test: neispravan monitoring.yml", "test"));
        // operator ima node.view, ali ne cluster.settings
        List<String> operator = keys(login("operator"));
        assertTrue(operator.contains("node:node-disk:edge:/"), operator.toString());
        assertFalse(operator.contains("cluster:monitoring-invalid:"), operator.toString());
        List<String> admin = keys(login("admin", RbacFixture.ADMIN_PASSWORD));
        assertTrue(admin.contains("cluster:monitoring-invalid:"), admin.toString());
    }

    @Test
    void manualSiteCertificateNeedsClusterSettings() {
        List<NodeAttention.Issue> edge = List.of(new NodeAttention.Issue("cert-expiring", "warn",
                "certifikat rucno.test.local istječe za 5 dana", "rucno.test.local"),
                new NodeAttention.Issue("node-disk", "warn", "disk / 80 % (prag 75 %)", "/"));
        Mockito.when(nodes.all()).thenReturn(Map.of("edge", edge));
        Mockito.when(nodes.issues("edge")).thenReturn(edge);
        String operator = login("operator");
        assertFalse(keys(operator).contains("node:cert-expiring:edge:rucno.test.local"));
        List<String> perNode = as(operator).get("/api/attention/nodes/edge").then().statusCode(200).extract()
                .jsonPath().getList("kind");
        assertTrue(perNode.contains("node-disk") && !perNode.contains("cert-expiring"), perNode.toString());
        List<String> all = as(operator).get("/api/attention/nodes").then().statusCode(200).extract().jsonPath()
                .getList("edge.kind");
        assertFalse(all.contains("cert-expiring"), all.toString());
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        assertTrue(keys(admin).contains("node:cert-expiring:edge:rucno.test.local"));
        assertTrue(as(admin).get("/api/attention/nodes/edge").then().statusCode(200).extract().jsonPath()
                .<String>getList("kind").contains("cert-expiring"));
    }

    @Test
    void anonymousIsRejected() {
        io.restassured.RestAssured.given().get("/api/attention").then().statusCode(401);
    }
}
