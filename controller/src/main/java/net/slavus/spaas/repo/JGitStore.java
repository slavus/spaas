package net.slavus.spaas.repo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ConfigConstants;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.SshConfigStore;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;

/** GitStore backed by a JGit working copy of the {@code main} branch of a remote. */
public class JGitStore implements GitStore {

    private static final String BRANCH = "main";
    private static final String LOCAL_REF = Constants.R_HEADS + BRANCH;
    private static final String REMOTE_REF = Constants.R_REMOTES + Constants.DEFAULT_REMOTE_NAME + "/" + BRANCH;

    private final Git git;
    private final Repository repo;
    private final SshdSessionFactory sshFactory;
    /** Putanje koje su stigle s remotea (svaki fast-forward), a watcher ih još nije preuzeo. */
    private final Set<String> remoteChanges = new java.util.LinkedHashSet<>();
    /** Za svaku putanju iz {@link #remoteChanges}: commit prije prve neprimijenjene promjene (null: nepoznat). */
    private final Map<String, String> remoteBase = new java.util.HashMap<>();

    public JGitStore(Path workDir, String remoteUrl, Path sshKey) {
        this.sshFactory = sshKey == null ? null : sshFactory(sshKey.toAbsolutePath());
        try {
            if (Files.exists(workDir.resolve(".git"))) {
                git = Git.open(workDir.toFile());
            } else {
                git = transport(Git.cloneRepository().setURI(remoteUrl).setDirectory(workDir.toFile()))
                        .call();
                // an empty remote has no branches yet: make sure the local unborn branch is main
                var head = git.getRepository().updateRef(Constants.HEAD);
                head.disableRefLog();
                head.link(LOCAL_REF);
            }
            repo = git.getRepository();
            StoredConfig cfg = repo.getConfig();
            // nova adresa remotea (Postavke → Klaster → Git, nakon restarta): postojeća radna kopija je prati
            if (remoteUrl != null && !remoteUrl.equals(cfg.getString(ConfigConstants.CONFIG_REMOTE_SECTION,
                    Constants.DEFAULT_REMOTE_NAME, ConfigConstants.CONFIG_KEY_URL))) {
                cfg.setString(ConfigConstants.CONFIG_REMOTE_SECTION, Constants.DEFAULT_REMOTE_NAME,
                        ConfigConstants.CONFIG_KEY_URL, remoteUrl);
            }
            cfg.setString(ConfigConstants.CONFIG_BRANCH_SECTION, BRANCH, ConfigConstants.CONFIG_KEY_REMOTE,
                    Constants.DEFAULT_REMOTE_NAME);
            cfg.setString(ConfigConstants.CONFIG_BRANCH_SECTION, BRANCH, ConfigConstants.CONFIG_KEY_MERGE, LOCAL_REF);
            cfg.save();
        } catch (GitAPIException e) {
            throw new IllegalStateException("Kloniranje ili otvaranje repoa nije uspjelo: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * SSH za git: jedini identitet je {@code key}, host ključ se provjerava isključivo prema
     * {@code known_hosts} u istom direktoriju (nepoznat ili promijenjen ključ se odbija). Ne čita se
     * {@code ~/.ssh} (ni ključevi ni {@code config}) i ne koristi se ssh-agent.
     */
    static SshdSessionFactory sshFactory(Path key) {
        return sshFactory(key, key.toAbsolutePath().resolveSibling("known_hosts"));
    }

    /** Kao {@link #sshFactory(Path)}, s host ključevima iz {@code knownHosts} (npr. ključ remotea koji se tek provjerava). */
    static SshdSessionFactory sshFactory(Path key, Path knownHosts) {
        Path abs = key.toAbsolutePath();
        java.io.File sshDir = abs.getParent().toFile();
        return new SshdSessionFactoryBuilder()
                .setPreferredAuthentications("publickey")
                .setHomeDirectory(sshDir)
                .setSshDirectory(sshDir)
                .setConfigStoreFactory((home, configFile, localUser) -> new EmptySshConfig())
                .setDefaultIdentities(dir -> List.of(abs))
                .setDefaultKnownHostsFiles(dir -> List.of(knownHosts))
                .setServerKeyDatabase((home, dir) -> KnownHosts.database(knownHosts))
                .setConnectorFactory(null)
                .build(null);
    }

    /**
     * Prazna SSH konfiguracija: ništa iz {@code ssh_config} ne može dodati identitet, agenta ili proxy. Klasa, ne enum:
     * JGit se u native imageu inicijalizira u runtimeu, pa konstanta s njegovim sučeljem ne smije u heap imagea.
     */
    private static final class EmptySshConfig implements SshConfigStore {
        @Override
        public HostConfig lookup(String hostName, int port, String userName) {
            return SshConfigStore.EMPTY_CONFIG;
        }

        @Override
        public HostConfig lookupDefault(String hostName, int port, String userName) {
            return SshConfigStore.EMPTY_CONFIG;
        }
    }

    private <C extends TransportCommand<C, ?>> C transport(C cmd) {
        if (sshFactory != null) {
            cmd.setTransportConfigCallback(t -> {
                if (t instanceof SshTransport ssh) {
                    ssh.setSshSessionFactory(sshFactory);
                }
            });
        }
        return cmd;
    }

    @Override
    public synchronized String remoteUrl() {
        return repo.getConfig().getString(ConfigConstants.CONFIG_REMOTE_SECTION, Constants.DEFAULT_REMOTE_NAME,
                ConfigConstants.CONFIG_KEY_URL);
    }

    @Override
    public synchronized String head() {
        try {
            ObjectId id = repo.resolve(Constants.HEAD);
            return id == null ? null : id.name();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized Optional<byte[]> read(String path) {
        return readAt(Constants.HEAD, path);
    }

    @Override
    public synchronized Optional<byte[]> readAt(String commit, String path) {
        try {
            ObjectId id = repo.resolve(commit);
            if (id == null) return Optional.empty();
            try (RevWalk rw = new RevWalk(repo);
                    TreeWalk tw = TreeWalk.forPath(repo, path, rw.parseCommit(id).getTree())) {
                if (tw == null || tw.isSubtree()) return Optional.empty();
                return Optional.of(repo.open(tw.getObjectId(0)).getBytes());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized List<String> list(String dir) {
        return listAt(Constants.HEAD, dir);
    }

    @Override
    public synchronized List<String> listAt(String commit, String dir) {
        try {
            ObjectId head = repo.resolve(commit);
            if (head == null) return List.of();
            try (RevWalk rw = new RevWalk(repo)) {
                var tree = rw.parseCommit(head).getTree();
                boolean root = dir == null || dir.isEmpty() || dir.equals("/");
                try (TreeWalk tw = root ? new TreeWalk(repo) : TreeWalk.forPath(repo, dir, tree)) {
                    if (tw == null) return List.of();
                    if (root) {
                        tw.addTree(tree);
                    } else {
                        if (!tw.isSubtree()) return List.of();
                        tw.enterSubtree();
                    }
                    tw.setRecursive(false);
                    List<String> names = new ArrayList<>();
                    while (tw.next()) names.add(tw.getNameString());
                    return names;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized List<String> listTree() {
        try {
            ObjectId head = repo.resolve(Constants.HEAD);
            if (head == null) return List.of();
            try (RevWalk rw = new RevWalk(repo); TreeWalk tw = new TreeWalk(repo)) {
                tw.addTree(rw.parseCommit(head).getTree());
                tw.setRecursive(true);
                List<String> paths = new ArrayList<>();
                while (tw.next()) paths.add(tw.getPathString());
                paths.sort(null);
                return paths;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
        try {
            for (var e : writes.entrySet()) {
                Path f = repo.getWorkTree().toPath().resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue());
                git.add().addFilepattern(e.getKey()).call();
            }
            for (String d : deletes) {
                if (!writes.containsKey(d)) git.rm().addFilepattern(d).call();
            }
            var status = git.status().call();
            boolean changed = !status.getAdded().isEmpty() || !status.getChanged().isEmpty()
                    || !status.getRemoved().isEmpty();
            if (!changed) return head();
            PersonIdent who = new PersonIdent(author, author + "@spaas.local");
            return git.commit().setMessage(message).setAuthor(who).setCommitter(who).call().name();
        } catch (GitAPIException e) {
            throw new IllegalStateException("Commit nije uspio: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized void push() throws PushRejectedException {
        try {
            Iterable<PushResult> results = transport(git.push()).setTimeout(GitRemoteCheck.TIMEOUT_S)
                    .setRemote(Constants.DEFAULT_REMOTE_NAME)
                    .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(LOCAL_REF + ":" + LOCAL_REF))
                    .call();
            for (PushResult r : results) {
                for (RemoteRefUpdate u : r.getRemoteUpdates()) {
                    switch (u.getStatus()) {
                        case OK, UP_TO_DATE -> {}
                        case REJECTED_NONFASTFORWARD, REJECTED_REMOTE_CHANGED ->
                            throw new PushRejectedException("Push odbijen: remote je ispred (" + u.getStatus() + ")");
                        default -> throw new IllegalStateException(
                                "Push nije uspio: " + u.getStatus() + " " + u.getMessage());
                    }
                }
            }
        } catch (GitAPIException e) {
            throw new IllegalStateException("Push nije uspio: " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized SyncResult fetchAndFastForward() {
        try {
            transport(git.fetch()).setRemote(Constants.DEFAULT_REMOTE_NAME).call();
            String oldHead = head();
            ObjectId remote = repo.resolve(REMOTE_REF);
            if (remote == null) return new SyncResult(oldHead, oldHead, false, false, List.of());
            ObjectId local = repo.resolve(Constants.HEAD);
            if (local != null && (local.equals(remote) || isAncestor(remote, local))) {
                return new SyncResult(oldHead, oldHead, false, false, List.of());
            }
            if (local != null && !isAncestor(local, remote)) {
                return new SyncResult(oldHead, oldHead, false, true, List.of());
            }
            if (local == null) {
                git.reset().setMode(ResetCommand.ResetType.HARD).setRef(remote.name()).call();
                // unborn branch: reset moves HEAD's target ref
            } else {
                git.merge().include(remote).setFastForward(MergeCommand.FastForwardMode.FF_ONLY).call();
            }
            String newHead = head();
            List<String> changed = changedPaths(local, ObjectId.fromString(newHead));
            recordRemote(changed, oldHead);
            return new SyncResult(oldHead, newHead, true, false, changed);
        } catch (GitAPIException e) {
            throw new IllegalStateException("Dohvat s remotea nije uspio: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized boolean aheadOfRemote() {
        try {
            ObjectId remote = repo.resolve(REMOTE_REF);
            ObjectId local = repo.resolve(Constants.HEAD);
            return remote != null && local != null && !local.equals(remote) && isAncestor(remote, local);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized String remoteHead() {
        try {
            ObjectId remote = repo.resolve(REMOTE_REF);
            return remote == null ? null : remote.name();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized SyncResult resetToRemote() {
        try {
            ObjectId remote = repo.resolve(REMOTE_REF);
            if (remote == null) {
                throw new IllegalStateException("Remote grana " + BRANCH + " ne postoji");
            }
            ObjectId local = repo.resolve(Constants.HEAD);
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(remote.name()).call();
            List<String> changed = changedPaths(local, remote);
            recordRemote(changed, local == null ? null : local.name());
            return new SyncResult(local == null ? null : local.name(), remote.name(), false, false, changed);
        } catch (GitAPIException e) {
            throw new IllegalStateException("Vraćanje na remote nije uspjelo: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void recordRemote(List<String> changed, String base) {
        for (String p : changed) {
            if (remoteChanges.add(p)) remoteBase.put(p, base);
        }
    }

    @Override
    public synchronized List<String> drainRemoteChanges() {
        List<String> out = List.copyOf(remoteChanges);
        remoteChanges.clear();
        remoteBase.clear();
        return out;
    }

    @Override
    public synchronized Map<String, String> drainRemoteChangesWithBase() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String p : remoteChanges) out.put(p, remoteBase.get(p));
        remoteChanges.clear();
        remoteBase.clear();
        return out;
    }

    private boolean isAncestor(ObjectId ancestor, ObjectId descendant) throws IOException {
        try (RevWalk rw = new RevWalk(repo)) {
            return rw.isMergedInto(rw.parseCommit(ancestor), rw.parseCommit(descendant));
        }
    }

    private List<String> changedPaths(ObjectId from, ObjectId to) throws IOException {
        try (RevWalk rw = new RevWalk(repo); DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            df.setRepository(repo);
            List<String> paths = new ArrayList<>();
            AbstractTreeIterator a = from == null ? new EmptyTreeIterator() : treeOf(rw, from);
            for (DiffEntry e : df.scan(a, treeOf(rw, to))) {
                paths.add(e.getChangeType() == DiffEntry.ChangeType.DELETE ? e.getOldPath() : e.getNewPath());
            }
            return paths;
        }
    }

    private AbstractTreeIterator treeOf(RevWalk rw, ObjectId commit) throws IOException {
        CanonicalTreeParser p = new CanonicalTreeParser();
        try (ObjectReader reader = repo.newObjectReader()) {
            p.reset(reader, rw.parseCommit(commit).getTree());
        }
        return p;
    }

    @Override
    public synchronized void resetHard(String commit) {
        try {
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(commit).call();
        } catch (GitAPIException e) {
            throw new IllegalStateException("Vraćanje repoa na commit nije uspjelo: " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized List<CommitInfo> log(int limit, String pathPrefix) {
        try {
            ObjectId head = repo.resolve(Constants.HEAD);
            if (head == null) return List.of();
            var cmd = git.log().setMaxCount(limit);
            if (pathPrefix != null && !pathPrefix.isEmpty()) cmd.addPath(pathPrefix);
            List<CommitInfo> out = new ArrayList<>();
            for (RevCommit c : cmd.call()) {
                ObjectId parent = c.getParentCount() > 0 ? c.getParent(0) : null;
                List<String> paths = changedPaths(parent, c);
                String full = c.getFullMessage();
                // cijeli blok traileru (Spaas-Backup, Spaas-Upgrade, Spaas-Source); bez bloka je to push
                Map<String, String> trailers = CommitTrailers.parse(full);
                out.add(new CommitInfo(c.name(), c.name().substring(0, 7), CommitTrailers.strip(full),
                        c.getAuthorIdent().getName(), Instant.ofEpochSecond(c.getCommitTime()),
                        paths, CommitSource.parse(trailers.get(CommitSource.TRAILER)), CommitInfo.serviceOf(paths),
                        CommitTrailers.backupTs(trailers), CommitTrailers.upgrade(trailers),
                        CommitTrailers.rollbackTs(trailers), CommitTrailers.upgradeTs(trailers)));
            }
            return out;
        } catch (GitAPIException e) {
            throw new IllegalStateException("Čitanje povijesti nije uspjelo: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized Map<String, String> trailers(String commit) {
        try (RevWalk rw = new RevWalk(repo)) {
            ObjectId id = repo.resolve(commit);
            if (id == null) {
                throw new IllegalArgumentException("Commit ne postoji: " + commit);
            }
            return CommitTrailers.parse(rw.parseCommit(id).getFullMessage());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized List<String> changedPaths(String commit) {
        try (RevWalk rw = new RevWalk(repo)) {
            ObjectId id = repo.resolve(commit);
            if (id == null) {
                throw new IllegalArgumentException("Commit ne postoji: " + commit);
            }
            RevCommit c = rw.parseCommit(id);
            return changedPaths(c.getParentCount() > 0 ? c.getParent(0) : null, c);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized String diff(String commit) {
        try (RevWalk rw = new RevWalk(repo)) {
            RevCommit c = rw.parseCommit(repo.resolve(commit));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (DiffFormatter df = new DiffFormatter(out)) {
                df.setRepository(repo);
                AbstractTreeIterator a = c.getParentCount() > 0 ? treeOf(rw, c.getParent(0)) : new EmptyTreeIterator();
                df.format(df.scan(a, treeOf(rw, c)));
            }
            return out.toString(java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
