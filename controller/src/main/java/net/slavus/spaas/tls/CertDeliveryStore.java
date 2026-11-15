package net.slavus.spaas.tls;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** Tablica {@code cert_delivery} (V36): stanje isporuke po (servis, prvo ime zahtjeva), i
 * {@code cert_wait} (V37): čekanja prvog certifikata. Bez ključeva i sadržaja. */
@ApplicationScoped
public class CertDeliveryStore {

    /**
     * {@code hash}: sažetak para koji aplikacija koristi (null: još nijedan); {@code notAfter}/{@code issuer}: zadnji
     * par u Caddyju; {@code error}: zadnja greška isporuke; {@code reloadError}: zadnja greška reloada/restarta.
     */
    public record Row(String service, String name, String node, String hash, Instant notAfter, String issuer,
            Instant deliveredAt, String error, String reloadError) {}

    private static final String COLS = "service, name, node, hash, not_after, issuer, delivered_at, error,"
            + " reload_error";

    private final DataSource ds;

    @Inject
    public CertDeliveryStore(DataSource ds) {
        this.ds = ds;
    }

    public Optional<Row> get(String service, String name) {
        List<Row> rows = query("SELECT " + COLS + " FROM cert_delivery WHERE service = ? AND name = ?", service, name);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<Row> forService(String service) {
        return query("SELECT " + COLS + " FROM cert_delivery WHERE service = ? ORDER BY name", service);
    }

    public List<Row> all() {
        return query("SELECT " + COLS + " FROM cert_delivery ORDER BY service, name");
    }

    public void put(Row r) {
        update("INSERT OR REPLACE INTO cert_delivery (" + COLS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", r.service(),
                r.name(), r.node(), r.hash(), str(r.notAfter()), r.issuer(), str(r.deliveredAt()), r.error(),
                r.reloadError());
    }

    public void delete(String service, String name) {
        update("DELETE FROM cert_delivery WHERE service = ? AND name = ?", service, name);
    }

    public void deleteService(String service) {
        update("DELETE FROM cert_delivery WHERE service = ?", service);
    }

    /** Čekanje prvog certifikata (V37 {@code cert_wait}): kontejneri koji se pokreću kad certifikat stigne. */
    public record Wait(String service, String node, List<String> containers, Instant startedAt) {}

    public void putWait(Wait w) {
        update("INSERT OR REPLACE INTO cert_wait (service, node, containers, started_at) VALUES (?, ?, ?, ?)",
                w.service(), w.node(), String.join(",", w.containers()), str(w.startedAt()));
    }

    public void deleteWait(String service) {
        update("DELETE FROM cert_wait WHERE service = ?", service);
    }

    public List<Wait> waits() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT service, node, containers, started_at FROM cert_wait ORDER BY service");
                ResultSet rs = ps.executeQuery()) {
            List<Wait> out = new ArrayList<>();
            while (rs.next()) {
                out.add(new Wait(rs.getString(1), rs.getString(2), List.of(rs.getString(3).split(",")),
                        instant(rs.getString(4))));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje cert_wait nije uspjelo", e);
        }
    }

    private static String str(Instant i) {
        return i == null ? null : i.toString();
    }

    private static Instant instant(String s) {
        return s == null ? null : Instant.parse(s);
    }

    private List<Row> query(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            List<Row> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            instant(rs.getString(5)), rs.getString(6), instant(rs.getString(7)), rs.getString(8),
                            rs.getString(9)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje cert_delivery nije uspjelo", e);
        }
    }

    private void update(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis cert_delivery nije uspio", e);
        }
    }
}
