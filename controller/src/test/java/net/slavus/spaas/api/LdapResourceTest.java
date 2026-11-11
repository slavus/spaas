package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.ldap.LdapAuthenticator;
import net.slavus.spaas.ldap.LdapTestServer;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Postavke → LDAP kroz API i prijava LDAP računom (ugrađeni LDAP poslužitelj, bez Dockera). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class LdapResourceTest {

    static final String ADMIN_PASSWORD = "test-lozinka-123";
    private static final AtomicInteger IP = new AtomicInteger();
    static LdapTestServer ldap;

    @Inject
    GitStore git;

    @Inject
    UserStore users;

    @Inject
    Audit audit;

    @Inject
    AuthFlags flags;

    @Inject
    net.slavus.spaas.rbac.RbacService rbac;

    @BeforeAll
    static void startLdap() throws Exception {
        Path dir = Files.createDirectories(Path.of("target", "ldap-test"));
        ldap = LdapTestServer.start(dir);
    }

    @AfterAll
    static void stopLdap() {
        ldap.close();
    }

    @AfterEach
    void resetRbac() {
        RbacFixture.resetRbac(git);
        flags.clear("ldap-last-error");
    }

    private static String nextIp() {
        int n = IP.incrementAndGet();
        return "198.18." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    private static Response login(String user, String password) {
        return given().contentType(ContentType.JSON).header(ProxySecret.CLIENT_IP_HEADER, nextIp())
                .header(ProxySecret.SECRET_HEADER, new String(ProxySecret.forCaddy().orElseThrow(),
                        StandardCharsets.US_ASCII))
                .body(Map.of("username", user, "password", password)).post("/api/auth/login");
    }

    private static String token(String user, String password) {
        Response r = login(user, password);
        r.then().statusCode(204);
        return r.getCookie(SessionFilter.COOKIE);
    }

    private static RequestSpecification as(String token) {
        return given().cookie(SessionFilter.COOKIE, token).contentType(ContentType.JSON);
    }

    private static String head(String token) {
        return as(token).get("/api/head").then().statusCode(200).extract().path("head");
    }

    private static Map<String, Object> settings(String url, List<Map<String, String>> groups) {
        Map<String, Object> s = new HashMap<>();
        s.put("enabled", true);
        s.put("url", url);
        s.put("startTls", false);
        s.put("bindDn", LdapTestServer.BIND_DN);
        s.put("userBase", LdapTestServer.PEOPLE);
        s.put("caCertPem", ldap.caPem);
        s.put("groups", groups);
        return s;
    }

    private static List<Map<String, String>> officeViewer() {
        return List.of(Map.of("group", LdapTestServer.OFFICE, "role", "viewer", "scope", "cluster"));
    }

    private static void put(String admin, Map<String, Object> settings, String password) {
        Map<String, Object> body = new HashMap<>();
        body.put("settings", settings);
        body.put("bindPassword", password);
        body.put("expectedHead", head(admin));
        as(admin).body(body).put("/api/ldap").then().statusCode(200);
    }

    @Test
    void bindPasswordEncryptedNeverReturned() {
        String admin = token("admin", ADMIN_PASSWORD);
        put(admin, settings(ldap.ldapsUrl(), officeViewer()), LdapTestServer.BIND_PASSWORD);

        byte[] cipher = git.read(RepoPaths.ldapSecret()).orElseThrow();
        String c = new String(cipher, StandardCharsets.ISO_8859_1);
        assertTrue(c.startsWith("age-encryption.org/v1"), "secrets/ldap.age je age šifrat");
        assertFalse(c.contains(LdapTestServer.BIND_PASSWORD));
        String rbac = new String(git.read(RepoPaths.rbacYml()).orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(rbac.contains(LdapTestServer.BIND_PASSWORD), rbac);
        assertTrue(rbac.contains(LdapTestServer.OFFICE), rbac);
        // rbac.yml i ldap.age u istom commitu
        List<String> paths = git.log(1, null).get(0).paths();
        assertTrue(paths.containsAll(List.of(RepoPaths.rbacYml(), RepoPaths.ldapSecret())), paths.toString());

        String get = as(admin).get("/api/ldap").then().statusCode(200).body("hasPassword", equalTo(true))
                .body("settings.url", equalTo(ldap.ldapsUrl())).extract().asString();
        assertFalse(get.contains(LdapTestServer.BIND_PASSWORD), get);
        assertFalse(get.toLowerCase().contains("bindpassword"), get);
        assertTrue(audit.query(null, "LDAP postavke", null, null, 10).entries().stream()
                .noneMatch(e -> String.valueOf(e.detail()).contains(LdapTestServer.BIND_PASSWORD)));

        // nova adresa bez lozinke: spremljena lozinka ne ide na drugi host
        Map<String, Object> body = new HashMap<>();
        body.put("settings", settings("ldaps://ldap.drugi.example:636", officeViewer()));
        body.put("expectedHead", head(admin));
        as(admin).body(body).put("/api/ldap").then().statusCode(422)
                .body("violations[0].code", equalTo("BIND_PASSWORD_REQUIRED"));
        // nešifrirani vanjski ldap://
        body.put("settings", settings("ldap://ldap.example.hr", officeViewer()));
        body.put("bindPassword", "nova-lozinka");
        as(admin).body(body).put("/api/ldap").then().statusCode(422)
                .body("violations[0].code", equalTo("LDAP_URL_NOT_ALLOWED"));
        // test druge adrese bez lozinke ne šalje spremljenu
        as(admin).body(Map.of("settings", settings("ldaps://127.0.0.1:1", officeViewer()))).post("/api/ldap/test")
                .then().statusCode(200).body("lines[0]", equalTo("greška Za test druge adrese upiši bind lozinku"));
        // i drugi CA (povjerenje) traži ponovni upis lozinke
        Map<String, Object> otherCa = settings(ldap.ldapsUrl(), officeViewer());
        otherCa.put("caCertPem", null);
        body.remove("bindPassword");
        body.put("settings", otherCa);
        as(admin).body(body).put("/api/ldap").then().statusCode(422)
                .body("violations[0].code", equalTo("BIND_PASSWORD_REQUIRED"));
        // interni servis koji ne postoji
        Map<String, Object> internal = settings(null, officeViewer());
        internal.put("service", Map.of("service", "nema-ga", "container", "ldap", "port", 389));
        body.put("settings", internal);
        body.put("bindPassword", "nova-lozinka");
        as(admin).body(body).put("/api/ldap").then().statusCode(422)
                .body("violations[0].code", equalTo("LDAP_SERVICE_INVALID"));
    }

    @Test
    void testUserShowsGrants() {
        String admin = token("admin", ADMIN_PASSWORD);
        put(admin, settings(ldap.ldapsUrl(), officeViewer()), LdapTestServer.BIND_PASSWORD);

        as(admin).body(Map.of()).post("/api/ldap/test").then().statusCode(200)
                .body("lines[1]", equalTo("ok bind kao " + LdapTestServer.BIND_DN));
        as(admin).body(Map.of("username", "Ana")).post("/api/ldap/test-user").then().statusCode(200)
                .body("dn", equalTo(LdapTestServer.ANA_DN)).body("username", equalTo("ana"))
                .body("groups", hasItem(LdapTestServer.OFFICE))
                .body("grants[0].role", equalTo("viewer"))
                .body("grants[0].origin", equalTo("LDAP " + LdapTestServer.OFFICE));
        as(admin).body(Map.of("username", "nitko")).post("/api/ldap/test-user").then().statusCode(404);
        assertFalse(audit.query(null, "LDAP test korisnika", null, null, 10).entries().isEmpty());
        // test korisnika nije prijava: ana nije među poznatim korisnicima zbog testa
        String viewer = token(createViewer(admin), "lozinka-korisnika-1");
        as(viewer).body(Map.of("username", "ana")).post("/api/ldap/test-user").then().statusCode(403);
        as(viewer).get("/api/ldap").then().statusCode(403);
    }

    @Test
    void ldapLoginViewAsAndUserList() {
        String admin = token("admin", ADMIN_PASSWORD);
        put(admin, settings(ldap.ldapsUrl(), officeViewer()), LdapTestServer.BIND_PASSWORD);

        String ana = token("ana", LdapTestServer.ANA_PASSWORD);
        as(ana).get("/api/auth/me").then().statusCode(200).body("source", equalTo("ldap"))
                .body("username", equalTo("ana")).body("displayName", equalTo("Ana Anić"))
                .body("cluster", hasItem("node.view"));
        login("ana", "pogresna").then().statusCode(401);
        // marko nema grupu ni dodjelu
        login("marko", LdapTestServer.MARKO_PASSWORD).then().statusCode(401);
        // rezervirana imena nikad kroz LDAP
        login("spaas", "x").then().statusCode(401);

        as(admin).get("/api/users").then().statusCode(200).body("find { it.username == 'ana' }.source",
                equalTo("ldap"));
        as(admin).body(Map.of("username", "ana")).post("/api/auth/view-as").then().statusCode(204);
        as(admin).get("/api/auth/me").then().body("viewAs", equalTo("ana")).body("cluster", hasItem("node.view"));
        as(admin).delete("/api/auth/view-as").then().statusCode(204);

        // sinkronizacija je posao (202): ana je i dalje u LDAP-u
        String job = as(admin).body(Map.of()).post("/api/ldap/sync").then().statusCode(202).extract().path("jobId");
        awaitJob(admin, job, "ok");
        as(ana).get("/api/auth/me").then().statusCode(200);

        // isključen LDAP mimo GUI-ja (popravak rbac.yml): LDAP sesije se opozivaju
        String raw = rbac.raw().orElseThrow().replace("enabled: true", "enabled: false");
        rbac.saveRaw(raw, rbac.head(), "admin", "test: LDAP isključen");
        as(ana).get("/api/auth/me").then().statusCode(401);
    }

    @Test
    void ldapSessionsEndWhenLdapDisabledInGui() {
        String admin = token("admin", ADMIN_PASSWORD);
        put(admin, settings(ldap.ldapsUrl(), officeViewer()), LdapTestServer.BIND_PASSWORD);
        String ana = token("ana", LdapTestServer.ANA_PASSWORD);
        Map<String, Object> off = settings(ldap.ldapsUrl(), officeViewer());
        off.put("enabled", false);
        put(admin, off, null);
        as(ana).get("/api/auth/me").then().statusCode(401);
        // test veze se bilježi u audit (s adresom)
        as(admin).body(Map.of()).post("/api/ldap/test").then().statusCode(200);
        assertTrue(audit.query(null, "LDAP test veze", null, null, 10).entries().stream()
                .anyMatch(e -> String.valueOf(e.object()).contains("127.0.0.1")));
    }

    private static void awaitJob(String token, String id, String status) {
        for (int i = 0; i < 100; i++) {
            String s = as(token).get("/api/jobs/" + id).then().statusCode(200).extract().path("status");
            if (!"running".equals(s)) {
                assertEquals(status, s);
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("posao " + id + " nije završio");
    }

    @Test
    void ldapTimeoutDoesNotBlockLocalLogin() throws Exception {
        String admin = token("admin", ADMIN_PASSWORD);
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            put(admin, settings("ldaps://127.0.0.1:" + silent.getLocalPort(), officeViewer()),
                    LdapTestServer.BIND_PASSWORD);

            long t = System.nanoTime();
            login("nepoznat", "lozinka").then().statusCode(503)
                    .body("error", equalTo(LdapAuthenticator.UNAVAILABLE));
            long ms = (System.nanoTime() - t) / 1_000_000;
            assertTrue(ms <= 6_000, "LDAP prijava: " + ms + " ms");

            // lokalni račun odmah; dok LDAP ne radi, i pogrešna lokalna lozinka dobiva isti odgovor (503)
            t = System.nanoTime();
            token("admin", ADMIN_PASSWORD);
            token("breakglass", RbacFixture.BREAKGLASS_PASSWORD);
            ms = (System.nanoTime() - t) / 1_000_000;
            assertTrue(ms < 3_000, "lokalna prijava: " + ms + " ms");
            login("admin", "pogresna-lozinka").then().statusCode(503);
            login("nepoznat2", "lozinka").then().statusCode(503);
        }
    }

    private String createViewer(String admin) {
        String u = "ldapviewer-" + System.nanoTime();
        as(admin).body(Map.of("username", u, "displayName", u, "password", "lozinka-korisnika-1"))
                .post("/api/users").then().statusCode(201);
        as(admin).body(List.of(Map.of("role", "viewer", "scope", "cluster"))).put("/api/users/" + u + "/assignments")
                .then().statusCode(200);
        return u;
    }
}
