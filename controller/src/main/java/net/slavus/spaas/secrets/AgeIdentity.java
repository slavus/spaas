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
import java.util.stream.Stream;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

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
 * Trenutni ključ se pamti do {@link #reload()}; ostali se čitaju s diska pri svakom {@link #all()}.
 */
@ApplicationScoped
public class AgeIdentity {

    public static final String CURRENT = "age.key";
    public static final String NEXT = "age.key.next";
    public static final String RETIRED_DIR = "retired";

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

    /** Trenutni, zatim {@code age.key.next} ako postoji, zatim umirovljeni od najnovijeg. */
    public List<String> all() {
        List<String> out = new ArrayList<>();
        out.add(current());
        Path next = keysDir.resolve(NEXT);
        if (Files.isRegularFile(next)) {
            out.add(AgeKeys.load(next));
        }
        Path retired = keysDir.resolve(RETIRED_DIR);
        if (Files.isDirectory(retired)) {
            try (Stream<Path> files = Files.list(retired)) {
                files.filter(p -> p.getFileName().toString().endsWith(".key") && Files.isRegularFile(p))
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                        .forEach(p -> out.add(AgeKeys.load(p)));
            } catch (IOException e) {
                throw new UncheckedIOException("čitanje umirovljenih age ključeva nije uspjelo", e);
            }
        }
        return out;
    }

    /** Zaboravlja učitani ključ; sljedeći poziv ga čita s diska (nakon zamjene ključa pri rotaciji). */
    public void reload() {
        loaded = null;
    }

    private Loaded load() {
        Loaded l = loaded;
        if (l == null) {
            String identity = AgeKeys.load(keysDir.resolve(CURRENT));
            l = new Loaded(identity, recipientOf(identity));
            loaded = l;
        }
        return l;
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
