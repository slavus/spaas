package net.slavus.spaas.e2e;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.arc.ClientProxy;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.metrics.CertExpiry;
import net.slavus.spaas.metrics.MetricsCollector;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.notify.Notifier;
import net.slavus.spaas.templates.FileCatalogService;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.AfterAll;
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
 * Nadzor kroz REST API koji koristi GUI, na pravom kontroleru (Quarkus u ovom JVM-u) i dva prava dind noda s
 * WireGuardom ({@code src/test/docker/node/Dockerfile.wg}): {@code edge} (init klastera, pravi {@code spaas/caddy} s
 * {@code tls internal}) i radni node {@code n1}. Na oba radi {@code spaas/node} s kolektorom {@code spaas-metrics}
 * (uzorak svakih 5 s). U testnoj mreži s fiksnim adresama su primatelji obavijesti: {@code axllent/mailpit} (SMTP 1025,
 * API 8025) i {@code mendhak/http-https-echo} (HTTP 8080, svaki zahtjev u log kao jedan JSON redak).
 *
 * <p>Raspored je u testu isključen ({@code %test.quarkus.scheduler.enabled=false}), pa čitanje metrika
 * ({@link MetricsCollector}), certifikate ({@link CertExpiry}) i obavijesti ({@link Notifier}) svakih 5 s pokreće
 * pozadinska nit ovog testa, istim metodama kao raspored.
 *
 * <p>Testovi idu redom i dijele stanje: kolektor i Caddy admin API, promet kroz edge, Promet, metrike nodeova i servisa,
 * prag → pažnja → webhook i e-pošta, SSRF, logovi uživo s pravima i granicama, nedostupan node.
 */
@QuarkusTest
@TestProfile(MonitoringE2EIT.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MonitoringE2EIT {

    static final String BASE = "/apps";
    static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    static final String WHOAMI = "traefik/whoami:v1.11.0";
    static final String MAILPIT = "axllent/mailpit:v1.33.1";
    static final String ECHO = "mendhak/http-https-echo:43";
    /** Mreža testa: neobična podmreža da se ne preklapa s mrežama dinda, hosta ni ostalih E2E testova. */
    static final String SUBNET = "10.213.85.0/24";
    static final String MAILPIT_IP = "10.213.85.201";
    static final String ECHO_IP = "10.213.85.202";
    static final String WEB_DOMAIN = "web.test.local";
    static final String BAD_DOMAIN = "bad.test.local";
    static final String WEBHOOK_SECRET = "e2e-webhook-tajna-4b19c7d2";
    static final String WEBHOOK_URL = "http://" + ECHO_IP + ":8080/hook";
    static final String ANA_PASSWORD = "Ana-Lozinka-2026-nadzor!";
    static final long MIB = 1024L * 1024;

    /** Profil: kontroler nad stanjem koje je pripremio {@link Env}; brzo uzorkovanje i čitanje, kratka provjera prava. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(FileCatalogService.class);
        }

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("quarkus.http.test-port", "0");
            m.put("spaas.metrics.enabled", "true");
            m.put("spaas.metrics.sample-interval", "5");
            m.put("spaas.metrics.read-interval", "5s");
            m.put("spaas.metrics.du-interval", "60");
            m.put("spaas.logs.recheck", "2s");
            // obavijesti: bez zagrijavanja nakon pokretanja i s kratkim trajanjem nestanka prije „riješeno“
            m.put("spaas.notify.warmup", "0s");
            m.put("spaas.notify.resolve-after", "10s");
            return m;
        }

        @Override
        public List<TestResourceEntry> testResources() {
            return List.of(new TestResourceEntry(Env.class));
        }
    }

    /**
     * Okruženje prije pokretanja kontrolera: mreža, mailpit i echo s fiksnim adresama, edge i n1 (dind) s imageima, init
     * klastera i Caddy na edgeu. Testu daje samo nizove kroz konfiguraciju.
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
            tmp = Files.createTempDirectory("spaas-e2e-nadzor");
            Path keys = tmp.resolve("keys");
            Path state = tmp.resolve("state");
            Files.createDirectories(keys);
            var sshKey = SshKeys.generateEd25519();
            SshKeys.save(keys.resolve("id_ed25519"), sshKey);

            network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withIpam(
                    new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                            new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(SUBNET))))
                    .build();
            GenericContainer<?> mailpit = new GenericContainer<>(MAILPIT)
                    .withNetwork(network)
                    .withCreateContainerCmdModifier(c -> c.withIpv4Address(MAILPIT_IP))
                    .waitingFor(Wait.forLogMessage(".*accessible via.*", 1).withStartupTimeout(Duration.ofMinutes(1)));
            GenericContainer<?> echo = new GenericContainer<>(ECHO)
                    .withNetwork(network)
                    .withCreateContainerCmdModifier(c -> c.withIpv4Address(ECHO_IP))
                    // svaki zahtjev kao jedan JSON redak (sirovo tijelo u "body") za provjeru potpisa
                    .withEnv("LOG_WITHOUT_NEWLINE", "true")
                    .waitingFor(Wait.forLogMessage(".*Listening on ports.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(1)));
            var wgImage = new ImageFromDockerfile("spaas-e2e-wg-node", false)
                    .withFileFromPath(".", Path.of("src/test/docker/node"))
                    .withDockerfilePath("Dockerfile.wg");
            String authorized = SshKeys.publicOpenSsh(sshKey);
            GenericContainer<?> edge = wgNode(wgImage, authorized);
            GenericContainer<?> n1 = wgNode(wgImage, authorized);
            containers.addAll(List.of(mailpit, echo, edge, n1));
            Startables.deepStart(mailpit, echo, edge, n1).join();
            loadImages(tmp, edge, n1);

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
            // vlastita baza metrika (zadana testna je zajednička s unit testovima)
            cfg.put("quarkus.datasource.metricsdb.jdbc.url", "jdbc:sqlite:" + state.resolve("metrics.db"));
            cfg.put("e2e.tmp", tmp.toString());
            cfg.put("e2e.remote", bare.toString());
            cfg.put("e2e.edge", edge.getContainerId());
            cfg.put("e2e.n1", n1.getContainerId());
            cfg.put("e2e.n1-ip", ip(n1));
            cfg.put("e2e.echo", echo.getContainerId());
            return cfg;
        }

        private GenericContainer<?> wgNode(ImageFromDockerfile image, String authorized) {
            return new GenericContainer<>(image)
                    .withNetwork(network)
                    .withPrivilegedMode(true)
                    .withEnv("AUTHORIZED_KEY", authorized)
                    .withExposedPorts(22)
                    .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));
        }

        /** {@code spaas/node}, {@code spaas/caddy} i whoami na oba noda (docker save/load, bez registryja). */
        private static void loadImages(Path tmp, GenericContainer<?> edge, GenericContainer<?> n1) throws Exception {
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
            for (GenericContainer<?> c : List.of(edge, n1)) {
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
            for (GenericContainer<?> c : containers.reversed()) {
                try {
                    // pauziran node (prekinut korak 8) se ne može zaustaviti
                    host(60, "docker", "unpause", c.getContainerId());
                } catch (Exception e) {
                    // nije bio pauziran
                }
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
    MetricsCollector collector;

    @Inject
    Notifier notifier;

    @Inject
    CertExpiry certs;

    private static String session;
    private static String anaSession;
    private static ScheduledExecutorService driver;
    /** Svi otvoreni tokovi logova (zatvaraju se na kraju i kad test padne). */
    private static final List<SseStream> streams = new ArrayList<>();

    /**
     * 1. Klaster: WireGuard edge–n1, n1 dodan kroz {@code POST /api/nodes}, {@code spaas-node} na oba noda kroz
     * {@code POST /api/nodes/{name}/install}; servis {@code web} (whoami, {@code mem_limit} 128 MiB, domena) i
     * {@code other} (bez domene) na n1 te vanjska ruta {@code bad} na zatvoren port n1. Na oba noda radi
     * {@code spaas-metrics}, a admin API Caddyja (2019) nije objavljen ni na edgeu.
     */
    @Test
    @Order(1)
    void collectorsRunAndCaddyAdminIsNotPublished() throws Exception {
        assertEquals("10.10.0.1", wireguard.setupNode("gateway", null, "e2e"));
        String n1 = cfg("e2e.n1-ip");
        Map<String, Object> add = new LinkedHashMap<>();
        add.put("name", "n1");
        add.put("address", n1);
        add.put("port", 22);
        add.put("user", "root");
        add.put("hostKey", SshNodeExecutor.fingerprint(SshNodeExecutor.probeHostPublicKey(n1, 22)));
        add.put("basePath", BASE);
        awaitOk(ok(api().body(add).post("/api/nodes")).getString("jobId"));
        assertEquals("10.10.0.2", wireguard.setupNode("n1", null, "e2e"));
        for (int i = 0; i < 60 && wireguard.handshakeAge("n1").isEmpty(); i++) {
            Thread.sleep(1000);
        }
        assertTrue(wireguard.handshakeAge("n1").isPresent(), "nema WireGuard handshakea n1 s edgeom");
        for (String node : List.of("gateway", "n1")) {
            awaitOk(ok(given().cookie("spaas_session", session()).post("/api/nodes/" + node + "/install"))
                    .getString("jobId"));
        }

        JsonPath web = ok(api().body(create("web", WEB_DOMAIN, Map.of("container", "app", "port", 80),
                webCompose())).post("/api/services"));
        assertTrue(web.getBoolean("applied"), web.prettify());
        awaitOk(web.getString("jobId"));
        JsonPath other = ok(api().body(create("other", null, null, otherCompose())).post("/api/services"));
        assertTrue(other.getBoolean("applied"), other.prettify());
        awaitOk(other.getString("jobId"));
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("domain", BAD_DOMAIN);
        // zatvoren port na n1 (adresa u testnoj mreži; wg podmreža klastera nije dopuštena za način direct)
        route.put("upstream", "http://" + n1 + ":9");
        route.put("via", "direct");
        route.put("peer", null);
        route.put("allowPrivate", true);
        route.put("expectedHead", head());
        JsonPath bad = ok(api().body(route).put("/api/routes/bad"));
        assertTrue(bad.getBoolean("applied"), bad.prettify());
        onN1("mkdir -p " + BASE + "/web/_data/web && dd if=/dev/zero of=" + BASE
                + "/web/_data/web/podaci.bin bs=1024 count=256 2>/dev/null");
        // certifikat koji nije iz lokalnog CA-a Caddyja (tls internal se ne broji): 30 dana, SAN web domene
        externalCertificate();

        startDriver();

        for (String c : List.of(cfg("e2e.edge"), cfg("e2e.n1"))) {
            String ps = await("spaas-metrics radi", Duration.ofMinutes(2),
                    () -> on(c, "docker ps --filter name=^spaas-metrics$ --format '{{.Names}} {{.Status}}'"),
                    s -> s.startsWith("spaas-metrics Up"));
            assertTrue(ps.contains("spaas-metrics"), ps);
            String project = on(c, "docker inspect -f '{{index .Config.Labels \"com.docker.compose.project\"}}'"
                    + " spaas-metrics").strip();
            assertEquals("spaas-node", project);
        }
        String ports = onEdge("docker port caddy-caddy-1");
        assertTrue(ports.contains("443/tcp"), ports);
        assertFalse(ports.contains("2019"), ports);
        String listen = onEdge("ss -ltn");
        assertFalse(listen.contains(":2019"), listen);
        String env = onEdge("cat /etc/spaas/node/.env");
        assertTrue(env.contains("SPAAS_METRICS_INTERVAL=5"), env);
        assertTrue(env.contains("SPAAS_METRICS_DU_INTERVAL=60"), env);
        assertTrue(env.contains("SPAAS_CADDY_COMPOSE=" + BASE + "/caddy/compose.yml"), env);
        assertFalse(onN1("cat /etc/spaas/node/.env").contains("SPAAS_CADDY_COMPOSE"));
    }

    /** 2.–3. Promet kroz edge (TLS internal, SNI i Host): 200 zahtjeva na web i 20 na bad; Promet ga ima u ≤ 90 s. */
    @Test
    @Order(2)
    void trafficThroughEdgeShowsInTrafficView() throws Exception {
        // prva pojava domene u brojačima Caddyja je samo osnova (Rates.hosts, bez lažnog vrha), pa po jedan zahtjev
        // prije mjerenja i dva uzorka (5 s) čekanja
        onEdge(curlLoop(WEB_DOMAIN, "/", 1) + "; " + curlLoop(BAD_DOMAIN, "/", 1));
        Thread.sleep(12_000);
        String codes = onEdge(curlLoop(WEB_DOMAIN, "/", 200));
        assertEquals(200, codes.lines().filter("200"::equals).count(), codes);
        String badCodes = onEdge(curlLoop(BAD_DOMAIN, "/", 20));
        assertEquals(20, badCodes.lines().filter("502"::equals).count(), badCodes);

        JsonPath t = await("Promet za web i bad", Duration.ofSeconds(90),
                () -> ok(api().get("/api/metrics/traffic?range=1h")),
                j -> rps(j, WEB_DOMAIN) > 0 && j.get("routes.find { it.domain == '" + WEB_DOMAIN + "' }.p95Ms") != null
                                && e5(j, BAD_DOMAIN) > 0 && anyPositive(j.getList("totals.rps.values")),
                () -> onEdge("docker exec caddy-caddy-1 wget -qO- http://127.0.0.1:2019/metrics | grep -E "
                        + "'request_duration_seconds_(bucket|count).*host=\"(web|bad)'; true"));
        assertEquals("service", t.getString("routes.find { it.domain == '" + WEB_DOMAIN + "' }.kind"), t.prettify());
        assertEquals("web", t.getString("routes.find { it.domain == '" + WEB_DOMAIN + "' }.service"));
        assertEquals("route", t.getString("routes.find { it.domain == '" + BAD_DOMAIN + "' }.kind"), t.prettify());
        assertEquals("gateway", t.getString("edge"));

        certs.refresh();
        JsonPath withCert = ok(api().get("/api/metrics/traffic?range=1h"));
        Number days = withCert.get("certDays.'" + WEB_DOMAIN + "'");
        assertNotNull(days, withCert.prettify());
        assertTrue(days.longValue() > 0 && days.longValue() <= 30, withCert.prettify());
        // certifikat lokalnog CA-a (tls internal, ~12 h) ne daje dane ni pažnju cert-expiring
        assertNotNull(withCert.getMap("certDays"));
        assertFalse(withCert.getMap("certDays").containsKey(BAD_DOMAIN), withCert.prettify());
        JsonPath attention = ok(api().get("/api/attention"));
        assertEquals(List.of(), attention.getList("findAll { it.kind == 'cert-expiring' }"), attention.prettify());
    }

    /**
     * 4. Nodeovi (CPU, RAM, disk), graf n1 (≥ 3 točke CPU-a), servis web na n1 s {@code _data} većim od 0, kontejner
     * web s RAM-om i granicom 128 MiB, web u top 5 Pregleda.
     */
    @Test
    @Order(3)
    void nodeServiceAndOverviewMetrics() {
        JsonPath all = ok(api().get("/api/metrics/nodes"));
        for (String n : List.of("gateway", "n1")) {
            assertNotNull(all.get("nodes." + n + ".cpu"), all.prettify());
            assertNotNull(all.get("nodes." + n + ".mem"), all.prettify());
            assertNotNull(all.get("nodes." + n + ".disk"), all.prettify());
            assertEquals("ok", all.getString("nodes." + n + ".state"), all.prettify());
        }
        JsonPath node = await("graf i _data servisa web na n1", Duration.ofMinutes(3),
                () -> ok(api().get("/api/metrics/nodes/n1?range=1h")),
                j -> count(j.getList("series.cpu.values")) >= 3
                        && j.getLong("services.find { it.service == 'web' }.dataBytes") > 0);
        assertNotNull(node.get("services.find { it.service == 'web' }.duTs"), node.prettify());
        assertTrue(node.getList("fs").size() > 0, node.prettify());

        JsonPath svc = await("kontejner web", Duration.ofSeconds(60),
                () -> ok(api().get("/api/metrics/services/web?range=1h")),
                j -> j.get("containers.find { it.mem != null && it.mem > 0 }") != null);
        assertEquals(128 * MIB, svc.getLong("containers[0].memLimit"), svc.prettify());
        assertEquals("running", svc.getString("containers[0].state"), svc.prettify());
        assertTrue(svc.getLong("dataBytes") >= 256 * 1024, svc.prettify());
        assertEquals(WEB_DOMAIN, svc.getString("domain"), svc.prettify());

        JsonPath overview = ok(api().get("/api/metrics/overview"));
        assertTrue(overview.getList("top5.domain").contains(WEB_DOMAIN), overview.prettify());
        assertEquals(2, overview.getMap("nodes").size(), overview.prettify());
    }

    /**
     * 5. Prag diska 1 % s e-poštom (mailpit) i webhookom (echo) daje {@code node-disk} za oba noda: točno jedan POST
     * {@code open} s obje stavke i ispravnim potpisom te jedna poruka e-pošte; tri procjene kasnije ništa novo. Prag
     * natrag (iznad zauzeća diska hosta) daje {@code resolved}.
     */
    @Test
    @Order(4)
    void thresholdAttentionWebhookAndEmail() throws Exception {
        // kanali s visokim pragom: prva procjena (snimka) ne nosi stavke diska
        JsonPath view = ok(api().get("/api/monitoring"));
        ok(api().body(monitoring(99, WEBHOOK_URL, WEBHOOK_SECRET, view.getString("head"))).put("/api/monitoring"));
        // dvije procjene: kanali su upisali snimku (bez stavki diska)
        Thread.sleep(12_000);
        int hooksBefore = hooks().size();
        int mailsBefore = mails().getInt("total");
        assertEquals(List.of(), hooks().stream().filter(h -> h.body().contains("node-disk")).toList());

        ok(api().body(monitoring(1, null, null, head())).put("/api/monitoring"));
        JsonPath attention = await("node-disk za oba noda", Duration.ofSeconds(60),
                () -> ok(api().get("/api/attention")),
                j -> j.getList("findAll { it.kind == 'node-disk' }.subject").containsAll(List.of("gateway", "n1")));
        assertEquals("warn", attention.getString("find { it.kind == 'node-disk' }.severity"), attention.prettify());

        List<Hook> opened = await("webhook open s node-disk", Duration.ofSeconds(120), MonitoringE2EIT::hooks,
                h -> h.stream().anyMatch(x -> x.body().contains("node-disk")));
        List<Hook> diskHooks = opened.stream().filter(x -> x.body().contains("node-disk")).toList();
        assertEquals(1, diskHooks.size(), String.valueOf(opened));
        Hook hook = diskHooks.get(0);
        JsonPath body = JsonPath.from(hook.body());
        assertEquals("open", body.getString("event"), hook.body());
        assertEquals(Set.of("gateway", "n1"), Set.copyOf(body.getList("items.findAll { it.kind == 'node-disk' }.subject")),
                hook.body());
        assertEquals("open", hook.header("x-spaas-event"));
        verifySignature(hook);

        JsonPath mail = await("e-pošta o pažnji", Duration.ofSeconds(60), MonitoringE2EIT::mails,
                m -> m.getInt("total") > mailsBefore);
        assertEquals(mailsBefore + 1, mail.getInt("total"), mail.prettify());
        assertTrue(mail.getString("messages[0].Subject").contains("pažnju"), mail.prettify());

        // još tri procjene (po 5 s): nema novih poruka
        Thread.sleep(20_000);
        assertEquals(hooksBefore + 1, hooks().size(), String.valueOf(hooks()));
        assertEquals(mailsBefore + 1, mails().getInt("total"));

        // prag natrag: disk hosta testa je ~76 %, pa „natrag“ znači iznad toga (75 iz briefa bi ostavio stavku)
        ok(api().body(monitoring(99, null, null, head())).put("/api/monitoring"));
        List<Hook> resolved = await("webhook resolved", Duration.ofSeconds(150), MonitoringE2EIT::hooks,
                h -> h.stream().anyMatch(x -> x.body().contains("\"resolved\"") && x.body().contains("node-disk")));
        Hook r = resolved.stream().filter(x -> x.body().contains("\"resolved\"")).findFirst().orElseThrow();
        assertEquals("resolved", JsonPath.from(r.body()).getString("event"), r.body());
        verifySignature(r);
        JsonPath log = ok(api().get("/api/monitoring/log"));
        assertFalse(log.prettify().contains(WEBHOOK_URL), log.prettify());
        assertFalse(log.prettify().contains(WEBHOOK_SECRET), log.prettify());
    }

    /**
     * 6. SSRF: metadata, localhost i privatna adresa izvan {@code allowHosts} daju 422
     * {@code NOTIFY_TARGET_NOT_ALLOWED}; ništa se ne sprema. URL i tajna webhooka nisu u gitu u čistom tekstu.
     */
    @Test
    @Order(5)
    void ssrfTargetsRefusedAndSecretsNotInGit() throws Exception {
        String before = head();
        for (String url : List.of("http://169.254.169.254/latest", "http://localhost:8080/", "https://10.0.0.5/")) {
            Response r = api().body(monitoring(99, url, null, before)).put("/api/monitoring");
            assertEquals(422, r.statusCode(), url + ": " + r.asString());
            assertEquals("NOTIFY_TARGET_NOT_ALLOWED", r.jsonPath().getString("violations[0].code"), r.asString());
            assertFalse(r.asString().contains(url), r.asString());
        }
        assertEquals(before, head());
        String host = ok(api().get("/api/monitoring")).getString("secrets.webhookHost");
        assertEquals(ECHO_IP, host);

        String yml = gitFile("cluster/monitoring.yml");
        assertTrue(yml.contains(ECHO_IP), yml);
        byte[] age = gitBytes("secrets/notify.age");
        String ageText = new String(age, StandardCharsets.ISO_8859_1);
        for (String plain : List.of(WEBHOOK_URL, WEBHOOK_SECRET, "/hook")) {
            assertFalse(yml.contains(plain), "monitoring.yml: " + plain);
            assertFalse(ageText.contains(plain), "notify.age: " + plain);
        }
    }

    /**
     * 7. Logovi uživo: {@code ana} (viewer na {@code service:web}) prati web i vidi zahtjev {@code /e2e-trag} u ≤ 10 s;
     * {@code other} je 404, četvrti tok 429. Admin u načinu „prikaži kao“ ana prati web, a other je 404. Oduzeta uloga
     * daje {@code end forbidden} u ≤ 5 s, a na n1 ne ostaje nijedan {@code logs -f} (ni nakon zatvaranja toka s
     * klijentske strane).
     */
    @Test
    @Order(6)
    void liveLogsWithPermissionsLimitsAndCleanup() throws Exception {
        Response created = api().body(Map.of("username", "ana", "displayName", "Ana", "password", ANA_PASSWORD))
                .post("/api/users");
        assertEquals(201, created.statusCode(), created.asString());
        ok(api().body(List.of(Map.of("role", "viewer", "scope", "service:web"))).put("/api/users/ana/assignments"));
        Response login = given().contentType(ContentType.JSON)
                .body(Map.of("username", "ana", "password", ANA_PASSWORD)).post("/api/auth/login");
        assertEquals(204, login.statusCode(), login.asString());
        anaSession = login.cookie("spaas_session");

        SseStream first = open(anaSession, "web", 200);
        String trace = "/e2e-trag-" + System.nanoTime();
        Instant start = Instant.now();
        LogLine seen = null;
        while (seen == null && Duration.between(start, Instant.now()).toSeconds() < 10) {
            onEdge("curl -sk -o /dev/null --max-time 5 --resolve " + WEB_DOMAIN + ":443:127.0.0.1 https://"
                    + WEB_DOMAIN + trace);
            seen = first.next(Duration.ofSeconds(1), e -> "line".equals(e.type()) && e.text().contains(trace));
        }
        assertNotNull(seen, "redak " + trace + " nije stigao u 10 s: " + first.events);
        // prefiks docker compose v2: <servis>-<broj>
        assertEquals("app-1", seen.c(), String.valueOf(seen));
        assertTrue(Duration.between(start, Instant.now()).toSeconds() <= 10);

        int perStream = await("logs -f prvog toka na n1", Duration.ofSeconds(20), () -> logsFollowCount(),
                c -> c > 0);
        assertEquals(404, open(anaSession, "other", 404).status);
        SseStream second = open(anaSession, "web", 200);
        SseStream third = open(anaSession, "web", 200);
        SseStream fourth = open(anaSession, "web", 429);
        assertTrue(fourth.body.contains("LOG_STREAMS_LIMIT"), fourth.body);
        await("tri toka na n1", Duration.ofSeconds(20), () -> logsFollowCount(), c -> c >= 3 * perStream);
        // klijent zatvara dva toka: njihovi udaljeni procesi nestaju
        second.close();
        third.close();
        // poslužitelj zatvorenu vezu vidi pri sljedećem zapisu (ping svakih 15 s), zatim TERM pa do 5 s KILL
        await("procesi samo prvog toka na n1 nakon zatvaranja dva toka", Duration.ofSeconds(60),
                () -> logsFollowCount(), c -> c == perStream, () -> onN1("ps -eo pid,ppid,sid,args"));

        // admin u načinu „prikaži kao“ ana
        assertEquals(204, given().cookie("spaas_session", session()).contentType(ContentType.JSON)
                .body(Map.of("username", "ana")).post("/api/auth/view-as").statusCode());
        try {
            SseStream asAna = open(session(), "web", 200);
            assertEquals(404, open(session(), "other", 404).status);
            asAna.close();
        } finally {
            assertEquals(204, given().cookie("spaas_session", session()).delete("/api/auth/view-as").statusCode());
        }

        // oduzeta uloga: end forbidden u ≤ 5 s, bez procesa na nodeu
        Instant revoked = Instant.now();
        ok(api().body(List.of()).put("/api/users/ana/assignments"));
        LogLine end = first.next(Duration.ofSeconds(5), e -> "end".equals(e.type()));
        assertNotNull(end, "tok nije završio nakon oduzimanja uloge: " + first.events);
        assertEquals("forbidden", end.reason(), String.valueOf(end));
        assertTrue(Duration.between(revoked, Instant.now()).toMillis() <= 5_500);
        first.close();
        int left = await("nijedan logs -f na n1", Duration.ofSeconds(20), () -> logsFollowCount(), c -> c == 0);
        assertEquals(0, left, onN1("ps -ef"));
        assertEquals("", onN1("ps -eo pid,args | grep -E 'docker(-compose| compose).*logs' | grep -v grep; true")
                .strip());
    }

    /**
     * 8. Pauziran n1: {@code node-unreachable} (error) u popisu pažnje i {@code open} na webhooku; nakon nastavka
     * {@code resolved}, a metrike n1 se nastavljaju bez rupe veće od pauze.
     */
    @Test
    @Order(7)
    void pausedNodeIsUnreachableAndNotified() throws Exception {
        int hooksBefore = hooks().size();
        check(host(60, "docker", "pause", cfg("e2e.n1")), "docker pause n1");
        Instant paused = Instant.now();
        Instant unpaused;
        try {
            JsonPath a = await("node-unreachable za n1", Duration.ofMinutes(3), () -> ok(api().get("/api/attention")),
                    j -> j.get("find { it.kind == 'node-unreachable' && it.subject == 'n1' }") != null);
            assertEquals("error", a.getString("find { it.kind == 'node-unreachable' }.severity"), a.prettify());
            long detected = Duration.between(paused, Instant.now()).toSeconds();
            System.out.println("MonitoringE2EIT: node-unreachable nakon " + detected + " s");
            List<Hook> hs = await("webhook open s node-unreachable", Duration.ofSeconds(120), MonitoringE2EIT::hooks,
                    h -> h.subList(hooksBefore, h.size()).stream().anyMatch(x -> x.body().contains("node-unreachable")
                            && x.body().contains("\"open\"")));
            Hook open = hs.subList(hooksBefore, hs.size()).stream()
                    .filter(x -> x.body().contains("node-unreachable")).findFirst().orElseThrow();
            assertEquals("open", JsonPath.from(open.body()).getString("event"), open.body());
            verifySignature(open);
        } finally {
            check(host(60, "docker", "unpause", cfg("e2e.n1")), "docker unpause n1");
            unpaused = Instant.now();
        }
        long pause = Duration.between(paused, unpaused).toSeconds();
        await("webhook resolved za node-unreachable", Duration.ofMinutes(3), MonitoringE2EIT::hooks,
                h -> h.subList(hooksBefore, h.size()).stream().anyMatch(x -> x.body().contains("node-unreachable")
                        && x.body().contains("\"resolved\"")));
        assertEquals(List.of(), ok(api().get("/api/attention"))
                .getList("findAll { it.kind == 'node-unreachable' }"));

        long after = unpaused.getEpochSecond();
        JsonPath series = await("nove točke n1 nakon pauze", Duration.ofMinutes(2),
                () -> ok(api().get("/api/metrics/nodes/n1?range=1h")),
                j -> lastValueTs(j, "cpu") > after + 10);
        long gap = largestGap(series, "cpu", paused.getEpochSecond() - 60);
        assertTrue(gap <= pause + 30, "rupa u metrikama n1 je " + gap + " s, pauza " + pause + " s");
    }

    @AfterAll
    static void stopDriver() {
        for (SseStream s : streams) {
            s.close();
        }
        if (driver != null) {
            driver.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- pomoćno: raspored

    /** Čitanje metrika i obavijesti svakih 5 s, certifikati svake minute (raspored Quarkusa je u testu isključen). */
    private void startDriver() throws Exception {
        Object c = ClientProxy.unwrap(collector);
        Object n = ClientProxy.unwrap(notifier);
        Method tick = MetricsCollector.class.getDeclaredMethod("scheduledTick");
        tick.setAccessible(true);
        Method run = Notifier.class.getDeclaredMethod("run");
        run.setAccessible(true);
        driver = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "e2e-nadzor-raspored");
            t.setDaemon(true);
            return t;
        });
        driver.scheduleWithFixedDelay(() -> invoke(tick, c), 0, 5, TimeUnit.SECONDS);
        driver.scheduleWithFixedDelay(() -> invoke(run, n), 5, 5, TimeUnit.SECONDS);
        driver.scheduleWithFixedDelay(() -> {
            try {
                certs.refresh();
            } catch (RuntimeException e) {
                // sljedeći krug
            }
        }, 30, 60, TimeUnit.SECONDS);
    }

    private static void invoke(Method m, Object target) {
        try {
            m.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("MonitoringE2EIT raspored " + m.getName() + ": " + e);
        }
    }

    // ---------------------------------------------------------------- pomoćno: logovi uživo

    record LogLine(String type, String c, String text, String reason) {}

    /** SSE tok logova kroz {@code java.net.http} s cookiejem sesije; događaji se čitaju u pozadinskoj niti. */
    static final class SseStream {
        final int status;
        final String body;
        final List<LogLine> events = java.util.Collections.synchronizedList(new ArrayList<>());
        private final BlockingQueue<LogLine> queue = new LinkedBlockingQueue<>();
        private final InputStream in;

        SseStream(int status, String body, InputStream in) {
            this.status = status;
            this.body = body;
            this.in = in;
        }

        void read() {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    JsonPath j = JsonPath.from(line.substring(5).strip());
                    LogLine e = new LogLine(j.getString("type"), Objects.toString(j.getString("c"), ""),
                            Objects.toString(j.getString("text"), ""), j.getString("reason"));
                    events.add(e);
                    queue.add(e);
                }
            } catch (IOException e) {
                // tok zatvoren
            }
        }

        /** Sljedeći događaj koji zadovoljava uvjet unutar {@code timeout}, ili null. */
        LogLine next(Duration timeout, Predicate<LogLine> p) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return null;
                LogLine e = queue.poll(left, TimeUnit.NANOSECONDS);
                if (e == null) return null;
                if (p.test(e)) return e;
            }
        }

        void close() {
            if (in == null) return;
            try {
                in.close();
            } catch (IOException e) {
                // već zatvoren
            }
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** Otvara tok logova servisa i provjerava status; kod 200 čita događaje u pozadini. */
    private static SseStream open(String cookie, String service, int expected) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + RestAssured.port + "/api/services/"
                        + service + "/logs/stream?tail=0"))
                .header("Cookie", "spaas_session=" + cookie)
                .header("Accept", "text/event-stream")
                .GET().build();
        HttpResponse<InputStream> r = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (r.statusCode() != 200) {
            String body;
            try (InputStream in = r.body()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertEquals(expected, r.statusCode(), service + ": " + body);
            return new SseStream(r.statusCode(), body, null);
        }
        assertEquals(expected, r.statusCode(), service);
        SseStream s = new SseStream(200, "", r.body());
        synchronized (streams) {
            streams.add(s);
        }
        Thread.ofVirtual().name("e2e-sse-" + service).start(s::read);
        return s;
    }

    /** Broj procesa {@code docker compose … logs -f} na n1 (bez samog pgrep-a). */
    private static int logsFollowCount() {
        String out = onN1("pgrep -af 'logs -f' | grep -v pgrep; true");
        return (int) out.lines().filter(l -> !l.isBlank()).count();
    }

    // ---------------------------------------------------------------- pomoćno: obavijesti

    record Hook(Map<String, Object> headers, String body) {
        String header(String name) {
            Object v = headers.get(name);
            return v == null ? null : v.toString();
        }
    }

    /** POST-ovi na {@code /hook} iz loga echa, redom. */
    private static List<Hook> hooks() {
        Out r = docker(Duration.ofMinutes(1), "logs", cfg("e2e.echo"));
        List<Hook> out = new ArrayList<>();
        for (String l : r.out().split("\n")) {
            if (!l.startsWith("{\"path\":\"/hook\"")) continue;
            JsonPath j = JsonPath.from(l);
            if (!"POST".equals(j.getString("method"))) continue;
            out.add(new Hook(j.getMap("headers"), j.getString("body")));
        }
        return out;
    }

    /** Potpis {@code sha256=hex(HMAC-SHA256(tajna, ts + "." + tijelo))} i svjež {@code X-Spaas-Timestamp}. */
    private static void verifySignature(Hook h) throws Exception {
        String ts = h.header("x-spaas-timestamp");
        assertNotNull(ts, String.valueOf(h.headers()));
        long t = Long.parseLong(ts);
        assertTrue(Math.abs(Instant.now().getEpochSecond() - t) < 600, "X-Spaas-Timestamp " + ts);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = "sha256=" + HexFormat.of().formatHex(mac.doFinal((ts + "." + h.body())
                .getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, h.header("x-spaas-signature"), h.body());
    }

    /** Poruke u mailpitu (API kroz IP u testnoj mreži). */
    private static JsonPath mails() {
        return JsonPath.from(onEdge("curl -s --max-time 10 http://" + MAILPIT_IP + ":8025/api/v1/messages"));
    }

    private static Map<String, Object> monitoring(int disk, String webhookUrl, String webhookSecret, String head) {
        Map<String, Object> thresholds = Map.of("cpu", 75, "mem", 75, "disk", disk, "diskCritical",
                Math.max(disk, 99), "cpuWindowMinutes", 5);
        Map<String, Object> email = new LinkedHashMap<>();
        email.put("host", MAILPIT_IP);
        email.put("port", 1025);
        email.put("security", "none");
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
        notify.put("allowHosts", List.of(ECHO_IP, MAILPIT_IP));
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("thresholds", thresholds);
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

    // ---------------------------------------------------------------- pomoćno: servisi i promet

    private static String webCompose() {
        return """
                services:
                  app:
                    image: %s
                    command: ["--verbose"]
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, spaas-network]
                    volumes:
                      - ./_data/web:/data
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
    }

    private static String otherCompose() {
        return """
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
                """.formatted(WHOAMI);
    }

    private static Map<String, Object> create(String name, String domain, Map<String, Object> expose, String compose) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("compose", compose);
        m.put("env", List.of());
        m.put("name", name);
        m.put("node", "n1");
        m.put("domain", domain);
        m.put("expose", expose);
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", head());
        return m;
    }

    /** Petlja curl-a na edgeu (SNI i Host domene na 127.0.0.1:443): jedan HTTP kod po retku. */
    private static String curlLoop(String domain, String path, int n) {
        return "for i in $(seq " + n + "); do curl -sk -o /dev/null --max-time 10 -w '%{http_code}\\n' --resolve "
                + domain + ":443:127.0.0.1 https://" + domain + path + "; done";
    }

    /** Certifikat (samopotpisan, 30 dana, SAN web domene) u spremištu Caddyja izvan lokalnog CA-a. */
    private static void externalCertificate() throws Exception {
        Path dir = Path.of(cfg("e2e.tmp")).resolve("cert");
        Files.createDirectories(dir);
        check(host(60, "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                "-keyout", dir.resolve("k.pem").toString(), "-out", dir.resolve("c.crt").toString(), "-days", "30",
                "-subj", "/CN=" + WEB_DOMAIN, "-addext", "subjectAltName=DNS:" + WEB_DOMAIN), "openssl");
        String target = BASE + "/caddy/_data/data/caddy/certificates/e2e-ca/" + WEB_DOMAIN;
        onEdge("mkdir -p " + target);
        Out r = docker(Duration.ofMinutes(1), "cp", dir.resolve("c.crt").toString(),
                cfg("e2e.edge") + ":" + target + "/" + WEB_DOMAIN + ".crt");
        assertEquals(0, r.code(), r.out());
    }

    // ---------------------------------------------------------------- pomoćno: JSON metrika

    private static double rps(JsonPath j, String domain) {
        Object v = j.get("routes.find { it.domain == '" + domain + "' }.rps");
        return v instanceof Number n ? n.doubleValue() : 0;
    }

    private static double e5(JsonPath j, String domain) {
        Object v = j.get("routes.find { it.domain == '" + domain + "' }.e5pct");
        return v instanceof Number n ? n.doubleValue() : 0;
    }

    private static boolean anyPositive(List<?> values) {
        return values != null && values.stream().anyMatch(v -> v instanceof Number n && n.doubleValue() > 0);
    }

    private static long count(List<?> values) {
        return values == null ? 0 : values.stream().filter(Objects::nonNull).count();
    }

    /** Vrijeme zadnje točke serije noda (epoch s), ili 0. */
    private static long lastValueTs(JsonPath j, String key) {
        long from = j.getLong("series." + key + ".from");
        long step = j.getLong("series." + key + ".step");
        List<?> v = j.getList("series." + key + ".values");
        for (int i = v.size() - 1; i >= 0; i--) {
            if (v.get(i) != null) return from + i * step;
        }
        return 0;
    }

    /** Najveći razmak između uzastopnih točaka serije od {@code since}. */
    private static long largestGap(JsonPath j, String key, long since) {
        long from = j.getLong("series." + key + ".from");
        long step = j.getLong("series." + key + ".step");
        List<?> v = j.getList("series." + key + ".values");
        long prev = -1;
        long gap = 0;
        for (int i = 0; i < v.size(); i++) {
            long ts = from + i * step;
            if (ts < since || v.get(i) == null) continue;
            if (prev >= 0) gap = Math.max(gap, ts - prev);
            prev = ts;
        }
        return gap;
    }

    // ---------------------------------------------------------------- pomoćno: API

    private static String session() {
        if (session == null) {
            session = given().contentType(ContentType.JSON)
                    .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                    .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
        }
        return session;
    }

    private static RequestSpecification api() {
        return given().cookie("spaas_session", session()).contentType(ContentType.JSON);
    }

    private static JsonPath ok(Response r) {
        assertEquals(200, r.statusCode(), r.asString());
        return r.jsonPath();
    }

    private static String head() {
        return ok(api().get("/api/head")).getString("head");
    }

    private static void awaitOk(String id) {
        assertNotNull(id, "posao nije pokrenut");
        long deadline = System.nanoTime() + JOB_TIMEOUT.toNanos();
        JsonPath j;
        do {
            j = ok(api().get("/api/jobs/" + id));
            if (!"running".equals(j.getString("status"))) {
                assertEquals("ok", j.getString("status"), j.prettify());
                return;
            }
            sleep(1000);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("posao " + id + " nije završio: " + j.prettify());
    }

    /** Ponavlja {@code get} dok uvjet ne vrijedi (svake 2 s) ili istekne rok; vraća zadnju vrijednost. */
    private static <T> T await(String what, Duration timeout, Supplier<T> get, Predicate<T> done) {
        return await(what, timeout, get, done, () -> "");
    }

    /** Kao {@link #await(String, Duration, Supplier, Predicate)}; {@code diagnose} ide u poruku greške. */
    private static <T> T await(String what, Duration timeout, Supplier<T> get, Predicate<T> done,
            Supplier<String> diagnose) {
        long deadline = System.nanoTime() + timeout.toNanos();
        T last = null;
        RuntimeException error = null;
        while (System.nanoTime() < deadline) {
            try {
                last = get.get();
                error = null;
                if (done.test(last)) return last;
            } catch (RuntimeException | AssertionError e) {
                error = e instanceof RuntimeException re ? re : new IllegalStateException(e);
            }
            sleep(2000);
        }
        String shown = last instanceof JsonPath j ? j.prettify() : String.valueOf(last);
        String extra;
        try {
            extra = diagnose.get();
        } catch (RuntimeException | AssertionError e) {
            extra = String.valueOf(e);
        }
        throw new AssertionError(what + " nije ispunjeno u " + timeout.toSeconds() + " s: " + shown
                + (extra.isEmpty() ? "" : "\n" + extra), error);
    }

    // ---------------------------------------------------------------- pomoćno: git

    private static byte[] gitBytes(String path) throws IOException {
        try (Repository r = Git.open(Path.of(cfg("e2e.remote")).toFile()).getRepository();
                RevWalk walk = new RevWalk(r)) {
            ObjectId head = r.resolve("refs/heads/main");
            try (TreeWalk tw = TreeWalk.forPath(r, path, walk.parseCommit(head).getTree())) {
                assertNotNull(tw, "nema u gitu: " + path);
                return r.open(tw.getObjectId(0)).getBytes();
            }
        }
    }

    private static String gitFile(String path) throws IOException {
        return new String(gitBytes(path), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- pomoćno: docker

    private static String onEdge(String cmd) {
        return on(cfg("e2e.edge"), cmd);
    }

    private static String onN1(String cmd) {
        return on(cfg("e2e.n1"), cmd);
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
