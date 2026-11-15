package net.slavus.spaas.e2e;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.templates.FileCatalogService;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * Životni ciklus servisa kroz REST API koji koristi GUI, na pravom kontroleru (Quarkus u ovom JVM-u) i pravom edge
 * nodeu: privilegirani docker:dind sa sshd-om i WireGuardom ({@code src/test/docker/node/Dockerfile.wg}), pravi
 * {@code spaas/caddy} (caddy-l4), {@code spaas/node} (backup) i {@code restic/rest-server} kao offsite cilj. Uz to na
 * istoj docker mreži: običan kontejner izvan spaasa ({@code traefik/whoami}) i vanjski WireGuard uređaj (kontejner s
 * {@code wg-quick}). TLS je {@code tls internal} (bez javnog DNS-a i ACME-a).
 *
 * <p>Testovi idu redom i dijele stanje klastera: predlošci, postavke, vlastita domena, {@code .env}, webhook, vanjske
 * rute i WG peer, ručni Caddyfile, L4 i na kraju brisanje.
 */
@QuarkusTest
@TestProfile(ServiceLifecycleE2EIT.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ServiceLifecycleE2EIT {

    static final String BASE = "/apps";
    static final String CADDYFILE = BASE + "/caddy/conf/Caddyfile";
    static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    static final String WHOAMI = "traefik/whoami:v1.11.0";
    static final String GARAGE = "dxflrs/garage:v2.5.0";
    static final String OPENLDAP = "vegardit/openldap:2.6.10";
    static final String REST_IMAGE = "restic/rest-server:0.13.0";
    /** Mreža testa: neobična podmreža da se ne preklapa s mrežama dinda ni hosta. */
    static final String SUBNET = "10.213.57.0/24";
    static final String NODE_REST_USER = "node-edge";
    static final String NODE_REST_PASSWORD = "rest-node-tajna-6d1f0a37";
    static final String ADMIN_REST_USER = "spaas-admin";
    static final String ADMIN_REST_PASSWORD = "rest-admin-tajna-2b8e4c91";

    /** Profil: kontroler nad stanjem koje je pripremio {@link Env}, katalog s {@code file:} izvorima. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(FileCatalogService.class);
        }

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.http.test-port", "0");
        }

        @Override
        public List<TestResourceEntry> testResources() {
            return List.of(new TestResourceEntry(Env.class));
        }
    }

    /**
     * Okruženje prije pokretanja kontrolera: mreža, rest-server, edge (init klastera, imagei, Caddy), vanjski
     * kontejner i WG uređaj. Testu daje samo nizove (ID-jeve kontejnera i adrese) kroz konfiguraciju, pa ne ovisi o
     * classloaderu testcontainers objekata.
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
            tmp = Files.createTempDirectory("spaas-e2e-svc");
            Path keys = tmp.resolve("keys");
            Path state = tmp.resolve("state");
            Files.createDirectories(keys);
            var sshKey = SshKeys.generateEd25519();
            SshKeys.save(keys.resolve("id_ed25519"), sshKey);

            network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withIpam(
                    new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                            new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(SUBNET))))
                    .build();
            GenericContainer<?> rest = new GenericContainer<>(REST_IMAGE)
                    .withNetwork(network)
                    .withExposedPorts(8000)
                    .withCreateContainerCmdModifier(c -> c.withEntrypoint("sh", "-c",
                            "touch \"$PASSWORD_FILE\" && create_user " + NODE_REST_USER + " " + NODE_REST_PASSWORD
                                    + " && create_user " + ADMIN_REST_USER + " " + ADMIN_REST_PASSWORD
                                    + " && exec /entrypoint.sh"))
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));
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
            // običan kontejner izvan spaasa (nije na mrežama edgea)
            GenericContainer<?> ext = new GenericContainer<>(WHOAMI)
                    .withNetwork(network)
                    .withEnv("WHOAMI_NAME", "vanjski")
                    .waitingFor(Wait.forListeningPort());
            // vanjski WireGuard uređaj: samo wg-quick (bez dockerda i sshd-a)
            GenericContainer<?> peer = new GenericContainer<>(wgImage)
                    .withNetwork(network)
                    .withPrivilegedMode(true)
                    .withCreateContainerCmdModifier(c -> c.withEntrypoint("sh", "-c", "exec sleep infinity"))
                    .waitingFor(Wait.forSuccessfulCommand("true"));
            containers.addAll(List.of(rest, edge, ext, peer));
            Startables.deepStart(rest, edge, ext, peer).join();

            loadImages(tmp, edge);
            copyWhoamiBinary(tmp, peer);

            Path bare = tmp.resolve("remote.git");
            Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
            String repo = bare.toUri().toString();
            var out = new ByteArrayOutputStream();
            // adresa edgea je i WireGuard endpoint vanjskog uređaja, pa je to IP na zajedničkoj mreži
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
            cfg.put("e2e.network", network.getId());
            cfg.put("e2e.edge", edge.getContainerId());
            cfg.put("e2e.edge-ip", ip(edge));
            cfg.put("e2e.ext-ip", ip(ext));
            cfg.put("e2e.peer", peer.getContainerId());
            cfg.put("e2e.rest", rest.getContainerId());
            cfg.put("e2e.rest-url", "rest:http://" + ip(rest) + ":8000/");
            return cfg;
        }

        /**
         * Imagei za edge s računala ({@code docker save/load}), da dind ne ovisi o registryju: spaas/node i
         * spaas/caddy (caddy-l4) moraju biti lokalni; ostali se po potrebi povlače na računalo.
         */
        private static void loadImages(Path tmp, GenericContainer<?> edge) throws Exception {
            for (String img : List.of(SpaasImages.node(), SpaasImages.caddy())) {
                if (host(60, "docker", "image", "inspect", img).code() != 0) {
                    String ctx = img.equals(SpaasImages.node()) ? "../images/node" : "../images/caddy";
                    check(host(1200, "docker", "build", "--network", "host", "-t", img, ctx), "build " + img);
                }
            }
            for (String img : List.of(WHOAMI, GARAGE, OPENLDAP)) {
                if (host(60, "docker", "image", "inspect", img).code() != 0) {
                    check(host(600, "docker", "pull", "-q", img), "pull " + img);
                }
            }
            Path tar = tmp.resolve("images.tar");
            check(host(600, "docker", "save", "-o", tar.toString(), SpaasImages.node(), SpaasImages.caddy(), WHOAMI,
                    GARAGE, OPENLDAP), "docker save");
            edge.copyFileToContainer(MountableFile.forHostPath(tar), "/root/images.tar");
            Files.delete(tar);
            var r = edge.execInContainer("sh", "-c", "docker load -q -i /root/images.tar && rm -f /root/images.tar");
            if (r.getExitCode() != 0) throw new IllegalStateException("docker load: " + r.getStderr());
        }

        /** {@code /whoami} (statički binarni) iz imagea u WG uređaj: HTTP poslužitelj iza tunela. */
        private static void copyWhoamiBinary(Path tmp, GenericContainer<?> peer) throws Exception {
            String id = check(host(60, "docker", "create", WHOAMI), "docker create").out().strip();
            try {
                check(host(60, "docker", "cp", id + ":/whoami", tmp.resolve("whoami").toString()), "docker cp");
            } finally {
                host(60, "docker", "rm", id);
            }
            peer.copyFileToContainer(MountableFile.forHostPath(tmp.resolve("whoami"), 0755), "/usr/local/bin/whoami");
        }

        /** Caddy na edge nodeu iz {@code deploy/gateway/caddy} s pravim {@code spaas/caddy} imageom. */
        private static void startCaddy(GenericContainer<?> edge, byte[] caddyfile) throws Exception {
            String dir = BASE + "/caddy";
            edgeExec(edge, "mkdir -p " + dir + "/conf " + dir + "/_data/data " + dir + "/_data/config && touch "
                    + dir + "/.env && chmod 600 " + dir + "/.env");
            edge.copyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/gateway/caddy/compose.yml")),
                    dir + "/compose.yml");
            edge.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(caddyfile),
                    dir + "/conf/Caddyfile");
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

    // ---------------------------------------------------------------- testovi

    @Inject
    WireguardService wireguard;

    private static String session;

    /** 1. Ugrađeni predložak garage kroz čarobnjak; predložak iz lokalnog test-kataloga se vendora i instalira. */
    @Test
    @Order(1)
    void templatesThroughWizard() throws Exception {
        backupTarget();

        api().get("/api/templates").then().statusCode(200);
        assertTrue(api().get("/api/templates").jsonPath().getList("id").contains("garage"));

        // pregled: ništa se ne commita; koraci instalacije po redu iz spec 7
        String head = head();
        Map<String, Object> req = create("garage", "s3", "s3.test.local", Map.of("container", "garage", "port", 3900),
                head);
        JsonPath preview = ok(api().body(req).post("/api/services/preview"));
        assertEquals(head, head(), "pregled je commitao");
        List<Map<String, Object>> blocking = preview.getList("warnings.findAll { it.blocking }");
        assertEquals(List.of(), blocking, preview.prettify());
        List<String> steps = preview.getList("installSteps");
        assertInOrder(steps, "commit", "compose up", "caddy", "https://s3.test.local", "backup");
        assertTrue(preview.getString("caddyDiff").contains("s3.test.local"), preview.getString("caddyDiff"));
        assertTrue(preview.getList("envKeys.key").contains("GARAGE_RPC_SECRET"));

        JsonPath created = ok(api().body(req).post("/api/services"));
        assertTrue(created.getBoolean("applied"), created.prettify());
        assertNull(created.getString("applyError"));
        assertEquals(List.of("GARAGE_ADMIN_TOKEN"), created.getList("credentials.key"));
        // početne lozinke još jednom (izgubljen odgovor), pa nikad više
        assertEquals(created.getList("credentials.value"),
                ok(api().get("/api/services/s3/initial-credentials")).getList("credentials.value"));
        api().get("/api/services/s3/initial-credentials").then().statusCode(404);
        Map<String, String> after = awaitJob(created.getString("jobId"));
        assertEquals("ok", after.get("status"), after.get("log"));
        assertInOrder(List.of(after.get("steps").split("\n")), "HTTPS", "backup");

        // S3 kroz HTTPS (Caddy na edgeu): raspored, ključ, bucket, pa potpisani PUT i GET objekta
        String id = onEdge("docker exec s3-garage-1 /garage node id -q").strip().split("@")[0];
        onEdge("docker exec s3-garage-1 /garage layout assign -z dc1 -c 1G " + id
                + " && docker exec s3-garage-1 /garage layout apply --version 1");
        String key = onEdge("docker exec s3-garage-1 /garage key create e2e");
        String keyId = find(key, "Key ID:\\s*(\\S+)");
        String secret = find(key, "Secret key:\\s*(\\S+)");
        onEdge("docker exec s3-garage-1 /garage bucket create podaci && docker exec s3-garage-1 /garage bucket allow"
                + " --read --write --key e2e podaci");
        String sig = " --aws-sigv4 aws:amz:garage:s3 -u " + keyId + ":" + secret;
        String put = onEdge("printf 'pozdrav iz s3' | curl -sk --max-time 10 -o /dev/null -w '%{http_code}' -T -"
                + sig + " --resolve s3.test.local:443:127.0.0.1 https://s3.test.local/podaci/pozdrav.txt");
        assertEquals("200", put.strip());
        assertEquals("pozdrav iz s3", httpsOnEdge("s3.test.local", "/podaci/pozdrav.txt", sig));

        // prvi backup postoji (lokalno, s manifestom) i kontroler ga vidi
        List<String> snaps = snapshots("s3");
        assertEquals(1, snaps.size(), snaps.toString());
        assertEquals(1, api().get("/api/services/s3/backups").jsonPath().getList("$").size());

        // lokalni test-katalog (git repo) → vendoring → instalacija
        Path catalog = catalogRepo();
        ok(api().body(Map.of("url", catalog.toUri().toString(), "ref", "v1")).put("/api/templates/catalogs/test"));
        Map<String, String> refresh = awaitJob(ok(api().post("/api/templates/catalogs/test/refresh"))
                .getString("jobId"));
        assertEquals("ok", refresh.get("status"), refresh.get("log"));
        JsonPath diff = ok(api().get("/api/templates/catalogs/test/entries/pozdrav/diff"));
        ok(api().body(Map.of("allowDraft", false, "expectedHead", diff.getString("head"),
                "expectedCatalogCommit", diff.getString("catalogCommit"), "replaceCatalog", false))
                .post("/api/templates/catalogs/test/entries/pozdrav/vendor"));
        assertTrue(api().get("/api/templates").jsonPath().getList("id").contains("pozdrav"));

        JsonPath web = ok(api().body(create("pozdrav", "web", "web.test.local",
                Map.of("container", "web", "port", 80), head())).post("/api/services"));
        assertTrue(web.getBoolean("applied"), web.prettify());
        assertEquals("ok", awaitJob(web.getString("jobId")).get("status"));
        assertTrue(httpsOnEdge("web.test.local", "/").contains("Hostname:"));
    }

    /** 2. Postavke: nova domena (stara ruta nestaje, nova radi) i limit memorije (u docker inspect). */
    @Test
    @Order(2)
    void settingsMoveDomainAndSetMemoryLimit() throws Exception {
        JsonPath r = ok(api().body(Map.of("domain", "web2.test.local",
                "limits", Map.of("web", Map.of("cpus", 0.5, "memoryMb", 192)), "expectedHead", head()))
                .put("/api/services/web/settings"));
        assertTrue(r.getBoolean("applied"), r.prettify());
        String caddyfile = onEdge("cat " + CADDYFILE);
        assertTrue(caddyfile.contains("web2.test.local"), caddyfile);
        assertFalse(caddyfile.contains("web.test.local"), caddyfile);
        assertTrue(httpsOnEdge("web2.test.local", "/").contains("Hostname:"));
        assertFalse(httpsBody("web.test.local", "/").contains("Hostname:"), "stara domena i dalje vodi do servisa");
        assertEquals(String.valueOf(192L * 1024 * 1024),
                onEdge("docker inspect -f '{{.HostConfig.Memory}}' web-web-1").strip());
        // stara domena je slobodna (domain_owner ažuriran): novi servis je smije uzeti
        JsonPath p = ok(api().body(create("pozdrav", "web-novi", "web.test.local",
                Map.of("container", "web", "port", 80), head())).post("/api/services/preview"));
        assertFalse(p.getList("warnings.code").contains("DOMAIN_DUPLICATE"), p.prettify());
        p = ok(api().body(create("pozdrav", "web-novi", "web2.test.local",
                Map.of("container", "web", "port", 80), head())).post("/api/services/preview"));
        assertTrue(p.getList("warnings.code").contains("DOMAIN_DUPLICATE"), p.prettify());
    }

    /** 8. Vlastita domena izvan bazne: prihvaćena uz upozorenje za DNS, HTTPS radi (vlastiti site blok). */
    @Test
    @Order(3)
    void customDomainOutsideBaseAcceptedWithWarning() throws Exception {
        JsonPath r = ok(api().body(Map.of("domain", "web.drugi.hr", "expectedHead", head()))
                .put("/api/services/web/settings"));
        assertTrue(r.getBoolean("applied"), r.prettify());
        assertTrue(r.getList("warnings.code").contains("DOMAIN_OUTSIDE_BASE"), r.prettify());
        assertTrue(httpsOnEdge("web.drugi.hr", "/").contains("Hostname:"));
        assertFalse(onEdge("cat " + CADDYFILE).contains("web2.test.local"));
    }

    /**
     * 3. {@code .env} uvoz s duplikatom. Pregled uvoza je u pregledniku ({@code env.ts importPreview}, vitest
     * {@code importHandlesExportQuotesCrlfAndDuplicates}); ovdje: zalijepljeni duplikat koji stigne do API-ja odbija
     * se s {@code ENV_DUPLICATE_KEY} bez commita, a uvoz kakav pregled predlaže (zadnja vrijednost) se primjenjuje.
     */
    @Test
    @Order(4)
    void envImportWithDuplicate() throws Exception {
        JsonPath detail = ok(api().get("/api/services/web"));
        String head = detail.getString("head");
        Map<String, Object> spec = detail.getMap("spec");
        String compose = detail.getString("compose");

        List<Map<String, Object>> pasted = List.of(env("WHOAMI_NAME", "prvi", false),
                env("WHOAMI_NAME", "drugi", false), env("API_TOKEN", "tajna-iz-uvoza-91f2", true));
        Response dup = api().body(save(spec, compose, pasted, head)).put("/api/services/web");
        assertEquals(422, dup.statusCode(), dup.asString());
        assertEquals("ENV_DUPLICATE_KEY", dup.jsonPath().getString("violations[0].code"));
        assertTrue(dup.jsonPath().getString("violations[0].message").contains("WHOAMI_NAME"), dup.asString());
        assertEquals(head, head(), "duplikat je commitan");

        JsonPath saved = ok(api().body(save(spec, compose, List.of(env("WHOAMI_NAME", "drugi", false),
                env("API_TOKEN", "tajna-iz-uvoza-91f2", true)), head)).put("/api/services/web"));
        assertTrue(saved.getBoolean("applied"), saved.prettify());
        assertTrue(httpsOnEdge("web.drugi.hr", "/").contains("Name: drugi"));
        String body = api().get("/api/services/web").asString();
        assertFalse(body.contains("tajna-iz-uvoza-91f2"), "tajna u odgovoru API-ja");
    }

    /**
     * openldap nije ugrađen predložak (LDAP je vanjski): za test se gura u {@code templates/openldap/} repoa, a webhook
     * javlja kontroleru novi commit.
     */
    private void pushOpenldapTemplate() throws Exception {
        Path clone = Path.of(cfg("e2e.tmp")).resolve("openldap-template");
        try (Git g = Git.cloneRepository().setURI(cfg("spaas.repo-url")).setDirectory(clone.toFile()).call()) {
            for (var e : net.slavus.spaas.testsupport.DevTemplates.repoFiles().entrySet()) {
                Path f = clone.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent who = new PersonIdent("E2E", "e2e@test.local");
            g.commit().setMessage("test: predložak openldap").setAuthor(who).setCommitter(who).call();
            g.push().call();
        }
        String secret = ok(api().post("/api/webhook/secret")).getString("secret");
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        given().contentType(ContentType.JSON).header("X-Hub-Signature-256", "sha256=" + hmac(secret, payload))
                .body(payload).post("/api/webhook/git").then().statusCode(202);
        for (int i = 0; i < 60 && !api().get("/api/templates").asString().contains("\"openldap\""); i++) {
            Thread.sleep(500);
        }
    }

    /** 5. Webhook s ispravnim potpisom nakon ručnog pusha: servis je primijenjen. */
    @Test
    @Order(5)
    void webhookAfterManualPushAppliesService() throws Exception {
        String secret = ok(api().post("/api/webhook/secret")).getString("secret");
        Path clone = Path.of(cfg("e2e.tmp")).resolve("push-clone");
        try (Git g = Git.cloneRepository().setURI(cfg("spaas.repo-url")).setDirectory(clone.toFile()).call()) {
            Path compose = clone.resolve("services/web/compose.yml");
            String text = Files.readString(compose);
            Matcher m = Pattern.compile("(?m)^(\\s+)image: traefik/whoami.*$").matcher(text);
            assertTrue(m.find(), text);
            text = text.substring(0, m.end()) + "\n" + m.group(1) + "command: [\"--name\", \"iz-pusha\"]"
                    + text.substring(m.end());
            Files.writeString(compose, text);
            g.add().addFilepattern("services/web/compose.yml").call();
            PersonIdent who = new PersonIdent("Ručni Push", "push@test.local");
            g.commit().setMessage("web: ime iz pusha").setAuthor(who).setCommitter(who).call();
            g.push().call();
        }
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        given().contentType(ContentType.JSON).header("X-Hub-Signature-256", "sha256=" + hmac(secret, payload))
                .body(payload).post("/api/webhook/git").then().statusCode(202);
        assertTrue(httpsOnEdge("web.drugi.hr", "/", "", "Name: iz-pusha").contains("Name: iz-pusha"));
        assertNotNull(ok(api().get("/api/webhook")).get("lastAccepted"));
        JsonPath web = ok(api().get("/api/services/web"));
        assertNull(web.get("drift"), web.prettify());
        assertNull(web.get("unappliedCommit"), web.prettify());
        // bez potpisa: 401, ništa se ne pokreće
        given().contentType(ContentType.JSON).body(payload).post("/api/webhook/git").then().statusCode(401);
    }

    /**
     * 6. Vanjska ruta prema kontejneru izvan spaasa (druga mreža, ne mreže edgea), pa preko vanjskog WG peera čija je
     * konfiguracija složena kao u GUI-ju ({@code lib/routes.ts deviceConfig}); HTTPS kroz Caddy.
     */
    @Test
    @Order(6)
    void externalRoutesDirectAndThroughWireguardPeer() throws Exception {
        String extIp = cfg("e2e.ext-ip");
        JsonPath direct = ok(api().body(route("vanjski.test.local", "http://" + extIp + ":80", "direct", null, true))
                .put("/api/routes/vanjski"));
        assertTrue(direct.getBoolean("applied"), direct.prettify());
        assertTrue(httpsOnEdge("vanjski.test.local", "/").contains("Name: vanjski"));

        // edge dobiva wg0 kao pri pripremi prvog noda (ProvisionSteps); uređaj generira ključ kao preglednik
        assertEquals("10.10.0.1", wireguard.setupNode("gateway", null, "e2e"));
        String peer = cfg("e2e.peer");
        String privateKey = on(peer, "wg genkey").strip();
        String publicKey = on(peer, "printf '%s\\n' '" + privateKey + "' | wg pubkey").strip();
        JsonPath saved = ok(api().body(Map.of("publicKey", publicKey, "subnets", List.of(), "keepalive", 5,
                "expectedHead", head())).put("/api/wg/external/uredaj"));
        assertNull(saved.getString("applyError"), saved.prettify());
        String deviceIp = saved.getString("peer.ip");
        String config = "[Interface]\n"
                + "PrivateKey = " + privateKey + "\n"
                + "Address = " + deviceIp + "/32\n\n"
                + "[Peer]\n"
                + "PublicKey = " + saved.getString("edgePublicKey") + "\n"
                + "Endpoint = " + saved.getString("edgeEndpoint") + ":51820\n"
                + "AllowedIPs = " + saved.getString("edgeIp") + "/32\n"
                + "PersistentKeepalive = 5\n";
        on(peer, "mkdir -p /etc/wireguard && umask 077 && printf '%s' '" + config + "' > /etc/wireguard/wg0.conf"
                + " && wg-quick up wg0");
        docker(Duration.ofSeconds(30), "exec", "-d", peer, "/usr/local/bin/whoami", "--port", "8080", "--name",
                "kroz-wg");
        JsonPath viaWg = ok(api().body(route("krozwg.test.local", "http://" + deviceIp + ":8080", "wg", "uredaj",
                false)).put("/api/routes/krozwg"));
        assertTrue(viaWg.getBoolean("applied"), viaWg.prettify());
        assertTrue(httpsOnEdge("krozwg.test.local", "/").contains("Name: kroz-wg"));

        JsonPath overview = ok(api().get("/api/routes"));
        assertEquals(List.of(), overview.getList("routes.findAll { it.excluded != null }"), overview.prettify());
        assertNotNull(overview.get("peers.find { it.name == 'uredaj' }.handshakeAge"), overview.prettify());
        assertEquals(List.of("krozwg"), overview.getList("peers.find { it.name == 'uredaj' }.usedBy"));
    }

    /**
     * 7. Ručni dio Caddyfilea: neispravna izmjena se odbija s porukom Caddyja; jednostavan {@code reverse_proxy}
     * blok se pretvara u vanjsku rutu i i dalje radi.
     */
    @Test
    @Order(7)
    void manualCaddyfileValidatedAndConvertedToRoute() throws Exception {
        String extIp = cfg("e2e.ext-ip");
        JsonPath view = ok(api().get("/api/caddy/manual"));
        String invalid = "rucno.test.local {\n\ttls internal\n\treverse_proxy " + extIp + ":80 {\n"
                + "\t\tnepostojeca_direktiva 1\n\t}\n}\n";
        Response bad = api().body(Map.of("text", invalid, "expectedHead", view.getString("head")))
                .put("/api/caddy/manual");
        assertEquals(422, bad.statusCode(), bad.asString());
        assertEquals("CADDYFILE_INVALID", bad.jsonPath().getString("violations[0].code"), bad.asString());
        assertTrue(bad.jsonPath().getString("violations[0].message").contains("nepostojeca_direktiva"),
                bad.asString());
        assertEquals(view.getString("head"), head(), "neispravan ručni dio je commitan");
        assertFalse(onEdge("cat " + CADDYFILE).contains("rucno.test.local"));

        String valid = "rucno.test.local {\n\ttls internal\n\treverse_proxy " + extIp + ":80\n}\n";
        JsonPath saved = ok(api().body(Map.of("text", valid, "expectedHead", head())).put("/api/caddy/manual"));
        assertNull(saved.getString("applyError"), saved.prettify());
        assertTrue(httpsOnEdge("rucno.test.local", "/").contains("Name: vanjski"));

        view = ok(api().get("/api/caddy/manual"));
        int index = view.getList("blocks.addresses").indexOf(List.of("rucno.test.local"));
        assertTrue(index >= 0, view.prettify());
        JsonPath converted = ok(api().body(Map.of("to", "route", "name", "rucno", "via", "direct",
                "allowPrivate", true, "expectedHead", view.getString("head"), "acceptDropped", false,
                "expectedBlock", view.getString("blocks[" + index + "].sha256")))
                .post("/api/caddy/manual/blocks/" + index + "/convert"));
        assertNull(converted.getString("applyError"), converted.prettify());
        assertFalse(ok(api().get("/api/caddy/manual")).getString("text").contains("rucno.test.local"));
        assertEquals("rucno.test.local", ok(api().get("/api/routes/rucno")).getString("domain"));
        assertTrue(httpsOnEdge("rucno.test.local", "/").contains("Name: vanjski"));
    }

    /**
     * 9. L4: OpenLDAP (predložak samo za razvoj i testove, gurnut u repo) izvana kao LDAPS na edgeu ({@code tls terminate}, {@code ldapsearch -H
     * ldaps://…} s druge strane mreže); TCP ruta prema vanjskom kontejneru.
     */
    @Test
    @Order(8)
    void l4LdapsAndTcpRoute() throws Exception {
        pushOpenldapTemplate();
        JsonPath created = ok(api().body(create("openldap", "ldap", null, null, head())).post("/api/services"));
        assertTrue(created.getBoolean("applied"), created.prettify());
        assertEquals("ok", awaitJob(created.getString("jobId")).get("status"));
        String password = created.getString("credentials.find { it.key == 'LDAP_INIT_ROOT_USER_PW' }.value");
        assertNotNull(password, created.prettify());

        Map<String, Object> l4 = new LinkedHashMap<>();
        l4.put("port", 636);
        l4.put("protocol", "tcp");
        l4.put("container", "ldap");
        l4.put("containerPort", 389);
        l4.put("tls", "terminate");
        l4.put("sni", "ldap.test.local");
        JsonPath r = ok(api().body(Map.of("l4", List.of(l4), "expectedHead", head()))
                .put("/api/services/ldap/settings"));
        assertTrue(r.getBoolean("applied"), r.prettify());

        String edgeIp = cfg("e2e.edge-ip");
        Out search = null;
        for (int i = 0; i < 20; i++) {
            search = docker(Duration.ofSeconds(60), "run", "--rm", "--network", cfg("e2e.network"),
                    "--add-host", "ldap.test.local:" + edgeIp, "-e", "LDAPTLS_REQCERT=never", "-e", "PW=" + password,
                    "--entrypoint", "sh", OPENLDAP, "-c", "printf %s \"$PW\" | ldapsearch -x -H"
                            + " ldaps://ldap.test.local:636 -D uid=admin,dc=test,dc=local -y /dev/stdin"
                            + " -b dc=test,dc=local -s base");
            if (search.code() == 0) break;
            Thread.sleep(3000);
        }
        assertEquals(0, search.code(), search.out());
        assertTrue(search.out().contains("dn: dc=test,dc=local"), search.out());

        Map<String, Object> tcp = route(null, cfg("e2e.ext-ip") + ":80", "direct", null, true);
        tcp.put("kind", "tcp");
        tcp.put("listen", 7000);
        tcp.put("tls", "none");
        JsonPath saved = ok(api().body(tcp).put("/api/routes/tcpvanjski"));
        assertNull(saved.getString("applyError"), saved.prettify());
        String body = "";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        for (int i = 0; i < 20 && !body.contains("Name: vanjski"); i++) {
            try {
                body = http.send(HttpRequest.newBuilder(URI.create("http://" + edgeIp + ":7000/"))
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString()).body();
            } catch (IOException e) {
                body = e.toString();
                Thread.sleep(2000);
            }
        }
        assertTrue(body.contains("Name: vanjski"), body);
        JsonPath overview = ok(api().get("/api/routes"));
        assertTrue(overview.getList("l4.key").containsAll(List.of("636/tcp", "7000/tcp")), overview.prettify());
    }

    /**
     * 4. Brisanje uz namjerno srušen restic cilj (krive vjerodajnice noda): ništa nije obrisano. Nakon popravka
     * brisanje uspije, {@code _data} je premješten, a završna snimka postoji.
     */
    @Test
    @Order(9)
    void deleteRefusedWhileOffsiteBrokenThenSucceeds() throws Exception {
        nodeCredentials("kriva-lozinka");
        Map<String, String> failed = awaitJob(ok(api().body(Map.of("confirmName", "s3")).delete("/api/services/s3"))
                .getString("jobId"));
        assertEquals("failed", failed.get("status"), failed.get("log"));
        assertTrue(failed.get("log").contains("ništa nije obrisano"), failed.get("log"));
        ok(api().get("/api/services/s3"));
        assertEquals("true", onEdge("docker inspect -f '{{.State.Running}}' s3-garage-1").strip());
        assertTrue(onEdge("ls " + BASE + "/s3/_data").contains("data"));
        assertEquals("", onEdge("ls -d /backups/s3/final-* 2>/dev/null; true").strip());

        nodeCredentials(NODE_REST_PASSWORD);
        Map<String, String> deleted = awaitJob(ok(api().body(Map.of("confirmName", "s3"))
                .delete("/api/services/s3")).getString("jobId"));
        assertEquals("ok", deleted.get("status"), deleted.get("log"));
        api().get("/api/services/s3").then().statusCode(404);
        assertEquals("", onEdge("docker ps -aq --filter label=com.docker.compose.project=s3").strip());
        assertEquals("", onEdge("ls -d " + BASE + "/s3/_data 2>/dev/null; true").strip());
        String moved = onEdge("ls -d /backups/s3/final-*-data").strip();
        assertTrue(onEdge("ls " + moved).contains("data"), moved);
        String finalSnap = onEdge("ls -d /backups/s3/2*T*Z/.keep-until").strip();
        assertFalse(finalSnap.isEmpty());
        JsonPath gone = ok(api().get("/api/backups/deleted"));
        assertTrue(gone.getList("service").contains("s3"), gone.prettify());
        assertTrue(finalSnap.contains(gone.getString("find { it.service == 's3' }.finalTs").replaceAll("[-:]", "")),
                gone.prettify() + " / " + finalSnap);
    }

    // ---------------------------------------------------------------- koraci

    /** Offsite cilj rest-server, vjerodajnice noda i administratora (kao stranica Backupi). */
    private static void backupTarget() {
        JsonPath t = ok(api().body(Map.of("url", cfg("e2e.rest-url"), "offsiteInCluster", false))
                .put("/api/backup/target"));
        awaitOk(t.getString("jobId"));
        ok(api().body(Map.of("env", Map.of("RESTIC_REST_USERNAME", ADMIN_REST_USER,
                "RESTIC_REST_PASSWORD", ADMIN_REST_PASSWORD))).put("/api/backup/admin-credentials"));
        nodeCredentials(NODE_REST_PASSWORD);
    }

    private static void nodeCredentials(String password) {
        JsonPath r = ok(api().body(Map.of("env", Map.of("RESTIC_REST_USERNAME", NODE_REST_USER,
                "RESTIC_REST_PASSWORD", password))).put("/api/nodes/gateway/backup-credentials"));
        awaitOk(r.getString("jobId"));
    }

    private static Map<String, Object> create(String template, String name, String domain,
            Map<String, Object> expose, String head) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("template", template);
        m.put("name", name);
        m.put("node", "gateway");
        m.put("domain", domain);
        m.put("expose", expose);
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", head);
        return m;
    }

    private static Map<String, Object> route(String domain, String upstream, String via, String peer,
            boolean allowPrivate) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", domain);
        m.put("upstream", upstream);
        m.put("via", via);
        m.put("peer", peer);
        m.put("allowPrivate", allowPrivate);
        m.put("expectedHead", head());
        return m;
    }

    private static Map<String, Object> env(String key, String value, boolean secret) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("value", value);
        m.put("secret", secret);
        return m;
    }

    private static Map<String, Object> save(Map<String, Object> spec, String compose, List<Map<String, Object>> env,
            String head) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("spec", spec);
        m.put("compose", compose);
        m.put("env", env);
        m.put("message", "web: uvoz .env");
        m.put("apply", true);
        m.put("expectedHead", head);
        return m;
    }

    /** Lokalni git repo kataloga s jednim stabilnim predloškom ({@code pozdrav}) i tagom {@code v1}. */
    private static Path catalogRepo() throws Exception {
        Path dir = Path.of(cfg("e2e.tmp")).resolve("katalog");
        String tpl = """
                name: Pozdrav
                description: Testni web servis iz lokalnog kataloga
                expose:
                  container: web
                  port: 80
                backup:
                  mode: online
                """;
        String compose = """
                services:
                  web:
                    image: %s
                    env_file: .env
                    restart: unless-stopped
                    networks: [internal, spaas-network]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.5", memory: 128M}
                networks:
                  internal: {}
                  spaas-network:
                    external: true
                """.formatted(WHOAMI);
        String index = """
                name: e2e-katalog
                version: 1
                entries:
                  - id: pozdrav
                    version: 1.0.0
                    status: stable
                    path: templates/pozdrav
                    sha256:
                      template.yml: %s
                      compose.yml: %s
                """.formatted(sha256(tpl), sha256(compose));
        Files.createDirectories(dir.resolve("templates/pozdrav"));
        Files.writeString(dir.resolve("templates/pozdrav/template.yml"), tpl);
        Files.writeString(dir.resolve("templates/pozdrav/compose.yml"), compose);
        Files.writeString(dir.resolve("index.yml"), index);
        try (Git g = Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call()) {
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("katalog", "katalog@test.local");
            g.commit().setMessage("katalog v1").setAuthor(who).setCommitter(who).call();
            g.tag().setName("v1").setAnnotated(true).setMessage("v1").setSigned(false).setTagger(who).call();
        }
        return dir;
    }

    // ---------------------------------------------------------------- pomoćno

    private static RequestSpecification api() {
        if (session == null) {
            session = given().contentType(ContentType.JSON)
                    .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                    .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
        }
        return given().cookie("spaas_session", session).contentType(ContentType.JSON);
    }

    private static JsonPath ok(Response r) {
        assertEquals(200, r.statusCode(), r.asString());
        return r.jsonPath();
    }

    private static String head() {
        return ok(api().get("/api/head")).getString("head");
    }

    /** Čeka posao; vraća status, log i imena koraka (redom, po jedno u retku). */
    private static Map<String, String> awaitJob(String id) {
        assertNotNull(id, "posao nije pokrenut");
        long deadline = System.nanoTime() + JOB_TIMEOUT.toNanos();
        JsonPath j;
        do {
            j = ok(api().get("/api/jobs/" + id));
            if (!"running".equals(j.getString("status"))) {
                List<String> steps = j.getList("steps.name");
                return Map.of("status", j.getString("status"), "log", j.prettify(),
                        "steps", String.join("\n", steps));
            }
            sleep(2000);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("posao " + id + " nije završio: " + j.prettify());
    }

    private static void awaitOk(String id) {
        Map<String, String> j = awaitJob(id);
        assertEquals("ok", j.get("status"), j.get("log"));
    }

    /** Elementi s danim podnizovima postoje i idu tim redom. */
    private static void assertInOrder(List<String> items, String... parts) {
        int at = -1;
        for (String part : parts) {
            int found = -1;
            for (int i = at + 1; i < items.size(); i++) {
                if (items.get(i).toLowerCase().contains(part.toLowerCase())) {
                    found = i;
                    break;
                }
            }
            assertTrue(found > at, "'" + part + "' nije nakon prethodnog koraka: " + items);
            at = found;
        }
    }

    /** Potpune lokalne snimke servisa (s manifest.json). */
    private static List<String> snapshots(String svc) throws Exception {
        String out = onEdge("cd /backups/" + svc + " && for d in 2*T*Z; do [ -f \"$d/manifest.json\" ] && echo \"$d\";"
                + " done; true");
        return out.lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    private static String httpsOnEdge(String host, String path) throws Exception {
        return httpsOnEdge(host, path, "", null);
    }

    private static String httpsOnEdge(String host, String path, String curlArgs) throws Exception {
        return httpsOnEdge(host, path, curlArgs, null);
    }

    /** Tijelo HTTPS odgovora kroz Caddy na edgeu; čeka 200 (i {@code expect} u tijelu, ako je zadan). */
    private static String httpsOnEdge(String host, String path, String curlArgs, String expect) throws Exception {
        String cmd = "curl -sk --max-time 10 -w '\\n%{http_code}'" + curlArgs + " --resolve " + host
                + ":443:127.0.0.1 https://" + host + path;
        String last = "";
        for (int i = 0; i < 45; i++) {
            Out r = edge(cmd);
            last = r.out();
            int nl = r.out().lastIndexOf('\n');
            if (nl >= 0 && r.out().substring(nl + 1).strip().equals("200")) {
                String body = r.out().substring(0, nl);
                if (expect == null || body.contains(expect)) return body;
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("https://" + host + path + " nije vratio 200" + (expect == null ? "" : " s " + expect)
                + ": " + last);
    }

    /** Tijelo bez čekanja (za domenu koja više ne smije voditi do servisa). */
    private static String httpsBody(String host, String path) throws Exception {
        return edge("curl -sk --max-time 10 --resolve " + host + ":443:127.0.0.1 https://" + host + path).out();
    }

    private static String onEdge(String cmd) throws Exception {
        return on(cfg("e2e.edge"), cmd);
    }

    private static Out edge(String cmd) {
        return docker(Duration.ofMinutes(5), "exec", cfg("e2e.edge"), "sh", "-c", cmd);
    }

    private static String on(String container, String cmd) {
        Out r = docker(Duration.ofMinutes(5), "exec", container, "sh", "-c", cmd);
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

    private static String find(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        assertTrue(m.find(), regex + " nije u: " + text);
        return m.group(1);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hmac(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException(e));
        }
    }
}
