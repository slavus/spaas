package net.slavus.spaas.e2e;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Isporuka certifikata iz Caddyja ({@code spaas.tls.*}, plan 12) na demo klasteru Northwind ({@code dev/demo/up.sh},
 * {@code tls internal}): nginx s TLS-om na 8443 i certifikatom koji isporučuje spaas.
 * <ol>
 *   <li>stvaranje na {@code node-1}: prvi deploy čeka certifikat, datoteke stignu ({@code privkey.pem} 0600), a
 *       {@code openssl s_client} na aplikaciju vidi isti certifikat koji Caddy poslužuje;</li>
 *   <li>simulirana obnova (novi par u Caddyjevom storageu) i „Isporuči sada“: nova isporuka i reload
 *       ({@code nginx -s reload}, bez restarta kontejnera);</li>
 *   <li>brisanje servisa: {@code _data/certs} nestaje s noda;</li>
 *   <li>isti servis na {@code node-2} (deploy na drugom nodeu kao kod premještanja; pravo premještanje traži offsite
 *       cilj backupa kojeg demo nema): certifikat isporučen prije starta (nginx bez certifikata ne bi startao, a
 *       kontejner nema restarta), pa brisanje.</li>
 * </ol>
 *
 * <pre>
 * dev/demo/up.sh
 * MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test-compile failsafe:integration-test failsafe:verify \
 *   -DskipITs=false -Dquarkus.quinoa=false -Dit.test=CertDeliveryE2EIT
 * </pre>
 */
class CertDeliveryE2EIT {

    static final Path DEMO_DATA = Path.of("..").toAbsolutePath().normalize().resolve("dev/demo/.data");
    static final String API = "http://127.0.0.1:" + System.getenv().getOrDefault("SPAAS_DEMO_GUI_PORT", "18080");
    static final String HTTPS_PORT = System.getenv().getOrDefault("SPAAS_DEMO_HTTPS_PORT", "18443");
    static final String SVC = "tlsdemo";
    static final String NAME = SVC + ".northwind.example";
    static final String BASE = "/apps";
    static final String DIR = BASE + "/" + SVC + "/_data/certs/" + NAME;
    static final String CADDY_CERTS = BASE + "/caddy/_data/data/caddy/certificates/local/" + NAME + "/" + NAME;

    static final String COMPOSE = """
            services:
              app:
                image: nginx:1.27.3-alpine
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, spaas-network]
                command:
                  - sh
                  - -c
                  - >-
                    printf '%%s\\n'
                    'server { listen 80; location / { return 200 ok; } }'
                    'server { listen 8443 ssl; ssl_certificate /certs/fullchain.pem;
                    ssl_certificate_key /certs/privkey.pem; location / { return 200 tls; } }'
                    > /etc/nginx/conf.d/default.conf && exec nginx -g 'daemon off;'
                volumes: ["./_data/certs/%1$s:/certs:ro"]
                labels:
                  spaas.backup: none
                  spaas.tls.name: %1$s
                  spaas.tls.dir: /certs
                  spaas.tls.reload: '["nginx", "-s", "reload"]'
                deploy:
                  resources:
                    limits: {cpus: "0.5", memory: 64M}
            networks:
              internal: {}
              spaas-network:
                external: true
            """.formatted(NAME);

    private static final ObjectMapper JSON = Mappers.json();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static String session;

    @BeforeAll
    static void demoClusterRuns() throws Exception {
        boolean up;
        try {
            up = call("GET", "/api/public", null).statusCode() == 200;
        } catch (IOException e) {
            up = false;
        }
        assumeTrue(up, "demo klaster ne radi na " + API + " (dev/demo/up.sh)");
        String pw = Files.readString(DEMO_DATA.resolve("admin-password")).strip();
        HttpResponse<String> r = call("POST", "/api/auth/login", Map.of("username", "admin", "password", pw));
        assertEquals(204, r.statusCode(), r.body());
        Matcher m = Pattern.compile("spaas_session=([^;]+)").matcher(r.headers().firstValue("set-cookie").orElse(""));
        assertTrue(m.find(), "nema kolačića sesije");
        session = m.group(1);
    }

    @Test
    void deliversRenewsMovesAndRemoves() throws Exception {
        removeLeftover();
        try {
            say("stvaranje na node-1 (prvi deploy čeka certifikat)");
            create("node-1");

            await("certifikat i aplikacija na node-1", Duration.ofMinutes(11),
                    () -> appFingerprint("node-1").startsWith("sha256"));
            assertEquals("600", sh("node-1", "stat -L -c %a " + DIR + "/privkey.pem").strip());
            assertEquals("644", sh("node-1", "stat -L -c %a " + DIR + "/fullchain.pem").strip());
            String served = awaitValue("Caddy poslužuje " + NAME, Duration.ofMinutes(2), CertDeliveryE2EIT::caddyFingerprint);
            assertEquals(served, appFingerprint("node-1"), "aplikacija i Caddy poslužuju isti certifikat");
            assertEquals(served, storageFingerprint());
            JsonNode tls = get("/api/services/" + SVC + "/tls").path("certs").get(0);
            assertEquals("node-1", tls.path("node").asText(), tls.toString());
            assertTrue(tls.path("error").isNull(), tls.toString());
            assertTrue(!tls.toString().contains("PRIVATE KEY") && !tls.has("hash"), "bez ključa i sažetka u API-ju");

            say("simulirana obnova: novi par u Caddyjevom storageu, pa Isporuči sada");
            String startedAt = startedAt("node-1");
            String renewed = replaceCaddyCert();
            assertNotEquals(served, renewed);
            awaitJob(post("/api/services/" + SVC + "/tls/deliver", null).get("jobId").asText(), Duration.ofMinutes(3));
            await("aplikacija poslužuje obnovljeni certifikat", Duration.ofMinutes(1),
                    () -> renewed.equals(appFingerprint("node-1")));
            assertEquals(startedAt, startedAt("node-1"), "reload (nginx -s reload), ne restart");

            say("brisanje servisa na node-1");
            removeLeftover();
            assertEquals("gone", certsOn("node-1"), "certifikati obrisani s noda");

            // Premještanje (POST /move) traži offsite cilj backupa, kojeg demo nema (MOVE_NEEDS_OFFSITE); premještanje
            // na cilju primjenjuje commit kroz isti deploy, pa se ovdje isti put (deploy na drugom nodeu dok Caddy
            // već ima certifikat) provjerava ponovnim stvaranjem na node-2.
            say("isti servis na node-2: isporuka prije starta, bez čekanja");
            create("node-2");
            assertEquals(renewed, appFingerprint("node-2"), "certifikat isporučen u deployu, prije starta");
            assertEquals("0", sh("node-2", "docker inspect -f '{{.RestartCount}}' $(" + ps() + ")").strip(),
                    "nginx bez certifikata ne bi startao");
            assertEquals("node-2", get("/api/services/" + SVC + "/tls").path("certs").get(0).path("node").asText());

            say("brisanje servisa na node-2");
            removeLeftover();
            assertEquals("gone", certsOn("node-2"), "certifikati obrisani s noda");
        } finally {
            removeLeftover();
        }
    }

    /** Servis s primjenom na {@code node}; čeka posao stvaranja. */
    static void create(String node) throws Exception {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("compose", COMPOSE);
        req.put("env", List.of());
        req.put("name", SVC);
        req.put("node", node);
        req.put("domain", NAME);
        req.put("expose", Map.of("container", "app", "port", 80));
        req.put("apply", true);
        req.put("message", SVC + ": E2E isporuke certifikata");
        req.put("expectedHead", head());
        awaitJob(post("/api/services", req).get("jobId").asText(), Duration.ofMinutes(10));
    }

    static String certsOn(String node) throws Exception {
        return sh(node, "[ -e " + BASE + "/" + SVC + "/_data/certs ] && echo present || echo gone").strip();
    }

    // ---------------------------------------------------------------- certifikati

    /** SHA-256 otisak certifikata koji aplikacija na nodeu poslužuje na 8443 (prazno dok ne radi). */
    static String appFingerprint(String node) {
        try {
            return fingerprint(sh(node, "ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}"
                    + " {{end}}' $(" + ps() + ") | cut -d' ' -f1); echo | openssl s_client -connect \"$ip:8443\""
                    + " -servername " + NAME + " 2>/dev/null | openssl x509 -noout -fingerprint -sha256"));
        } catch (Exception e) {
            return "";
        }
    }

    /** Otisak certifikata koji Caddy poslužuje na 443 gatewaya (null dok ga nema). */
    static String caddyFingerprint() {
        try {
            String f = fingerprint(exec(List.of("sh", "-c", "echo | openssl s_client -connect 127.0.0.1:" + HTTPS_PORT
                    + " -servername " + NAME + " 2>/dev/null | openssl x509 -noout -fingerprint -sha256")));
            return f.isEmpty() ? null : f;
        } catch (Exception e) {
            return null;
        }
    }

    static String storageFingerprint() throws Exception {
        return fingerprint(sh("edge", "openssl x509 -noout -fingerprint -sha256 -in " + CADDY_CERTS + ".crt"));
    }

    /** Novi samopotpisani par (30 dana) umjesto Caddyjevog u storageu; vraća otisak. */
    static String replaceCaddyCert() throws Exception {
        sh("edge", "set -e; t=$(mktemp -d); openssl req -x509 -nodes -newkey ec -pkeyopt ec_paramgen_curve:P-256"
                + " -subj /CN=" + NAME + " -addext subjectAltName=DNS:" + NAME + " -days 30 -keyout $t/k -out $t/c"
                + " 2>/dev/null; cat $t/c > " + CADDY_CERTS + ".crt; cat $t/k > " + CADDY_CERTS + ".key; rm -rf $t");
        return storageFingerprint();
    }

    static String fingerprint(String out) {
        Matcher m = Pattern.compile("(?i)sha256 Fingerprint=([0-9A-F:]+)").matcher(out);
        return m.find() ? "sha256:" + m.group(1).toUpperCase() : "";
    }

    static String startedAt(String node) throws Exception {
        return sh(node, "docker inspect -f '{{.State.StartedAt}}' $(" + ps() + ")").strip();
    }

    static String ps() {
        return "docker compose -f " + BASE + "/" + SVC + "/compose.yml --project-name " + SVC + " ps -q app";
    }

    // ---------------------------------------------------------------- nodeovi i API

    /** Naredba na nodeu demo klastera (dind kontejner); greška kad ne uspije. */
    static String sh(String node, String cmd) throws Exception {
        return exec(List.of("docker", "exec", "spaas-demo-" + node + "-1", "sh", "-c", cmd));
    }

    static String exec(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IllegalStateException(cmd + ": " + out);
        return out;
    }

    private static void removeLeftover() throws Exception {
        if (call("GET", "/api/services/" + SVC, null).statusCode() != 200) return;
        HttpResponse<String> r = call("DELETE", "/api/services/" + SVC, Map.of("confirmName", SVC));
        assertEquals(200, r.statusCode(), r.body());
        awaitJob(JSON.readTree(r.body()).get("jobId").asText(), Duration.ofMinutes(10));
    }

    private static HttpResponse<String> call(String method, String path, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofMinutes(10));
        if (session != null) b.header("Cookie", "spaas_session=" + session);
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonNode ok(String method, String path, Object body) throws Exception {
        HttpResponse<String> r = call(method, path, body);
        assertEquals(2, r.statusCode() / 100, method + " " + path + ": " + r.statusCode() + " " + r.body());
        return r.body().isBlank() ? JSON.nullNode() : JSON.readTree(r.body());
    }

    private static JsonNode get(String path) throws Exception {
        return ok("GET", path, null);
    }

    private static JsonNode post(String path, Object body) throws Exception {
        return ok("POST", path, body);
    }

    private static String head() throws Exception {
        return get("/api/head").path("head").asText();
    }

    private static void awaitJob(String id, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode j = get("/api/jobs/" + id);
            String st = j.path("status").asText();
            if (!"running".equals(st)) {
                assertEquals("ok", st, "posao " + id + ": " + j.path("log").asText());
                return;
            }
            Thread.sleep(2000);
        }
        fail("posao " + id + " nije završio u " + timeout.toSeconds() + " s");
    }

    private static void await(String what, Duration timeout, Supplier<Boolean> done) throws InterruptedException {
        awaitValue(what, timeout, () -> Boolean.TRUE.equals(done.get()) ? "" : null);
    }

    /** Ponavlja dok {@code value} ne vrati nešto (ne null) i vraća to. */
    private static <T> T awaitValue(String what, Duration timeout, java.util.concurrent.Callable<T> value)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                T v = value.call();
                if (v != null) return v;
            } catch (Exception e) {
                // još ne
            }
            Thread.sleep(3000);
        }
        fail(what + ": nije dočekano u " + timeout.toSeconds() + " s");
        return null;
    }

    private static void say(String s) {
        System.out.println("== " + SVC + ": " + s);
    }
}
