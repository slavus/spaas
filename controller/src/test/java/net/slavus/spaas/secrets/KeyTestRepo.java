package net.slavus.spaas.secrets;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import org.eclipse.jgit.api.Git;

/**
 * Repo za testove ponovnog šifriranja i rotacije: bare remote s tajnama iz cijelog klastera (dva {@code .env.age},
 * restic lozinka, backup vjerodajnice, LDAP, registry), šifriranima za ključ klastera i recovery ključ „papir“, plus
 * direktorij ključeva s {@code age.key}.
 */
final class KeyTestRepo {

    static final String CLUSTER_YML = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            """;

    /** Putanja → čisti tekst. */
    static final Map<String, String> PLAIN = new LinkedHashMap<>();

    static {
        PLAIN.put("services/alfa/.env.age", "A=1\nPASSWORD=alfa-tajna\n");
        PLAIN.put("services/beta/.env.age", "B=2\n");
        PLAIN.put("secrets/restic/alfa.age", "restic-lozinka");
        PLAIN.put("secrets/backup-admin.age", "AWS_ACCESS_KEY_ID=admin\nAWS_SECRET_ACCESS_KEY=x\n");
        PLAIN.put("secrets/backup-reader.age", "AWS_ACCESS_KEY_ID=reader\n");
        PLAIN.put("secrets/backup/edge.age", "AWS_ACCESS_KEY_ID=edge\n");
        PLAIN.put("secrets/ldap.age", "BIND_PASSWORD=ldap-tajna\n");
        PLAIN.put("secrets/registry/ghcr.io.age", "USERNAME=a\nPASSWORD=b\n");
        PLAIN.put("secrets/webhook.age", "webhook-tajna");
        PLAIN.put("services/legacy/source/docker-compose.yml.age", "services: {}\n");
    }

    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AgeKeys.KeyPair cluster = AgeKeys.generate();
    final AgeKeys.KeyPair paper = AgeKeys.generate();
    final Path keys;
    final String remoteUrl;
    final JGitStore store;
    final FlakyGit git;
    final AgeIdentity identity;
    final List<String> audit = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Audit auditLog = new Audit() {
        @Override
        public void record(String user, String action, String object) {
            audit.add(user + "|" + action + "|" + object);
        }
    };
    private final Path tmp;
    private final AtomicInteger clones = new AtomicInteger();

    KeyTestRepo(Path tmp) throws Exception {
        this.tmp = tmp;
        keys = tmp.resolve("keys");
        AgeKeys.save(keys.resolve(AgeIdentity.CURRENT), cluster.identity());
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        JGitStore seed = new JGitStore(tmp.resolve("seed"), remoteUrl, null);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put(RepoPaths.clusterYml(), bytes(CLUSTER_YML));
        files.put(Recipients.PATH, RecipientsFile.write(List.of(
                new Entry("cluster", cluster.recipient(), Kind.CLUSTER),
                new Entry("papir", paper.recipient(), Kind.RECOVERY))));
        files.put("services/alfa/compose.yml", bytes("services: {}\n"));
        PLAIN.forEach((path, plain) -> files.put(path, encrypt(plain)));
        seed.commit(files, Set.of(), "seed", "test");
        seed.push();
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        git = new FlakyGit(store);
        identity = new AgeIdentity(keys);
    }

    byte[] encrypt(String plain) {
        return crypto.encrypt(bytes(plain), List.of(cluster.recipient(), paper.recipient()));
    }

    /** Commit s druge radne kopije (netko drugi pusha). */
    void remoteCommit(Map<String, byte[]> files) {
        JGitStore other = remote();
        other.commit(files, Set.of(), "izvana", "drugi");
        try {
            other.push();
        } catch (PushRejectedException e) {
            throw new IllegalStateException(e);
        }
    }

    JGitStore remote() {
        JGitStore r = new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
        r.fetchAndFastForward();
        return r;
    }

    String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** GitStore koji može odbiti push ili pući prije/poslije njega (testovi pada i odbijenog pusha). */
    static final class FlakyGit implements GitStore {
        final GitStore d;
        volatile boolean rejectPush;
        /** Push prođe na remote, a zatim baci (veza pukla nakon što ga je remote prihvatio). */
        volatile RuntimeException afterPush;
        /** Push ne prođe (mreža). */
        volatile RuntimeException pushError;
        volatile RuntimeException fetchError;
        volatile Runnable beforePush;
        /** Nakon uspješnog pusha (npr. pomak reference praćenja i greška veze). */
        volatile Runnable afterPushHook;
        final List<String> pushes = new ArrayList<>();

        FlakyGit(GitStore d) {
            this.d = d;
        }

        @Override public String head() { return d.head(); }
        @Override public Optional<byte[]> read(String path) { return d.read(path); }
        @Override public Optional<byte[]> readAt(String commit, String path) { return d.readAt(commit, path); }
        @Override public List<String> list(String dir) { return d.list(dir); }
        @Override public List<String> listTree() { return d.listTree(); }

        @Override
        public String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
            return d.commit(writes, deletes, message, author);
        }

        @Override
        public void push() throws PushRejectedException {
            Runnable r = beforePush;
            if (r != null) r.run();
            if (rejectPush) throw new PushRejectedException("Push odbijen: remote je ispred (test)");
            if (pushError != null) throw pushError;
            d.push();
            pushes.add(d.head());
            if (afterPushHook != null) afterPushHook.run();
            if (afterPush != null) throw afterPush;
        }

        @Override
        public SyncResult fetchAndFastForward() {
            if (fetchError != null) throw fetchError;
            return d.fetchAndFastForward();
        }

        @Override public SyncResult resetToRemote() { return d.resetToRemote(); }
        @Override public List<String> drainRemoteChanges() { return d.drainRemoteChanges(); }
        @Override public Map<String, String> drainRemoteChangesWithBase() { return d.drainRemoteChangesWithBase(); }
        @Override public void resetHard(String commit) { d.resetHard(commit); }
        @Override public String remoteHead() { return d.remoteHead(); }
        @Override public List<CommitInfo> log(int limit, String pathPrefix) { return d.log(limit, pathPrefix); }
        @Override public String diff(String commit) { return d.diff(commit); }
        @Override public List<String> changedPaths(String commit) { return d.changedPaths(commit); }
    }
}
