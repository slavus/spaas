package net.slavus.spaas.testsupport;

import java.util.stream.Collectors;
import net.slavus.spaas.repo.GitStore;

/** Zadnji commitovi za poruku neuspjele usporedbe HEAD-a: odmah se vidi tko je commitao. */
public final class GitLog {

    private GitLog() {}

    /** Zadnjih pet commitova, {@code shortId poruka (autor)}, najnoviji prvi. */
    public static String recent(GitStore git) {
        return git.log(5, null).stream().map(c -> c.shortId() + " " + c.message() + " (" + c.author() + ")")
                .collect(Collectors.joining("; ", "[", "]"));
    }
}
