package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import javax.sql.DataSource;

@ApplicationScoped
public class Audit {

    @Inject
    DataSource ds;

    public void record(String user, String action, String object) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO audit(ts, username, action, object) VALUES (?,?,?,?)")) {
            ps.setString(1, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            ps.setString(2, user);
            ps.setString(3, action);
            ps.setString(4, object);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis u audit nije uspio", e);
        }
    }
}
