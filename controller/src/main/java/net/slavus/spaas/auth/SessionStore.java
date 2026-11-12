package net.slavus.spaas.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;

/**
 * Sesije: klijent dobiva slučajni token, u bazi je samo njegov SHA-256. Sesija vrijedi najdulje {@link #TTL} i
 * istječe nakon {@link #IDLE} neaktivnosti ({@code last_seen} se upisuje najviše jednom u {@link #TOUCH}). Sesija
 * lokalnog računa vrijedi samo dok račun postoji i nije onemogućen.
 */
@ApplicationScoped
public class SessionStore {

    public static final Duration TTL = Duration.ofHours(12);
    public static final Duration IDLE = Duration.ofHours(2);
    static final Duration TOUCH = Duration.ofMinutes(1);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject
    DataSource ds;

    Clock clock = Clock.systemUTC();

    public SessionStore() {}

    /** Izvan Quarkusa (testovi). */
    public SessionStore(DataSource ds) {
        this.ds = ds;
    }

    /** Stvara sesiju za principal i vraća token za cookie. */
    public String create(Principal p) {
        byte[] raw = new byte[32];
        // SecureRandom po pozivu, ne u polju: native image ne smije zapeći sjeme u image heap
        new SecureRandom().nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant now = now();
        try (Connection c = ds.getConnection()) {
            try (PreparedStatement del = c.prepareStatement(
                    "DELETE FROM sessions WHERE expires_at <= ? OR last_seen <= ?")) {
                del.setString(1, now.toString());
                del.setString(2, now.minus(IDLE).toString());
                del.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO sessions(token, username, expires_at,"
                    + " created_at, last_seen, source, groups, view_as) VALUES (?,?,?,?,?,?,?,?)")) {
                ps.setString(1, hash(token));
                ps.setString(2, p.username());
                ps.setString(3, now.plus(TTL).toString());
                ps.setString(4, now.toString());
                ps.setString(5, now.toString());
                ps.setString(6, p.source());
                ps.setString(7, JSON.writeValueAsString(new TreeSet<>(p.groups())));
                ps.setString(8, p.viewAs());
                ps.executeUpdate();
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Stvaranje sesije nije uspjelo", e);
        }
        return token;
    }

    /**
     * Principal valjane sesije: nije istekla ni neaktivna, a za lokalni račun korisnik postoji i nije onemogućen.
     * Usput osvježava {@code last_seen}.
     */
    public Optional<Principal> principal(String token) {
        return principal(token, true);
    }

    /**
     * Kao {@link #principal(String)}; s {@code touch == false} ne osvježava {@code last_seen}, pa provjera u pozadini
     * (npr. tok logova) ne drži neaktivnu sesiju živom.
     */
    public Optional<Principal> principal(String token, boolean touch) {
        if (token == null || token.isEmpty()) {
            return Optional.empty();
        }
        Instant now = now();
        String h = hash(token);
        try (Connection c = ds.getConnection()) {
            Principal p;
            String lastSeen;
            // lokalni račun mora postojati i biti omogućen; LDAP korisnik kojeg je sinkronizacija onemogućila nema sesiju
            // ni ako opoziv nije stigao (npr. pad između dva upisa)
            try (PreparedStatement ps = c.prepareStatement("SELECT s.username, s.source, s.groups, s.view_as,"
                    + " s.last_seen FROM sessions s LEFT JOIN users u ON u.username = s.username"
                    + " LEFT JOIN ldap_user l ON l.username = s.username"
                    + " WHERE s.token = ? AND s.expires_at > ? AND s.last_seen > ?"
                    + " AND (s.source <> 'local' OR (u.username IS NOT NULL AND u.disabled = 0))"
                    + " AND (s.source <> 'ldap' OR l.disabled IS NULL OR l.disabled = 0)")) {
                ps.setString(1, h);
                ps.setString(2, now.toString());
                ps.setString(3, now.minus(IDLE).toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    p = new Principal(rs.getString(1), rs.getString(2), groups(rs.getString(3)), rs.getString(4));
                    lastSeen = rs.getString(5);
                }
            }
            if (touch && !Instant.parse(lastSeen).plus(TOUCH).isAfter(now)) {
                try (PreparedStatement ps = c.prepareStatement("UPDATE sessions SET last_seen = ? WHERE token = ?")) {
                    ps.setString(1, now.toString());
                    ps.setString(2, h);
                    ps.executeUpdate();
                }
            }
            return Optional.of(p);
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje sesije nije uspjelo", e);
        }
    }

    /** Korisničko ime za valjanu sesiju. */
    public Optional<String> username(String token) {
        return principal(token).map(Principal::username);
    }

    /** Način „prikaži kao“ za sesiju s tokenom {@code token}: korisnik čija se prava primjenjuju, null za izlaz. */
    public void setViewAs(String token, String viewAs) {
        if (token == null) {
            return;
        }
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE sessions SET view_as = ? WHERE token = ?")) {
            ps.setString(1, viewAs);
            ps.setString(2, hash(token));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Promjena sesije nije uspjela", e);
        }
    }

    /** Gasi „prikaži kao“ u svim sesijama korisnika (npr. izgubio je {@code users.manage}). */
    public void clearViewAs(String username) {
        update("UPDATE sessions SET view_as = NULL WHERE username = ? AND view_as IS NOT NULL", username);
    }

    public void delete(String token) {
        if (token == null) {
            return;
        }
        update("DELETE FROM sessions WHERE token = ?", hash(token));
    }

    /** Opoziva sve sesije korisnika. */
    public void deleteAll(String username) {
        update("DELETE FROM sessions WHERE username = ?", username);
    }

    /** Opoziva sve sesije korisnika iz izvora {@code source} ({@value Principal#LOCAL} ili {@value Principal#LDAP}). */
    public void deleteAll(String username, String source) {
        update("DELETE FROM sessions WHERE username = ? AND source = ?", username, source);
    }

    /** Opoziva sve sesije izvora {@code source} (npr. LDAP je isključen). */
    public void deleteSource(String source) {
        update("DELETE FROM sessions WHERE source = ?", source);
    }

    /** Nove LDAP grupe korisnika vrijede od sljedećeg zahtjeva i u već otvorenim sesijama. */
    public void setGroups(String username, String source, Set<String> groups) {
        try {
            update("UPDATE sessions SET groups = ? WHERE username = ? AND source = ?",
                    JSON.writeValueAsString(new TreeSet<>(groups)), username, source);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Opoziva sve sesije korisnika osim one s tokenom {@code keepToken}. */
    public void deleteOthers(String username, String keepToken) {
        update("DELETE FROM sessions WHERE username = ? AND token <> ?", username,
                keepToken == null ? "" : hash(keepToken));
    }

    private void update(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje sesije nije uspjelo", e);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    private static Set<String> groups(String json) {
        if (json == null || json.isEmpty()) {
            return Set.of();
        }
        try {
            return Set.copyOf(JSON.readValue(json, new TypeReference<java.util.List<String>>() {}));
        } catch (JsonProcessingException e) {
            return Set.of();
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
