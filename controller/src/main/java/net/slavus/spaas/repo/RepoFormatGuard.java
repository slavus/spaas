package net.slavus.spaas.repo;

import java.util.OptionalInt;

/**
 * Kontroler stariji od repoa ne piše: {@link #checkWritable} se zove prije svakog commita
 * ({@code change.CommitPush}). Format se čita s HEAD-a radne kopije, na koji bi commit išao, pa nema stanja koje bi
 * moglo zastarjeti. Servisi koji rade se ne diraju (i watcher tada ne primjenjuje promjene s remotea).
 */
public final class RepoFormatGuard {

    private RepoFormatGuard() {}

    /**
     * @throws RepoFormatNewerException kad je format repoa veći od {@link RepoFormat#CURRENT}
     */
    public static void checkWritable(GitStore git) {
        OptionalInt f = formatOrEmpty(git);
        if (f.isPresent() && f.getAsInt() > RepoFormat.CURRENT) {
            throw new RepoFormatNewerException(f.getAsInt(), RepoFormat.CURRENT);
        }
    }

    /**
     * Format repoa na HEAD-u; prazno kad nema {@code cluster.yml} ili se format ne može pročitati (pokvaren
     * {@code cluster.yml} ruši učitavanje klastera i bez ove provjere, a ispravak se mora moći commitati).
     */
    static OptionalInt formatOrEmpty(GitStore git) {
        try {
            return RepoFormat.at(git);
        } catch (IllegalArgumentException e) {
            return OptionalInt.empty();
        }
    }
}
