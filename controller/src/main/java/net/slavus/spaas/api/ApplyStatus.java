package net.slavus.spaas.api;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Servisi čija je zadnja primjena (spremanje s apply ili ponovna primjena) pala. U bazi ({@code apply_failed}), pa
 * pažnja {@code apply-failed} preživi restart kontrolera (inače bi nestala, a obavijesti bi javile lažno
 * „riješeno“); u memoriji je predmemorija koja se učitava pri prvom čitanju.
 */
@ApplicationScoped
public class ApplyStatus {

    private static final Logger LOG = Logger.getLogger(ApplyStatus.class);

    private final DataSource ds;
    private volatile Set<String> failed;

    @Inject
    public ApplyStatus(DataSource ds) {
        this.ds = ds;
    }

    public void record(String service, boolean ok) {
        Set<String> f = loaded();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(ok
                ? "DELETE FROM apply_failed WHERE service = ?"
                : "INSERT INTO apply_failed(service, ts) VALUES (?, ?)"
                        + " ON CONFLICT(service) DO UPDATE SET ts = excluded.ts")) {
            ps.setString(1, service);
            if (!ok) ps.setLong(2, System.currentTimeMillis() / 1000);
            ps.executeUpdate();
        } catch (SQLException e) {
            // stanje u memoriji i dalje vrijedi do restarta
            LOG.warnf("Stanje primjene servisa %s nije zapisano: %s", service, e.getMessage());
        }
        if (ok) {
            f.remove(service);
        } else {
            f.add(service);
        }
    }

    /** Novi servis bez primjene: stari neuspjeh istoimenog (uklonjenog) servisa ne vrijedi. */
    public void forget(String service) {
        record(service, true);
    }

    public boolean failed(String service) {
        return loaded().contains(service);
    }

    private Set<String> loaded() {
        Set<String> f = failed;
        if (f != null) return f;
        synchronized (this) {
            if (failed == null) {
                Set<String> s = ConcurrentHashMap.newKeySet();
                try (Connection c = ds.getConnection();
                        PreparedStatement ps = c.prepareStatement("SELECT service FROM apply_failed");
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) s.add(rs.getString(1));
                } catch (SQLException e) {
                    LOG.warnf("Stanje primjene servisa se ne može pročitati: %s", e.getMessage());
                }
                failed = s;
            }
            return failed;
        }
    }
}
