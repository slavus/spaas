package net.slavus.spaas.backup;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Zadnje greške instalacije backupa u SQLiteu ({@code backup_install_error}), po servisu ili nodeu
 * ({@code node:<ime>}); preživljavaju restart. Instalacija nikad ne smije pasti zbog zapisa greške, pa ni jedna
 * metoda ne baca.
 */
@ApplicationScoped
public class BackupInstallErrors {

    private static final Logger LOG = Logger.getLogger(BackupInstallErrors.class);

    private final DataSource ds;

    @Inject
    public BackupInstallErrors(DataSource ds) {
        this.ds = ds;
    }

    public void put(String key, String error) {
        update("INSERT OR REPLACE INTO backup_install_error(service, error, at) VALUES (?,?,?)", key, error,
                Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
    }

    public void remove(String key) {
        update("DELETE FROM backup_install_error WHERE service = ?", key);
    }

    public Map<String, String> all() {
        Map<String, String> out = new TreeMap<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT service, error FROM backup_install_error");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getString(2));
            }
        } catch (SQLException e) {
            LOG.warn("Čitanje grešaka instalacije backupa nije uspjelo", e);
        }
        return out;
    }

    private void update(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("Zapis greške instalacije backupa nije uspio", e);
        }
    }
}
