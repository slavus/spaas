package net.slavus.spaas.secrets;

import com.exceptionfactory.jagged.x25519.X25519KeyFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.nio.channels.FileChannel;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.stream.Stream;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * age ključ klastera iz {@code <keys-dir>}. Jedino mjesto s kojeg CDI beanovi uzimaju ključ (umjesto
 * {@code AgeKeys.load(...)} po klasama):
 * <ul>
 * <li>{@code age.key}: trenutni ključ; njime se dešifrira HEAD, a njegov primatelj je {@code # cluster} u
 * {@code cluster/recipients.txt}</li>
 * <li>{@code age.key.next}: novi ključ dok rotacija traje (Task 14)</li>
 * <li>{@code retired/*.key}: umirovljeni ključevi, samo za čitanje povijesti gita; ime je vrijeme umirovljenja
 * ({@code yyyyMMdd-HHmmss}), pa abecedni redoslijed odgovara vremenskom</li>
 * </ul>
 * Trenutni ključ se pamti do {@link #reload()}; ostali se čitaju s diska pri svakom {@link #all()}. Neispravan ili
 * nečitljiv dodatni ključ ({@code next}, {@code retired}) se preskače uz upozorenje, a trenutni mora biti ispravan.
 *
 * <p>Zamjena ključa ({@link #promoteNext}) drži {@code age.key} prisutnim i ispravnim u svakom trenutku: stari se
 * najprije kopira u {@code retired/} (0600, fsync), a {@code age.key.next} zatim atomskim preimenovanjem zamjenjuje
 * {@code age.key}. Pad između ta dva koraka ostavlja stari ključ i u {@code age.key} i u {@code retired/}, a
 * {@code age.key.next} čeka usklađivanje pri pokretanju ({@link #recoverOnStartup}). Ključevi se nikad ne brišu:
 * odbačen {@code age.key.next} ide u {@code retired/discarded-<ts>.key}.
 */
@ApplicationScoped
public class AgeIdentity {

    public static final String CURRENT = "age.key";
    public static final String NEXT = "age.key.next";
    public static final String RETIRED_DIR = "retired";

    /** Ishod usklađivanja nedovršene rotacije. */
    public enum Recovery {
        /** nema {@code age.key.next} */
        NONE,
        /** HEAD je šifriran za novi ključ: zamjena je dovršena */
        PROMOTED,
        /** HEAD nije šifriran za novi ključ: novi ključ je obrisan */
        DISCARDED,
        /** ishod se ne može utvrditi (remote nedostupan): novi ključ ostaje do sljedećeg usklađivanja */
        PENDING
    }

    private static final Logger LOG = Logger.getLogger(AgeIdentity.class);
    private static final DateTimeFormatter RETIRED_NAME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Set<PosixFilePermission> PRIVATE = PosixFilePermissions.fromString("rw-------");

    private record Loaded(String identity, String recipient) {}

    private final Path keysDir;
    private volatile Loaded loaded;

    @Inject
    AgeIdentity(@ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(Path.of(keysDir));
    }

    public AgeIdentity(Path keysDir) {
        this.keysDir = keysDir;
    }

    public Path keysDir() {
        return keysDir;
    }

    /** Trenutni ključ klastera ({@code AGE-SECRET-KEY-1…}); greška ako ga nema (bez pamćenja greške). */
    public String current() {
        return load().identity();
    }

    /** Primatelj trenutnog ključa ({@code age1…}). */
    public String recipient() {
        return load().recipient();
    }

    /**
     * Trenutni, zatim {@code age.key.next} ako postoji, zatim umirovljeni od najnovijeg. Dodatni ključ koji se ne može
     * pročitati ili nije ispravan X25519 identitet se preskače (upozorenje u logu), da jedna pokvarena datoteka ne
     * zaustavi čitanje povijesti; trenutni mora biti ispravan.
     */
    public List<String> all() {
        List<String> out = new ArrayList<>();
        out.add(current());
        next().ifPresent(n -> {
            if (!out.contains(n)) out.add(n);
        });
        for (Path p : retiredFiles()) {
            optional(p).filter(k -> !out.contains(k)).ifPresent(out::add);
        }
        return out;
    }

    /** Ključ rotacije u tijeku ({@code age.key.next}) ako postoji i ispravan je. */
    public Optional<String> next() {
        Path next = keysDir.resolve(NEXT);
        return Files.isRegularFile(next) ? optional(next) : Optional.empty();
    }

    /** Postoji li {@code age.key.next} (ispravan ili ne). */
    public boolean hasNext() {
        return Files.exists(keysDir.resolve(NEXT));
    }

    /** Zaboravlja učitani ključ; sljedeći poziv ga čita s diska (nakon zamjene ključa pri rotaciji). */
    public void reload() {
        loaded = null;
    }

    // ---- rotacija ----

    /**
     * Korak 1 rotacije: novi ključ u {@code age.key.next} (0600, fsync datoteke i direktorija), prije nego išta bude
     * šifrirano za njega.
     *
     * @throws IllegalStateException ako {@code age.key.next} već postoji (nedovršena rotacija)
     */
    public void writeNext(String identity) {
        recipientOf(identity);
        Path next = keysDir.resolve(NEXT);
        if (Files.exists(next)) {
            throw new IllegalStateException("Nedovršena rotacija: " + NEXT + " već postoji");
        }
        AgeKeys.save(next, identity);
        fsync(next);
        fsync(keysDir);
    }

    /**
     * Korak 3 rotacije: trenutni ključ se kopira u {@code retired/<yyyyMMdd-HHmmss>.key} (ako ga tamo još nema), a
     * {@code age.key.next} atomskim preimenovanjem postaje {@code age.key}; zatim {@link #reload()}.
     */
    public void promoteNext(Instant now) {
        Path next = keysDir.resolve(NEXT);
        String nextKey = AgeKeys.load(next);
        recipientOf(nextKey);
        Path cur = keysDir.resolve(CURRENT);
        if (Files.exists(cur)) {
            String curKey = AgeKeys.load(cur);
            if (!curKey.equals(nextKey) && retiredFiles().stream().noneMatch(p -> optional(p)
                    .filter(curKey::equals).isPresent())) {
                Path dir = retiredDir();
                String base = RETIRED_NAME.format(now);
                Path target = dir.resolve(base + ".key");
                for (int i = 2; Files.exists(target); i++) {
                    target = dir.resolve(base + "-" + i + ".key");
                }
                AgeKeys.save(target, curKey);
                fsync(target);
                fsync(dir);
            }
        }
        try {
            Files.move(next, cur, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("zamjena age ključa nije uspjela", e);
        }
        fsync(keysDir);
        reload();
    }

    /** Stanje {@code age.key.next}. */
    public enum NextState {
        /** nema ga */
        NONE,
        /** ispravan X25519 identitet */
        VALID,
        /** prazna datoteka: pad usred upisa, za njega ništa nije šifrirano */
        EMPTY,
        /** nečitljiv ili neispravan: ne zna se je li ičemu bio primatelj */
        INVALID
    }

    public NextState nextState() {
        Path next = keysDir.resolve(NEXT);
        if (!Files.exists(next)) return NextState.NONE;
        try {
            if (Files.isRegularFile(next) && Files.size(next) == 0) return NextState.EMPTY;
        } catch (IOException e) {
            return NextState.INVALID;
        }
        return next().isPresent() ? NextState.VALID : NextState.INVALID;
    }

    /**
     * Odbacuje {@code age.key.next} premještanjem u {@code retired/discarded-<yyyyMMdd-HHmmss>.key} (nikad ga ne briše:
     * ako je ipak negdje primatelj, povijest ostaje čitljiva kroz {@link #all()}).
     */
    public void archiveNext(Instant now) {
        Path next = keysDir.resolve(NEXT);
        if (!Files.exists(next)) return;
        Path dir = retiredDir();
        String base = "discarded-" + RETIRED_NAME.format(now);
        Path target = dir.resolve(base + ".key");
        for (int i = 2; Files.exists(target); i++) {
            target = dir.resolve(base + "-" + i + ".key");
        }
        try {
            Files.move(next, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("odbacivanje " + NEXT + " nije uspjelo", e);
        }
        fsync(dir);
        fsync(keysDir);
    }

    /**
     * Vraća odbačeni ključ čiji je primatelj {@code recipient} iz {@code retired/} u {@code age.key.next} (atomsko
     * preimenovanje); false ako ga nema ili {@code age.key.next} već postoji.
     */
    public boolean restoreArchivedAsNext(String recipient) {
        Path next = keysDir.resolve(NEXT);
        if (Files.exists(next)) return false;
        for (Path p : retiredFiles()) {
            Optional<String> key = optional(p);
            if (key.isPresent() && recipientOf(key.get()).equals(recipient)) {
                try {
                    Files.move(p, next, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    throw new UncheckedIOException("vraćanje " + NEXT + " iz " + RETIRED_DIR + " nije uspjelo", e);
                }
                fsync(keysDir);
                return true;
            }
        }
        return false;
    }

    /**
     * Usklađivanje nedovršene rotacije: {@code confirmedCluster} je primatelj {@code # cluster} u commitu koji je
     * potvrđeno na remoteu (referenca praćenja nakon dohvata ili pusha). Ako je to primatelj {@code age.key.next},
     * zamjena se dovršava. Inače se {@code age.key.next} odbacuje u {@code retired/} ({@link #archiveNext}), ali samo kad
     * je {@code remoteChecked} (dohvat je uspio, pa se zna da commita rotacije nema). Prazan {@code age.key.next} se
     * odbacuje uvijek; nečitljiv ili neispravan ostaje ({@link Recovery#PENDING}) za ručnu provjeru.
     */
    public Recovery recoverOnStartup(String confirmedCluster, boolean remoteChecked, Instant now) {
        switch (nextState()) {
            case NONE:
                return Recovery.NONE;
            case EMPTY:
                archiveNext(now);
                return Recovery.DISCARDED;
            case INVALID:
                LOG.errorf("%s nije čitljiv ili nije ispravan age ključ; ostaje za ručnu provjeru", NEXT);
                return Recovery.PENDING;
            default:
                break;
        }
        String nextRecipient = recipientOf(next().orElseThrow());
        if (nextRecipient.equals(confirmedCluster)) {
            promoteNext(now);
            return Recovery.PROMOTED;
        }
        if (!remoteChecked) return Recovery.PENDING;
        archiveNext(now);
        return Recovery.DISCARDED;
    }

    // ---- učitavanje ----

    private Loaded load() {
        Loaded l = loaded;
        if (l == null) {
            Path file = keysDir.resolve(CURRENT);
            warnIfLoose(file);
            String identity = AgeKeys.load(file);
            l = new Loaded(identity, recipientOf(identity));
            loaded = l;
        }
        return l;
    }

    /** Ispravan ključ iz datoteke ili prazno (upozorenje u logu, bez sadržaja). */
    private static Optional<String> optional(Path p) {
        try {
            warnIfLoose(p);
            String key = AgeKeys.load(p);
            recipientOf(key);
            return Optional.of(key);
        } catch (RuntimeException e) {
            LOG.warnf("age ključ %s se preskače: nije čitljiv ili nije ispravan X25519 identitet", p);
            return Optional.empty();
        }
    }

    private List<Path> retiredFiles() {
        Path retired = keysDir.resolve(RETIRED_DIR);
        if (!Files.isDirectory(retired)) return List.of();
        try (Stream<Path> files = Files.list(retired)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".key") && Files.isRegularFile(p))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
        } catch (IOException e) {
            LOG.warnf("Umirovljeni age ključevi u %s nisu pročitani: %s", retired, e.getMessage());
            return List.of();
        }
    }

    private Path retiredDir() {
        Path dir = keysDir.resolve(RETIRED_DIR);
        try {
            if (!Files.isDirectory(dir)) {
                Files.createDirectories(dir,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                // umask može oduzeti prava pri stvaranju; postavlja se izričito
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
                fsync(keysDir);
            }
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException("direktorij " + RETIRED_DIR + " nije stvoren", e);
        }
    }

    /** Datoteka ključa s pravima širim od 0600 (upozorenje se logira, ključ se i dalje koristi). */
    static boolean looseMode(Path file) {
        try {
            return !Files.getPosixFilePermissions(file).equals(PRIVATE);
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static void warnIfLoose(Path file) {
        if (Files.exists(file) && looseMode(file)) {
            LOG.warnf("age ključ %s ima prava šira od 0600; postavi chmod 600", file);
        }
    }

    /** fsync datoteke ili direktorija (direktorij: na Linuxu radi; inače se tiho preskače). */
    private static void fsync(Path p) {
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            LOG.debugf("fsync %s nije moguć: %s", p, e.getMessage());
        }
    }

    /** Primatelj (javni ključ) age identiteta. */
    public static String recipientOf(String identity) {
        try {
            var key = new X25519KeyFactory().translateKey(
                    new SecretKeySpec(identity.getBytes(StandardCharsets.US_ASCII), "X25519"));
            return new String(key.getEncoded(), StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
        } catch (GeneralSecurityException | RuntimeException e) {
            // poruka ne nosi ključ
            throw new IllegalStateException("age ključ nije ispravan X25519 identitet");
        }
    }
}
