package net.slavus.spaas.drift;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class DriftDetectorTest {

    static final String COMPOSE = """
            services:
              n8n:
                image: n8nio/n8n:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
            """;

    static final String PS = "{\"Service\":\"n8n\",\"State\":\"running\",\"Health\":\"\"}\n";
    static final String DIR = "/services/n8n/";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    RecordingExecutor node;
    List<String> audits;
    SQLiteDataSource ds;
    byte[] composeBytes;
    byte[] appBytes;
    EnvFile repoEnv;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        composeBytes = COMPOSE.getBytes(StandardCharsets.UTF_8);
        appBytes = RepoYaml.write(new ServiceSpec("n8n", "edge", null, null, null, null, null, null));
        repoEnv = new EnvFile(List.of()).with("N8N_HOST", "n8n.test.local").with("PHP_SECRET", "stara-tajna");
        remoteCommit(Map.of(
                "cluster.yml", utf8("""
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        """),
                "nodes/edge.yml", utf8("""
                        name: edge
                        address: 127.0.0.1
                        hostKey: SHA256:x
                        """),
                "cluster/recipients.txt", utf8(age.recipient() + "\n"),
                "services/n8n/compose.yml", composeBytes,
                "services/n8n/app.yml", appBytes,
                "services/n8n/.env.age", crypto.encrypt(repoEnv.serialize(), List.of(age.recipient()))));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);

        node = nodeWith(composeBytes, appBytes, repoEnv.serialize());
        audits = new ArrayList<>();

        ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tmp.resolve("t.db"));
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("CREATE TABLE drift (service TEXT, node TEXT, detected_at TEXT, diff TEXT,"
                    + " PRIMARY KEY (service, node))");
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /** Node s datotekama servisa; sha256sum odgovara kao pravi alat (nedostajuće datoteke samo u stderr). */
    private RecordingExecutor nodeWith(byte[] compose, byte[] app, byte[] env) {
        RecordingExecutor ex = new RecordingExecutor();
        if (compose != null) ex.write(DIR + "compose.yml", compose, "644");
        if (app != null) ex.write(DIR + "app.yml", app, "644");
        if (env != null) ex.write(DIR + ".env", env, "600");
        ex.events().clear();
        ex.when(c -> c.startsWith("sha256sum "), () -> {
            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            for (String f : List.of("compose.yml", "app.yml", ".env")) {
                var b = ex.read(DIR + f);
                try {
                    if (b.isPresent()) out.append(sha(b.get())).append("  ").append(DIR).append(f).append('\n');
                    else err.append("sha256sum: ").append(DIR).append(f).append(": No such file or directory\n");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return new ExecResult(err.isEmpty() ? 0 : 1, out.toString(), err.toString());
        });
        ex.when(" ps --format json", new ExecResult(0, PS, ""));
        return ex;
    }

    private DriftService service() {
        return service(n -> node);
    }

    private DriftService service(net.slavus.spaas.change.NodeExecutors executors) {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new DriftService(store, executors, audit, ds, crypto, age::identity, deployer);
    }

    private List<Drift> detect() {
        return DriftDetector.check(ClusterState.load(store), n -> node, crypto, age.identity());
    }

    private String remoteCommit(Map<String, byte[]> files) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.write(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            String id = g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call().name();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return id;
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }

    private void driftNode() {
        String changed = COMPOSE.replace("memory: 512M", "memory: 6144M");
        EnvFile env = repoEnv.with("PHP_SECRET", "nova-tajna-123");
        node = nodeWith(utf8(changed), appBytes, env.serialize());
    }

    @Test
    void noDriftWhenHashesMatch() {
        assertEquals(List.of(), detect());

        assertEquals(1, node.commands().size(), node.commands().toString());
        assertTrue(node.commands().get(0).startsWith("sha256sum /services/n8n/compose.yml"), node.commands().get(0));
    }

    @Test
    void driftShowsUnifiedDiffAndEnvKeysOnly() {
        driftNode();

        List<Drift> drifts = detect();

        assertEquals(1, drifts.size());
        Drift d = drifts.get(0);
        assertEquals("n8n", d.service());
        assertEquals("edge", d.node());
        assertTrue(d.diff().lines().anyMatch(l -> l.startsWith("+") && l.contains("memory: 6144M")), d.diff());
        assertTrue(d.diff().lines().anyMatch(l -> l.startsWith("-") && l.contains("memory: 512M")), d.diff());
        assertTrue(d.diff().lines().anyMatch(l -> l.equals("~ PHP_SECRET")), d.diff());
        assertFalse(d.diff().contains("nova-tajna-123"), d.diff());
        assertFalse(d.diff().contains("stara-tajna"), d.diff());
        assertFalse(d.diff().contains("N8N_HOST"), d.diff());
    }

    @Test
    void nodeEnvWithExportAndApostropheDoesNotHideComposeDiff() {
        String changed = COMPOSE.replace("memory: 512M", "memory: 6144M");
        byte[] env = "export A=1\nPHP_SECRET=\"it's\"\n".getBytes(StandardCharsets.UTF_8);
        node = nodeWith(utf8(changed), appBytes, env);

        List<Drift> drifts = detect();

        assertEquals(1, drifts.size());
        String diff = drifts.get(0).diff();
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("+") && l.contains("memory: 6144M")), diff);
        assertTrue(diff.contains("=== .env ==="), diff);
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("! ") && l.contains("PHP_SECRET")), diff);
        assertFalse(diff.contains("it's"), diff);
    }

    @Test
    void missingFileOnNodeIsDrift() {
        node = nodeWith(composeBytes, null, repoEnv.serialize());

        List<Drift> drifts = detect();

        assertEquals(1, drifts.size());
        assertTrue(drifts.get(0).diff().contains("datoteka nedostaje na nodeu"), drifts.get(0).diff());
    }

    @Test
    void acceptCreatesCommit() {
        driftNode();
        DriftService svc = service();
        assertEquals(1, svc.check().size());
        assertEquals(1, svc.list().size());

        svc.accept("n8n", "ana");

        JGitStore remote = remote();
        assertEquals("n8n: prihvaćena ručna izmjena s edge", remote.log(1, null).get(0).message());
        assertEquals("ana", remote.log(1, null).get(0).author());
        assertArrayEquals(utf8(COMPOSE.replace("memory: 512M", "memory: 6144M")),
                remote.read("services/n8n/compose.yml").orElseThrow());
        EnvFile env = EnvFile.parse(crypto.decrypt(remote.read("services/n8n/.env.age").orElseThrow(),
                age.identity()));
        assertEquals("nova-tajna-123", env.entries().stream()
                .filter(e -> e.key().equals("PHP_SECRET")).findFirst().orElseThrow().value());
        assertEquals(List.of(), svc.list());
        assertEquals(List.of("ana|drift prihvaćen|n8n"), audits);
        assertEquals(List.of(), detect());
    }

    @Test
    void overwriteRedeploys() {
        driftNode();
        DriftService svc = service();
        svc.check();
        String head = store.head();

        svc.overwrite("n8n", "ana");

        assertEquals(head, store.head());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("up -d")), node.commands().toString());
        assertArrayEquals(composeBytes, node.read(DIR + "compose.yml").orElseThrow());
        assertArrayEquals(repoEnv.serialize(), node.read(DIR + ".env").orElseThrow());
        assertEquals(List.of(), svc.list());
        assertEquals(List.of("ana|drift pregažen|n8n"), audits);
    }

    @Test
    void unreachableNodeKeepsOldRowsAndRecordsError() {
        driftNode();
        DriftService svc = service();
        assertEquals(1, svc.check().size());

        DriftService broken = service(n -> {
            throw new IllegalStateException("veza odbijena");
        });
        List<Drift> after = broken.check();

        assertEquals(1, after.size());
        assertEquals(1, broken.list().size());
        assertTrue(broken.lastError().contains("veza odbijena"), broken.lastError());
        assertTrue(broken.lastError().contains("n8n"), broken.lastError());

        assertEquals(1, svc.check().size());
        assertNull(svc.lastError());
    }

    @Test
    void acceptRejectsNodeFilesThatViolateRulesAndCommitsNothing() {
        String bad = COMPOSE.replace("restart: unless-stopped", "restart: always");
        node = nodeWith(utf8(bad), appBytes, repoEnv.serialize());
        DriftService svc = service();
        assertEquals(1, svc.check().size());
        String head = store.head();

        var e = assertThrows(net.slavus.spaas.change.ValidationException.class, () -> svc.accept("n8n", "ana"));

        assertTrue(e.violations().stream().anyMatch(v -> v.code().equals("RESTART_POLICY")), e.violations()::toString);
        assertEquals(head, store.head());
        assertEquals(head, remote().head());
        assertEquals(1, svc.list().size());
        assertEquals(List.of(), audits);
    }
}
