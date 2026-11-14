package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JGitStoreTest {

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        // seed remote with one commit through a second clone
        remoteCommit("seed", "README", "hi");
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
    }

    /** Commits and pushes a file through an independent clone. */
    private void remoteCommit(String clone, String path, String content) throws Exception {
        Path dir = tmp.resolve("other-" + clone);
        boolean existed = Files.exists(dir);
        try (Git g = existed
                ? Git.open(dir.toFile())
                : Git.cloneRepository().setURI(remoteUrl).setDirectory(dir.toFile()).call()) {
            if (existed) {
                g.pull().setRemote("origin").setRemoteBranchName("main").call();
            }
            Path f = dir.resolve(path);
            Files.createDirectories(f.getParent());
            Files.writeString(f, content);
            g.add().addFilepattern(path).call();
            g.commit().setMessage("remote " + path).setAuthor(new PersonIdent("r", "r@x")).setCommitter(new PersonIdent("r", "r@x")).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    /** Nova adresa remotea (repo-url iz Postavki, nakon restarta): postojeća radna kopija gura i dohvaća s nje. */
    @Test
    void reopenFollowsNewRemoteUrl() throws Exception {
        Path other = tmp.resolve("novi.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(other.toFile()).call().close();
        try (Git g = Git.open(tmp.resolve("work").toFile())) {
            g.push().setRemote(other.toUri().toString()).add("HEAD:refs/heads/main").call();
        }
        JGitStore reopened = new JGitStore(tmp.resolve("work"), other.toUri().toString(), null);
        assertEquals(other.toUri().toString(), reopened.remoteUrl());
        String id = reopened.commit(Map.of("n.txt", "n".getBytes(StandardCharsets.UTF_8)), Set.of(), "novi", "ana");
        reopened.push();
        try (Git g = Git.open(other.toFile())) {
            assertEquals(id, g.getRepository().resolve("refs/heads/main").name());
        }
    }

    @Test
    void commitWritesFilesAndAuthor() {
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        String id = store.commit(Map.of("a/b.txt", bytes), Set.of(), "msg", "ana");
        assertEquals(id, store.head());
        assertArrayEquals(bytes, store.read("a/b.txt").orElseThrow());
        CommitInfo c = store.log(1, null).get(0);
        assertEquals("ana", c.author());
        assertEquals("msg", c.message());
        assertTrue(c.paths().contains("a/b.txt"));
        assertTrue(store.list("a").contains("b.txt"));
        assertTrue(store.diff(id).contains("+x"));
    }

    @Test
    void logPathFilterMatchesWholeSegments() {
        byte[] x = "x".getBytes(StandardCharsets.UTF_8);
        String conf = store.commit(Map.of("caddy/conf/a.caddy", x), Set.of(), "conf", "ana");
        store.commit(Map.of("caddyx/b.txt", x), Set.of(), "slicno ime", "ana");
        store.commit(Map.of("caddy.txt", x), Set.of(), "datoteka", "ana");
        String file = store.commit(Map.of("caddy/Caddyfile", x), Set.of(), "caddyfile", "ana");

        assertEquals(java.util.List.of(file, conf), store.log(10, "caddy").stream().map(CommitInfo::id).toList());
    }

    /** {@code listAt} i {@link PinnedGitStore} čitaju zadani commit, a ne kasniji HEAD. */
    @Test
    void pinnedViewReadsGivenCommit() {
        byte[] x = "x".getBytes(StandardCharsets.UTF_8);
        String first = store.commit(Map.of("s/a/app.yml", x), Set.of(), "a", "ana");
        store.commit(Map.of("s/b/app.yml", x), Set.of("s/a/app.yml"), "b", "ana");
        assertEquals(java.util.List.of("a"), store.listAt(first, "s"));
        assertEquals(java.util.List.of("b"), store.list("s"));
        GitStore pinned = new PinnedGitStore(store, first);
        assertEquals(first, pinned.head());
        assertEquals(java.util.List.of("a"), pinned.list("s"));
        assertTrue(pinned.read("s/a/app.yml").isPresent());
        assertTrue(pinned.read("s/b/app.yml").isEmpty());
    }

    @Test
    void noChangeCommitReturnsHead() {
        String head = store.head();
        assertEquals(head, store.commit(Map.of("README", "hi".getBytes(StandardCharsets.UTF_8)), Set.of(), "m", "ana"));
        assertEquals(head, store.head());
    }

    @Test
    void deletesRemoveFiles() {
        store.commit(Map.of(), Set.of("README"), "rm", "ana");
        assertTrue(store.read("README").isEmpty());
    }

    @Test
    void fastForwardReportsChangedPaths() throws Exception {
        String old = store.head();
        remoteCommit("seed", "services/x/app.yml", "a: 1");
        SyncResult r = store.fetchAndFastForward();
        assertTrue(r.fastForwarded());
        assertFalse(r.diverged());
        assertEquals(old, r.oldHead());
        assertEquals(store.head(), r.newHead());
        assertTrue(r.changedPaths().contains("services/x/app.yml"));
        assertTrue(store.read("services/x/app.yml").isPresent());
    }

    @Test
    void everyFastForwardAccumulatesRemoteChangesUntilDrained() throws Exception {
        remoteCommit("seed", "services/a/app.yml", "a: 1");
        store.fetchAndFastForward(); // npr. dohvat iz spremanja servisa, ne iz watchera
        remoteCommit("seed", "services/b/app.yml", "b: 1");
        store.fetchAndFastForward();

        assertEquals(Set.of("services/a/app.yml", "services/b/app.yml"), Set.copyOf(store.drainRemoteChanges()));
        assertTrue(store.drainRemoteChanges().isEmpty(), "drain prazni skup");
    }

    @Test
    void ownCommitsNeverBecomeRemoteChanges() throws Exception {
        store.commit(Map.of("services/x/app.yml", "x: 1".getBytes(StandardCharsets.UTF_8)), Set.of(), "own", "ana");
        store.push();
        store.fetchAndFastForward();

        assertTrue(store.drainRemoteChanges().isEmpty());
    }

    @Test
    void resetToRemoteDiscardsLocalCommitAndRecordsChanges() throws Exception {
        String local = store.commit(Map.of("l.txt", "l".getBytes(StandardCharsets.UTF_8)), Set.of(), "local", "ana");
        remoteCommit("seed", "r.txt", "r");
        assertTrue(store.fetchAndFastForward().diverged());

        SyncResult r = store.resetToRemote();

        assertEquals(local, r.oldHead());
        assertNotEquals(local, store.head());
        assertTrue(store.read("l.txt").isEmpty());
        assertTrue(store.read("r.txt").isPresent());
        assertEquals(Set.of("l.txt", "r.txt"), Set.copyOf(store.drainRemoteChanges()));
    }

    /** Prekinut push (npr. izlaz procesa): lokalni commit je ispred remotea, fetch ga ne dira, push ga šalje. */
    @Test
    void localAheadIsReportedAndPushable() throws Exception {
        store.fetchAndFastForward();
        assertFalse(store.aheadOfRemote());
        String local = store.commit(Map.of("a.txt", "x".getBytes(StandardCharsets.UTF_8)), Set.of(), "lokalni", "ana");
        SyncResult r = store.fetchAndFastForward();
        assertFalse(r.diverged());
        assertTrue(store.aheadOfRemote());
        store.push();
        assertEquals(local, store.remoteHead());
        assertFalse(store.aheadOfRemote());
    }

    @Test
    void divergedIsNotAhead() throws Exception {
        store.commit(Map.of("a.txt", "x".getBytes(StandardCharsets.UTF_8)), Set.of(), "lokalni", "ana");
        remoteCommit("x", "b.txt", "y");
        assertTrue(store.fetchAndFastForward().diverged());
        assertFalse(store.aheadOfRemote());
    }

    @Test
    void divergedIsReportedNotForced() throws Exception {
        String local = store.commit(Map.of("l.txt", "l".getBytes(StandardCharsets.UTF_8)), Set.of(), "local", "ana");
        remoteCommit("seed", "r.txt", "r");
        SyncResult r = store.fetchAndFastForward();
        assertTrue(r.diverged());
        assertFalse(r.fastForwarded());
        assertEquals(local, store.head());
    }

    @Test
    void pushRejectedWhenRemoteAhead() throws Exception {
        store.commit(Map.of("l.txt", "l".getBytes(StandardCharsets.UTF_8)), Set.of(), "local", "ana");
        remoteCommit("seed", "r.txt", "r");
        assertThrows(PushRejectedException.class, store::push);
    }

    @Test
    void pushSucceedsAndResetHardRestores() throws Exception {
        String old = store.head();
        store.commit(Map.of("l.txt", "l".getBytes(StandardCharsets.UTF_8)), Set.of(), "local", "ana");
        store.push();
        store.commit(Map.of("m.txt", "m".getBytes(StandardCharsets.UTF_8)), Set.of(), "second", "ana");
        store.resetHard(old);
        assertEquals(old, store.head());
        assertTrue(store.read("l.txt").isEmpty());
        assertTrue(store.read("m.txt").isEmpty());
    }

    @Test
    void clonesEmptyRemoteAndFirstCommitCreatesMain() throws Exception {
        Path bare = tmp.resolve("empty.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        JGitStore s = new JGitStore(tmp.resolve("work2"), bare.toUri().toString(), null);
        assertNull(s.head());
        s.commit(Map.of("a.txt", "a".getBytes(StandardCharsets.UTF_8)), Set.of(), "first", "ana");
        s.push();
        assertNotNull(s.head());
        assertEquals(1, s.log(10, null).size());
    }

    @Test
    void listTreeRecursive() throws Exception {
        store.commit(Map.of(
                "a/b/c.age", "1".getBytes(StandardCharsets.UTF_8),
                "a/d.txt", "2".getBytes(StandardCharsets.UTF_8),
                "z.yml", "3".getBytes(StandardCharsets.UTF_8)), Set.of(), "tree", "ana");
        // datoteka samo u radnom direktoriju (nije commitana) se ne vidi
        Files.writeString(tmp.resolve("work/untracked.age"), "x");
        assertEquals(java.util.List.of("README", "a/b/c.age", "a/d.txt", "z.yml"), store.listTree());

        store.commit(Map.of(), Set.of("a/b/c.age"), "rm", "ana");
        assertEquals(java.util.List.of("README", "a/d.txt", "z.yml"), store.listTree());

        Path bare = tmp.resolve("empty.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        assertEquals(java.util.List.of(), new JGitStore(tmp.resolve("work2"), bare.toUri().toString(), null).listTree());
    }
}
