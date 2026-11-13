package net.slavus.spaas.change;

import java.util.Map;
import java.util.Set;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.RepoFormatGuard;

/** Commit i push uz poništavanje lokalnog commita ako push ne uspije. Zovi unutar {@link RepoLock}. */
public final class CommitPush {

    private CommitPush() {}

    /** Razlog zabrane commitova (kontroler upravo izlazi radi novog remotea) ili null. */
    private static volatile String frozen;

    /**
     * Od sada svaki commit baca {@link RestartPendingException} (zovi pod RepoLockom, nakon zadnjeg pusha prije
     * izlaza): commit nastao za vrijeme gašenja otišao bi samo na stari remote.
     */
    public static void freeze(String reason) {
        frozen = reason;
    }

    /** Samo za testove (proces ne izlazi). */
    public static void unfreeze() {
        frozen = null;
    }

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
        return run(source, git, oldHead, writes, deletes, message, author, Map.of());
    }

    /**
     * Kao {@link #run(CommitSource, GitStore, String, Map, Set, String, String)}, s dodatnim trailerima prije
     * {@code Spaas-Source} (npr. {@code Spaas-Backup}, {@code Spaas-Upgrade}; {@link CommitSource#tag(String, Map)}).
     */
    public static String run(CommitSource source, GitStore git, String oldHead, Map<String, byte[]> writes,
            Set<String> deletes, String message, String author, Map<String, String> trailers) {
        // kontroler stariji od repoa radi samo za čitanje (RepoFormatNewerException, 409 REPO_FORMAT_NEWER)
        RepoFormatGuard.checkWritable(git);
        return commitAndPush(source, git, oldHead, writes, deletes, message, author, trailers);
    }

    /**
     * Samo za {@code repo.RepoMigrator}: commit koji mijenja sam format repoa (povratak migracije nakon neuspjele
     * nadogradnje spaasa), pa smije i kad je repo u novijem formatu od podržanog. Zamrznut repo ga i dalje odbija.
     */
    public static String runFormatChange(GitStore git, String oldHead, Map<String, byte[]> writes,
            Set<String> deletes, String message, String author, Map<String, String> trailers) {
        return commitAndPush(CommitSource.JOB, git, oldHead, writes, deletes, message, author, trailers);
    }

    private static String commitAndPush(CommitSource source, GitStore git, String oldHead,
            Map<String, byte[]> writes, Set<String> deletes, String message, String author,
            Map<String, String> trailers) {
        String reason = frozen;
        if (reason != null) throw new RestartPendingException(reason);
        String tagged = source.tag(message, trailers);
        try {
            String commit = git.commit(writes, deletes, tagged, author);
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
