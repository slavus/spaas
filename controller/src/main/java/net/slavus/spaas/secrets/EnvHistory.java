package net.slavus.spaas.secrets;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;

/**
 * Kad se koja varijabla .env-a servisa zadnji put promijenila (spec 14: u povijesti se vidi samo koji se ključ
 * promijenio). Čita do {@code cap} zadnjih commitova koji diraju {@code services/<svc>/.env.age}, dešifrira svaku
 * verziju na kontroleru i uspoređuje sažetke vrijednosti po ključu. Ni vrijednosti ni sažeci ne izlaze iz ove klase:
 * rezultat su samo ključevi, vrijeme i autor commita. Ključ koji se nije mijenjao unutar {@code cap} commitova nema
 * unos (starije se ne čita). Rezultat se pamti po servisu dok se ne pojavi nov commit koji dira njegov
 * {@code .env.age}; izračun za jedan servis ne čeka druge.
 */
public class EnvHistory {

    /** Zadnja promjena vrijednosti ključa: vrijeme i autor commita; nikad vrijednost. */
    public record KeyChange(Instant time, String author) {}

    /** Verzija .env.age se ne može dešifrirati (ključ kontrolera, oštećena datoteka): povijest nije poznata. */
    public static final class UnreadableException extends IllegalStateException {
        public UnreadableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** {@code envCommit}: zadnji commit koji dira .env.age servisa (null kad ga nema). */
    private record Cached(String envCommit, Map<String, KeyChange> result) {}

    private final GitStore git;
    private final UnaryOperator<byte[]> decrypt;
    private final int cap;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** jedan izračun po servisu u isto vrijeme; različiti servisi se ne čekaju */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public EnvHistory(GitStore git, UnaryOperator<byte[]> decrypt, int cap) {
        this.git = git;
        this.decrypt = decrypt;
        this.cap = cap;
    }

    /**
     * Zadnja promjena po ključu. Pamti se dok se ne pojavi nov commit koji dira {@code .env.age} servisa.
     *
     * @throws UnreadableException verzija .env.age se ne može dešifrirati (povijest nije poznata, nije prazna)
     */
    public Map<String, KeyChange> forService(String svc) {
        synchronized (locks.computeIfAbsent(svc, k -> new Object())) {
            List<CommitInfo> last = git.log(1, RepoPaths.envAge(svc));
            String envCommit = last.isEmpty() ? null : last.get(0).id();
            Cached c = cache.get(svc);
            if (c != null && Objects.equals(c.envCommit(), envCommit)) {
                return c.result();
            }
            Map<String, KeyChange> result = envCommit == null ? Map.of() : compute(svc);
            cache.put(svc, new Cached(envCommit, result));
            return result;
        }
    }

    /**
     * Commitovi koji ne mijenjaju sadržaj .env-a (ponovno šifriranje pri dodavanju recovery ključa ili rotaciji) ne
     * troše ograničenje {@code cap}: čita se do {@value #SCAN_FACTOR} puta više commitova, a broje se samo oni koji
     * mijenjaju sadržaj.
     */
    static final int SCAN_FACTOR = 4;

    private Map<String, KeyChange> compute(String svc) {
        String path = RepoPaths.envAge(svc);
        int fetch = cap * SCAN_FACTOR;
        // log s putanjom vraća i commit koji je datoteku obrisao; njegova verzija je prazna
        List<CommitInfo> commits = git.log(fetch + 1, path);
        if (commits.isEmpty()) {
            return Map.of();
        }
        boolean truncated = commits.size() > fetch;
        List<Map<String, String>> versions = new ArrayList<>();
        for (CommitInfo c : commits) {
            versions.add(digests(git.readAt(c.id(), path)));
        }
        // commitovi do cap-te stvarne promjene sadržaja
        int max = truncated ? fetch : commits.size();
        int limit = 0;
        int changes = 0;
        while (limit < max && changes < cap) {
            Map<String, String> older = limit + 1 < versions.size() ? versions.get(limit + 1) : Map.of();
            if (!versions.get(limit).equals(older)) changes++;
            limit++;
        }
        Map<String, KeyChange> out = new LinkedHashMap<>();
        Map<String, String> current = versions.get(0);
        for (String key : current.keySet()) {
            for (int i = 0; i < limit; i++) {
                String newer = versions.get(i).get(key);
                String older = i + 1 < versions.size() ? versions.get(i + 1).get(key) : null;
                if (!Objects.equals(newer, older)) {
                    out.put(key, new KeyChange(commits.get(i).time(), commits.get(i).author()));
                    break;
                }
            }
        }
        return Map.copyOf(out);
    }

    /** Sažetak vrijednosti po ključu; samo za usporedbu unutar ove klase. */
    private Map<String, String> digests(Optional<byte[]> cipher) {
        Map<String, String> out = new HashMap<>();
        if (cipher.isEmpty()) {
            return out;
        }
        byte[] plain;
        try {
            plain = decrypt.apply(cipher.get());
        } catch (RuntimeException ex) {
            // ključ kontrolera ili oštećena datoteka: bez toga bi povijest izgledala prazna („starije“)
            throw new UnreadableException(".env.age se ne može dešifrirati, pa povijest promjena nije poznata: "
                    + ex.getMessage(), ex);
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (EnvEntry e : EnvFile.parse(plain).entries()) {
                out.put(e.key(), java.util.HexFormat.of().formatHex(
                        sha.digest(e.value().getBytes(StandardCharsets.UTF_8))));
            }
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        } catch (RuntimeException ex) {
            // neispravan sadržaj stare verzije (ručna izmjena): tretira se kao prazna, promjena pada na sljedeći commit
            return new HashMap<>();
        }
        return out;
    }
}
