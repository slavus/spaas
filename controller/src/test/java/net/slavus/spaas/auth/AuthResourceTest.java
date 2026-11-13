package net.slavus.spaas.auth;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.api.ApiTestResource;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class AuthResourceTest {

    private static final String LOGIN = "{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}";
    /** Lozinka breakglassa u profilu test ({@code %test.spaas.breakglass-password}). */
    private static final String BREAKGLASS = "{\"username\":\"breakglass\",\"password\":\"test-breakglass-123\"}";
    private static final AtomicInteger IP = new AtomicInteger((int) (System.nanoTime() % 200));

    @Inject
    UserStore users;

    @Inject
    ProxySecret proxy;

    @Inject
    UserPrefs prefs;

    /** Adresa klijenta po testu (kao iza Caddyja: X-Spaas-Client-IP uz tajnu proxyja). */
    private static String nextIp() {
        int n = IP.incrementAndGet();
        return "198.18." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    private Response login(String body, String ip) {
        return given().contentType(ContentType.JSON).header(ProxySecret.CLIENT_IP_HEADER, ip)
                .header(ProxySecret.SECRET_HEADER, new String(proxy.secret(), java.nio.charset.StandardCharsets.US_ASCII))
                .body(body).when().post("/api/auth/login");
    }

    @Test
    void spoofedClientIpWithoutSecretIgnored() {
        // bez tajne (npr. kontejner na mreži edge): X-Spaas-Client-IP i X-Forwarded-For ne mijenjaju adresu
        String body = "{\"username\":\"spoof-" + System.nanoTime() + "\",\"password\":\"kriva-lozinka\"}";
        for (int i = 0; i < 5; i++) {
            given().contentType(ContentType.JSON).header(ProxySecret.CLIENT_IP_HEADER, nextIp())
                    .header("X-Forwarded-For", nextIp()).body(body).post("/api/auth/login").then().statusCode(401);
        }
        given().contentType(ContentType.JSON).header(ProxySecret.CLIENT_IP_HEADER, nextIp())
                .header(ProxySecret.SECRET_HEADER, "kriva-tajna").body(body)
                .post("/api/auth/login").then().statusCode(429);
    }

    @Test
    void crossSiteWritesRefused() {
        String admin = token(login(LOGIN, nextIp()));
        given().cookie(SessionFilter.COOKIE, admin).header("Sec-Fetch-Site", "same-site")
                .post("/api/auth/logout").then().statusCode(403).body("code", equalTo("CROSS_SITE"));
        given().cookie(SessionFilter.COOKIE, admin).header("Origin", "https://app.test.local")
                .post("/api/auth/logout").then().statusCode(403).body("code", equalTo("CROSS_SITE"));
        given().cookie(SessionFilter.COOKIE, admin).header("Origin", "null")
                .post("/api/auth/logout").then().statusCode(403);
        given().contentType(ContentType.JSON).header("Sec-Fetch-Site", "cross-site").body(LOGIN)
                .post("/api/auth/login").then().statusCode(403);
        // čitanje s druge stranice nije izmjena; webhook ima svoju provjeru potpisa
        given().cookie(SessionFilter.COOKIE, admin).header("Sec-Fetch-Site", "cross-site")
                .get("/api/auth/me").then().statusCode(200);
        int webhook = given().header("Origin", "https://evil.example").contentType(ContentType.JSON).body("{}")
                .post(SessionFilter.WEBHOOK_PATH).then().extract().statusCode();
        assertTrue(webhook != 403, "webhook " + webhook);
        // isti origin prolazi
        given().cookie(SessionFilter.COOKIE, admin).header("Sec-Fetch-Site", "same-origin")
                .header("Origin", "http://localhost:" + io.restassured.RestAssured.port)
                .post("/api/auth/logout").then().statusCode(204);
    }

    private static String token(Response r) {
        r.then().statusCode(204);
        return r.getCookie(SessionFilter.COOKIE);
    }

    @Test
    void loginSetsCookieAndMeWorks() {
        String setCookie = given().contentType(ContentType.JSON).body(LOGIN)
                .when().post("/api/auth/login")
                .then().statusCode(204)
                .extract().header("Set-Cookie");
        assertTrue(setCookie.startsWith("spaas_session="), setCookie);
        for (String attr : new String[] {"HttpOnly", "Secure", "SameSite=Strict", "Max-Age=43200"}) {
            assertTrue(setCookie.contains(attr), attr + " u " + setCookie);
        }
        String token = setCookie.substring("spaas_session=".length(), setCookie.indexOf(';'));

        given().cookie("spaas_session", token)
                .when().get("/api/auth/me")
                .then().statusCode(200).body("username", equalTo("admin")).body("source", equalTo("local"));

        given().cookie("spaas_session", token)
                .when().post("/api/auth/logout")
                .then().statusCode(204);

        given().cookie("spaas_session", token)
                .when().get("/api/auth/me")
                .then().statusCode(401);
    }

    @Test
    void loginRotatesExistingSession() {
        String old = token(login(LOGIN, nextIp()));
        String fresh = given().contentType(ContentType.JSON).cookie(SessionFilter.COOKIE, old).body(LOGIN)
                .when().post("/api/auth/login").then().statusCode(204).extract().cookie(SessionFilter.COOKIE);
        assertTrue(!fresh.equals(old));
        given().cookie(SessionFilter.COOKIE, old).get("/api/auth/me").then().statusCode(401);
        given().cookie(SessionFilter.COOKIE, fresh).get("/api/auth/me").then().statusCode(200);
    }

    @Test
    void wrongPasswordIs401WithGenericMessage() {
        String ip = nextIp();
        String known = login("{\"username\":\"admin\",\"password\":\"kriva\"}", ip)
                .then().statusCode(401).body(containsString("Neispravno korisničko ime ili lozinka"))
                .extract().asString();
        String unknown = login("{\"username\":\"nepoznat\",\"password\":\"x\"}", ip)
                .then().statusCode(401).extract().asString();
        String oversized = login("{\"username\":\"admin\",\"password\":\"" + "x".repeat(2000) + "\"}", ip)
                .then().statusCode(401).extract().asString();
        assertEquals(known, unknown);
        assertEquals(known, oversized);
    }

    @Test
    void throttlePerUserAndIp() {
        String a = nextIp();
        for (int i = 0; i < 5; i++) {
            login("{\"username\":\"breakglass\",\"password\":\"kriva-lozinka\"}", a).then().statusCode(401);
        }
        Response blocked = login(BREAKGLASS, a);
        blocked.then().statusCode(429);
        int retry = Integer.parseInt(blocked.header("Retry-After"));
        assertTrue(retry > 0 && retry <= 900, "Retry-After " + retry);

        String bg = token(login(BREAKGLASS, nextIp()));
        given().cookie(SessionFilter.COOKIE, bg).get("/api/auth/me").then().statusCode(200)
                .body("username", equalTo("breakglass"));
        given().cookie(SessionFilter.COOKIE, bg).get("/api/status").then().statusCode(200)
                .body("clusterAttention.kind", hasItem("breakglass-used"));
        // breakglass ne može sam sebi označiti upotrebu pregledanom, admin može
        given().cookie(SessionFilter.COOKIE, bg).delete("/api/auth/breakglass-used").then().statusCode(403);
        String admin = token(login(LOGIN, nextIp()));
        given().cookie(SessionFilter.COOKIE, admin).delete("/api/auth/breakglass-used").then().statusCode(204);
    }

    @Test
    void totpEndpointsArePublicButNeedValidTicket() {
        given().contentType(ContentType.JSON).body("{\"ticket\":\"nema\",\"code\":\"123456\"}")
                .post("/api/auth/totp").then().statusCode(401).body("error", containsString("istekla"));
        given().contentType(ContentType.JSON).body("{\"ticket\":\"nema\",\"code\":\"123456\"}")
                .post("/api/auth/totp/enroll").then().statusCode(401).body("error", containsString("istekla"));
    }

    @Test
    void passwordChangeRevokesOtherSessions() {
        String user = "lozinka-" + System.nanoTime();
        users.create(user, "pocetna-lozinka-1".toCharArray());
        // bez uloge se ne može prijaviti
        given().cookie(SessionFilter.COOKIE, token(login(LOGIN, nextIp()))).contentType(ContentType.JSON)
                .body("[{\"role\":\"viewer\",\"scope\":\"cluster\"}]")
                .put("/api/users/" + user + "/assignments").then().statusCode(200);
        String body = "{\"username\":\"" + user + "\",\"password\":\"pocetna-lozinka-1\"}";
        String keep = token(login(body, nextIp()));
        String other = token(login(body, nextIp()));

        given().cookie(SessionFilter.COOKIE, keep).contentType(ContentType.JSON)
                .body("{\"old\":\"pocetna-lozinka-1\",\"new\":\"kratka\"}")
                .post("/api/auth/password").then().statusCode(400);
        given().cookie(SessionFilter.COOKIE, keep).contentType(ContentType.JSON)
                .body("{\"old\":\"kriva-lozinka-xx\",\"new\":\"nova-lozinka-123\"}")
                .post("/api/auth/password").then().statusCode(403);
        given().cookie(SessionFilter.COOKIE, keep).contentType(ContentType.JSON)
                .body("{\"old\":\"pocetna-lozinka-1\",\"new\":\"nova-lozinka-123\"}")
                .post("/api/auth/password").then().statusCode(204);

        given().cookie(SessionFilter.COOKIE, keep).get("/api/auth/me").then().statusCode(200);
        given().cookie(SessionFilter.COOKIE, other).get("/api/auth/me").then().statusCode(401);
        token(login("{\"username\":\"" + user + "\",\"password\":\"nova-lozinka-123\"}", nextIp()));
        given().contentType(ContentType.JSON).body("{\"old\":\"a\",\"new\":\"b\"}")
                .post("/api/auth/password").then().statusCode(401);
    }

    @Test
    void apiWithoutSessionIs401() {
        given().when().get("/api/auth/me").then().statusCode(401);
        given().when().get("/api/nesto").then().statusCode(401);
        given().when().get("/api/auth/totp").then().statusCode(401);
        given().when().post("/api/auth/totp/x").then().statusCode(401);
    }

    @Test
    void healthAndNonApiPathsArePublic() {
        given().when().get("/q/health").then().statusCode(200);
        given().when().get("/nesto-spa").then().statusCode(404);
    }

    /** Novi lokalni korisnik s ulogom viewer (bez nje se ne može prijaviti); vraća token sesije. */
    private String viewerSession(String user) {
        users.create(user, "pocetna-lozinka-1".toCharArray());
        given().cookie(SessionFilter.COOKIE, token(login(LOGIN, nextIp()))).contentType(ContentType.JSON)
                .body("[{\"role\":\"viewer\",\"scope\":\"cluster\"}]")
                .put("/api/users/" + user + "/assignments").then().statusCode(200);
        return token(login("{\"username\":\"" + user + "\",\"password\":\"pocetna-lozinka-1\"}", nextIp()));
    }

    private static io.restassured.specification.RequestSpecification as(String token) {
        return given().cookie(SessionFilter.COOKIE, token).contentType(ContentType.JSON);
    }

    @Test
    void langRoundTrip() {
        String user = "jezik-" + System.nanoTime();
        String s = viewerSession(user);
        as(s).get("/api/auth/me").then().statusCode(200).body("lang", equalTo(null));
        as(s).body("{\"lang\":\"de\"}").put("/api/auth/lang").then().statusCode(204);
        as(s).get("/api/auth/me").then().statusCode(200).body("lang", equalTo("de"));
        as(s).body("{\"lang\":\"ar\"}").put("/api/auth/lang").then().statusCode(204);
        as(s).get("/api/auth/me").then().statusCode(200).body("lang", equalTo("ar"));
        assertEquals(java.util.Optional.of("ar"), prefs.lang(user));
    }

    @Test
    void unknownLang422() {
        String s = viewerSession("jezik-x-" + System.nanoTime());
        for (String body : new String[] {"{\"lang\":\"xx\"}", "{\"lang\":\"EN\"}", "{\"lang\":null}", "{}"}) {
            as(s).body(body).put("/api/auth/lang").then().statusCode(422).body("code", equalTo("LANG_UNKNOWN"));
        }
        as(s).get("/api/auth/me").then().statusCode(200).body("lang", equalTo(null));
        // bez sesije
        given().contentType(ContentType.JSON).body("{\"lang\":\"en\"}").put("/api/auth/lang").then()
                .statusCode(401);
    }

    @Test
    void langAllowedDuringViewAs() {
        String admin = token(login(LOGIN, nextIp()));
        String target = "jezik-gledani-" + System.nanoTime();
        users.create(target, "pocetna-lozinka-1".toCharArray());
        prefs.setLang(target, "ru");
        as(admin).body("{\"username\":\"" + target + "\"}").post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).body("{\"lang\":\"fr\"}").put("/api/auth/lang").then().statusCode(204);
            assertEquals(java.util.Optional.of("fr"), prefs.lang("admin"));
            assertEquals(java.util.Optional.of("ru"), prefs.lang(target), "jezik gledanog korisnika se ne mijenja");
            // ostale izmjene i dalje odbija
            as(admin).body("{\"old\":\"a\",\"new\":\"b\"}").post("/api/auth/password").then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }

    @Test
    void meLangIsLoggedInUsers() {
        String admin = token(login(LOGIN, nextIp()));
        as(admin).body("{\"lang\":\"it\"}").put("/api/auth/lang").then().statusCode(204);
        String target = "jezik-me-" + System.nanoTime();
        users.create(target, "pocetna-lozinka-1".toCharArray());
        prefs.setLang(target, "ja");
        as(admin).body("{\"username\":\"" + target + "\"}").post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).get("/api/auth/me").then().statusCode(200).body("viewAs", equalTo(target))
                    .body("lang", equalTo("it"));
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }
}
