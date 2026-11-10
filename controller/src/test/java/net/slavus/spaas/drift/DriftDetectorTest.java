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

        // sve migracije: drift i stanje primjene (oznaka „samo commitaj“)
        ds = net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db"));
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

    /**
     * „Samo commitaj“: razlika noda je commit koji još nije primijenjen. Prihvaćanje stanja noda bi ga tiho poništilo,
     * pa traži izričitu potvrdu; „Pregazi“ (primijeni) briše oznaku.
     */
    @Test
    void acceptOfCommitOnlyServiceNeedsExplicitRevertAndOverwriteClearsMarker() {
        driftNode();
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();
        String head = store.head();

        var e = assertThrows(net.slavus.spaas.change.ValidationException.class, () -> svc.accept("n8n", "ana"));
        assertEquals("COMMIT_NOT_APPLIED", e.violations().get(0).code());
        assertEquals(head, store.head());

        svc.overwrite("n8n", "ana");
        assertTrue(applyState.commitOnly("n8n").isEmpty());
    }

    @Test
    void acceptWithExplicitRevertClearsCommitOnlyMarker() {
        driftNode();
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();

        svc.accept("n8n", "ana", true);

        assertTrue(applyState.commitOnly("n8n").isEmpty());
        assertEquals("n8n: prihvaćena ručna izmjena s edge", remote().log(1, null).get(0).message());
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

    /** „Pregazi“ dok servis vraća backup (ili ga briše): compose up bi se preklopio s poslom koji drži servis. */
    @Test
    void overwriteRefusedWhileServiceIsBusy() {
        driftNode();
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        busy.claim("n8n", "vraćanje backupa");
        DriftService svc = new DriftService(store, n -> node, new Audit() { @Override public void record(String u, String a, String o) {} }, ds, crypto, age::identity,
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)), busy,
                new net.slavus.spaas.node.NodeOps());
        svc.check();

        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> svc.overwrite("n8n", "ana"));

        assertTrue(node.commands().stream().noneMatch(c -> c.contains("up -d")), node.commands().toString());
        assertEquals(1, svc.list().size());
    }

    /** Pregazivanje drži node servisa (NodeOps) za vrijeme compose upa; zauzet node odbija s NODE_BUSY. */
    @Test
    void overwriteHoldsServiceNodeAndRefusesBusyNode() {
        driftNode();
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = Duration.ofMillis(20);
        List<String> heldDuringUp = new ArrayList<>();
        node.when(c -> c.contains("up -d"), () -> {
            heldDuringUp.add(ops.busy("edge").orElse("-"));
            return new ExecResult(0, "", "");
        });
        DriftService svc = new DriftService(store, n -> node, new Audit() { @Override public void record(String u, String a, String o) {} }, ds, crypto, age::identity,
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)),
                new net.slavus.spaas.change.ServiceBusy(), ops);
        svc.check();

        ops.claim("edge", "restart noda");
        assertThrows(net.slavus.spaas.node.NodeBusyException.class, () -> svc.overwrite("n8n", "ana"));
        assertTrue(heldDuringUp.isEmpty(), heldDuringUp.toString());
        ops.release("edge");

        assertNull(svc.overwrite("n8n", "ana"));
        assertEquals(List.of("pregazivanje drifta servisa n8n"), heldDuringUp);
        assertTrue(ops.busy("edge").isEmpty());
    }

    /**
     * „Primijeni“ samo commitanog servisa primjenjuje i Caddyfile iz gita odmah (ne čeka watcher, kojeg bez
     * spaas.repo-url nema), a Caddy ne ostaje na čekanju.
     */
    @Test
    void overwriteOfCommitOnlyServiceAppliesCaddyfileImmediately() {
        driftNode();
        node.spaasCaddy("/services/caddy");
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();

        assertNull(svc.overwrite("n8n", "ana"));

        assertTrue(node.writes().stream().anyMatch(w -> w.path().equals("/services/caddy/conf/Caddyfile.new")),
                node.writes().toString());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("caddy reload")), node.commands().toString());
        assertFalse(applyState.caddyPending());
        assertTrue(applyState.commitOnly("n8n").isEmpty());
    }

    /** Caddy koji se ne može primijeniti: servis je primijenjen, greška se vraća, a Caddy ostaje watcheru. */
    @Test
    void overwriteOfCommitOnlyServiceReportsCaddyFailureAndLeavesItPending() {
        driftNode();
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();

        String err = svc.overwrite("n8n", "ana");

        assertNotNull(err);
        assertTrue(applyState.caddyPending());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("up -d")), node.commands().toString());
        assertTrue(applyState.commitOnly("n8n").isEmpty());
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

    static final String SRC = "/opt/demo/";
    static final String DEMO_BASE = """
            services:
              app:
                image: demo:1
                restart: always
                ports: ["8080:80"]
            """;
    static final String DEMO_PROD = """
            services:
              app:
                environment: [MODE=prod]
            """;
    static final byte[] DEMO_ENV_GIT = "A=1\nSECRET_KEY=stara-vrijednost\n".getBytes(StandardCharsets.UTF_8);
    static final byte[] DEMO_ENV_NODE = "# komentar\nexport A=1\nSECRET_KEY=\"stara-vrijednost\"\n"
            .getBytes(StandardCharsets.UTF_8);

    /** Preuzeti servis demo (pravila ne vrijede, restart: always je dopušten) s dvije compose datoteke i .env. */
    private void commitAdoptedDemo(boolean withEnv) throws Exception {
        Map<String, byte[]> files = new java.util.HashMap<>(Map.of(
                "services/demo/app.yml", RepoYaml.write(new ServiceSpec("demo", "edge", null, null, null, null,
                        null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/demo",
                                "demo", List.of("docker-compose.yml", "prod/override.yml"), List.of()))),
                "services/demo/source/docker-compose.yml", utf8(DEMO_BASE),
                "services/demo/source/prod/override.yml", utf8(DEMO_PROD)));
        if (withEnv) {
            files.put("services/demo/source/.env.age", crypto.encrypt(DEMO_ENV_GIT, List.of(age.recipient())));
        }
        remoteCommit(files);
        store.fetchAndFastForward();
    }

    /**
     * Node s neizmijenjenim datotekama servisa n8n i izvornim datotekama demo (null = nema datoteke);
     * sha256sum radi za bilo koje putanje kao pravi alat.
     */
    private void adoptedNode(String base, String prod, byte[] env) {
        RecordingExecutor ex = new RecordingExecutor();
        ex.write(DIR + "compose.yml", composeBytes, "644");
        ex.write(DIR + "app.yml", appBytes, "644");
        ex.write(DIR + ".env", repoEnv.serialize(), "600");
        if (base != null) ex.write(SRC + "docker-compose.yml", utf8(base), "644");
        if (prod != null) ex.write(SRC + "prod/override.yml", utf8(prod), "644");
        if (env != null) ex.write(SRC + ".env", env, "600");
        ex.events().clear();
        String[] last = new String[1];
        ex.when(c -> {
            last[0] = c;
            return c.startsWith("sha256sum ");
        }, () -> {
            StringBuilder out = new StringBuilder();
            for (String p : last[0].substring("sha256sum ".length()).split(" ")) {
                var b = ex.read(p);
                try {
                    if (b.isPresent()) out.append(sha(b.get())).append("  ").append(p).append('\n');
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return new ExecResult(0, out.toString(), "");
        });
        node = ex;
    }

    private List<Drift> demoDrifts() {
        return detect().stream().filter(d -> d.service().equals("demo")).toList();
    }

    @Test
    void adoptedServiceComparesSourceFiles() throws Exception {
        commitAdoptedDemo(true);
        adoptedNode(DEMO_BASE, DEMO_PROD, DEMO_ENV_NODE);

        assertEquals(List.of(), detect(), "isti sadržaj, .env samo drugačijeg oblika: nema drifta");
        assertTrue(node.commands().stream().anyMatch(c -> c.startsWith("sha256sum ")
                && c.contains("/opt/demo/docker-compose.yml") && c.contains("/opt/demo/prod/override.yml")),
                node.commands().toString());

        adoptedNode(DEMO_BASE, DEMO_PROD.replace("MODE=prod", "MODE=dev"),
                "A=1\nSECRET_KEY=nova-vrijednost\nNEW=1\n".getBytes(StandardCharsets.UTF_8));
        List<Drift> drifts = demoDrifts();

        assertEquals(1, drifts.size(), detect().toString());
        String diff = drifts.get(0).diff();
        assertEquals("edge", drifts.get(0).node());
        assertTrue(diff.contains("=== prod/override.yml ==="), diff);
        assertFalse(diff.contains("=== docker-compose.yml ==="), diff);
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("+") && l.contains("MODE=dev")), diff);
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("-") && l.contains("MODE=prod")), diff);
        assertTrue(diff.contains("=== .env ==="), diff);
        assertTrue(diff.lines().anyMatch(l -> l.equals("~ SECRET_KEY")), diff);
        assertTrue(diff.lines().anyMatch(l -> l.equals("+ NEW")), diff);
        assertFalse(diff.contains("vrijednost"), diff);
        assertFalse(diff.lines().anyMatch(l -> l.equals("~ A") || l.equals("+ A") || l.equals("- A")), diff);
    }

    @Test
    void adoptedServiceWithoutEnvOnBothSidesHasNoDrift() throws Exception {
        commitAdoptedDemo(false);
        adoptedNode(DEMO_BASE, DEMO_PROD, null);

        assertEquals(List.of(), demoDrifts());
    }

    @Test
    void adoptedMissingSourceFileIsDrift() throws Exception {
        commitAdoptedDemo(true);
        adoptedNode(null, DEMO_PROD, null);

        String diff = demoDrifts().get(0).diff();

        assertTrue(diff.contains("=== docker-compose.yml ==="), diff);
        assertTrue(diff.contains("=== .env ===\n" + DriftDetector.MISSING), diff);
    }

    @Test
    void adoptedOverwriteRestoresSourceFilesAndRunsOriginalUp() throws Exception {
        commitAdoptedDemo(true);
        adoptedNode(DEMO_BASE, DEMO_PROD.replace("MODE=prod", "MODE=dev"), "A=2\n".getBytes(StandardCharsets.UTF_8));
        DriftService svc = service();
        svc.check();
        node.events().clear();
        String head = store.head();

        svc.overwrite("demo", "ana");

        assertEquals(head, store.head());
        assertArrayEquals(utf8(DEMO_PROD), node.read(SRC + "prod/override.yml").orElseThrow());
        assertArrayEquals(utf8(DEMO_BASE), node.read(SRC + "docker-compose.yml").orElseThrow());
        var envWrite = node.writes().stream().filter(w -> w.path().equals(SRC + ".env")).findFirst().orElseThrow();
        assertEquals("0600", envWrite.mode());
        assertEquals(EnvFile.parse(DEMO_ENV_GIT), EnvFile.parse(envWrite.content()));
        assertTrue(node.writes().stream().filter(w -> w.path().endsWith(".yml")).allMatch(w -> w.mode().equals("0644")));
        assertTrue(node.writes().stream().noneMatch(w -> w.path().startsWith("/services/demo")), node.writes()::toString);
        assertEquals(List.of("docker compose --project-directory /opt/demo -p demo -f /opt/demo/docker-compose.yml"
                + " -f /opt/demo/prod/override.yml up -d"), node.commands());
        assertTrue(svc.list().stream().noneMatch(d -> d.service().equals("demo")));
        assertEquals(List.of("ana|drift pregažen|demo"), audits);
    }

    @Test
    void adoptedAcceptCommitsNodeFilesWithoutRuleValidation() throws Exception {
        commitAdoptedDemo(true);
        String changed = DEMO_BASE.replace("demo:1", "demo:2");
        adoptedNode(changed, DEMO_PROD, "export A=3\nSECRET_KEY=\"nova\"\n".getBytes(StandardCharsets.UTF_8));
        DriftService svc = service();
        assertEquals(1, svc.check().size());

        svc.accept("demo", "ana");

        JGitStore remote = remote();
        assertEquals("demo: prihvaćena ručna izmjena s edge", remote.log(1, null).get(0).message());
        assertArrayEquals(utf8(changed), remote.read("services/demo/source/docker-compose.yml").orElseThrow());
        assertArrayEquals(utf8(DEMO_PROD), remote.read("services/demo/source/prod/override.yml").orElseThrow());
        assertTrue(remote.read("services/demo/compose.yml").isEmpty());
        EnvFile env = EnvFile.parse(crypto.decrypt(remote.read("services/demo/source/.env.age").orElseThrow(),
                age.identity()));
        assertEquals(new EnvFile(List.of()).with("A", "3").with("SECRET_KEY", "nova"), env);
        assertEquals(List.of(), svc.list());
        assertEquals(List.of("ana|drift prihvaćen|demo"), audits);
        assertEquals(List.of(), demoDrifts());
    }

    static final String DEMO_SECRET = DEMO_BASE.replace("restart: always",
            "restart: always\n    environment: [DB_PASSWORD=hunter22]");

    /** Kao {@link #commitAdoptedDemo}, ali docker-compose.yml ima doslovnu tajnu i u gitu je šifriran. */
    private void commitEncryptedDemo() throws Exception {
        remoteCommit(Map.of(
                "services/demo/app.yml", RepoYaml.write(new ServiceSpec("demo", "edge", null, null, null, null,
                        null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/demo",
                                "demo", List.of("docker-compose.yml", "prod/override.yml"), List.of()))),
                "services/demo/source/docker-compose.yml.age",
                crypto.encrypt(utf8(DEMO_SECRET), List.of(age.recipient())),
                "services/demo/source/prod/override.yml", utf8(DEMO_PROD)));
        store.fetchAndFastForward();
    }

    @Test
    void encryptedSourceIsComparedDecryptedAndDiffHidesContent() throws Exception {
        commitEncryptedDemo();
        adoptedNode(DEMO_SECRET, DEMO_PROD, null);

        assertEquals(List.of(), demoDrifts(), "isti dešifrirani sadržaj: nema drifta");

        adoptedNode(DEMO_SECRET.replace("demo:1", "demo:2"), DEMO_PROD, null);
        String diff = demoDrifts().get(0).diff();

        assertTrue(diff.contains("=== docker-compose.yml ==="), diff);
        assertFalse(diff.contains("hunter22") || diff.contains("demo:2"), "sadržaj s tajnama se ne prikazuje: " + diff);
    }

    @Test
    void encryptedSourceOverwriteWritesDecryptedFile() throws Exception {
        commitEncryptedDemo();
        adoptedNode(DEMO_BASE, DEMO_PROD, null);

        service().overwrite("demo", "ana");

        assertArrayEquals(utf8(DEMO_SECRET), node.read(SRC + "docker-compose.yml").orElseThrow());
    }

    @Test
    void acceptEncryptsSourceWithSecretAndDropsPlainCopy() throws Exception {
        commitAdoptedDemo(false);
        adoptedNode(DEMO_SECRET, DEMO_PROD, null);
        DriftService svc = service();
        assertEquals(1, svc.check().size());

        svc.accept("demo", "ana");

        JGitStore remote = remote();
        assertTrue(remote.read("services/demo/source/docker-compose.yml").isEmpty());
        assertArrayEquals(utf8(DEMO_SECRET), crypto.decrypt(
                remote.read("services/demo/source/docker-compose.yml.age").orElseThrow(), age.identity()));
        assertArrayEquals(utf8(DEMO_PROD), remote.read("services/demo/source/prod/override.yml").orElseThrow());
        assertEquals(List.of(), demoDrifts());

        // tajna uklonjena na nodeu: datoteka se vraća kao tekst, šifrirana kopija nestaje
        adoptedNode(DEMO_BASE, DEMO_PROD, null);
        svc.check();
        svc.accept("demo", "ana");
        remote = remote();
        assertArrayEquals(utf8(DEMO_BASE), remote.read("services/demo/source/docker-compose.yml").orElseThrow());
        assertTrue(remote.read("services/demo/source/docker-compose.yml.age").isEmpty());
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
