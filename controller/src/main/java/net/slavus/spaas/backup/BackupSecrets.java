package net.slavus.spaas.backup;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.EnvFile;

/**
 * Tajne backupa u gitu (age): lozinka restic repozitorija po servisu te vjerodajnice backup cilja
 * (po nodeu i administratorske). Vrijednosti se nikad ne vraćaju iz API-ja.
 */
public final class BackupSecrets {

    static final String PASSWORD_COMMIT = ": restic lozinka";
    static final String SYSTEM_AUTHOR = "spaas";
    private static final Pattern ENV_KEY = Pattern.compile("^[A-Z_][A-Z0-9_]*$");

    private final GitStore git;
    private final AgeCrypto crypto;

    public BackupSecrets(GitStore git, AgeCrypto crypto) {
        this.git = git;
        this.crypto = crypto;
    }

    /**
     * Zapis lozinke restic repozitorija za commit u istom koraku kao drugi tok (novi servis, uvoz, usklađivanje):
     * prazna mapa ako lozinka već postoji. Zovi unutar {@link RepoLock} nakon dohvata remotea.
     */
    public Map<String, byte[]> passwordWrites(String svc) {
        String path = RepoPaths.resticPassword(svc);
        if (git.read(path).isPresent()) {
            return Map.of();
        }
        byte[] plain = newPassword().getBytes(StandardCharsets.UTF_8);
        return Map.of(path, crypto.encrypt(plain, Recipients.read(git)));
    }

    /** Generira lozinku ako ne postoji (zasebni commit {@code <svc>: restic lozinka}); idempotentno. */
    public boolean ensurePassword(String svc) {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            Map<String, byte[]> writes = passwordWrites(svc);
            if (writes.isEmpty()) {
                return false;
            }
            CommitPush.run(git, git.head(), writes, Set.of(), svc + PASSWORD_COMMIT, SYSTEM_AUTHOR);
            return true;
        });
    }

    /** 32 nasumična bajta, base64url bez dopune. */
    static String newPassword() {
        byte[] b = new byte[32];
        // bez statičkog SecureRandom: native image inicijalizira klasu pri buildu (zapečeno sjeme)
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /**
     * Provjerava ključeve ({@code ^[A-Z_][A-Z0-9_]*$}) i vrijednosti (jedan red) pa šifrira kao .env.
     *
     * @throws ValidationException BACKUP_CREDENTIALS_INVALID; poruke imenuju ključ, nikad vrijednost
     */
    public byte[] encryptEnv(Map<String, String> env, List<String> recipients) {
        if (env == null || env.isEmpty()) {
            throw invalid("Nedostaju vjerodajnice (env)");
        }
        EnvFile file = new EnvFile(List.of());
        for (var e : new LinkedHashMap<>(env).entrySet()) {
            String key = e.getKey();
            if (key == null || !ENV_KEY.matcher(key).matches()) {
                throw invalid("Neispravan ključ vjerodajnice: [" + key + "] (dopuštena su velika slova A-Z, brojke i _,"
                        + " bez brojke na početku)");
            }
            try {
                file = file.with(key, e.getValue());
            } catch (EnvFile.InvalidEntryException ex) {
                throw invalid(ex.getMessage());
            }
        }
        return crypto.encrypt(file.serialize(), recipients);
    }

    /** Imena ključeva u šifriranim vjerodajnicama (bez vrijednosti); prazno ako ih nema. */
    public List<String> keyNames(String path, String identity) {
        return git.read(path)
                .map(cipher -> EnvFile.parse(crypto.decrypt(cipher, identity)).entries().stream()
                        .map(e -> e.key()).toList())
                .orElse(List.of());
    }

    private static ValidationException invalid(String message) {
        return new ValidationException(List.of(new Violation("BACKUP_CREDENTIALS_INVALID", null, message)));
    }
}
