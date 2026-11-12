package net.slavus.spaas.secrets;

import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaWriterFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import org.jboss.logging.Logger;

/**
 * Ponovno šifriranje svih {@code *.age} datoteka u repou za novi skup primatelja, u jednom commitu (spec §14):
 * dodavanje i uklanjanje recovery ključa i rotacija ključa klastera ({@link ClusterKeyRotation}).
 *
 * <p>Sve ide pod jednim {@link RepoLock#run}: dohvat, dešifriranje svake datoteke s HEAD-a bilo kojim poznatim ključem
 * ({@link AgeIdentity#all()}), šifriranje za nove primatelje, provjera (novi šifrat dešifrira ključ klastera iz novog
 * popisa, broj stanza je broj primatelja, {@code cluster/recipients.txt} se čita natrag isto) i commit s pushom. Ako
 * se ijedna datoteka ne može dešifrirati ili provjera ne prođe, ništa se ne commita. Ako push ne uspije,
 * {@link CommitPush} vraća lokalnu granu. Privatni recovery ključevi nikad ne dolaze do kontrolera: on dobiva samo
 * javne ({@code age1…}).
 */
@ApplicationScoped
public class ReencryptService {

    public static final String UNDECRYPTABLE = "REENCRYPT_UNDECRYPTABLE";
    public static final String PLUGIN_UNSUPPORTED = "PLUGIN_RECIPIENT_UNSUPPORTED";
    public static final String RECIPIENT_INVALID = "RECIPIENT_INVALID";
    public static final String RECIPIENT_DUPLICATE = "RECIPIENT_DUPLICATE";
    public static final String LABEL_INVALID = "RECIPIENT_LABEL_INVALID";
    public static final String CLUSTER_NOT_REMOVABLE = "CLUSTER_RECIPIENT_NOT_REMOVABLE";
    public static final String CLUSTER_KEY_MISMATCH = "CLUSTER_KEY_MISMATCH";
    public static final String AUDIT_ADDED = "recovery ključ dodan";
    public static final String AUDIT_REMOVED = "recovery ključ uklonjen";
    static final int MAX_LABEL = 64;

    /** {@code age1} + 58 znakova bech32 (32 bajta ključa i kontrolni zbroj): 62 znaka. */
    private static final Pattern X25519 = Pattern.compile("^age1[qpzry9x8gf2tvdw0s3jn54khce6mua7l]{58}$");
    /** {@code age1<ime plugina>1<podaci>}, npr. {@code age1yubikey1…}. */
    private static final Pattern PLUGIN = Pattern.compile("^age1[a-z0-9]+1[qpzry9x8gf2tvdw0s3jn54khce6mua7l]+$");
    private static final Logger LOG = Logger.getLogger(ReencryptService.class);

    /**
     * Ishod ponovnog šifriranja: commit i {@code *.age} datoteke koje nisu poznata vrsta tajne, a ne mogu se
     * dešifrirati ili nisu age (npr. tuđa šifrirana datoteka u izvoru preuzetog projekta): ostaju kakve jesu.
     */
    public record Result(String commit, List<String> skipped) {}

    private final GitStore git;
    private final AgeCrypto crypto;
    private final AgeIdentity identity;
    private final Audit audit;

    @Inject
    public ReencryptService(GitStore git, AgeIdentity identity, Audit audit) {
        this(git, new JaggedAgeCrypto(), identity, audit);
    }

    public ReencryptService(GitStore git, AgeCrypto crypto, AgeIdentity identity, Audit audit) {
        this.git = git;
        this.crypto = crypto;
        this.identity = identity;
        this.audit = audit;
    }

    // ---- recovery ključevi ----

    /**
     * Dodaje recovery ključ i ponovno šifrira sve; vraća commit.
     *
     * @throws ValidationException RECIPIENT_LABEL_INVALID, RECIPIENT_INVALID, PLUGIN_RECIPIENT_UNSUPPORTED,
     *         RECIPIENT_DUPLICATE, REENCRYPT_UNDECRYPTABLE, CLUSTER_KEY_MISMATCH
     * @throws net.slavus.spaas.change.ConflictException push odbijen (ništa nije promijenjeno)
     */
    public Result addRecovery(String label, String recipient, String user) {
        String l = validLabel(label);
        String r = validRecipient(recipient);
        return RepoLock.run(() -> {
            List<Entry> current = syncedEntries();
            if (current.stream().anyMatch(e -> e.recipient().equals(r))) {
                throw invalid(RECIPIENT_DUPLICATE, "Taj primatelj je već na popisu");
            }
            List<Entry> next = new ArrayList<>(current);
            next.add(new Entry(l, r, Kind.RECOVERY));
            Result result = reencryptAll(next, "tajne: dodan recovery ključ " + l, user, CommitSource.GUI);
            safeAudit(user, AUDIT_ADDED, l + " " + r);
            return result;
        });
    }

    /**
     * Uklanja recovery ključ i ponovno šifrira sve; vraća commit. Stare verzije u povijesti gita ostaju čitljive tim
     * ključem.
     *
     * @throws ValidationException CLUSTER_RECIPIENT_NOT_REMOVABLE, REENCRYPT_UNDECRYPTABLE, CLUSTER_KEY_MISMATCH
     * @throws NotFoundException primatelja nema na popisu
     */
    public Result removeRecovery(String recipient, String user) {
        String r = recipient == null ? "" : recipient.strip().toLowerCase(Locale.ROOT);
        return RepoLock.run(() -> {
            List<Entry> current = syncedEntries();
            Entry found = current.stream().filter(e -> e.recipient().equals(r)).findFirst()
                    .orElseThrow(NotFoundException::new);
            if (found.kind() == Kind.CLUSTER) {
                throw invalid(CLUSTER_NOT_REMOVABLE, "Ključ klastera se ne može ukloniti; rotiraj ga");
            }
            List<Entry> next = current.stream().filter(e -> e != found).toList();
            Result result = reencryptAll(next, "tajne: uklonjen recovery ključ " + found.label(), user,
                    CommitSource.GUI);
            safeAudit(user, AUDIT_REMOVED, found.label() + " " + found.recipient());
            return result;
        });
    }

    /**
     * Dohvat s remotea, pa primatelji s HEAD-a (isti RepoLock kao ponovno šifriranje, pa se novi popis gradi iz onoga
     * što će se i šifrirati); primatelj klastera mora biti trenutni ključ kontrolera. Zovi pod RepoLockom.
     */
    List<Entry> syncedEntries() {
        sync();
        List<Entry> current = RecipientsFile.read(git);
        if (current.isEmpty()) {
            throw new IllegalStateException("U repou nedostaje " + Recipients.PATH);
        }
        if (!RecipientsFile.cluster(current).equals(identity.recipient())) {
            throw invalid(CLUSTER_KEY_MISMATCH, "Primatelj # cluster u " + Recipients.PATH + " nije ključ ovog"
                    + " kontrolera (nedovršena rotacija ili ručna izmjena); ponovno šifriranje se ne pokreće");
        }
        return current;
    }

    // ---- ponovno šifriranje ----

    /**
     * Ponovno šifrira sve {@code *.age} za {@code next} (primatelj klastera mora biti trenutni ključ) i upisuje
     * {@code cluster/recipients.txt}; vraća commit.
     */
    public Result reencryptAll(List<Entry> next, String message, String author, CommitSource src) {
        return reencryptAll(next, identity.current(), message, author, src);
    }

    /**
     * Kao {@link #reencryptAll(List, String, String, CommitSource)}, s ključem klastera {@code clusterIdentity} (pri
     * rotaciji novi ključ iz {@code age.key.next}): njegov primatelj mora biti {@code # cluster} u {@code next}, a
     * svaki novi šifrat se njime provjerava prije commita.
     *
     * @throws ValidationException REENCRYPT_UNDECRYPTABLE s popisom putanja; ništa nije commitano
     * @throws IllegalArgumentException {@code next} nema točno jedan primatelj klastera ili on nije
     *         {@code clusterIdentity}
     */
    public Result reencryptAll(List<Entry> next, String clusterIdentity, String message, String author,
            CommitSource src) {
        long clusters = next.stream().filter(e -> e.kind() == Kind.CLUSTER).count();
        if (clusters != 1) {
            throw new IllegalArgumentException("Popis primatelja mora imati točno jedan ključ klastera");
        }
        String clusterRecipient = RecipientsFile.cluster(next);
        if (!AgeIdentity.recipientOf(clusterIdentity).equals(clusterRecipient)) {
            throw new IllegalArgumentException("Primatelj klastera ne odgovara ključu klastera");
        }
        List<String> recipients = next.stream().map(Entry::recipient).toList();
        if (new HashSet<>(recipients).size() != recipients.size()) {
            throw new IllegalArgumentException("Primatelji se ponavljaju");
        }
        recipients.forEach(ReencryptService::checkX25519);
        byte[] recipientsFile = RecipientsFile.write(next);
        List<Entry> readBack = RecipientsFile.parse(recipientsFile);
        if (!readBack.stream().map(e -> e.kind() + " " + e.recipient()).toList()
                .equals(next.stream().map(e -> e.kind() + " " + e.recipient()).toList())) {
            throw new IllegalStateException(Recipients.PATH + " se ne čita natrag isto");
        }
        return RepoLock.run(() -> {
            sync();
            String oldHead = git.head();
            List<String> keys = new ArrayList<>(identity.all());
            if (!keys.contains(clusterIdentity)) keys.add(clusterIdentity);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            List<String> failed = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (String path : git.listTree()) {
                if (!path.endsWith(".age")) continue;
                Optional<byte[]> cipher = git.read(path);
                if (cipher.isEmpty()) continue;
                boolean known = SecretsInventory.knownSecret(path);
                if (!SecretsInventory.isAge(cipher.get())) {
                    // ime završava na .age, a nije age datoteka (npr. izvor preuzetog projekta): nema što šifrirati
                    skipped.add(path);
                    continue;
                }
                byte[] plain;
                try {
                    plain = crypto.decryptAny(cipher.get(), keys);
                } catch (RuntimeException e) {
                    // poznata vrsta tajne mora biti čitljiva; nepoznata (tuđa) datoteka ostaje kakva jest
                    if (known) failed.add(path); else skipped.add(path);
                    continue;
                }
                byte[] fresh;
                try {
                    fresh = crypto.encrypt(plain, recipients);
                    verify(path, fresh, plain, clusterIdentity, recipients.size());
                } finally {
                    Arrays.fill(plain, (byte) 0);
                }
                writes.put(path, fresh);
            }
            if (!failed.isEmpty()) {
                throw new ValidationException(failed.stream().map(p -> new Violation(UNDECRYPTABLE, null,
                        "Datoteka " + p + " se ne može dešifrirati ni jednim ključem kontrolera; ništa nije"
                                + " ponovno šifrirano")).toList());
            }
            writes.put(Recipients.PATH, recipientsFile);
            writes.put(RecipientsFile.MARKER,
                    (RecipientsFile.fingerprint(recipients) + "\n").getBytes(StandardCharsets.UTF_8));
            String commit = CommitPush.run(src, git, oldHead, writes, Set.of(), message, author);
            LOG.infof("Ponovno šifrirano %d datoteka za %d primatelja (commit %s); preskočeno %d", writes.size() - 2,
                    recipients.size(), commit, skipped.size());
            if (!skipped.isEmpty()) {
                LOG.warnf("Nisu ponovno šifrirane (nepoznata vrsta, nisu age ili ih kontroler ne čita): %s", skipped);
            }
            return new Result(commit, List.copyOf(skipped));
        });
    }

    /** Novi šifrat mora dešifrirati ključ klastera u isti sadržaj i imati stanzu za svakog primatelja. */
    private void verify(String path, byte[] fresh, byte[] plain, String clusterIdentity, int expected) {
        boolean ok;
        byte[] back = null;
        try {
            back = crypto.decrypt(fresh, clusterIdentity);
            ok = Arrays.equals(back, plain) && SecretsInventory.x25519Stanzas(fresh) == expected;
        } catch (RuntimeException e) {
            ok = false;
        } finally {
            if (back != null) Arrays.fill(back, (byte) 0);
        }
        if (!ok) {
            throw new IllegalStateException("Provjera ponovno šifrirane datoteke " + path + " nije uspjela; ništa nije"
                    + " commitano");
        }
    }

    /** Audit nakon commita: greška zapisa se logira, a commit (već pushan) ostaje uspjeh. */
    private void safeAudit(String user, String action, String object) {
        try {
            audit.record(user, action, object);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Audit „%s“ nije zapisan (%s)", action, object);
        }
    }

    /** Dohvat s remotea; lokalni commitovi koje remote nema odbacuju se kao pri spremanju servisa. */
    private void sync() {
        SyncResult sync = git.fetchAndFastForward();
        if (sync.diverged()) {
            SyncResult reset = git.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
            audit.record(Audit.SYSTEM_USER, ChangeService.AUDIT_DISCARDED, reset.oldHead());
        }
    }

    // ---- provjere ulaza ----

    static String validLabel(String label) {
        String l = label == null ? "" : label.strip();
        if (l.isEmpty() || l.length() > MAX_LABEL || l.chars().anyMatch(Character::isISOControl)) {
            throw invalid(LABEL_INVALID, "Oznaka recovery ključa je obavezna, do " + MAX_LABEL
                    + " znakova, bez prijelaza retka");
        }
        return l;
    }

    /**
     * Samo X25519 primatelj ({@code age1…}, 62 znaka, ispravan bech32); vraća ga malim slovima. Plugin primatelji
     * ({@code age1yubikey1…}) traže age-plugin u imageu kontrolera.
     */
    static String validRecipient(String recipient) {
        String r = recipient == null ? "" : recipient.strip();
        // bech32 je ili sav malim ili sav velikim slovima
        if (!r.equals(r.toLowerCase(Locale.ROOT)) && !r.equals(r.toUpperCase(Locale.ROOT))) {
            throw invalid(RECIPIENT_INVALID, "Primatelj nije ispravan age X25519 javni ključ (age1…)");
        }
        r = r.toLowerCase(Locale.ROOT);
        if (!X25519.matcher(r).matches() && PLUGIN.matcher(r).matches()) {
            throw invalid(PLUGIN_UNSUPPORTED, "Plugin primatelji (npr. age1yubikey1…) zasad nisu podržani: za njih"
                    + " je potreban odgovarajući age-plugin u imageu kontrolera (dolazi u kasnijem planu). Dodaj X25519"
                    + " ključ (age-keygen).");
        }
        if (!X25519.matcher(r).matches()) {
            throw invalid(RECIPIENT_INVALID, "Primatelj nije ispravan age X25519 javni ključ (age1…, 62 znaka)");
        }
        try {
            checkX25519(r);
        } catch (IllegalArgumentException e) {
            throw invalid(RECIPIENT_INVALID, "Primatelj nije ispravan age X25519 javni ključ (kontrolni zbroj)");
        }
        return r;
    }

    private static void checkX25519(String recipient) {
        try {
            X25519RecipientStanzaWriterFactory.newRecipientStanzaWriter(recipient);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("Neispravan age primatelj");
        }
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
