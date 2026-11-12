package net.slavus.spaas.logs;

import static net.slavus.spaas.rbac.RbacFixture.T;
import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.Y;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.api.ApiTestResource;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** Ponovna provjera prava toka logova sa stvarnim sesijama, {@code rbac.yml} i oznakama servisa iz gita. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StreamAuthTest {

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    DataSource ds;

    @Inject
    StreamAuth auth;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor());
        RbacFixture.ensure(users, git);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    private boolean logs(String token, String svc) {
        return auth.allowed(token, svc, Perm.SVC_LOGS, null);
    }

    @Test
    void sameRulesAsRequiresOnService() {
        String viewer = login("viewer");
        assertTrue(logs(viewer, X));
        assertFalse(logs(viewer, Y), "nevidljiv servis");
        assertFalse(logs(viewer, "nema-ga"));
        // deployer vidi servis, ali nema svc.logs
        assertFalse(logs(login("deployer-x"), X));
        assertFalse(logs(null, X));
        assertFalse(logs("izmišljen", X));
    }

    @Test
    void expiredSessionDenied() throws Exception {
        String teamer2 = login("teamer2");
        assertTrue(logs(teamer2, T));
        // provjera ne osvježava aktivnost sesije (tok ne drži neaktivnu sesiju živom); zahtjev bi je osvježio
        String fiveMinAgo = java.time.Instant.now().minusSeconds(300).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                .toString();
        update("UPDATE sessions SET last_seen = '" + fiveMinAgo + "' WHERE username = 'teamer2'");
        assertTrue(logs(teamer2, T));
        assertEquals(fiveMinAgo, lastSeen("teamer2").split(",")[0]);
        update("UPDATE sessions SET expires_at = '2000-01-01T00:00:00Z' WHERE username = 'teamer2'");
        assertFalse(logs(teamer2, T));
        String again = login("teamer2");
        assertTrue(logs(again, T));
        update("UPDATE sessions SET last_seen = '2000-01-01T00:00:00Z' WHERE username = 'teamer2'");
        assertFalse(logs(again, T), "neaktivna sesija");
    }

    @Test
    void logoutDenied() {
        String viewer = login("viewer");
        assertTrue(logs(viewer, X));
        as(viewer).post("/api/auth/logout").then().statusCode(204);
        assertFalse(logs(viewer, X));
    }

    @Test
    void roleRevokedDenied() {
        String viewer = login("viewer");
        assertTrue(logs(viewer, X));
        try {
            RbacFixture.writeRbac(git, RbacFixture.RBAC.replace(
                    "- {user: viewer, role: viewer, scope: \"service:rbac-x\"}\n", ""));
            assertFalse(logs(viewer, X));
        } finally {
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
        assertTrue(logs(viewer, X));
    }

    @Test
    void viewAsEndDenied() {
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
        try {
            assertTrue(auth.allowed(admin, X, Perm.SVC_LOGS, "viewer"));
            assertFalse(auth.allowed(admin, Y, Perm.SVC_LOGS, "viewer"), "prava gledanog korisnika");
            // tok otvoren kao admin ne vrijedi u načinu „prikaži kao“
            assertFalse(auth.allowed(admin, X, Perm.SVC_LOGS, null));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
        assertFalse(auth.allowed(admin, X, Perm.SVC_LOGS, "viewer"), "kraj načina „prikaži kao“");
        assertTrue(auth.allowed(admin, Y, Perm.SVC_LOGS, null));
    }

    @Test
    void teamLabelChangeDenies() {
        String office = login("viewer-office");
        String path = RepoPaths.appYml(T);
        byte[] before = git.read(path).orElseThrow();
        ServiceSpec spec = RepoYaml.read(before, ServiceSpec.class);
        try {
            // drugi testovi mijenjaju oznake servisa rbac-t: ovdje se postavljaju izričito
            commit(path, RepoYaml.write(labeled(spec, Map.of("tim", "office"))));
            assertTrue(logs(office, T));
            commit(path, RepoYaml.write(labeled(spec, Map.of("tim", "drugi"))));
            assertFalse(logs(office, T));
            commit(path, RepoYaml.write(labeled(spec, Map.of("tim", "office"))));
            assertTrue(logs(office, T));
        } finally {
            commit(path, before);
        }
    }

    private static ServiceSpec labeled(ServiceSpec s, Map<String, String> labels) {
        return new ServiceSpec(s.name(), s.node(), labels, s.domain(), s.expose(), s.hostPort(), s.backup(),
                s.admins(), s.adoption(), s.l4());
    }

    private void commit(String path, byte[] content) {
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of(path, content), Set.of(), "test: oznake", "test"));
    }

    private void update(String sql) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.executeUpdate();
        }
    }

    private String lastSeen(String user) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT group_concat(last_seen) FROM sessions WHERE username = ?")) {
            ps.setString(1, user);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }
}
