package net.slavus.spaas.repo;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Pogled samo za čitanje na jedan commit: {@link #read} i {@link #list} čitaju taj commit, a ne trenutni HEAD. Tako
 * se iz više čitanja (npr. {@code ClusterState.load}) dobije dosljedna snimka i dok drugi tok commita. Pisanje i
 * sinkronizacija nisu dopušteni.
 */
public final class PinnedGitStore implements GitStore {

    private final GitStore git;
    private final String commit;

    public PinnedGitStore(GitStore git, String commit) {
        this.git = java.util.Objects.requireNonNull(git);
        this.commit = java.util.Objects.requireNonNull(commit);
    }

    @Override
    public String head() {
        return commit;
    }

    @Override
    public Optional<byte[]> read(String path) {
        return git.readAt(commit, path);
    }

    @Override
    public Optional<byte[]> readAt(String c, String path) {
        return git.readAt(c, path);
    }

    @Override
    public List<String> list(String dir) {
        return git.listAt(commit, dir);
    }

    @Override
    public List<String> listAt(String c, String dir) {
        return git.listAt(c, dir);
    }

    @Override
    public List<String> listTree() {
        throw readOnly();
    }

    @Override
    public String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
        throw readOnly();
    }

    @Override
    public void push() {
        throw readOnly();
    }

    @Override
    public SyncResult fetchAndFastForward() {
        throw readOnly();
    }

    @Override
    public SyncResult resetToRemote() {
        throw readOnly();
    }

    @Override
    public List<String> drainRemoteChanges() {
        throw readOnly();
    }

    @Override
    public void resetHard(String c) {
        throw readOnly();
    }

    @Override
    public List<CommitInfo> log(int limit, String pathPrefix) {
        throw readOnly();
    }

    @Override
    public String diff(String c) {
        return git.diff(c);
    }

    @Override
    public List<String> changedPaths(String c) {
        return git.changedPaths(c);
    }

    @Override
    public Map<String, String> trailers(String c) {
        return git.trailers(c);
    }

    private static UnsupportedOperationException readOnly() {
        return new UnsupportedOperationException("pogled na commit je samo za čitanje");
    }
}
