package net.slavus.spaas.secrets;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.GitStore;

/**
 * Pregled svih {@code *.age} datoteka na HEAD-u: vrsta tajne, gdje se koristi (spec §14), broj X25519 stanza u
 * zaglavlju prema broju primatelja i može li ih kontroler dešifrirati trenutnim ključem. Vrijednosti se nikad ne
 * vraćaju; dešifrira se samo radi provjere.
 */
@ApplicationScoped
public class SecretsInventory {

    /**
     * Datoteka u pregledu.
     *
     * @param kind vrsta tajne (kod): {@code env}, {@code adopted}, {@code restic}, {@code backup-node},
     *     {@code backup-reader}, {@code backup-admin}, {@code ldap}, {@code registry}, {@code webhook}, {@code other}
     * @param usedWhere gdje se koristi (kod): {@code service-node}, {@code adopted-service}, {@code node-own-prefixes},
     *     {@code target-node-copy}, {@code controller}, {@code controller-and-node-pull}, {@code unknown}
     * @param stanzas broj X25519 stanza u zaglavlju
     * @param expected broj primatelja u {@code cluster/recipients.txt}; razlika znači da datoteku treba ponovno
     *     šifrirati
     * @param decryptable dešifrira li je trenutni ključ klastera
     * @param current šifrirana je za trenutne primatelje po zadnjem ponovnom šifriranju ({@link RecipientsState}):
     *     false kad se popis primatelja od tada promijenio (npr. ručno zamijenjen recovery ključ, isti broj stanza)
     */
    public record SecretFile(String path, String kind, String usedWhere, int stanzas, int expected,
            boolean decryptable, boolean current) {

        public boolean needsReencrypt() {
            return stanzas != expected || !current;
        }
    }

    /**
     * Jesu li sve datoteke šifrirane za trenutne primatelje, po sažetku u {@link RecipientsFile#MARKER} koji upisuje
     * ponovno šifriranje svih datoteka: {@code CURRENT} (sažetak odgovara {@code cluster/recipients.txt}),
     * {@code STALE} (popis se promijenio mimo ponovnog šifriranja), {@code UNKNOWN} (repo još nije ponovno šifriran;
     * tada odlučuje samo broj stanza).
     */
    public enum RecipientsState { CURRENT, STALE, UNKNOWN }

    private record Rule(Pattern path, String kind, String usedWhere) {}

    private static final String SEG = "[^/]+";

    /** Tablica tajni iz spec §14 (redom; prva koja odgovara). */
    private static final List<Rule> RULES = List.of(
            rule("services/" + SEG + "/\\.env\\.age", "env", "service-node"),
            rule("services/" + SEG + "/source/" + SEG + "\\.age", "adopted", "adopted-service"),
            rule("secrets/restic/" + SEG + "\\.age", "restic", "service-node"),
            rule("secrets/backup/" + SEG + "\\.age", "backup-node", "node-own-prefixes"),
            rule("secrets/backup-reader\\.age", "backup-reader", "target-node-copy"),
            rule("secrets/backup-admin\\.age", "backup-admin", "controller"),
            rule("secrets/ldap\\.age", "ldap", "controller"),
            rule("secrets/registry/" + SEG + "\\.age", "registry", "controller-and-node-pull"),
            rule("secrets/webhook\\.age", "webhook", "controller"));

    private static Rule rule(String regex, String kind, String usedWhere) {
        return new Rule(Pattern.compile(regex), kind, usedWhere);
    }

    private static final String HEADER = "age-encryption.org/v1";
    private static final String X25519_STANZA = "-> X25519 ";
    /** Zaglavlje s par stotina primatelja stane u ovo; dalje se ne čita. */
    private static final int MAX_HEADER = 64 * 1024;

    private final GitStore git;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;

    @Inject
    public SecretsInventory(GitStore git, AgeIdentity identity) {
        this(git, new JaggedAgeCrypto(), identity::current);
    }

    public SecretsInventory(GitStore git, AgeCrypto crypto, Supplier<String> identity) {
        this.git = git;
        this.crypto = crypto;
        this.identity = identity;
    }

    public RecipientsState recipientsState() {
        List<String> recipients = RecipientsFile.read(git).stream().map(RecipientsFile.Entry::recipient).toList();
        Optional<byte[]> marker = git.read(RecipientsFile.MARKER);
        if (marker.isEmpty()) return RecipientsState.UNKNOWN;
        String recorded = new String(marker.get(), StandardCharsets.UTF_8).strip();
        return recorded.equals(RecipientsFile.fingerprint(recipients)) ? RecipientsState.CURRENT
                : RecipientsState.STALE;
    }

    public List<SecretFile> list() {
        int expected = RecipientsFile.read(git).size();
        boolean current = recipientsState() != RecipientsState.STALE;
        String key = currentKey();
        List<SecretFile> out = new ArrayList<>();
        for (String path : git.listTree()) {
            if (!path.endsWith(".age")) continue;
            Optional<byte[]> bytes = git.read(path);
            if (bytes.isEmpty()) continue;
            Rule rule = RULES.stream().filter(r -> r.path().matcher(path).matches()).findFirst().orElse(null);
            out.add(new SecretFile(path, rule == null ? "other" : rule.kind(),
                    rule == null ? "unknown" : rule.usedWhere(), x25519Stanzas(bytes.get()), expected,
                    key != null && decrypts(bytes.get(), key), current));
        }
        return out;
    }

    private String currentKey() {
        try {
            return identity.get();
        } catch (RuntimeException e) {
            // bez ključa ništa nije dešifrabilno; pregled i dalje prikazuje datoteke
            return null;
        }
    }

    private boolean decrypts(byte[] cipher, String key) {
        try {
            crypto.decrypt(cipher, key);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Broj {@code -> X25519} stanza u age zaglavlju; 0 ako datoteka nije age. */
    static int x25519Stanzas(byte[] cipher) {
        int limit = Math.min(cipher.length, MAX_HEADER);
        int count = 0;
        int start = 0;
        boolean first = true;
        for (int i = 0; i < limit; i++) {
            if (cipher[i] != '\n') continue;
            String line = new String(cipher, start, i - start, StandardCharsets.US_ASCII);
            start = i + 1;
            if (first) {
                if (!line.equals(HEADER)) return 0;
                first = false;
            } else if (line.startsWith("---")) {
                return count;
            } else if (line.startsWith(X25519_STANZA)) {
                count++;
            }
        }
        // zaglavlje bez kraja (--- mac) nije ispravna age datoteka
        return 0;
    }
}
