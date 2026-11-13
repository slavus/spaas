package net.slavus.spaas.sync;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Webhook za push u repo: tajna u {@code secrets/webhook.age} (šifrirana za primatelje klastera), provjera poziva,
 * ograničenje na jedan prihvaćeni poziv u sekundi i zadnje isporuke za GUI. Ispravan poziv samo pokreće dohvat
 * konfiguriranog remotea ({@link RepoWatcher#syncNow()}); ništa iz tijela poziva se ne koristi.
 *
 * <p>Tajna se drži u snimci u memoriji koja se osvježava pri pokretanju, nakon zamjene ili isključivanja i nakon
 * svakog kruga {@link RepoWatcher}a; HTTP poziv nikad ne čita git ni ne dešifrira.
 */
@ApplicationScoped
public class WebhookService {

    private static final Logger LOG = Logger.getLogger(WebhookService.class);

    static final String AUDIT_SECRET = "webhook tajna promijenjena";
    static final String AUDIT_DISABLED = "webhook isključen";
    static final String UNDECRYPTABLE = "tajna se ne može dešifrirati";
    static final String NOT_LOADED = "tajna još nije učitana iz repoa";
    static final int SECRET_LENGTH = 32;
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final long MIN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    public enum Outcome {
        /** nema remotea ili tajne: webhook je isključen */
        DISABLED,
        /** tajna postoji, ali nije učitana ili se ne može dešifrirati */
        UNAVAILABLE,
        /** potpis ili token nedostaje ili ne odgovara */
        REJECTED,
        /** ispravan poziv unutar sekunde od prethodnog prihvaćenog: spaja se u sljedeći krug */
        RATE_LIMITED,
        /** sinkronizacija je pokrenuta (ili spojena s onom koja radi) */
        ACCEPTED
    }

    /** {@code result}: accepted | coalesced (prihvaćene), rejected (odbijene). */
    public record Delivery(Instant at, String result) {}

    /** {@code error}: tajna postoji, ali webhook ne radi (tekst za GUI, bez detalja). */
    public record Status(boolean enabled, String error, Delivery lastAccepted, Delivery lastRejected) {}

    public record Rotated(String secret, String commit) {}

    /** Snimka tajne; {@code cipherHash} prati šifrat, pa se isti šifrat (i neuspjeh) ne dešifrira ponovno. */
    private record Snapshot(byte[] cipherHash, String secret, String error) {
        static final Snapshot NONE = new Snapshot(null, null, null);
    }

    private final GitStore git;
    private final Audit audit;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final RepoWatcher watcher;
    private final LongSupplier nanoTime;
    private final boolean remote;

    /** null dok se snimka prvi put ne učita. */
    private volatile Snapshot snapshot;
    private boolean anyAccepted;
    private long lastAcceptedNanos;
    private volatile Delivery lastAccepted;
    private volatile Delivery lastRejected;

    @Inject
    public WebhookService(GitStore git, Audit audit, RepoWatcher watcher, WebhookClock clock,
            AgeIdentity identity,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, audit, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity::current, watcher,
                clock::nanoTime, net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
    }

    WebhookService(GitStore git, Audit audit, AgeCrypto crypto, Supplier<String> identity, RepoWatcher watcher,
            LongSupplier nanoTime, boolean remote) {
        this.git = git;
        this.audit = audit;
        this.crypto = crypto;
        this.identity = identity;
        this.watcher = watcher;
        this.nanoTime = nanoTime;
        this.remote = remote;
    }

    void onStart(@Observes StartupEvent e) {
        start();
    }

    /** Prijava za osvježavanje nakon svakog kruga i prvo učitavanje snimke. */
    void start() {
        if (!remote) {
            snapshot = Snapshot.NONE;
            return;
        }
        watcher.onSynced(this::refresh);
        refresh();
    }

    /** Ponovno čita {@code secrets/webhook.age}; dešifrira samo kad se šifrat promijenio. Nikad ne baca. */
    public void refresh() {
        if (!remote) {
            return;
        }
        Optional<byte[]> cipher;
        try {
            cipher = git.read(RepoPaths.webhookSecret());
        } catch (RuntimeException e) {
            LOG.warn("Tajna webhooka nije pročitana iz repoa", e);
            return; // stara snimka ostaje (ili nijedna: webhook vraća 503)
        }
        if (cipher.isEmpty()) {
            snapshot = Snapshot.NONE;
            return;
        }
        byte[] hash = sha256(cipher.get());
        Snapshot current = snapshot;
        if (current != null && current.cipherHash() != null && Arrays.equals(current.cipherHash(), hash)) {
            return;
        }
        try {
            String plain = new String(crypto.decrypt(cipher.get(), identity.get()), StandardCharsets.UTF_8).strip();
            snapshot = plain.isEmpty() ? new Snapshot(hash, null, UNDECRYPTABLE) : new Snapshot(hash, plain, null);
        } catch (RuntimeException e) {
            String errorId = UUID.randomUUID().toString();
            LOG.errorf(e, "Tajna webhooka (%s) se ne može dešifrirati [errorId=%s]", RepoPaths.webhookSecret(),
                    errorId);
            snapshot = new Snapshot(hash, null, UNDECRYPTABLE);
        }
    }

    public Status status() {
        Snapshot s = snapshot;
        if (!remote || (s != null && s.cipherHash() == null)) {
            return new Status(false, null, lastAccepted, lastRejected);
        }
        String error = s == null ? NOT_LOADED : s.error();
        return new Status(true, error, lastAccepted, lastRejected);
    }

    /**
     * Prije čitanja tijela (jeftino, bez tajne): {@code DISABLED} ili {@code UNAVAILABLE} kad poziv ionako ne može
     * proći, inače null. {@link #handle} iste uvjete provjerava ponovno.
     */
    public Outcome precheck() {
        if (!remote) return Outcome.DISABLED;
        Snapshot s = snapshot;
        if (s == null) return Outcome.UNAVAILABLE;
        if (s.cipherHash() == null) return Outcome.DISABLED;
        if (s.secret() == null) return Outcome.UNAVAILABLE;
        return null;
    }

    /** Provjerava poziv i, ako je ispravan, pokreće sinkronizaciju bez čekanja na nju. Ne čita git. */
    public Outcome handle(byte[] body, String hubSignature256, String giteaSignature, String gitlabToken) {
        if (!remote) {
            return Outcome.DISABLED;
        }
        Snapshot s = snapshot; // jedno čitanje po pozivu
        if (s == null) {
            return Outcome.UNAVAILABLE;
        }
        if (s.cipherHash() == null) {
            return Outcome.DISABLED;
        }
        if (s.secret() == null) {
            return Outcome.UNAVAILABLE;
        }
        if (!WebhookVerifier.verify(s.secret(), body, hubSignature256, giteaSignature, gitlabToken)) {
            lastRejected = delivery("rejected");
            return Outcome.REJECTED;
        }
        // ograničenje tek nakon provjere: pozivi bez tajne ne mogu potrošiti ispravnima mjesto
        if (!tryAcquire()) {
            lastAccepted = delivery("coalesced");
            watcher.syncSoon();
            return Outcome.RATE_LIMITED;
        }
        lastAccepted = delivery("accepted");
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
            refresh();
            return c;
        });
        return new Rotated(secret, commit);
    }

    /** Briše tajnu (webhook se isključuje); null kad tajne nije ni bilo. */
    public String disable(String author) {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (git.read(RepoPaths.webhookSecret()).isEmpty()) {
                refresh();
                return null;
            }
            String c = CommitPush.run(CommitSource.GUI, git, git.head(), Map.of(),
                    Set.of(RepoPaths.webhookSecret()), "webhook: isključen", author);
            audit.record(author, AUDIT_DISABLED, RepoPaths.webhookSecret());
            refresh();
            return c;
        });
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

    private static Delivery delivery(String result) {
        return new Delivery(Instant.now().truncatedTo(ChronoUnit.SECONDS), result);
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 nije dostupan", e);
        }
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
