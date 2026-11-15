package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftDetector;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * Cijeli tok na pravom Dockeru: init klastera, Caddy na edge nodeu, servis kroz ChangeService, drift i ručni dio
 * Caddyfilea. Node je privilegirani docker:dind kontejner sa sshd-om; kontroler radi u ovom JVM-u.
 */
class SingleNodeE2EIT {

    private static final String BASE = "/apps";
    private static final String SVC = "whoami";
    private static final String DOMAIN = "who.test.local";
    private static final Duration T = Duration.ofMinutes(5);

    private static final String COMPOSE = """
            services:
              whoami:
                image: traefik/whoami
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, spaas-network]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "0.5", memory: 512M}
            networks:
              internal: {}
              spaas-network:
                external: true
            """;

    private static final String MANUAL = """
            ping.test.local {
            \ttls internal
            \trespond /ping "pong"
            }
            """;

    @TempDir static Path tmp;
    private static GenericContainer<?> node;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static ChangeService changes;
    private static DriftService drift;
    private static Supplier<String> identity;
    private static final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeAll
    static void start() throws Exception {
        Path keys = tmp.resolve("keys");
        Path state = tmp.resolve("state");
        Files.createDirectories(keys);
        // init ponovno koristi postojeći ključ; isti javni ključ dobiva root na nodeu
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
                        "--edge-port", String.valueOf(node.getMappedPort(22)),
                        // bez TOFU-a: otisak testnog noda (kontejner ovog testa)
                        "--edge-host-keys", SshNodeExecutor.probeHostKey(node.getHost(), node.getMappedPort(22))),
                keys, state, SshNodeExecutor::probeHostPublicKey, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        git = new JGitStore(state.resolve("repo"), repo, keys.resolve("id_ed25519"));
        executors = new SshNodeExecutors(git, keys.toString());
        identity = () -> AgeKeys.load(keys.resolve("age.key"));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        var db = driftDb();
        changes = new ChangeService(git, executors, audit, crypto, identity, new ServiceDeployer(),
                new CaddyApplier(), new net.slavus.spaas.change.ApplyState(db));
        drift = new DriftService(git, executors, audit, db, crypto, identity, new ServiceDeployer());
    }

    @AfterAll
    static void stop() {
        if (node != null) {
            node.stop();
        }
    }

    /** SQLite sa shemom iz Flyway migracije, kao u aplikaciji. */
    private static SQLiteDataSource driftDb() throws Exception {
        SQLiteDataSource ds = net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("spaas.db"));
        return ds;
    }

    @Test
    void serviceThroughCaddyDriftAndManualCaddyfile() throws Exception {
        startCaddy();

        // 3. servis kroz ChangeService
        ChangeResult first = save(List.of(new EnvEntry("WHOAMI_NAME", "e2e", false)), "whoami: prvi deploy");
        assertNull(first.applyError(), first.applyError());
        assertTrue(first.applied());

        // 4. promet kroz Caddy s noda
        String body = httpsOnNode(DOMAIN, "/");
        assertTrue(body.contains("Hostname:"), body);
        assertTrue(body.contains("Name: e2e"), body);

        // 5. ručna izmjena na nodeu → drift → pregazi
        String compose = BASE + "/" + SVC + "/compose.yml";
        onNode("sed -i 's/512M/640M/' " + compose);
        List<Drift> drifts = DriftDetector.check(ClusterState.load(git), executors, crypto, identity.get());
        assertEquals(1, drifts.size(), drifts.toString());
        assertEquals(SVC, drifts.get(0).service());
        assertTrue(drifts.get(0).diff().contains("640M"), drifts.get(0).diff());

        drift.overwrite(SVC, "e2e");
        String restored = onNode("cat " + compose);
        assertTrue(restored.contains("memory: 512M"), restored);
        assertFalse(restored.contains("640M"), restored);
        assertTrue(DriftDetector.check(ClusterState.load(git), executors, crypto, identity.get()).isEmpty());

        // 6. ručni dio Caddyfilea (na nodeu i u gitu) preživi novo spremanje servisa
        String nodeCaddyfile = BASE + "/caddy/conf/Caddyfile";
        String manual = "\n" + MANUAL;
        git.fetchAndFastForward();
        byte[] inGit = git.read(RepoPaths.caddyfile()).orElseThrow();
        git.commit(Map.of(RepoPaths.caddyfile(), concat(inGit, manual)), Set.of(), "caddy: ručni ping", "e2e");
        git.push();
        try (NodeExecutor edge = executors.forNode("gateway")) {
            byte[] onEdge = edge.read(nodeCaddyfile).orElseThrow();
            edge.write(nodeCaddyfile, concat(onEdge, manual), "0644");
        }

        ChangeResult second = save(List.of(new EnvEntry("WHOAMI_NAME", "e2e-2", false)), "whoami: drugo ime");
        assertNull(second.applyError(), second.applyError());
        assertNotEquals(first.commit(), second.commit());

        String gitCaddyfile = new String(git.read(RepoPaths.caddyfile()).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(gitCaddyfile.endsWith(CaddyfileRenderer.MARKER + "\n" + manual), gitCaddyfile);
        String edgeCaddyfile = onNode("cat " + nodeCaddyfile);
        assertEquals(gitCaddyfile, edgeCaddyfile);
        assertEquals("pong", httpsOnNode("ping.test.local", "/ping"));
        assertTrue(httpsOnNode(DOMAIN, "/").contains("Name: e2e-2"));
    }

    /**
     * 2. Caddy na edge nodeu iz deploy/gateway/caddy (image spaas-caddy, koji CaddyApplier traži); za tls internal ne
     * treba DNS plugin, pa je spaas-caddy ovdje samo tag za caddy:2.10.
     */
    private static void startCaddy() throws Exception {
        String compose = Files.readString(Path.of("../deploy/gateway/caddy/compose.yml"));
        assertTrue(net.slavus.spaas.SpaasImages.caddy().equals(net.slavus.spaas.caddy.CaddyCompose.image(compose)),
                "deploy/gateway/caddy/compose.yml više nema image: " + net.slavus.spaas.SpaasImages.caddy());

        String dir = BASE + "/caddy";
        try (NodeExecutor edge = executors.forNode("gateway")) {
            exec(edge, "docker pull -q caddy:2.10 && docker tag caddy:2.10 " + net.slavus.spaas.SpaasImages.caddy());
            exec(edge, "mkdir -p " + dir + "/conf " + dir + "/_data/data " + dir + "/_data/config");
            edge.write(dir + "/compose.yml", compose.getBytes(StandardCharsets.UTF_8), "0644");
            edge.write(dir + "/.env", new byte[0], "0600");
            edge.write(dir + "/conf/Caddyfile", git.read(RepoPaths.caddyfile()).orElseThrow(), "0644");
            exec(edge, "docker network create spaas-network");
            exec(edge, "docker compose -f " + dir + "/compose.yml up -d --wait");
        }
    }

    private static ChangeResult save(List<EnvEntry> env, String message) {
        git.fetchAndFastForward();
        ServiceSpec spec = new ServiceSpec(SVC, "gateway", null, DOMAIN, new ServiceSpec.Expose(SVC, 80), null, null,
                null);
        return changes.save(new ChangeRequest(SVC, COMPOSE.getBytes(StandardCharsets.UTF_8), spec, env, message,
                true, git.head(), "e2e"));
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

    private static String onNode(String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStderr());
        return r.getStdout();
    }

    private static void exec(NodeExecutor ex, String cmd) {
        ExecResult r = ex.exec(cmd, T);
        assertTrue(r.ok(), cmd + ": " + r.stdout() + r.stderr());
    }

    private static byte[] concat(byte[] a, String b) {
        byte[] tail = b.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[a.length + tail.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(tail, 0, out, a.length, tail.length);
        return out;
    }
}
