package net.slavus.spaas.e2e;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import tools.jackson.databind.ObjectMapper;
import io.restassured.path.json.JsonPath;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.SpaasImages;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;

/**
 * Zajedničko za E2E testove u kojima kontroler radi kao kontejner na dind edgeu, instaliran s {@code install.sh}
 * ({@link InstallUpgradeE2EIT}, {@link NetworkAgentE2EIT}): JVM imageovi kontrolera iz {@code target/quarkus-app}
 * ({@code Dockerfile.jvm}), {@code spaas-node} i {@code spaas-caddy} pod prefiksom testnog registryja, REST API kroz
 * {@code curl} na edgeu (GUI je objavljen samo na {@code 127.0.0.1} edgea, kao kroz SSH tunel) i čišćenje.
 *
 * <p>Sve što test stvori na računalu nosi labelu {@value #LABEL} i briše se po imenu; nikad {@code prune}.
 */
final class ControllerContainerSupport {

    static final String LABEL = "spaas.e2e=task15";
    static final String LABEL_KEY = "spaas.e2e";
    static final String LABEL_VALUE = "task15";
    /** Verzije kontrolera: a (instalacija), b (uspješna nadogradnja), bad (ENTRYPOINT false). */
    static final String V_A = "9.0.1";
    static final String V_B = "9.0.2";
    static final String V_BAD = "9.0.3";
    static final String WHOAMI = "traefik/whoami:v1.11.0";
    /** Image Caddyja na kojem se temelji testni {@code spaas-caddy} (Caddy 2.11.9 s hetzner DNS-om i L4). */
    static final String CADDY_BASE = "spaas/caddy:0.5.0";
    static final String ADMIN = "admin";
    private static final ObjectMapper JSON = Mappers.json();

    private ControllerContainerSupport() {}

    // ---------------------------------------------------------------- imageovi

    static String controller(String prefix, String version) {
        return prefix + "/" + SpaasImages.CONTROLLER_REPO + ":" + version;
    }

    static String node(String prefix) {
        return prefix + "/" + SpaasImages.NODE_REPO + ":" + SpaasImages.NODE_TAG;
    }

    static String caddy(String prefix) {
        return prefix + "/" + SpaasImages.CADDY_REPO + ":" + SpaasImages.CADDY_TAG;
    }

    /**
     * Imageovi pod prefiksom {@code prefix} (prefiks je i {@code SPAAS_IMAGES_PREFIX} u imageu kontrolera): kontroler
     * {@link #V_A}, {@link #V_B} (isti slojevi, druga verzija) i {@link #V_BAD}, {@code spaas-node} iz
     * {@code images/node} s labelom sha konteksta i {@code spaas-caddy} (labela sha konteksta na {@link #CADDY_BASE};
     * razlika prema pravom 0.6.0 su samo DNS pluginovi cloudflare i route53). Svaki put se grade ponovno (slojevi su u
     * predmemoriji), da image odgovara trenutnom {@code target/quarkus-app}.
     */
    static List<String> buildImages(String prefix) throws Exception {
        assertEquals(true, Files.isRegularFile(Path.of("target/quarkus-app/quarkus-run.jar")),
                "nema target/quarkus-app (mvn package)");
        List<String> built = new ArrayList<>();
        for (String v : List.of(V_A, V_B)) {
            check(host(1800, "docker", "build", "-q", "-f", "src/main/docker/Dockerfile.jvm",
                    "--build-context", "deploy=../deploy", "--build-arg", "SPAAS_VERSION=" + v,
                    "--build-arg", "IMAGES_PREFIX=" + prefix, "--label", LABEL, "-t", controller(prefix, v), "."),
                    "build " + controller(prefix, v));
            built.add(controller(prefix, v));
        }
        check(host(600, "docker", "build", "-q", "-f", "src/test/docker/upgrade/Dockerfile.bad",
                "--build-arg", "BASE=" + controller(prefix, V_B), "--build-arg", "SPAAS_VERSION=" + V_BAD,
                "--label", LABEL, "-t", controller(prefix, V_BAD), "src/test/docker/upgrade"),
                "build " + controller(prefix, V_BAD));
        built.add(controller(prefix, V_BAD));
        check(host(1800, "docker", "build", "-q", "--network", "host",
                "--label", SpaasImages.CONTEXT_LABEL + "=" + SpaasImages.NODE_CONTEXT_SHA256, "--label", LABEL,
                "-t", node(prefix), "../images/node"), "build " + node(prefix));
        built.add(node(prefix));
        if (host(60, "docker", "image", "inspect", CADDY_BASE).code() != 0) {
            check(host(600, "docker", "pull", "-q", "caddy:2.11.9"), "pull caddy");
            check(host(60, "docker", "tag", "caddy:2.11.9", CADDY_BASE), "tag caddy");
        }
        check(hostStdin(600, "FROM " + CADDY_BASE + "\n", "docker", "build", "-q",
                "--label", SpaasImages.CONTEXT_LABEL + "=" + SpaasImages.CADDY_CONTEXT_SHA256, "--label", LABEL,
                "-t", caddy(prefix), "-"), "build " + caddy(prefix));
        built.add(caddy(prefix));
        if (host(60, "docker", "image", "inspect", WHOAMI).code() != 0) {
            check(host(600, "docker", "pull", "-q", WHOAMI), "pull " + WHOAMI);
        }
        return built;
    }

    /** Briše tagove koje je test napravio (po imenu); s {@code -Dspaas.it.keep-images=true} ostaju za sljedeći run. */
    static void removeImages(List<String> tags) {
        if (Boolean.getBoolean("spaas.it.keep-images")) return;
        for (String t : tags) {
            try {
                host(120, "docker", "image", "rm", t);
            } catch (Exception e) {
                // ostaje; labela spaas.e2e=task15
            }
        }
    }

    /** {@code docker save} na računalu pa {@code docker load} u dind kontejner. */
    static void load(Path tmp, GenericContainer<?> c, List<String> images) throws Exception {
        Path tar = Files.createTempFile(tmp, "images", ".tar");
        List<String> cmd = new ArrayList<>(List.of("docker", "save", "-o", tar.toString()));
        cmd.addAll(images);
        check(host(900, cmd.toArray(String[]::new)), "docker save " + images);
        c.copyFileToContainer(org.testcontainers.utility.MountableFile.forHostPath(tar), "/root/load.tar");
        Files.delete(tar);
        on(c, "docker load -q -i /root/load.tar >/dev/null && rm -f /root/load.tar");
    }

    /**
     * Prvi chunk kataloga jezika {@code lang} u GUI-ju zapakiranom u jar aplikacije
     * ({@code META-INF/resources/_app/immutable/…/<lang>.<hash>.js}), kao putanja na poslužitelju.
     */
    static String catalogChunk(String lang) throws IOException {
        // Vite imenuje chunk samo hashom: traži se chunk s najduljim prijevodom iz <lang>.json
        Map<?, ?> catalog = JSON.readValue(Path.of("src/main/webui/src/lib/i18n/" + lang + ".json").toFile(),
                Map.class);
        List<String> values = new ArrayList<>();
        collect(catalog, values);
        String probe = values.stream().max(java.util.Comparator.comparingInt(String::length)).orElseThrow();
        Pattern p = Pattern.compile("META-INF/resources(/_app/immutable/.*\\.js)");
        for (String jar : List.of("target/quarkus-app/quarkus/generated-bytecode.jar")) {
            try (ZipFile z = new ZipFile(jar)) {
                var e = z.entries();
                while (e.hasMoreElements()) {
                    var entry = e.nextElement();
                    Matcher m = p.matcher(entry.getName());
                    if (!m.matches()) continue;
                    String text = new String(z.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                    if (text.contains(probe) || text.contains(JSON.writeValueAsString(probe))) return m.group(1);
                }
            }
        }
        throw new AssertionError("u GUI-ju nema chunka kataloga " + lang + " (GUI nije izgrađen?)");
    }

    private static void collect(Object node, List<String> out) {
        if (node instanceof Map<?, ?> m) {
            for (Object v : m.values()) collect(v, out);
        } else if (node instanceof String s && !s.contains("{") && !s.contains("\"") && !s.contains("\\")) {
            out.add(s);
        }
    }

    // ---------------------------------------------------------------- API kroz curl na edgeu

    /** Odgovor: HTTP status (0 kad veza nije uspjela), zaglavlja i tijelo. */
    record Resp(int status, String headers, String body) {
        JsonPath json() {
            return JsonPath.from(body);
        }

        JsonPath ok() {
            assertEquals(200, status, body);
            return json();
        }

        String code() {
            try {
                return json().getString("code");
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    /** REST API kontrolera na {@code 127.0.0.1:<port>} edge kontejnera (kao kroz SSH tunel), uz sesiju. */
    static final class Api {
        private final GenericContainer<?> edge;
        private final String base;
        String session;

        Api(GenericContainer<?> edge, int port) {
            this.edge = edge;
            this.base = "http://127.0.0.1:" + port;
        }

        Resp get(String path) {
            return call("GET", path, null, Map.of());
        }

        Resp post(String path, Object body) {
            return call("POST", path, body, Map.of());
        }

        Resp put(String path, Object body) {
            return call("PUT", path, body, Map.of());
        }

        Resp call(String method, String path, Object body, Map<String, String> headers) {
            List<String> cmd = new ArrayList<>(List.of("curl", "-sS", "-i", "-m", "120", "-X", method,
                    "-w", "\n%{http_code}"));
            if (session != null) cmd.addAll(List.of("-H", "Cookie: spaas_session=" + session));
            for (var h : headers.entrySet()) cmd.addAll(List.of("-H", h.getKey() + ": " + h.getValue()));
            if (body != null) {
                cmd.addAll(List.of("-H", "Content-Type: application/json", "--data-binary", json(body)));
            }
            cmd.add(base + path);
            try {
                Container.ExecResult r = edge.execInContainer(cmd.toArray(String[]::new));
                return parse(r.getStdout());
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        /** Prijava lokalnog računa: lozinka, pa upis TOTP-a (prva prijava) ili TOTP kod; sesija ostaje u ovom klijentu. */
        void login(String user, String password) {
            session = null;
            Resp r = post("/api/auth/login", Map.of("username", user, "password", password));
            if (r.status() == 204) {
                session = cookie(r);
                return;
            }
            JsonPath step = r.ok();
            assertEquals("enroll", step.getString("step"), r.body());
            Resp enrolled = post("/api/auth/totp/enroll", Map.of("ticket", step.getString("ticket"), "code",
                    totp(step.getString("secret"))));
            assertEquals(204, enrolled.status(), enrolled.body());
            session = cookie(enrolled);
        }

        /** Čeka posao; vraća snimku posla nakon završetka. */
        JsonPath awaitJob(String id, Duration timeout) throws InterruptedException {
            assertNotNull(id, "posao nije pokrenut");
            long deadline = System.nanoTime() + timeout.toNanos();
            JsonPath j = null;
            while (System.nanoTime() < deadline) {
                Resp r = get("/api/jobs/" + id);
                if (r.status() == 200) {
                    j = r.json();
                    if (!"running".equals(j.getString("status"))) return j;
                }
                Thread.sleep(1000);
            }
            throw new AssertionError("posao " + id + " nije završio: " + (j == null ? "?" : j.prettify()));
        }

        void awaitJobOk(String id, Duration timeout) throws InterruptedException {
            JsonPath j = awaitJob(id, timeout);
            assertEquals("ok", j.getString("status"), j.prettify());
        }

        String head() {
            return get("/api/head").ok().getString("head");
        }
    }

    private static String cookie(Resp r) {
        Matcher m = Pattern.compile("(?im)^set-cookie:\\s*spaas_session=([^;\\r\\n]+)").matcher(r.headers());
        if (!m.find()) throw new AssertionError("nema kolačića sesije: " + r.headers());
        return m.group(1);
    }

    static Resp parse(String out) {
        int nl = out.lastIndexOf('\n');
        int status;
        try {
            status = Integer.parseInt(out.substring(nl + 1).strip());
        } catch (NumberFormatException e) {
            status = 0;
        }
        String rest = nl < 0 ? "" : out.substring(0, nl);
        // 100 Continue i slični međuodgovori
        while (rest.startsWith("HTTP/") && rest.matches("(?s)HTTP/\\S+ 1\\d\\d.*")) {
            int end = rest.indexOf("\r\n\r\n");
            if (end < 0) break;
            rest = rest.substring(end + 4);
        }
        int split = rest.indexOf("\r\n\r\n");
        if (split < 0) return new Resp(status, rest, "");
        return new Resp(status, rest.substring(0, split), rest.substring(split + 4));
    }

    static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- čekanje

    /** Ponavlja {@code read} dok {@code done} ne vrijedi ili ne istekne {@code timeout}; vraća zadnju vrijednost. */
    static <T> T await(String what, Duration timeout, Supplier<T> read, Predicate<T> done)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        T last = null;
        while (System.nanoTime() < deadline) {
            try {
                last = read.get();
                if (done.test(last)) return last;
            } catch (RuntimeException | AssertionError e) {
                // npr. kontroler se ponovno pokreće (veza odbijena, 502, istekla sesija)
            }
            Thread.sleep(2000);
        }
        throw new AssertionError(what + ": nije dočekano u " + timeout.toSeconds() + " s; zadnje: " + last);
    }

    // ---------------------------------------------------------------- naredbe

    record Out(int code, String out) {}

    static String on(GenericContainer<?> c, String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = c.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    static Out run(GenericContainer<?> c, String cmd) {
        try {
            Container.ExecResult r = c.execInContainer("sh", "-c", cmd);
            return new Out(r.getExitCode(), r.getStdout() + r.getStderr());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static Out host(long timeoutSec, String... cmd) throws IOException, InterruptedException {
        return hostStdin(timeoutSec, null, cmd);
    }

    static Out hostStdin(long timeoutSec, String stdin, String... cmd) throws IOException, InterruptedException {
        Path log = Files.createTempFile("spaas-e2e-cmd", ".log");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile());
            if (stdin == null) pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
            Process p = pb.start();
            if (stdin != null) {
                try (OutputStream os = p.getOutputStream()) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            }
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Out(-1, "istek vremena: " + String.join(" ", cmd));
            }
            return new Out(p.exitValue(), Files.readString(log));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    static Out check(Out r, String what) {
        if (r.code() != 0) throw new IllegalStateException(what + ": " + r.out());
        return r;
    }

    /** Slobodno mjesto (u GB) na datotečnom sustavu putanje. */
    static long freeGb(String path) throws IOException {
        return Files.getFileStore(Path.of(path)).getUsableSpace() / (1024L * 1024 * 1024);
    }

    static String ip(GenericContainer<?> c) {
        return c.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    }

    // ---------------------------------------------------------------- TOTP

    static String totp(String base32Secret) {
        long step = Math.floorDiv(Instant.now().getEpochSecond(), 30);
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(base32(base32Secret), "HmacSHA1"));
            byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
            int o = h[h.length - 1] & 0x0f;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
            return String.format("%06d", bin % 1_000_000);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] base32(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        var out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (char c : s.replace("=", "").toUpperCase(java.util.Locale.ROOT).toCharArray()) {
            buffer = (buffer << 5) | alphabet.indexOf(c);
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }
}
