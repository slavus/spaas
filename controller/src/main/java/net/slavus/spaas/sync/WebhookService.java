package net.slavus.spaas.sync;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Webhook za push u repo: tajna u {@code secrets/webhook.age} (šifrirana za primatelje klastera), provjera poziva,
 * ograničenje na jedan prihvaćeni poziv u sekundi i zadnja isporuka za GUI. Ispravan poziv samo pokreće dohvat
 * konfiguriranog remotea ({@link RepoWatcher#syncNow()}); ništa iz tijela poziva se ne koristi.
 */
@ApplicationScoped
public class WebhookService {

    static final String AUDIT_SECRET = "webhook tajna promijenjena";
    static final String AUDIT_DISABLED = "webhook isključen";
    static final int SECRET_LENGTH = 32;
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final long MIN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    public enum Outcome {
        /** nema tajne: webhook je isključen */
        DISABLED,
        /** potpis ili token nedostaje ili ne odgovara */
        REJECTED,
        /** ispravan poziv unutar sekunde od prethodnog prihvaćenog */
        RATE_LIMITED,
        /** sinkronizacija je pokrenuta (ili spojena s onom koja radi) */
        ACCEPTED
    }

    /** {@code result}: accepted | rejected | rateLimited. */
    public record Delivery(Instant at, String result) {}

    public record Status(boolean enabled, Delivery lastDelivery) {}

    public record Rotated(String secret, String commit) {}

    private final GitStore git;
    private final Audit audit;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final RepoWatcher watcher;
    private final LongSupplier nanoTime;

    /** Zadnja dešifrirana tajna i šifrat iz kojeg je, da se age ne dešifrira kod svakog poziva. */
    private byte[] cachedCipher;
    private String cachedSecret;
    private boolean anyAccepted;
    private long lastAcceptedNanos;
    private volatile Delivery lastDelivery;

    @Inject
    public WebhookService(GitStore git, Audit audit, RepoWatcher watcher,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, audit, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")), watcher,
                System::nanoTime);
    }

    WebhookService(GitStore git, Audit audit, AgeCrypto crypto, Supplier<String> identity, RepoWatcher watcher,
            LongSupplier nanoTime) {
        this.git = git;
        this.audit = audit;
        this.crypto = crypto;
        this.identity = identity;
        this.watcher = watcher;
        this.nanoTime = nanoTime;
    }

    public boolean enabled() {
        return secret().isPresent();
    }

    public Status status() {
        return new Status(enabled(), lastDelivery);
    }

    /** Provjerava poziv i, ako je ispravan i nije ograničen, pokreće sinkronizaciju bez čekanja na nju. */
    public Outcome handle(byte[] body, String hubSignature256, String giteaSignature, String gitlabToken) {
        Optional<String> secret = secret();
        if (secret.isEmpty()) {
            return Outcome.DISABLED;
        }
        if (!WebhookVerifier.verify(secret.get(), body, hubSignature256, giteaSignature, gitlabToken)) {
            record("rejected");
            return Outcome.REJECTED;
        }
        // ograničenje tek nakon provjere: pozivi bez tajne ne mogu potrošiti ispravnima mjesto
        if (!tryAcquire()) {
            record("rateLimited");
            return Outcome.RATE_LIMITED;
        }
        record("accepted");
        watcher.syncNow();
        return Outcome.ACCEPTED;
    }

    /** Nova tajna (prva ili zamjena): commit šifrirane tajne; tekst se vraća samo ovdje, jednom. */
    public Rotated rotate(String author) {
        String secret = generate();
        String commit = RepoLock.run(() -> {
            git.fetchAndFastForward();
            byte[] cipher = crypto.encrypt(secret.getBytes(StandardCharsets.UTF_8), Recipients.read(git));
            String c = CommitPush.run(CommitSource.GUI, git, git.head(), Map.of(RepoPaths.webhookSecret(), cipher),
                    Set.of(), "webhook: nova tajna", author);
            audit.record(author, AUDIT_SECRET, RepoPaths.webhookSecret());
            return c;
        });
        return new Rotated(secret, commit);
    }

    /** Briše tajnu (webhook se isključuje); null kad tajne nije ni bilo. */
    public String disable(String author) {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (git.read(RepoPaths.webhookSecret()).isEmpty()) {
                return null;
            }
            String c = CommitPush.run(CommitSource.GUI, git, git.head(), Map.of(),
                    Set.of(RepoPaths.webhookSecret()), "webhook: isključen", author);
            audit.record(author, AUDIT_DISABLED, RepoPaths.webhookSecret());
            return c;
        });
    }

    /** Tajna iz HEAD-a radne kopije (prati i ručnu izmjenu pushom, nakon dohvata). */
    private Optional<String> secret() {
        Optional<byte[]> cipher = git.read(RepoPaths.webhookSecret());
        if (cipher.isEmpty()) {
            return Optional.empty();
        }
        synchronized (this) {
            if (cachedCipher == null || !Arrays.equals(cachedCipher, cipher.get())) {
                String plain = new String(crypto.decrypt(cipher.get(), identity.get()), StandardCharsets.UTF_8).strip();
                cachedCipher = cipher.get();
                cachedSecret = plain;
            }
            return cachedSecret.isEmpty() ? Optional.empty() : Optional.of(cachedSecret);
        }
    }

    private synchronized boolean tryAcquire() {
        long now = nanoTime.getAsLong();
        if (anyAccepted && now - lastAcceptedNanos < MIN_INTERVAL_NANOS) {
            return false;
        }
        anyAccepted = true;
        lastAcceptedNanos = now;
        return true;
    }

    private void record(String result) {
        lastDelivery = new Delivery(Instant.now().truncatedTo(ChronoUnit.SECONDS), result);
    }

    private static String generate() {
        // SecureRandom po pozivu, ne u polju: native image ne smije zapeći sjeme u image heap
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(SECRET_LENGTH);
        for (int i = 0; i < SECRET_LENGTH; i++) {
            sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
