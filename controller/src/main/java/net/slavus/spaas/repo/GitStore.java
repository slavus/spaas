package net.slavus.spaas.repo;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface GitStore {
    String head();

    Optional<byte[]> read(String path);

    /** Names of the direct children of {@code dir}. */
    List<String> list(String dir);

    /** Commits the changes; returns the current head without a new commit when nothing changed. */
    String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author);

    void push() throws PushRejectedException;

    SyncResult fetchAndFastForward();

    void resetHard(String commit);

    List<CommitInfo> log(int limit, String pathPrefix);

    /** Unified diff of the commit against its parent. */
    String diff(String commit);
}
