package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.rbac.Assignment;
import net.slavus.spaas.rbac.RbacService;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.Test;

/** Postavke → Korisnici i Uloge kroz API ({@code users.manage}); dodjele i uloge su commitovi {@code rbac.yml}. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class UserResourceTest {

    static final String ADMIN_PASSWORD = "test-lozinka-123";
    static final String PASSWORD = "lozinka-korisnika-1";
    private static final AtomicInteger IP = new AtomicInteger();

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    RbacService rbac;

    @Inject
    Audit audit;

    /** Adresa klijenta po prijavi (kao iza Caddyja), da neuspjele prijave ne pune throttle po adresi. */
    private String nextIp() {
        int n = IP.incrementAndGet();
        return "198.19." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    private Response login(String user, String password) {
        return given().contentType(ContentType.JSON).header(ProxySecret.CLIENT_IP_HEADER, nextIp())
                .header(ProxySecret.SECRET_HEADER, new String(ProxySecret.forCaddy().orElseThrow(),
                        StandardCharsets.US_ASCII))
                .body(Map.of("username", user, "password", password)).post("/api/auth/login");
    }

    private String token(String user, String password) {
        Response r = login(user, password);
        r.then().statusCode(204);
        return r.getCookie(SessionFilter.COOKIE);
    }

    private String admin() {
        return token("admin", ADMIN_PASSWORD);
    }

    private static RequestSpecification as(String token) {
        return given().cookie(SessionFilter.COOKIE, token).contentType(ContentType.JSON);
    }

    private static String unique(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    /** Lokalni korisnik kroz API, s ulogom {@code role} na klasteru (bez uloge se ne može prijaviti). */
    private String createUser(String admin, String prefix, String role) {
        String u = unique(prefix);
        as(admin).body(Map.of("username", u, "displayName", "Ime " + u, "password", PASSWORD))
                .post("/api/users").then().statusCode(201).body("username", equalTo(u));
        if (role != null) {
            as(admin).body(List.of(Map.of("role", role, "scope", "cluster")))
                    .put("/api/users/" + u + "/assignments").then().statusCode(200);
        }
        return u;
    }

    @Test
    void createValidatesAndLists() {
        String admin = admin();
        String u = unique("novi");
        as(admin).body(Map.of("username", u, "displayName", "Novi", "password", "kratka"))
                .post("/api/users").then().statusCode(422).body("code", equalTo("PASSWORD_TOO_SHORT"));
        for (String reserved : List.of("BreakGlass", "breakglass", "spaas", "Sustav", "SPAAS")) {
            as(admin).body(Map.of("username", reserved, "password", PASSWORD))
                    .post("/api/users").then().statusCode(422).body("code", equalTo("USERNAME_RESERVED"));
        }
        as(admin).body(Map.of("username", "ne valja!", "password", PASSWORD))
                .post("/api/users").then().statusCode(422).body("code", equalTo("USERNAME_INVALID"));
        as(admin).body(Map.of("username", u, "displayName", "Novi", "password", PASSWORD))
                .post("/api/users").then().statusCode(201)
                .body("source", equalTo("local"), "mfa", equalTo(false), "disabled", equalTo(false),
                        "hasSshKey", equalTo(false), "grants.size()", equalTo(0));
        // isto ime u drugom obliku slova je isti korisnik
        as(admin).body(Map.of("username", u.toUpperCase(java.util.Locale.ROOT), "password", PASSWORD))
                .post("/api/users").then().statusCode(409).body("code", equalTo("USER_EXISTS"));

        as(admin).get("/api/users").then().statusCode(200)
                .body("username", hasItem(u), "username", hasItem("admin"), "username", hasItem("breakglass"))
                .body("find { it.username == 'admin' }.grants[0].scope", equalTo("cluster"))
                .body("find { it.username == 'breakglass' }.grants[0].role", equalTo("admin"))
                .body("find { it.username == '" + u + "' }.displayName", equalTo("Novi"));
        assertEquals(1, audit.query("admin", "korisnik stvoren", u, null, 10).entries().size());
        // lozinka nije u auditu
        assertTrue(audit.query(null, null, PASSWORD, null, 10).entries().isEmpty());
    }

    @Test
    void usersManageRequired() {
        String admin = admin();
        String viewer = createUser(admin, "citac", "viewer");
        String t = token(viewer, PASSWORD);
        as(t).get("/api/users").then().statusCode(403).body("perm", equalTo("users.manage"));
        as(t).get("/api/rbac").then().statusCode(403);
        as(t).body(Map.of("username", unique("x"), "password", PASSWORD)).post("/api/users").then().statusCode(403);
    }

    @Test
    void adminRoleOnlyOnClusterScope() {
        String admin = admin();
        String u = createUser(admin, "adminopseg", null);
        as(admin).body(List.of(Map.of("role", "admin", "scope", "service:nesto")))
                .put("/api/users/" + u + "/assignments").then().statusCode(422)
                .body("violations[0].code", equalTo("RBAC_INVALID"));
        as(admin).body(List.of(Map.of("role", "operator", "scope", "label:tim=web")))
                .put("/api/users/" + u + "/assignments").then().statusCode(422)
                .body("violations[0].code", equalTo("RBAC_INVALID"));
        as(admin).body(List.of(Map.of("role", "admin", "scope", "cluster")))
                .put("/api/users/" + u + "/assignments").then().statusCode(200);
        as(admin).body(List.of()).put("/api/users/" + u + "/assignments").then().statusCode(200);
    }

    @Test
    void deleteBreakglassRefused() {
        String admin = admin();
        as(admin).delete("/api/users/breakglass").then().statusCode(422).body("code", equalTo("BREAKGLASS"));
        as(admin).delete("/api/users/BreakGlass").then().statusCode(422).body("code", equalTo("BREAKGLASS"));
        as(admin).body(Map.of("disabled", true)).put("/api/users/breakglass").then().statusCode(422)
                .body("code", equalTo("BREAKGLASS"));
        as(admin).body(List.of(Map.of("role", "viewer", "scope", "cluster")))
                .put("/api/users/breakglass/assignments").then().statusCode(422);
        // ni TOTP breakglassa se ne resetira kroz API (samo prijavom breakglassom ili breakglass-reset)
        as(admin).post("/api/users/breakglass/totp/reset").then().statusCode(422).body("code", equalTo("BREAKGLASS"));
        assertTrue(users.exists("breakglass"));
    }

    @Test
    void deleteSelfRefused() {
        String admin = admin();
        as(admin).delete("/api/users/admin").then().statusCode(422).body("code", equalTo("SELF"));
        as(admin).body(Map.of("disabled", true)).put("/api/users/admin").then().statusCode(422)
                .body("code", equalTo("SELF"));
        assertTrue(users.exists("admin"));
        as(admin).delete("/api/users/" + unique("nema")).then().statusCode(404);
    }

    @Test
    void deleteRemovesAssignmentsAndSessions() {
        String admin = admin();
        String u = createUser(admin, "brisi", "viewer");
        String t = token(u, PASSWORD);
        String head = git.head();

        as(admin).delete("/api/users/" + u).then().statusCode(204);

        assertFalse(users.exists(u));
        assertTrue(rbac.current().assignments().stream().noneMatch(a -> a.user().equals(u)));
        assertTrue(!head.equals(git.head()));
        assertEquals(CommitSource.GUI, git.log(1, RepoPaths.rbacYml()).get(0).source());
        as(t).get("/api/auth/me").then().statusCode(401);
        assertEquals(1, audit.query("admin", "korisnik obrisan", u, null, 10).entries().size());
    }

    @Test
    void disableRevokesSessions() {
        String admin = admin();
        String u = createUser(admin, "gasi", "viewer");
        String t = token(u, PASSWORD);
        as(t).get("/api/auth/me").then().statusCode(200);

        as(admin).body(Map.of("disabled", true)).put("/api/users/" + u).then().statusCode(200)
                .body("disabled", equalTo(true));
        as(t).get("/api/auth/me").then().statusCode(401);
        login(u, PASSWORD).then().statusCode(401);
        assertEquals(1, audit.query("admin", "korisnik onemogućen", u, null, 10).entries().size());

        as(admin).body(Map.of("disabled", false)).put("/api/users/" + u).then().statusCode(200);
        String t2 = token(u, PASSWORD);

        // nova lozinka opoziva sesije
        as(admin).body(Map.of("password", "nova-lozinka-korisnika", "displayName", "Drugo ime"))
                .put("/api/users/" + u).then().statusCode(200).body("displayName", equalTo("Drugo ime"));
        as(t2).get("/api/auth/me").then().statusCode(401);
        token(u, "nova-lozinka-korisnika");
        as(admin).body(Map.of("password", "kratka")).put("/api/users/" + u).then().statusCode(422);
        assertTrue(audit.query("admin", "korisnik izmijenjen", u, null, 10).entries().size() >= 2);
    }

    @Test
    void lostRightsApplyToOpenSession() {
        String admin = admin();
        String u = createUser(admin, "gubi", "admin");
        String t = token(u, PASSWORD);
        as(t).get("/api/users").then().statusCode(200);

        as(admin).body(List.of(Map.of("role", "viewer", "scope", "cluster"), Map.of("role", "dev",
                "scope", "service:nekiservis"))).put("/api/users/" + u + "/assignments").then().statusCode(200);

        // ista sesija, sljedeći zahtjev: prava su već nova
        as(t).get("/api/users").then().statusCode(403);
        assertEquals(List.of(new Assignment(u, "dev", new net.slavus.spaas.rbac.Scope.Service("nekiservis")),
                new Assignment(u, "viewer", net.slavus.spaas.rbac.Scope.CLUSTER)), rbac.current().assignments()
                        .stream().filter(a -> a.user().equals(u)).sorted(java.util.Comparator
                                .comparing(Assignment::role)).toList());
        // početna dodjela iz createUser i ova
        assertEquals(2, audit.query("admin", "dodjela uloga", u, null, 10).entries().size());
        // neispravna uloga i opseg: 422, ništa se ne mijenja
        String head = git.head();
        as(admin).body(List.of(Map.of("role", "nema", "scope", "cluster")))
                .put("/api/users/" + u + "/assignments").then().statusCode(422);
        as(admin).body(List.of(Map.of("role", "viewer", "scope", "planet:x")))
                .put("/api/users/" + u + "/assignments").then().statusCode(422);
        assertEquals(head, git.head());
        as(admin).body(List.of()).put("/api/users/" + unique("nema") + "/assignments").then().statusCode(404);
    }

    @Test
    void totpResetAudited() {
        String admin = admin();
        String u = createUser(admin, "totp", "viewer");
        String t = token(u, PASSWORD);
        as(admin).post("/api/users/" + u + "/totp/reset").then().statusCode(204);
        as(t).get("/api/auth/me").then().statusCode(401);
        assertEquals(1, audit.query("admin", "TOTP resetiran", u, null, 10).entries().size());
    }

    @Test
    void rolesSaveCannotTouchAdmin() {
        String admin = admin();
        Response r = as(admin).get("/api/rbac");
        r.then().statusCode(200)
                .body("roles.find { it.id == 'admin' }.locked", equalTo(true))
                .body("perms.find { it.id == 'svc.view' }.group", equalTo("Servisi"))
                .body("perms.size()", equalTo(17));
        String head = r.path("head");
        String id = "uloga" + (System.nanoTime() % 100000);
        // postojeće uloge (i vlastite drugih testova) ostaju, uz lažni admin i novu ulogu
        List<Map<String, Object>> roles = new java.util.ArrayList<>(r.path("roles"));
        roles.removeIf(m -> m.get("id").equals("admin"));
        roles.add(Map.of("id", "admin", "name", "Lažni", "perms", List.of("svc.view")));
        roles.add(Map.of("id", id, "name", "Moja uloga", "perms", List.of("svc.view", "svc.logs")));

        as(admin).body(Map.of("expectedHead", head, "roles", roles)).put("/api/rbac/roles").then().statusCode(200);

        as(admin).get("/api/rbac").then().statusCode(200)
                .body("roles.find { it.id == 'admin' }.perms.size()", equalTo(17))
                .body("roles.find { it.id == 'admin' }.name", not(equalTo("Lažni")))
                .body("roles.find { it.id == '" + id + "' }.perms", equalTo(List.of("svc.view", "svc.logs")))
                .body("roles.find { it.id == '" + id + "' }.builtin", equalTo(false));
        assertEquals(1, audit.query("admin", "izmjena uloga", null, null, 200).entries().stream()
                .filter(e -> e.detail() != null && e.detail().contains(id)).count());
        // stari HEAD: 409
        as(admin).body(Map.of("expectedHead", head, "roles", roles)).put("/api/rbac/roles").then()
                .statusCode(409);
    }
}
