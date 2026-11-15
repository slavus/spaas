package net.slavus.spaas.e2e;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.adopt.AuthorizedKeysBlock;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.templates.FileCatalogService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * Korisnici, LDAP, prava, TOTP, breakglass, audit te tajne i ključevi kroz REST API koji koristi GUI, na pravom
 * kontroleru (Quarkus u ovom JVM-u), jednom pravom dind nodeu s WireGuardom ({@code edge}, init klastera, pravi
 * {@code spaas/caddy}) i vanjskom LDAP-u: kontejner {@code vegardit/openldap:2.6.10} u testnoj mreži s fiksnom
 * adresom, s certifikatom koji potpisuje testni CA (SAN je ta IP adresa), pa kontroler ide preko {@code ldaps://} s
 * CA-om iz {@code caCertPem} i provjerom imena hosta, bez {@code spaas.ldap.allow-plain}. Imenik puni
 * {@code e2e/ldap/seed.ldif} ({@code ldapadd} kroz {@code docker exec}, lozinka administratora iz okoline
 * kontejnera, ne iz argv-a).
 *
 * <p>Profil uključuje TOTP ({@code spaas.auth.totp-required=true}), lozinku breakglassa iz okoline i osvježavanje
 * kopija tajni na nodeovima. Testovi idu redom i dijele stanje: admin i TOTP, LDAP i mapiranja, prijave LDAP
 * korisnika, odbijanja, SSH ključ operatera, breakglass dok LDAP ne radi, audit, recovery ključ i rotacija.
 */
@QuarkusTest
@TestProfile(UsersRbacE2EIT.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class UsersRbacE2EIT {

    static final String BASE = "/apps";
    static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    static final String WHOAMI = "traefik/whoami:v1.11.0";
    static final String OPENLDAP = "vegardit/openldap:2.6.10";
    /** Mreža testa: neobična podmreža da se ne preklapa s mrežama dinda, hosta ni ostalih E2E testova. */
    static final String SUBNET = "10.213.71.0/24";
    /** Fiksna adresa LDAP-a: ista i nakon {@code docker stop/start}, a certifikat je izdan na nju. */
    static final String LDAP_IP = "10.213.71.200";
    static final String BASE_DN = "dc=spaas,dc=test";
    static final String LDAP_ADMIN_DN = "uid=admin," + BASE_DN;
    static final String LDAP_ADMIN_PASSWORD = "ldap-admin-tajna-5f2a91";
    static final String ADMIN_PASSWORD = "test-lozinka-123";
    static final String BREAKGLASS_PASSWORD = "e2e-breakglass-tajna-7c41d0";
    static final Map<String, String> LDAP_PASSWORDS = Map.of("ana", "Ana-Lozinka-2026!", "ivo",
            "Ivo-Lozinka-2026!", "tomo", "Tomo-Lozinka-2026!");
    static final String SECRET_VALUE = "x-tajna-vrijednost-81bd";
    /** Servis bez tima (ime servisa ima najmanje dva znaka, pa ne {@code x} iz briefa). */
    static final String SVC = "svcx";

    /** Profil: kontroler nad stanjem koje je pripremio {@link Env}, TOTP obavezan, breakglass iz okoline. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(FileCatalogService.class);
        }

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.test-port", "0",
                    "spaas.auth.totp-required", "true",
                    "spaas.breakglass-password", BREAKGLASS_PASSWORD,
                    "spaas.secrets.refresh-nodes", "true",
                    // ldaps s testnim CA-om; nešifrirani ldap:// ovdje nije potreban
                    "spaas.ldap.allow-plain", "false");
        }

        @Override
        public List<TestResourceEntry> testResources() {
            return List.of(new TestResourceEntry(Env.class));
        }
    }

    /**
     * Okruženje prije pokretanja kontrolera: mreža, testni CA i certifikat LDAP-a (openssl na računalu), openldap s
     * imenikom iz {@code seed.ldif}, edge (dind) s imageima, init klastera i Caddy. Testu daje samo nizove kroz
     * konfiguraciju.
     */
    public static class Env implements QuarkusTestResourceLifecycleManager {
        private Network network;
        private Path tmp;
        private final List<GenericContainer<?>> containers = new ArrayList<>();

        @Override
        public Map<String, String> start() {
            try {
                return doStart();
            } catch (Exception e) {
                stop();
                throw new IllegalStateException("Priprema E2E okruženja nije uspjela", e);
            }
        }

        private Map<String, String> doStart() throws Exception {
            tmp = Files.createTempDirectory("spaas-e2e-users");
            Path keys = tmp.resolve("keys");
            Path state = tmp.resolve("state");
            Path tls = tmp.resolve("tls");
            Files.createDirectories(keys);
            Files.createDirectories(tls);
            var sshKey = SshKeys.generateEd25519();
            SshKeys.save(keys.resolve("id_ed25519"), sshKey);
            certificates(tls);

            network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withIpam(
                    new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                            new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(SUBNET))))
                    .build();
            GenericContainer<?> ldap = new GenericContainer<>(OPENLDAP)
                    .withNetwork(network)
                    .withCreateContainerCmdModifier(c -> c.withIpv4Address(LDAP_IP))
                    .withEnv("LDAP_INIT_ORG_DN", BASE_DN)
                    .withEnv("LDAP_INIT_ORG_NAME", "spaas e2e")
                    .withEnv("LDAP_INIT_ROOT_USER_DN", LDAP_ADMIN_DN)
                    .withEnv("LDAP_INIT_ROOT_USER_PW", LDAP_ADMIN_PASSWORD)
                    .withEnv("LDAP_INIT_ALLOW_ANONYMOUS_ROOT_DSE", "false")
                    .withEnv("LDAP_TLS_ENABLED", "true")
                    .withEnv("LDAP_LDAPS_ENABLED", "true")
                    .withCopyToContainer(MountableFile.forHostPath(tls.resolve("ca.crt"), 0644),
                            "/run/secrets/ldap/ca.crt")
                    .withCopyToContainer(MountableFile.forHostPath(tls.resolve("server.crt"), 0644),
                            "/run/secrets/ldap/server.crt")
                    .withCopyToContainer(MountableFile.forHostPath(tls.resolve("server.key"), 0600),
                            "/run/secrets/ldap/server.key")
                    .withCopyToContainer(MountableFile.forHostPath(Path.of("src/test/resources/e2e/ldap/seed.ldif"),
                            0644), "/root/seed.ldif")
                    .waitingFor(Wait.forSuccessfulCommand(LDAP_READY).withStartupTimeout(Duration.ofMinutes(2)));
            var wgImage = new ImageFromDockerfile("spaas-e2e-wg-node", false)
                    .withFileFromPath(".", Path.of("src/test/docker/node"))
                    .withDockerfilePath("Dockerfile.wg");
            GenericContainer<?> edge = new GenericContainer<>(wgImage)
                    .withNetwork(network)
                    .withPrivilegedMode(true)
                    .withEnv("AUTHORIZED_KEY", SshKeys.publicOpenSsh(sshKey))
                    .withExposedPorts(22)
                    .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));
            containers.addAll(List.of(ldap, edge));
            Startables.deepStart(ldap, edge).join();
            seed(ldap);
            // edge kao node koji je spaas već pripremio (korak keys skripte): ključ kontrolera u bloku spaas; node
            // bez bloka raspoređivanje ključeva korisnika namjerno ne dira
            edge.copyFileToContainer(Transferable.of(AuthorizedKeysBlock.block(List.of(SshKeys.publicOpenSsh(sshKey)))
                    + "\n"), AuthorizedKeysBlock.PATH);
            loadImages(tmp, edge);

            Path bare = tmp.resolve("remote.git");
            Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
            String repo = bare.toUri().toString();
            var out = new ByteArrayOutputStream();
            int code = InitCommand.init(List.of("init",
                            "--base-domain", "test.local",
                            "--acme-email", "admin@test.local",
                            "--repo", repo,
                            "--tls", "internal",
                            "--edge-address", ip(edge),
                            "--edge-port", "22",
                        // bez TOFU-a: otisak testnog noda (kontejner ovog testa)
                        "--edge-host-keys", SshNodeExecutor.probeHostKey(ip(edge), 22)),
                    keys, state, SshNodeExecutor::probeHostPublicKey,
                    new PrintStream(out, true, StandardCharsets.UTF_8));
            if (code != 0) throw new IllegalStateException("init: " + out.toString(StandardCharsets.UTF_8));
            var git = new net.slavus.spaas.repo.JGitStore(tmp.resolve("init-read"), repo, keys.resolve("id_ed25519"));
            startCaddy(edge, git.read(net.slavus.spaas.repo.RepoPaths.caddyfile()).orElseThrow());

            Map<String, String> cfg = new LinkedHashMap<>();
            cfg.put("spaas.repo-url", repo);
            cfg.put("spaas.state-dir", state.toString());
            cfg.put("spaas.keys-dir", keys.toString());
            cfg.put("quarkus.datasource.jdbc.url", "jdbc:sqlite:" + state.resolve("spaas.db"));
            cfg.put("e2e.tmp", tmp.toString());
            cfg.put("e2e.remote", bare.toString());
            cfg.put("e2e.edge", edge.getContainerId());
            cfg.put("e2e.ldap", ldap.getContainerId());
            cfg.put("e2e.ca", Files.readString(tls.resolve("ca.crt")));
            return cfg;
        }

        /**
         * Testni CA i certifikat poslužitelja za {@link #LDAP_IP} (SAN IP, serverAuth), EC P-256, dva dana. Ključ CA-a
         * ostaje u privremenom direktoriju i briše se sa {@link #stop}.
         */
        private static void certificates(Path dir) throws Exception {
            String d = dir.toString();
            Files.writeString(dir.resolve("server.ext"), "basicConstraints=critical,CA:FALSE\n"
                    + "keyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\n"
                    + "subjectAltName=IP:" + LDAP_IP + "\n");
            check(host(60, "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                    "-nodes", "-keyout", d + "/ca.key", "-out", d + "/ca.crt", "-days", "2",
                    "-subj", "/CN=spaas e2e test CA", "-addext", "basicConstraints=critical,CA:TRUE",
                    "-addext", "keyUsage=critical,keyCertSign,cRLSign"), "CA");
            check(host(60, "openssl", "req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                    "-keyout", d + "/server.key", "-out", d + "/server.csr", "-subj", "/CN=" + LDAP_IP), "CSR");
            check(host(60, "openssl", "x509", "-req", "-in", d + "/server.csr", "-CA", d + "/ca.crt", "-CAkey",
                    d + "/ca.key", "-CAcreateserial", "-out", d + "/server.crt", "-days", "2", "-extfile",
                    d + "/server.ext"), "certifikat LDAP-a");
        }

        /** {@code seed.ldif} kroz ldapi; lozinka administratora ide iz okoline kontejnera na stdin, ne u argv. */
        private static void seed(GenericContainer<?> ldap) throws Exception {
            var r = ldap.execInContainer("sh", "-c", "printf %s \"$LDAP_INIT_ROOT_USER_PW\" | ldapadd -x -H ldapi:///"
                    + " -D \"$LDAP_INIT_ROOT_USER_DN\" -y /dev/stdin -f /root/seed.ldif");
            if (r.getExitCode() != 0) throw new IllegalStateException("ldapadd: " + r.getStdout() + r.getStderr());
        }

        /** {@code spaas/node}, {@code spaas/caddy} i whoami na edge (docker save/load, bez registryja). */
        private static void loadImages(Path tmp, GenericContainer<?> edge) throws Exception {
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
            var r = edge.execInContainer("sh", "-c", "docker load -q -i /root/images.tar && rm -f /root/images.tar");
            if (r.getExitCode() != 0) throw new IllegalStateException("docker load: " + r.getStderr());
        }

        /** Caddy na edge nodeu iz {@code deploy/gateway/caddy} s pravim {@code spaas/caddy} imageom. */
        private static void startCaddy(GenericContainer<?> edge, byte[] caddyfile) throws Exception {
            String dir = BASE + "/caddy";
            edgeExec(edge, "mkdir -p " + dir + "/conf " + dir + "/_data/data " + dir + "/_data/config && touch "
                    + dir + "/.env && chmod 600 " + dir + "/.env");
            edge.copyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/gateway/caddy/compose.yml")),
                    dir + "/compose.yml");
            edge.copyFileToContainer(Transferable.of(caddyfile), dir + "/conf/Caddyfile");
            edgeExec(edge, "docker network create spaas-network && docker compose -f " + dir
                    + "/compose.yml up -d --pull never --wait");
        }

        private static void edgeExec(GenericContainer<?> edge, String cmd) throws Exception {
            var r = edge.execInContainer("sh", "-c", cmd);
            if (r.getExitCode() != 0) throw new IllegalStateException(cmd + ": " + r.getStdout() + r.getStderr());
        }

        private static String ip(GenericContainer<?> c) {
            return c.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
        }

        @Override
        public void stop() {
            for (GenericContainer<?> c : containers.reversed()) {
                try {
                    c.stop();
                } catch (RuntimeException e) {
                    // ryuk čisti ostatke
                }
            }
            containers.clear();
            if (network != null) {
                network.close();
                network = null;
            }
            if (tmp != null) {
                try (var s = Files.walk(tmp)) {
                    s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                } catch (IOException e) {
                    // privremeni direktorij ostaje u /tmp
                }
                tmp = null;
            }
        }
    }

    /** LDAP spreman: administrator se prijavljuje preko ldaps na localhostu (lozinka iz okoline, na stdin). */
    static final String LDAP_READY = "printf %s \"$LDAP_INIT_ROOT_USER_PW\" | LDAPTLS_REQCERT=never ldapwhoami -x"
            + " -H ldaps://127.0.0.1:636 -D \"$LDAP_INIT_ROOT_USER_DN\" -y /dev/stdin";

    // ---------------------------------------------------------------- testovi

    /** Sesije po korisniku (cookie {@code spaas_session}). */
    private static final Map<String, String> sessions = new HashMap<>();
    /** TOTP tajne lokalnih računa i zadnji upotrijebljeni korak. */
    private static final Map<String, String> totpSecrets = new HashMap<>();
    private static final Map<String, Long> totpSteps = new HashMap<>();

    /**
     * 1. Admin: prva prijava traži upis TOTP-a ({@code step: enroll}), kod iz vraćene tajne je završava. Ponovna
     * prijava traži {@code step: totp}; isti kod drugi put se odbija, a sljedeći prolazi. Zatim servisi {@code svcx}
     * (bez tima, s tajnom u {@code .env}) i {@code ured} ({@code tim: office}) na edgeu.
     */
    @Test
    @Order(1)
    void adminEnrollsTotpAndCodeCannotBeReused() {
        JsonPath first = loginStep("admin", ADMIN_PASSWORD);
        assertEquals("enroll", first.getString("step"), first.prettify());
        String secret = first.getString("secret");
        assertNotNull(secret);
        assertTrue(first.getString("uri").startsWith("otpauth://totp/"), first.prettify());
        long step = currentStep();
        String code = totp(secret, step);
        Response enrolled = given().contentType(ContentType.JSON)
                .body(Map.of("ticket", first.getString("ticket"), "code", code)).post("/api/auth/totp/enroll");
        assertEquals(204, enrolled.statusCode(), enrolled.asString());
        totpSecrets.put("admin", secret);
        totpSteps.put("admin", step);
        sessions.put("admin", enrolled.cookie("spaas_session"));

        JsonPath again = loginStep("admin", ADMIN_PASSWORD);
        assertEquals("totp", again.getString("step"), again.prettify());
        assertFalse(again.getMap("$").containsKey("secret"), again.prettify());
        Response reused = given().contentType(ContentType.JSON)
                .body(Map.of("ticket", again.getString("ticket"), "code", code)).post("/api/auth/totp");
        assertEquals(401, reused.statusCode(), reused.asString());
        // nova karta (pogrešan kod troši pokušaj), sljedeći korak
        sessions.put("admin", loginLocal("admin", ADMIN_PASSWORD));
        ok(as("admin").get("/api/auth/me"));
        assertEquals(true, ok(as("admin").get("/api/auth/me")).getBoolean("mfa"));

        JsonPath x = ok(as("admin").body(create(SVC, List.of(env("APP_MODE", "prvi", false),
                env("APP_SECRET", SECRET_VALUE, true)), null)).post("/api/services"));
        assertTrue(x.getBoolean("applied"), x.prettify());
        awaitOk(x.getString("jobId"));
        JsonPath ured = ok(as("admin").body(create("ured", List.of(env("APP_MODE", "ured", false)), "office"))
                .post("/api/services"));
        assertTrue(ured.getBoolean("applied"), ured.prettify());
        awaitOk(ured.getString("jobId"));
        String dotenv = onEdge("cat " + BASE + "/" + SVC + "/.env");
        assertTrue(dotenv.contains("APP_SECRET=" + SECRET_VALUE), dotenv);
    }

    /**
     * 2. LDAP preko ldaps s testnim CA-om: spremanje postavki i mapiranja ({@code cn=spaas-ops} → operator na
     * klasteru, {@code cn=office} → viewer na {@code label:tim=office}), test veze (svi retci „ok“, i StartTLS na
     * 389), test bez CA-a pada na provjeri certifikata, a test korisnika {@code ana} vraća viewer na oznaci.
     */
    @Test
    @Order(2)
    void ldapSettingsMappingAndTests() {
        JsonPath current = ok(as("admin").get("/api/ldap"));
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("settings", ldapSettings("ldaps://" + LDAP_IP + ":636", false, cfg("e2e.ca")));
        req.put("bindPassword", LDAP_ADMIN_PASSWORD);
        req.put("expectedHead", current.getString("head"));
        JsonPath saved = ok(as("admin").body(req).put("/api/ldap"));
        assertNotNull(saved.getString("commit"), saved.prettify());

        JsonPath view = ok(as("admin").get("/api/ldap"));
        assertTrue(view.getBoolean("hasPassword"), view.prettify());
        assertFalse(view.prettify().contains(LDAP_ADMIN_PASSWORD), "lozinka u odgovoru");

        List<String> lines = ok(as("admin").body(Map.of()).post("/api/ldap/test")).getList("lines");
        assertFalse(lines.isEmpty());
        assertTrue(lines.stream().allMatch(l -> l.startsWith("ok")), String.valueOf(lines));
        assertTrue(lines.get(0).contains("ldaps"), String.valueOf(lines));
        assertTrue(lines.stream().anyMatch(l -> l.contains("3 korisnika") && l.contains("2 grupa")),
                String.valueOf(lines));

        Map<String, Object> startTls = new LinkedHashMap<>();
        startTls.put("settings", ldapSettings("ldap://" + LDAP_IP + ":389", true, cfg("e2e.ca")));
        startTls.put("bindPassword", LDAP_ADMIN_PASSWORD);
        List<String> tlsLines = ok(as("admin").body(startTls).post("/api/ldap/test")).getList("lines");
        assertTrue(tlsLines.stream().allMatch(l -> l.startsWith("ok")), String.valueOf(tlsLines));
        assertTrue(tlsLines.get(0).contains("StartTLS"), String.valueOf(tlsLines));

        Map<String, Object> noCa = new LinkedHashMap<>();
        noCa.put("settings", ldapSettings("ldaps://" + LDAP_IP + ":636", false, null));
        noCa.put("bindPassword", LDAP_ADMIN_PASSWORD);
        List<String> noCaLines = ok(as("admin").body(noCa).post("/api/ldap/test")).getList("lines");
        assertTrue(noCaLines.get(0).startsWith("greška"), String.valueOf(noCaLines));

        Map<String, Object> plain = new LinkedHashMap<>();
        plain.put("settings", ldapSettings("ldap://" + LDAP_IP + ":389", false, null));
        plain.put("bindPassword", LDAP_ADMIN_PASSWORD);
        List<String> plainLines = ok(as("admin").body(plain).post("/api/ldap/test")).getList("lines");
        assertTrue(plainLines.get(0).startsWith("greška") && plainLines.get(0).contains("ldap://"),
                String.valueOf(plainLines));

        Response user = as("admin").body(Map.of("username", "ana")).post("/api/ldap/test-user");
        JsonPath u = ok(user);
        assertEquals("ana", u.getString("username"), u.prettify());
        assertEquals("Ana Anić", u.getString("displayName"), u.prettify());
        assertEquals(List.of("viewer"), u.getList("grants.role"), u.prettify());
        assertTrue(u.prettify().contains("tim=office"), u.prettify());
    }

    /**
     * 3. LDAP korisnik {@code ivo} se prijavljuje bez TOTP-a i ima {@code node.manage} na klasteru; {@code tomo} bez
     * grupe dobiva „nema nijednu ulogu“.
     */
    @Test
    @Order(3)
    void ldapLoginAndNoRoleRefused() {
        sessions.put("ivo", loginDirect("ivo"));
        JsonPath me = ok(as("ivo").get("/api/auth/me"));
        assertEquals("ldap", me.getString("source"), me.prettify());
        assertEquals("Ivo Ivić", me.getString("displayName"), me.prettify());
        assertTrue(me.getList("cluster").contains("node.manage"), me.prettify());
        assertFalse(me.getList("cluster").contains("users.manage"), me.prettify());

        Response tomo = login("tomo", LDAP_PASSWORDS.get("tomo"));
        assertEquals(401, tomo.statusCode(), tomo.asString());
        assertTrue(tomo.asString().contains("nema nijednu ulogu"), tomo.asString());
    }

    /**
     * 4. Odbijanja na poslužitelju: {@code ana} (viewer na {@code tim=office}) ne smije mijenjati ni otkrivati, a
     * popis servisa ima samo {@code ured}; operater {@code ivo} ne smije mijenjati SSH ključeve klastera.
     */
    @Test
    @Order(4)
    void permissionDenials() {
        sessions.put("ana", loginDirect("ana"));
        Map<String, Object> save = new LinkedHashMap<>();
        save.put("spec", Map.of());
        save.put("compose", "services: {}\n");
        for (String svc : List.of(SVC, "ured")) {
            denied(as("ana").body(save).put("/api/services/" + svc));
            // bez tijela i Content-Typea, kao GUI (inače 415 prije provjere prava)
            denied(given().cookie("spaas_session", sessions.get("ana"))
                    .post("/api/services/" + svc + "/actions/restart"));
            denied(as("ana").body(Map.of("key", "APP_SECRET")).post("/api/services/" + svc + "/env/reveal"));
        }
        denied(given().cookie("spaas_session", sessions.get("ana")).contentType("application/yaml")
                .body("name: x\n".getBytes(StandardCharsets.UTF_8)).put("/api/profiles/x"));
        denied(as("ana").body(Map.of("url", "rest:http://10.213.71.1:8000/")).post("/api/backup/target/probe"));
        denied(as("ana").get("/api/users"));
        denied(as("ana").get("/api/audit"));

        JsonPath list = ok(as("ana").get("/api/services"));
        assertEquals(List.of("ured"), list.getList("name"), list.prettify());
        ok(as("ana").get("/api/services/ured"));
        denied(as("ana").get("/api/services/" + SVC));

        Response key = as("ivo").body(Map.of("key", SshKeys.publicOpenSsh(SshKeys.generateEd25519())))
                .put("/api/cluster/ssh-keys/x");
        assertEquals(403, key.statusCode(), key.asString());
    }

    /**
     * 5. {@code ivo} postavlja svoj SSH ključ: nakon posla edge ima redak {@code spaas-user:ivo}. Kad ga
     * {@code ldapmodify} makne iz {@code cn=spaas-ops} i LDAP se sinkronizira, redak nestaje, a njegova sesija više
     * nema prava.
     */
    @Test
    @Order(5)
    void userSshKeyDeployedAndRemovedOnRoleLoss() throws Exception {
        String key = SshKeys.publicOpenSsh(SshKeys.generateEd25519());
        JsonPath put = ok(as("ivo").body(Map.of("key", key)).put("/api/auth/ssh-key"));
        assertNotNull(put.getString("fingerprint"), put.prettify());
        assertNotNull(put.getString("jobId"), put.prettify());
        awaitOk(put.getString("jobId"));
        String ak = onEdge("cat /root/.ssh/authorized_keys");
        assertTrue(ak.contains("spaas-user:ivo"), ak);
        assertTrue(ak.contains(key.split(" ")[1]), ak);
        ok(as("ivo").get("/api/nodes"));

        ldapExec("printf 'dn: cn=spaas-ops,ou=groups," + BASE_DN + "\\nchangetype: modify\\ndelete: member\\n"
                + "member: uid=ivo,ou=people," + BASE_DN + "\\n' > /root/remove.ldif && printf %s"
                + " \"$LDAP_INIT_ROOT_USER_PW\" | ldapmodify -x -H ldapi:/// -D \"$LDAP_INIT_ROOT_USER_DN\""
                + " -y /dev/stdin -f /root/remove.ldif");
        JsonPath sync = ok202(as("admin").body(Map.of()).post("/api/ldap/sync"));
        awaitOk(sync.getString("jobId"));

        String last = "";
        for (int i = 0; i < 90; i++) {
            last = onEdge("cat /root/.ssh/authorized_keys");
            if (!last.contains("spaas-user:ivo")) break;
            Thread.sleep(2000);
        }
        assertFalse(last.contains("spaas-user:ivo"), last);
        assertFalse(last.contains(key.split(" ")[1]), last);
        int code = as("ivo").get("/api/nodes").statusCode();
        assertTrue(code == 401 || code == 403, "sesija ivo nakon gubitka uloge: " + code);
        Response me = as("ivo").get("/api/auth/me");
        assertTrue(me.statusCode() == 401 || me.jsonPath().getList("cluster").isEmpty(), me.asString());
    }

    /**
     * 6. LDAP ne radi ({@code docker stop}): prijava {@code ana} vraća 503 za najviše 6 s, a {@code breakglass}
     * (lozinka iz okoline, upis TOTP-a) radi i vidi korisnike. LDAP se zatim pokreće ponovno.
     */
    @Test
    @Order(6)
    void breakglassWorksWhileLdapIsDown() throws Exception {
        check(host(120, "docker", "stop", "-t", "5", cfg("e2e.ldap")), "docker stop ldap");
        try {
            long start = System.nanoTime();
            Response ana = login("ana", LDAP_PASSWORDS.get("ana"));
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertEquals(503, ana.statusCode(), ana.asString());
            assertTrue(ms <= 6_000, "prijava dok LDAP ne radi trajala je " + ms + " ms");

            JsonPath bg = loginStep("breakglass", BREAKGLASS_PASSWORD);
            assertEquals("enroll", bg.getString("step"), bg.prettify());
            long step = currentStep();
            Response enrolled = given().contentType(ContentType.JSON)
                    .body(Map.of("ticket", bg.getString("ticket"), "code", totp(bg.getString("secret"), step)))
                    .post("/api/auth/totp/enroll");
            assertEquals(204, enrolled.statusCode(), enrolled.asString());
            sessions.put("breakglass", enrolled.cookie("spaas_session"));
            JsonPath users = ok(as("breakglass").get("/api/users"));
            assertTrue(users.getList("username").containsAll(List.of("admin", "breakglass")), users.prettify());
        } finally {
            check(host(120, "docker", "start", cfg("e2e.ldap")), "docker start ldap");
            String last = "";
            for (int i = 0; i < 60; i++) {
                Out r = docker(Duration.ofMinutes(1), "exec", cfg("e2e.ldap"), "sh", "-c", LDAP_READY);
                last = r.out();
                if (r.code() == 0) break;
                Thread.sleep(1000);
            }
            assertEquals(0, docker(Duration.ofMinutes(1), "exec", cfg("e2e.ldap"), "sh", "-c", LDAP_READY).code(),
                    last);
        }
        // LDAP opet radi: nakon pauze bez pokušaja (LdapAuthenticator.COOLDOWN, 15 s) ana se opet prijavljuje.
        // Svaki 503 broji se kao neuspjeh prijave (LoginThrottle), pa se ne ponavlja u petlji.
        Thread.sleep(16_000);
        sessions.put("ana", loginDirect("ana"));
    }

    /**
     * 7. „Prikaži kao“ (admin kao {@code ana}) je samo za čitanje, a audit ima redom sve korake ovog testa; lanac
     * sažetaka je ispravan.
     */
    @Test
    @Order(7)
    void viewAsAndAuditTrail() {
        Response va = as("admin").body(Map.of("username", "ana")).post("/api/auth/view-as");
        assertEquals(204, va.statusCode(), va.asString());
        try {
            JsonPath me = ok(as("admin").get("/api/auth/me"));
            assertEquals("ana", me.getString("viewAs"), me.prettify());
            assertEquals(List.of("ured"), ok(as("admin").get("/api/services")).getList("name"));
            JsonPath ured = ok(as("admin").get("/api/services/ured"));
            Map<String, Object> save = new LinkedHashMap<>();
            save.put("spec", ured.getMap("spec"));
            save.put("compose", ured.getString("compose"));
            save.put("apply", false);
            save.put("expectedHead", ured.getString("head"));
            Response put = as("admin").body(save).put("/api/services/ured");
            assertEquals(403, put.statusCode(), put.asString());
            assertTrue(put.asString().contains("VIEW_AS_READ_ONLY"), put.asString());
        } finally {
            assertEquals(204, as("admin").delete("/api/auth/view-as").statusCode());
        }

        JsonPath page = ok(as("admin").queryParam("limit", 500).get("/api/audit"));
        List<Map<String, Object>> entries = new ArrayList<>(page.getList("entries"));
        entries.sort(java.util.Comparator.comparingLong(e -> ((Number) e.get("id")).longValue()));
        List<String> trail = entries.stream()
                .map(e -> e.get("username") + "|" + e.get("action") + "|" + e.get("object"))
                .toList();
        assertInOrder(trail,
                "admin|TOTP upisan|",
                "admin|prijava|",
                "admin|LDAP postavke|",
                "ivo|prijava|",
                "tomo|prijava odbijena|",
                "ivo|SSH ključ korisnika postavljen|",
                "admin|LDAP sinkronizacija|",
                "breakglass|TOTP upisan|",
                "breakglass|prijava breakglass|",
                "admin|prikaz kao|ana");
        assertTrue(entries.stream().anyMatch(e -> "tomo".equals(e.get("username"))
                && String.valueOf(e.get("detail")).contains("nema nijednu ulogu")), String.valueOf(trail));
        String all = page.prettify();
        for (String secret : List.of(LDAP_ADMIN_PASSWORD, BREAKGLASS_PASSWORD, SECRET_VALUE,
                totpSecrets.get("admin"))) {
            assertFalse(all.contains(secret), "tajna u auditu");
        }
        JsonPath verify = ok(as("admin").queryParam("full", true).get("/api/audit/verify"));
        assertTrue(verify.getBoolean("ok"), verify.prettify());
    }

    /**
     * 8. Recovery ključ: točno jedan commit, a svaka {@code .age} u repou se dešifrira recovery identitetom. Rotacija
     * ključa klastera: posao ok, točno jedan commit, novi {@code age.key} i recovery dešifriraju sve, stari ključ je
     * u {@code retired/}. Servis {@code svcx} se nakon toga sprema i primjenjuje, a node ima ispravan {@code .env}.
     */
    @Test
    @Order(8)
    void recoveryKeyAndClusterKeyRotation() throws Exception {
        JaggedAgeCrypto age = new JaggedAgeCrypto();
        AgeKeys.KeyPair recovery = AgeKeys.generate();
        Path keys = Path.of(cfg("spaas.keys-dir"));
        String oldKey = AgeKeys.load(keys.resolve("age.key"));

        String before = remoteHead();
        assertEquals(before, head());
        JsonPath added = ok(as("admin").body(Map.of("label", "sef", "recipient", recovery.recipient()))
                .post("/api/secrets/recipients"));
        assertEquals(List.of(), added.getList("skipped"), added.prettify());
        if (added.getString("nodesJobId") != null) {
            awaitOk(added.getString("nodesJobId"));
        }
        String afterAdd = remoteHead();
        assertEquals(List.of(before), parents(afterAdd), "dodavanje primatelja nije točno jedan commit");
        Map<String, byte[]> files = ageFiles(afterAdd);
        assertTrue(files.size() >= 3, "premalo .age datoteka: " + files.keySet());
        assertTrue(files.containsKey("secrets/ldap.age"), files.keySet().toString());
        assertTrue(files.containsKey("services/" + SVC + "/.env.age"), files.keySet().toString());
        for (var f : files.entrySet()) {
            age.decrypt(f.getValue(), recovery.identity());
            age.decrypt(f.getValue(), oldKey);
        }
        String plainEnv = new String(age.decrypt(files.get("services/" + SVC + "/.env.age"),
                recovery.identity()), StandardCharsets.UTF_8);
        assertTrue(plainEnv.contains(SECRET_VALUE), "recovery ne čita .env servisa x");

        String cluster = ok(as("admin").get("/api/secrets")).getString("cluster");
        Response wrong = as("admin").body(Map.of("confirm", cluster + "-ne")).post("/api/secrets/rotate");
        assertNotEquals(200, wrong.statusCode(), wrong.asString());
        assertEquals(afterAdd, remoteHead());
        JsonPath rot = ok(as("admin").body(Map.of("confirm", cluster)).post("/api/secrets/rotate"));
        awaitOk(rot.getString("jobId"));
        String afterRotate = remoteHead();
        assertEquals(List.of(afterAdd), parents(afterRotate), "rotacija nije točno jedan commit");
        String newKey = AgeKeys.load(keys.resolve("age.key"));
        assertNotEquals(oldKey, newKey);
        assertFalse(Files.exists(keys.resolve("age.key.next")), "age.key.next je ostao");
        Map<String, byte[]> rotated = ageFiles(afterRotate);
        assertEquals(files.keySet(), rotated.keySet());
        for (var f : rotated.entrySet()) {
            age.decrypt(f.getValue(), newKey);
            age.decrypt(f.getValue(), recovery.identity());
            assertDecryptFails(age, f.getValue(), oldKey, f.getKey());
        }
        List<String> retired;
        try (var s = Files.list(keys.resolve("retired"))) {
            retired = s.map(p -> {
                try {
                    return Files.readString(p);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
        }
        assertTrue(retired.stream().anyMatch(k -> k.contains(oldKey.strip())), "stari ključ nije u retired/");

        // servis x i dalje radi i sprema se novim ključem
        assertTrue(onEdge("docker ps --format '{{.Names}}'").contains(SVC + "-app-1"));
        JsonPath x = ok(as("admin").get("/api/services/" + SVC));
        List<Map<String, Object>> env = new ArrayList<>();
        for (Map<String, Object> e : x.<Map<String, Object>>getList("env")) {
            Map<String, Object> m = new LinkedHashMap<>(e);
            if ("APP_MODE".equals(m.get("key"))) {
                m.put("value", "drugi");
            }
            env.add(m);
        }
        assertFalse(x.prettify().contains(SECRET_VALUE), "tajna u odgovoru bez reveal");
        Map<String, Object> save = new LinkedHashMap<>();
        save.put("spec", x.getMap("spec"));
        save.put("compose", x.getString("compose"));
        save.put("env", env);
        save.put("apply", true);
        save.put("expectedHead", x.getString("head"));
        JsonPath saved = ok(as("admin").body(save).put("/api/services/" + SVC));
        assertTrue(saved.getBoolean("applied"), saved.prettify());
        String dotenv = "";
        for (int i = 0; i < 30; i++) {
            dotenv = onEdge("cat " + BASE + "/" + SVC + "/.env");
            if (dotenv.contains("APP_MODE=drugi")) break;
            Thread.sleep(2000);
        }
        assertTrue(dotenv.contains("APP_MODE=drugi"), dotenv);
        assertTrue(dotenv.contains("APP_SECRET=" + SECRET_VALUE), dotenv);
        String envAge = new String(age.decrypt(ageFiles(remoteHead()).get("services/" + SVC + "/.env.age"),
                newKey), StandardCharsets.UTF_8);
        assertTrue(envAge.contains("APP_MODE=drugi") && envAge.contains(SECRET_VALUE), "env.age nakon spremanja");

        // povijest .env čita i commitove šifrirane starim ključem (retired/)
        JsonPath history = ok(as("admin").get("/api/services/" + SVC + "/env-history"));
        assertEquals("admin", history.getString("APP_MODE.author"), history.prettify());
        assertNotNull(history.get("APP_SECRET"), history.prettify());
        // ldap.age je ponovno šifriran: LDAP i dalje radi novim ključem
        List<String> lines = ok(as("admin").body(Map.of()).post("/api/ldap/test")).getList("lines");
        assertTrue(lines.stream().allMatch(l -> l.startsWith("ok")), String.valueOf(lines));
        sessions.put("ana", loginDirect("ana"));
        JsonPath overview = ok(as("admin").get("/api/secrets"));
        assertEquals("CURRENT", overview.getString("recipientsState"), overview.prettify());
        assertTrue(overview.getList("recipients.recipient").contains(recovery.recipient()), overview.prettify());
        assertTrue(overview.getList("recipients.recipient").contains(net.slavus.spaas.secrets.AgeIdentity.recipientOf(newKey)),
                overview.prettify());
    }

    /**
     * 9. Korisnik obrisan u LDAP-u: sinkronizacija ga onemogućuje (ispod praga, bez potvrde), njegova sesija odmah
     * prestaje vrijediti, a nova prijava ne prolazi.
     */
    @Test
    @Order(9)
    void userDeletedInLdapIsDisabledBySync() {
        ok(as("ana").get("/api/services"));
        ldapExec("printf %s \"$LDAP_INIT_ROOT_USER_PW\" | ldapdelete -x -H ldapi:/// -D \"$LDAP_INIT_ROOT_USER_DN\""
                + " -y /dev/stdin uid=ana,ou=people," + BASE_DN);
        JsonPath sync = ok202(as("admin").body(Map.of()).post("/api/ldap/sync"));
        awaitOk(sync.getString("jobId"));
        assertEquals(401, as("ana").get("/api/services").statusCode());
        Response again = login("ana", LDAP_PASSWORDS.get("ana"));
        assertEquals(401, again.statusCode(), again.asString());
        JsonPath users = ok(as("admin").get("/api/users"));
        assertEquals(true, users.getBoolean("find { it.username == 'ana' }.disabled"), users.prettify());
        assertEquals(false, users.getBoolean("find { it.username == 'ivo' }.disabled"), users.prettify());
    }

    // ---------------------------------------------------------------- pomoćno: prijava i API

    private static Response login(String user, String password) {
        return given().contentType(ContentType.JSON).body(Map.of("username", user, "password", password))
                .post("/api/auth/login");
    }

    /** Prvi korak prijave koji traži TOTP (200 s {@code step}). */
    private static JsonPath loginStep(String user, String password) {
        Response r = login(user, password);
        assertEquals(200, r.statusCode(), r.asString());
        return r.jsonPath();
    }

    /** Prijava bez drugog koraka (LDAP korisnik): 204 s cookiejem. */
    private static String loginDirect(String user) {
        Response r = login(user, LDAP_PASSWORDS.get(user));
        assertEquals(204, r.statusCode(), r.asString());
        return r.cookie("spaas_session");
    }

    /** Prijava lokalnog računa s upisanim TOTP-om, kodom sljedećeg neiskorištenog koraka. */
    private static String loginLocal(String user, String password) {
        JsonPath step = loginStep(user, password);
        assertEquals("totp", step.getString("step"), step.prettify());
        long s = Math.max(currentStep(), totpSteps.get(user) + 1);
        Response r = given().contentType(ContentType.JSON)
                .body(Map.of("ticket", step.getString("ticket"), "code", totp(totpSecrets.get(user), s)))
                .post("/api/auth/totp");
        assertEquals(204, r.statusCode(), r.asString());
        totpSteps.put(user, s);
        return r.cookie("spaas_session");
    }

    private static RequestSpecification as(String user) {
        String session = sessions.get(user);
        assertNotNull(session, "nema sesije za " + user);
        return given().cookie("spaas_session", session).contentType(ContentType.JSON);
    }

    private static void denied(Response r) {
        assertTrue(r.statusCode() == 403 || r.statusCode() == 404, r.statusCode() + " " + r.asString());
    }

    private static JsonPath ok(Response r) {
        assertEquals(200, r.statusCode(), r.asString());
        return r.jsonPath();
    }

    private static JsonPath ok202(Response r) {
        assertEquals(202, r.statusCode(), r.asString());
        return r.jsonPath();
    }

    private static String head() {
        return ok(as("admin").get("/api/head")).getString("head");
    }

    private static Map<String, Object> ldapSettings(String url, boolean startTls, String ca) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("enabled", true);
        s.put("url", url);
        s.put("startTls", startTls);
        s.put("bindDn", LDAP_ADMIN_DN);
        s.put("userBase", "ou=people," + BASE_DN);
        s.put("groupBase", "ou=groups," + BASE_DN);
        s.put("memberAttr", "member");
        s.put("syncMinutes", 15);
        s.put("caCertPem", ca);
        s.put("groups", List.of(
                Map.of("group", "cn=spaas-ops,ou=groups," + BASE_DN, "role", "operator", "scope", "cluster"),
                Map.of("group", "cn=office,ou=groups," + BASE_DN, "role", "viewer", "scope", "label:tim=office")));
        return s;
    }

    private static Map<String, Object> create(String name, List<Map<String, Object>> env, String team) {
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
        m.put("env", env);
        m.put("name", name);
        m.put("node", "gateway");
        m.put("domain", null);
        m.put("expose", null);
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", head());
        m.put("team", team);
        return m;
    }

    private static Map<String, Object> env(String key, String value, boolean secret) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("value", value);
        m.put("secret", secret);
        return m;
    }

    /** Čeka posao (sesijom admina); vraća snimku. */
    private static JsonPath awaitJob(String id) {
        assertNotNull(id, "posao nije pokrenut");
        long deadline = System.nanoTime() + JOB_TIMEOUT.toNanos();
        JsonPath j;
        do {
            j = ok(as("admin").get("/api/jobs/" + id));
            if (!"running".equals(j.getString("status"))) {
                return j;
            }
            sleep(1000);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("posao " + id + " nije završio: " + j.prettify());
    }

    private static void awaitOk(String id) {
        JsonPath j = awaitJob(id);
        assertEquals("ok", j.getString("status"), j.prettify());
    }

    /** Elementi s danim podnizovima postoje i idu tim redom. */
    private static void assertInOrder(List<String> items, String... parts) {
        int at = -1;
        for (String part : parts) {
            int found = -1;
            for (int i = at + 1; i < items.size(); i++) {
                if (items.get(i).startsWith(part)) {
                    found = i;
                    break;
                }
            }
            assertTrue(found > at, "'" + part + "' nije nakon prethodnog: " + items);
            at = found;
        }
    }

    // ---------------------------------------------------------------- pomoćno: TOTP (RFC 6238, neovisno o Totp)

    private static long currentStep() {
        return Math.floorDiv(Instant.now().getEpochSecond(), 30);
    }

    private static String totp(String base32Secret, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(base32(base32Secret), "HmacSHA1"));
            byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
            int o = h[h.length - 1] & 0x0f;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8)
                    | (h[o + 3] & 0xff);
            return String.format("%06d", bin % 1_000_000);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] base32(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (char c : s.replace("=", "").toUpperCase().toCharArray()) {
            int v = alphabet.indexOf(c);
            if (v < 0) throw new IllegalArgumentException("base32: " + c);
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }

    // ---------------------------------------------------------------- pomoćno: git i tajne

    private static String remoteHead() throws IOException {
        try (Repository r = Git.open(Path.of(cfg("e2e.remote")).toFile()).getRepository()) {
            ObjectId id = r.resolve("refs/heads/main");
            return id == null ? null : id.name();
        }
    }

    private static List<String> parents(String commit) throws IOException {
        try (Repository r = Git.open(Path.of(cfg("e2e.remote")).toFile()).getRepository();
                RevWalk walk = new RevWalk(r)) {
            RevCommit c = walk.parseCommit(ObjectId.fromString(commit));
            List<String> out = new ArrayList<>();
            for (RevCommit p : c.getParents()) {
                out.add(p.name());
            }
            return out;
        }
    }

    /** Sve {@code *.age} datoteke u stablu commita (put → sadržaj). */
    private static Map<String, byte[]> ageFiles(String commit) throws IOException {
        Map<String, byte[]> out = new java.util.TreeMap<>();
        try (Repository r = Git.open(Path.of(cfg("e2e.remote")).toFile()).getRepository();
                RevWalk walk = new RevWalk(r);
                TreeWalk tw = new TreeWalk(r)) {
            tw.addTree(walk.parseCommit(ObjectId.fromString(commit)).getTree());
            tw.setRecursive(true);
            while (tw.next()) {
                if (tw.getPathString().endsWith(".age")) {
                    out.put(tw.getPathString(), r.open(tw.getObjectId(0)).getBytes());
                }
            }
        }
        return out;
    }

    private static void assertDecryptFails(JaggedAgeCrypto age, byte[] cipher, String identity, String path) {
        try {
            age.decrypt(cipher, identity);
        } catch (RuntimeException e) {
            return;
        }
        throw new AssertionError(path + " se i dalje dešifrira starim ključem");
    }

    // ---------------------------------------------------------------- pomoćno: docker

    private static String onEdge(String cmd) {
        Out r = docker(Duration.ofMinutes(5), "exec", cfg("e2e.edge"), "sh", "-c", cmd);
        assertEquals(0, r.code(), cmd + ": " + r.out());
        return r.out();
    }

    private static String ldapExec(String cmd) {
        Out r = docker(Duration.ofMinutes(2), "exec", cfg("e2e.ldap"), "sh", "-c", cmd);
        assertEquals(0, r.code(), cmd + ": " + r.out());
        return r.out();
    }

    record Out(int code, String out) {}

    private static Out docker(Duration timeout, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.addAll(List.of(args));
        try {
            return host(timeout.toSeconds(), cmd.toArray(String[]::new));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Out host(long timeoutSec, String... cmd) throws IOException, InterruptedException {
        Path log = Files.createTempFile("spaas-e2e-cmd", ".log");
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

    private static String cfg(String key) {
        return ConfigProvider.getConfig().getValue(key, String.class);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
