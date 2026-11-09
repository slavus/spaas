package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import net.slavus.spaas.adopt.AdoptService;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.adopt.ComposeProjectInfo;
import net.slavus.spaas.adopt.ContainerInfo;
import net.slavus.spaas.adopt.ConversionPlan;
import net.slavus.spaas.adopt.ConversionService;
import net.slavus.spaas.adopt.DiscoveryReport;
import net.slavus.spaas.adopt.NodeDiscovery;
import net.slavus.spaas.adopt.ProxyInfo;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;

/**
 * Preuzimanje postojećeg servera na pravom Dockeru. Na dind nodeu se prije testa složi stanje kakvo korisnik ima
 * ({@code /apps/caddy} s vlastitim Caddyjem, {@code /apps/demo} s dvije compose datoteke, .env-om s tajnom, bind
 * datotekama i imenovanim volumenom, samostalni kontejner), pa kontroler u ovom JVM-u otkriva, uvozi, preuzima
 * Caddy i usklađuje servise.
 */
class AdoptE2EIT {

    private static final String BASE = "/apps";
    private static final String TOKEN = "e2e-tajna-5f3a9c71";
    private static final String DEMO_SVC = "demo-app";
    private static final String BROKEN_SVC = "broken-app";
    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);

    private static final String CADDY_COMPOSE = """
            services:
              caddy:
                image: caddy:2.10
                restart: unless-stopped
                ports:
                  - "80:80"
                  - "443:443"
                volumes:
                  - ./Caddyfile:/etc/caddy/Caddyfile
                  - data:/data
                networks: [proxy]
            volumes:
              data: {}
            networks:
              proxy:
                external: true
            """;

    private static final String CADDYFILE = """
            {
            \temail admin@test.local
            }

            old.test.local {
            \ttls internal
            \treverse_proxy demo-web-1:80
            }
            """;

    private static final String DEMO_COMPOSE = """
            services:
              web:
                image: traefik/whoami
                restart: unless-stopped
                command: --name ${DEMO_TOKEN}
                ports:
                  - "8080:80"
                volumes:
                  - demo_data:/data
                networks: [proxy]
            volumes:
              demo_data: {}
            networks:
              proxy:
                external: true
            """;

    /** Bind datoteke: s nastavkom ({@code whoami.conf}) i bez njega ({@code motd}, kao {@code ./Caddyfile}). */
    private static final String DEMO_OVERRIDE = """
            services:
              web:
                volumes:
                  - ./whoami.conf:/etc/whoami.conf:ro
                  - ./motd:/etc/motd:ro
            """;

    private static final String BROKEN_COMPOSE = """
            services:
              web:
                image: traefik/whoami
                restart: unless-stopped
                ports:
                  - "8081:80"
            """;

    @TempDir static Path tmp;
    private static GenericContainer<?> node;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static JobService jobs;
    private static AdoptService adopt;
    private static CaddyTakeover takeover;
    private static ConversionService conversion;
    private static final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeAll
    static void start() throws Exception {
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
        existingServer();

        // 1. init --tls internal s --edge-port
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String repo = bare.toUri().toString();
        var out = new ByteArrayOutputStream();
        int code = InitCommand.init(List.of("init",
                        "--base-domain", "test.local",
                        "--acme-email", "admin@test.local",
                        "--repo", repo,
                        "--tls", "internal",
                        "--edge-address", node.getHost(),
                        "--edge-port", String.valueOf(node.getMappedPort(22))),
                keys, state, SshNodeExecutor::probeHostPublicKey, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        git = new JGitStore(state.resolve("repo"), repo, keys.resolve("id_ed25519"));
        executors = new SshNodeExecutors(git, keys.toString());
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        jobs = new JobService(audit);
        adopt = new AdoptService(git, executors, audit, crypto);
        takeover = new CaddyTakeover(git, executors, jobs, 12, Duration.ofSeconds(5));
        conversion = new ConversionService(git, executors, jobs, new ApplyState(TestDb.create(tmp.resolve("spaas.db"))),
                crypto, () -> AgeKeys.load(keys.resolve("age.key")), new ServiceDeployer(), new CaddyApplier(), 12,
                Duration.ofSeconds(5));
    }

    @AfterAll
    static void stop() {
        if (node != null) {
            node.stop();
        }
    }

    /** Postojeće stanje na nodeu, složeno ručno kao kod korisnika (bez spaasa). */
    private static void existingServer() throws Exception {
        onNode("mkdir -p " + BASE + "/caddy " + BASE + "/demo " + BASE + "/broken");
        put(BASE + "/caddy/compose.yml", CADDY_COMPOSE);
        put(BASE + "/caddy/Caddyfile", CADDYFILE);
        put(BASE + "/demo/compose.yml", DEMO_COMPOSE);
        put(BASE + "/demo/compose.override.yml", DEMO_OVERRIDE);
        put(BASE + "/demo/.env", "DEMO_TOKEN=" + TOKEN + "\n");
        put(BASE + "/demo/whoami.conf", "greeting = zdravo\n");
        put(BASE + "/demo/motd", "dobrodošli\n");
        put(BASE + "/broken/compose.yml", BROKEN_COMPOSE);
        onNode("docker network create proxy");
        onNode("cd " + BASE + "/demo && docker compose -f compose.yml -f compose.override.yml up -d --wait");
        onNode("cd " + BASE + "/broken && docker compose up -d --wait");
        onNode("cd " + BASE + "/caddy && docker compose up -d --wait");
        onNode("docker run -d --name standalone --restart unless-stopped traefik/whoami");
        // spaas Caddy koristi image spaas/caddy; za tls internal je dovoljan obični caddy
        onNode("docker tag caddy:2.10 spaas/caddy");
        assertTrue(httpsOnNode("old.test.local", "/").contains("Name: " + TOKEN), "stari Caddy ne radi");
        assertEquals("200", httpOnNode(8080));
        assertEquals("200", httpOnNode(8081));
    }

    @Test
    void adoptsExistingServer() throws Exception {
        // 1. (nastavak) edge node s basePath /apps
        git.fetchAndFastForward();
        NodeConfig edge = ClusterState.load(git).nodes().get("edge");
        NodeConfig withBase = new NodeConfig(edge.name(), edge.address(), edge.sshPort(), edge.sshUser(),
                edge.hostKey(), edge.wgIp(), edge.labels(), edge.profiles(), edge.mode(), BASE);
        git.commit(Map.of(RepoPaths.nodeYml("edge"), RepoYaml.write(withBase)), Set.of(), "nodeovi: edge na /apps",
                "e2e");
        git.push();

        // 2. otkrivanje
        DiscoveryReport report;
        try (NodeExecutor ex = executors.forNode("edge")) {
            report = NodeDiscovery.discover(ex);
        }
        List<String> projects = report.projects().stream().map(ComposeProjectInfo::name).toList();
        assertTrue(projects.containsAll(List.of("caddy", "demo")), projects.toString());
        List<ProxyInfo> caddies = report.proxies().stream().filter(p -> p.image().startsWith("caddy")).toList();
        assertEquals(1, caddies.size(), report.proxies().toString());
        assertEquals("caddy", caddies.get(0).project());
        assertEquals(BASE + "/caddy/Caddyfile", caddies.get(0).configHostPath());
        assertTrue(report.standalone().stream().map(ContainerInfo::name).anyMatch("standalone"::equals),
                report.standalone().toString());

        // 3. uvoz: na nodeu se ništa ne mijenja
        String before = nodeFingerprint();
        AdoptService.ImportResult imported = adopt.importProject("edge", "demo", DEMO_SVC, "e2e");
        adopt.importProject("edge", "broken", BROKEN_SVC, "e2e");
        assertEquals(before, nodeFingerprint(), "uvoz je promijenio nešto na nodeu");
        git.fetchAndFastForward();
        assertFalse(imported.commit().isBlank());
        ServiceSpec demo = ClusterState.load(git).services().get(DEMO_SVC);
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, demo.adoption().state());
        assertEquals(List.of("compose.yml", "compose.override.yml"), demo.adoption().composeFiles());

        // 4. preuzimanje Caddyja
        String userCaddy = onNode("sha256sum " + BASE + "/caddy/compose.yml " + BASE + "/caddy/Caddyfile");
        CaddyTakeover.TakeoverPlan tp = takeover.plan("edge");
        assertEquals("spaas-caddy", tp.dir());
        Job.Snapshot taken = awaitJob(takeover.start("edge", "e2e"));
        assertEquals(Job.OK, taken.status(), taken.log());
        assertTrue(httpsOnNode("old.test.local", "/").contains("Name: " + TOKEN));
        assertEquals("false", onNode("docker inspect -f '{{.State.Running}}' caddy-caddy-1").strip());
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' spaas-caddy-caddy-1").strip());
        assertEquals(userCaddy, onNode("sha256sum " + BASE + "/caddy/compose.yml " + BASE + "/caddy/Caddyfile"),
                "korisnikove datoteke Caddyja su promijenjene");
        git.fetchAndFastForward();
        ClusterConfig.CaddyState caddyState = ClusterState.load(git).cluster().caddy();
        assertTrue(caddyState.takenOver());
        assertEquals("spaas-caddy", caddyState.dir());

        // 5. usklađivanje demo s domenom demo.test.local
        String demoSources = onNode("cd " + BASE + "/demo && sha256sum compose.yml compose.override.yml .env"
                + " whoami.conf motd");
        ConversionPlan cp = conversion.plan(DEMO_SVC, "demo.test.local", null, null);
        assertEquals(List.of("8080:80"), cp.originalPorts());
        assertTrue(cp.volumeMoves().contains("vol:demo_demo_data -> _data/web"), cp.volumeMoves().toString());
        String confMove = move(cp, "bind:" + BASE + "/demo/whoami.conf");
        String motdMove = move(cp, "bind:" + BASE + "/demo/motd");
        assertTrue(confMove.endsWith("/whoami.conf"), "whoami.conf mora biti bind datoteka: " + confMove);
        assertTrue(motdMove.endsWith("/motd"), "motd mora biti bind datoteka: " + motdMove);

        Job.Snapshot converted = awaitJob(conversion.start(DEMO_SVC, "demo.test.local", null, null, "e2e"));
        assertEquals(Job.OK, converted.status(), converted.log());
        assertTrue(httpsOnNode("demo.test.local", "/").contains("Name: " + TOKEN));
        assertNotEquals("200", httpOnNode(8080), "port 8080 i dalje odgovara");
        git.fetchAndFastForward();
        ClusterState afterConversion = ClusterState.load(git);
        assertEquals(ServiceSpec.Adoption.State.MANAGED,
                afterConversion.services().get(DEMO_SVC).adoption().state());
        String committed = new String(afterConversion.compose(DEMO_SVC), StandardCharsets.UTF_8);
        assertTrue(committed.contains("${DEMO_TOKEN}"), committed);
        assertFalse(committed.contains(TOKEN), "tajna je u gitu: " + committed);
        // bind datoteke su kopirane kao datoteke i montirane na isto odredište
        String mounts = onNode("docker inspect -f '{{range .Mounts}}{{.Source}}={{.Destination}} {{end}}' "
                + DEMO_SVC + "-web-1");
        String confFile = BASE + "/" + DEMO_SVC + "/_data/" + confMove.substring(confMove.indexOf("_data/") + 6);
        String motdFile = BASE + "/" + DEMO_SVC + "/_data/" + motdMove.substring(motdMove.indexOf("_data/") + 6);
        assertTrue(mounts.contains(confFile + "=/etc/whoami.conf"), mounts);
        assertTrue(mounts.contains(motdFile + "=/etc/motd"), mounts);
        assertEquals("greeting = zdravo\n", onNode("cat " + confFile));
        assertEquals("dobrodošli\n", onNode("cat " + motdFile));
        assertEquals(demoSources, onNode("cd " + BASE + "/demo && sha256sum compose.yml compose.override.yml .env"
                + " whoami.conf motd"), "izvorne datoteke demo projekta su promijenjene");

        // 6. pokvarena provjera domene (pogrešan port) → povratak, izvorni projekt radi
        Job.Snapshot broken = awaitJob(conversion.start(BROKEN_SVC, "broken.test.local", "web", 81, "e2e"));
        assertEquals(Job.ROLLED_BACK, broken.status(), broken.log());
        assertEquals("200", httpOnNode(8081));
        git.fetchAndFastForward();
        ServiceSpec brokenSpec = ClusterState.load(git).services().get(BROKEN_SVC);
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, brokenSpec.adoption().state());
        assertEquals("broken", brokenSpec.adoption().project());
        // usklađeni servis i dalje radi nakon povratka drugog
        assertTrue(httpsOnNode("demo.test.local", "/").contains("Name: " + TOKEN));
    }

    private static String move(ConversionPlan p, String prefix) {
        return p.volumeMoves().stream().filter(m -> m.startsWith(prefix + " -> ")).findFirst()
                .orElseThrow(() -> new AssertionError("nema premještanja " + prefix + ": " + p.volumeMoves()));
    }

    private static Job.Snapshot awaitJob(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(JOB_TIMEOUT), "posao nije završio: " + job.snapshot().log());
        return job.snapshot();
    }

    /** Hashevi datoteka ispod /apps i stanje kontejnera. */
    private static String nodeFingerprint() throws Exception {
        return onNode("find " + BASE + " -type f -exec sha256sum {} + | sort")
                + onNode("docker ps -a --format '{{.Names}} {{.State}} {{.Ports}}' | sort");
    }

    /** HTTP kod s noda za {@code http://127.0.0.1:<port>/} ({@code 000} kad nitko ne odgovara). */
    private static String httpOnNode(int port) throws Exception {
        Container.ExecResult r = node.execInContainer("sh", "-c",
                "curl -s -o /dev/null --max-time 5 -w '%{http_code}' http://127.0.0.1:" + port + "/");
        return r.getStdout().strip();
    }

    /** Tijelo HTTPS odgovora s noda (kroz Caddy na 127.0.0.1:443); čeka dok odgovor nije 200. */
    private static String httpsOnNode(String host, String path) throws Exception {
        String cmd = "curl -sk --max-time 10 -w '\\n%{http_code}' --resolve " + host + ":443:127.0.0.1 https://"
                + host + path;
        String last = "";
        for (int i = 0; i < 30; i++) {
            Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
            last = r.getStdout() + r.getStderr();
            int nl = r.getStdout().lastIndexOf('\n');
            if (nl >= 0 && r.getStdout().substring(nl + 1).equals("200")) {
                return r.getStdout().substring(0, nl);
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("https://" + host + path + " nije vratio 200: " + last);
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
