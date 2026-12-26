package net.slavus.spaas.nativeimage;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.node.SshKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Smoke test gotovog native imagea kontrolera ({@code -Dspaas.it.controller-image=spaas/controller:<tag>}; bez toga
 * se preskače). U testnoj mreži s fiksnim adresama: dind edge (sshd, docker, bare repo {@code /srv/spaas.git} preko
 * {@code ssh://}), openldap s LDAPS-om i vlastitim CA-om, mailpit (plain i STARTTLS sa samopotpisanim certifikatom) i
 * echo za webhook. {@code init} ide istim imageom ({@code docker run … init}), a kontroler radi s {@code -Xmx256m} i
 * limitom 1 GB, kao u {@code deploy/gateway/spaas/compose.yml}. Testovi idu redom i dijele stanje.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NativeImageSmokeIT {

    static final String IMAGE_PROPERTY = "spaas.it.controller-image";
    static final String OPENLDAP = "vegardit/openldap:2.6.10";
    static final String MAILPIT = "axllent/mailpit:v1.33.1";
    static final String ECHO = "mendhak/http-https-echo:43";
    static final String WHOAMI = "traefik/whoami:v1.11.0";
    static final String SUBNET = "10.213.97.0/24";
    static final String EDGE_IP = "10.213.97.10";
    static final String CONTROLLER_IP = "10.213.97.5";
    static final String LDAP_IP = "10.213.97.200";
    static final String MAILPIT_IP = "10.213.97.201";
    static final String ECHO_IP = "10.213.97.202";
    static final String MAILPIT_TLS_IP = "10.213.97.203";
    static final String REGISTRY_IP = "10.213.97.204";
    static final String REST_IP = "10.213.97.205";
    static final String MAILPIT_CA_IP = "10.213.97.206";
    static final String SETUP_CONTROLLER_IP = "10.213.97.6";
    static final String REGISTRY = "registry:2.8.3";
    static final String REST_SERVER = "restic/rest-server:0.13.0";
    /** Prefiks imageova spaasa u testnom registryju (nadogradnja spaasa čita tagove kontrolera odavde). */
    static final String PREFIX = REGISTRY_IP + ":5000/spaas";
    /** Tag novije verzije kontrolera u testnom registryju. */
    static final String NEWER_TAG = "0.9.1";
    /** Verzija kojom kontroler radi ({@code SPAAS_VERSION}). */
    static final String RELEASE = "0.9.0";
    static final String TRUSTSTORE = "/work/it-truststore.p12";
    static final String TRUSTSTORE_PASSWORD = "native-it-trust";
    static final String LDAP_USER = "lana";
    static final String LDAP_USER_PASSWORD = "Lana-ldap-lozinka-2026";
    static final String SETUP_TOKEN = "native-setup-token-5f3c9a1e";
    static final String BASE_DN = "dc=spaas,dc=test";
    static final String LDAP_ADMIN_DN = "uid=admin," + BASE_DN;
    static final String LDAP_ADMIN_PASSWORD = "ldap-admin-tajna-native-31c9";
    static final String ADMIN_PASSWORD = "Admin-Lozinka-native-2026";
    static final String BREAKGLASS_PASSWORD = "Breakglass-native-tajna-8d21";
    static final String VIEWER_PASSWORD = "Viewer-Lozinka-native-2026";
    static final String WEBHOOK_SECRET = "native-webhook-tajna-91ab";
    static final String REPO = "ssh://root@" + EDGE_IP + "/srv/spaas.git";
    static final String BASE = net.slavus.spaas.repo.ClusterConfig.DEFAULT_BASE_PATH;
    static final String SVC = "web";
    static final long MIB = 1024L * 1024;
    /**
     * GET putanje dodane nakon izgradnje imagea koji se testira (smoke-gets.txt prati izvor): na starijem imageu daju
     * 404. Nakon sljedećeg native builda (kraj plana 9) popis se prazni.
     */
    static final java.util.Set<String> ADDED_AFTER_IMAGE = java.util.Set.of();
    /**
     * 500 koji dolazi od testnog noda, ne od native imagea: putanja → tekst koji greška mora sadržavati. Testni dind
     * node nema fail2ban, a {@code GET /api/nodes/{n}/fail2ban} grešku naredbe na nodeu javlja kao 500 s JSON-om.
     */
    static final Map<String, String> ENV_500 = Map.of("/api/nodes/gateway/fail2ban", "fail2ban-client: not found");
    /** GET putanje koje namjerno ne vraćaju JSON ({@code ProfileResource}: YAML profila). */
    static final List<String> NON_JSON = List.of("/api/profiles/");

    static Network network;
    static Path tmp;
    static final List<GenericContainer<?>> containers = new ArrayList<>();
    static final List<String> volumes = new ArrayList<>();
    static GenericContainer<?> edge;
    static GenericContainer<?> ldap;
    static GenericContainer<?> echo;
    static GenericContainer<?> mailpit;
    static GenericContainer<?> controller;
    static GenericContainer<?> registry;
    static String image;
    static String keysVolume;
    static String stateVolume;
    static String initFirst;
    static String initSecond;
    static int initCode;
    static long readyMillis;
    static String serviceJobId;
    static String caPem;
    static GenericContainer<?> mailpitCaContainer;
    static final Map<String, String> sessions = new LinkedHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        image = System.getProperty(IMAGE_PROPERTY);
        Assumptions.assumeTrue(image != null && !image.isBlank(),
                "NativeImageSmokeIT traži -D" + IMAGE_PROPERTY + "=<image>");
        tmp = Files.createTempDirectory("spaas-native-it");
        Path tls = tmp.resolve("tls");
        Files.createDirectories(tls);
        certificates(tls);
        caPem = Files.readString(tls.resolve("ca.crt"));

        network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withIpam(
                new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                        new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(SUBNET))))
                .build();
        // ključ samo za pokretanje noda (entrypoint ga traži); ključ kontrolera stvara init i dodaje se poslije
        String bootKey = SshKeys.publicOpenSsh(SshKeys.generateEd25519());
        edge = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node")))
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(EDGE_IP))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", bootKey)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        ldap = new GenericContainer<>(OPENLDAP)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(LDAP_IP))
                .withEnv("LDAP_INIT_ORG_DN", BASE_DN)
                .withEnv("LDAP_INIT_ORG_NAME", "spaas native")
                .withEnv("LDAP_INIT_ROOT_USER_DN", LDAP_ADMIN_DN)
                .withEnv("LDAP_INIT_ROOT_USER_PW", LDAP_ADMIN_PASSWORD)
                .withEnv("LDAP_INIT_ALLOW_ANONYMOUS_ROOT_DSE", "false")
                .withEnv("LDAP_TLS_ENABLED", "true")
                .withEnv("LDAP_LDAPS_ENABLED", "true")
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("ca.crt"), 0644), "/run/secrets/ldap/ca.crt")
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("ldap.crt"), 0644),
                        "/run/secrets/ldap/server.crt")
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("ldap.key"), 0600),
                        "/run/secrets/ldap/server.key")
                .waitingFor(Wait.forSuccessfulCommand("printf %s \"$LDAP_INIT_ROOT_USER_PW\" | LDAPTLS_REQCERT=never"
                        + " ldapwhoami -x -H ldaps://127.0.0.1:636 -D \"$LDAP_INIT_ROOT_USER_DN\" -y /dev/stdin")
                        .withStartupTimeout(Duration.ofMinutes(2)));
        mailpit = new GenericContainer<>(MAILPIT)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(MAILPIT_IP))
                .withExposedPorts(8025)
                .waitingFor(Wait.forLogMessage(".*accessible via.*", 1).withStartupTimeout(Duration.ofMinutes(1)));
        // STARTTLS obavezan, certifikat samopotpisan (nije u sistemskim CA-ovima kontrolera)
        GenericContainer<?> mailpitTls = new GenericContainer<>(MAILPIT)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(MAILPIT_TLS_IP))
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("smtp.crt"), 0644), "/tls/smtp.crt")
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("smtp.key"), 0644), "/tls/smtp.key")
                .withEnv("MP_SMTP_TLS_CERT", "/tls/smtp.crt")
                .withEnv("MP_SMTP_TLS_KEY", "/tls/smtp.key")
                .withEnv("MP_SMTP_REQUIRE_STARTTLS", "true")
                .waitingFor(Wait.forLogMessage(".*accessible via.*", 1).withStartupTimeout(Duration.ofMinutes(1)));
        // STARTTLS obavezan, certifikat potpisuje testni CA koji je u trust storeu kontrolera
        GenericContainer<?> mailpitCa = new GenericContainer<>(MAILPIT)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(MAILPIT_CA_IP))
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("smtpca.crt"), 0644), "/tls/smtp.crt")
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("smtpca.key"), 0644), "/tls/smtp.key")
                .withEnv("MP_SMTP_TLS_CERT", "/tls/smtp.crt")
                .withEnv("MP_SMTP_TLS_KEY", "/tls/smtp.key")
                .withEnv("MP_SMTP_REQUIRE_STARTTLS", "true")
                .withExposedPorts(8025)
                .waitingFor(Wait.forLogMessage(".*accessible via.*", 1).withStartupTimeout(Duration.ofMinutes(1)));
        registry = new GenericContainer<>(REGISTRY)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(REGISTRY_IP))
                .withExposedPorts(5000)
                .waitingFor(Wait.forHttp("/v2/").forPort(5000).withStartupTimeout(Duration.ofMinutes(1)));
        GenericContainer<?> rest = new GenericContainer<>(REST_SERVER)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(REST_IP))
                .withEnv("DISABLE_AUTHENTICATION", "1")
                .withExposedPorts(8000)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));
        echo = new GenericContainer<>(ECHO)
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(ECHO_IP))
                .withEnv("LOG_WITHOUT_NEWLINE", "true")
                .waitingFor(Wait.forLogMessage(".*Listening on ports.*", 1).withStartupTimeout(Duration.ofMinutes(1)));
        containers.addAll(List.of(edge, ldap, mailpit, mailpitTls, mailpitCa, registry, rest, echo));
        Startables.deepStart(edge, ldap, mailpit, mailpitTls, mailpitCa, registry, rest, echo).join();
        mailpitCaContainer = mailpitCa;
        loadImages();
        pushNewerController();
        onEdge("git init -q --bare -b main /srv/spaas.git");

        String id = UUID.randomUUID().toString().substring(0, 8);
        keysVolume = "spaas-native-it-keys-" + id;
        stateVolume = "spaas-native-it-state-" + id;
        volumes.addAll(List.of(keysVolume, stateVolume));

        // 1. init bez ključa na nodeu: stvara ključeve, prihvaća host ključ gita, ne može klonirati i ispisuje ključ
        initFirst = runInit();
        assertEquals(3, initCode, initFirst);
        String pub = initFirst.lines().map(String::strip).filter(l -> l.startsWith("ssh-ed25519 ")).findFirst()
                .orElseThrow(() -> new AssertionError("init nije ispisao javni ključ:\n" + initFirst));
        onEdge("printf '%s\\n' '" + pub + "' >> /root/.ssh/authorized_keys");
        // 2. ponovni init s istim ključem: clone, commit i push preko MINA SSHD-a
        initSecond = runInit();
        startCaddy();

        controller = new GenericContainer<>(DockerImageName.parse(image))
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> {
                    c.withIpv4Address(CONTROLLER_IP);
                    c.getHostConfig().withMemory(1024 * MIB).withMemorySwap(1024 * MIB)
                            .withBinds(com.github.dockerjava.api.model.Bind.parse(keysVolume + ":/data/keys"),
                                    com.github.dockerjava.api.model.Bind.parse(stateVolume + ":/data/state"));
                })
                .withEnv("SPAAS_REPO_URL", REPO)
                .withEnv("SPAAS_ADMIN_PASSWORD", ADMIN_PASSWORD)
                .withEnv("SPAAS_BREAKGLASS_PASSWORD", BREAKGLASS_PASSWORD)
                .withEnv("SPAAS_IMAGES_PREFIX", PREFIX)
                // verzija izdanja (tag imagea 0.9.0-nativeN ima sufiks, pa izdanje 0.9.1 ne bi bilo ista obitelj tagova)
                .withEnv("SPAAS_VERSION", RELEASE)
                .withEnv("SPAAS_CONTROLLER_IMAGE", PREFIX + "/spaas-controller:" + RELEASE)
                // testni CA u trust storeu (SMTP STARTTLS prema poslužitelju s certifikatom koji CA potpisuje)
                .withCopyToContainer(MountableFile.forHostPath(tls.resolve("trust.p12"), 0644), TRUSTSTORE)
                .withCommand("-Djavax.net.ssl.trustStore=" + TRUSTSTORE,
                        "-Djavax.net.ssl.trustStorePassword=" + TRUSTSTORE_PASSWORD,
                        "-Djavax.net.ssl.trustStoreType=PKCS12")
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/q/health/ready").forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(2)));
        containers.add(controller);
        long t0 = System.nanoTime();
        controller.start();
        readyMillis = (System.nanoTime() - t0) / 1_000_000;
    }

    @AfterAll
    static void stop() throws Exception {
        if (controller != null) {
            System.out.println("== log kontrolera\n" + controller.getLogs());
        }
        for (GenericContainer<?> c : containers.reversed()) {
            try {
                c.stop();
            } catch (RuntimeException e) {
                // ryuk čisti ostatke
            }
        }
        if (network != null) network.close();
        for (String v : volumes) host(60, "docker", "volume", "rm", "-f", v);
        if (tmp != null) {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /**
     * Spremnost u 10 s (upozorenje), najviše 20 s (od pokretanja kontejnera, uz Flyway i klon repoa), a nakon 60 s mirovanja memorija kontejnera
     * (RSS kontrolera) najviše 200 MiB; cilj iz spec §18 je 150 MiB.
     */
    @Test
    @Order(1)
    void startsAndStaysSmall() throws Exception {
        System.out.println("== spreman nakon " + readyMillis + " ms");
        // cilj je 10 s; na zauzetom stroju (paralelni buildovi) dopušteno je do 20 s uz upozorenje u logu
        if (readyMillis > 10_000) System.out.println("== UPOZORENJE: spreman tek nakon " + readyMillis + " ms");
        assertTrue(readyMillis <= 20_000, "spreman tek nakon " + readyMillis + " ms");
        JsonPath ready = JsonPath.from(api().get("/q/health/ready").asString());
        assertEquals("UP", ready.getString("status"), ready.prettify());
        Thread.sleep(60_000);
        Out stats = check(host(60, "docker", "stats", "--no-stream", "--format", "{{.MemUsage}}",
                controller.getContainerId()), "docker stats");
        String usage = stats.out().strip();
        System.out.println("== memorija nakon 60 s mirovanja: " + usage);
        long bytes = parseSize(usage.split("/")[0].strip());
        assertTrue(bytes <= 200 * MIB, "memorija " + usage);
        String log = controller.getLogs();
        // datasource metricsdb i Qute bez predložaka (Task 1, fix round 1): bez upozorenja u native imageu
        assertFalse(log.contains("Unrecognized configuration key"), log);
        assertFalse(log.contains("Unable to detect the content type"), log);
        assertTrue(log.contains("Slušatelj agenata na 0.0.0.0:7080"), log);
        JsonPath pub = JsonPath.from(api().get("/api/public").asString());
        assertFalse(pub.getBoolean("setupRequired"), pub.prettify());
        assertFalse(String.valueOf(pub.getString("bootId")).isBlank(), pub.prettify());
        assertEquals("hr", pub.getString("defaultLanguage"), pub.prettify());
    }

    /**
     * {@code init} istim imageom: age X25519 ključ, ed25519 SSH ključ, strogi {@code known_hosts}, JGit preko MINA-e
     * na {@code ssh://}; kontroler zatim klonira repo i {@code /api/status} ima {@code head}.
     */
    @Test
    @Order(2)
    void initOverSshAndGit() throws Exception {
        // potvrđeni ključ gita (--repo-host-key) ide u known_hosts bez probe; prvi init staje samo na deploy ključu
        assertTrue(initFirst.contains("deploy key"), initFirst);
        assertEquals(0, initCode, initSecond);
        String log = onEdge("git --git-dir=/srv/spaas.git log --format=%s main");
        assertTrue(log.contains("spaas: init klastera"), log);
        String files = onEdge("git --git-dir=/srv/spaas.git ls-tree -r --name-only main");
        assertTrue(files.contains("cluster.yml") && files.contains("cluster/recipients.txt"), files);
        assertTrue(onEdge("git --git-dir=/srv/spaas.git show main:cluster/recipients.txt").contains("age1"));
        login("admin", ADMIN_PASSWORD);
        JsonPath status = ok(as("admin").get("/api/status"));
        String head = onEdge("git --git-dir=/srv/spaas.git rev-parse main").strip();
        assertEquals(head, status.getString("head"), status.prettify());
    }

    /** Lokalni admin i breakglass (argon2id kroz BouncyCastle) s upisom TOTP-a (AES zapečaćena tajna). */
    @Test
    @Order(3)
    void loginArgon2() {
        if (!sessions.containsKey("admin")) login("admin", ADMIN_PASSWORD);
        login("breakglass", BREAKGLASS_PASSWORD);
        assertEquals("admin", ok(as("admin").get("/api/auth/me")).getString("username"));
        JsonPath users = ok(as("breakglass").get("/api/users"));
        assertTrue(users.getList("username").contains("breakglass"), users.prettify());
        Response wrong = given().baseUri(baseUri()).contentType(ContentType.JSON)
                .body(Map.of("username", "admin", "password", "kriva-lozinka-123")).post("/api/auth/login");
        assertEquals(401, wrong.statusCode(), wrong.asString());
    }

    /**
     * {@code EndpointPolicies} bez refleksije: bez prijave 401, korisnik bez {@code cluster.settings} 403 s
     * {@code code}, admin 200. Dodjele u {@code /api/users} imaju opseg kao tekst ({@code @JsonValue} na
     * {@code Scope}).
     */
    @Test
    @Order(4)
    void endpointPoliciesEnforced() {
        assertEquals(401, given().baseUri(baseUri()).get("/api/monitoring").statusCode());
        assertEquals(201, as("admin").body(Map.of("username", "vida", "displayName", "Vida", "password",
                VIEWER_PASSWORD)).post("/api/users").statusCode());
        Response assign = as("admin").body(List.of(Map.of("role", "viewer", "scope", "cluster")))
                .put("/api/users/vida/assignments");
        assertEquals(200, assign.statusCode(), assign.asString());
        login("vida", VIEWER_PASSWORD);
        Response denied = as("vida").get("/api/monitoring");
        assertEquals(403, denied.statusCode(), denied.asString());
        assertNotNull(denied.jsonPath().getString("code"), denied.asString());
        ok(as("admin").get("/api/monitoring"));
        JsonPath rbac = ok(as("admin").get("/api/rbac"));
        assertTrue(rbac.getList("roles.id").contains("viewer"), rbac.prettify());
        // opseg dodjele je tekst ("cluster"), ne objekt recorda
        JsonPath users = ok(as("admin").get("/api/users"));
        Object scope = users.get("find { it.username == 'vida' }.grants[0].scope");
        assertEquals("cluster", scope, users.prettify());
    }

    /**
     * Nakon što servis {@value #SVC} postoji (posao, povijest, metrike, kontejneri): svaka GET putanja iz
     * {@code smoke-gets.txt} i svaka GET putanja s parametrima (vrijednosti iz {@link #fill}) daje 2xx ili 4xx s JSON
     * tijelom, nikad 5xx (refleksija koja nedostaje). Tok logova (SSE) ima vlastiti test.
     */
    @Test
    @Order(10)
    void allGetsReturnJson() throws Exception {
        List<String> plain = NativeSmokeGetsTest.listed();
        assertTrue(plain.size() >= 30, String.valueOf(plain));
        assertNotNull(serviceJobId, "sseLogs mora stvoriti servis prije ovog testa");
        List<String> paths = new ArrayList<>(plain);
        for (String template : NativeSmokeGetsTest.allGets()) {
            if (template.contains("{") && !template.endsWith("/logs/stream")) paths.add(fill(template));
        }
        List<String> problems = new ArrayList<>();
        for (String p : paths) {
            Response r = as("admin").get(p);
            int s = r.statusCode();
            String type = String.valueOf(r.contentType());
            String body = r.asString();
            System.out.println("== GET " + p + " → " + s + " " + type + " " + body.length() + " B");
            if (s == 404 && ADDED_AFTER_IMAGE.contains(p)) {
                System.out.println("== " + p + " je novija od imagea " + image + " (ADDED_AFTER_IMAGE)");
            } else if (s >= 500 && !(ENV_500.containsKey(p) && body.contains(ENV_500.get(p)))) {
                problems.add(p + " → " + s + ": " + abbreviate(body));
            } else if (NON_JSON.stream().anyMatch(p::startsWith)) {
                if (s == 200 && body.isEmpty()) problems.add(p + " → prazan odgovor");
            } else if (s != 204 && !body.isEmpty() && !type.contains("json")) {
                problems.add(p + " → " + s + " " + type + ": " + abbreviate(body));
            } else if (s != 204 && !body.isEmpty()) {
                try {
                    JsonPath.from(body).get();
                } catch (RuntimeException e) {
                    problems.add(p + " → neispravan JSON: " + abbreviate(body));
                }
            }
        }
        assertEquals(List.of(), problems);
    }

    /**
     * Vrijednosti parametara putanje: servis {@value #SVC}, node {@code edge}, korisnik {@code admin}, posao stvaranja
     * servisa, HEAD commit, prvi profil i predložak; ostalo ime koje ne postoji ({@code nema}, očekivano 404).
     */
    static String fill(String template) {
        String head = ok(as("admin").get("/api/head")).getString("head");
        String out = template;
        if (out.startsWith("/api/services/") || out.startsWith("/api/metrics/services/")
                || out.startsWith("/api/drift/")) {
            out = out.replace("{name}", SVC).replace("{service}", SVC);
        } else if (out.startsWith("/api/nodes/") || out.startsWith("/api/metrics/nodes/")
                || out.startsWith("/api/attention/nodes/") || out.startsWith("/api/adopt/")) {
            out = out.replace("{name}", "gateway").replace("{node}", "gateway");
        } else if (out.startsWith("/api/jobs/")) {
            out = out.replace("{id}", serviceJobId);
        } else if (out.startsWith("/api/history/")) {
            out = out.replace("{id}", head);
        } else if (out.startsWith("/api/profiles/")) {
            out = out.replace("{name}", first("/api/profiles", "name"));
        } else if (out.startsWith("/api/templates/") && !out.contains("/catalogs/")) {
            out = out.replace("{id}", first("/api/templates", "id"));
        }
        return out.replace("{username}", "admin").replaceAll("\\{[^}]+}", "nema");
    }

    private static String first(String path, String field) {
        List<String> values = ok(as("admin").get(path)).getList(field);
        return values == null || values.isEmpty() ? "nema" : values.get(0);
    }

    /** UnboundID preko LDAPS-a s PEM-om CA-a (JSSE, PKCS12, CertificateFactory); bez CA-a kontrolirana greška. */
    @Test
    @Order(6)
    void ldapsWithCustomCa() {
        List<String> lines = ok(as("admin").body(ldapTest(caPem)).post("/api/ldap/test")).getList("lines");
        assertFalse(lines.isEmpty());
        assertTrue(lines.get(0).startsWith("ok") && lines.get(0).contains("ldaps"), String.valueOf(lines));
        Response noCa = as("admin").body(ldapTest(null)).post("/api/ldap/test");
        assertEquals(200, noCa.statusCode(), noCa.asString());
        List<String> bad = noCa.jsonPath().getList("lines");
        assertTrue(bad.get(0).startsWith("greška"), String.valueOf(bad));
    }

    /**
     * Probna obavijest: e-pošta u mailpit (bez TLS-a), webhook u echo s {@code X-Spaas-Timestamp} i potpisom. STARTTLS
     * sa samopotpisanim certifikatom daje kontroliranu grešku (vlastiti trust manager, sistemski CA-ovi), ne 500.
     */
    @Test
    @Order(7)
    void smtpAndWebhook() throws Exception {
        String head = ok(as("admin").get("/api/monitoring")).getString("head");
        ok(as("admin").body(monitoring(MAILPIT_IP, 1025, "none", "http://" + ECHO_IP + ":8080/hook", WEBHOOK_SECRET,
                head)).put("/api/monitoring"));
        JsonPath mail = ok(as("admin").body(Map.of("channel", "email")).post("/api/monitoring/test"));
        assertTrue(mail.getBoolean("ok"), mail.prettify());
        JsonPath hook = ok(as("admin").body(Map.of("channel", "webhook")).post("/api/monitoring/test"));
        assertTrue(hook.getBoolean("ok"), hook.prettify());

        String messages = given().baseUri("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025))
                .get("/api/v1/messages").asString();
        assertTrue(JsonPath.from(messages).getInt("total") >= 1, messages);

        JsonPath h = lastHook();
        Map<String, Object> headers = h.getMap("headers");
        String ts = String.valueOf(headers.get("x-spaas-timestamp"));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = "sha256=" + HexFormat.of().formatHex(mac.doFinal((ts + "." + h.getString("body"))
                .getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, headers.get("x-spaas-signature"), h.prettify());

        head = ok(as("admin").get("/api/monitoring")).getString("head");
        ok(as("admin").body(monitoring(MAILPIT_TLS_IP, 1025, "starttls", null, null, head)).put("/api/monitoring"));
        Thread.sleep(11_000); // probna poruka najviše jednom u 10 s po kanalu
        Response tls = as("admin").body(Map.of("channel", "email")).post("/api/monitoring/test");
        assertEquals(200, tls.statusCode(), tls.asString());
        assertFalse(tls.jsonPath().getBoolean("ok"), tls.asString());
        System.out.println("== STARTTLS sa samopotpisanim certifikatom: " + tls.asString());
        assertNotNull(tls.jsonPath().getString("error"), tls.asString());
    }

    /** Tok logova servisa na edgeu ({@code text/event-stream}, {@code Multi}) daje bar jedan događaj u 20 s. */
    @Test
    @Order(9)
    void sseLogs() throws Exception {
        JsonPath created = ok(as("admin").body(service()).post("/api/services"));
        assertTrue(created.getBoolean("applied"), created.prettify());
        serviceJobId = created.getString("jobId");
        awaitJob(serviceJobId);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUri() + "/api/services/" + SVC
                        + "/logs/stream?tail=20"))
                .header("Cookie", "spaas_session=" + sessions.get("admin"))
                .header("Accept", "text/event-stream").GET().build();
        HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, r.statusCode());
        assertTrue(r.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"),
                String.valueOf(r.headers().map()));
        AtomicReference<String> event = new AtomicReference<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
                for (String l; (l = in.readLine()) != null; ) {
                    if (l.startsWith("data:") && l.contains("{")) {
                        event.set(l);
                        return;
                    }
                }
            } catch (IOException e) {
                // tok zatvoren
            }
        });
        reader.join(Duration.ofSeconds(20));
        r.body().close();
        assertNotNull(event.get(), "nijedan događaj u 20 s");
        System.out.println("== SSE: " + event.get());
        JsonPath.from(event.get().substring("data:".length()).strip()).get();
    }

    /** restic iz imagea ({@code Dockerfile.native}, faza restic). */
    @Test
    @Order(11)
    void resticInImage() throws Exception {
        var r = controller.execInContainer("/usr/local/bin/restic", "version");
        assertEquals(0, r.getExitCode(), r.getStderr());
        assertTrue(r.getStdout().contains("0.20.0"), r.getStdout());
    }

    /**
     * LDAP preko LDAPS-a s CA-om: korisnik i grupa u openldapu, spremanje postavki (lozinka bind-a šifrirana age-om u
     * gitu), pretraga korisnika, sinkronizacija kao posao i prijava LDAP korisnika (uloga iz grupe).
     */
    @Test
    @Order(5)
    void ldapLoginAndSync() throws Exception {
        String ldif = """
                dn: ou=people,%1$s
                objectClass: organizationalUnit
                ou: people

                dn: ou=groups,%1$s
                objectClass: organizationalUnit
                ou: groups

                dn: uid=%2$s,ou=people,%1$s
                objectClass: inetOrgPerson
                uid: %2$s
                cn: Lana Ldap
                sn: Ldap
                displayName: Lana Ldap
                mail: lana@test.local
                userPassword: %3$s

                dn: cn=ops,ou=groups,%1$s
                objectClass: groupOfNames
                cn: ops
                member: uid=%2$s,ou=people,%1$s
                """.formatted(BASE_DN, LDAP_USER, LDAP_USER_PASSWORD);
        ldap.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(ldif), "/tmp/it.ldif");
        var add = ldap.execInContainer("sh", "-c", "printf %s \"$LDAP_INIT_ROOT_USER_PW\" | LDAPTLS_REQCERT=never"
                + " ldapadd -c -x -H ldaps://127.0.0.1:636 -D \"$LDAP_INIT_ROOT_USER_DN\" -y /dev/stdin -f /tmp/it.ldif");
        // -c: zapis koji image već ima (68, Already exists) se preskače
        assertTrue(add.getExitCode() == 0 || add.getExitCode() == 68, add.getStdout() + add.getStderr());
        var lana = ldap.execInContainer("sh", "-c", "printf %s \"$LDAP_INIT_ROOT_USER_PW\" | LDAPTLS_REQCERT=never"
                + " ldapsearch -x -H ldaps://127.0.0.1:636 -D \"$LDAP_INIT_ROOT_USER_DN\" -y /dev/stdin -b " + BASE_DN
                + " '(|(uid=" + LDAP_USER + ")(cn=ops))' dn");
        System.out.println("== LDAP zapisi: " + lana.getStdout());
        assertTrue(lana.getStdout().contains("uid=" + LDAP_USER) && lana.getStdout().contains("cn=ops"),
                lana.getStdout() + lana.getStderr());

        String head = ok(as("admin").get("/api/ldap")).getString("head");
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("enabled", true);
        settings.put("url", "ldaps://" + LDAP_IP + ":636");
        settings.put("startTls", false);
        settings.put("bindDn", LDAP_ADMIN_DN);
        settings.put("userBase", "ou=people," + BASE_DN);
        settings.put("groupBase", "ou=groups," + BASE_DN);
        settings.put("memberAttr", "member");
        settings.put("syncMinutes", 15);
        settings.put("caCertPem", caPem);
        settings.put("groups", List.of(Map.of("group", "cn=ops,ou=groups," + BASE_DN, "role", "viewer", "scope",
                "cluster")));
        Map<String, Object> save = new LinkedHashMap<>();
        save.put("settings", settings);
        save.put("bindPassword", LDAP_ADMIN_PASSWORD);
        save.put("expectedHead", head);
        Response saved = as("admin").body(save).put("/api/ldap");
        assertEquals(200, saved.statusCode(), saved.asString());

        Response found = as("admin").body(Map.of("username", LDAP_USER)).post("/api/ldap/test-user");
        assertEquals(200, found.statusCode(), found.asString());
        System.out.println("== LDAP test-user: " + found.asString());
        assertTrue(found.asString().contains("cn=ops"), found.asString());

        Response sync = as("admin").body(Map.of()).post("/api/ldap/sync");
        assertEquals(202, sync.statusCode(), sync.asString());
        awaitJob(sync.jsonPath().getString("jobId"));

        login(LDAP_USER, LDAP_USER_PASSWORD);
        assertEquals(LDAP_USER, ok(as(LDAP_USER).get("/api/auth/me")).getString("username"));
        ok(as(LDAP_USER).get("/api/services"));
        JsonPath ldapView = ok(as("admin").get("/api/ldap"));
        System.out.println("== LDAP: " + ldapView.prettify());
        assertTrue(ldapView.getBoolean("hasPassword"), ldapView.prettify());
        JsonPath users = ok(as("admin").get("/api/users"));
        assertTrue(users.getList("username").contains(LDAP_USER), users.prettify());
    }

    /**
     * SMTP sa STARTTLS-om prema poslužitelju čiji certifikat potpisuje CA iz trust storea kontrolera
     * ({@code -Djavax.net.ssl.trustStore} u native imageu): poruka stiže.
     */
    @Test
    @Order(8)
    void smtpStartTlsTrustedCa() throws Exception {
        Thread.sleep(11_000); // probna poruka najviše jednom u 10 s po kanalu (smtpAndWebhook)
        String head = ok(as("admin").get("/api/monitoring")).getString("head");
        ok(as("admin").body(monitoring(MAILPIT_CA_IP, 1025, "starttls", null, null, head)).put("/api/monitoring"));
        JsonPath r = ok(as("admin").body(Map.of("channel", "email")).post("/api/monitoring/test"));
        System.out.println("== STARTTLS s pouzdanim CA-om: " + r.prettify());
        assertTrue(r.getBoolean("ok"), r.prettify());
        String messages = given().baseUri("http://" + mailpitCaContainer.getHost() + ":"
                + mailpitCaContainer.getMappedPort(8025)).get("/api/v1/messages").asString();
        assertTrue(JsonPath.from(messages).getInt("total") >= 1, messages);
    }

    /** restic iz imagea prema pravom cilju (rest-server), kroz {@code /bin/sh} kao {@code ResticProcess}. */
    @Test
    @Order(12)
    void resticAgainstRestServer() throws Exception {
        String id = controller.getContainerId();
        String repo = "rest:http://" + REST_IP + ":8000/native-it";
        String sh = "echo 1000 > /proc/self/oom_score_adj 2>/dev/null; exec \"$0\" \"$@\"";
        for (String[] args : List.of(new String[] {"init"}, new String[] {"backup", "/etc/ssl/certs"},
                new String[] {"check"})) {
            List<String> cmd = new ArrayList<>(List.of("docker", "exec", "-e", "RESTIC_PASSWORD=native-it-restic",
                    "-e", "RESTIC_REPOSITORY=" + repo, "-e", "HOME=/tmp", "-e", "RESTIC_CACHE_DIR=/tmp/restic-cache",
                    id, "/bin/sh", "-c", sh, "/usr/local/bin/restic"));
            cmd.addAll(List.of(args));
            Out r = host(300, cmd.toArray(String[]::new));
            System.out.println("== restic " + String.join(" ", args) + " (izlaz " + r.code() + ")\n" + r.out());
            assertEquals(0, r.code(), r.out());
        }
        Out snaps = check(host(120, "docker", "exec", "-e", "RESTIC_PASSWORD=native-it-restic", "-e",
                "RESTIC_REPOSITORY=" + repo, "-e", "HOME=/tmp", "-e", "RESTIC_CACHE_DIR=/tmp/restic-cache", id,
                "/usr/local/bin/restic", "snapshots", "--json"), "restic snapshots");
        assertTrue(snaps.out().contains("/etc/ssl/certs"), snaps.out());
    }

    /** Kolektor metrika na edgeu ({@code spaas-metrics}) i uzorci kroz SSH čitanje u {@code metrics.db}. */
    @Test
    @Order(13)
    void collectorOnEdge() throws Exception {
        String ps = onEdge("docker ps --format '{{.Names}}'");
        assertTrue(ps.contains("spaas-metrics"), ps);
        // kolektor se uvodi u pozadini (CollectorRollout), a prvi uzorak čita SSH čitanje
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        JsonPath m = null;
        while (System.nanoTime() < deadline) {
            m = ok(as("admin").get("/api/metrics/nodes/gateway"));
            if (m.get("now.cpu") != null) break;
            Thread.sleep(5000);
        }
        System.out.println("== metrike edgea: " + abbreviate(m.prettify()));
        assertNotNull(m.get("now.cpu"), m.prettify());
        assertNotEquals("no-collector", m.getString("now.state"), m.prettify());
    }

    /** Provjera prije prebacivanja na Swarm (SSH na edge, ništa se ne mijenja) i stanje mreže. */
    @Test
    @Order(14)
    void networkSwitchPreflight() {
        JsonPath status = ok(as("admin").get("/api/cluster/network"));
        System.out.println("== mreža: " + status.prettify());
        JsonPath pre = ok(as("admin").get("/api/cluster/network/preflight?to=swarm"));
        System.out.println("== preflight swarm: " + pre.prettify());
        assertNotNull(pre.getList("blockers"), pre.prettify());
        assertNotNull(pre.getList("plan"), pre.prettify());
        Response bad = as("admin").body(Map.of("to", "swarm", "expectedHead", "0000000")).post("/api/cluster/network");
        assertTrue(bad.statusCode() == 409 || bad.statusCode() == 422, bad.asString());
        JsonPath.from(bad.asString()).get();
    }

    /**
     * Nadogradnja spaasa: tagovi kontrolera iz testnog registryja (HTTP, {@code insecure} u {@code cluster.yml}),
     * plan bez blokada {@code NOT_NEWER} i {@code SELF_IMAGE_UNKNOWN}. Sama nadogradnja traži instalaciju u
     * {@code /opt/spaas} na edgeu, pa se ne pokreće.
     */
    @Test
    @Order(15)
    void selfUpgradeFromRegistry() throws Exception {
        String head = commitOnEdge("printf 'registries:\\n  - host: \"" + REGISTRY_IP + ":5000\"\\n    insecure: true\\n'"
                + " >> cluster.yml", "test: insecure registry");
        awaitHead(head);
        Response refresh = as("admin").post("/api/system/upgrade/refresh");
        assertEquals(202, refresh.statusCode(), refresh.asString());
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        JsonPath o;
        do {
            Thread.sleep(1000);
            o = ok(as("admin").get("/api/system/upgrade"));
        } while ((o.get("options.checkedAt") == null || o.getBoolean("options.refreshing"))
                && System.nanoTime() < deadline);
        System.out.println("== nadogradnja spaasa: " + o.prettify());
        assertNull(o.get("options.error"), o.prettify());
        assertEquals(PREFIX + "/spaas-controller:" + RELEASE, o.getString("options.image"), o.prettify());
        assertEquals(List.of(NEWER_TAG), o.getList("options.tags"), o.prettify());
        JsonPath plan = ok(as("admin").get("/api/system/upgrade/plan?tag=" + NEWER_TAG));
        System.out.println("== plan nadogradnje: " + plan.prettify());
        List<String> codes = plan.getList("blockers.code");
        assertFalse(codes.contains("NOT_NEWER") || codes.contains("SELF_IMAGE_UNKNOWN"), plan.prettify());
        assertEquals(PREFIX + "/spaas-controller:" + NEWER_TAG, plan.getString("toImage"), plan.prettify());
    }

    /**
     * Slušatelj agenata na 7080: veza s adrese koja nije wg IP noda u agent načinu se zatvara; nakon što je edge (samo
     * u testu, izravnim commitom) node u agent načinu s ključem u {@code secrets/agent/gateway.age}, potpisan paket
     * događaja daje 204, ponovljeni 409, krivi potpis 401.
     */
    @Test
    @Order(16)
    void agentListenerHmac() throws Exception {
        String url = "http://" + CONTROLLER_IP + ":7080" + "/agent/v1/events";
        String closed = edge.execInContainer("sh", "-c", "curl -s -o /dev/null -w '%{http_code}' -X POST " + url
                + " -d x; echo \" $?\"").getStdout().strip();
        System.out.println("== 7080 prije agent načina: " + closed);
        assertTrue(closed.startsWith("000"), closed);

        String key = java.util.Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes());
        List<String> recipients = onEdge("git --git-dir=/srv/spaas.git show main:cluster/recipients.txt").lines()
                .map(String::strip).filter(l -> l.startsWith("age1")).toList();
        byte[] cipher = new net.slavus.spaas.secrets.JaggedAgeCrypto().encrypt(key.getBytes(StandardCharsets.UTF_8),
                recipients);
        Path f = tmp.resolve("edge.age");
        Files.write(f, cipher);
        edge.copyFileToContainer(MountableFile.forHostPath(f), "/root/gateway.age");
        String head = commitOnEdge("mkdir -p secrets/agent && cp /root/gateway.age secrets/agent/gateway.age"
                + " && (grep -q '^mode:' nodes/gateway.yml && sed -i 's/^mode:.*/mode: agent/' nodes/gateway.yml"
                + " || echo 'mode: agent' >> nodes/gateway.yml)"
                + " && (grep -q '^wgIp:' nodes/gateway.yml && sed -i 's/^wgIp:.*/wgIp: \"" + EDGE_IP + "\"/' nodes/gateway.yml"
                + " || echo 'wgIp: \"" + EDGE_IP + "\"' >> nodes/gateway.yml)", "test: edge u agent načinu");
        awaitHead(head);
        Thread.sleep(5000); // snimka nodeova slušatelja (svake 2 s)

        String body = "{\"Type\":\"container\",\"Action\":\"start\",\"Actor\":{\"ID\":\"abc\",\"Attributes\":"
                + "{\"name\":\"web-app-1\",\"com.docker.compose.project\":\"web\"}},\"time\":"
                + Instant.now().getEpochSecond() + ",\"timeNano\":" + System.currentTimeMillis() * 1_000_000 + "}\n";
        edge.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(body), "/root/events.json");
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = net.slavus.spaas.agent.AgentAuth.sign(key.getBytes(StandardCharsets.UTF_8), ts,
                body.getBytes(StandardCharsets.UTF_8));
        String curl = "curl -s -o /dev/null -w '%{http_code}' -X POST " + url
                + " -H 'X-Spaas-Node: gateway' -H 'X-Spaas-Timestamp: " + ts + "' -H 'Content-Type: application/json'"
                + " --data-binary @/root/events.json -H 'X-Spaas-Signature: ";
        assertEquals("204", onEdge(curl + sig + "'").strip(), "potpisan zahtjev");
        assertEquals("409", onEdge(curl + sig + "'").strip(), "ponovljen zahtjev");
        String bad = sig.substring(0, sig.length() - 1) + (sig.endsWith("0") ? "1" : "0");
        assertEquals("401", onEdge(curl + bad + "'").strip(), "krivi potpis");
        System.out.println("== 7080: 204, 409, 401");
    }

    /**
     * Način postavljanja (drugi kontroler bez repoa, s tokenom): {@code /api/public} traži postavljanje, {@code
     * /api/setup} bez tokena 401, s tokenom podaci, a proba repoa preko SSH-a (MINA) vraća ključ git poslužitelja.
     */
    @Test
    @Order(17)
    void setupMode() throws Exception {
        try (GenericContainer<?> setup = new GenericContainer<>(DockerImageName.parse(image))
                .withNetwork(network)
                .withCreateContainerCmdModifier(c -> {
                    c.withIpv4Address(SETUP_CONTROLLER_IP);
                    c.getHostConfig().withMemory(1024 * MIB).withMemorySwap(1024 * MIB);
                })
                .withEnv("SPAAS_SETUP_TOKEN", SETUP_TOKEN)
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/q/health/ready").forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(2)))) {
            setup.start();
            String base = "http://" + setup.getHost() + ":" + setup.getMappedPort(8080);
            JsonPath pub = JsonPath.from(given().baseUri(base).get("/api/public").asString());
            assertTrue(pub.getBoolean("setupRequired"), pub.prettify());
            assertFalse(String.valueOf(pub.getString("bootId")).isBlank(), pub.prettify());
            Response noToken = given().baseUri(base).get("/api/setup");
            assertEquals(401, noToken.statusCode(), noToken.asString());
            assertEquals("SETUP_TOKEN_INVALID", noToken.jsonPath().getString("code"), noToken.asString());
            Response info = given().baseUri(base).header("X-Spaas-Setup-Token", SETUP_TOKEN).get("/api/setup");
            assertEquals(200, info.statusCode(), info.asString());
            System.out.println("== setup: " + info.asString());
            JsonPath.from(info.asString()).get();
            Response probe = given().baseUri(base).header("X-Spaas-Setup-Token", SETUP_TOKEN)
                    .contentType(ContentType.JSON).body(Map.of("repo", REPO)).post("/api/setup/repo-probe");
            System.out.println("== setup repo-probe: " + probe.asString());
            assertEquals(200, probe.statusCode(), probe.asString());
            assertTrue(probe.jsonPath().getString("fingerprint").startsWith("SHA256:"), probe.asString());
            System.out.println("== log kontrolera postavljanja\n" + setup.getLogs());
        }
    }

    /**
     * Repo u formatu novijem od kontrolera ({@code formatVersion} veći, izravnim commitom): izmjene kroz API 409
     * {@code REPO_FORMAT_NEWER}, čitanja prolaze. Zadnji test (kontroler ostaje samo za čitanje).
     */
    @Test
    @Order(18)
    void repoFormatNewerReadOnly() throws Exception {
        String head = commitOnEdge("(grep -q '^formatVersion:' cluster.yml && sed -i 's/^formatVersion:.*/formatVersion: 99/'"
                + " cluster.yml || echo 'formatVersion: 99' >> cluster.yml)", "test: noviji format repoa");
        awaitHead(head);
        Response denied = as("admin").body(Map.of("username", "novi", "displayName", "Novi", "password",
                VIEWER_PASSWORD)).post("/api/users");
        System.out.println("== noviji format: " + denied.asString());
        assertEquals(409, denied.statusCode(), denied.asString());
        assertEquals("REPO_FORMAT_NEWER", denied.jsonPath().getString("code"), denied.asString());
        ok(as("admin").get("/api/status"));
        ok(as("admin").get("/api/users"));
    }

    // ---------------------------------------------------------------- okruženje

    /** {@code docker run <image> init …} s volumenima ključeva i stanja; vraća ispis (izlazni kod u {@link #initCode}). */
    private static String runInit() throws IOException, InterruptedException {
        // bez TOFU-a: ključ git poslužitelja (sshd edgea) i otisci ključeva edgea iz testnog kontejnera
        String repoHostKey = onEdge("awk '{print $1\" \"$2}' /etc/ssh/ssh_host_ed25519_key.pub").strip();
        String edgeHostKeys = onEdge("for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf \"$f\" | awk '{print $2}';"
                + " done | paste -sd, -").strip();
        Out r = host(300, "docker", "run", "--rm", "--network", network.getId(), "-e", "SPAAS_IMAGES_PREFIX=" + PREFIX,
                "-v", keysVolume + ":/data/keys", "-v", stateVolume + ":/data/state", image,
                "init", "--base-domain", "test.local", "--acme-email", "admin@test.local", "--repo", REPO,
                "--tls", "internal", "--edge-address", EDGE_IP, "--edge-port", "22",
                "--repo-host-key", repoHostKey, "--edge-host-keys", edgeHostKeys);
        initCode = r.code();
        System.out.println("== init (izlaz " + initCode + ")\n" + r.out());
        return r.out();
    }

    /** {@code spaas/node}, {@code spaas/caddy} i whoami na edge (docker save/load, bez registryja). */
    private static void loadImages() throws Exception {
        for (String img : List.of(SpaasImages.node(), SpaasImages.caddy())) {
            if (host(60, "docker", "image", "inspect", img).code() != 0) {
                String ctx = img.equals(SpaasImages.node()) ? "../images/node" : "../images/caddy";
                check(host(1200, "docker", "build", "--network", "host", "-t", img, ctx), "build " + img);
            }
        }
        if (host(60, "docker", "image", "inspect", WHOAMI).code() != 0) {
            check(host(600, "docker", "pull", "-q", WHOAMI), "pull " + WHOAMI);
        }
        Path tar = tmp.resolve("images.tar");
        check(host(600, "docker", "save", "-o", tar.toString(), SpaasImages.node(), SpaasImages.caddy(), WHOAMI),
                "docker save");
        edge.copyFileToContainer(MountableFile.forHostPath(tar), "/root/images.tar");
        Files.delete(tar);
        onEdge("docker load -q -i /root/images.tar && rm -f /root/images.tar");
        // isti imageovi i pod prefiksom testnog registryja (postoje lokalno, pa ih edge ne povlači)
        for (String img : List.of(SpaasImages.node(), SpaasImages.caddy())) {
            onEdge("docker tag " + img + " " + img.replace(SpaasImages.DEFAULT_PREFIX, PREFIX));
        }
    }

    /** Image koji se testira u testni registry kao {@value #NEWER_TAG} (lokalni tag se odmah briše, samo taj). */
    private static void pushNewerController() throws Exception {
        String local = "localhost:" + registry.getMappedPort(5000) + "/spaas/spaas-controller:" + NEWER_TAG;
        check(host(60, "docker", "tag", image, local), "docker tag");
        try {
            check(host(600, "docker", "push", "-q", local), "docker push");
        } finally {
            host(60, "docker", "image", "rm", local);
        }
    }

    /** Commit u bare repo izvana (klon na edgeu): {@code script} se izvodi u radnom stablu; vraća novi HEAD. */
    static String commitOnEdge(String script, String message) throws Exception {
        onEdge("rm -rf /tmp/it-work && git clone -q /srv/spaas.git /tmp/it-work && cd /tmp/it-work && " + script
                + " && git add -A && git -c user.name=native-it -c user.email=it@test.local commit -qm '" + message
                + "' && git push -q origin main");
        return onEdge("git --git-dir=/srv/spaas.git rev-parse main").strip();
    }

    /** Čeka da kontroler preuzme {@code head} ({@code /api/head}). */
    static void awaitHead(String head) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        String seen = null;
        while (System.nanoTime() < deadline) {
            seen = ok(as("admin").get("/api/head")).getString("head");
            if (head.equals(seen)) return;
            Thread.sleep(1000);
        }
        throw new AssertionError("kontroler nije preuzeo " + head + " (ima " + seen + ")");
    }

    /** Caddy na edgeu iz {@code deploy/gateway/caddy} s početnim Caddyfileom koji je init commitao. */
    private static void startCaddy() throws Exception {
        String dir = BASE + "/caddy";
        onEdge("mkdir -p " + dir + "/conf " + dir + "/_data/data " + dir + "/_data/config && touch " + dir
                + "/.env && chmod 600 " + dir + "/.env");
        edge.copyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/gateway/caddy/compose.yml")),
                dir + "/compose.yml");
        onEdge("git --git-dir=/srv/spaas.git show main:caddy/Caddyfile > " + dir + "/conf/Caddyfile");
        onEdge("docker network create spaas-network && SPAAS_IMAGES_PREFIX=" + PREFIX + " docker compose -f " + dir + "/compose.yml up -d --pull never --wait");
    }

    /**
     * Testni CA (EC P-256, dva dana) i certifikat LDAP-a koji potpisuje (SAN {@link #LDAP_IP}); zaseban samopotpisan
     * certifikat SMTP-a (SAN {@link #MAILPIT_TLS_IP}).
     */
    private static void certificates(Path dir) throws Exception {
        String d = dir.toString();
        Files.writeString(dir.resolve("ldap.ext"), "basicConstraints=critical,CA:FALSE\n"
                + "keyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:" + LDAP_IP
                + "\n");
        check(host(60, "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", d + "/ca.key", "-out", d + "/ca.crt", "-days", "2", "-subj", "/CN=spaas native test CA",
                "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign"),
                "CA");
        check(host(60, "openssl", "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", d + "/ldap.key", "-out", d + "/ldap.csr", "-subj", "/CN=" + LDAP_IP), "CSR LDAP-a");
        check(host(60, "openssl", "x509", "-req", "-in", d + "/ldap.csr", "-CA", d + "/ca.crt", "-CAkey",
                d + "/ca.key", "-CAcreateserial", "-out", d + "/ldap.crt", "-days", "2", "-extfile",
                d + "/ldap.ext"), "certifikat LDAP-a");
        check(host(60, "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", d + "/smtp.key", "-out", d + "/smtp.crt", "-days", "2", "-subj", "/CN=" + MAILPIT_TLS_IP,
                "-addext", "subjectAltName=IP:" + MAILPIT_TLS_IP), "certifikat SMTP-a");
        Files.writeString(dir.resolve("smtpca.ext"), "basicConstraints=critical,CA:FALSE\n"
                + "keyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:"
                + MAILPIT_CA_IP + "\n");
        check(host(60, "openssl", "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", d + "/smtpca.key", "-out", d + "/smtpca.csr", "-subj", "/CN=" + MAILPIT_CA_IP),
                "CSR SMTP-a");
        // zaseban CA (samo u trust storeu kontrolera), da LDAP bez PEM-a CA-a i dalje ne vjeruje svom CA-u
        check(host(60, "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", d + "/smtp-ca.key", "-out", d + "/smtp-ca.crt", "-days", "2", "-subj",
                "/CN=spaas native test SMTP CA", "-addext", "basicConstraints=critical,CA:TRUE", "-addext",
                "keyUsage=critical,keyCertSign,cRLSign"), "CA SMTP-a");
        check(host(60, "openssl", "x509", "-req", "-in", d + "/smtpca.csr", "-CA", d + "/smtp-ca.crt", "-CAkey",
                d + "/smtp-ca.key", "-CAcreateserial", "-out", d + "/smtpca.crt", "-days", "2", "-extfile",
                d + "/smtpca.ext"), "certifikat SMTP-a (CA)");
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        try (InputStream in = Files.newInputStream(dir.resolve("smtp-ca.crt"))) {
            ks.setCertificateEntry("spaas-native-it-ca",
                    java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        try (var out = Files.newOutputStream(dir.resolve("trust.p12"))) {
            ks.store(out, TRUSTSTORE_PASSWORD.toCharArray());
        }
    }

    // ---------------------------------------------------------------- pomoćno: API

    static String baseUri() {
        return "http://" + controller.getHost() + ":" + controller.getMappedPort(8080);
    }

    static RequestSpecification api() {
        return given().baseUri(baseUri());
    }

    static RequestSpecification as(String user) {
        String session = sessions.get(user);
        assertNotNull(session, "nema sesije za " + user);
        return given().baseUri(baseUri()).cookie("spaas_session", session).contentType(ContentType.JSON);
    }

    /** Prijava lokalnog računa: lozinka, zatim upis TOTP-a (prva prijava) ili TOTP kod. */
    static void login(String user, String password) {
        Response r = given().baseUri(baseUri()).contentType(ContentType.JSON)
                .body(Map.of("username", user, "password", password)).post("/api/auth/login");
        if (r.statusCode() == 204) {
            sessions.put(user, r.cookie("spaas_session"));
            return;
        }
        assertEquals(200, r.statusCode(), r.asString());
        JsonPath step = r.jsonPath();
        assertEquals("enroll", step.getString("step"), step.prettify());
        Response enrolled = given().baseUri(baseUri()).contentType(ContentType.JSON)
                .body(Map.of("ticket", step.getString("ticket"), "code", totp(step.getString("secret"))))
                .post("/api/auth/totp/enroll");
        assertEquals(204, enrolled.statusCode(), enrolled.asString());
        sessions.put(user, enrolled.cookie("spaas_session"));
    }

    static JsonPath ok(Response r) {
        assertEquals(200, r.statusCode(), r.asString());
        return r.jsonPath();
    }

    static void awaitJob(String id) throws InterruptedException {
        assertNotNull(id, "posao nije pokrenut");
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        JsonPath j;
        do {
            j = ok(as("admin").get("/api/jobs/" + id));
            if (!"running".equals(j.getString("status"))) break;
            Thread.sleep(1000);
        } while (System.nanoTime() < deadline);
        assertEquals("ok", j.getString("status"), j.prettify());
    }

    private static Map<String, Object> ldapTest(String ca) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("enabled", true);
        s.put("url", "ldaps://" + LDAP_IP + ":636");
        s.put("startTls", false);
        s.put("bindDn", LDAP_ADMIN_DN);
        s.put("userBase", BASE_DN);
        s.put("groupBase", BASE_DN);
        s.put("memberAttr", "member");
        s.put("syncMinutes", 15);
        s.put("caCertPem", ca);
        s.put("groups", List.of());
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("settings", s);
        req.put("bindPassword", LDAP_ADMIN_PASSWORD);
        return req;
    }

    private static Map<String, Object> monitoring(String smtpHost, int port, String security, String webhookUrl,
            String webhookSecret, String head) {
        Map<String, Object> email = new LinkedHashMap<>();
        email.put("host", smtpHost);
        email.put("port", port);
        email.put("security", security);
        email.put("user", null);
        email.put("from", "spaas@test.local");
        email.put("to", List.of("ops@test.local"));
        Map<String, Object> notify = new LinkedHashMap<>();
        notify.put("minSeverity", "error");
        notify.put("kinds", List.of("node-disk"));
        notify.put("repeatHours", 0);
        notify.put("resolved", true);
        notify.put("email", email);
        notify.put("webhook", Map.of("format", "generic"));
        notify.put("allowHosts", List.of(ECHO_IP, MAILPIT_IP, MAILPIT_TLS_IP, MAILPIT_CA_IP));
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("thresholds", Map.of("cpu", 75, "mem", 75, "disk", 99, "diskCritical", 99, "cpuWindowMinutes", 5));
        config.put("nodes", Map.of());
        config.put("notifications", notify);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("config", config);
        req.put("smtpPassword", null);
        req.put("webhookUrl", webhookUrl);
        req.put("webhookSecret", webhookSecret);
        req.put("expectedHead", head);
        return req;
    }

    private static Map<String, Object> service() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("compose", """
                services:
                  app:
                    image: %s
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.25", memory: 64M}
                networks:
                  internal: {}
                """.formatted(WHOAMI));
        m.put("env", List.of());
        m.put("name", SVC);
        m.put("node", "gateway");
        m.put("domain", null);
        m.put("expose", null);
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", ok(as("admin").get("/api/head")).getString("head"));
        m.put("team", null);
        return m;
    }

    /** Zadnji POST na {@code /hook} iz loga echa. */
    private static JsonPath lastHook() {
        JsonPath last = null;
        for (String l : echo.getLogs().split("\n")) {
            if (!l.startsWith("{\"path\":\"/hook\"")) continue;
            JsonPath j = JsonPath.from(l);
            if ("POST".equals(j.getString("method"))) last = j;
        }
        assertNotNull(last, "webhook nije stigao:\n" + echo.getLogs());
        return last;
    }

    private static String onEdge(String cmd) throws IOException, InterruptedException {
        var r = edge.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    private static String totp(String base32Secret) {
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

    /** {@code 123.4MiB}, {@code 1.2GiB}, {@code 900KiB} (ispis {@code docker stats}) u bajtovima. */
    static long parseSize(String s) {
        String t = s.strip();
        int i = 0;
        while (i < t.length() && (Character.isDigit(t.charAt(i)) || t.charAt(i) == '.')) i++;
        double v = Double.parseDouble(t.substring(0, i));
        String unit = t.substring(i).strip();
        long mult = switch (unit) {
            case "B" -> 1L;
            case "KiB", "kB", "KB" -> 1024L;
            case "MiB", "MB" -> MIB;
            case "GiB", "GB" -> 1024 * MIB;
            default -> throw new IllegalArgumentException(s);
        };
        return (long) (v * mult);
    }

    private static String abbreviate(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    record Out(int code, String out) {}

    static Out host(long timeoutSec, String... cmd) throws IOException, InterruptedException {
        Path log = Files.createTempFile("spaas-native-cmd", ".log");
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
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
}
