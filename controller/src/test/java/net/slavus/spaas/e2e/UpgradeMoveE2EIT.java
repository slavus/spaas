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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.templates.FileCatalogService;
import net.slavus.spaas.upgrade.KeptDirs;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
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
 * Nadogradnja, premještanje i drift kroz REST API koji koristi GUI, na pravom kontroleru (Quarkus u ovom JVM-u) i dva
 * prava dind noda s WireGuardom ({@code src/test/docker/node/Dockerfile.wg}): {@code edge} (init klastera, pravi
 * {@code spaas/caddy} s {@code tls internal}) i {@code n2} (dodan kroz {@code POST /api/nodes} kao postojeći node).
 * {@code restic/rest-server} je offsite cilj (korisnici za oba noda, administratora i čitača), a lokalni
 * {@code registry:2.8.3} je jedini registry: test na njega s računala pusha {@code e2e/whoami} (više tagova, uključujući
 * {@code 2.1-broken} koji se ne može pokrenuti) i {@code library/postgres:15-alpine}/{@code 16-alpine}. Nodeovi ga
 * vide kao {@code --insecure-registry} ({@code DOCKERD_ARGS}), a {@code cluster.yml} kao {@code insecure: true}.
 *
 * <p>Testovi idu redom i dijele stanje klastera: otkrivanje tagova, nadogradnja s backupom, neuspjela nadogradnja s
 * povratkom, „Vrati na stanje prije“, Postgres 15 → 16 i povratak, premještanje na {@code n2}, drift {@code .env},
 * Caddyfilea i noda.
 */
@QuarkusTest
@TestProfile(UpgradeMoveE2EIT.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class UpgradeMoveE2EIT {

    static final String BASE = "/apps";
    static final String CADDYFILE = BASE + "/caddy/conf/Caddyfile";
    static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    static final String WHOAMI = "traefik/whoami:v1.11.0";
    static final String REST_IMAGE = "restic/rest-server:0.13.0";
    static final String REGISTRY_IMAGE = "registry:2.8.3";
    static final List<String> POSTGRES = List.of("postgres:15-alpine", "postgres:16-alpine");
    /** Mreža testa: neobična podmreža da se ne preklapa s mrežama dinda, hosta ni ostalih E2E testova. */
    static final String SUBNET = "10.213.63.0/24";
    static final String ADMIN_REST_USER = "spaas-admin";
    static final String ADMIN_REST_PASSWORD = "rest-admin-tajna-4c7e19ab";
    static final String READER_REST_USER = "spaas-reader";
    static final String READER_REST_PASSWORD = "rest-reader-tajna-93d0b6e2";
    static final String DOMAIN = "app.test.local";
    static final String PG_PASSWORD = "pg-tajna-5be1c08d";

    /** Profil: kontroler nad stanjem koje je pripremio {@link Env}. */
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
     * Okruženje prije pokretanja kontrolera: mreža, rest-server, registry (napunjen s računala), edge i n2 (dind s
     * {@code --insecure-registry}), init klastera i Caddy na edgeu. Testu daje samo nizove kroz konfiguraciju.
     */
    public static class Env implements QuarkusTestResourceLifecycleManager {
        private Network network;
        private Path tmp;
        private final List<GenericContainer<?>> containers = new ArrayList<>();
        private final List<String> hostTags = new ArrayList<>();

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
            tmp = Files.createTempDirectory("spaas-e2e-upgrade");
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
                            "touch \"$PASSWORD_FILE\" && create_user " + restUser("gateway") + " " + restPassword("gateway")
                                    + " && create_user " + restUser("n2") + " " + restPassword("n2")
                                    + " && create_user " + ADMIN_REST_USER + " " + ADMIN_REST_PASSWORD
                                    + " && create_user " + READER_REST_USER + " " + READER_REST_PASSWORD
                                    + " && exec /entrypoint.sh"))
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));
            GenericContainer<?> registry = new GenericContainer<>(REGISTRY_IMAGE)
                    .withNetwork(network)
                    .withExposedPorts(5000)
                    .waitingFor(Wait.forHttp("/v2/").forPort(5000).withStartupTimeout(Duration.ofMinutes(1)));
            containers.addAll(List.of(rest, registry));
            Startables.deepStart(rest, registry).join();
            String reg = ip(registry) + ":5000";
            fillRegistry("localhost:" + registry.getMappedPort(5000));

            var wgImage = new ImageFromDockerfile("spaas-e2e-wg-node", false)
                    .withFileFromPath(".", Path.of("src/test/docker/node"))
                    .withDockerfilePath("Dockerfile.wg");
            String authorized = SshKeys.publicOpenSsh(sshKey);
            GenericContainer<?> edge = wgNode(wgImage, authorized, reg);
            GenericContainer<?> n2 = wgNode(wgImage, authorized, reg);
            containers.addAll(List.of(edge, n2));
            Startables.deepStart(edge, n2).join();
            loadImages(tmp, edge, n2);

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
            cfg.put("e2e.edge", edge.getContainerId());
            cfg.put("e2e.n2", n2.getContainerId());
            cfg.put("e2e.n2-ip", ip(n2));
            cfg.put("e2e.registry", reg);
            cfg.put("e2e.rest-url", "rest:http://" + ip(rest) + ":8000/");
            return cfg;
        }

        private GenericContainer<?> wgNode(ImageFromDockerfile image, String authorized, String registry) {
            return new GenericContainer<>(image)
                    .withNetwork(network)
                    .withPrivilegedMode(true)
                    .withEnv("AUTHORIZED_KEY", authorized)
                    .withEnv("DOCKERD_ARGS", "--insecure-registry=" + registry)
                    .withExposedPorts(22)
                    .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));
        }

        /**
         * Registry s računala: {@code e2e/whoami} 1.0, 1.1, 2.0, 1.1-alpine (isti image pretagiran) i 2.1-broken
         * ({@code ENTRYPOINT ["false"]}), te {@code library/postgres} 15-alpine i 16-alpine. Lokalni tagovi
         * {@code localhost:<port>/…} brišu se nakon pusha.
         */
        private void fillRegistry(String push) throws Exception {
            for (String img : List.of(WHOAMI, POSTGRES.get(0), POSTGRES.get(1))) {
                if (host(60, "docker", "image", "inspect", img).code() != 0) {
                    check(host(900, "docker", "pull", "-q", img), "pull " + img);
                }
            }
            for (String tag : List.of("1.0", "1.1", "2.0", "1.1-alpine")) {
                pushAs(WHOAMI, push + "/e2e/whoami:" + tag);
            }
            Path ctx = tmp.resolve("broken");
            Files.createDirectories(ctx);
            Files.writeString(ctx.resolve("Dockerfile"), "FROM " + WHOAMI + "\nENTRYPOINT [\"false\"]\n");
            String broken = push + "/e2e/whoami:2.1-broken";
            check(host(300, "docker", "build", "-q", "-t", broken, ctx.toString()), "build " + broken);
            hostTags.add(broken);
            check(host(300, "docker", "push", "-q", broken), "push " + broken);
            for (String pg : POSTGRES) {
                pushAs(pg, push + "/library/" + pg);
            }
            untagHost();
        }

        private void pushAs(String img, String target) throws Exception {
            check(host(60, "docker", "tag", img, target), "tag " + target);
            hostTags.add(target);
            check(host(600, "docker", "push", "-q", target), "push " + target);
        }

        private void untagHost() throws Exception {
            for (String t : hostTags) {
                host(60, "docker", "rmi", t);
            }
            hostTags.clear();
        }

        /** {@code spaas/node} na oba noda, {@code spaas/caddy} na edge (docker save/load, bez registryja). */
        private static void loadImages(Path tmp, GenericContainer<?> edge, GenericContainer<?> n2) throws Exception {
            for (String img : List.of(SpaasImages.node(), SpaasImages.caddy())) {
                if (host(60, "docker", "image", "inspect", img).code() != 0) {
                    String ctx = img.equals(SpaasImages.node()) ? "../images/node" : "../images/caddy";
                    check(host(1200, "docker", "build", "--network", "host", "-t", img, ctx), "build " + img);
                }
            }
            Path tar = tmp.resolve("images.tar");
            check(host(600, "docker", "save", "-o", tar.toString(), SpaasImages.node(), SpaasImages.caddy()),
                    "docker save");
            for (GenericContainer<?> c : List.of(edge, n2)) {
                c.copyFileToContainer(MountableFile.forHostPath(tar), "/root/images.tar");
                var r = c.execInContainer("sh", "-c", "docker load -q -i /root/images.tar && rm -f /root/images.tar");
                if (r.getExitCode() != 0) throw new IllegalStateException("docker load: " + r.getStderr());
            }
            Files.delete(tar);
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
            try {
                untagHost();
            } catch (Exception e) {
                // lokalni tagovi ostaju; ne utječu na ostale testove
            }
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

    @Inject
    DriftService drift;

    @Inject
    KeptDirs keptDirs;

    @Inject
    ApplyState applyState;

    private static String session;
    /** Commit nadogradnje iz koraka 2 (za „Vrati na stanje prije“ u koraku 4). */
    private static String upgradeCommit;

    /**
     * 1. Klaster (offsite, vjerodajnice, WireGuard, n2, insecure registry), servis {@code app} s
     * {@code <reg>/e2e/whoami:1.0}, pa tagovi iz lokalnog registryja: nude se 1.1 i 2.0, a ne druga obitelj sufiksa.
     */
    @Test
    @Order(1)
    void tagDiscoveryFromLocalRegistry() throws Exception {
        cluster();
        JsonPath created = ok(api().body(create("app", "gateway", DOMAIN, Map.of("container", "app", "port", 80),
                appCompose("1.0"), List.of(env("WHOAMI_NAME", "aplikacija", false)))).post("/api/services"));
        assertTrue(created.getBoolean("applied"), created.prettify());
        awaitOk(created.getString("jobId"));
        assertTrue(httpsOnEdge("/").contains("Name: aplikacija"));

        JsonPath options = refreshTags("app");
        List<String> newer = options.getList("containers.find { it.container == 'app' }.newer.tag");
        assertEquals(Set.of("1.1", "2.0"), Set.copyOf(newer), options.prettify());
        assertEquals("1.0", options.getString("containers.find { it.container == 'app' }.currentTag"));
        JsonPath list = ok(api().get("/api/services"));
        assertEquals("2.0", list.getString("find { it.name == 'app' }.upgrade.tag"), list.prettify());
        assertEquals("MAJOR", list.getString("find { it.name == 'app' }.upgrade.kind"), list.prettify());
    }

    /**
     * 2. Nadogradnja na 1.1 uz backup prije: koraci redom, zauzetost i aktivni posao dok traje, image i HTTPS nakon,
     * traileri commita, snimka s povodom i starim imageom, bez drifta.
     */
    @Test
    @Order(2)
    void upgradeWithBackupBeforeAndLiveSteps() throws Exception {
        JsonPath plan = ok(api().body(upgrade("app", "1.1", true, null)).post("/api/services/app/upgrade/plan"));
        assertTrue(plan.getBoolean("backupBefore"), plan.prettify());
        assertFalse(plan.getBoolean("pgMajor"));
        assertTrue(plan.getString("composeDiff").contains("whoami:1.1"), plan.prettify());

        String jobId = ok(api().body(upgrade("app", "1.1", true, head())).post("/api/services/app/upgrade"))
                .getString("jobId");
        JsonPath during = ok(api().get("/api/services/app"));
        assertNotNull(during.getString("busy"), during.prettify());
        assertEquals(jobId, during.getString("activeJob.id"), during.prettify());

        Map<String, String> job = awaitJob(jobId);
        assertEquals("ok", job.get("status"), job.get("log"));
        assertInOrder(List.of(job.get("steps").split("\n")), "backup", "Dohvat imagea", "Pokretanje app",
                "Pokretanje ostalih", "HTTPS", "Commit");
        assertNull(ok(api().get("/api/services/app")).getString("busy"));

        assertTrue(onEdge("docker inspect -f '{{.Config.Image}}' app-app-1").strip().endsWith("/e2e/whoami:1.1"));
        assertTrue(httpsOnEdge("/").contains("Name: aplikacija"));
        JsonPath last = ok(api().get("/api/history?service=app&limit=1"));
        upgradeCommit = last.getString("commits[0].id");
        String backupTs = last.getString("commits[0].backupTs");
        assertNotNull(backupTs, last.prettify());
        assertEquals("app", last.getString("commits[0].upgrade.container"), last.prettify());
        assertEquals("1.0", last.getString("commits[0].upgrade.from"));
        assertEquals("1.1", last.getString("commits[0].upgrade.to"));

        JsonPath snaps = ok(api().get("/api/services/app/backups"));
        assertTrue(snaps.getString("find { it.reason == 'upgrade' }.images.app").endsWith("/e2e/whoami:1.0"),
                snaps.prettify());
        assertNoDrift();
    }

    /**
     * 3. Nadogradnja na {@code 2.1-broken} (nije među novijima, ali je u predmemoriji tagova): posao se vraća, kontejner
     * radi na 1.1, HEAD je nepromijenjen i nema drifta.
     */
    @Test
    @Order(3)
    void failedUpgradeRollsBack() throws Exception {
        String head = head();
        Map<String, String> job = awaitJob(ok(api().body(upgrade("app", "2.1-broken", true, head))
                .post("/api/services/app/upgrade")).getString("jobId"));
        assertEquals("rolled-back", job.get("status"), job.get("log"));
        assertEquals(head, head(), "neuspjela nadogradnja je commitana");
        assertTrue(onEdge("docker inspect -f '{{.Config.Image}}' app-app-1").strip().endsWith("/e2e/whoami:1.1"));
        assertEquals("true", onEdge("docker inspect -f '{{.State.Running}}' app-app-1").strip());
        assertTrue(httpsOnEdge("/").contains("Name: aplikacija"));
        assertTrue(onEdge("cat " + BASE + "/app/compose.yml").contains("/e2e/whoami:1.1"));
        assertNoDrift();
    }

    /** 4. „Vrati na stanje prije“ za commit nadogradnje: image 1.0, a datoteka zapisana poslije nestaje. */
    @Test
    @Order(4)
    void historyRollbackToStateBefore() throws Exception {
        assertNotNull(upgradeCommit, "korak 2 nije zapamtio commit");
        onEdge("printf 'poslije\\n' > " + BASE + "/app/_data/web/poslije.txt");
        JsonPath plan = ok(api().get("/api/history/" + upgradeCommit + "/rollback"));
        assertEquals("restore", plan.getString("method"), plan.prettify());
        assertEquals(List.of(), plan.getList("laterCommits"), plan.prettify());

        Map<String, String> job = awaitJob(ok(api().body(Map.of("confirmName", "app"))
                .post("/api/history/" + upgradeCommit + "/rollback")).getString("jobId"));
        assertEquals("ok", job.get("status"), job.get("log"));
        assertTrue(onEdge("docker inspect -f '{{.Config.Image}}' app-app-1").strip().endsWith("/e2e/whoami:1.0"));
        assertEquals("", onEdge("ls " + BASE + "/app/_data/web/poslije.txt 2>/dev/null; true").strip());
        assertTrue(httpsOnEdge("/").contains("Name: aplikacija"));
        JsonPath last = ok(api().get("/api/history?service=app&limit=1"));
        assertNotNull(last.getString("commits[0].rollbackTs"), last.prettify());
        assertNoDrift();
    }

    /**
     * 5. Postgres 15 → 16: plan s procjenom zastoja i obaveznim backupom, md5 lozinka odbija nadogradnju bez promjene,
     * zatim nadogradnja (redak ostaje, stari direktorij u {@code _old/} 7 dana) i povratak kroz stari direktorij.
     */
    @Test
    @Order(5)
    void postgresMajorUpgradeKeepsOldDir() throws Exception {
        JsonPath created = ok(api().body(create("db", "gateway", null, null, dbCompose("15-alpine"),
                List.of(env("POSTGRES_PASSWORD", PG_PASSWORD, true)))).post("/api/services"));
        assertTrue(created.getBoolean("applied"), created.prettify());
        awaitOk(created.getString("jobId"));
        psql("CREATE TABLE zapis (tekst text); INSERT INTO zapis VALUES ('redak iz 15')");
        // stara md5 lozinka: nova glavna verzija koristi scram, pa se nadogradnja odbija prije ikakvog premještanja
        psql("SET password_encryption = 'md5'; CREATE ROLE stari LOGIN PASSWORD 'stara-lozinka'");

        JsonPath options = refreshTags("db");
        assertTrue(options.getList("containers.find { it.container == 'db' }.newer.tag").contains("16-alpine"),
                options.prettify());
        JsonPath plan = ok(api().body(upgrade("db", "16-alpine", false, null)).post("/api/services/db/upgrade/plan"));
        assertTrue(plan.getBoolean("pgMajor"), plan.prettify());
        assertTrue(plan.getBoolean("backupForced"), plan.prettify());
        assertTrue(plan.getInt("downtimeMinutes") >= 1, plan.prettify());
        assertTrue(plan.getList("warnings.code").contains("PG_MD5_PASSWORDS"), plan.prettify());

        String head = head();
        Map<String, String> refused = awaitJob(ok(api().body(upgrade("db", "16-alpine", true, head))
                .post("/api/services/db/upgrade")).getString("jobId"));
        assertEquals("failed", refused.get("status"), refused.get("log"));
        assertTrue(refused.get("log").contains("md5"), refused.get("log"));
        assertEquals(head, head());
        assertTrue(psql("SHOW server_version").startsWith("15"));
        assertEquals("", onEdge("ls -d " + BASE + "/db/_old/pg.* 2>/dev/null; true").strip());
        JsonPath detail = ok(api().get("/api/services/db"));
        assertEquals("aborted", detail.getString("lastUpgrade.state"), detail.prettify());

        psql("DROP ROLE stari");
        Map<String, String> job = awaitJob(ok(api().body(upgrade("db", "16-alpine", true, head()))
                .post("/api/services/db/upgrade")).getString("jobId"));
        assertEquals("ok", job.get("status"), job.get("log"));
        assertTrue(psql("SHOW server_version").startsWith("16"), job.get("log"));
        assertEquals("redak iz 15", psql("SELECT tekst FROM zapis"));
        String old = onEdge("ls -d " + BASE + "/db/_old/pg.15-*").strip();
        assertFalse(old.isEmpty());
        LocalDate until = keptDirs.list("db").stream().filter(e -> e.path().equals(old)).findFirst()
                .orElseThrow(() -> new AssertionError("nema kept_dir za " + old + ": " + keptDirs.list("db")))
                .until();
        assertEquals(keptDirs.today().plusDays(7), until);

        JsonPath last = ok(api().get("/api/history?service=db&limit=1"));
        String commit = last.getString("commits[0].id");
        assertTrue(last.getBoolean("commits[0].upgrade.pgMajor"), last.prettify());
        JsonPath rb = ok(api().get("/api/history/" + commit + "/rollback"));
        assertEquals("kept-dir", rb.getString("method"), rb.prettify());
        Map<String, String> back = awaitJob(ok(api().body(Map.of("confirmName", "db"))
                .post("/api/history/" + commit + "/rollback")).getString("jobId"));
        assertEquals("ok", back.get("status"), back.get("log"));
        assertTrue(psql("SHOW server_version").startsWith("15"), back.get("log"));
        assertEquals("redak iz 15", psql("SELECT tekst FROM zapis"));
        assertTrue(onEdge("cat " + BASE + "/db/compose.yml").contains("postgres:15-alpine"));
        assertNoDrift();
    }

    /**
     * 6. Premještanje {@code app} na {@code n2} preko offsite cilja (ključ za čitanje): HTTPS kroz edge ide do n2,
     * podaci su na cilju, izvor je u {@code .spaas-moved}, skripta backupa je samo na n2, a {@code app.yml} ima
     * {@code node: n2} i {@code hostPort}.
     */
    @Test
    @Order(6)
    void moveToSecondNode() throws Exception {
        onEdge("printf 'oznaka podataka\\n' > " + BASE + "/app/_data/web/oznaka.txt");
        JsonPath options = ok(api().get("/api/services/app/move"));
        assertTrue(options.getBoolean("candidates.find { it.node == 'n2' }.fits"), options.prettify());
        assertNotNull(options.get("downtimeSeconds"), options.prettify());
        assertEquals(List.of(), options.getList("problems"), options.prettify());

        Map<String, String> job = awaitJob(ok(api().body(Map.of("node", "n2", "confirmName", "app"))
                .post("/api/services/app/move")).getString("jobId"));
        assertEquals("ok", job.get("status"), job.get("log"));
        assertFalse(job.get("log").contains(ADMIN_REST_PASSWORD), "administratorska lozinka u logu posla");

        String hostname = onN2("docker inspect -f '{{.Config.Hostname}}' app-app-1").strip();
        assertTrue(httpsOnEdge("/").contains("Hostname: " + hostname), "odgovor nije s n2");
        // whoami ne poslužuje datoteke: podaci se provjeravaju na disku cilja
        assertEquals("oznaka podataka\n", onN2("cat " + BASE + "/app/_data/web/oznaka.txt"));
        assertEquals("", onEdge("docker ps -aq --filter label=com.docker.compose.project=app").strip());
        assertFalse(onEdge("ls -d " + BASE + "/.spaas-moved/app-*").strip().isEmpty());
        assertEquals("", onEdge("ls " + BASE + "/app 2>/dev/null; true").strip());
        onN2("test -f /etc/spaas/backup/app.sh");
        assertEquals("", onEdge("ls /etc/spaas/backup/app.sh 2>/dev/null; true").strip());

        JsonPath detail = ok(api().get("/api/services/app"));
        assertEquals("n2", detail.getString("spec.node"), detail.prettify());
        assertNotNull(detail.get("spec.hostPort"), detail.prettify());
        assertTrue(detail.getString("appYml").contains("node: n2"), detail.getString("appYml"));
        assertTrue(detail.getString("appYml").contains("hostPort"), detail.getString("appYml"));
        assertTrue(onEdge("cat " + CADDYFILE).contains("10.10.0.2:" + detail.getInt("spec.hostPort")));
        assertNoDrift();
    }

    /**
     * 7. Ručna izmjena {@code .env} i {@code compose.yml} na n2: drift s obje datoteke bez vrijednosti; prihvaća se
     * samo {@code .env} (commit samo {@code .env.age}), a compose se zatim pregazi.
     */
    @Test
    @Order(7)
    void envDriftAcceptOnlyEnv() throws Exception {
        String value = "rucna-vrijednost-71c3";
        onN2("printf 'RUCNI_KLJUC=" + value + "\\n' >> " + BASE + "/app/.env && printf '# ručni komentar\\n' >> "
                + BASE + "/app/compose.yml");
        Drift d = only(drift.check(), Drift.SERVICE, "app");
        assertEquals(List.of("compose.yml", ".env"), d.files(), d.diff());
        assertFalse(d.diff().contains(value), "vrijednost u diffu: " + d.diff());
        assertTrue(d.diff().contains("RUCNI_KLJUC"), d.diff());

        String head = head();
        ok(api().body(Map.of("files", List.of(".env"))).post("/api/drift/service/app/accept"));
        JsonPath last = ok(api().get("/api/history?service=app&limit=1"));
        assertTrue(!head.equals(last.getString("commits[0].id")), last.prettify());
        assertEquals(List.of("services/app/.env.age"), last.getList("commits[0].paths"), last.prettify());
        JsonPath detail = ok(api().get("/api/services/app"));
        assertFalse(detail.getString("compose").contains("ručni komentar"));
        assertTrue(detail.getList("env.key").contains("RUCNI_KLJUC"), detail.prettify());

        Drift rest = only(drift.check(), Drift.SERVICE, "app");
        assertEquals(List.of("compose.yml"), rest.files(), rest.diff());
        ok(api().body("{}").post("/api/drift/service/app/overwrite"));
        assertFalse(onN2("cat " + BASE + "/app/compose.yml").contains("ručni komentar"));
        assertTrue(httpsOnEdge("/").contains("Name: aplikacija"));
        assertNoDrift();
    }

    /**
     * 8. Caddyfile na edgeu: komentar u ručnom dijelu i conf datoteka samo na edgeu se prihvaćaju u git; izmjena
     * generiranog dijela se ne može prihvatiti (422), a pregazi vraća primijenjeno (i briše novu conf datoteku samo na
     * edgeu), uz HTTPS koji i dalje radi.
     */
    @Test
    @Order(8)
    void caddyfileDrift() throws Exception {
        onEdge("printf '# ručni komentar s edgea\\n' >> " + CADDYFILE + " && printf '# samo na edgeu\\n' > " + BASE
                + "/caddy/conf/samo-edge.caddy");
        Drift d = only(drift.check(), Drift.CADDY, "gateway");
        assertNull(d.acceptBlocked(), d.diff());
        assertTrue(d.files().containsAll(List.of("Caddyfile", "conf/samo-edge.caddy")), d.files() + "\n" + d.diff());

        JsonPath accepted = ok(api().body(Map.of("files", List.of())).post("/api/drift/caddy/gateway/accept"));
        assertNotNull(accepted.getString("commit"), accepted.prettify());
        assertEquals(manualPart(onEdge("cat " + CADDYFILE)), ok(api().get("/api/caddy/manual")).getString("text"));
        assertTrue(ok(api().get("/api/history?area=caddy&limit=1")).getList("commits[0].paths")
                .contains("caddy/conf/samo-edge.caddy"));
        assertNoDrift();

        // generirani dio: samo pregazi; nova datoteka samo na edgeu se pri tome briše
        onEdge("perl -0pi -e 's/^/# ručno iznad oznake\\n/' " + CADDYFILE + " && printf '# druga\\n' > " + BASE
                + "/caddy/conf/druga.caddy");
        Drift g = only(drift.check(), Drift.CADDY, "gateway");
        assertNotNull(g.acceptBlocked(), g.diff());
        Response refused = api().body(Map.of("files", List.of())).post("/api/drift/caddy/gateway/accept");
        assertEquals(422, refused.statusCode(), refused.asString());
        assertEquals("DRIFT_NOT_ACCEPTABLE", refused.jsonPath().getString("violations[0].code"), refused.asString());

        JsonPath over = ok(api().body("{}").post("/api/drift/caddy/gateway/overwrite"));
        assertNull(over.getString("applyError"), over.prettify());
        String sha = onEdge("sha256sum " + CADDYFILE).strip().split("\\s+")[0];
        assertEquals(applyState.caddyAppliedSha().orElseThrow().get("Caddyfile"), sha);
        assertFalse(onEdge("cat " + CADDYFILE).contains("ručno iznad oznake"));
        assertEquals("", onEdge("ls " + BASE + "/caddy/conf/druga.caddy 2>/dev/null; true").strip());
        onEdge("test -f " + BASE + "/caddy/conf/samo-edge.caddy");
        assertTrue(httpsOnEdge("/").contains("Name: aplikacija"));
        assertNoDrift();
    }

    /**
     * 9. Generirana datoteka na n2 (skripta backupa) promijenjena ručno: drift noda koji se ne može prihvatiti (422);
     * pregazi vraća skriptu, a ručni backup zatim uspijeva.
     */
    @Test
    @Order(9)
    void nodeDriftGeneratedFile() throws Exception {
        String script = "/etc/spaas/backup/app.sh";
        onN2("printf '# izmjena-admina\\n' >> " + script);
        Drift d = only(drift.check(), Drift.NODE, "n2");
        assertTrue(d.files().contains(script), d.files() + "\n" + d.diff());
        Response refused = api().body(Map.of("files", List.of())).post("/api/drift/node/n2/accept");
        assertEquals(422, refused.statusCode(), refused.asString());
        assertEquals("DRIFT_NOT_ACCEPTABLE", refused.jsonPath().getString("violations[0].code"), refused.asString());

        JsonPath over = ok(api().body("{}").post("/api/drift/node/n2/overwrite"));
        awaitOk(over.getString("jobId"));
        assertFalse(onN2("cat " + script).contains("izmjena-admina"));
        assertNoDrift();
        awaitOk(ok(api().body("{}").post("/api/services/app/backups/run")).getString("jobId"));
    }

    // ---------------------------------------------------------------- koraci

    /**
     * Offsite cilj s vjerodajnicama administratora, čitača i oba noda, WireGuard na edgeu, n2 kroz
     * {@code POST /api/nodes} (spaas-node, WireGuard prema edgeu) i lokalni registry kao {@code insecure}.
     */
    private void cluster() throws Exception {
        ok(api().body(Map.of("insecure", true))
                .put("/api/registries/" + cfg("e2e.registry")));
        JsonPath t = ok(api().body(Map.of("url", cfg("e2e.rest-url"), "offsiteInCluster", false))
                .put("/api/backup/target"));
        awaitOk(t.getString("jobId"));
        ok(api().body(Map.of("env", Map.of("RESTIC_REST_USERNAME", ADMIN_REST_USER,
                "RESTIC_REST_PASSWORD", ADMIN_REST_PASSWORD))).put("/api/backup/admin-credentials"));
        ok(api().body(Map.of("env", Map.of("RESTIC_REST_USERNAME", READER_REST_USER,
                "RESTIC_REST_PASSWORD", READER_REST_PASSWORD))).put("/api/backup/reader-credentials"));
        nodeCredentials("gateway");
        assertEquals("10.10.0.1", wireguard.setupNode("gateway", null, "e2e"));

        String n2 = cfg("e2e.n2-ip");
        String hostKey = SshNodeExecutor.fingerprint(SshNodeExecutor.probeHostPublicKey(n2, 22));
        Map<String, Object> add = new LinkedHashMap<>();
        add.put("name", "n2");
        add.put("address", n2);
        add.put("port", 22);
        add.put("user", "root");
        add.put("hostKey", hostKey);
        add.put("basePath", BASE);
        awaitOk(ok(api().body(add).post("/api/nodes")).getString("jobId"));
        assertEquals("10.10.0.2", wireguard.setupNode("n2", null, "e2e"));
        nodeCredentials("n2");
        for (int i = 0; i < 60 && wireguard.handshakeAge("n2").isEmpty(); i++) {
            Thread.sleep(1000);
        }
        assertTrue(wireguard.handshakeAge("n2").isPresent(), "nema WireGuard handshakea n2 s edgeom");
    }

    private static void nodeCredentials(String node) {
        JsonPath r = ok(api().body(Map.of("env", Map.of("RESTIC_REST_USERNAME", restUser(node),
                "RESTIC_REST_PASSWORD", restPassword(node)))).put("/api/nodes/" + node + "/backup-credentials"));
        awaitOk(r.getString("jobId"));
    }

    private static String restUser(String node) {
        return "node-" + node;
    }

    private static String restPassword(String node) {
        return "rest-" + node + "-tajna-3e8f";
    }

    /** Ručno osvježavanje tagova (u pozadini) pa čekanje dok predmemorija nema provjeru servisa. */
    private static JsonPath refreshTags(String svc) throws Exception {
        Response r = api().post("/api/services/" + svc + "/upgrades/refresh");
        assertEquals(202, r.statusCode(), r.asString());
        JsonPath o = null;
        for (int i = 0; i < 60; i++) {
            o = ok(api().get("/api/services/" + svc + "/upgrades"));
            if (!o.getBoolean("refreshing") && o.get("containers[0].checkedAt") != null) return o;
            Thread.sleep(1000);
        }
        throw new AssertionError("tagovi " + svc + " nisu osvježeni: " + (o == null ? "" : o.prettify()));
    }

    private static String appCompose(String tag) {
        return """
                services:
                  app:
                    image: %s/e2e/whoami:%s
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, spaas-network]
                    volumes:
                      - ./_data/web:/data
                    labels:
                      spaas.backup: files
                    deploy:
                      resources:
                        limits: {cpus: "0.5", memory: 128M}
                networks:
                  internal: {}
                  spaas-network:
                    external: true
                """.formatted(cfg("e2e.registry"), tag);
    }

    private static String dbCompose(String tag) {
        return """
                services:
                  db:
                    image: %s/library/postgres:%s
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal]
                    volumes:
                      - ./_data/pg:/var/lib/postgresql/data
                    labels:
                      spaas.backup: postgres
                    deploy:
                      resources:
                        limits: {cpus: "0.5", memory: 256M}
                networks:
                  internal: {}
                """.formatted(cfg("e2e.registry"), tag);
    }

    private static Map<String, Object> create(String name, String node, String domain, Map<String, Object> expose,
            String compose, List<Map<String, Object>> env) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("compose", compose);
        m.put("env", env);
        m.put("name", name);
        m.put("node", node);
        m.put("domain", domain);
        m.put("expose", expose);
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", head());
        return m;
    }

    private static Map<String, Object> upgrade(String svc, String tag, boolean backupBefore, String head) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("container", svc);
        m.put("tag", tag);
        m.put("backupBefore", backupBefore);
        m.put("expectedHead", head);
        return m;
    }

    private static Map<String, Object> env(String key, String value, boolean secret) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("value", value);
        m.put("secret", secret);
        return m;
    }

    /** Provjera drifta svih vrsta (kao zakazana) daje prazan popis, i API ga tako vraća. */
    private void assertNoDrift() {
        List<Drift> rows = drift.check();
        assertEquals(List.of(), rows, String.valueOf(rows));
        assertEquals(List.of(), ok(api().get("/api/drift")).getList("$"));
        // nijedan servis ne ostaje u stanju drifta, neprimijenjen ni s pažnjom (prekinut posao, problem s direktorijem)
        JsonPath list = ok(api().get("/api/services"));
        assertEquals(List.of(), list.getList("findAll { it.state != 'ok' }.name"), list.prettify());
        assertEquals(List.of(), list.getList("findAll { !it.attention.isEmpty() }.name"), list.prettify());
        assertEquals(List.of(), list.getList("findAll { it.busy != null }.name"), list.prettify());
    }

    /** Jedini red drifta i to zadane vrste i predmeta. */
    private static Drift only(List<Drift> rows, String kind, String subject) {
        assertEquals(1, rows.size(), String.valueOf(rows));
        Drift d = rows.get(0);
        assertEquals(kind, d.kind(), String.valueOf(d));
        assertEquals(subject, d.subject(), String.valueOf(d));
        return d;
    }

    private static String manualPart(String caddyfile) {
        String marker = "\n" + CaddyfileRenderer.MARKER + "\n";
        int at = caddyfile.indexOf(marker);
        assertTrue(at >= 0, caddyfile);
        return caddyfile.substring(at + marker.length());
    }

    /** SQL u kontejneru {@code db} na edgeu (lokalni socket, bez lozinke na argv); izlaz bez okvira. */
    private static String psql(String sql) throws Exception {
        Path f = Path.of(cfg("e2e.tmp")).resolve("upit.sql");
        Files.writeString(f, sql + ";\n");
        try {
            Out r = docker(Duration.ofMinutes(2), "cp", f.toString(), cfg("e2e.edge") + ":/root/upit.sql");
            assertEquals(0, r.code(), r.out());
        } finally {
            Files.deleteIfExists(f);
        }
        return onEdge("docker exec -i db-db-1 psql -v ON_ERROR_STOP=1 -U postgres -tAq < /root/upit.sql").strip();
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

    /** Tijelo HTTPS odgovora {@code app} kroz Caddy na edgeu; čeka 200. */
    private static String httpsOnEdge(String path) throws Exception {
        String cmd = "curl -sk --max-time 10 -w '\\n%{http_code}' --resolve " + DOMAIN + ":443:127.0.0.1 https://"
                + DOMAIN + path;
        String last = "";
        for (int i = 0; i < 45; i++) {
            Out r = docker(Duration.ofMinutes(1), "exec", cfg("e2e.edge"), "sh", "-c", cmd);
            last = r.out();
            int nl = r.out().lastIndexOf('\n');
            if (nl >= 0 && r.out().substring(nl + 1).strip().equals("200")) {
                return r.out().substring(0, nl);
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("https://" + DOMAIN + path + " nije vratio 200: " + last);
    }

    private static String onEdge(String cmd) {
        return on(cfg("e2e.edge"), cmd);
    }

    private static String onN2(String cmd) {
        return on(cfg("e2e.n2"), cmd);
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

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
