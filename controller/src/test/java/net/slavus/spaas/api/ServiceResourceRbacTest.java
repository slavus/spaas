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
        RbacFixture.resetRbac(git);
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
    void devCannotDeployLdapService() {
        // rbac-x je (za ovaj test) interni LDAP klastera: izmjene na njemu traže users.manage
        RbacFixture.writeRbac(git, RbacFixture.RBAC + """
                ldap:
                  service: {service: rbac-x, container: web, port: 80}
                """);
        try {
            String dev = login("dev-x");
            String host = currentHost(dev);
            as(dev).body(saveBody(X, Map.of(), COMPOSE, env(host + ".ldap", keepSecret()), head(dev)))
                    .put("/api/services/" + X).then().statusCode(403);
            as(dev).get("/api/services/" + X).then().statusCode(200);
            as(dev).get("/api/auth/me").then().statusCode(200)
                    .body("services.'rbac-x'", org.hamcrest.Matchers.contains("svc.view", "svc.logs"));
            // operator (node.manage, bez users.manage) ne premješta LDAP servis
            String operator = login("operator");
            as(operator).body(Map.of("node", "edge", "confirmName", X)).post("/api/services/" + X + "/move")
                    .then().statusCode(403).body("perm", equalTo("users.manage"));
        } finally {
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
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
        // teamer3 ima svc.access i svc.create u timu web, ali bi tamo kao owner dobio više nego na servisu sada
        String t3 = login("teamer3");
        as(t3).body(saveBody(T, Map.of("tim", "web"), COMPOSE, null, head(t3))).put("/api/services/" + T)
                .then().statusCode(403).body("code", equalTo("TEAM_CHANGE_FORBIDDEN"));
        // svc.create samo kroz dodjelu na ime servisa nije dovoljan za novu oznaku
        String granter = login("access-x");
        as(granter).body(saveBody(X, Map.of("tim", "web"), COMPOSE, null, head(granter))).put("/api/services/" + X)
                .then().statusCode(403).body("code", equalTo("TEAM_CHANGE_FORBIDDEN"))
                .body("perm", equalTo("svc.create"));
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
    void meListsCreateTeams() {
        // creator-web: svc.create na oznaci tim=web; teamer3: owner i creator na tim=web, owner na rbac-t
        as(login("creator-web")).get("/api/auth/me").then().statusCode(200)
                .body("createTeams", org.hamcrest.Matchers.contains("web"));
        as(login("dev-x")).get("/api/auth/me").then().statusCode(200)
                .body("createTeams", org.hamcrest.Matchers.empty());
        // svc.create na klasteru nije tim (GUI tada nudi slobodan unos)
        as(login("operator")).get("/api/auth/me").then().statusCode(200)
                .body("createTeams", org.hamcrest.Matchers.empty());
    }

    /** Tim u kartici Postavke ({@code PUT …/settings}) ima isto pravilo kao promjena oznaka u {@code PUT}. */
    @Test
    void settingsTeamChangeChecksLabelScope() {
        // postavke se uvijek primjenjuju: deploy čeka da kontejneri rade
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .spaasCaddy("/services/caddy").when("ps --format json", new net.slavus.spaas.node.ExecResult(0,
                        "{\"Service\":\"web\",\"State\":\"running\",\"Health\":\"\"}\n", "")));
        String dev = login("dev-x");
        as(dev).body(Map.of("team", "web", "limits", Map.of(), "expectedHead", head(dev)))
                .put("/api/services/" + X + "/settings").then().statusCode(403)
                .body("code", equalTo("TEAM_CHANGE_FORBIDDEN")).body("perm", equalTo("svc.access"));
        String granter = login("access-x");
        as(granter).body(Map.of("team", "web", "limits", Map.of(), "expectedHead", head(granter)))
                .put("/api/services/" + X + "/settings").then().statusCode(403)
                .body("code", equalTo("TEAM_CHANGE_FORBIDDEN")).body("perm", equalTo("svc.create"));
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).get("/api/services/" + X).then().statusCode(200)
                .body("spec.labels.tim", org.hamcrest.Matchers.nullValue());
        as(admin).body(Map.of("team", "web", "limits", Map.of(), "expectedHead", head(admin)))
                .put("/api/services/" + X + "/settings").then().statusCode(200);
        as(admin).get("/api/services?team=web").then().statusCode(200)
                .body("name", org.hamcrest.Matchers.hasItem(X))
                .body("find { it.name == '" + X + "' }.labels.tim", equalTo("web"));
        as(admin).get("/api/services?team=office").then().statusCode(200)
                .body("name", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(X)));
        as(admin).body(Map.of("team", "", "limits", Map.of(), "expectedHead", head(admin)))
                .put("/api/services/" + X + "/settings").then().statusCode(200);
        as(admin).get("/api/services/" + X).then().statusCode(200)
                .body("spec.labels.tim", org.hamcrest.Matchers.nullValue());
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
        // natrag bez admins, da ostali testovi spremaju isti spec
        spec.remove("admins");
        body.put("expectedHead", head(owner));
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
        // PUT ne stvara servis: bez prava na klasteru 404 (servis se ne vidi), admin dobiva 422 USE_POST_SERVICES
        as(login("dev-x")).body(saveBody("rbac-novi", Map.of(), COMPOSE, null, head(creator)))
                .put("/api/services/rbac-novi").then().statusCode(404);
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(saveBody("rbac-novi", Map.of(), COMPOSE, null, head(admin)))
                .put("/api/services/rbac-novi").then().statusCode(422)
                .body("violations[0].code", equalTo("USE_POST_SERVICES"));
        // svc.create dodijeljen na ime budućeg servisa ne vrijedi za stvaranje
        String named = login("namecreator");
        as(named).body(createBody("rbac-novi", null, head(named))).post("/api/services").then().statusCode(403)
                .body("perm", equalTo("svc.create"));
    }

    @Test
    void publicPortsNeedClusterSettings() {
        String deployer = login("deployer-x");
        Map<String, Object> body = saveBody(X, Map.of(), COMPOSE, null, head(deployer));
        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) body.get("spec");
        spec.put("hostPort", 18080);
        as(deployer).body(body).put("/api/services/" + X).then().statusCode(403)
                .body("perm", equalTo("cluster.settings"));
        spec.remove("hostPort");
        spec.put("l4", List.of(Map.of("port", 6000, "protocol", "tcp", "container", "web", "containerPort", 5678,
                "tls", "none")));
        as(deployer).body(body).put("/api/services/" + X).then().statusCode(403)
                .body("perm", equalTo("cluster.settings"));
        // Postavke: L4 rute isto; bez l4 (null) prolazi provjeru prava
        as(deployer).body(Map.of("l4", List.of(Map.of("port", 6000, "protocol", "tcp", "container", "web",
                "containerPort", 5678, "tls", "none")), "expectedHead", head(deployer)))
                .put("/api/services/" + X + "/settings").then().statusCode(403)
                .body("perm", equalTo("cluster.settings"));
        as(deployer).body(Map.of("expectedHead", head(deployer))).put("/api/services/" + X + "/settings")
                .then().statusCode(org.hamcrest.Matchers.not(403));
    }

    @Test
    void restoreCopyToOtherNodeNeedsNodeManage() {
        String owner = login("owner-x");
        as(owner).body(Map.of("target", "copy", "copyNode", "n2")).post("/api/services/" + X + "/restore/plan")
                .then().statusCode(403).body("perm", equalTo("node.manage"));
        as(owner).body(Map.of("target", "copy", "copyNode", "n2", "confirmName", X))
                .post("/api/services/" + X + "/restore").then().statusCode(403).body("perm", equalTo("node.manage"));
        // isti node: samo svc.restore
        as(owner).body(Map.of("target", "copy", "copyNode", "edge")).post("/api/services/" + X + "/restore/plan")
                .then().statusCode(org.hamcrest.Matchers.not(403));
    }
}
