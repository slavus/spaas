package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.api.ErrorMapper;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.migrations.M1To2;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.sync.RepoWatcher;
import net.slavus.spaas.testsupport.BareRemote;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RepoFormatGuardTest {

    static final String CLUSTER = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            allowServicesOnEdge: true
            """;

    static String compose(String image) {
        return """
                services:
                  alfa:
                    image: %s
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
                """.formatted(image);
    }

    @TempDir Path tmp;
    BareRemote remote;
    JGitStore git;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeEach
    void setUp() throws Exception {
        remote = new BareRemote(tmp);
        age = AgeKeys.generate();
        byte[] envAge = crypto.encrypt(new EnvFile(List.of()).with("A", "1").serialize(), List.of(age.recipient()));
        remote.push(Map.of(
                "cluster.yml", utf8(CLUSTER + "formatVersion: 2\n"),
                "nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nmode: ssh\n"),
                "caddy/Caddyfile", utf8("# caddy v1\n"),
                "services/alfa/compose.yml", utf8(compose("nginx:1")),
                "services/alfa/app.yml", RepoYaml.write(new ServiceSpec("alfa", "edge", null, null, null, null, null,
                        null)),
                "services/alfa/.env.age", envAge), "seed");
        git = new JGitStore(tmp.resolve("work"), remote.url(), null);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void newerFormatBlocksWrites409() throws Exception {
        // trenutni format: commit prolazi
        String ok = CommitPush.run(git, git.head(), Map.of("a.txt", utf8("a")), Set.of(), "a", "ana");
        assertEquals(ok, remote.head());

        remote.push(Map.of("cluster.yml", utf8(CLUSTER + "formatVersion: 3\nnovoPolje: x\n")), "noviji kontroler");
        git.fetchAndFastForward();
        String head = git.head();

        RepoFormatNewerException e = assertThrows(RepoFormatNewerException.class,
                () -> CommitPush.run(git, head, Map.of("b.txt", utf8("b")), Set.of(), "b", "ana"));
        assertEquals(3, e.repoFormat());
        assertEquals(RepoFormat.CURRENT, e.supported());
        assertEquals(head, git.head(), "ništa nije commitano");
        assertEquals(head, remote.head());
        assertTrue(git.read("b.txt").isEmpty());
        assertThrows(RepoFormatNewerException.class, () -> RepoFormatGuard.checkWritable(git));

        Response r = new ErrorMapper().repoFormatNewer(e);
        assertEquals(409, r.getStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) r.getEntity();
        assertEquals("REPO_FORMAT_NEWER", body.get("code"));
        assertEquals(3, body.get("repoFormat"));
        assertEquals(RepoFormat.CURRENT, body.get("supported"));
        assertTrue(String.valueOf(body.get("error")).contains("docs/guide/upgrade.md"), body.toString());

        // pažnja: kontroler radi samo za čitanje
        RepoMigrator m = new RepoMigrator(git, List.of(new M1To2()), RepoFormat.CURRENT);
        assertEquals(List.of(RepoMigrator.KIND_NEWER), m.attention().stream().map(a -> a.kind()).toList());
        assertFalse(m.done());
        // migracija noviji repo ne dira
        assertFalse(m.migrate().migrated());
        assertEquals(head, git.head());
    }

    @Test
    void repoWithoutClusterYmlIsWritable() throws Exception {
        BareRemote empty = new BareRemote(tmp.resolve("prazan"));
        JGitStore g = new JGitStore(tmp.resolve("prazan-work"), empty.url(), null);
        RepoFormatGuard.checkWritable(g);
        assertEquals(1, RepoFormat.of(null));
    }

    private RepoWatcher watcher(RecordingExecutor edge, ApplyState applyState) {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new RepoWatcher(git, n -> edge, deployer, new CaddyApplier(), crypto, age::identity, applyState);
    }

    private static RecordingExecutor edge() {
        return new RecordingExecutor().spaasCaddy("/services/caddy").when(" ps --format json",
                new ExecResult(0, "{\"Service\":\"alfa\",\"State\":\"running\",\"Health\":\"\"}\n", ""));
    }

    @Test
    void watcherDoesNotApplyNewerFormat() throws Exception {
        RecordingExecutor edge = edge();
        ApplyState applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        RepoWatcher w = watcher(edge, applyState);
        int[] rbac = {0};
        w.onRbacChanged(e -> rbac[0]++);
        w.sync();
        assertNull(w.lastError());
        edge.events().clear();

        // noviji kontroler je migrirao repo i promijenio servis i rbac.yml
        remote.push(Map.of("cluster.yml", utf8(CLUSTER + "formatVersion: 3\n"),
                "services/alfa/compose.yml", utf8(compose("nginx:2")),
                "cluster/rbac.yml", utf8("assignments: []\n")), "noviji kontroler");

        w.sync();

        assertTrue(edge.events().isEmpty(), "na nodeu se ništa ne mijenja: " + edge.events());
        assertEquals(0, rbac[0]);
        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("formatu 3"), w.lastError());
        assertTrue(w.lastSyncAt().isPresent(), "dohvat je uspio");
        w.sync();
        assertTrue(edge.events().isEmpty());

        // repo se vratio na podržani format: promjene čekaju i primjenjuju se tada
        remote.push(Map.of("cluster.yml", utf8(CLUSTER + "formatVersion: 2\n")), "povratak formata");
        w.sync();
        assertNull(w.lastError());
        assertTrue(edge.writes().stream().anyMatch(ev -> ev.path().equals("/services/alfa/compose.yml")),
                edge.events().toString());
        assertEquals(1, rbac[0]);
    }

    /** Dok kontroler čeka restart (nadogradnja spaasa, novi remote), watcher dohvaća, ali ništa ne primjenjuje. */
    @Test
    void watcherPausesAppliesWhileRestartPending() throws Exception {
        RecordingExecutor edge = edge();
        ApplyState applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        RepoWatcher w = watcher(edge, applyState);
        net.slavus.spaas.change.ControllerRestart restart = new net.slavus.spaas.change.ControllerRestart();
        w.setRestart(restart);
        w.sync();
        assertNull(w.lastError());
        edge.events().clear();

        restart.pending("nadogradnja spaasa na 0.9.1", () -> true);
        remote.push(Map.of("services/alfa/compose.yml", utf8(compose("nginx:2"))), "izmjena za vrijeme nadogradnje");
        w.sync();
        assertTrue(edge.events().isEmpty(), "na nodeu se ništa ne mijenja: " + edge.events());
        assertNotNull(w.lastError());
        assertTrue(w.lastError().contains("nadogradnja spaasa"), w.lastError());
        assertTrue(w.lastSyncAt().isPresent(), "dohvat je uspio");

        // restart nije došao (pomoćni kontejner odustao): promjene se primjenjuju
        restart.clear();
        w.sync();
        assertNull(w.lastError());
        assertTrue(edge.writes().stream().anyMatch(ev -> ev.path().equals("/services/alfa/compose.yml")),
                edge.events().toString());
    }

    /**
     * Restart koji je watcher čekao stvarno dođe: nova radna kopija ({@link JGitStore}) i novi watcher na istom stanju
     * primjenjuju ono što je stiglo za vrijeme čekanja, iako je HEAD već na remoteu.
     */
    @Test
    void changesFetchedWhilePausedAppliedAfterRestart() throws Exception {
        RecordingExecutor edge = edge();
        javax.sql.DataSource ds = net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db"));
        RepoWatcher w = watcher(edge, new ApplyState(ds));
        net.slavus.spaas.change.ControllerRestart restart = new net.slavus.spaas.change.ControllerRestart();
        w.setRestart(restart);
        w.sync();
        assertNull(w.lastError());

        restart.pending("nadogradnja spaasa na 0.9.1", () -> true);
        remote.push(Map.of("services/alfa/compose.yml", utf8(compose("nginx:2")),
                "cluster/rbac.yml", utf8("assignments: []\n")), "izmjena za vrijeme nadogradnje");
        w.sync();
        assertNotNull(w.lastError());
        assertEquals(remote.head(), git.head(), "dohvat je pomaknuo HEAD");

        // restart: novi proces, nova radna kopija na istom direktoriju, isto stanje (baza)
        RecordingExecutor edge2 = edge();
        git = new JGitStore(tmp.resolve("work"), remote.url(), null);
        RepoWatcher after = watcher(edge2, new ApplyState(ds));
        int[] rbac = {0};
        after.onRbacChanged(e -> rbac[0]++);
        after.sync();

        assertNull(after.lastError());
        assertTrue(edge2.writes().stream().anyMatch(ev -> ev.path().equals("/services/alfa/compose.yml")),
                edge2.events().toString());
        assertEquals(1, rbac[0], "rbac.yml s remotea javlja se i nakon restarta");
        // jednom: sljedeći krug ništa ne ponavlja
        after.sync();
        assertEquals(1, rbac[0]);
    }

    /** Dok kontroler čeka restart, commitovi se zamrzavaju: migracija čeka (bez lažne greške migracije). */
    @Test
    void migratorSkipsWhileRestartPending() throws Exception {
        RecordingExecutor edge = edge();
        ApplyState applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        RepoWatcher w = watcher(edge, applyState);
        RepoMigrator m = new RepoMigrator(git, List.of(new M1To2()), RepoFormat.CURRENT);
        w.setMigrator(m);
        net.slavus.spaas.change.ControllerRestart restart = new net.slavus.spaas.change.ControllerRestart();
        w.setRestart(restart);
        w.sync();
        restart.pending("nadogradnja spaasa na 0.9.1", () -> true);
        remote.push(Map.of("cluster.yml", utf8(CLUSTER),
                "nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n")), "stari format");
        String old = remote.head();

        w.sync();

        assertEquals(old, remote.head(), "ništa nije commitano dok restart čeka");
        assertTrue(m.attention().isEmpty(), "nema pažnje neuspjele migracije: " + m.attention());
        restart.clear();
        w.sync();
        assertEquals("1->2", git.trailers(git.head()).get(RepoMigrator.TRAILER));
    }

    @Test
    void watcherMigratesOlderFormatAfterFetch() throws Exception {
        RecordingExecutor edge = edge();
        ApplyState applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        RepoWatcher w = watcher(edge, applyState);
        RepoMigrator m = new RepoMigrator(git, List.of(new M1To2()), RepoFormat.CURRENT);
        w.setMigrator(m);
        w.sync();
        String before = remote.head();
        // repo vraćen iz backupa u stari format (bez formatVersion i načina noda)
        remote.push(Map.of("cluster.yml", utf8(CLUSTER),
                "nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n")), "stari format");

        w.sync();

        assertNotEquals(before, remote.head());
        assertEquals(git.head(), remote.head(), "migracija je pushana");
        assertEquals("1->2", git.trailers(git.head()).get(RepoMigrator.TRAILER));
        assertEquals(2, RepoFormat.read(git.read("cluster.yml").orElseThrow()));
        assertTrue(m.done());
        assertNull(w.lastError());
    }

    /**
     * Noviji format smije dodati polja i vrijednosti enuma: ovaj kontroler ga i dalje čita (samo čita). Podržani
     * format ostaje strog, da tipfeler u ručno gurnutom YAML-u ne prođe tiho.
     */
    @Test
    void newerFormatWithUnknownFieldsStillReadable() throws Exception {
        remote.push(Map.of(
                "cluster.yml", utf8(CLUSTER + "formatVersion: 3\nnovoPolje: {a: 1}\nnetwork: mesh\n"),
                "nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nmode: quantum\n"
                        + "novoPoljeNoda: [1, 2]\n")), "noviji kontroler");
        git.fetchAndFastForward();
        net.slavus.spaas.change.ClusterState s = net.slavus.spaas.change.ClusterState.load(git);
        assertEquals("test.local", s.cluster().baseDomain());
        assertEquals(3, RepoFormat.of(s.cluster()));
        assertEquals(ClusterConfig.Network.WIREGUARD, s.cluster().network(), "nepoznata mreža: zadana");
        assertEquals(NodeConfig.Mode.SSH, s.nodes().get("edge").mode(), "nepoznat način: zadani ssh");
        assertTrue(s.services().containsKey("alfa"));
        assertTrue(RepoFormatGuard.newer(git));

        // isto nepoznato polje u podržanom formatu je greška
        remote.push(Map.of("cluster.yml", utf8(CLUSTER + "formatVersion: 2\nnovoPolje: x\n")), "tipfeler");
        git.fetchAndFastForward();
        assertThrows(IllegalStateException.class, () -> net.slavus.spaas.change.ClusterState.load(git));
        assertFalse(RepoFormatGuard.newer(git));
    }
}
