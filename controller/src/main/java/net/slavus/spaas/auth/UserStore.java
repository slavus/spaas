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
import java.util.Optional;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public class UserStore {

    private static final Logger LOG = Logger.getLogger(UserStore.class);

    @Inject
    DataSource ds;

    @ConfigProperty(name = "spaas.admin-password")
    Optional<String> adminPassword;

    /** Pri prvom pokretanju (prazna tablica) stvara korisnika admin iz SPAAS_ADMIN_PASSWORD. */
    void bootstrapAdmin(@Observes StartupEvent ev) {
        if (count() > 0) {
            return;
        }
        if (adminPassword.isEmpty() || adminPassword.get().isEmpty()) {
            LOG.warn("Nema korisnika i SPAAS_ADMIN_PASSWORD nije postavljen: prijava nije moguća.");
            return;
        }
        create("admin", adminPassword.get().toCharArray());
        LOG.info("Stvoren početni korisnik admin.");
    }

    public void create(String username, char[] password) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO users(username, password_hash, created_at) VALUES (?,?,?)")) {
            ps.setString(1, username);
            ps.setString(2, PasswordHasher.hash(password));
            ps.setString(3, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Stvaranje korisnika nije uspjelo", e);
        }
    }

    public Optional<String> passwordHash(String username) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT password_hash FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo", e);
        }
    }

    private int count() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM users");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo", e);
        }
    }
}
