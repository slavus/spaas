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
import java.util.function.UnaryOperator;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;

/**
 * Kad se koja varijabla .env-a servisa zadnji put promijenila (spec 14: u povijesti se vidi samo koji se ključ
 * promijenio). Čita do {@code cap} zadnjih commitova koji diraju {@code services/<svc>/.env.age}, dešifrira svaku
 * verziju na kontroleru i uspoređuje sažetke vrijednosti po ključu. Ni vrijednosti ni sažeci ne izlaze iz ove klase:
 * rezultat su samo ključevi, vrijeme i autor commita. Ključ koji se nije mijenjao unutar {@code cap} commitova nema
 * unos (starije se ne čita). Rezultat se pamti po servisu dok se HEAD ne promijeni.
 */
public class EnvHistory {

    /** Zadnja promjena vrijednosti ključa: vrijeme i autor commita; nikad vrijednost. */
    public record KeyChange(Instant time, String author) {}

    private record Cached(String head, Map<String, KeyChange> result) {}

    private final GitStore git;
    private final UnaryOperator<byte[]> decrypt;
    private final int cap;
    private final Map<String, Cached> cache = new HashMap<>();

    public EnvHistory(GitStore git, UnaryOperator<byte[]> decrypt, int cap) {
        this.git = git;
        this.decrypt = decrypt;
        this.cap = cap;
    }

    public synchronized Map<String, KeyChange> forService(String svc) {
        String head = git.head();
        Cached c = cache.get(svc);
        if (c != null && Objects.equals(c.head(), head)) {
            return c.result();
        }
        Map<String, KeyChange> result = compute(svc);
        cache.put(svc, new Cached(head, result));
        return result;
    }

    private Map<String, KeyChange> compute(String svc) {
        String path = RepoPaths.envAge(svc);
        // log s putanjom vraća i commit koji je datoteku obrisao; njegova verzija je prazna
        List<CommitInfo> commits = git.log(cap + 1, path);
        if (commits.isEmpty()) {
            return Map.of();
        }
        boolean truncated = commits.size() > cap;
        List<Map<String, String>> versions = new ArrayList<>();
        for (CommitInfo c : commits) {
            versions.add(digests(git.readAt(c.id(), path)));
        }
        Map<String, KeyChange> out = new LinkedHashMap<>();
        Map<String, String> current = versions.get(0);
        for (String key : current.keySet()) {
            int limit = truncated ? cap : commits.size();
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
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (EnvEntry e : EnvFile.parse(decrypt.apply(cipher.get())).entries()) {
                out.put(e.key(), java.util.HexFormat.of().formatHex(
                        sha.digest(e.value().getBytes(StandardCharsets.UTF_8))));
            }
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        } catch (RuntimeException ex) {
            // neispravna stara verzija (ručna izmjena): tretira se kao prazna, promjena pada na sljedeći commit
            return out;
        }
        return out;
    }
}
