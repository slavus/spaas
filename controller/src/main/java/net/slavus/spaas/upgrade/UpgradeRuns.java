package net.slavus.spaas.upgrade;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Tablica {@code upgrade_run}: posao nadogradnje upisuje red na početku ({@code running}) i zatvara ga na kraju
 * ({@code done}). Red koji je {@code running} pri pokretanju kontrolera znači da je kontroler pao usred posla: postaje
 * {@code interrupted}, a servis dobiva pažnju {@value #ATTENTION_KIND} dok ga sljedeća nadogradnja ne zamijeni novim
 * redom.
 */
@ApplicationScoped
public class UpgradeRuns {

    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String INTERRUPTED = "interrupted";
    public static final String ATTENTION_KIND = "upgrade-interrupted";
    static final String ATTENTION = "Nadogradnja prekinuta usred posla; provjeri drift i stanje kontejnera";
    private static final Logger LOG = Logger.getLogger(UpgradeRuns.class);

    private final DataSource ds;

    @Inject
    public UpgradeRuns(DataSource ds) {
        this.ds = ds;
    }

    void onStart(@Observes StartupEvent ev) {
        try {
            int n = markInterrupted();
            if (n > 0) LOG.warnf("%d nadogradnji prekinuto padom kontrolera; servisi imaju pažnju %s", n,
                    ATTENTION_KIND);
        } catch (RuntimeException e) {
            LOG.warn("Provjera prekinutih nadogradnji nije uspjela", e);
        }
    }

    /** Početak posla; {@code detail} je npr. {@code app: 1.0 na 1.1}. */
    public void start(String service, String job, String detail) {
        update("INSERT INTO upgrade_run (job, service, started_at, state, detail) VALUES (?, ?, ?, ?, ?)",
                job, service, Instant.now().toString(), RUNNING, detail);
    }

    /** Kraj posla (uspjeh, povratak ili greška). */
    public void done(String job) {
        update("UPDATE upgrade_run SET state = ?, finished_at = ? WHERE job = ?", DONE, Instant.now().toString(), job);
    }

    /** Pri pokretanju kontrolera: svi {@code running} redovi postaju {@code interrupted}; vraća njihov broj. */
    public int markInterrupted() {
        return update("UPDATE upgrade_run SET state = ? WHERE state = ?", INTERRUPTED, RUNNING);
    }

    /** Pažnja servisa: zadnja nadogradnja je prekinuta padom kontrolera. */
    public List<String> attention(String service) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT state, detail FROM upgrade_run WHERE service = ?"
                        + " ORDER BY started_at DESC, rowid DESC LIMIT 1")) {
            ps.setString(1, service);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !INTERRUPTED.equals(rs.getString(1))) return List.of();
                String detail = rs.getString(2);
                return List.of(ATTENTION + (detail == null || detail.isBlank() ? "" : " (" + detail + ")"));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje upgrade_run nije uspjelo", e);
        }
    }

    private int update(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis upgrade_run nije uspio", e);
        }
    }
}
