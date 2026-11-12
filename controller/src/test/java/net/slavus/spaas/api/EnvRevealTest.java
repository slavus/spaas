package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.ADMIN_PASSWORD;
import static net.slavus.spaas.rbac.RbacFixture.COMPOSE;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.head;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static net.slavus.spaas.rbac.RbacFixture.saveBody;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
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
import java.time.Duration;
import java.util.ArrayList;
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

/** „Prikaži“ tajnu .env-a uz {@code svc.secrets} i pisanje tajne bez prava čitanja. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnvRevealTest {

    static final String SVC = "rev-svc";
    static final String SECRET = "Tajna-vrijednost-77";

    static final String RBAC = """
            assignments:
            - {user: admin, role: admin, scope: cluster}
            - {user: rev-owner, role: owner, scope: "service:rev-svc"}
            - {user: rev-dev, role: dev, scope: "service:rev-svc"}
            - {user: rev-viewer, role: viewer, scope: "service:rev-svc"}
            - {user: rev-owner, role: owner, scope: "service:rev-cmt"}
            - {user: rev-dev, role: dev, scope: "service:rev-cmt"}
            - {user: rev-owner, role: owner, scope: "service:rev-cmt2"}
            - {user: rev-dev, role: dev, scope: "service:rev-cmt2"}
            """;

    static final String CMT = "rev-cmt";
    static final String OLD_SECRET = "Stara-Tajna-99";
    static final String API_URL = "https://tajni.example.hr/kljuc-77";

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    DataSource ds;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .spaasCaddy("/services/caddy"));
        for (String u : List.of("rev-owner", "rev-dev", "rev-viewer")) {
            if (!users.exists(u)) {
                users.create(u, RbacFixture.PASSWORD.toCharArray());
            }
        }
        RbacFixture.resetRbac(git);
        if (git.read(RepoPaths.appYml(SVC)).isEmpty()) {
            TestServices.create(saveBody(SVC, Map.of(), COMPOSE, RbacFixture.defaultEnv(),
                    head(login("admin", ADMIN_PASSWORD))));
        }
        for (String svc : List.of(CMT, CMT + "2")) {
            if (git.read(RepoPaths.appYml(svc)).isEmpty()) {
                // API_URL je tajna samo po ručnoj oznaci; komentar TZ-a čuva staru vrijednost i doslovnu kopiju trenutne
                TestServices.create(saveBody(svc, Map.of(), COMPOSE, List.of(
                        Map.of("key", "API_URL", "value", API_URL, "secret", true),
                        Map.of("key", "TZ", "value", "UTC", "secret", false, "comment",
                                "#API_URL=" + OLD_SECRET + "\n# kopija: " + API_URL)),
                        head(login("admin", ADMIN_PASSWORD))));
            }
        }
        RbacFixture.writeRbac(git, RBAC);
    }

    private static Map<String, Object> entry(String key, String value, boolean secret, String comment) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("key", key);
        e.put("value", value);
        e.put("secret", secret);
        e.put("comment", comment);
        return e;
    }

    @Test
    void deletingFlaggedSecretDoesNotUnmaskCommentWithoutSecretsPerm() {
        String dev = login("rev-dev");
        String comment = as(dev).get("/api/services/" + CMT).then().statusCode(200)
                .extract().path("env.find { it.key == 'TZ' }.comment");
        assertEquals("#API_URL=••••\n# kopija: ••••", comment);
        String headBefore = head(dev);
        // obrisati API_URL (tajnu samo po oznaci) i zadržati maskirani komentar: stara vrijednost bi postala vidljiva
        as(dev).body(saveBody(CMT, Map.of(), COMPOSE, List.of(entry("TZ", "UTC", false, comment)), headBefore))
                .put("/api/services/" + CMT).then().statusCode(403)
                .body("code", equalTo("SECRET_FLAG_NEEDS_SECRETS"));
        assertEquals(headBefore, head(dev));

        // vlasnik smije obrisati tajnu, ali komentar tada ostaje maskiran (stara vrijednost se ne vraća)
        String owner = login("rev-owner");
        as(owner).body(saveBody(CMT, Map.of(), COMPOSE, List.of(entry("TZ", "UTC", false, comment)), head(owner)))
                .put("/api/services/" + CMT).then().statusCode(200);
        String after = as(owner).get("/api/services/" + CMT).then().statusCode(200)
                .extract().path("env.find { it.key == 'TZ' }.comment");
        assertFalse(after.contains(OLD_SECRET) || after.contains(API_URL), after);
    }

    @Test
    void commentValueMaskedWithoutSecretsPerm() {
        String svc = CMT + "2";
        String devComment = as(login("rev-dev")).get("/api/services/" + svc).then().statusCode(200)
                .extract().path("env.find { it.key == 'TZ' }.comment");
        assertEquals("#API_URL=••••\n# kopija: ••••", devComment);
        String ownerComment = as(login("rev-owner")).get("/api/services/" + svc).then().statusCode(200)
                .extract().path("env.find { it.key == 'TZ' }.comment");
        assertTrue(ownerComment.contains(API_URL), "vlasnik ima svc.secrets: " + ownerComment);
        assertFalse(ownerComment.contains(OLD_SECRET), ownerComment);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    private static String url() {
        return "/api/services/" + SVC + "/env/reveal";
    }

    private static Map<String, Object> key(String k) {
        return Map.of("key", k);
    }

    private List<String[]> audit(String action) throws Exception {
        List<String[]> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT username, object, detail FROM audit WHERE action = ? ORDER BY id")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new String[] {rs.getString(1), rs.getString(2), rs.getString(3)});
                }
            }
        }
        return out;
    }

    @Test
    void revealNeedsSecretsPerm() {
        // dev ima svc.env, ali ne i svc.secrets; čitač ni jedno
        as(login("rev-dev")).body(key("DB_PASS")).post(url()).then().statusCode(403)
                .body("perm", equalTo("svc.secrets"));
        as(login("rev-viewer")).body(key("DB_PASS")).post(url()).then().statusCode(403);
        // GET nikad ne vraća vrijednost tajne, ni vlasniku
        as(login("rev-owner")).get("/api/services/" + SVC).then().statusCode(200)
                .body("env.find { it.key == 'DB_PASS' }.value", nullValue());
        as(login("rev-owner")).body(key("DB_PASS")).post(url()).then().statusCode(200)
                .body("value", equalTo(currentSecret()));
    }

    /** Vrijednost tajne u ovom trenutku (test pisanja bez čitanja je mijenja). */
    private String currentSecret() {
        return as(login("admin", ADMIN_PASSWORD)).body(key("DB_PASS")).post(url()).then().statusCode(200)
                .extract().path("value");
    }

    @Test
    void revealAudited() throws Exception {
        int before = audit("prikazao tajnu").size();
        String value = as(login("rev-owner")).body(key("DB_PASS")).post(url()).then().statusCode(200)
                .extract().path("value");
        List<String[]> rows = audit("prikazao tajnu");
        assertEquals(before + 1, rows.size());
        String[] last = rows.get(rows.size() - 1);
        assertEquals("rev-owner", last[0]);
        assertEquals(SVC + "/.env, ključ DB_PASS", last[1]);
        // vrijednost nikad u auditu
        for (String[] r : rows) {
            for (String col : r) {
                assertFalse(col != null && col.contains(value), "vrijednost tajne u auditu");
            }
        }
    }

    @Test
    void revealNonSecret404() {
        String owner = login("rev-owner");
        as(owner).body(key("N8N_HOST")).post(url()).then().statusCode(404)
                .body("code", equalTo("SECRET_NOT_FOUND"));
        as(owner).body(key("NEMA_TOGA")).post(url()).then().statusCode(404)
                .body("code", equalTo("SECRET_NOT_FOUND"));
        as(owner).body(Map.of()).post(url()).then().statusCode(404);
        // nepostojeći servis: kao i svaki drugi
        as(login("admin", ADMIN_PASSWORD)).body(key("DB_PASS")).post("/api/services/rev-nema/env/reveal").then()
                .statusCode(404);
    }

    @Test
    void revealForbiddenInViewAs() throws Exception {
        String admin = login("admin", ADMIN_PASSWORD);
        int before = audit("prikazao tajnu").size();
        as(admin).body(Map.of("username", "rev-owner")).post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).body(key("DB_PASS")).post(url()).then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"))
                    .body(org.hamcrest.Matchers.not(containsString(SECRET)));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
        assertEquals(before, audit("prikazao tajnu").size());
    }

    @Test
    void noStoreHeader() {
        as(login("rev-owner")).body(key("DB_PASS")).post(url()).then().statusCode(200)
                .header("Cache-Control", containsString("no-store"));
    }

    @Test
    void writeOnlySecretReplacedWithoutRead() {
        // dev (svc.env bez svc.secrets) zamjenjuje vrijednost tajne, ali je ni prije ni poslije ne može pročitati
        String dev = login("rev-dev");
        String host = as(dev).get("/api/services/" + SVC).then().statusCode(200)
                .extract().path("env.find { it.key == 'N8N_HOST' }.value");
        List<Map<String, Object>> env = new ArrayList<>();
        env.add(Map.of("key", "N8N_HOST", "value", host, "secret", false));
        Map<String, Object> secret = new LinkedHashMap<>();
        secret.put("key", "DB_PASS");
        secret.put("value", "Nova-tajna-od-deva-1");
        secret.put("secret", true);
        env.add(secret);
        as(dev).body(saveBody(SVC, Map.of(), COMPOSE, env, head(dev))).put("/api/services/" + SVC).then()
                .statusCode(200);
        as(dev).get("/api/services/" + SVC).then().statusCode(200)
                .body("env.find { it.key == 'DB_PASS' }.value", nullValue())
                .body(org.hamcrest.Matchers.not(containsString("Nova-tajna-od-deva-1")));
        as(dev).body(key("DB_PASS")).post(url()).then().statusCode(403);
        assertEquals("Nova-tajna-od-deva-1", currentSecret());
    }

    @Test
    void revealRateLimited() {
        ServiceResource.RevealLimiter limiter = new ServiceResource.RevealLimiter(3, Duration.ofMinutes(10));
        long t0 = 1_000_000_000L;
        assertTrue(limiter.tryAcquire("ana", t0).isEmpty());
        assertTrue(limiter.tryAcquire("ana", t0 + 1).isEmpty());
        assertTrue(limiter.tryAcquire("ana", t0 + 2).isEmpty());
        Duration wait = limiter.tryAcquire("ana", t0 + 3).orElseThrow();
        assertTrue(wait.compareTo(Duration.ofMinutes(10)) <= 0 && !wait.isNegative(), wait.toString());
        // drugi korisnik ima svoj prozor; nakon prozora ana opet smije
        assertTrue(limiter.tryAcquire("ivo", t0 + 3).isEmpty());
        assertTrue(limiter.tryAcquire("ana", t0 + Duration.ofMinutes(10).toNanos() + 1).isEmpty());
    }
}
