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
 * Tablica {@code upgrade_run}: posao nadogradnje upisuje red na početku ({@code running}) i zatvara ga ishodom
 * ({@code ok}, {@code rolled-back}, {@code aborted}: ništa nije promijenjeno, {@code failed}: povratak nije uspio i
 * servis možda ne radi). Red koji je {@code running} pri pokretanju kontrolera znači da je kontroler pao usred posla:
 * postaje {@code interrupted}. Za {@code failed} i {@code interrupted} servis ima pažnju dok je korisnik ne odbaci
 * ({@link #dismiss}) ili je sljedeća nadogradnja ne zamijeni novim redom.
 */
@ApplicationScoped
public class UpgradeRuns {

    public static final String RUNNING = "running";
    public static final String OK = "ok";
    public static final String ROLLED_BACK = "rolled-back";
    public static final String ABORTED = "aborted";
    public static final String FAILED = "failed";
    public static final String INTERRUPTED = "interrupted";
    public static final String DISMISSED = "dismissed";
    public static final String ATTENTION_KIND = "upgrade-interrupted";
    public static final String FAILED_KIND = "upgrade-failed";
    static final String ATTENTION = "Nadogradnja prekinuta usred posla; provjeri drift i stanje kontejnera";
    static final String FAILED_ATTENTION = "Nadogradnja nije uspjela i povratak nije uspio; servis možda ne radi";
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

    /** Kraj posla s ishodom ({@link #OK}, {@link #ROLLED_BACK}, {@link #ABORTED}, {@link #FAILED}). */
    public void done(String job, String outcome) {
        if (!List.of(OK, ROLLED_BACK, ABORTED, FAILED).contains(outcome)) {
            throw new IllegalArgumentException("Nepoznat ishod nadogradnje: " + outcome);
        }
        update("UPDATE upgrade_run SET state = ?, finished_at = ? WHERE job = ?", outcome, Instant.now().toString(),
                job);
    }

    /** Posao i stanje zadnje nadogradnje servisa (npr. {@code aborted}: ništa nije promijenjeno). */
    public record Last(String job, String state) {}

    /** Zadnja nadogradnja servisa, ako je ima; greška baze daje prazno. */
    public java.util.Optional<Last> last(String service) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT job, state FROM upgrade_run WHERE service = ?"
                        + " ORDER BY started_at DESC, rowid DESC LIMIT 1")) {
            ps.setString(1, service);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? java.util.Optional.of(new Last(rs.getString(1), rs.getString(2)))
                        : java.util.Optional.empty();
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warnf("Čitanje upgrade_run za %s nije uspjelo: %s", service, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /** Korisnik je pregledao servis: pažnja nadogradnji ({@code failed}/{@code interrupted}) nestaje. */
    public void dismiss(String service) {
        update("UPDATE upgrade_run SET state = ? WHERE service = ? AND state IN (?, ?)", DISMISSED, service, FAILED,
                INTERRUPTED);
    }

    /**
     * Servisi s nadogradnjom koja nije završila ishodom ({@code running} ili {@code interrupted}, bez
     * {@code finished_at}): na njihovim nodeovima mogu ostati privremene vjerodajnice registryja. Greška baze: prazno.
     */
    public List<String> unfinishedServices() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT DISTINCT service FROM upgrade_run WHERE state IN"
                        + " (?, ?) AND finished_at IS NULL")) {
            ps.setString(1, RUNNING);
            ps.setString(2, INTERRUPTED);
            List<String> out = new java.util.ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
            return out;
        } catch (SQLException | RuntimeException e) {
            LOG.warnf("Čitanje nedovršenih nadogradnji nije uspjelo: %s", e.getMessage());
            return List.of();
        }
    }

    /** Pri pokretanju kontrolera: svi {@code running} redovi postaju {@code interrupted}; vraća njihov broj. */
    public int markInterrupted() {
        return update("UPDATE upgrade_run SET state = ? WHERE state = ?", INTERRUPTED, RUNNING);
    }

    /**
     * Pažnja servisa: zadnja nadogradnja je prekinuta padom kontrolera ili nije uspjela ni vratiti stanje. Greška baze
     * se samo bilježi (popis servisa ne smije pasti zbog nje).
     */
    public List<String> attention(String service) {
        return issues(service).stream().map(net.slavus.spaas.change.Attention::message).toList();
    }

    /** Kao {@link #attention(String)}, s vrstom ({@link #ATTENTION_KIND}, {@link #FAILED_KIND}) i težinom. */
    public List<net.slavus.spaas.change.Attention> issues(String service) {
        // samo uspjeh, povratak ili odbacivanje zamjenjuju neuspjeh; kasniji pokušaj koji nije ništa promijenio
        // (aborted) ili još radi ne skriva raniji neuspjeh
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT state, detail FROM upgrade_run WHERE service = ?"
                        + " ORDER BY started_at DESC, rowid DESC LIMIT 50")) {
            ps.setString(1, service);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String state = rs.getString(1);
                    if (OK.equals(state) || ROLLED_BACK.equals(state) || DISMISSED.equals(state)) return List.of();
                    String text = INTERRUPTED.equals(state) ? ATTENTION
                            : FAILED.equals(state) ? FAILED_ATTENTION : null;
                    if (text == null) continue;
                    String detail = rs.getString(2);
                    boolean failed = FAILED.equals(state);
                    return List.of(new net.slavus.spaas.change.Attention(failed ? FAILED_KIND : ATTENTION_KIND,
                            failed ? "error" : "warn",
                            text + (detail == null || detail.isBlank() ? "" : " (" + detail + ")")));
                }
                return List.of();
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warnf("Čitanje upgrade_run za %s nije uspjelo: %s", service, e.getMessage());
            return List.of();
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
