package net.slavus.spaas.rbac;

import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.Y;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.Path;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.api.ApiTestResource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthorizationFilterTest {

    private static final Pattern PARAM = Pattern.compile("\\{(\\w+)(\\s*:[^}]*)?}");

    @InjectMock
    NodeExecutors executors;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @Inject
    SessionStore sessions;

    @Inject
    Audit audit;

    @BeforeEach
    void setUp() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .when("fail2ban-client status", new ExecResult(0, "`- Jail list:\tsshd\n", "")));
        RbacFixture.ensure(users, git);
    }

    @AfterAll
    void tearDown() {
        RbacFixture.resetRbac(git);
    }

    /** Putanja metode s path parametrima: servis je {@value RbacFixture#X} (viewer ga vidi). */
    static String url(Class<?> type, Method m) {
        String base = type.getAnnotation(Path.class).value();
        Path p = m.getAnnotation(Path.class);
        String path = (base + (p == null ? "" : "/" + p.value())).replaceAll("/+", "/");
        Matcher mm = PARAM.matcher(path);
        StringBuilder out = new StringBuilder();
        while (mm.find()) {
            String v = switch (mm.group(1)) {
                case "name", "service", "subject" -> X;
                case "kind" -> mm.group(2) != null ? "check" : "service";
                case "action" -> "restart";
                case "id" -> "abc1234";
                case "index" -> "0";
                case "host" -> "registry.example";
                default -> "x";
            };
            mm.appendReplacement(out, v);
        }
        mm.appendTail(out);
        return out.toString();
    }

    static String contentType(Class<?> type, Method m) {
        Consumes c = m.isAnnotationPresent(Consumes.class) ? m.getAnnotation(Consumes.class)
                : type.getAnnotation(Consumes.class);
        if (c == null || Arrays.asList(c.value()).contains("application/json") || Arrays.asList(c.value())
                .contains("*/*")) {
            return "application/json";
        }
        return c.value()[0];
    }

    @Test
    void viewerGets403OnEveryMutation() throws Exception {
        String viewer = login("viewer");
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (EndpointCoverageTest.Endpoint e : EndpointCoverageTest.endpoints()) {
            String http = EndpointCoverageTest.httpMethod(e);
            if ("GET".equals(http) || EndpointCoverageTest.find(e.type(), e.method(), Requires.class) == null) {
                continue; // @Public i @AnyUser (odjava, vlastita lozinka) su namjerno dopušteni
            }
            String url = url(e.type(), e.method());
            Response r = io.restassured.RestAssured.given().cookie("spaas_session", viewer)
                    .contentType(contentType(e.type(), e.method())).body("{}".getBytes()).request(http, url);
            checked++;
            if (r.statusCode() != 403 || r.path("code") == null) {
                wrong.add(http + " " + url + " -> " + r.statusCode() + " " + r.asString());
            }
        }
        assertTrue(checked >= 80, "premalo izmjena: " + checked);
        assertEquals(List.of(), wrong);
        // odbijanja su u auditu
        assertTrue(audit.query("viewer", Access.DENIED_ACTION, null, null, 200).entries().size() >= 50);
    }

    @Test
    void unknownServiceAndInvisibleServiceBoth404() {
        String viewer = login("viewer");
        Response unknown = as(viewer).get("/api/services/nema-ga");
        Response invisible = as(viewer).get("/api/services/" + Y);
        assertEquals(404, unknown.statusCode());
        assertEquals(404, invisible.statusCode());
        assertEquals(unknown.asString().replace("nema-ga", "?"), invisible.asString().replace(Y, "?"));
        as(viewer).get("/api/services/" + X).then().statusCode(200);
        as(viewer).get("/api/services/" + X + "/logs").then().statusCode(org.hamcrest.Matchers.not(403));
        // izmjena nevidljivog servisa je također 404, ne 403
        as(viewer).post("/api/services/" + Y + "/actions/restart").then().statusCode(404);
        // viewer na servisu nema node.view na klasteru
        as(viewer).get("/api/nodes").then().statusCode(403).body("code", equalTo("FORBIDDEN"))
                .body("perm", equalTo("node.view"));
    }

    @Test
    void devCannotTouchProfilesKeysUnban() {
        for (String user : List.of("dev-x", "operator")) {
            String t = login(user);
            io.restassured.RestAssured.given().cookie("spaas_session", t).contentType("text/plain")
                    .body("packages: []\n").put("/api/profiles/x").then().statusCode(403)
                    .body("perm", equalTo("cluster.settings"));
            as(t).body(Map.of("key", "ssh-ed25519 AAAA x")).put("/api/cluster/ssh-keys/x").then().statusCode(403);
            as(t).body(Map.of("jail", "sshd", "ip", "198.51.100.7")).post("/api/nodes/edge/fail2ban/unban")
                    .then().statusCode(403);
            as(t).post("/api/nodes/edge/profile/apply").then().statusCode(403);
            as(t).body(Map.of("url", "sftp://u@1.1.1.1:22/x")).post("/api/backup/target/probe").then()
                    .statusCode(403);
        }
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        as(admin).body(Map.of("jail", "sshd", "ip", "198.51.100.7")).post("/api/nodes/edge/fail2ban/unban")
                .then().statusCode(204);
        // za admina prolazi provjera prava; tijelo se zatim odbija kao neispravno
        io.restassured.RestAssured.given().cookie("spaas_session", admin).contentType("text/plain")
                .body("packages: nije-popis\n").put("/api/profiles/x").then().statusCode(422);
        as(admin).body(Map.of("key", "ssh-rsa AAAA kratak")).put("/api/cluster/ssh-keys/x").then().statusCode(422);
        // operator smije upravljati nodeovima, ali ne i profilima
        as(login("operator")).get("/api/nodes").then().statusCode(200);
    }

    @Test
    void ownerCanRestoreOwnServiceOnly() {
        String owner = login("owner-x");
        Response own = as(owner).body(Map.of()).post("/api/services/" + X + "/restore/plan");
        assertNotEquals(403, own.statusCode(), own.asString());
        assertNotEquals(404, own.statusCode(), own.asString());
        // rbac-y vidi (viewer), ali vraćanje nije njegovo
        as(owner).body(Map.of()).post("/api/services/" + Y + "/restore/plan").then().statusCode(403)
                .body("perm", equalTo("svc.restore"));
        as(owner).body(Map.of()).post("/api/services/" + Y + "/restore").then().statusCode(403);
        // dev ima backup, ali ne i vraćanje
        as(login("dev-x")).body(Map.of()).post("/api/services/" + X + "/restore").then().statusCode(403);
    }

    @Test
    void invalidRbacReturns403ForOthers() {
        String dev = login("dev-x");
        as(dev).get("/api/services/" + X).then().statusCode(200);
        try {
            RbacFixture.writeRbac(git, "roles:\n- id: admin\n  name: x\n  perms: [svc.view]\n");
            as(dev).get("/api/services/" + X).then().statusCode(403).body("code", equalTo("RBAC_INVALID"));
            as(dev).get("/api/services").then().statusCode(403).body("code", equalTo("RBAC_INVALID"));
            as(dev).get("/api/auth/me").then().statusCode(200);
            io.restassured.RestAssured.given().contentType("application/json")
                    .body(Map.of("username", "dev-x", "password", RbacFixture.PASSWORD))
                    .post("/api/auth/login").then().statusCode(401);
            String bg = login("breakglass", RbacFixture.BREAKGLASS_PASSWORD);
            as(bg).get("/api/services").then().statusCode(200).body("name", hasItem(X));
            as(bg).get("/api/nodes").then().statusCode(200);
            // točan razlog vidi samo breakglass; ostali opću poruku
            as(dev).get("/api/auth/me").then().statusCode(200)
                    .body("rbacInvalid", equalTo(net.slavus.spaas.auth.AuthResource.RBAC_INVALID_GENERIC));
            as(bg).get("/api/auth/me").then().statusCode(200)
                    .body("rbacInvalid", org.hamcrest.Matchers.containsString("admin"));
        } finally {
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
        as(dev).get("/api/services/" + X).then().statusCode(200);
    }

    @Test
    void breakglassRepairsInvalidRbacFromApi() {
        String dev = login("dev-x");
        String admin = login("admin", RbacFixture.ADMIN_PASSWORD);
        // ispravan rbac.yml: tekst uz users.manage
        as(admin).get("/api/rbac/raw").then().statusCode(200).body("invalid", equalTo(null))
                .body("yaml", org.hamcrest.Matchers.containsString("dev-x"));
        as(dev).get("/api/rbac/raw").then().statusCode(403);
        String broken = "assignments:\n- {user: admin, role: admin, scope: cluster}\nassignments: []\n";
        try {
            RbacFixture.writeRbac(git, broken);
            as(admin).get("/api/rbac/raw").then().statusCode(403).body("code", equalTo("RBAC_INVALID"));
            as(admin).body(Map.of("yaml", RbacFixture.RBAC, "expectedHead", git.head())).put("/api/rbac/raw")
                    .then().statusCode(403).body("code", equalTo("RBAC_INVALID"));

            String bg = login("breakglass", RbacFixture.BREAKGLASS_PASSWORD);
            String head = as(bg).get("/api/rbac/raw").then().statusCode(200)
                    .body("yaml", equalTo(broken)).body("invalid", org.hamcrest.Matchers.notNullValue())
                    .extract().path("head");
            // neispravan tekst se ne commita; stari HEAD je 409
            as(bg).body(Map.of("yaml", "assignments:\n- {user: x, role: nema, scope: cluster}\n",
                    "expectedHead", head)).put("/api/rbac/raw").then().statusCode(422);
            as(bg).body(Map.of("yaml", RbacFixture.RBAC, "expectedHead", "0".repeat(40))).put("/api/rbac/raw")
                    .then().statusCode(409);
            assertEquals(head, git.head());

            as(bg).body(Map.of("yaml", RbacFixture.RBAC, "expectedHead", head)).put("/api/rbac/raw").then()
                    .statusCode(200);
            assertEquals(net.slavus.spaas.repo.CommitSource.GUI, git.log(1, null).get(0).source());
            var repaired = audit.query("breakglass", "izmjena rbac.yml", null, null, 50).entries().stream()
                    .filter(e -> e.object().equals("commit " + git.head())).toList();
            assertEquals(1, repaired.size());
            // popravak je utvrđen pod bravom; poruka parsera (može citirati datoteku) ne ide u audit
            assertEquals("popravak neispravnog rbac.yml", repaired.get(0).detail());
            as(dev).get("/api/services/" + X).then().statusCode(200);
        } finally {
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
    }

    @Test
    void viewAsIsReadOnlyInFilter() {
        String token = sessions.create(new Principal("admin", Principal.LOCAL, Set.of(), "viewer"));
        as(token).get("/api/services/" + X).then().statusCode(200);
        as(token).post("/api/services/" + X + "/actions/restart").then().statusCode(403)
                .body("code", equalTo("VIEW_AS_READ_ONLY"));
        as(token).post("/api/auth/logout").then().statusCode(204);
    }

    /** Tok logova: svc.logs na servisu (403 bez njega, 404 za nevidljiv servis), SSE događaji u JSON-u. */
    @Test
    void logStreamNeedsSvcLogs() {
        RecordingExecutor node = new RecordingExecutor().onStream(c -> RecordingExecutor.textStream(
                "rbac-x-web-1  | 2026-11-12T10:00:00.5Z pokrenut\n"));
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(node);
        String viewer = login("viewer");
        as(login("deployer-x")).get("/api/services/" + X + "/logs/stream").then().statusCode(403)
                .body("code", equalTo("FORBIDDEN")).body("perm", equalTo("svc.logs"));
        as(viewer).get("/api/services/" + Y + "/logs/stream").then().statusCode(404);
        as(viewer).get("/api/services/" + X + "/logs/stream?container=nema").then().statusCode(404)
                .body("code", equalTo("CONTAINER_NOT_FOUND"));
        as(viewer).get("/api/services/" + X + "/logs/stream?tail=5000").then().statusCode(400);
        // stranica servisa na poddomeni (EventSource s cookiejem) ne smije otvoriti tok
        as(viewer).header("Sec-Fetch-Site", "same-site").get("/api/services/" + X + "/logs/stream").then()
                .statusCode(403).body("code", equalTo("CROSS_SITE"));
        as(viewer).header("Origin", "https://napad.test.local").header("Host", "spaas.test.local")
                .get("/api/services/" + X + "/logs/stream").then().statusCode(403)
                .body("code", equalTo("CROSS_SITE"));
        assertEquals(List.of(), node.commands());

        Response r = as(viewer).get("/api/services/" + X + "/logs/stream?container=web&tail=5");
        assertEquals(200, r.statusCode(), r.asString());
        assertTrue(r.contentType().startsWith("text/event-stream"), r.contentType());
        String body = r.asString();
        assertTrue(body.contains("\"type\":\"line\"") && body.contains("\"c\":\"rbac-x-web-1\"")
                && body.contains("\"ts\":\"2026-11-12T10:00:00.5Z\"") && body.contains("\"text\":\"pokrenut\""), body);
        assertTrue(body.contains("\"type\":\"end\"") && body.contains("\"reason\":\"exited\""), body);
        assertTrue(node.commands().getFirst().endsWith(" logs -f --no-color --timestamps --tail 5 web"),
                node.commands().toString());
        assertTrue(audit.query("viewer", net.slavus.spaas.logs.LogStreams.AUDIT_ACTION, null, null, 10).entries()
                .size() >= 1);
    }

    /** Preglednik zatvori vezu: Multi se otkazuje, tok (udaljeni proces) i izvršitelj se zatvaraju. */
    @Test
    void logStreamClosedByClientClosesRemote() throws Exception {
        java.io.PipedWriter w = new java.io.PipedWriter();
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.PipedReader(w));
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        RecordingExecutor node = new RecordingExecutor().onStream(c -> new net.slavus.spaas.node.NodeExecutor.LineStream() {
            @Override
            public java.io.BufferedReader reader() {
                return r;
            }

            @Override
            public void close() {
                closed.set(true);
                try {
                    w.close();
                } catch (java.io.IOException e) {
                    // ništa
                }
            }
        });
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(node);
        String viewer = login("viewer");
        var client = java.net.http.HttpClient.newHttpClient();
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:"
                + io.restassured.RestAssured.port + "/api/services/" + X + "/logs/stream"))
                .header("Cookie", "spaas_session=" + viewer).GET().build();
        var resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        w.write("rbac-x-web-1 | 2026-11-12T10:00:00Z jedan\n");
        w.flush();
        var in = new java.io.BufferedReader(new java.io.InputStreamReader(resp.body(),
                java.nio.charset.StandardCharsets.UTF_8));
        String first;
        do {
            first = in.readLine();
        } while (first != null && !first.startsWith("data:"));
        assertTrue(first != null && first.contains("jedan"), String.valueOf(first));
        in.close();
        client.close();
        long end = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (!(closed.get() && node.closes() == 1) && System.nanoTime() < end) {
            Thread.sleep(20);
        }
        assertTrue(closed.get(), "tok nije zatvoren");
        assertEquals(1, node.closes());
    }

    @Test
    void endpointWithoutPolicyIsRefusedEvenForAdmin() {
        as(login("admin", RbacFixture.ADMIN_PASSWORD)).get("/api/test-no-policy").then().statusCode(403)
                .body("code", equalTo("NO_POLICY"));
    }

    @Test
    void repeatedDenialAuditedOncePerWindow() {
        long t = 1_000_000_000L;
        String key = "ana\nPOST /api/x\nFORBIDDEN svc.delete " + System.nanoTime();
        assertTrue(Access.firstInWindow(key, t));
        assertTrue(!Access.firstInWindow(key, t + 1));
        assertTrue(Access.firstInWindow(key, t + Access.AUDIT_WINDOW.toNanos()));
        assertTrue(Access.firstInWindow(key + "-drugi", t + 1));
    }

    @Test
    void deniedResponseCarriesCodeAndPerm() {
        String dev = login("dev-x");
        as(dev).body(Map.of()).delete("/api/services/" + X).then().statusCode(403)
                .body("code", equalTo("FORBIDDEN")).body("perm", equalTo("svc.delete"))
                .body("error", equalTo("Nemaš pravo: brisanje servisa"));
        as(dev).post("/api/services/" + X + "/actions/restart").then().statusCode(200);
    }
}
