package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.caddy.ExternalCaddyService;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;

/**
 * Korisnikov Caddy uz spaas ({@code caddy.mode: external}) na pravom Dockeru: službeni {@code caddy} image, vlastiti
 * Caddyfile s uvozom {@code spaas/sites.caddy}. Koraci dijele jedan node i idu redom.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ExternalCaddyE2EIT {

    private static final String BASE = "/apps";
    private static final String DIR = BASE + "/caddy";
    private static final String CONTAINER = "caddy-caddy-1";
    private static final String TOKEN = "e2e-korisnikova-tajna-8d21f0";
    private static final String USER_FILES = "sha256sum " + DIR + "/compose.yml " + DIR + "/conf/Caddyfile";
    private static final String USER_CONTAINER = "docker inspect -f '{{.Id}} {{.State.StartedAt}}' " + CONTAINER;
    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);

    private static final String CADDY_COMPOSE = """
            services:
              caddy:
                image: caddy:2.11.9
                restart: unless-stopped
                ports:
                  - "80:80"
                  - "443:443"
                volumes:
                  - ./conf:/etc/caddy
                  - data:/data
                networks: [spaas-network]
            volumes:
              data: {}
            networks:
              spaas-network:
                external: true
            """;

    private static final String CADDYFILE = """
            {
            \temail admin@test.local
            }

            import spaas/sites.caddy

            moja.test.local {
            \ttls internal
            \trequest_header X-Interno "%s"
            \trespond "moja stranica"
            }

            *.test.local {
            \ttls internal
            \trespond "wildcard"
            }
            """.formatted(TOKEN);

    @TempDir static Path tmp;
    private static GenericContainer<?> node;
    private static Path bare;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static JobService jobs;
    private static ChangeService changes;
    private static ExternalCaddyService external;
    private static CaddyTakeover takeover;
    private static String filesBefore;
    private static String containerBefore;
    /** sve što kontroler zapisuje izvan gita: poslovi, audit i log */
    private static final StringBuffer written = new StringBuffer();
    private static final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            written.append(r.getMessage()).append(' ').append(java.util.Arrays.toString(r.getParameters())).append(' ')
                    .append(r.getThrown()).append('\n');
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    @BeforeAll
    static void start() throws Exception {
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
        Path keys = tmp.resolve("keys");
        Path state = tmp.resolve("state");
        Files.createDirectories(keys);
        var sshKey = SshKeys.generateEd25519();
        SshKeys.save(keys.resolve("id_ed25519"), sshKey);

        node = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node")))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", SshKeys.publicOpenSsh(sshKey))
                .withExposedPorts(22)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        node.start();

        bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String repo = bare.toUri().toString();
        var out = new ByteArrayOutputStream();
        int code = InitCommand.init(List.of("init",
                        "--base-domain", "test.local",
                        "--acme-email", "admin@test.local",
                        "--repo", repo,
                        "--tls", "internal",
                        "--base-path", BASE,
                        "--edge-address", node.getHost(),
                        "--edge-port", String.valueOf(node.getMappedPort(22)),
                        // bez TOFU-a: otisak testnog noda (kontejner ovog testa)
                        "--edge-host-keys", SshNodeExecutor.probeHostKey(node.getHost(), node.getMappedPort(22))),
                keys, state, SshNodeExecutor::probeHostPublicKey, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        git = new JGitStore(state.resolve("repo"), repo, keys.resolve("id_ed25519"));
        executors = new SshNodeExecutors(git, keys.toString());
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                written.append(action).append(' ').append(object).append('\n');
            }
        };
        var crypto = new JaggedAgeCrypto();
        var applyState = new ApplyState(TestDb.create(tmp.resolve("spaas.db")));
        var nodeOps = new NodeOps();
        jobs = new JobService(audit);
        changes = new ChangeService(git, executors, audit, crypto, () -> AgeKeys.load(keys.resolve("age.key")),
                new ServiceDeployer(), new CaddyApplier(nodeOps), applyState, null, new ServiceBusy(), nodeOps);
        external = new ExternalCaddyService(git, executors, audit, applyState, nodeOps, jobs);
        takeover = new CaddyTakeover(git, executors, jobs, 12, Duration.ofSeconds(5)).recordingBaseline(applyState)
                .holding(nodeOps);
        userServer();
    }

    @AfterAll
    static void stop() {
        Logger.getLogger("").removeHandler(capture);
        if (node != null) {
            node.stop();
        }
    }

    /** Korisnikov Caddy prije uključivanja; umjesto GUI-ja odgovara whoami pod imenom kontejnera kontrolera. */
    private static void userServer() throws Exception {
        onNode("docker network create spaas-network && mkdir -p " + DIR + "/conf");
        onNode("docker run -d --name spaas-controller-1 --network spaas-network traefik/whoami --name gui --port 8080");
        put(DIR + "/compose.yml", CADDY_COMPOSE);
        // prije uključivanja uvoza još nema: provjera ga traži
        put(DIR + "/conf/Caddyfile", CADDYFILE.replace("import spaas/sites.caddy\n", ""));
        onNode("cd " + DIR + " && docker compose up -d --wait");
        assertEquals("moja stranica", https("moja.test.local"));
    }

    @Test
    @Order(1)
    void missingImportIsReported() throws Exception {
        ExternalCaddyService.Check c = external.check(CONTAINER);
        assertFalse(c.ready());
        assertEquals(List.of("import-sites"), c.conditions().stream().filter(x -> !x.ok())
                .map(ExternalCaddyService.Condition::id).toList(), c.toString());
        assertEquals(List.of(), c.blockers());

        // spremljeno, a neučitano: reload iz spaasa bi učitao i to
        put(DIR + "/conf/Caddyfile", CADDYFILE.replace("moja stranica", "nedovršeno"));
        assertFalse(external.check(CONTAINER).ready());
        assertEquals("moja stranica", https("moja.test.local"));
        // uvoz prazne datoteke ne mijenja konfiguraciju, pa sam redak ne traži reload
        put(DIR + "/conf/Caddyfile", CADDYFILE);
        c = external.check(CONTAINER);
        assertTrue(c.ready(), c.toString());
        filesBefore = onNode(USER_FILES);
        containerBefore = onNode(USER_CONTAINER);
    }

    @Test
    @Order(2)
    void userSiteServiceAndGuiAnswer() throws Exception {
        ok(external.enable(CONTAINER, "e2e"));
        ChangeResult r = save("whoami", "who.test.local");
        assertNull(r.applyError(), r.applyError());
        assertTrue(r.applied());
        assertTrue(https("who.test.local").contains("Name: whoami"));
        assertTrue(https("spaas.test.local").contains("Name: gui"));
        assertEquals("moja stranica", https("moja.test.local"));
        assertEquals("wildcard", https("nesto.test.local"));
        assertTrue(external.check(CONTAINER).ready());
        // vodič (caddy.md): uz korisnikov wildcard Caddy ne izdaje zaseban certifikat po poddomeni
        List<String> certs = onNode("docker exec " + CONTAINER + " find /data/caddy/certificates -name '*.crt'").lines()
                .map(l -> l.substring(l.lastIndexOf('/') + 1)).toList();
        assertEquals(List.of("wildcard_.test.local.crt"), certs);
    }

    @Test
    @Order(3)
    void badChangeKeepsUserSite() throws Exception {
        String sites = onNode("cat " + DIR + "/conf/spaas/sites.caddy");
        onNode("rm -f /tmp/codes /tmp/stop; (while [ ! -e /tmp/stop ]; do curl -sk --max-time 5 -o /dev/null"
                + " -w '%{http_code}\\n' --resolve moja.test.local:443:127.0.0.1 https://moja.test.local/ >> /tmp/codes;"
                + " done) >/dev/null 2>&1 &");
        DeployResult d;
        try (NodeExecutor ex = executors.forNode("gateway")) {
            byte[] bad = (new String(CaddyfileRenderer.emptyExternal(), StandardCharsets.UTF_8)
                    + "\nlose.test.local {\n\tnepostojeca_direktiva\n}\n").getBytes(StandardCharsets.UTF_8);
            d = new CaddyApplier().apply(ex, BASE, ClusterState.load(git).cluster().caddyTarget(), bad, Map.of());
        }
        onNode("touch /tmp/stop; sleep 1");
        assertFalse(d.ok());
        assertEquals(sites, onNode("cat " + DIR + "/conf/spaas/sites.caddy"));
        List<String> codes = onNode("cat /tmp/codes").lines().toList();
        assertFalse(codes.isEmpty());
        assertEquals(Set.of("200"), codes.stream().collect(Collectors.toSet()));
        assertTrue(https("who.test.local").contains("Name: whoami"));
    }

    @Test
    @Order(4)
    void disableRemovesRoutes() throws Exception {
        git.fetchAndFastForward();
        String dir = RepoPaths.serviceDir("whoami") + "/";
        Set<String> paths = git.listTree().stream().filter(p -> p.startsWith(dir)).collect(Collectors.toSet());
        assertFalse(paths.isEmpty());
        git.commit(Map.of(), paths, "whoami: uklonjen", "e2e");
        git.push();
        ok(external.disable("e2e"));

        git.fetchAndFastForward();
        assertFalse(ClusterState.load(git).cluster().externalCaddy());
        assertEquals("wildcard", https("who.test.local"));
        assertEquals("wildcard", https("spaas.test.local"));
        assertEquals("moja stranica", https("moja.test.local"));
    }

    @Test
    @Order(5)
    void userFilesAndContainerAreUntouched() throws Exception {
        ok(external.enable(CONTAINER, "e2e"));
        ChangeResult r = save("drugi", "drugi.test.local");
        assertNull(r.applyError(), r.applyError());
        assertTrue(https("drugi.test.local").contains("Name: drugi"));
        assertEquals(filesBefore, onNode(USER_FILES));
        assertEquals(containerBefore, onNode(USER_CONTAINER));
    }

    @Test
    @Order(6)
    void gitHasNoUserConfig() throws Exception {
        for (Path repo : List.of(bare, tmp.resolve("state/repo"))) {
            Process p = new ProcessBuilder("git", "-C", repo.toString(), "cat-file", "--batch-all-objects", "--batch")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String objects = new String(p.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertEquals(0, p.waitFor());
            assertTrue(objects.contains("caddy: vlastiti Caddy"), "objekti nisu pročitani: " + repo);
            assertFalse(objects.contains(TOKEN), "korisnikova tajna je u gitu: " + repo);
        }
        assertTrue(written.toString().contains("vlastiti Caddy uključen"));
        assertFalse(written.toString().contains(TOKEN), "korisnikova tajna je u poslu, auditu ili logu");
    }

    @Test
    @Order(7)
    void takeoverFromExternalKeepsSites() throws Exception {
        // spaas Caddy koristi image spaas-caddy; za tls internal je dovoljan obični caddy
        onNode("docker tag caddy:2.11.9 " + net.slavus.spaas.SpaasImages.caddy());
        // korisnikov *.test.local se ne može spojiti sa spaasovim: posao pada prije zaustavljanja Caddyja
        Job refused = jobs.get(takeover.start("gateway", "e2e")).orElseThrow();
        assertTrue(refused.await(JOB_TIMEOUT));
        assertEquals("failed", refused.snapshot().status(), refused.snapshot().toString());
        assertEquals(containerBefore, onNode(USER_CONTAINER));

        put(DIR + "/conf/Caddyfile", CADDYFILE.substring(0, CADDYFILE.indexOf("*.test.local")));
        filesBefore = onNode(USER_FILES);
        ok(takeover.start("gateway", "e2e"));

        git.fetchAndFastForward();
        ClusterConfig c = ClusterState.load(git).cluster();
        assertFalse(c.externalCaddy());
        assertTrue(c.caddy().takenOver());
        assertEquals("false", onNode("docker inspect -f '{{.State.Running}}' " + CONTAINER).strip());
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' spaas-caddy-caddy-1").strip());
        assertEquals("moja stranica", https("moja.test.local"));
        assertTrue(https("drugi.test.local").contains("Name: drugi"));
        assertTrue(https("spaas.test.local").contains("Name: gui"));
        String caddyfile = new String(git.read(RepoPaths.caddyfile()).orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(caddyfile.contains("import spaas/"), caddyfile);
        assertEquals(filesBefore, onNode(USER_FILES));
    }

    private static ChangeResult save(String svc, String domain) {
        git.fetchAndFastForward();
        String compose = """
                services:
                  %1$s:
                    image: traefik/whoami
                    restart: unless-stopped
                    command: --name %1$s
                    env_file: [.env]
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
                """.formatted(svc);
        ServiceSpec spec = new ServiceSpec(svc, "gateway", null, domain, new ServiceSpec.Expose(svc, 80), null, null,
                null);
        return changes.save(new ChangeRequest(svc, compose.getBytes(StandardCharsets.UTF_8), spec,
                List.<EnvEntry>of(), svc + ": deploy", true, git.head(), "e2e"));
    }

    private static void ok(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(JOB_TIMEOUT), "posao nije završio: " + job.snapshot().log());
        Job.Snapshot s = job.snapshot();
        written.append(s).append('\n');
        assertEquals(Job.OK, s.status(), s.toString());
    }

    /** Tijelo HTTPS odgovora s noda (kroz Caddy na 127.0.0.1:443); čeka dok odgovor nije 200. */
    private static String https(String host) throws Exception {
        String cmd = "curl -sk --max-time 10 -w '\\n%{http_code}' --resolve " + host + ":443:127.0.0.1 https://" + host
                + "/";
        String last = "";
        for (int i = 0; i < 30; i++) {
            Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
            last = r.getStdout() + r.getStderr();
            int nl = r.getStdout().lastIndexOf('\n');
            if (nl >= 0 && r.getStdout().substring(nl + 1).equals("200")) {
                return r.getStdout().substring(0, nl);
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("https://" + host + " nije vratio 200: " + last);
    }

    private static void put(String path, String content) {
        node.copyFileToContainer(Transferable.of(content.getBytes(StandardCharsets.UTF_8), 0644), path);
    }

    private static String onNode(String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }
}
