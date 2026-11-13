package net.slavus.spaas.testsupport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.SyncResult;

/**
 * Repo u memoriji samo za čitanje stanja ({@code ClusterState.load}): datoteke HEAD-a po putanji. Commit, push i
 * sinkronizacija nisu podržani.
 */
public final class MemGit implements GitStore {

    private final Map<String, byte[]> files = new TreeMap<>();

    public MemGit put(String path, String content) {
        files.put(path, content.getBytes(StandardCharsets.UTF_8));
        return this;
    }

    public MemGit put(String path, byte[] content) {
        files.put(path, content);
        return this;
    }

    @Override
    public String head() {
        return "mem";
    }

    @Override
    public Optional<byte[]> read(String path) {
        return Optional.ofNullable(files.get(path));
    }

    @Override
    public Optional<byte[]> readAt(String commit, String path) {
        return read(path);
    }

    @Override
    public List<String> list(String dir) {
        List<String> out = new ArrayList<>();
        for (String p : files.keySet()) {
            if (p.startsWith(dir + "/")) {
                String name = p.substring(dir.length() + 1).split("/")[0];
                if (!out.contains(name)) out.add(name);
            }
        }
        return out;
    }

    @Override
    public List<String> listTree() {
        return List.copyOf(files.keySet());
    }

    @Override
    public String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void push() {
        throw new UnsupportedOperationException();
    }

    @Override
    public SyncResult fetchAndFastForward() {
        throw new UnsupportedOperationException();
    }

    @Override
    public SyncResult resetToRemote() {
        throw new UnsupportedOperationException();
    }

    @Override
    public List<String> drainRemoteChanges() {
        return List.of();
    }

    @Override
    public void resetHard(String commit) {
        throw new UnsupportedOperationException();
    }

    @Override
    public List<CommitInfo> log(int limit, String pathPrefix) {
        return List.of();
    }

    @Override
    public String diff(String commit) {
        return "";
    }

    @Override
    public List<String> changedPaths(String commit) {
        return List.of();
    }
}
