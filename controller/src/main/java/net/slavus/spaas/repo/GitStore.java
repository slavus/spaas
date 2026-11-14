package net.slavus.spaas.repo;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface GitStore {
    String head();

    Optional<byte[]> read(String path);

    /** Datoteka kakva je bila u commitu {@code commit}; prazno ako je tada nije bilo. */
    Optional<byte[]> readAt(String commit, String path);

    /** Names of the direct children of {@code dir}. */
    List<String> list(String dir);

    /**
     * Imena izravne djece {@code dir} u commitu {@code commit} (kao {@link #list} za HEAD). Zadana implementacija zna
     * samo trenutni HEAD (testni repoi); {@link JGitStore} čita bilo koji commit.
     */
    default List<String> listAt(String commit, String dir) {
        if (java.util.Objects.equals(commit, head())) return list(dir);
        throw new UnsupportedOperationException("listAt " + commit);
    }

    /** Sve putanje datoteka na HEAD-u (rekurzivno, abecedno); prazno bez commita. */
    List<String> listTree();

    /** Commits the changes; returns the current head without a new commit when nothing changed. */
    String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author);

    void push() throws PushRejectedException;

    /**
     * Dohvaća remote i fast-forwarda lokalnu granu. Putanje promijenjene fast-forwardom dodaju se u skup
     * neprimijenjenih promjena s remotea, bez obzira tko je dohvat pokrenuo.
     */
    SyncResult fetchAndFastForward();

    /**
     * Nakon dohvata: lokalna grana je strogo ispred remotea (remote je predak HEAD-a), npr. commit čiji je push
     * prekinut izlazom procesa. Razišle grane nisu „ispred“.
     */
    default boolean aheadOfRemote() {
        return false;
    }

    /**
     * Odbacuje lokalne commitove koje remote nema i postavlja granu na {@code origin/main}. Putanje koje se
     * time mijenjaju dodaju se u skup neprimijenjenih promjena s remotea. {@code oldHead} rezultata je odbačeni commit.
     */
    SyncResult resetToRemote();

    /** Vraća i prazni skup neprimijenjenih promjena s remotea (preuzima ga samo watcher). */
    List<String> drainRemoteChanges();

    /**
     * Kao {@link #drainRemoteChanges()}, uz commit u kojem je putanja bila prije prve neprimijenjene promjene (osnova
     * za usporedbu sadržaja); vrijednost je null kad osnova nije poznata.
     */
    default Map<String, String> drainRemoteChangesWithBase() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String p : drainRemoteChanges()) out.put(p, null);
        return out;
    }

    void resetHard(String commit);

    /**
     * Commit grane na remoteu kakav je bio kod zadnjeg uspješnog dohvata ili pusha (lokalna referenca praćenja), bez
     * mrežnog poziva; null kad ga nema (ili implementacija ne prati remote).
     */
    default String remoteHead() {
        return null;
    }

    /** Adresa remotea koju radna kopija prati ({@code remote.origin.url}); null kad je nema ili nije poznata. */
    default String remoteUrl() {
        return null;
    }

    List<CommitInfo> log(int limit, String pathPrefix);

    /** Unified diff of the commit against its parent. */
    String diff(String commit);

    /** Putanje koje commit mijenja prema prvom roditelju (kao {@link CommitInfo#paths()}). */
    List<String> changedPaths(String commit);

    /** Traileri poruke commita ({@link CommitTrailers#parse}); prazno kad ih nema. */
    default Map<String, String> trailers(String commit) {
        throw new UnsupportedOperationException("trailers " + commit);
    }
}
