package net.slavus.spaas.drift;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.BareRemote;
import net.slavus.spaas.testsupport.FakeUserCaddy;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drift uz korisnikov Caddy: uspoređuju se samo spaasove datoteke, a korisnikove se ne čitaju. */
class ExternalCaddyDriftTest {

    static final String SITES = FakeUserCaddy.CONF + "/spaas/sites.caddy";

    @TempDir Path tmp;
    JGitStore store;
    ApplyState applyState;
    CaddyDrift drift;
    final FakeUserCaddy user = new FakeUserCaddy().enabled();
    final NodeOps ops = new NodeOps();
    final List<String> audits = new ArrayList<>();
    final Audit audit = new Audit() {
        @Override
        public void record(String who, String action, String object) {
            audits.add(who + "|" + action + "|" + object);
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        EdgeCaddyState.reset();
        applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        BareRemote remote = new BareRemote(tmp);
        Map<String, byte[]> files = new LinkedHashMap<>();
        Map.of("cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: admin@test.local\ntlsMode: internal\n"
                        + "edgeNode: edge\nallowServicesOnEdge: true\ncaddy:\n  takenOver: false\n  mode: external\n"
                        + "  container: " + FakeUserCaddy.NAME + "\n",
                "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\n",
                "services/alfa/app.yml", "name: alfa\nnode: edge\ndomain: alfa.test.local\n"
                        + "expose: {container: web, port: 80}\n",
                "services/alfa/compose.yml", CaddyDriftTest.COMPOSE)
                .forEach((k, v) -> files.put(k, v.getBytes(StandardCharsets.UTF_8)));
        remote.push(files, "test");
        store = new JGitStore(tmp.resolve("work"), remote.url(), null);
        store.fetchAndFastForward();
        drift = new CaddyDrift(store, n -> user.ex, audit, applyState, ops, new CaddyApplier(ops), null);
    }

    @AfterEach
    void tearDown() {
        EdgeCaddyState.reset();
    }

    private void applyFromGit() {
        EdgeCaddyChange change = new EdgeCaddyChange(store, n -> user.ex, audit, applyState, new CaddyApplier(ops),
                () -> "");
        assertNull(RepoLock.run(() -> {
            ClusterState s = ClusterState.load(store);
            return change.applyCaddy(s, change.render(s, null, new HashMap<>()), Map.of(), new String[1]);
        }));
    }

    private Optional<Drift> detect() {
        ClusterState s = ClusterState.load(store);
        return CaddyDrift.detect(s, store.read(RepoPaths.caddyfile(s.cluster())).orElse(null), user.ex, applyState);
    }

    private void edit(String add) {
        user.ex.seed(SITES, (new String(user.file("sites.caddy"), StandardCharsets.UTF_8) + add)
                .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void userFilesAreNotDrift() {
        applyFromGit();
        user.sites.add("nova.example.hr");
        user.ex.seed(FakeUserCaddy.CONF + "/Caddyfile", "izmjena".getBytes(StandardCharsets.UTF_8));
        user.ex.seed(FakeUserCaddy.CONF + "/spaas-moje.caddy", "moje".getBytes(StandardCharsets.UTF_8));
        int before = user.ex.commands().size();
        assertEquals(Optional.empty(), detect());
        user.ex.commands().subList(before, user.ex.commands().size()).forEach(c -> assertFalse(
                c.contains("docker exec") || c.contains(" caddy ") || c.startsWith("op=write"), c));
        assertEquals(List.of(), user.ex.reads(), "korisnikove datoteke se ne čitaju");
    }

    @Test
    void changedSitesIsDrift() {
        applyFromGit();
        edit("\nx.example.org {\n\tbasic_auth {\n\t\tana $2a$14$" + "a".repeat(53) + "\n\t}\n}\n");
        Drift d = detect().orElseThrow();
        assertEquals(List.of("spaas/sites.caddy"), d.files());
        assertTrue(d.diff().contains("x.example.org"), d.diff());
        assertFalse(d.diff().contains("$2a$"), d.diff());

        applyFromGit();
        user.ex.remove(SITES);
        assertTrue(detect().orElseThrow().diff().contains(CaddyDrift.MISSING));
    }

    @Test
    void acceptIsRefusedOverwriteRestores() {
        applyFromGit();
        byte[] applied = user.file("sites.caddy");
        edit("\nx.example.org {\n\trespond ok\n}\n");
        assertNotNull(detect().orElseThrow().acceptBlocked());
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> drift.accept("edge", Set.of(), false, "ana"));
        assertEquals(CaddyDrift.GENERATED_CODE, e.violations().get(0).code());
        assertEquals(head, store.head());

        assertNull(drift.overwrite("edge", "ana"));
        assertArrayEquals(applied, user.file("sites.caddy"));
        assertEquals(Optional.empty(), detect());
        assertEquals(List.of("ana|" + CaddyDrift.AUDIT_OVERWRITE + "|edge"), audits);
    }

    @Test
    void omittedUserDomainIsNotDrift() {
        user.sites.add("alfa.test.local");
        applyFromGit();
        assertEquals(List.of("spaas.test.local"), user.spaasDomains());
        assertEquals(Optional.empty(), detect());
        // bez osnovice odlučuje usporedba s iscrtavanjem bez korisnikovih domena
        applyState.setCaddyAppliedSha(null);
        assertEquals(Optional.empty(), detect());
    }

    @Test
    void missingContainerIsAnErrorNotDrift() {
        applyFromGit();
        user.exists = false;
        assertThrows(RuntimeException.class, this::detect);
    }
}
