package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Trajne zastavice prijave i prava u tablici {@code auth_flag}: npr. {@code breakglass-used} (do pregleda) i
 * {@value #RBAC_BOOTSTRAPPED} (rbac.yml je jednom postojao, pa njegov nestanak više nije „prva instalacija“).
 */
@ApplicationScoped
public class AuthFlags {

    /** {@code cluster/rbac.yml} je barem jednom bio u gitu (ili ga je zapisao RbacBootstrap, Task 6). */
    public static final String RBAC_BOOTSTRAPPED = "rbac-bootstrapped";

    @Inject
    DataSource ds;

    public AuthFlags() {}

    /** Izvan Quarkusa (CLI, testovi). */
    public AuthFlags(DataSource ds) {
        this.ds = ds;
    }

    public Optional<String> get(String name) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT value FROM auth_flag WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje zastavice nije uspjelo", e);
        }
    }

    public void set(String name, String value) {
        exec("INSERT INTO auth_flag(name, value) VALUES (?, ?) ON CONFLICT(name) DO UPDATE SET value = excluded.value",
                name, value);
    }

    /** Postavlja zastavicu samo ako je nema; vraća true kad je upravo postavljena. */
    public boolean setIfAbsent(String name, String value) {
        return exec("INSERT INTO auth_flag(name, value) VALUES (?, ?) ON CONFLICT(name) DO NOTHING", name, value) == 1;
    }

    public void clear(String name) {
        exec("DELETE FROM auth_flag WHERE name = ?", name);
    }

    private int exec(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Upis zastavice nije uspio", e);
        }
    }
}
