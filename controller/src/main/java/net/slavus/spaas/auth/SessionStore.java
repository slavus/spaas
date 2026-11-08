package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import javax.sql.DataSource;

/** Sesije: klijent dobiva slučajni token, u bazi je samo njegov SHA-256. */
@ApplicationScoped
public class SessionStore {

    public static final Duration TTL = Duration.ofHours(12);

    @Inject
    DataSource ds;

    /** Stvara sesiju i vraća token za cookie. */
    public String create(String username) {
        byte[] raw = new byte[32];
        // SecureRandom po pozivu, ne u polju: native image ne smije zapeći sjeme u image heap
        new SecureRandom().nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement del = c.prepareStatement("DELETE FROM sessions WHERE expires_at <= ?")) {
                del.setString(1, now.toString());
                del.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO sessions(token, username, expires_at) VALUES (?,?,?)")) {
                ps.setString(1, hash(token));
                ps.setString(2, username);
                ps.setString(3, now.plus(TTL).toString());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Stvaranje sesije nije uspjelo", e);
        }
        return token;
    }

    /** Korisničko ime za valjanu (nepristekli) sesiju. */
    public Optional<String> username(String token) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT username FROM sessions WHERE token = ? AND expires_at > ?")) {
            ps.setString(1, hash(token));
            ps.setString(2, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje sesije nije uspjelo", e);
        }
    }

    public void delete(String token) {
        if (token == null) {
            return;
        }
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM sessions WHERE token = ?")) {
            ps.setString(1, hash(token));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje sesije nije uspjelo", e);
        }
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
