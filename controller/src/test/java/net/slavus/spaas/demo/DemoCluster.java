package net.slavus.spaas.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.wg.WireguardService;

/**
 * Postavljanje demo klastera Northwind kroz pravi API kontrolera (samo dev kod, poziva ga {@code dev/demo/up.sh}
 * nakon {@code install.sh} na edgeu): nodeovi {@code node-1} i {@code node-2}, WireGuard (kao u
 * {@code NetworkAgentE2EIT}: priprema postojećeg noda u dindu nije moguća, pa wg postavlja {@link WireguardService}
 * u ovom JVM-u nad istim repoom), servisi, korisnici i uloge, zaustavljen servis, drift i po želji Swarm.
 *
 * <pre>java -cp … net.slavus.spaas.demo.DemoCluster &lt;data-dir&gt; [--swarm]</pre>
 *
 * {@code <data-dir>} je {@code dev/demo/.data}: {@code keys/} (ključ i known_hosts), {@code admin-password},
 * {@code seed/credentials.txt} (piše se ovdje).
 */
public final class DemoCluster {

    static final String API = "http://127.0.0.1:" + System.getenv().getOrDefault("SPAAS_DEMO_GUI_PORT", "18080");
    static final String EDGE_IP = "10.251.80.10";
    static final Map<String, String> NODES = Map.of("node-1", "10.251.80.11", "node-2", "10.251.80.12");
    static final String REPO = "ssh://root@" + EDGE_IP + "/srv/spaas.git";
    static final String D = DemoHistorySeeder.DEMO_DOMAIN;
    static final Duration T = Duration.ofMinutes(15);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private String session;

    private DemoCluster() {}

    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[0]).toAbsolutePath();
        boolean swarm = List.of(args).contains("--swarm");
        new DemoCluster().run(data, swarm);
    }

    void run(Path data, boolean swarm) throws Exception {
        Path keys = data.resolve("keys");
        String adminPassword = Files.readString(data.resolve("admin-password")).strip();
        login("admin", adminPassword);
        say("nodeovi");
        String deployKey = get("/api/cluster/settings").path("deployKey").asText();
        for (String n : NODES.keySet()) {
            docker("exec", container(n), "sh", "-c", "grep -qxF '" + deployKey + "' /root/.ssh/authorized_keys"
                    + " || printf '%s\\n' '" + deployKey + "' >> /root/.ssh/authorized_keys");
        }
        JGitStore git = new JGitStore(data.resolve("repo"), REPO, keys.resolve("id_ed25519"));
        awaitHead(git);
        for (var e : NODES.entrySet()) {
            if (get("/api/nodes").findValuesAsText("name").contains(e.getKey())) continue;
            Map<String, Object> add = new LinkedHashMap<>();
            add.put("name", e.getKey());
            add.put("address", e.getValue());
            add.put("port", 22);
            add.put("user", "root");
            add.put("hostKey", SshNodeExecutor.fingerprint(SshNodeExecutor.probeHostPublicKey(e.getValue(), 22)));
            add.put("basePath", "/services");
            awaitJob(post("/api/nodes", add).path("jobId").asText());
        }

        say("WireGuard");
        WireguardService wg = wireguard(git, keys);
        git.fetchAndFastForward();
        for (String n : List.of("edge", "node-1", "node-2")) {
            System.out.println("  " + n + " → " + wg.setupNode(n, null, "ana"));
        }
        for (String n : NODES.keySet()) {
            await("handshake " + n, Duration.ofSeconds(90), () -> wg.handshakeAge(n).isPresent());
        }
        awaitHead(git);

        // edge nema servisa, pa spaas-node (kolektor metrika) na njemu instalira gumb „ponovna instalacija“
        awaitJob(post("/api/nodes/edge/install", null).path("jobId").asText());

        say("servisi");
        for (Svc s : services()) {
            if (exists("/api/services/" + s.name)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("compose", s.compose);
            m.put("env", s.env);
            m.put("name", s.name);
            m.put("node", s.node);
            m.put("domain", s.domain);
            m.put("expose", s.expose);
            m.put("allowDraft", false);
            m.put("apply", true);
            m.put("message", s.name + ": prvi deploy");
            m.put("expectedHead", head());
            // garage bez konfiguracije ne odgovara (HTTPS provjera posla pada); konfiguracija i restart su odmah ispod
            awaitJob(post("/api/services", m).path("jobId").asText(), !s.name.equals("garage"));
            System.out.println("  " + s.name + " na " + s.node);
            if (s.name.equals("garage")) {
                // konfiguracija Garagea (bind mount pod _data; prije stvaranja servisa _data mora biti prazan, a Docker
                // za nepostojeću datoteku napravi direktorij); tajna RPC-a je u .env (GARAGE_RPC_SECRET)
                docker("exec", container("node-2"), "sh", "-c", "f=/services/garage/_data/garage.toml; rm -rf $f"
                        + " && cat > $f <<'EOF'\n" + GARAGE_TOML + "EOF\n"
                        + "cd /services/garage && docker compose up -d --force-recreate >/dev/null 2>&1");
            }
        }

        say("pragovi diska (dind nodeovi vide disk hosta) i uloge s engleskim imenima");
        JsonNode mon = get("/api/monitoring");
        Map<String, Map<String, Integer>> overrides = new LinkedHashMap<>();
        for (String n : List.of("edge", "node-1", "node-2")) overrides.put(n, Map.of("disk", 98, "diskCritical", 99));
        Map<String, Object> monReq = new LinkedHashMap<>();
        monReq.put("config", mon.get("config"));
        monReq.put("smtpPassword", null);
        monReq.put("webhookUrl", null);
        monReq.put("webhookSecret", null);
        monReq.put("expectedHead", mon.get("head").asText());
        monReq.put("overrides", overrides);
        put("/api/monitoring", monReq);
        JsonNode rbac = get("/api/rbac");
        Map<String, String> english = Map.of("operator", "Operator", "owner", "Service owner", "dev", "Developer",
                "viewer", "Viewer");
        List<Map<String, Object>> roles = new ArrayList<>();
        for (JsonNode r : rbac.get("roles")) {
            if (r.get("locked").asBoolean()) continue;
            List<String> perms = new ArrayList<>();
            r.get("perms").forEach(x -> perms.add(x.asText()));
            String id = r.get("id").asText();
            roles.add(Map.of("id", id, "name", english.getOrDefault(id, r.get("name").asText()), "perms", perms));
        }
        List<String> all = new ArrayList<>();
        rbac.get("perms").forEach(x -> all.add(x.get("id").asText()));
        roles.add(Map.of("id", "cluster-admin", "name", "Cluster admin", "perms", all));
        put("/api/rbac/roles", Map.of("roles", roles, "expectedHead", rbac.get("head").asText()));

        say("korisnici i uloge");
        Path creds = data.getParent().resolve("seed/credentials.txt");
        Files.createDirectories(creds.getParent());
        List<String> lines = new ArrayList<>();
        String demoPassword = password();
        Map<String, List<Map<String, String>>> users = new LinkedHashMap<>();
        users.put("demo", List.of(Map.of("role", "admin", "scope", "cluster")));
        users.put("ana", List.of(Map.of("role", "cluster-admin", "scope", "cluster")));
        users.put("marko", List.of(Map.of("role", "dev", "scope", "service:web"),
                Map.of("role", "dev", "scope", "service:api")));
        users.put("ops-bot", List.of(Map.of("role", "viewer", "scope", "cluster")));
        Map<String, String> names = Map.of("demo", "Demo", "ana", "Ana Kovač", "marko", "Marko Horvat",
                "ops-bot", "Ops bot (read-only)");
        for (var u : users.entrySet()) {
            String pw = u.getKey().equals("demo") ? demoPassword : password();
            if (!get("/api/users").findValuesAsText("username").contains(u.getKey())) {
                post("/api/users", Map.of("username", u.getKey(), "displayName", names.get(u.getKey()),
                        "password", pw));
            } else {
                put("/api/users/" + u.getKey(), Map.of("password", pw));
            }
            put("/api/users/" + u.getKey() + "/assignments", u.getValue());
            lines.add(u.getKey() + " " + pw);
        }
        Files.deleteIfExists(creds);
        Files.createFile(creds, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(creds, String.join("\n", lines) + "\n");

        say("zaustavljen servis (docs) i drift (api)");
        post("/api/services/docs/actions/stop", null);
        docker("exec", container("node-1"), "sh", "-c", "grep -q 'manual edit' /services/api/compose.yml"
                + " || printf '# manual edit on the server (Marko, hotfix)\\n' >> /services/api/compose.yml");

        if (swarm) {
            say("mreža: Swarm");
            Map<String, Object> req = new LinkedHashMap<>();
            JsonNode pre = get("/api/cluster/network/preflight?to=swarm");
            req.put("to", "swarm");
            req.put("expectedHead", head());
            req.put("acceptRisks", pre.path("warnings").findValuesAsText("code"));
            awaitJob(post("/api/cluster/network", req).path("jobId").asText());
        }
        // sve je u remoteu prije zaustavljanja kontrolera (seeder)
        awaitHead(git);
    }

    // ---------------------------------------------------------------- Northwind

    record Svc(String name, String node, String domain, Map<String, Object> expose, String compose,
            List<Map<String, Object>> env) {}

    static List<Svc> services() {
        String net = """
                networks:
                  internal: {}
                  edge:
                    external: true
                """;
        List<Svc> out = new ArrayList<>();
        out.add(new Svc("web", "node-1", "www." + D, Map.of("container", "web", "port", 80), """
                services:
                  web:
                    image: nginx:1.27.3-alpine
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, edge]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.5", memory: 128M}
                """ + net, List.of()));
        out.add(new Svc("api", "node-1", "api." + D, Map.of("container", "api", "port", 80), """
                services:
                  api:
                    image: traefik/whoami:v1.11.0
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, edge]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 256M}
                """ + net, List.of(env("WHOAMI_NAME", "northwind-api", false),
                env("DATABASE_URL", "postgres://northwind@postgres:5432/northwind", false))));
        out.add(new Svc("postgres", "node-1", null, null, """
                services:
                  db:
                    image: %s
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal]
                    volumes:
                      - ./_data/pg:/var/lib/postgresql/data
                    labels:
                      spaas.backup: postgres
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 512M}
                networks:
                  internal: {}
                """.formatted(DemoHistorySeeder.POSTGRES_IMAGE), List.of(env("POSTGRES_USER", "northwind", false),
                env("POSTGRES_DB", "northwind", false), env("POSTGRES_PASSWORD", password(), true))));
        out.add(new Svc("docs", "node-1", "docs." + D, Map.of("container", "web", "port", 80), """
                services:
                  web:
                    image: nginx:1.27.3-alpine
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, edge]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.25", memory: 64M}
                """ + net, List.of()));
        out.add(new Svc("garage", "node-2", "s3." + D, Map.of("container", "garage", "port", 3900), """
                services:
                  garage:
                    image: dxflrs/garage:v1.1.0
                    restart: unless-stopped
                    env_file: [.env]
                    command: ["/garage", "-c", "/etc/garage.toml", "server"]
                    networks: [internal, edge]
                    volumes:
                      - ./_data/meta:/var/lib/garage/meta
                      - ./_data/data:/var/lib/garage/data
                      - ./_data/garage.toml:/etc/garage.toml:ro
                    labels:
                      spaas.backup: files
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 512M}
                """ + net, List.of(env("GARAGE_RPC_SECRET", hex(32), true))));
        out.add(new Svc("mail", "node-2", "mail." + D, Map.of("container", "mailpit", "port", 8025), """
                services:
                  mailpit:
                    image: axllent/mailpit:v1.33.1
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, edge]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.25", memory: 128M}
                """ + net, List.of()));
        return out;
    }

    static final String GARAGE_TOML = """
            metadata_dir = "/var/lib/garage/meta"
            data_dir = "/var/lib/garage/data"
            db_engine = "sqlite"
            replication_factor = 1
            rpc_bind_addr = "[::]:3901"

            [s3_api]
            s3_region = "garage"
            api_bind_addr = "[::]:3900"
            root_domain = ".s3.northwind.example"
            """;

    private static Map<String, Object> env(String key, String value, boolean secret) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("value", value);
        m.put("secret", secret);
        return m;
    }

    private static String password() {
        return hex(12);
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.HexFormat.of().formatHex(b);
    }

    // ---------------------------------------------------------------- WireGuard (kao NetworkAgentE2EIT)

    private static WireguardService wireguard(JGitStore git, Path keys) {
        var ssh = new SshNodeExecutors(git, keys.toString());
        NodeExecutors executors = new NodeExecutors() {
            @Override
            public NodeExecutor forNode(String name) {
                if (!"edge".equals(name)) return ssh.forNode(name);
                // u gitu je host.docker.internal (adresa edgea iz kontrolera); odavde je to IP edgea na mreži demoa
                NodeConfig e = ClusterState.load(git).nodes().get("edge");
                return ssh.forConfig(new NodeConfig("edge", EDGE_IP, e.sshPort(), e.sshUser(), e.hostKey(), e.wgIp(),
                        null, null, e.mode(), e.basePath()));
            }

            @Override
            public NodeExecutor forConfig(NodeConfig c) {
                return ssh.forConfig(c);
            }
        };
        return new WireguardService(git, executors, new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    // ---------------------------------------------------------------- API

    private void login(String user, String password) throws Exception {
        await("kontroler odgovara", Duration.ofMinutes(3), () -> {
            try {
                return call("GET", "/api/public", null).statusCode() == 200;
            } catch (Exception e) {
                return false;
            }
        });
        HttpResponse<String> r = call("POST", "/api/auth/login", Map.of("username", user, "password", password));
        if (r.statusCode() != 204) throw new IllegalStateException("prijava " + user + ": " + r.statusCode() + " "
                + r.body());
        Matcher m = Pattern.compile("spaas_session=([^;]+)").matcher(r.headers().firstValue("set-cookie")
                .orElse(""));
        if (!m.find()) throw new IllegalStateException("nema kolačića sesije");
        session = m.group(1);
    }

    private HttpResponse<String> call(String method, String path, Object body) throws IOException,
            InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofMinutes(2));
        if (session != null) b.header("Cookie", "spaas_session=" + session);
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode ok(String method, String path, Object body) throws Exception {
        HttpResponse<String> r = call(method, path, body);
        if (r.statusCode() / 100 != 2) {
            throw new IllegalStateException(method + " " + path + ": " + r.statusCode() + " " + r.body());
        }
        return r.body().isBlank() ? JSON.nullNode() : JSON.readTree(r.body());
    }

    private JsonNode get(String path) throws Exception {
        return ok("GET", path, null);
    }

    private JsonNode post(String path, Object body) throws Exception {
        return ok("POST", path, body);
    }

    private JsonNode put(String path, Object body) throws Exception {
        return ok("PUT", path, body);
    }

    private boolean exists(String path) throws Exception {
        return call("GET", path, null).statusCode() == 200;
    }

    private String head() throws Exception {
        return get("/api/head").path("head").asText();
    }

    private void awaitJob(String id) throws Exception {
        awaitJob(id, true);
    }

    private void awaitJob(String id, boolean mustSucceed) throws Exception {
        long deadline = System.nanoTime() + T.toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode j = get("/api/jobs/" + id);
            String st = j.path("status").asText();
            if (!"running".equals(st)) {
                if (mustSucceed && !"ok".equals(st)) throw new IllegalStateException("posao " + id + ": " + j.toPrettyString());
                return;
            }
            Thread.sleep(1000);
        }
        throw new IllegalStateException("posao " + id + " nije završio");
    }

    /** Kontroler je vidio commitove ovog alata (WireguardService ide mimo kontrolera). */
    private void awaitHead(JGitStore git) throws Exception {
        git.fetchAndFastForward();
        String h = git.head();
        await("kontroler vidi " + h, Duration.ofMinutes(2), () -> {
            try {
                return h.equals(head());
            } catch (Exception e) {
                return false;
            }
        });
    }

    private static void await(String what, Duration timeout, Supplier<Boolean> done) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(done.get())) return;
            Thread.sleep(2000);
        }
        throw new IllegalStateException(what + ": nije dočekano u " + timeout.toSeconds() + " s");
    }

    // ---------------------------------------------------------------- docker

    static String container(String node) {
        return "spaas-demo-" + node + "-1";
    }

    private static void docker(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("docker"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + ": " + out);
    }

    private static void say(String s) {
        System.out.println("== " + s);
    }
}
