package net.slavus.spaas.auth;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.rbac.Rbac;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Lokalni račun {@code breakglass}: uvijek Admin klastera ({@link Rbac#breakglass()}), neovisno o {@code rbac.yml} i
 * LDAP-u. Pri pokretanju se stvara ako ne postoji, s lozinkom iz {@code SPAAS_BREAKGLASS_PASSWORD} (najmanje
 * {@value LoginService#MIN_PASSWORD} znakova) ili generiranom lozinkom u {@code <keys-dir>/}{@value #INITIAL_FILE}
 * (0600), koja se briše čim se lozinka promijeni.
 */
@ApplicationScoped
public class Breakglass {

    private static final Logger LOG = Logger.getLogger(Breakglass.class);

    public static final String USER = Rbac.BREAKGLASS;
    public static final String INITIAL_FILE = "breakglass-initial.txt";
    static final String USED_FLAG = "breakglass-used";
    /** Lozinka je iz okoline i još nije promijenjena. */
    static final String ENV_FLAG = "breakglass-env-password";
    /** Niz neuspjelih prijava breakglassom (s bilo koje adrese), do pregleda. */
    static final String ATTACKED_FLAG = "breakglass-attacked";
    static final int PASSWORD_LENGTH = 24;
    /** Bez znakova koji se lako zamijene (0/O, 1/l/I). */
    private static final char[] ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789".toCharArray();

    @Inject
    UserStore users;

    @Inject
    AuthFlags flags;

    @Inject
    Audit audit;

    @ConfigProperty(name = "spaas.keys-dir")
    String keysDir;

    @ConfigProperty(name = "spaas.breakglass-password")
    Optional<String> envPassword;

    void onStart(@Observes StartupEvent ev) {
        bootstrap();
    }

    /** Je li ime (bez obzira na velika i mala slova) ime računa breakglass. */
    public static boolean isName(String username) {
        return username != null && USER.equals(username.toLowerCase(Locale.ROOT));
    }

    /** Stvara {@code breakglass} ako ne postoji. */
    public void bootstrap() {
        if (users.exists(USER)) {
            return;
        }
        String env = envPassword.filter(p -> !p.isEmpty()).orElse(null);
        if (env != null && env.length() >= LoginService.MIN_PASSWORD && env.length() <= LoginService.MAX_PASSWORD) {
            users.create(USER, env.toCharArray());
            flags.set(ENV_FLAG, now());
            LOG.info("Stvoren račun breakglass s lozinkom iz SPAAS_BREAKGLASS_PASSWORD.");
            return;
        }
        if (env != null) {
            LOG.errorf("SPAAS_BREAKGLASS_PASSWORD mora imati od %d do %d znakova i ne koristi se; lozinka se generira.",
                    LoginService.MIN_PASSWORD, LoginService.MAX_PASSWORD);
        }
        String password = generatePassword();
        writeInitialFile(initialFile(), password);
        users.create(USER, password.toCharArray());
        LOG.warnf("Stvoren račun breakglass; početna lozinka je u %s. Promijeni je nakon prve prijave.",
                initialFile());
    }

    Path initialFile() {
        return Path.of(keysDir, INITIAL_FILE);
    }

    /**
     * Pažnja klastera: početna lozinka još postoji ili je lozinka iz okoline nepromijenjena, breakglass je korišten
     * ili napadnut (dok admin ne pregleda).
     */
    public List<Attention> attention() {
        List<Attention> out = new ArrayList<>();
        if (Files.exists(initialFile())) {
            out.add(new Attention("breakglass-initial", "warn", "Račun breakglass još ima početnu lozinku iz "
                    + INITIAL_FILE + ". Prijavi se njime i promijeni lozinku."));
        }
        if (flags.get(ENV_FLAG).isPresent()) {
            out.add(new Attention(ENV_FLAG, "warn", "Lozinka računa breakglass je iz SPAAS_BREAKGLASS_PASSWORD i još"
                    + " nije promijenjena. Prijavi se njime, promijeni lozinku i ukloni varijablu iz .env."));
        }
        flags.get(USED_FLAG).ifPresent(ts -> out.add(new Attention(USED_FLAG, "warn",
                "Računom breakglass prijavljeno je " + ts + ". Provjeri audit log i označi kao pregledano.")));
        flags.get(ATTACKED_FLAG).ifPresent(ts -> out.add(new Attention(ATTACKED_FLAG, "warn",
                "Niz neuspjelih prijava računom breakglass (zadnji " + ts + "). Provjeri audit log i označi kao"
                        + " pregledano.")));
        return out;
    }

    /** Prijava breakglassom: pažnja do pregleda. */
    void used(Instant at) {
        flags.set(USED_FLAG, at.truncatedTo(ChronoUnit.SECONDS).toString());
    }

    /** Previše neuspjelih prijava breakglassom: pažnja do pregleda. */
    void attacked(Instant at) {
        flags.set(ATTACKED_FLAG, at.truncatedTo(ChronoUnit.SECONDS).toString());
    }

    /** Admin je pregledao upotrebu (i neuspjele pokušaje) breakglassa. */
    public void markReviewed(String by) {
        if (flags.get(USED_FLAG).isEmpty() && flags.get(ATTACKED_FLAG).isEmpty()) {
            return;
        }
        flags.clear(USED_FLAG);
        flags.clear(ATTACKED_FLAG);
        audit.record(by, "breakglass pregledan", USER);
    }

    /** Lozinka breakglassa je promijenjena: početna datoteka i lozinka iz okoline više ne vrijede. */
    void passwordChanged() {
        deleteInitialFile(initialFile());
        flags.clear(ENV_FLAG);
    }

    public static String generatePassword() {
        SecureRandom rnd = new SecureRandom();
        char[] out = new char[PASSWORD_LENGTH];
        for (int i = 0; i < out.length; i++) {
            out[i] = ALPHABET[rnd.nextInt(ALPHABET.length)];
        }
        return new String(out);
    }

    /**
     * {@code spaas breakglass-reset} nad bazom (bez Quarkusa): nova lozinka (vraća se pozivatelju, ne zapisuje se),
     * brisanje TOTP-a i sesija breakglassa, brisanje početne datoteke i audit {@code breakglass resetiran}.
     */
    public static String reset(DataSource ds, Path keysDir) {
        UserStore store = new UserStore();
        store.ds = ds;
        store.adminPassword = Optional.empty();
        String password = generatePassword();
        if (store.exists(USER)) {
            store.setPassword(USER, password.toCharArray());
            store.clearTotp(USER);
            store.setDisabled(USER, false);
        } else {
            store.create(USER, password.toCharArray());
        }
        SessionStore sessions = new SessionStore();
        sessions.ds = ds;
        sessions.deleteAll(USER);
        deleteInitialFile(keysDir.resolve(INITIAL_FILE));
        new AuthFlags(ds).clear(ENV_FLAG);
        Audit a = new Audit();
        a.ds = ds;
        a.record(null, "breakglass resetiran", USER);
        return password;
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static void writeInitialFile(Path file, String password) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.deleteIfExists(file);
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, password + "\n", StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Početna lozinka breakglassa ne može se zapisati u " + file, e);
        }
    }

    private static void deleteInitialFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.warnf("%s se ne može obrisati: %s", file, e.getMessage());
        }
    }
}
