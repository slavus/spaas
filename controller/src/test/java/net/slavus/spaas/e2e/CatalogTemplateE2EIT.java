package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.templates.CatalogIndex;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Predlošci iz {@code catalog/} na pravom klasteru: demo klaster Northwind ({@code dev/demo/up.sh}) mora raditi. Za
 * svaki id predložak (provjeren protiv sha256 iz {@code index.yml}) ide u {@code templates/<id>/} repoa klastera,
 * servis se stvara kroz API na {@code node-1} s domenom {@code <id>.northwind.example}, pa:
 * HTTPS kroz Caddy ({@code tls internal}) → upis podatka → backup → brisanje podatka → povratak → podatak je opet tu →
 * brisanje servisa. Usput se mjeri vršna memorija kontejnera servisa (prijedlog {@code minMemoryMb}).
 *
 * <p>Što se provjerava za pojedini predložak piše u {@code e2e/templates/<id>.probe.yml} ({@link Probe}).
 *
 * <pre>
 * dev/demo/up.sh
 * MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test-compile failsafe:integration-test failsafe:verify \
 *   -DskipITs=false -Dquarkus.quinoa=false -Dit.test=CatalogTemplateE2EIT -Dspaas.it.templates=nextcloud,gitea
 * </pre>
 *
 * Bez {@code spaas.it.templates}: svi {@code draft} unosi iz {@code index.yml}. Rezultat (trajanje, vršna memorija)
 * dopisuje se u {@code target/catalog-e2e.txt}.
 */
class CatalogTemplateE2EIT {

    static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    static final Path CATALOG = ROOT.resolve("catalog");
    static final Path DEMO_DATA = ROOT.resolve("dev/demo/.data");
    static final Path PROBES = Path.of("src/test/java/net/slavus/spaas/e2e/templates");
    static final String API = "http://127.0.0.1:" + System.getenv().getOrDefault("SPAAS_DEMO_GUI_PORT", "18080");
    static final String HTTPS_PORT = System.getenv().getOrDefault("SPAAS_DEMO_HTTPS_PORT", "18443");
    static final String REPO = "ssh://root@10.251.80.10/srv/spaas.git";
    static final String BASE_DOMAIN = "northwind.example";
    static final String NODE = "node-1";
    static final String BASE_PATH = "/services";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper STRICT_YAML = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static String session;

    // ---------------------------------------------------------------- probe.yml

    /**
     * {@code e2e/templates/<id>.probe.yml}. U tekstu koraka zamjenjuju se {@code ${marker}} (slučajan podatak ovog
     * pokretanja), {@code ${name}}, {@code ${domain}} i {@code ${credential:KEY}} (početne vjerodajnice iz odgovora na
     * stvaranje) i {@code ${var:KEY}} (vrijednost koju je ranije uhvatio {@code capture} HTTP koraka).
     *
     * <pre>
     * timeoutSec: 900            # čekanje da aplikacija odgovori kroz HTTPS (zadano 600)
     * check: {http: {path: /status.php, status: 200, contains: '"installed":true'}}
     * write: {http: {method: PUT, path: /x, user: admin, password: '${credential:P}', body: '${marker}', status: 201}}
     * read:  {exec: {container: db, user: postgres, command: [psql, -tAc, 'select 1'], contains: '${marker}'}}
     * remove: {...}              # briše upisani podatak (prije povratka backupa)
     * setup: [{...}, ...]        # neobavezno: redom, jednom nakon prvog check (npr. prvi korisnik)
     * login: {http: {method: POST, path: /api/login, body: '...', capture: {TOKEN: '"token":"([^"]+)"'}}}
     *                            # neobavezno: prije svakog write, read i remove (token za ${var:TOKEN})
     * </pre>
     */
    record Probe(Integer timeoutSec, Step check, List<Step> setup, Step login, Step write, Step read, Step remove) {}

    /** Točno jedno od {@code http} (kroz Caddy, https://domena) ili {@code exec} (docker compose exec na nodeu). */
    record Step(Http http, Exec exec) {}

    record Http(String method, String path, String user, String password, String body, Map<String, String> headers,
            Integer status, String contains, Map<String, String> capture) {}

    record Exec(String container, String user, List<String> command, String contains, Map<String, String> capture) {}

    record Result(int status, String body) {}

    /** Odgovor HTTPS poziva: status, zaglavlja (za {@code capture}) i tijelo. */
    record HttpResult(int status, String headers, String body) {}

    static Probe probe(String id) throws IOException {
        Path f = PROBES.resolve(id + ".probe.yml");
        assertTrue(Files.isRegularFile(f), "nema " + f + " (što provjeriti za " + id + ")");
        Probe p = STRICT_YAML.readValue(f.toFile(), Probe.class);
        for (Step s : new Step[] {p.check(), p.write(), p.read(), p.remove()}) {
            assertNotNull(s, id + ": probe treba check, write, read i remove");
            assertTrue((s.http() == null) != (s.exec() == null), id + ": korak je http ili exec");
        }
        List<Step> optional = new ArrayList<>(p.setup() == null ? List.of() : p.setup());
        optional.add(p.login());
        for (Step s : optional) {
            assertTrue(s == null || (s.http() == null) != (s.exec() == null), id + ": korak je http ili exec");
        }
        return p;
    }

    // ---------------------------------------------------------------- id-ovi

    static Stream<String> templates() throws IOException {
        CatalogIndex idx = index();
        String prop = System.getProperty("spaas.it.templates", "").strip();
        if (!prop.isEmpty()) {
            return Stream.of(prop.split("\\s*,\\s*"));
        }
        return idx.entries().stream().filter(CatalogIndex.Entry::draft).map(CatalogIndex.Entry::id);
    }

    static CatalogIndex index() throws IOException {
        return CatalogIndex.parse(Files.readAllBytes(CATALOG.resolve("index.yml")), 200);
    }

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

    // ---------------------------------------------------------------- tok

    @ParameterizedTest(name = "{0}")
    @MethodSource("templates")
    void templateRunsBacksUpAndRestores(String id) throws Exception {
        long start = System.nanoTime();
        CatalogIndex.Entry entry = index().entries().stream().filter(e -> e.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError(id + " nije u catalog/index.yml"));
        assertEquals(List.of(), entry.problems(), id);
        Probe probe = probe(id);
        String name = id;
        String domain = id + "." + BASE_DOMAIN;
        Duration timeout = Duration.ofSeconds(probe.timeoutSec() == null ? 600 : probe.timeoutSec());

        say(id, "predložak u repo klastera");
        pushTemplate(entry);
        removeLeftover(name);

        say(id, "stvaranje servisa na " + NODE);
        JsonNode tpl = get("/api/templates/" + id);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("template", id);
        req.put("name", name);
        req.put("node", NODE);
        req.put("domain", tpl.hasNonNull("expose") ? domain : null);
        req.put("expose", tpl.hasNonNull("expose") ? JSON.convertValue(tpl.get("expose"), Map.class) : null);
        req.put("allowDraft", true);
        req.put("apply", true);
        req.put("message", name + ": E2E predloška iz kataloga");
        req.put("expectedHead", head());
        MemorySampler mem = new MemorySampler(name);
        mem.start();
        boolean passed = false;
        try {
            JsonNode created = post("/api/services", req);
            Map<String, String> vars = new LinkedHashMap<>();
            for (JsonNode c : created.path("credentials")) {
                vars.put("credential:" + c.get("key").asText(), c.get("value").asText());
            }
            vars.put("name", name);
            vars.put("domain", domain);
            vars.put("marker", "spaas-it-" + HexFormat.of().formatHex(java.security.SecureRandom.getSeed(6)));
            assertTrue(created.path("applied").asBoolean(), created.toPrettyString());
            awaitJob(created.get("jobId").asText(), timeout.plusMinutes(5));

            say(id, "HTTPS kroz Caddy");
            awaitStep(id, "check", probe.check(), vars, name, domain, timeout);
            if (probe.setup() != null) {
                for (Step s : probe.setup()) {
                    assertStep(id, "setup", null, s, vars, name, domain);
                }
            }
            say(id, "upis podatka");
            awaitStep(id, "write", probe.login(), probe.write(), vars, name, domain, Duration.ofMinutes(2));
            assertStep(id, "read", probe.login(), probe.read(), vars, name, domain);

            say(id, "backup");
            awaitJob(post("/api/services/" + name + "/backups/run", null).get("jobId").asText(), timeout);
            String ts = newestSnapshot(name);

            say(id, "brisanje podatka");
            assertStep(id, "remove", probe.login(), probe.remove(), vars, name, domain);
            assertFalse(run(probe.login(), probe.read(), vars, name, domain).ok(),
                    id + ": podatak je i dalje tu nakon remove");

            say(id, "povratak backupa " + ts);
            Map<String, Object> restore = new LinkedHashMap<>();
            restore.put("ts", ts);
            restore.put("scope", "all");
            restore.put("target", "inplace");
            restore.put("confirmName", name);
            awaitJob(post("/api/services/" + name + "/restore", restore).get("jobId").asText(), timeout);
            awaitStep(id, "check", probe.check(), vars, name, domain, timeout);
            awaitStep(id, "read", probe.login(), probe.read(), vars, name, domain, Duration.ofMinutes(2));
            passed = true;
        } finally {
            mem.stop();
            say(id, "brisanje servisa");
            removeLeftover(name);
            result(id, entry.version(), passed, start, mem.peakMb());
        }
    }

    /** Trajanje i vršna memorija (i za neuspjeh: memorija do pada je i dalje korisna) u target/catalog-e2e.txt. */
    private static void result(String id, String version, boolean passed, long start, long peak) throws IOException {
        long sec = Duration.ofNanos(System.nanoTime() - start).toSeconds();
        long suggested = (long) Math.ceil(peak * 1.25 / 64.0) * 64;
        String line = "%s %s %s: %d s, vršna memorija %d MB, prijedlog minMemoryMb %d%n".formatted(id, version,
                passed ? "PROLAZ" : "PAD", sec, peak, suggested);
        System.out.print("== " + line);
        Files.writeString(Path.of("target/catalog-e2e.txt"), java.time.Instant.now() + " " + line,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    // ---------------------------------------------------------------- predložak u repo

    /** Datoteke iz kataloga (sha256 kao u indexu) u {@code templates/<id>/} repoa klastera; webhook javlja commit. */
    private static void pushTemplate(CatalogIndex.Entry e) throws Exception {
        Map<String, byte[]> writes = new LinkedHashMap<>();
        for (String f : CatalogIndex.FILES) {
            byte[] b = Files.readAllBytes(CATALOG.resolve(e.path()).resolve(f));
            assertEquals(e.sha256().get(f), sha256(b), e.id() + "/" + f + ": sha256 iz index.yml");
            writes.put("templates/" + e.id() + "/" + f, b);
        }
        JGitStore git = new JGitStore(DEMO_DATA.resolve("it-repo"), REPO, DEMO_DATA.resolve("keys/id_ed25519"));
        git.fetchAndFastForward();
        boolean same = writes.entrySet().stream()
                .allMatch(w -> git.read(w.getKey()).map(b -> java.util.Arrays.equals(b, w.getValue())).orElse(false));
        if (!same) {
            git.commit(writes, Set.of(), "test: predložak " + e.id() + " " + e.version() + " (E2E kataloga)", "e2e");
            git.push();
        }
        String h = git.head();
        String secret = post("/api/webhook/secret", null).get("secret").asText();
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        HttpRequest r = HttpRequest.newBuilder(URI.create(API + "/api/webhook/git"))
                .header("Content-Type", "application/json")
                .header("X-Hub-Signature-256", "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload)))
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
        HTTP.send(r, HttpResponse.BodyHandlers.discarding());
        // kontroler nakon fetcha može dodati svoj commit, pa se čeka da njegov repo sadrži naš commit
        await("kontroler vidi " + h, Duration.ofMinutes(2), () -> {
            try {
                git.fetchAndFastForward();
                return git.log(200, null).stream().anyMatch(c -> c.id().equals(h)) && git.head().equals(head())
                        && call("GET", "/api/templates/" + e.id(), null).statusCode() == 200;
            } catch (Exception x) {
                return false;
            }
        });
    }

    /** Servis iz prijašnjeg (prekinutog) pokretanja: brisanje kroz API (završna snimka ostaje na nodeu). */
    private static void removeLeftover(String name) throws Exception {
        if (call("GET", "/api/services/" + name, null).statusCode() != 200) {
            return;
        }
        HttpResponse<String> r = call("DELETE", "/api/services/" + name, Map.of("confirmName", name));
        assertEquals(200, r.statusCode(), r.body());
        awaitJob(JSON.readTree(r.body()).get("jobId").asText(), Duration.ofMinutes(15));
    }

    private static String newestSnapshot(String name) throws Exception {
        List<String> ok = new ArrayList<>();
        for (JsonNode s : get("/api/services/" + name + "/backups")) {
            if ("ok".equals(s.path("status").asText())) {
                ok.add(s.get("ts").asText());
            }
        }
        assertFalse(ok.isEmpty(), name + ": nema uspjele snimke");
        return ok.stream().max(String::compareTo).orElseThrow();
    }

    // ---------------------------------------------------------------- koraci

    record Outcome(boolean ok, String detail) {}

    private static void assertStep(String id, String what, Step login, Step s, Map<String, String> vars,
            String name, String domain) throws Exception {
        Outcome o = run(login, s, vars, name, domain);
        assertTrue(o.ok(), id + " " + what + ": " + o.detail());
    }

    private static void awaitStep(String id, String what, Step s, Map<String, String> vars, String name,
            String domain, Duration timeout) throws Exception {
        awaitStep(id, what, null, s, vars, name, domain, timeout);
    }

    private static void awaitStep(String id, String what, Step login, Step s, Map<String, String> vars,
            String name, String domain, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        Outcome o;
        do {
            o = run(login, s, vars, name, domain);
            if (o.ok()) {
                return;
            }
            Thread.sleep(5000);
        } while (System.nanoTime() < deadline);
        fail(id + " " + what + " nije uspio u " + timeout.toSeconds() + " s: " + o.detail());
    }

    /** Korak, a prije njega {@code login} (ako postoji); neuspjeh prijave je neuspjeh koraka. */
    static Outcome run(Step login, Step s, Map<String, String> vars, String name, String domain) throws Exception {
        if (login != null) {
            Outcome o = run(login, vars, name, domain);
            if (!o.ok()) {
                return new Outcome(false, "login: " + o.detail());
            }
        }
        return run(s, vars, name, domain);
    }

    static Outcome run(Step s, Map<String, String> vars, String name, String domain) throws Exception {
        if (s.http() != null) {
            Http h = s.http();
            Map<String, String> headers = new LinkedHashMap<>();
            if (h.headers() != null) {
                h.headers().forEach((k, v) -> headers.put(k, sub(v, vars)));
            }
            HttpResult r = https(domain, h.method() == null ? "GET" : h.method(), sub(h.path(), vars),
                    h.user() == null ? null : sub(h.user(), vars) + ":" + sub(h.password(), vars),
                    h.body() == null ? null : sub(h.body(), vars), headers);
            int want = h.status() == null ? 200 : h.status();
            boolean ok = r.status() == want && (h.contains() == null || r.body().contains(sub(h.contains(), vars)));
            String detail = "HTTP " + r.status() + " (očekivano " + want + "): " + abbrev(r.body());
            return capture(ok, detail, h.capture(), r.headers() + "\n" + r.body(), vars);
        }
        Exec e = s.exec();
        List<String> cmd = new ArrayList<>(List.of("docker", "exec", "-w", BASE_PATH + "/" + name, container(NODE),
                "docker", "compose", "exec", "-T"));
        if (e.user() != null) {
            cmd.addAll(List.of("-u", e.user()));
        }
        cmd.add(e.container());
        e.command().forEach(a -> cmd.add(sub(a, vars)));
        Result r = exec(cmd, null);
        boolean ok = r.status() == 0 && (e.contains() == null || r.body().contains(sub(e.contains(), vars)));
        return capture(ok, "izlaz " + r.status() + ": " + abbrev(r.body()), e.capture(), r.body(), vars);
    }

    /** Uspješan korak: svaki {@code capture} regex (prva grupa) iz {@code text} u {@code ${var:KEY}}. */
    private static Outcome capture(boolean ok, String detail, Map<String, String> capture, String text,
            Map<String, String> vars) {
        if (ok && capture != null) {
            for (Map.Entry<String, String> c : capture.entrySet()) {
                Matcher m = Pattern.compile(c.getValue()).matcher(text);
                if (!m.find()) {
                    return new Outcome(false, "capture " + c.getKey() + " nije pronađen; " + detail);
                }
                vars.put("var:" + c.getKey(), m.group(1));
            }
        }
        return new Outcome(ok, detail);
    }

    private static String sub(String s, Map<String, String> vars) {
        if (s == null) {
            return null;
        }
        Matcher m = Pattern.compile("\\$\\{([a-z]+(?::[A-Za-z0-9_]+)?)}").matcher(s);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String v = vars.get(m.group(1));
            if (v == null) {
                throw new IllegalArgumentException("nepoznata zamjena ${" + m.group(1) + "}");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(v));
        }
        return m.appendTail(out).toString();
    }

    /** HTTPS kroz Caddy demo klastera ({@code tls internal}, pa bez provjere certifikata); lozinka ide kroz stdin. */
    static HttpResult https(String domain, String method, String path, String userPass, String body,
            Map<String, String> headers) throws Exception {
        Path out = Files.createTempFile("spaas-it-", ".body");
        Path hdr = Files.createTempFile("spaas-it-", ".headers");
        try {
            StringBuilder cfg = new StringBuilder();
            if (userPass != null) {
                cfg.append("user = \"").append(userPass.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"\n");
            }
            List<String> cmd = new ArrayList<>(List.of("curl", "-sk", "--max-time", "60", "-K", "-", "-X", method,
                    "--resolve", domain + ":" + HTTPS_PORT + ":127.0.0.1", "-o", out.toString(), "-D", hdr.toString(), "-w",
                    "%{http_code}"));
            headers.forEach((k, v) -> cmd.addAll(List.of("-H", k + ": " + v)));
            Path in = null;
            if (body != null) {
                in = Files.createTempFile("spaas-it-", ".in");
                Files.writeString(in, body);
                cmd.addAll(List.of("--data-binary", "@" + in));
            }
            cmd.add("https://" + domain + ":" + HTTPS_PORT + path);
            Result r = exec(cmd, cfg.toString());
            if (in != null) {
                Files.deleteIfExists(in);
            }
            int code;
            try {
                code = Integer.parseInt(r.body().strip());
            } catch (NumberFormatException e) {
                code = 0;
            }
            return new HttpResult(code, Files.readString(hdr), Files.readString(out));
        } finally {
            Files.deleteIfExists(out);
            Files.deleteIfExists(hdr);
        }
    }

    static Result exec(List<String> cmd, String stdin) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        if (stdin != null) {
            p.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
        }
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(p.waitFor(), out);
    }

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
    }

    static String container(String node) {
        return "spaas-demo-" + node + "-1";
    }

    private static String abbrev(String s) {
        String t = s.strip();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    // ---------------------------------------------------------------- memorija

    /** Vršni zbroj memorije kontejnera servisa ({@code docker stats} na nodeu svakih 5 s). */
    static final class MemorySampler {
        private final String prefix;
        private final AtomicLong peak = new AtomicLong();
        private volatile boolean running = true;
        private Thread thread;

        MemorySampler(String service) {
            this.prefix = service + "-";
        }

        void start() {
            thread = Thread.ofVirtual().start(() -> {
                while (running) {
                    try {
                        Result r = exec(List.of("docker", "exec", container(NODE), "docker", "stats", "--no-stream",
                                "--format", "{{.Name}}\t{{.MemUsage}}"), null);
                        long sum = 0;
                        for (String l : r.body().split("\n")) {
                            String[] f = l.split("\t");
                            if (f.length == 2 && f[0].startsWith(prefix)) {
                                sum += mib(f[1].split("/")[0].strip());
                            }
                        }
                        peak.accumulateAndGet(sum, Math::max);
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        // node privremeno ne odgovara: sljedeći uzorak
                    }
                }
            });
        }

        void stop() throws InterruptedException {
            running = false;
            thread.interrupt();
            thread.join(10_000);
        }

        long peakMb() {
            return peak.get();
        }

        static long mib(String v) {
            Matcher m = Pattern.compile("([0-9.]+)\\s*([KMG]i?B|B)").matcher(v);
            if (!m.find()) {
                return 0;
            }
            double n = Double.parseDouble(m.group(1));
            return Math.round(switch (m.group(2).charAt(0)) {
                case 'G' -> n * 1024;
                case 'M' -> n;
                case 'K' -> n / 1024;
                default -> n / 1024 / 1024;
            });
        }
    }

    // ---------------------------------------------------------------- API

    private static HttpResponse<String> call(String method, String path, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofMinutes(2));
        if (session != null) {
            b.header("Cookie", "spaas_session=" + session);
        }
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
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(done.get())) {
                return;
            }
            Thread.sleep(2000);
        }
        fail(what + ": nije dočekano u " + timeout.toSeconds() + " s");
    }

    private static void say(String id, String s) {
        System.out.println("== " + id + ": " + s);
    }
}
