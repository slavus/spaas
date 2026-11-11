package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.COMPOSE;
import static net.slavus.spaas.rbac.RbacFixture.T;
import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.head;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static net.slavus.spaas.rbac.RbacFixture.saveBody;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** Provjere prava po poljima spremanja i stvaranja servisa. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceResourceRbacTest {

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .spaasCaddy("/services/caddy"));
        RbacFixture.ensure(users, git);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.removeRbac(git);
    }

    /** .env bez promjene: obična varijabla s trenutnom vrijednošću, tajna zadržana (null). */
    private List<Map<String, Object>> env(String host, Map<String, Object> dbPass) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(Map.of("key", "N8N_HOST", "value", host, "secret", false));
        out.add(dbPass);
        return out;
    }

    private static Map<String, Object> keepSecret() {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("key", "DB_PASS");
        e.put("value", null);
        e.put("secret", true);
        return e;
    }

    private String currentHost(String token) {
        return as(token).get("/api/services/" + X).then().statusCode(200)
                .extract().path("env.find { it.key == 'N8N_HOST' }.value");
    }

    @Test
    void clearingSecretFlagNeedsSecretsPerm() {
        String dev = login("dev-x");
        String host = currentHost(dev);
        byte[] before = git.read(RepoPaths.envAge(X)).orElseThrow();
        String headBefore = head(dev);
        Map<String, Object> unflag = new LinkedHashMap<>();
        unflag.put("key", "DB_PASS");
        unflag.put("value", null);
        unflag.put("secret", false);
        as(dev).body(saveBody(X, Map.of(), COMPOSE, env(host, unflag), headBefore)).put("/api/services/" + X)
                .then().statusCode(403).body("code", equalTo("SECRET_FLAG_NEEDS_SECRETS"))
                .body("perm", equalTo("svc.secrets"));
        // i s novom vrijednošću: skidanje oznake traži svc.secrets
        Map<String, Object> withValue = new LinkedHashMap<>(unflag);
        withValue.put("value", "nova");
        as(dev).body(saveBody(X, Map.of(), COMPOSE, env(host, withValue), headBefore)).put("/api/services/" + X)
                .then().statusCode(403).body("code", equalTo("SECRET_FLAG_NEEDS_SECRETS"));
        assertArrayEquals(before, git.read(RepoPaths.envAge(X)).orElseThrow(), ".env.age se ne smije promijeniti");
        assertEquals(headBefore, head(dev));
        // vlasnik ima svc.secrets: prolazi provjeru prava, a staro pravilo traži novu vrijednost
        String owner = login("owner-x");
        as(owner).body(saveBody(X, Map.of(), COMPOSE, env(host, unflag), headBefore)).put("/api/services/" + X)
                .then().statusCode(422);
    }

    @Test
    void envChangeNeedsEnvPerm() {
        String deployer = login("deployer-x");
        String host = currentHost(deployer);
        Response r = as(deployer).body(saveBody(X, Map.of(), COMPOSE, env(host + ".promjena", keepSecret()),
                head(deployer))).put("/api/services/" + X);
        r.then().statusCode(403).body("perm", equalTo("svc.env"));
        // komentar je također promjena .env-a
        Map<String, Object> commented = new LinkedHashMap<>(Map.of("key", "N8N_HOST", "value", host, "secret", false,
                "comment", "# komentar"));
        as(deployer).body(saveBody(X, Map.of(), COMPOSE, List.of(commented, keepSecret()), head(deployer)))
                .put("/api/services/" + X).then().statusCode(403).body("perm", equalTo("svc.env"));
        // compose bez diranja .env-a (env == null) smije
        as(deployer).body(saveBody(X, Map.of(), COMPOSE.replace("256M", "300M"), null, head(deployer)))
                .put("/api/services/" + X).then().statusCode(200);
        // isti .env poslan natrag nije promjena
        as(deployer).body(saveBody(X, Map.of(), COMPOSE, env(host, keepSecret()), head(deployer)))
                .put("/api/services/" + X).then().statusCode(200);
        // dev ima svc.env
        String dev = login("dev-x");
        as(dev).body(saveBody(X, Map.of(), COMPOSE, env(host + ".dev", keepSecret()), head(dev)))
                .put("/api/services/" + X).then().statusCode(200);
        as(dev).body(saveBody(X, Map.of(), COMPOSE, env(host, keepSecret()), head(dev)))
                .put("/api/services/" + X).then().statusCode(200);
    }

    @Test
    void teamChangeNeedsAccessAndTargetTeam() {
        String other = login("teamer2");
        as(other).body(saveBody(T, Map.of("tim", "web"), COMPOSE, null, head(other))).put("/api/services/" + T)
                .then().statusCode(403).body("code", equalTo("TEAM_CHANGE_FORBIDDEN"))
                .body("perm", equalTo("svc.create"));
        String dev = login("dev-x");
        as(dev).body(saveBody(X, Map.of("tim", "web"), COMPOSE, null, head(dev))).put("/api/services/" + X)
                .then().statusCode(403).body("code", equalTo("TEAM_CHANGE_FORBIDDEN"))
                .body("perm", equalTo("svc.access"));
        String teamer = login("teamer");
        as(teamer).body(saveBody(T, Map.of("tim", "web"), COMPOSE, null, head(teamer))).put("/api/services/" + T)
                .then().statusCode(200);
        as(teamer).get("/api/services/" + T).then().statusCode(200).body("spec.labels.tim", equalTo("web"));
        // natrag u office: na tom timu nema svc.create
        as(teamer).body(saveBody(T, Map.of("tim", "office"), COMPOSE, null, head(teamer))).put("/api/services/" + T)
                .then().statusCode(403).body("code", equalTo("TEAM_CHANGE_FORBIDDEN"));
        // bez tima: samo s svc.create na klasteru
        as(teamer).body(saveBody(T, Map.of(), COMPOSE, null, head(teamer))).put("/api/services/" + T)
                .then().statusCode(403).body("code", equalTo("TEAM_CHANGE_FORBIDDEN"));
    }

    @Test
    void adminsChangeNeedsOwnerPerms() {
        String granter = login("access-x");
        Map<String, Object> body = saveBody(X, Map.of(), COMPOSE, null, head(granter));
        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) body.get("spec");
        spec.put("admins", List.of("access-x"));
        as(granter).body(body).put("/api/services/" + X).then().statusCode(403)
                .body("code", equalTo("ADMINS_CHANGE_FORBIDDEN"));
        String owner = login("owner-x");
        body.put("expectedHead", head(owner));
        spec.put("admins", List.of("owner-x"));
        as(owner).body(body).put("/api/services/" + X).then().statusCode(200);
    }

    private static Map<String, Object> createBody(String name, String team, String head) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("compose", COMPOSE);
        b.put("env", List.of());
        b.put("name", name);
        b.put("node", "edge");
        b.put("message", name + ": novi");
        b.put("apply", false);
        b.put("expectedHead", head);
        if (team != null) b.put("team", team);
        return b;
    }

    @Test
    void createChecksLabelScope() {
        String creator = login("creator-web");
        as(creator).body(createBody("rbac-web0", null, head(creator))).post("/api/services").then().statusCode(403)
                .body("perm", equalTo("svc.create"));
        as(creator).body(createBody("rbac-web0", "office", head(creator))).post("/api/services").then()
                .statusCode(403);
        as(creator).body(createBody("rbac-web1", "web", head(creator))).post("/api/services").then()
                .statusCode(200);
        as(creator).get("/api/services/rbac-web1").then().statusCode(200).body("spec.labels.tim", equalTo("web"));
        // PUT na nepostojeći servis stvara ga, pa traži isto pravo (i ne smije se vidjeti kao postojeći)
        as(login("dev-x")).body(saveBody("rbac-novi", Map.of(), COMPOSE, null, head(creator)))
                .put("/api/services/rbac-novi").then().statusCode(404);
    }
}
