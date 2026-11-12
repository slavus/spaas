package net.slavus.spaas.auth;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.rbac.Rbac;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** Lokalni računi u bazi kontrolera (lozinka argon2id, TOTP tajna šifrirana s {@link TotpKey}). */
@ApplicationScoped
public class UserStore {

    private static final Logger LOG = Logger.getLogger(UserStore.class);

    /** Lokalni račun; {@code totpSecret} je zapečaćen ({@link TotpKey#seal}). */
    public record LocalUser(String username, String passwordHash, String displayName, byte[] totpSecret,
            boolean totpEnabled, long totpLastStep, boolean disabled, String lastLogin) {}

    /** Lokalni račun za popis (bez hasha lozinke i TOTP tajne). */
    public record Summary(String username, String displayName, boolean totpEnabled, boolean disabled,
            String lastLogin, boolean hasSshKey) {}

    /**
     * Imena pod kojima kontroler sam radi (autor commitova i pokretač sustavskih poslova, korisnik audita bez
     * prijave): lokalni račun takvog imena bi vidio tuđe poslove ({@code Access.canSeeJob}) i zbunjivao audit.
     */
    static final Set<String> RESERVED = Set.of("spaas", Audit.SYSTEM_USER);

    @Inject
    DataSource ds;

    @ConfigProperty(name = "spaas.admin-password")
    Optional<String> adminPassword;

    public UserStore() {}

    /** Izvan Quarkusa (testovi). */
    public UserStore(DataSource ds) {
        this.ds = ds;
        this.adminPassword = Optional.empty();
    }

    /**
     * Ime koje novi lokalni račun ne smije imati, bez obzira na velika i mala slova: breakglass (ugrađen) i imena pod
     * kojima radi sam kontroler ({@value Audit#SYSTEM_USER}, {@code spaas}).
     */
    public static boolean isReserved(String username) {
        return username != null && (Breakglass.isName(username)
                || RESERVED.contains(username.toLowerCase(Locale.ROOT)));
    }

    /** Pri prvom pokretanju (nema korisnika osim breakglassa) stvara korisnika admin iz SPAAS_ADMIN_PASSWORD. */
    void bootstrapAdmin(@Observes StartupEvent ev) {
        if (countExceptBreakglass() > 0) {
            return;
        }
        if (adminPassword.isEmpty() || adminPassword.get().isEmpty()) {
            LOG.warn("Nema korisnika i SPAAS_ADMIN_PASSWORD nije postavljen: prijava je moguća samo računom"
                    + " breakglass.");
            return;
        }
        create("admin", adminPassword.get().toCharArray());
        LOG.info("Stvoren početni korisnik admin.");
    }

    public void create(String username, char[] password) {
        create(username, null, password);
    }

    public void create(String username, String displayName, char[] password) {
        String now = now();
        update("INSERT INTO users(username, password_hash, display_name, created_at, password_changed_at)"
                + " VALUES (?,?,?,?,?)", "Stvaranje korisnika nije uspjelo", username, PasswordHasher.hash(password),
                displayName, now, now);
    }

    /** Postojeće ime koje se od {@code username} razlikuje najviše u velikim i malim slovima. */
    public Optional<String> findNameIgnoreCase(String username) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT username FROM users WHERE lower(username) = lower(?) LIMIT 1")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo", e);
        }
    }

    /** Imena svih lokalnih računa (i breakglassa), abecedno. */
    public List<String> usernames() {
        return list().stream().map(Summary::username).toList();
    }

    /** Svi lokalni računi (i breakglass), abecedno. */
    public List<Summary> list() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT username, display_name, totp_enabled, disabled,"
                        + " last_login, ssh_key IS NOT NULL AND ssh_key <> '' FROM users ORDER BY username");
                ResultSet rs = ps.executeQuery()) {
            List<Summary> out = new ArrayList<>();
            while (rs.next()) {
                out.add(new Summary(rs.getString(1), rs.getString(2), rs.getInt(3) != 0, rs.getInt(4) != 0,
                        rs.getString(5), rs.getInt(6) != 0));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo", e);
        }
    }

    public void setDisplayName(String username, String displayName) {
        update("UPDATE users SET display_name = ? WHERE username = ?", "Izmjena korisnika nije uspjela",
                displayName, username);
    }

    public Optional<String> passwordHash(String username) {
        return find(username).map(LocalUser::passwordHash);
    }

    public boolean exists(String username) {
        return find(username).isPresent();
    }

    public Optional<LocalUser> find(String username) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT username, password_hash, display_name, totp_secret,"
                        + " totp_enabled, totp_last_step, disabled, last_login FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new LocalUser(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBytes(4),
                        rs.getInt(5) != 0, rs.getLong(6), rs.getInt(7) != 0, rs.getString(8)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo", e);
        }
    }

    /** Nova lozinka (hash se računa ovdje). Sesije opoziva pozivatelj prema slučaju. */
    public void setPassword(String username, char[] password) {
        update("UPDATE users SET password_hash = ?, password_changed_at = ? WHERE username = ?",
                "Promjena lozinke nije uspjela", PasswordHasher.hash(password), now(), username);
    }

    /**
     * Upisan TOTP: zapečaćena tajna i korak kojim je upis potvrđen (taj kod se više ne prihvaća). False kad je TOTP
     * u međuvremenu već upisan (istodobni upis): postojeća tajna se ne prepisuje.
     */
    public boolean enableTotp(String username, byte[] sealedSecret, long acceptedStep) {
        return update("UPDATE users SET totp_secret = ?, totp_enabled = 1, totp_last_step = ? WHERE username = ?"
                + " AND totp_enabled = 0", "Upis TOTP-a nije uspio", sealedSecret, acceptedStep, username) == 1;
    }

    /**
     * Atomski pomiče zadnji prihvaćeni TOTP korak; false ako je taj (ili kasniji) korak već iskorišten, npr. u
     * istodobnom zahtjevu s istim kodom.
     */
    public boolean advanceTotpStep(String username, long step) {
        return update("UPDATE users SET totp_last_step = ? WHERE username = ? AND totp_last_step < ?",
                "Upis TOTP koraka nije uspio", step, username, step) == 1;
    }

    public void clearTotp(String username) {
        update("UPDATE users SET totp_secret = NULL, totp_enabled = 0, totp_last_step = 0 WHERE username = ?",
                "Brisanje TOTP-a nije uspjelo", username);
    }

    /** Onemogućen korisnik gubi sve sesije. */
    public void setDisabled(String username, boolean disabled) {
        update("UPDATE users SET disabled = ? WHERE username = ?", "Izmjena korisnika nije uspjela",
                disabled ? 1 : 0, username);
        if (disabled) {
            deleteSessions(username);
        }
    }

    /** Briše lokalni račun i sve njegove sesije. */
    public void delete(String username) {
        update("DELETE FROM users WHERE username = ?", "Brisanje korisnika nije uspjelo", username);
        deleteSessions(username);
    }

    public void touchLogin(String username, Instant at) {
        update("UPDATE users SET last_login = ? WHERE username = ?", "Upis prijave nije uspio",
                at.truncatedTo(ChronoUnit.SECONDS).toString(), username);
    }

    private void deleteSessions(String username) {
        update("DELETE FROM sessions WHERE username = ?", "Brisanje sesija nije uspjelo", username);
    }

    private int countExceptBreakglass() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM users WHERE username <> ?")) {
            ps.setString(1, Rbac.BREAKGLASS);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo", e);
        }
    }

    private int update(String sql, String error, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(error, e);
        }
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
