package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.ADMIN_PASSWORD;
import static net.slavus.spaas.rbac.RbacFixture.COMPOSE;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.head;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static net.slavus.spaas.rbac.RbacFixture.saveBody;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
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

/** Kartica Pristup: tko ima pristup servisu (svi izvori), dodjela i uklanjanje izravne dodjele na servis. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccessResourceTest {

    static final String SVC = "acc-svc";
    static final String OTHER = "acc-other";
    static final String GROUP = "cn=acc,ou=groups,dc=example,dc=hr";

    static final String RBAC = """
            roles:
            - id: granter
              name: Developer s dodjelom
              perms: [svc.view, svc.logs, svc.control, svc.deploy, svc.upgrade, svc.env, svc.backup, svc.access]
            assignments:
            - {user: admin, role: admin, scope: cluster}
            - {user: acc-owner, role: owner, scope: "service:acc-svc"}
            - {user: acc-devacc, role: granter, scope: "service:acc-svc"}
            - {user: acc-team, role: viewer, scope: "label:tim=acc"}
            - {user: acc-other, role: viewer, scope: "service:acc-other"}
            ldap:
              enabled: true
              url: ldaps://ldap.example.invalid:636
              syncMinutes: 0
              groups:
              - {group: "cn=acc,ou=groups,dc=example,dc=hr", role: dev, scope: "service:acc-svc"}
            """;

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    DataSource ds;

    @BeforeEach
    void setUp() throws Exception {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .spaasCaddy("/services/caddy"));
        for (String u : List.of("acc-owner", "acc-devacc", "acc-team", "acc-other", "acc-new", "acc-new2")) {
            if (!users.exists(u)) {
                users.create(u, RbacFixture.PASSWORD.toCharArray());
            }
        }
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ldap_user(username, dn, display_name, mail, groups, last_sync, last_login, disabled)"
                        + " VALUES ('acc-ldap', 'uid=acc-ldap,ou=people,dc=example,dc=hr', 'Acc', null, ?,"
                        + " '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z', 0) ON CONFLICT(username) DO UPDATE SET"
                        + " groups = excluded.groups, disabled = 0")) {
            ps.setString(1, "[\"" + GROUP + "\"]");
            ps.executeUpdate();
        }
        RbacFixture.resetRbac(git);
        if (git.read(RepoPaths.appYml(SVC)).isEmpty()) {
            String admin = login("admin", ADMIN_PASSWORD);
            Map<String, Object> body = saveBody(SVC, Map.of("tim", "acc"), COMPOSE, RbacFixture.defaultEnv(),
                    head(admin));
            @SuppressWarnings("unchecked")
            Map<String, Object> spec = new LinkedHashMap<>((Map<String, Object>) body.get("spec"));
            spec.put("admins", List.of("acc-appyml"));
            body.put("spec", spec);
            TestServices.create(body);
            TestServices.create(saveBody(OTHER, Map.of(), COMPOSE, RbacFixture.defaultEnv(), head(admin)));
        }
        RbacFixture.writeRbac(git, RBAC);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    private static String url() {
        return "/api/services/" + SVC + "/access";
    }

    private static Map<String, Object> grant(String user, String role) {
        return Map.of("user", user, "role", role);
    }

    private String rbacYml() {
        return new String(git.read(RepoPaths.rbacYml()).orElseThrow(), StandardCharsets.UTF_8);
    }

    private static List<Map<String, Object>> rows(String token) {
        return as(token).get(url()).then().statusCode(200).extract().jsonPath().getList("$");
    }

    private static boolean has(List<Map<String, Object>> rows, String user, String role, String scope,
            String origin) {
        return rows.stream().anyMatch(r -> user.equals(r.get("user")) && role.equals(r.get("role"))
                && scope.equals(r.get("scope")) && origin.equals(r.get("origin")));
    }

    @Test
    void listsAllSources() {
        String team = login("acc-team");
        // svc.view je dovoljan za pregled
        List<Map<String, Object>> rows = rows(team);
        assertTrue(has(rows, "acc-owner", "owner", "service:acc-svc", "izravno"), rows.toString());
        assertTrue(has(rows, "acc-team", "viewer", "label:tim=acc", "izravno"), rows.toString());
        assertTrue(has(rows, "acc-ldap", "dev", "service:acc-svc", "LDAP " + GROUP), rows.toString());
        assertTrue(has(rows, "acc-appyml", "owner", "service:acc-svc", "app.yml"), rows.toString());
        assertTrue(has(rows, "admin", "admin", "cluster", "izravno"), rows.toString());
        // dodjela na drugi servis se ne vidi
        assertFalse(rows.stream().anyMatch(r -> "acc-other".equals(r.get("user"))), rows.toString());
        Map<String, Object> ldap = rows.stream().filter(r -> "acc-ldap".equals(r.get("user"))).findFirst()
                .orElseThrow();
        assertEquals("ldap", ldap.get("source"));
        Map<String, Object> owner = rows.stream().filter(r -> "acc-owner".equals(r.get("user"))).findFirst()
                .orElseThrow();
        assertEquals("local", owner.get("source"));
        assertEquals("Vlasnik servisa", owner.get("roleName"));

        // tko servis ne vidi, dobiva 404 kao za nepostojeći servis
        as(login("acc-other")).get(url()).then().statusCode(404);
        // bez svc.access nema ni dodjele
        as(team).body(grant("acc-new", "viewer")).post(url()).then().statusCode(403)
                .body("perm", equalTo("svc.access"));
        as(team).get(url() + "/options").then().statusCode(403);
    }

    @Test
    void grantLimitedToOwnPerms() {
        String devacc = login("acc-devacc");
        String before = rbacYml();
        // owner ima svc.secrets, svc.restore i svc.delete, koje dodjeljivač nema
        as(devacc).body(grant("acc-new", "owner")).post(url()).then().statusCode(403)
                .body("code", equalTo("GRANT_EXCEEDS_OWN"));
        assertEquals(before, rbacYml());
        // ponuđene uloge su samo one koje smije dodijeliti, bez admina i operatera
        List<String> roles = as(devacc).get(url() + "/options").then().statusCode(200).extract().jsonPath()
                .getList("roles.id");
        assertTrue(roles.contains("dev") && roles.contains("viewer") && roles.contains("granter"), roles.toString());
        assertFalse(roles.contains("owner") || roles.contains("admin") || roles.contains("operator"),
                roles.toString());
        List<String> users = as(devacc).get(url() + "/options").then().extract().jsonPath().getList("users.username");
        assertTrue(users.contains("acc-new") && users.contains("acc-ldap"), users.toString());
        assertFalse(users.contains("breakglass"), users.toString());

        // viewer (node.view vrijedi samo na klasteru, pa se ne broji) i dev su unutar vlastitih prava
        as(devacc).body(grant("acc-new", "viewer")).post(url()).then().statusCode(200);
        assertTrue(rbacYml().contains("user: acc-new"), rbacYml());
        assertTrue(has(rows(devacc), "acc-new", "viewer", "service:acc-svc", "izravno"));
        // nepoznat korisnik
        as(devacc).body(grant("acc-nepostoji", "viewer")).post(url()).then().statusCode(404)
                .body("code", equalTo("USER_NOT_FOUND"));
        as(devacc).body(grant("breakglass", "viewer")).post(url()).then().statusCode(422);
        // vlasnik smije dodijeliti owner
        as(login("acc-owner")).body(grant("acc-new", "owner")).post(url()).then().statusCode(200);
        assertTrue(has(rows(devacc), "acc-new", "owner", "service:acc-svc", "izravno"));
    }

    @Test
    void adminRoleNotServiceScoped() {
        String owner = login("acc-owner");
        String before = rbacYml();
        as(owner).body(grant("acc-new2", "admin")).post(url()).then().statusCode(422)
                .body("code", equalTo("ROLE_NOT_SERVICE_SCOPED"));
        as(owner).body(grant("acc-new2", "operator")).post(url()).then().statusCode(422)
                .body("code", equalTo("ROLE_NOT_SERVICE_SCOPED"));
        // i admin klastera: admin i operator se dodjeljuju u Postavkama → Korisnici
        as(login("admin", ADMIN_PASSWORD)).body(grant("acc-new2", "operator")).post(url()).then().statusCode(422);
        as(owner).body(grant("acc-new2", "nepostojeca")).post(url()).then().statusCode(422)
                .body("code", equalTo("ROLE_NOT_FOUND"));
        assertEquals(before, rbacYml());
    }

    @Test
    void grantToDisabledUserRefused() throws Exception {
        String owner = login("acc-owner");
        String before = rbacYml();
        if (!users.exists("acc-off")) {
            users.create("acc-off", RbacFixture.PASSWORD.toCharArray());
        }
        users.setDisabled("acc-off", true);
        as(owner).body(grant("acc-off", "viewer")).post(url()).then().statusCode(422)
                .body("code", equalTo("USER_DISABLED"));
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ldap_user(username, dn, groups, disabled) VALUES ('acc-ldap-off',"
                        + " 'uid=acc-ldap-off,dc=x', '[]', 1) ON CONFLICT(username) DO UPDATE SET disabled = 1")) {
            ps.executeUpdate();
        }
        as(owner).body(grant("acc-ldap-off", "viewer")).post(url()).then().statusCode(422)
                .body("code", equalTo("USER_DISABLED"));
        // LDAP imena su malim slovima: drugi oblik slova nije poznat korisnik
        as(owner).body(grant("ACC-LDAP", "viewer")).post(url()).then().statusCode(404);
        assertEquals(before, rbacYml());
    }

    @Test
    void removeOnlyDirect() {
        String owner = login("acc-owner");
        // oznaka, LDAP grupa i app.yml se ne uklanjaju ovdje
        as(owner).body(grant("acc-team", "viewer")).delete(url()).then().statusCode(404)
                .body("code", equalTo("ASSIGNMENT_NOT_FOUND"));
        as(owner).body(grant("acc-ldap", "dev")).delete(url()).then().statusCode(404);
        as(owner).body(grant("acc-appyml", "owner")).delete(url()).then().statusCode(404);
        // dodjela na drugi servis ni na klaster nije dodjela ovog servisa
        as(owner).body(grant("acc-other", "viewer")).delete(url()).then().statusCode(404);
        as(owner).body(grant("admin", "admin")).delete(url()).then().statusCode(404);

        as(owner).body(grant("acc-new2", "dev")).post(url()).then().statusCode(200);
        assertTrue(has(rows(owner), "acc-new2", "dev", "service:acc-svc", "izravno"));
        // dodjeljivač bez svc.secrets ne uklanja vlasnika
        as(login("acc-devacc")).body(grant("acc-owner", "owner")).delete(url()).then().statusCode(403)
                .body("code", equalTo("GRANT_EXCEEDS_OWN"));
        as(owner).body(grant("acc-new2", "dev")).delete(url()).then().statusCode(200);
        assertFalse(has(rows(owner), "acc-new2", "dev", "service:acc-svc", "izravno"));
        assertTrue(rbacYml().contains("user: acc-owner"));
    }
}
