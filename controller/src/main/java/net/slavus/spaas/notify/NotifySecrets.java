package net.slavus.spaas.notify;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.KeyringAgeCrypto;

/**
 * Tajne obavijesti u {@code secrets/notify.age} ({@code .env} oblik: {@code SMTP_PASSWORD}, {@code WEBHOOK_URL},
 * {@code WEBHOOK_SECRET}). URL webhooka je tajna (Slack i Telegram u njemu nose token). Vrijednosti se drže samo u
 * memoriji i nikad ne idu u log, audit, API, {@code notify_log} ni poruke grešaka.
 */
@ApplicationScoped
public class NotifySecrets {

    public static final String SMTP_PASSWORD = "SMTP_PASSWORD";
    public static final String WEBHOOK_URL = "WEBHOOK_URL";
    public static final String WEBHOOK_SECRET = "WEBHOOK_SECRET";
    static final int MAX_VALUE = 2048;

    /** Dešifrirane tajne; null = nije postavljena. */
    public record Values(String smtpPassword, String webhookUrl, String webhookSecret) {
        public static final Values NONE = new Values(null, null, null);

        public boolean empty() {
            return smtpPassword == null && webhookUrl == null && webhookSecret == null;
        }

        @Override
        public String toString() {
            return "Values[smtpPassword=" + (smtpPassword != null) + ", webhookUrl=" + (webhookUrl != null)
                    + ", webhookSecret=" + (webhookSecret != null) + "]";
        }
    }

    /** Izmjena: null = zadrži, {@code ""} = obriši, inače nova vrijednost. */
    public record Update(String smtpPassword, String webhookUrl, String webhookSecret) {
        public boolean any() {
            return smtpPassword != null || webhookUrl != null || webhookSecret != null;
        }

        @Override
        public String toString() {
            return "Update";
        }
    }

    /** Šifrat se ne može dešifrirati ili pročitati (poruka bez sadržaja). */
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }
    }

    private final GitStore git;
    private final AgeIdentity identity;
    private final AgeCrypto crypto;

    private record Cached(byte[] sha256, Values values) {}

    private volatile Cached cache;

    @Inject
    public NotifySecrets(GitStore git, AgeIdentity identity) {
        this(git, identity, new KeyringAgeCrypto(identity));
    }

    public NotifySecrets(GitStore git, AgeIdentity identity, AgeCrypto crypto) {
        this.git = git;
        this.identity = identity;
        this.crypto = crypto;
    }

    /**
     * Tajne iz HEAD-a; dešifrira se samo kad se šifrat promijeni. Pod {@code RepoLock} (nakon dohvata) daje stanje
     * zaključanog HEAD-a.
     *
     * @throws Unavailable datoteka se ne može pročitati ili dešifrirati
     */
    public Values read() {
        Optional<byte[]> cipher;
        try {
            cipher = git.read(RepoPaths.notifySecret());
        } catch (RuntimeException e) {
            throw new Unavailable("secrets/notify.age se ne može pročitati");
        }
        if (cipher.isEmpty()) return Values.NONE;
        byte[] digest = sha256(cipher.get());
        Cached c = cache;
        if (c != null && MessageDigest.isEqual(c.sha256(), digest)) return c.values();
        Values v;
        try {
            EnvFile env = EnvFile.parse(crypto.decrypt(cipher.get(), identity.current()));
            v = new Values(value(env, SMTP_PASSWORD), value(env, WEBHOOK_URL), value(env, WEBHOOK_SECRET));
        } catch (RuntimeException e) {
            // poruka dešifriranja ne sadrži tajnu, ali se ne prosljeđuje
            throw new Unavailable("secrets/notify.age se ne može dešifrirati");
        }
        cache = new Cached(digest, v);
        return v;
    }

    /** Tajne nakon izmjene ({@code null} zadrži, {@code ""} obriši). */
    public static Values merge(Values cur, Update u) {
        return new Values(pick(cur.smtpPassword(), u.smtpPassword()), pick(cur.webhookUrl(), u.webhookUrl()),
                pick(cur.webhookSecret(), u.webhookSecret()));
    }

    /** Sadržaj {@code secrets/notify.age} za commit; prazno kad nijedna tajna nije postavljena (datoteka se briše). */
    public Optional<byte[]> encrypt(Values v, List<String> recipients) {
        if (v.empty()) return Optional.empty();
        EnvFile env = new EnvFile(new ArrayList<>());
        if (v.smtpPassword() != null) env = env.with(SMTP_PASSWORD, v.smtpPassword());
        if (v.webhookUrl() != null) env = env.with(WEBHOOK_URL, v.webhookUrl());
        if (v.webhookSecret() != null) env = env.with(WEBHOOK_SECRET, v.webhookSecret());
        return Optional.of(crypto.encrypt(env.serialize(), recipients));
    }

    /**
     * Vrijednost tajne prije spremanja: jedan redak bez navodnika, najviše {@value #MAX_VALUE} znakova.
     *
     * @return opis problema bez vrijednosti ili null
     */
    public static String problem(String value) {
        if (value == null || value.isEmpty()) return null;
        if (value.length() > MAX_VALUE) return "predugačka vrijednost";
        if (value.chars().anyMatch(ch -> ch == '\n' || ch == '\r' || ch == '\'' || ch == 0)) {
            return "nedopušteni znak (novi red ili ')";
        }
        return null;
    }

    private static String pick(String cur, String next) {
        if (next == null) return cur;
        return next.isEmpty() ? null : next;
    }

    private static String value(EnvFile env, String key) {
        return env.entries().stream().filter(e -> key.equals(e.key())).map(EnvEntry::value)
                .filter(s -> s != null && !s.isEmpty()).findFirst().orElse(null);
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
