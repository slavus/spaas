package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ConflictException;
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

class RepoWatcherTest {

    static String compose(String name) {
        return """
                services:
                  %s:
                    image: nginx:1
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 256M}
                networks:
                  internal: {}
                """.formatted(name);
    }

    /** Compose za servis s domenom: izloženi kontejner je i na mreži edge. */
    static String edgeCompose(String name) {
        return compose(name).replace("networks: [internal]", "networks: [internal, edge]")
                .replace("  internal: {}\n", "  internal: {}\n  edge:\n    external: true\n");
    }

    static final String PS = """
            {"Service":"alfa","State":"running","Health":""}
            {"Service":"beta","State":"running","Health":""}
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    RecordingExecutor edge;
    ApplyState applyState;

    @BeforeEach
    void setUp() throws Exception {
        applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        EnvFile env = new EnvFile(List.of()).with("A", "1");
        byte[] envAge = crypto.encrypt(env.serialize(), List.of(age.recipient()));
        remoteCommit(Map.ofEntries(
                Map.entry("cluster.yml", utf8("""
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        """)),
                Map.entry("nodes/edge.yml", utf8("""
                        name: edge
                        address: 127.0.0.1
                        hostKey: SHA256:x
                        """)),
                Map.entry("caddy/Caddyfile", utf8("# caddy v1\n")),
                Map.entry("services/alfa/compose.yml", utf8(compose("alfa"))),
                Map.entry("services/alfa/app.yml", spec("alfa")),
                Map.entry("services/alfa/.env.age", envAge),
                Map.entry("services/beta/compose.yml", utf8(compose("beta"))),
                Map.entry("services/beta/app.yml", spec("beta")),
                Map.entry("services/beta/.env.age", envAge)));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" ps --format json", new ExecResult(0, PS, ""));
    }

    private static byte[] spec(String name) {
        return RepoYaml.write(new ServiceSpec(name, "edge", null, null, null, null, null, null));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private RepoWatcher watcher() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new RepoWatcher(store, n -> edge, deployer, new CaddyApplier(), crypto, age::identity, applyState);
    }

    /** Watcher koji je prošao prvi krug nakon starta (tada se sve primjenjuje), bez zaostalih događaja. */
    private RepoWatcher settledWatcher() {
        RepoWatcher w = watcher();
        w.sync();
        assertNull(w.lastError());
        edge.events().clear();
        return w;
    }

    private static byte[] specWithDomain(String name, String domain) {
        return RepoYaml.write(new ServiceSpec(name, "edge", null, domain, new ServiceSpec.Expose(name, 80), null, null,
                null));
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

    @Test
    void watcherAppliesOnlyChangedServices() throws Exception {
        RepoWatcher w = settledWatcher();
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));

        
        w.sync();

        List<String> paths = edge.writes().stream().map(RecordingExecutor.Event::path).toList();
        assertTrue(paths.contains("/services/alfa/compose.yml"), paths.toString());
        assertTrue(paths.stream().noneMatch(p -> p.contains("/services/beta/")), paths.toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--project-name alfa") && c.contains("up -d")),
                edge.commands().toString());
        assertFalse(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), "Caddy se ne mijenja");
        assertNull(w.lastError());
    }

    @Test
    void pushedRbacChangeFiresEvent() throws Exception {
        RepoWatcher w = settledWatcher();
        List<net.slavus.spaas.rbac.RbacChanged> events = new java.util.ArrayList<>();
        boolean[] underLock = {false};
        w.onRbacChanged(e -> {
            underLock[0] |= net.slavus.spaas.change.RepoLock.heldByCurrentThread();
            events.add(e);
        });

        String id = remoteCommit(Map.of("cluster/rbac.yml", utf8("assignments:\n- {user: ana, role: viewer,"
                + " scope: cluster}\n")));
        w.sync();

        assertEquals(List.of(new net.slavus.spaas.rbac.RbacChanged(id)), events);
        assertFalse(underLock[0], "događaj ide nakon otpuštanja RepoLocka");
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("up -d")), edge.commands().toString());

        // push bez rbac.yml ne javlja promjenu prava
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:3"))));
        w.sync();
        assertEquals(1, events.size());
    }

    @Test
    void pushedUserKeyChangeReconcilesAfterRepoLock() throws Exception {
        RepoWatcher w = settledWatcher();
        int[] calls = {0};
        boolean[] underLock = {false};
        w.onUserKeysChanged(() -> {
            underLock[0] |= net.slavus.spaas.change.RepoLock.heldByCurrentThread();
            calls[0]++;
        });

        remoteCommit(Map.of("cluster/user-keys/ana.pub", utf8(net.slavus.spaas.testsupport.TestKeys.PUBLIC
                + " spaas-user:ana\n")));
        w.sync();

        assertEquals(1, calls[0]);
        assertFalse(underLock[0], "usklađivanje ide nakon otpuštanja RepoLocka");
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:4"))));
        w.sync();
        assertEquals(1, calls[0]);
    }

    /** syncEdge koji samo broji pozive i pamti je li RepoLock bio držan. */
    static final class CountingWireguard extends net.slavus.spaas.wg.WireguardService {
        int calls;
        boolean underRepoLock;
        RuntimeException fail;

        CountingWireguard() {
            super(null, null, null);
        }

        @Override
        public void syncEdge() {
            calls++;
            underRepoLock |= net.slavus.spaas.change.RepoLock.heldByCurrentThread();
            if (fail != null) throw fail;
        }
    }

    @Test
    void externalPeerPushSyncsEdgeAfterRepoLock() throws Exception {
        RepoWatcher w = watcher();
        CountingWireguard wg = new CountingWireguard();
        w.setWireguard(wg);
        w.sync();
        // nakon starta jednom (peer je mogao doći dok kontroler nije radio)
        assertEquals(1, wg.calls);
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));
        w.sync();
        assertEquals(1, wg.calls, "promjena servisa ne dira WireGuard");

        remoteCommit(Map.of("wireguard/external/nas.yml", utf8("name: nas\n")));
        wg.fail = new IllegalStateException("edge nedostupan");
        w.sync();
        assertEquals(2, wg.calls);
        assertFalse(wg.underRepoLock, "syncEdge se zove nakon otpuštanja RepoLocka");
        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("edge nedostupan"), w.lastError());
        // neuspjeh se ponavlja u sljedećem krugu
        wg.fail = null;
        w.sync();
        assertEquals(3, wg.calls);
        assertNull(w.lastError());
        w.sync();
        assertEquals(3, wg.calls);
    }

    @Test
    void busyServiceIsDeferredUntilReleased() throws Exception {
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        RepoWatcher w = new RepoWatcher(store, n -> edge, deployer, new CaddyApplier(), crypto, age::identity,
                applyState, null, busy);
        w.sync();
        edge.events().clear();
        assertTrue(busy.claim("alfa", "vraćanje backupa"));
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2")),
                "services/beta/compose.yml", utf8(compose("beta").replace("nginx:1", "nginx:2"))));

        w.sync();

        List<String> paths = edge.writes().stream().map(RecordingExecutor.Event::path).toList();
        assertTrue(paths.stream().noneMatch(p -> p.contains("/services/alfa/")), "alfa se ne dira: " + paths);
        assertTrue(paths.contains("/services/beta/compose.yml"), paths.toString());
        assertTrue(applyState.pendingServices().contains("alfa"), "primjena je odgođena, ne izgubljena");

        busy.release("alfa");
        edge.events().clear();
        w.sync();
        assertTrue(edge.writes().stream().anyMatch(e -> e.path().equals("/services/alfa/compose.yml")));
        assertFalse(applyState.pendingServices().contains("alfa"));
    }

    @Test
    void applyOnBusyNodeIsDeferredUntilNodeIsFree() throws Exception {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        RepoWatcher w = new RepoWatcher(store, n -> edge, deployer, new CaddyApplier(), crypto, age::identity,
                applyState, null, new net.slavus.spaas.change.ServiceBusy(), ops);
        w.sync();
        edge.events().clear();
        ops.claim("edge", "restart noda");
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));

        w.sync();

        assertTrue(edge.writes().stream().noneMatch(e -> e.path().contains("/services/alfa/")),
                edge.writes().toString());
        assertTrue(applyState.pendingServices().contains("alfa"), "primjena je odgođena, ne izgubljena");
        assertEquals(java.util.Optional.of("restart noda"), ops.busy("edge"));

        ops.release("edge");
        w.sync();
        assertTrue(edge.writes().stream().anyMatch(e -> e.path().equals("/services/alfa/compose.yml")));
        assertFalse(applyState.pendingServices().contains("alfa"));
        assertTrue(ops.busy("edge").isEmpty());
    }

    @Test
    void watcherAppliesCaddyWhenCaddyfileChanges() throws Exception {
        RepoWatcher w = settledWatcher();
        remoteCommit(Map.of("caddy/Caddyfile", utf8("# caddy v2\n")));

        
        w.sync();

        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        assertTrue(edge.writes().stream().anyMatch(e -> e.path().endsWith("Caddyfile.new")));
        assertTrue(edge.writes().stream().noneMatch(e -> e.path().contains("/alfa/") || e.path().contains("/beta/")));
        assertNull(w.lastError());
    }

    @Test
    void caddyStaysPendingUntilTakenOver() throws Exception {
        RepoWatcher w = settledWatcher();
        edge = new RecordingExecutor().when(" ps --format json", new ExecResult(0, PS, ""))
                .seed("/services/caddy/compose.yml", utf8("services:\n  caddy:\n    image: caddy:2.8\n"));
        remoteCommit(Map.of("caddy/Caddyfile", utf8("# caddy v2\n")));

        w.sync();

        assertTrue(w.lastError().contains("Caddy nije preuzet"), w.lastError());
        assertTrue(applyState.caddyPending());
        assertTrue(edge.writes().isEmpty(), "tuđi Caddy se ne dira: " + edge.writes());

        edge.spaasCaddy("/services/caddy");
        w.sync();
        assertNull(w.lastError());
        assertFalse(applyState.caddyPending());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
    }

    /** Ručno promijenjen {@code caddy.container}: rute moraju na novi kontejner, i nakon ranijeg isključivanja. */
    @Test
    void externalContainerChangeMarksCaddyPending() throws Exception {
        RepoWatcher w = settledWatcher();
        assertFalse(applyState.caddyPending());
        String cluster = new String(store.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8);
        remoteCommit(Map.of("cluster.yml", utf8(cluster.stripTrailing() + "\ncaddy:\n  takenOver: false\n"
                + "  mode: external\n  container: novi-caddy\n")));

        w.sync();

        assertTrue(applyState.caddyPending(), String.valueOf(w.lastError()));
    }

    @Test
    void caddyConfChangeMarksCaddyPending() throws Exception {
        RepoWatcher w = settledWatcher();
        remoteCommit(Map.of("caddy/conf/sites/extra.caddy", utf8("header X 1\n")));

        w.sync();

        assertTrue(edge.writes().stream().anyMatch(e -> e.path().equals("/services/caddy/conf/sites/extra.caddy")),
                edge.writes().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        assertNull(w.lastError());
    }

    @Test
    void watcherDoesNothingWhenNothingChangedAfterStartup() {
        RepoWatcher w = settledWatcher();
        w.sync();

        assertTrue(edge.events().isEmpty());
        assertNull(w.lastError());
    }

    /** Lokalni commit ostao nepushan (prekinut push): krug ga šalje fast-forwardom i gasi pažnju. */
    @Test
    void localCommitsAheadOfRemoteArePushed() throws Exception {
        RepoWatcher w = settledWatcher();
        List<String> behind = new java.util.ArrayList<>();
        w.setRemoteBehind(behind::add);
        String local = store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "rbac: početne uloge", "spaas");

        w.sync();

        assertNull(w.lastError());
        assertEquals(local, remoteMain());
        assertEquals(java.util.Collections.singletonList((String) null), behind);
    }

    @Test
    void aheadIsNotPushedWhileRestartPending() throws Exception {
        RepoWatcher w = settledWatcher();
        net.slavus.spaas.change.ControllerRestart restart = new net.slavus.spaas.change.ControllerRestart();
        w.setRestart(restart);
        String before = remoteMain();
        store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "lokalni", "ana");
        restart.pending("nadogradnja spaasa", () -> true);

        w.sync();

        assertEquals(before, remoteMain());
    }

    @Test
    void aheadIsNotPushedWhenRepoFormatNewer() throws Exception {
        RepoWatcher w = settledWatcher();
        remoteCommit(Map.of("cluster.yml", utf8(new String(store.read("cluster.yml").orElseThrow(),
                StandardCharsets.UTF_8) + "formatVersion: 99\n")));
        w.sync();
        String before = remoteMain();
        store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "lokalni", "ana");

        w.sync();

        assertEquals(before, remoteMain());
        assertTrue(w.lastError().contains("formatu 99"), w.lastError());
    }

    @Test
    void failedPushOfAheadCommitsRaisesAttention() throws Exception {
        RepoWatcher w = settledWatcher();
        List<String> behind = new java.util.ArrayList<>();
        w.setRemoteBehind(behind::add);
        store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "lokalni", "ana");
        Path objects = tmp.resolve("remote.git/objects");
        setWritable(objects, false);
        try {
            w.sync();
        } finally {
            setWritable(objects, true);
        }
        assertNotNull(w.lastError());
        assertEquals(1, behind.size());
        assertNotNull(behind.get(0));

        w.sync();
        assertNull(w.lastError());
        assertEquals(store.head(), remoteMain());
        assertNull(behind.get(1));
    }

    /** Push koji stalno pada (npr. deploy ključ samo za čitanje) ne blokira odgođeni posao ni primjene na čekanju. */
    @Test
    void failedPushOfAheadCommitsDoesNotBlockDeferredWork() throws Exception {
        RepoWatcher w = settledWatcher();
        List<String> behind = new java.util.ArrayList<>();
        w.setRemoteBehind(behind::add);
        int[] keyCalls = {0};
        w.onUserKeysChanged(() -> keyCalls[0]++);
        applyState.addDeferred(ApplyState.Deferred.USER_KEYS);
        applyState.addPending(java.util.Set.of("alfa"), false);
        store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "lokalni", "ana");
        Path objects = tmp.resolve("remote.git/objects");
        setWritable(objects, false);
        try {
            w.sync();
        } finally {
            setWritable(objects, true);
        }

        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("push nije uspio"), w.lastError());
        assertNotNull(behind.get(0));
        assertEquals(1, keyCalls[0], "odgođeni ključevi korisnika se usklađuju unatoč neuspjelom pushu");
        assertFalse(applyState.pendingServices().contains("alfa"), "primjena na čekanju je izvršena");
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("up -d")), edge.commands().toString());
    }

    private static void setWritable(Path dir, boolean on) throws Exception {
        try (var s = Files.walk(dir)) {
            for (Path p : s.toList()) p.toFile().setWritable(on);
        }
    }

    private String remoteMain() throws Exception {
        try (Git g = Git.open(tmp.resolve("remote.git").toFile())) {
            return g.getRepository().resolve("refs/heads/main").name();
        }
    }

    @Test
    void watcherDoesNothingWhenDiverged() throws Exception {
        store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "lokalni", "ana");
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));

        RepoWatcher w = watcher();
        w.sync();

        assertTrue(edge.events().isEmpty());
        assertEquals("lokalna i udaljena grana su se razišle", w.lastError());
    }

    /** Zadnji uspješni dohvat remotea: prazno prije prvog, ne mijenja se kad dohvat padne ili se grane razilaze. */
    @Test
    void lastSyncAtOnlyOnSuccess() throws Exception {
        RepoWatcher w = watcher();
        assertTrue(w.lastSyncAt().isEmpty());

        java.time.Instant before = java.time.Instant.now();
        w.sync();
        java.time.Instant ok = w.lastSyncAt().orElseThrow();
        assertFalse(ok.isBefore(before.minusSeconds(1)), ok + " < " + before);

        // remote nedostupan: dohvat baca, vrijeme ostaje
        Path bare = tmp.resolve("remote.git");
        Path moved = tmp.resolve("remote-moved.git");
        Files.move(bare, moved);
        w.sync();
        assertNotNull(w.lastError());
        assertEquals(java.util.Optional.of(ok), w.lastSyncAt());
        Files.move(moved, bare);

        // razišle grane: nije uspješna sinkronizacija
        store.commit(Map.of("lokalno", utf8("x")), java.util.Set.of(), "lokalni", "ana");
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));
        w.sync();
        assertEquals("lokalna i udaljena grana su se razišle", w.lastError());
        assertEquals(java.util.Optional.of(ok), w.lastSyncAt());
    }

    @Test
    void applyErrorIsKeptNotThrown() throws Exception {
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" pull", new ExecResult(1, "", "manifest unknown"));
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));

        RepoWatcher w = watcher();
        w.sync();

        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("manifest unknown"), w.lastError());
        assertTrue(w.lastError().contains("alfa"), w.lastError());
    }

    @Test
    void appYmlChangeRerendersAndAppliesCaddyWithNewRoute() throws Exception {
        byte[] withDomain = RepoYaml.write(new ServiceSpec("alfa", "edge", null, "novi.test.local",
                new ServiceSpec.Expose("alfa", 80), null, null, null));
        remoteCommit(Map.of("services/alfa/app.yml", withDomain, "services/alfa/compose.yml", utf8(edgeCompose("alfa"))));

        RepoWatcher w = watcher();
        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        String caddy = edge.writes().stream().filter(e -> e.path().endsWith("Caddyfile.new")).findFirst()
                .map(e -> new String(e.content(), StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(caddy.contains("novi.test.local"), caddy);
        assertEquals("# caddy v1\n", new String(store.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8),
                "watcher ne commita rendereranu datoteku");
    }

    private ChangeService changeService() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        return new ChangeService(store, n -> edge, audit, crypto, age::identity, deployer, new CaddyApplier(), applyState);
    }

    private ChangeRequest saveAlfa(String expectedHead) {
        return new ChangeRequest("alfa", utf8(compose("alfa").replace("nginx:1", "nginx:3")),
                new ServiceSpec("alfa", "edge", null, null, null, null, null, null), null, "alfa: gui", false,
                expectedHead, "ana");
    }

    @Test
    void remotePushFetchedBySaveIsStillAppliedByWatcher() throws Exception {
        RepoWatcher w = settledWatcher();
        String theirs = remoteCommit(Map.of("services/beta/compose.yml",
                utf8(compose("beta").replace("nginx:1", "nginx:2"))));

        changeService().save(saveAlfa(theirs)); // dohvat iz spremanja pomakne lokalnu granu na theirs
        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.writes().stream().anyMatch(e -> e.path().equals("/services/beta/compose.yml")
                && new String(e.content(), StandardCharsets.UTF_8).contains("nginx:2")), edge.writes().toString());
        assertTrue(edge.writes().stream().noneMatch(e -> e.path().contains("/services/alfa/")),
                "vlastiti commit bez primjene ostaje neprimijenjen (samo commitaj)");
    }

    @Test
    void remotePushFetchedByConflictingSaveIsStillAppliedByWatcher() throws Exception {
        String loaded = store.head();
        remoteCommit(Map.of("services/beta/compose.yml", utf8(compose("beta").replace("nginx:1", "nginx:2"))));

        assertThrows(ConflictException.class, () -> changeService().save(saveAlfa(loaded)));
        RepoWatcher w = watcher();
        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--project-name beta") && c.contains("up -d")),
                edge.commands().toString());
    }

    @Test
    void remotePushViolatingRulesIsNotAppliedButOtherServicesAre() throws Exception {
        remoteCommit(Map.of(
                "services/alfa/compose.yml", utf8(compose("alfa").replace("unless-stopped", "always")),
                "services/beta/compose.yml", utf8(compose("beta").replace("nginx:1", "nginx:2"))));

        RepoWatcher w = watcher();
        w.sync();

        assertTrue(edge.writes().stream().noneMatch(e -> e.path().contains("/services/alfa/")), edge.writes().toString());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--project-name alfa")), edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--project-name beta") && c.contains("up -d")),
                edge.commands().toString());
        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("alfa") && w.lastError().contains("unless-stopped"), w.lastError());
        assertEquals(java.util.Set.of("alfa"), w.pendingServices());
    }

    @Test
    void remoteAppYmlNameMustMatchDirectory() throws Exception {
        RepoWatcher w = settledWatcher();
        remoteCommit(Map.of("services/alfa/app.yml", spec("beta")));

        
        w.sync();

        assertTrue(edge.events().isEmpty(), edge.events().toString());
        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("services/alfa/app.yml"), w.lastError());
    }

    @Test
    void invalidRemoteServiceIsLeftOutOfCaddyfile() throws Exception {
        byte[] good = RepoYaml.write(new ServiceSpec("beta", "edge", null, "beta.test.local",
                new ServiceSpec.Expose("beta", 80), null, null, null));
        byte[] bad = RepoYaml.write(new ServiceSpec("alfa", "edge", null, "x.test.local\n}\nevil.test.local",
                new ServiceSpec.Expose("alfa", 80), null, null, null));
        remoteCommit(Map.of("services/alfa/app.yml", bad, "services/beta/app.yml", good,
                "services/beta/compose.yml", utf8(edgeCompose("beta")),
                "services/alfa/compose.yml", utf8(edgeCompose("alfa"))));

        RepoWatcher w = watcher();
        w.sync();

        String caddy = edge.writes().stream().filter(e -> e.path().endsWith("Caddyfile.new")).findFirst()
                .map(e -> new String(e.content(), StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(caddy.contains("beta.test.local"), caddy);
        assertFalse(caddy.contains("evil"), caddy);
        assertTrue(w.lastError().contains("alfa"), w.lastError());
    }

    @Test
    void failedServiceIsRetriedOnNextCycleUntilItSucceeds() throws Exception {
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" pull", new ExecResult(1, "", "manifest unknown"));
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));
        RepoWatcher w = watcher();
        w.sync();
        assertNotNull(w.lastError());

        w.sync(); // nema novih promjena, ali se ponovno pokušava
        assertNotNull(w.lastError());

        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" ps --format json", new ExecResult(0, PS, ""));
        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--project-name alfa") && c.contains("up -d")),
                edge.commands().toString());
        edge.events().clear();
        w.sync();
        assertTrue(edge.events().isEmpty(), "nakon uspjeha više se ne ponavlja");
    }

    @Test
    void pendingSurvivesRestartAndIsApplied() throws Exception {
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" pull", new ExecResult(1, "", "manifest unknown"));
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));
        RepoWatcher before = watcher();
        before.sync();
        assertNotNull(before.lastError());
        assertEquals(java.util.Set.of("alfa"), applyState.pendingServices());

        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" ps --format json", new ExecResult(0, PS, ""));
        RepoWatcher after = watcher(); // simulirani restart: nova instanca, ista baza
        after.sync();

        assertNull(after.lastError());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--project-name alfa") && c.contains("up -d")),
                edge.commands().toString());
        assertEquals(java.util.Set.of(), applyState.pendingServices());
        assertFalse(applyState.caddyPending());
    }

    @Test
    void startupDoesNotRedeployServicesWithoutPendingRow() {
        RepoWatcher w = watcher(); // nema pending redaka; stanje na nodeu (drift) se ne dira
        w.sync();

        assertTrue(edge.events().isEmpty(), edge.events().toString());
        assertNull(w.lastError());
    }

    @Test
    void pendingUnmanagedServiceIsSkippedAndCleared() throws Exception {
        byte[] unmanaged = RepoYaml.write(new ServiceSpec("gama", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/srv/gama", "gama",
                        List.of("docker-compose.yml"), List.of())));
        remoteCommit(Map.of("services/gama/app.yml", unmanaged));

        RepoWatcher w = watcher();
        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--project-name gama")),
                edge.commands().toString());
        assertEquals(java.util.Set.of(), applyState.pendingServices());
    }

    @Test
    void adoptedChangeIsNotApplied() throws Exception {
        byte[] unmanaged = RepoYaml.write(new ServiceSpec("gama", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/srv/gama", "gama",
                        List.of("docker-compose.yml"), List.of())));
        remoteCommit(Map.of("services/gama/app.yml", unmanaged,
                "services/gama/source/docker-compose.yml", utf8("services:\n  web:\n    image: nginx:1\n")));
        RepoWatcher w = settledWatcher();

        remoteCommit(Map.of("services/gama/source/docker-compose.yml", utf8("services:\n  web:\n    image: nginx:2\n"),
                "services/gama/source/.env.age", crypto.encrypt(utf8("A=2\n"), List.of(age.recipient()))));
        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.events().isEmpty(), "preuzeti servis se ne primjenjuje: " + edge.events());
        assertEquals(java.util.Set.of(), applyState.pendingServices());
    }

    @Test
    void caddyApplyKeepsRouteOfServiceInConversion() throws Exception {
        String convertingCompose = edgeCompose("web").replace("    networks: [internal, edge]\n",
                "    networks: [internal, edge]\n    ports: [\"8080:80\"]\n");
        byte[] converting = RepoYaml.write(new ServiceSpec("gama", "edge", null, "gama.test.local",
                new ServiceSpec.Expose("web", 80), null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/srv/gama", "gama-old",
                        List.of("docker-compose.yml"), List.of("8080:80"))));
        remoteCommit(Map.of("services/gama/app.yml", converting,
                "services/gama/compose.yml", utf8(convertingCompose)));
        RepoWatcher w = settledWatcher();

        remoteCommit(Map.of("caddy/Caddyfile", utf8("# caddy v2\n")));
        w.sync();

        assertNull(w.lastError());
        assertTrue(caddyNew().contains("@gama host gama.test.local"), caddyNew());
        assertTrue(edge.writes().stream().noneMatch(e -> e.path().contains("/gama/")),
                "servis u usklađivanju ne primjenjuje watcher");
    }

    private String caddyNew() {
        return edge.writes().stream().filter(e -> e.path().endsWith("Caddyfile.new")).reduce((x, y) -> y)
                .map(e -> new String(e.content(), StandardCharsets.UTF_8)).orElseThrow();
    }

    private RepoWatcher withOwnerAlfaAndPendingDuplicateBeta() throws Exception {
        remoteCommit(Map.of("services/alfa/app.yml", specWithDomain("alfa", "x.test.local"),
                "services/alfa/compose.yml", utf8(edgeCompose("alfa"))));
        RepoWatcher w = settledWatcher();
        assertEquals(java.util.Map.of("x.test.local", "alfa"), applyState.domainOwners());
        remoteCommit(Map.of("services/beta/app.yml", specWithDomain("beta", "x.test.local"),
                "services/beta/compose.yml", utf8(edgeCompose("beta"))));
        w.sync();
        return w;
    }

    @Test
    void duplicateDomainKeepsOwnerRouteAcrossRetries() throws Exception {
        RepoWatcher w = withOwnerAlfaAndPendingDuplicateBeta();

        String caddy = caddyNew();
        assertTrue(caddy.contains("@alfa host x.test.local"), caddy);
        assertFalse(caddy.contains("@beta"), caddy);
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--project-name beta")), edge.commands().toString());
        assertTrue(w.lastError().contains("beta") && w.lastError().contains("alfa"), w.lastError());

        edge.events().clear();
        w.sync();
        assertEquals(java.util.Map.of("x.test.local", "alfa"), applyState.domainOwners());
    }

    @Test
    void unrelatedAppYmlEditOfOwnerKeepsItRoutedWhileDuplicateIsPending() throws Exception {
        RepoWatcher w = withOwnerAlfaAndPendingDuplicateBeta();
        edge.events().clear();

        byte[] edited = RepoYaml.write(new ServiceSpec("alfa", "edge", Map.of("a", "b"), "x.test.local",
                new ServiceSpec.Expose("alfa", 80), null, null, null));
        remoteCommit(Map.of("services/alfa/app.yml", edited));
        w.sync();

        String caddy = caddyNew();
        assertTrue(caddy.contains("@alfa host x.test.local"), caddy);
        assertFalse(caddy.contains("@beta"), caddy);
    }

    @Test
    void domainOwnerSurvivesRestart() throws Exception {
        withOwnerAlfaAndPendingDuplicateBeta();
        edge.events().clear();

        RepoWatcher restarted = watcher();
        byte[] edited = RepoYaml.write(new ServiceSpec("alfa", "edge", Map.of("a", "b"), "x.test.local",
                new ServiceSpec.Expose("alfa", 80), null, null, null));
        remoteCommit(Map.of("services/alfa/app.yml", edited));
        restarted.sync();

        String caddy = caddyNew();
        assertTrue(caddy.contains("@alfa host x.test.local"), caddy);
        assertFalse(caddy.contains("@beta"), caddy);
    }

    // ---- završni popravci: pažnja iscrtavanja, l4Allow nakon pusha, „samo commitaj“, neispravan ručni dio

    /** Spaas Caddy s L4 modulom i edge s vatrozidom deny i skriptom u gitu. */
    private void l4Edge() throws Exception {
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
        edge.seed("/services/caddy/compose.yml", net.slavus.spaas.caddy.CaddyCompose.withL4Ports(
                "name: caddy\nservices:\n  caddy:\n    image: " + net.slavus.spaas.SpaasImages.caddy()
                        + "\n    ports:\n      - \"80:80\"\n", List.of()).getBytes(StandardCharsets.UTF_8))
                .seed("/services/caddy/conf/Caddyfile", utf8("{\n}\n"));
        remoteCommit(Map.of("nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\norigin: spaas\n"
                        + "os: {id: debian, version: \"12\", family: debian}\nfirewallAllow: [8080/tcp]\n"),
                "bootstrap/edge.sh", utf8("#!/usr/bin/env bash\n# stara skripta\n")));
    }

    private static byte[] specWithL4(String name, int port) {
        return RepoYaml.write(new ServiceSpec(name, "edge", null, null, null, null, null, null).withL4(List.of(
                new ServiceSpec.L4(port, "tcp", name, 5432, "none", null, null))));
    }

    /** Pažnja edgea watchera (WireguardService bez edgea). */
    net.slavus.spaas.wg.EdgeProblems problems;

    private RepoWatcher withProblems(RepoWatcher w) {
        CountingWireguard wg = new CountingWireguard();
        w.setWireguard(wg);
        problems = wg.edgeProblems();
        return w;
    }

    @Test
    void pushExclusionsStayInEdgeProblemsUntilFixed() throws Exception {
        l4Edge();
        // alfa i beta traže isti L4 port (beta izostavljen), gama ima domenu ručne stranice (izostavljen)
        remoteCommit(Map.of(
                "services/alfa/app.yml", specWithL4("alfa", 5433),
                "services/alfa/compose.yml", utf8(edgeCompose("alfa")),
                "services/beta/app.yml", specWithL4("beta", 5433),
                "services/beta/compose.yml", utf8(edgeCompose("beta")),
                "services/gama/app.yml", specWithDomain("gama", "gama.test.local"),
                "services/gama/compose.yml", utf8(edgeCompose("gama")),
                "caddy/Caddyfile", utf8("# caddy\n" + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER
                        + "\ngama.test.local {\n\trespond ok\n}\n")));
        RepoWatcher w = withProblems(watcher());
        w.sync();

        Map<String, String> p = problems.all();
        assertTrue(p.get("svc-excluded:gama").contains("ručni blok"), p.toString());
        assertTrue(p.get("l4:beta").contains("5433/tcp"), p.toString());
        // sljedeći krugovi (bez promjena) ne brišu pažnju: lastError se svakim krugom računa iznova, ovo ne
        w.sync();
        w.sync();
        assertEquals(p.keySet().stream().filter(k -> k.startsWith("svc-excluded:") || k.startsWith("l4:")).toList(),
                problems.all().keySet().stream().filter(k -> k.startsWith("svc-excluded:") || k.startsWith("l4:"))
                        .toList());

        // ispravak pushom: pažnja nestaje
        remoteCommit(Map.of("services/beta/app.yml", specWithL4("beta", 5434),
                "services/gama/app.yml", specWithDomain("gama", "gama2.test.local")));
        w.sync();
        assertTrue(problems.all().keySet().stream().noneMatch(k -> k.startsWith("svc-excluded:")
                || k.startsWith("l4:")), problems.all().toString());
    }

    @Test
    void pushedL4PortsAreWrittenToL4AllowByFollowUpCommit() throws Exception {
        l4Edge();
        remoteCommit(Map.of("services/alfa/app.yml", specWithL4("alfa", 5433),
                "services/alfa/compose.yml", utf8(edgeCompose("alfa"))));
        RepoWatcher w = withProblems(watcher());
        w.sync();

        JGitStore remote = new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
        String node = new String(remote.read("nodes/edge.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(node.contains("l4Allow:\n- 5433/tcp"), node);
        assertTrue(node.contains("8080/tcp"), node);
        var last = remote.log(1, "").get(0);
        assertTrue(last.message().startsWith(RepoWatcher.L4_ALLOW_MESSAGE), last.message());
        assertTrue(last.paths().containsAll(List.of("nodes/edge.yml", "bootstrap/edge.sh")), last.paths().toString());
        List<String> cmds = edge.commands();
        int up = -1;
        int fw = -1;
        for (int i = 0; i < cmds.size(); i++) {
            if (up < 0 && cmds.get(i).contains("up -d --pull never --wait")) up = i;
            if (cmds.get(i).contains("--step firewall")) fw = i;
        }
        assertTrue(up >= 0 && fw > up, "vatrozid nakon Caddyja: " + cmds);
        assertFalse(applyState.edgeFirewallPending());

        // idući krug: nema razlike ni novog commita, pažnja l4-drift nestaje
        String head = remote.head();
        w.sync();
        remote.fetchAndFastForward();
        assertEquals(head, remote.head());
        assertNull(problems.all().get("l4-drift"), problems.all().toString());
    }

    @Test
    void commitOnlyFirewallWaitsForNextCaddyApply() throws Exception {
        l4Edge();
        RepoWatcher w = settledWatcher();
        // „Samo commitaj“ s novim l4Allow: watcher ne primjenjuje vatrozid dok Caddy ne primijeni git
        applyState.setEdgeFirewallPendingAfterCaddy();
        w.sync();
        w.sync();
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--step firewall")), edge.commands().toString());
        assertTrue(applyState.edgeFirewallPending());
        assertFalse(applyState.edgeFirewallReady());

        // sljedeća primjena Caddyja (npr. push rute) pušta vatrozid
        remoteCommit(Map.of("caddy/Caddyfile", utf8("# caddy v2\n")));
        w.sync();
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--step firewall")), edge.commands().toString());
        assertFalse(applyState.edgeFirewallPending());
    }

    @Test
    void unparsableManualPartIsNotAppliedAndIsEdgeProblem() throws Exception {
        RepoWatcher w = settledWatcher();
        remoteCommit(Map.of("caddy/Caddyfile", utf8("# caddy\n" + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER
                + "\nnedovrsen.example.org {\n\trespond ok\n")));
        withProblems(w);
        w.sync();

        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("caddy validate")), edge.commands().toString());
        assertTrue(applyState.caddyPending(), "primjena čeka ispravak");
        assertTrue(w.lastError().contains("ne može raščlaniti"), w.lastError());
        assertTrue(problems.all().get("caddyfile-manual").contains("ne može raščlaniti"), problems.all().toString());

        remoteCommit(Map.of("caddy/Caddyfile", utf8("# caddy\n" + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER
                + "\nnedovrsen.example.org {\n\trespond ok\n}\n")));
        w.sync();
        assertFalse(applyState.caddyPending());
        assertNull(problems.all().get("caddyfile-manual"));
    }

    @Test
    void ambiguousDuplicateDomainWithoutOwnerGoesToAlphabeticallyFirstAndNamesBoth() throws Exception {
        remoteCommit(Map.of(
                "services/alfa/app.yml", specWithDomain("alfa", "x.test.local"),
                "services/alfa/compose.yml", utf8(edgeCompose("alfa")),
                "services/beta/app.yml", specWithDomain("beta", "x.test.local"),
                "services/beta/compose.yml", utf8(edgeCompose("beta"))));

        RepoWatcher w = watcher();
        w.sync();

        String caddy = caddyNew();
        assertTrue(caddy.contains("@alfa host x.test.local"), caddy);
        assertFalse(caddy.contains("@beta"), caddy);
        assertTrue(w.lastError().contains("alfa") && w.lastError().contains("beta"), w.lastError());
    }

    @Test
    void keyRotationReconciledBeforeEverySyncUnderRepoLock() {
        RepoWatcher w = watcher();
        java.util.List<Boolean> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        w.beforeSync(() -> {
            calls.add(net.slavus.spaas.change.RepoLock.heldByCurrentThread());
            throw new IllegalStateException("usklađivanje puklo");
        });
        w.sync();
        w.sync();
        assertEquals(java.util.List.of(true, true), calls, "svaki krug, pod RepoLockom; greška ne ruši krug");
    }

    @Test
    void reencryptedEnvWithSameContentIsNotRedeployed() throws Exception {
        RepoWatcher w = settledWatcher();
        // ponovno šifriranje (npr. novi recovery ključ): drugi šifrat, isti .env
        AgeKeys.KeyPair recovery = AgeKeys.generate();
        byte[] same = new EnvFile(List.of()).with("A", "1").serialize();
        remoteCommit(Map.of(
                "services/alfa/.env.age", crypto.encrypt(same, List.of(age.recipient(), recovery.recipient())),
                "services/beta/.env.age", crypto.encrypt(same, List.of(age.recipient(), recovery.recipient()))));

        w.sync();

        assertNull(w.lastError());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("up -d")), edge.commands().toString());
        assertTrue(applyState.pendingServices().isEmpty());

        // stvarna promjena .env-a i dalje se primjenjuje
        remoteCommit(Map.of("services/alfa/.env.age", crypto.encrypt(new EnvFile(List.of()).with("A", "2")
                .serialize(), List.of(age.recipient()))));
        w.sync();
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--project-name alfa") && c.contains("up -d")),
                edge.commands().toString());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--project-name beta")),
                edge.commands().toString());
    }
}
