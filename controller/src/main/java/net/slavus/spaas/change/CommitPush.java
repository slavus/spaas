package net.slavus.spaas.change;

import java.util.Map;
import java.util.Set;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.PushRejectedException;

/** Commit i push uz poništavanje lokalnog commita ako push ne uspije. Zovi unutar {@link RepoLock}. */
public final class CommitPush {

    private CommitPush() {}

    /** Commit pozadinskog posla ({@link CommitSource#JOB}); GUI i drift prosljeđuju izvor izravno. */
    public static String run(GitStore git, String oldHead, Map<String, byte[]> writes, Set<String> deletes,
            String message, String author) {
        return run(CommitSource.JOB, git, oldHead, writes, deletes, message, author);
    }

    /**
     * Poruka dobiva trailer {@code Spaas-Source}.
     *
     * @throws ConflictException ako remote odbije push; lokalni commit je tada poništen
     */
    public static String run(CommitSource source, GitStore git, String oldHead, Map<String, byte[]> writes,
            Set<String> deletes, String message, String author) {
        try {
            String commit = git.commit(writes, deletes, source.tag(message), author);
            git.push();
            return commit;
        } catch (PushRejectedException e) {
            git.resetHard(oldHead);
            throw new ConflictException(remoteHeadAfterReset(git, oldHead));
        } catch (RuntimeException e) {
            git.resetHard(oldHead);
            throw e;
        }
    }

    /** Nakon odbijenog pusha pokušava dohvatiti novi remote HEAD da ga klijent dobije u odgovoru. */
    private static String remoteHeadAfterReset(GitStore git, String oldHead) {
        try {
            git.fetchAndFastForward();
            return git.head();
        } catch (RuntimeException e) {
            return oldHead;
        }
    }
}
