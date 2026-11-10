package net.slavus.spaas.backup;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Obrisani servisi čija se završna snimka čuva ({@code deleted_services}). Zapisuje ih brisanje
 * ({@link net.slavus.spaas.change.ServiceRemoval}) u koraku commita; čitaju ih održavanje restica (repozitorij se održava
 * do {@code keepUntil}), stranica Backupi i trajno brisanje ({@link DeletedServicePurge}).
 *
 * <p>Redak servisa koji ponovno postoji u gitu (isto ime) više ne vrijedi: {@link #list(Set)} ga briše, pa se
 * repozitorij koji koristi novi servis nikad ne briše trajno.
 */
@ApplicationScoped
public class DeletedServices {

    /**
     * @param repository restic repozitorij u vrijeme brisanja ili null (bez offsite cilja)
     * @param finalTs vrijeme završne snimke (ISO)
     * @param keepUntil zadnji dan čuvanja (UTC, uključivo)
     */
    public record Entry(String service, String node, String repository, String finalTs, LocalDate keepUntil,
            String deletedAt) {

        /** Čuvanje je isteklo (dan nakon {@code keepUntil}): spremno za trajno brisanje. */
        public boolean expired(LocalDate today) {
            return keepUntil.isBefore(today);
        }
    }

    private final DataSource ds;

    @Inject
    public DeletedServices(DataSource ds) {
        this.ds = ds;
    }

    public void record(Entry e) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO deleted_services(service, node,"
                        + " repository, final_ts, keep_until, deleted_at) VALUES (?,?,?,?,?,?)")) {
            ps.setString(1, e.service());
            ps.setString(2, e.node());
            ps.setString(3, e.repository());
            ps.setString(4, e.finalTs());
            ps.setString(5, e.keepUntil().toString());
            ps.setString(6, e.deletedAt());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Zapis obrisanog servisa nije uspio", ex);
        }
    }

    /** Obrisani servisi po imenu; redci servisa iz {@code live} (ponovno postoje u gitu) se brišu i izostavljaju. */
    public List<Entry> list(Set<String> live) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : all()) {
            if (live.contains(e.service())) {
                remove(e.service());
            } else {
                out.add(e);
            }
        }
        return out;
    }

    public Optional<Entry> get(String svc) {
        return all().stream().filter(e -> e.service().equals(svc)).findFirst();
    }

    /** Samo redak (npr. servis istog imena ponovno postoji); snimke i održavanje servisa ostaju. */
    public void remove(String svc) {
        update("DELETE FROM deleted_services WHERE service = ?", svc);
    }

    /** Nakon trajnog brisanja: redak, snimke u tablici i ishodi održavanja servisa. */
    public void purged(String svc) {
        remove(svc);
        update("DELETE FROM backup_snapshot WHERE service = ?", svc);
        update("DELETE FROM restic_maintenance WHERE service = ?", svc);
    }

    private List<Entry> all() {
        List<Entry> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT service, node, repository, final_ts, keep_until,"
                        + " deleted_at FROM deleted_services ORDER BY service");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        LocalDate.parse(rs.getString(5)), rs.getString(6)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje obrisanih servisa nije uspjelo", e);
        }
        return out;
    }

    private void update(String sql, String svc) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, svc);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis obrisanih servisa nije uspio", e);
        }
    }
}
