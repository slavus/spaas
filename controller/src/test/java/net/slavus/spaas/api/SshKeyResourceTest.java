package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** SSH ključ korisnika: sam korisnik ({@code /api/auth/ssh-key}) i admin ({@code /api/users/{u}/ssh-key}). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SshKeyResourceTest {

    /** Svjež ključ (zajednički testni repo može već imati TestKeys.PUBLIC kao ključ klastera ili opozvan). */
    static final String KEY = fresh();

    static String fresh() {
        byte[] pub = new byte[32];
        new java.security.SecureRandom().nextBytes(pub);
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(4 + 11 + 4 + 32);
        b.putInt(11).put("ssh-ed25519".getBytes(StandardCharsets.US_ASCII)).putInt(32).put(pub);
        return "ssh-ed25519 " + java.util.Base64.getEncoder().encodeToString(b.array());
    }

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor());
        RbacFixture.ensure(users, git);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    private String repo(String path) {
        return git.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    @Test
    void viewAsCannotSetKey() {
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).body(Map.of("key", KEY)).put("/api/auth/ssh-key").then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
            as(admin).delete("/api/auth/ssh-key").then().statusCode(403).body("code", equalTo("VIEW_AS_READ_ONLY"));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
        assertFalse(git.read("cluster/user-keys/admin.pub").isPresent());
        assertFalse(git.read("cluster/user-keys/viewer.pub").isPresent());
    }

    @Test
    void ownKeySetAndRemoved() {
        String op = login("operator");
        as(op).get("/api/auth/ssh-key").then().statusCode(200).body("key", equalTo(null));
        as(op).body(Map.of("key", "command=\"/bin/sh\" " + KEY)).put("/api/auth/ssh-key").then()
                .statusCode(422).body("code", equalTo("SSH_KEY_INVALID"));
        as(op).body(Map.of("key", KEY + " laptop")).put("/api/auth/ssh-key").then().statusCode(200)
                .body("commit", notNullValue()).body("fingerprint", notNullValue());
        String stored = repo("cluster/user-keys/operator.pub");
        assertTrue(stored.equals(KEY + " spaas-user:operator\n"), stored);
        assertTrue(git.log(1, null).get(0).source() == net.slavus.spaas.repo.CommitSource.GUI);
        as(op).get("/api/auth/ssh-key").then().statusCode(200)
                .body("key", equalTo(KEY + " spaas-user:operator"));
        as(login("admin", RbacFixture.ADMIN_PASSWORD)).get("/api/users").then().statusCode(200)
                .body("find { it.username == 'operator' }.hasSshKey", equalTo(true));

        as(op).delete("/api/auth/ssh-key").then().statusCode(200);
        assertFalse(git.read("cluster/user-keys/operator.pub").isPresent());
        as(op).delete("/api/auth/ssh-key").then().statusCode(404).body("code", equalTo("SSH_KEY_NOT_FOUND"));
    }

    @Test
    void adminSetsKeyForUserWithUsersManage() {
        as(login("operator")).body(Map.of("key", KEY)).put("/api/users/viewer/ssh-key").then()
                .statusCode(403);
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("key", KEY)).put("/api/users/nema-ga/ssh-key").then().statusCode(404);
        as(admin).body(Map.of("key", KEY)).put("/api/users/breakglass/ssh-key").then().statusCode(422);
        as(admin).body(Map.of("key", KEY)).put("/api/users/viewer/ssh-key").then().statusCode(200);
        as(admin).get("/api/users/viewer/ssh-key").then().statusCode(200)
                .body("key", equalTo(KEY + " spaas-user:viewer")).body("setBy", equalTo("admin"))
                .body("ldapSyncOff", equalTo(false));
        // korisnik vidi tko mu je postavio ključ
        as(login("viewer")).get("/api/auth/ssh-key").then().statusCode(200).body("setBy", equalTo("admin"));
        as(admin).delete("/api/users/viewer/ssh-key").then().statusCode(200);
        as(admin).get("/api/users/viewer/ssh-key").then().statusCode(200).body("key", equalTo(null));
    }

    @Test
    void newLocalUserDoesNotInheritLeftoverKey() {
        String name = "ostatak-" + System.nanoTime();
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                Map.of("cluster/user-keys/" + name + ".pub", (KEY + " spaas-user:" + name
                        + "\n").getBytes(StandardCharsets.UTF_8)), java.util.Set.of(), "test: ostatak", "test"));
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("username", name, "displayName", "", "password", RbacFixture.PASSWORD))
                .post("/api/users").then().statusCode(201).body("hasSshKey", equalTo(false));
        assertFalse(git.read("cluster/user-keys/" + name + ".pub").isPresent());
    }
}
