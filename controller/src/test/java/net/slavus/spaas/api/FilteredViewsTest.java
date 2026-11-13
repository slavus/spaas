package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.Y;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import javax.sql.DataSource;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** Popisi i pregledi s {@code @AnyUser} pokazuju samo ono što korisnik smije vidjeti. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FilteredViewsTest {

    /** Servis s oznakom {@code tim=office} i servis bez nje (samo za ovaj test, da drugi testovi ne mijenjaju tim). */
    static final String OFFICE = "flt-office";
    static final String OTHER = "flt-other";

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    JobService jobs;

    @Inject
    DataSource ds;

    @Inject
    net.slavus.spaas.sync.RepoWatcher watcher;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString()))
                .thenReturn(new RecordingExecutor().spaasCaddy("/services/caddy"));
        RbacFixture.ensure(users, git);
        for (String svc : List.of(OFFICE, OTHER)) {
            if (git.read(RepoPaths.appYml(svc)).isEmpty()) {
                TestServices.create(RbacFixture.saveBody(svc, OFFICE.equals(svc) ? Map.of("tim", "office") : Map.of(),
                        RbacFixture.COMPOSE, RbacFixture.defaultEnv(), git.head()));
            }
        }
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    private String admin() {
        return login("admin", RbacFixture.ADMIN_PASSWORD);
    }

    private static List<String> serviceNames(String token) {
        return as(token).get("/api/services").then().statusCode(200).extract().jsonPath().getList("name");
    }

    @Test
    void servicesFilteredByScope() {
        String admin = admin();
        List<String> all = serviceNames(admin);
        assertTrue(all.containsAll(List.of(OFFICE, OTHER, X, Y)), all.toString());

        List<String> seen = serviceNames(login("viewer-office"));
        assertTrue(seen.contains(OFFICE), seen.toString());
        assertFalse(seen.contains(OTHER), seen.toString());
        assertFalse(seen.contains(X), seen.toString());
        for (String s : seen) {
            assertEquals("office", as(admin).get("/api/services/" + s).then().statusCode(200).extract()
                    .path("spec.labels.tim"), s);
        }
        assertEquals(List.of(X), serviceNames(login("viewer")));
    }

    private String commit(Map<String, String> files, String message) {
        Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
        files.forEach((k, v) -> writes.put(k, v.getBytes(StandardCharsets.UTF_8)));
        return RepoLock.run(() -> CommitPush.run(git, git.head(), writes, Set.of(), message, "test"));
    }

    private static List<String> historyIds(String token) {
        return as(token).get("/api/history?limit=500").then().statusCode(200).extract().jsonPath()
                .getList("commits.id");
    }

    @Test
    void rbacAndSecretsCommitsNeedMoreThanNodeView() {
        String n = String.valueOf(System.nanoTime());
        String secrets = commit(Map.of("secrets/notes-" + n + ".txt", "s"), "test: tajne klastera");
        String cluster = commit(Map.of("cluster/notes-" + n + ".txt", "c"), "test: klaster");
        // operator ima node.view, ali ne users.manage ni cluster.settings
        String rbacCommit = git.log(50, RepoPaths.rbacYml()).get(0).id();
        String operator = login("operator");
        List<String> seen = historyIds(operator);
        assertTrue(seen.contains(cluster), seen.toString());
        assertFalse(seen.contains(secrets), seen.toString());
        assertFalse(seen.contains(rbacCommit), seen.toString());
        as(operator).get("/api/history/" + rbacCommit).then().statusCode(404);
        assertTrue(historyIds(admin()).containsAll(List.of(secrets, rbacCommit)));
    }

    @Test
    void systemNamedUserDoesNotOwnSystemJobs() {
        // račun imena spaas (npr. LDAP uid ili stari lokalni račun) nije „pokretač“ sustavskih poslova
        if (!users.exists("spaas")) {
            users.create("spaas", RbacFixture.PASSWORD.toCharArray());
        }
        CountDownLatch release = new CountDownLatch(1);
        try {
            RbacFixture.writeRbac(git, RbacFixture.RBAC + "- {user: spaas, role: dev, scope: \"service:" + X
                    + "\"}\n");
            String system = jobs.start("test sustavski posao", "spaas", j -> await(release));
            String token = login("spaas");
            as(token).get("/api/jobs/" + system).then().statusCode(404);
        } finally {
            release.countDown();
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
    }

    @Test
    void historyHidesOtherServicesAndClusterCommits() {
        String n = String.valueOf(System.nanoTime());
        String both = commit(Map.of("services/" + X + "/notes-" + n + ".txt", "a",
                "services/" + Y + "/notes-" + n + ".txt", "b"), "test: oba servisa");
        String cluster = commit(Map.of("cluster/notes-" + n + ".txt", "c"), "test: klaster");
        String own = commit(Map.of("services/" + X + "/notes2-" + n + ".txt", "d"), "test: samo x");

        String admin = admin();
        assertTrue(historyIds(admin).containsAll(List.of(both, cluster, own)));

        String viewer = login("viewer");
        List<String> seen = historyIds(viewer);
        assertTrue(seen.contains(own), seen.toString());
        assertFalse(seen.contains(both), seen.toString());
        assertFalse(seen.contains(cluster), seen.toString());
        as(viewer).get("/api/history/" + own).then().statusCode(200);
        as(viewer).get("/api/history/" + both).then().statusCode(404);
        as(viewer).get("/api/history/" + cluster.substring(0, 10)).then().statusCode(404);
        as(admin).get("/api/history/" + both).then().statusCode(200);
        // povijest servisa koji ne vidi: 404 kao nepostojeći servis
        as(viewer).get("/api/history?service=" + Y).then().statusCode(404);
        as(viewer).get("/api/history?area=caddy").then().statusCode(200);
        // limit vrijedi za vidljive commite (filtar ne skraćuje stranicu)
        List<String> one = as(viewer).get("/api/history?limit=1").then().statusCode(200).extract().jsonPath()
                .getList("commits.id");
        assertEquals(List.of(own), one);
    }

    @Test
    void jobOfOtherServiceHidden() {
        CountDownLatch release = new CountDownLatch(1);
        try {
            String other = jobs.start("test posao " + Y, "admin", Y, j -> await(release));
            String mine = jobs.start("test posao " + X, "admin", X, j -> await(release));
            String cluster = jobs.start("test posao klastera", "admin", j -> await(release));
            String started = jobs.start("test posao viewera", "viewer", j -> await(release));

            String viewer = login("viewer");
            as(viewer).get("/api/jobs/" + other).then().statusCode(404);
            as(viewer).get("/api/jobs/" + cluster).then().statusCode(404);
            as(viewer).get("/api/jobs/" + mine).then().statusCode(200).body("id", equalTo(mine));
            as(viewer).get("/api/jobs/" + started).then().statusCode(200);
            List<String> running = as(viewer).get("/api/history").then().statusCode(200).extract().jsonPath()
                    .getList("running.jobId");
            assertTrue(running.containsAll(List.of(mine, started)), running.toString());
            assertFalse(running.contains(other) || running.contains(cluster), running.toString());

            String admin = admin();
            for (String id : List.of(other, mine, cluster, started)) {
                as(admin).get("/api/jobs/" + id).then().statusCode(200);
            }
        } finally {
            release.countDown();
        }
    }

    private static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void sql(String statement) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate(statement);
        }
    }

    @Test
    void driftFilteredByService() throws Exception {
        String at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        sql("DELETE FROM drift WHERE subject IN ('" + X + "', '" + Y + "') OR kind IN ('caddy', 'node')");
        try {
            for (String[] r : List.of(new String[] {"service", X}, new String[] {"service", Y},
                    new String[] {"caddy", "edge"}, new String[] {"node", "edge"})) {
                sql("INSERT INTO drift(kind, subject, node, detected_at, diff, files, accept_blocked) VALUES ('"
                        + r[0] + "', '" + r[1] + "', 'edge', '" + at + "', 'x', '[]', NULL)");
            }
            List<String> viewer = as(login("viewer")).get("/api/drift").then().statusCode(200).extract()
                    .jsonPath().getList("subject");
            assertEquals(List.of(X), viewer);
            List<String> kinds = as(admin()).get("/api/drift").then().statusCode(200).extract().jsonPath()
                    .getList("kind");
            assertTrue(kinds.containsAll(List.of("service", "caddy", "node")), kinds.toString());
        } finally {
            sql("DELETE FROM drift WHERE subject IN ('" + X + "', '" + Y + "') OR kind IN ('caddy', 'node')");
        }
    }

    @Test
    void backupsOnlyForVisibleServices() throws Exception {
        String ts = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        sql("INSERT OR REPLACE INTO backup_snapshot(service, ts, status, location) VALUES ('" + X + "', '" + ts
                + "', 'ok', 'local')");
        sql("INSERT OR REPLACE INTO backup_snapshot(service, ts, status, location) VALUES ('" + Y + "', '" + ts
                + "', 'failed', 'local')");
        try {
            String viewer = login("viewer");
            assertEquals(List.of(X), as(viewer).get("/api/backups").then().statusCode(200).extract().jsonPath()
                    .getList("service"));
            as(viewer).get("/api/backups/last24h").then().statusCode(200).body("failed", equalTo(0));
            int adminFailed = as(admin()).get("/api/backups/last24h").then().statusCode(200).extract()
                    .path("failed");
            assertTrue(adminFailed >= 1);
            assertTrue(as(admin()).get("/api/backups").then().extract().jsonPath().getList("service")
                    .containsAll(List.of(X, Y)));
        } finally {
            sql("DELETE FROM backup_snapshot WHERE ts = '" + ts + "' AND service IN ('" + X + "', '" + Y + "')");
        }
    }

    @Test
    void statusShowsNodesOnlyWithNodeView() {
        as(login("viewer")).get("/api/status").then().statusCode(200)
                .body("nodes", equalTo(List.of())).body("edgeNode", nullValue())
                .body("clusterAttention", equalTo(List.of()));
        as(admin()).get("/api/status").then().statusCode(200).body("nodes", hasItem("edge"));
        // operater vidi nodeove, ali nema users.manage (pažnja breakglassa)
        as(login("operator")).get("/api/status").then().statusCode(200).body("nodes", hasItem("edge"))
                .body("clusterAttention", equalTo(List.of()));
    }

    /** Vrijeme sinkronizacije repoa samo uz {@code node.view} ili {@code svc.view} na bilo čemu. */
    @Test
    void statusSyncedAtOnlyWithSomeView() {
        watcher.sync();
        as(login("viewer")).get("/api/status").then().statusCode(200).body("syncedAt", not(nullValue()));
        // kreator na servisu koji još ne postoji ne vidi nijedan servis ni nodeove
        as(login("namecreator")).get("/api/status").then().statusCode(200).body("syncedAt", nullValue())
                .body("runtime", equalTo("docker"));
    }

    @Test
    void moveOptionsNeedNodeManage() {
        as(login("dev-x")).get("/api/services/" + X + "/move").then().statusCode(403)
                .body("perm", equalTo("node.manage"));
        as(login("viewer")).get("/api/services/" + Y + "/move").then().statusCode(403);
    }

    @Test
    void meListsPermsPerService() {
        String dev = login("dev-x");
        var me = as(dev).get("/api/auth/me").then().statusCode(200)
                .body("username", equalTo("dev-x")).body("source", equalTo("local"))
                .body("viewAs", nullValue()).body("rbacInvalid", nullValue()).body("mfa", equalTo(false))
                .body("cluster", equalTo(List.of()))
                .body("services." + X, hasItem("svc.deploy")).body("services." + X, not(hasItem("svc.delete")))
                .body("anyService", hasItem("svc.view")).body("anyService", not(hasItem("node.view")))
                .extract().jsonPath();
        assertEquals(Set.of(X), me.getMap("services").keySet());
        assertEquals(List.of("svc.view", "svc.logs", "svc.control", "svc.deploy", "svc.upgrade", "svc.env",
                "svc.backup"), me.getList("services." + X));

        var admin = as(admin()).get("/api/auth/me").then().statusCode(200).extract().jsonPath();
        assertTrue(admin.getList("cluster").containsAll(List.of("users.manage", "node.view", "svc.view")));
        assertTrue(admin.getMap("services").keySet().containsAll(List.of(X, Y, OFFICE)));
    }
}
