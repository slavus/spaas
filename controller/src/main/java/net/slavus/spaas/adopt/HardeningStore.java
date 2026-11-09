package net.slavus.spaas.adopt;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import net.slavus.spaas.node.NodeRemoved;

/**
 * Stanje koraka postupnog ojačavanja po nodeu u SQLiteu ({@code node_hardening}). Stanje je operativni podatak o
 * jednom serveru (koji je korak napravljen, gdje je kopija na nodeu za povratak, rezultat revizije s imenima procesa),
 * a ne željeno stanje klastera, pa nije u gitu; željeno stanje koje iz koraka proizlazi (dopušteni portovi
 * {@code firewallAllow}, skripta {@code bootstrap/<n>.sh}) commita se u repo.
 */
@ApplicationScoped
public class HardeningStore implements NodeRemoved {

    /** Redak koraka; {@code backup} je direktorij kopije na nodeu (null kad korak ništa nije mijenjao). */
    public record Row(String state, String backup, String detail, String data, String updatedAt, String updatedBy) {}

    private final DataSource ds;

    @Inject
    public HardeningStore(DataSource ds) {
        this.ds = ds;
    }

    /** Zapisani koraci noda (id koraka → redak); koraci bez retka su {@code todo}. */
    public Map<String, Row> all(String node) {
        Map<String, Row> out = new LinkedHashMap<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT step, state, backup, detail, data, updated_at, "
                        + "updated_by FROM node_hardening WHERE node = ?")) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), new Row(rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje stanja ojačavanja noda " + node + " nije uspjelo", e);
        }
        return out;
    }

    public void put(String node, String step, String state, String backup, String detail, String data, String user) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO node_hardening(node, step, state, "
                        + "backup, detail, data, updated_at, updated_by) VALUES (?,?,?,?,?,?,?,?)")) {
            ps.setString(1, node);
            ps.setString(2, step);
            ps.setString(3, state);
            ps.setString(4, backup);
            ps.setString(5, detail);
            ps.setString(6, data);
            ps.setString(7, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            ps.setString(8, user);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis stanja ojačavanja noda " + node + " nije uspio", e);
        }
    }

    /** Uklonjeni node: koraci ojačavanja se brišu. */
    @Override
    public void forget(String node) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM node_hardening WHERE node = ?")) {
            ps.setString(1, node);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje stanja ojačavanja noda " + node + " nije uspjelo", e);
        }
    }
}
