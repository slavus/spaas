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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.rbac.Rbac;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Lokalni račun {@code breakglass}: uvijek Admin klastera ({@link Rbac#breakglass()}), neovisno o {@code rbac.yml} i
 * LDAP-u. Pri pokretanju se stvara ako ne postoji, s lozinkom iz {@code SPAAS_BREAKGLASS_PASSWORD} ili generiranom
 * lozinkom u {@code <keys-dir>/}{@value #INITIAL_FILE} (0600), koja se briše čim se lozinka promijeni.
 */
@ApplicationScoped
public class Breakglass {

    private static final Logger LOG = Logger.getLogger(Breakglass.class);

    public static final String USER = Rbac.BREAKGLASS;
    public static final String INITIAL_FILE = "breakglass-initial.txt";
    static final String USED_FLAG = "breakglass-used";
    static final int PASSWORD_LENGTH = 24;
    /** Bez znakova koji se lako zamijene (0/O, 1/l/I). */
    private static final char[] ALPHABET =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789".toCharArray();

    @Inject
    UserStore users;

    @Inject
    DataSource ds;

    @Inject
    Audit audit;

    @ConfigProperty(name = "spaas.keys-dir")
    String keysDir;

    @ConfigProperty(name = "spaas.breakglass-password")
    Optional<String> envPassword;

    void onStart(@Observes StartupEvent ev) {
        bootstrap();
    }

    /** Stvara {@code breakglass} ako ne postoji. */
    public void bootstrap() {
        if (users.exists(USER)) {
            return;
        }
        String env = envPassword.filter(p -> !p.isEmpty()).orElse(null);
        if (env != null) {
            users.create(USER, env.toCharArray());
            LOG.info("Stvoren račun breakglass s lozinkom iz SPAAS_BREAKGLASS_PASSWORD.");
            return;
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

    /** Pažnja klastera: početna lozinka još postoji, odnosno breakglass je korišten (dok admin ne pregleda). */
    public List<Attention> attention() {
        List<Attention> out = new ArrayList<>();
        if (Files.exists(initialFile())) {
            out.add(new Attention("breakglass-initial", "warn", "Račun breakglass još ima početnu lozinku iz "
                    + INITIAL_FILE + ". Prijavi se njime i promijeni lozinku."));
        }
        flag(USED_FLAG).ifPresent(ts -> out.add(new Attention(USED_FLAG, "warn",
                "Računom breakglass prijavljeno je " + ts + ". Provjeri audit log i označi kao pregledano.")));
        return out;
    }

    /** Prijava breakglassom: pažnja do pregleda. */
    void used(Instant at) {
        setFlag(USED_FLAG, at.truncatedTo(ChronoUnit.SECONDS).toString());
    }

    /** Admin je pregledao upotrebu breakglassa. */
    public void markReviewed(String by) {
        if (flag(USED_FLAG).isEmpty()) {
            return;
        }
        exec("DELETE FROM auth_flag WHERE name = ?", USED_FLAG);
        audit.record(by, "breakglass pregledan", USER);
    }

    /** Lozinka breakglassa je promijenjena: početna datoteka više ne vrijedi. */
    void passwordChanged() {
        deleteInitialFile(initialFile());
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
        Audit a = new Audit();
        a.ds = ds;
        a.record(null, "breakglass resetiran", USER);
        return password;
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

    private Optional<String> flag(String name) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT value FROM auth_flag WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje zastavice prijave nije uspjelo", e);
        }
    }

    private void setFlag(String name, String value) {
        exec("INSERT INTO auth_flag(name, value) VALUES (?, ?) ON CONFLICT(name) DO UPDATE SET value = excluded.value",
                name, value);
    }

    private void exec(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Upis zastavice prijave nije uspio", e);
        }
    }
}
