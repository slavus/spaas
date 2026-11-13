package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Postavke korisnika u tablici {@code user_prefs} (lokalni i LDAP korisnici zajedno): jezik sučelja. Pozivatelj
 * provjerava vrijednost ({@code Languages.isSupported}).
 */
@ApplicationScoped
public class UserPrefs {

    @Inject
    DataSource ds;

    public UserPrefs() {}

    /** Izvan Quarkusa (testovi). */
    public UserPrefs(DataSource ds) {
        this.ds = ds;
    }

    /** Jezik koji je korisnik izabrao; prazno dok ga nije birao. */
    public Optional<String> lang(String user) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT lang FROM user_prefs WHERE username = ?")) {
            ps.setString(1, user);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje postavki korisnika nije uspjelo", e);
        }
    }

    public void setLang(String user, String lang) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO user_prefs(username, lang, updated_at) VALUES (?, ?, ?) ON CONFLICT(username)"
                        + " DO UPDATE SET lang = excluded.lang, updated_at = excluded.updated_at")) {
            ps.setString(1, user);
            ps.setString(2, lang);
            ps.setString(3, Instant.now().toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Upis postavki korisnika nije uspio", e);
        }
    }
}
