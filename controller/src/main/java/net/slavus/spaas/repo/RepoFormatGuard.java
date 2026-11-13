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
     * Je li repo na HEAD-u u formatu novijem od {@link RepoFormat#CURRENT} (kontroler tada radi samo za čitanje: API
     * odbija izmjene, zakazani poslovi ne diraju nodeove). Greška čitanja repoa nije „noviji“.
     */
    public static boolean newer(GitStore git) {
        try {
            OptionalInt f = formatOrEmpty(git);
            return f.isPresent() && f.getAsInt() > RepoFormat.CURRENT;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Format repoa na HEAD-u; prazno kad nema {@code cluster.yml} ili se format ne može pročitati (pokvaren
     * {@code cluster.yml} ruši učitavanje klastera i bez ove provjere, a ispravak se mora moći commitati).
     */
    public static OptionalInt formatOrEmpty(GitStore git) {
        try {
            return RepoFormat.at(git);
        } catch (IllegalArgumentException e) {
            return OptionalInt.empty();
        }
    }
}
