package net.slavus.spaas.ldap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import net.slavus.spaas.ldap.LdapClient.LdapUser;

/**
 * Poznati LDAP korisnici (tablica {@code ldap_user}): samo oni koji su se barem jednom prijavili, bez lozinki.
 * Grupe su zadnje pročitane (prijava ili sinkronizacija); služe sinkronizaciji, popisu korisnika i „prikaži kao“.
 */
@ApplicationScoped
public class LdapUsers {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Korisnik u predmemoriji; {@code disabled} kad ga sinkronizacija više ne nalazi u LDAP-u. */
    public record Cached(String username, String dn, String displayName, String mail, Set<String> groups,
            String lastSync, String lastLogin, boolean disabled) {}

    @Inject
    DataSource ds;

    public LdapUsers() {}

    /** Izvan Quarkusa (testovi). */
    public LdapUsers(DataSource ds) {
        this.ds = ds;
    }

    /** Uspješna prijava: korisnik je (ponovno) aktivan, s grupama iz LDAP-a. */
    public void recordLogin(LdapUser u, Instant now) {
        String ts = ts(now);
        exec("INSERT INTO ldap_user(username, dn, display_name, mail, groups, last_sync, last_login, disabled)"
                + " VALUES (?,?,?,?,?,?,?,0) ON CONFLICT(username) DO UPDATE SET dn = excluded.dn,"
                + " display_name = excluded.display_name, mail = excluded.mail, groups = excluded.groups,"
                + " last_sync = excluded.last_sync, last_login = excluded.last_login, disabled = 0",
                u.username(), u.dn(), u.displayName(), u.mail(), json(u.groups()), ts, ts);
    }

    /** Osvježava korisnika iz sinkronizacije; true kad su se grupe promijenile. */
    public boolean refresh(LdapUser u, Instant now) {
        Optional<Cached> old = find(u.username());
        exec("UPDATE ldap_user SET dn = ?, display_name = ?, mail = ?, groups = ?, last_sync = ? WHERE username = ?",
                u.dn(), u.displayName(), u.mail(), json(u.groups()), ts(now), u.username());
        return old.isPresent() && !old.get().groups().equals(new TreeSet<>(u.groups()));
    }

    /** Korisnika više nema u LDAP-u. */
    public void disable(String username, Instant now) {
        exec("UPDATE ldap_user SET disabled = 1, last_sync = ? WHERE username = ?", ts(now), username);
    }

    /** Uklanja korisnika iz predmemorije (Postavke → Korisnici → Obriši). */
    public void delete(String username) {
        exec("DELETE FROM ldap_user WHERE username = ?", username);
    }

    public Optional<Cached> find(String username) {
        List<Cached> r = query("SELECT username, dn, display_name, mail, groups, last_sync, last_login, disabled"
                + " FROM ldap_user WHERE username = ?", username);
        return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
    }

    /** Aktivan (nije onemogućen) poznati korisnik. */
    public Optional<Cached> active(String username) {
        return find(username).filter(c -> !c.disabled());
    }

    public List<Cached> list() {
        return query("SELECT username, dn, display_name, mail, groups, last_sync, last_login, disabled FROM ldap_user"
                + " ORDER BY username");
    }

    /** Imena aktivnih korisnika (za sinkronizaciju). */
    public List<String> activeNames() {
        return list().stream().filter(c -> !c.disabled()).map(Cached::username).toList();
    }

    private List<Cached> query(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            List<Cached> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Cached(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            groups(rs.getString(5)), rs.getString(6), rs.getString(7), rs.getInt(8) != 0));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje LDAP korisnika nije uspjelo", e);
        }
    }

    private void exec(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Upis LDAP korisnika nije uspio", e);
        }
    }

    private static String ts(Instant now) {
        return now.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    static String json(Set<String> groups) {
        try {
            return JSON.writeValueAsString(new TreeSet<>(groups));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<String> groups(String json) {
        if (json == null || json.isEmpty()) {
            return Set.of();
        }
        try {
            return new TreeSet<>(JSON.readValue(json, new TypeReference<List<String>>() {}));
        } catch (JsonProcessingException e) {
            return Set.of();
        }
    }
}
