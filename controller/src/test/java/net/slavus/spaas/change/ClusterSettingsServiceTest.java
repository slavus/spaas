package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.testsupport.RecordingSshServer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

/**
 * Proba i promjena git remotea bez Quarkusa (u Quarkus testu bi MINA ključevi globalno registrirali EdDSA provider iz
 * drugog classloadera); ostatak Postavki → Klaster je u {@code ClusterSettingsResourceTest}.
 */
class ClusterSettingsServiceTest {

    @TempDir Path tmp;
    Path state;
    Path keys;
    JGitStore git;

    static final String CLUSTER = """
            name: t
            baseDomain: t.local
            acmeEmail: a@t.local
            edgeNode: edge
            git:
              probeAllow: [127.0.0.1]
            """;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        state = tmp.resolve("state");
        keys = tmp.resolve("keys");
        Files.createDirectories(keys);
        SshKeys.save(keys.resolve("id_ed25519"), SshKeys.generateEd25519());
        git = new JGitStore(state.resolve("repo"), bare.toUri().toString(), null);
        git.commit(Map.of("cluster.yml", CLUSTER.getBytes(StandardCharsets.UTF_8)), Set.of(), "init", "t");
        git.push();
    }

    private ClusterSettingsService service(boolean allowFile) {
        return new ClusterSettingsService(git, null, Mockito.mock(Audit.class), null, new NodeOps(), null, null,
                state.toString(), keys.toString(), false, allowFile);
    }

    private Path bare(String name) throws Exception {
        Path b = tmp.resolve(name);
        Git.init().setBare(true).setInitialBranch("main").setDirectory(b.toFile()).call().close();
        return b;
    }

    @Test
    void gitProbeReturnsFingerprint() throws Exception {
        ClusterSettingsService s = service(false);
        try (var server = new RecordingSshServer(1)) {
            var p = s.probeRemote("ssh://git@127.0.0.1:" + server.port() + "/klaster.git");
            assertEquals(SshNodeExecutor.fingerprint(server.hostPublicKey()), p.fingerprint());
            assertTrue(p.hostKey().startsWith(KeyUtils.getKeyType(server.hostPublicKey()) + " "), p.hostKey());
            // poslužitelj nema git: prijava s ključem iz probe prođe, dohvat ne uspije
            assertFalse(p.reachable());
            assertNotNull(p.error());
            assertFalse(server.offeredKeys().isEmpty(), "provjera je koristila upravo viđeni host ključ");
        }
        // ništa nije zapamćeno
        assertFalse(Files.exists(keys.resolve("known_hosts")));
        assertFalse(Files.exists(state.resolve("repo-url")));
    }

    /** Proba ne skenira unutarnju mrežu: privatna adresa bez git.probeAllow se odbija prije ikakve veze. */
    @Test
    void gitProbeGuardRefusesPrivateHost() {
        ClusterSettingsService s = service(false);
        AtomicInteger probes = new AtomicInteger();
        s.hostKeyProbe = (h, p) -> {
            probes.incrementAndGet();
            throw new IllegalStateException("ne smije se zvati");
        };
        for (String url : new String[] {"ssh://git@10.1.2.3/x.git", "git@192.168.1.5:infra/x.git",
                "ssh://git@169.254.169.254/x.git"}) {
            ValidationException e = assertThrows(ValidationException.class, () -> s.probeRemote(url), url);
            assertEquals("PROBE_NOT_ALLOWED", e.violations().getFirst().code());
        }
        assertEquals(0, probes.get());
    }

    /** {@code file://} remote samo izvan produkcije (proba i promjena). */
    @Test
    void fileRemoteRefusedInProduction() throws Exception {
        String url = bare("lokalni.git").toUri().toString();
        ClusterSettingsService prod = service(false);
        ValidationException e = assertThrows(ValidationException.class, () -> prod.probeRemote(url));
        assertEquals("REMOTE_URL_INVALID", e.violations().getFirst().code());
        e = assertThrows(ValidationException.class, () -> prod.changeRemote(
                new ClusterSettingsService.RemoteRequest(url, null, git.head()), "ana"));
        assertEquals("REMOTE_URL_INVALID", e.violations().getFirst().code());
        assertTrue(service(true).probeRemote(url).reachable());
    }

    /** Proba dohvaća u privremeni repo: objekti tuđeg remotea ne ulaze u radnu kopiju. */
    @Test
    void probeDoesNotTouchWorkingCopy() throws Exception {
        Path foreign = bare("tudji.git");
        Path work = tmp.resolve("tudji-w");
        ObjectId id;
        try (Git g = Git.init().setInitialBranch("main").setDirectory(work.toFile()).call()) {
            Files.writeString(work.resolve("x"), "tuđe");
            g.add().addFilepattern("x").call();
            PersonIdent p = new PersonIdent("x", "x@x");
            id = g.commit().setMessage("tuđe").setAuthor(p).setCommitter(p).call().getId();
            g.remoteAdd().setName("origin").setUri(new URIish(foreign.toUri().toString())).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        var p = service(true).probeRemote(foreign.toUri().toString());
        assertTrue(p.reachable());
        assertFalse(p.empty());
        assertFalse(p.containsHead());
        assertFalse(p.behind());
        try (Git g = Git.open(state.resolve("repo").toFile())) {
            assertFalse(g.getRepository().getObjectDatabase().has(id), "objekt tuđeg remotea u radnoj kopiji");
            assertTrue(g.getRepository().getRefDatabase().getRefsByPrefix("refs/spaas/").isEmpty());
        }
    }

    /** Remote koji zaostaje (main je predak trenutnog commita) dobiva fast-forward; HEAD se provjerava i prije zapisa. */
    @Test
    void changeRemoteBehindPushesFastForward() throws Exception {
        Path behind = bare("zaostaje.git");
        String old = git.head();
        try (Git g = Git.open(state.resolve("repo").toFile())) {
            g.push().setRemote(behind.toUri().toString()).add(old + ":refs/heads/main").call();
        }
        String head = git.commit(Map.of("novo", "n".getBytes(StandardCharsets.UTF_8)), Set.of(), "novo", "t");
        ClusterSettingsService s = service(true);
        var p = s.probeRemote(behind.toUri().toString());
        assertTrue(p.behind());
        assertFalse(p.containsHead());

        s.changeRemote(new ClusterSettingsService.RemoteRequest(behind.toUri().toString(), null, head), "ana");
        try (Git g = Git.open(behind.toFile())) {
            assertEquals(head, g.getRepository().resolve("refs/heads/main").name());
        }
        assertEquals(behind.toUri().toString(), Files.readString(state.resolve("repo-url")).strip());
        // bez automatskog izlaza (spaas.exit-on-remote-change=false) nema čekanja restarta: izmjene se ne odbijaju
        assertFalse(s.restartPending());
    }

    /**
     * Zadnji push prije restarta ne uspije (novi remote se u međuvremenu razišao): oznaka u state-diru daje pažnju
     * nakon restarta, a commitovi su do izlaza zabranjeni.
     */
    @Test
    void failedFinalPushRaisesAttention() throws Exception {
        Path target = bare("novi.git");
        ClusterSettingsService s = new ClusterSettingsService(git, null, Mockito.mock(Audit.class), null,
                new NodeOps(), null, null, state.toString(), keys.toString(), true, true);
        try {
            s.changeRemote(new ClusterSettingsService.RemoteRequest(target.toUri().toString(), null, git.head()),
                    "ana");
            assertTrue(s.restartPending());
            assertTrue(s.attention().isEmpty());
            // netko gura tuđi commit na novi remote, a kontroler za to vrijeme commita lokalno
            Path other = tmp.resolve("drugi-w");
            try (Git g = Git.cloneRepository().setURI(target.toUri().toString()).setDirectory(other.toFile()).call()) {
                Files.writeString(other.resolve("tudje"), "x");
                g.add().addFilepattern("tudje").call();
                PersonIdent p = new PersonIdent("x", "x@x");
                g.commit().setMessage("tuđe").setAuthor(p).setCommitter(p).call();
                g.push().call();
            }
            git.commit(Map.of("lokalno", "l".getBytes(StandardCharsets.UTF_8)), Set.of(), "lokalno", "t");

            assertNotNull(s.pushToNewRemote());
            var att = s.attention();
            assertEquals(1, att.size());
            assertEquals("git-remote-behind", att.getFirst().kind());
            assertTrue(Files.exists(state.resolve("remote-push-failed")));
            assertThrows(RestartPendingException.class, () -> RepoLock.run(() -> CommitPush.run(git, git.head(),
                    Map.of("kasno", "k".getBytes(StandardCharsets.UTF_8)), Set.of(), "kasno", "t")));
        } finally {
            s.clearPendingRestart();
        }
    }

    /**
     * Restart nakon promjene remotea nikad ne prekida posao koji radi: ni nakon {@code RESTART_WAIT} ne izlazi, nego
     * čeka dalje i povremeno javlja što čeka.
     */
    @Test
    void restartKeepsWaitingPastCapWhileJobRuns() throws Exception {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
        int[] polls = {0};
        java.util.List<String> logs = new java.util.ArrayList<>();
        long cap = ClusterSettingsService.RESTART_WAIT.toNanos();
        // posao radi tri puta dulje od granice
        java.util.function.Supplier<String> busy = () -> now.get() < 3 * cap ? "posao „Ažuriranje noda n1“" : null;
        ClusterSettingsService.awaitIdle(busy, d -> {
            polls[0]++;
            now.addAndGet(d.toNanos());
        }, now::get, logs::add);
        assertTrue(now.get() >= 3 * cap, "izlaz tek kad posao završi");
        assertTrue(logs.stream().anyMatch(l -> l.contains("Ažuriranje noda n1") && l.contains("dulje")), logs.toString());
        assertTrue(logs.size() < polls[0] / 10, "log je povremen, ne na svaki pogled: " + logs.size());
    }
}
