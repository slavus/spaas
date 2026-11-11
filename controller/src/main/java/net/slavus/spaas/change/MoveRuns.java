package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Tablica {@code move_run}: trajni zapis posla premještanja ({@link ServiceMove}) prije ikakve promjene, s fazom koja
 * kaže što je posao do tada mogao promijeniti ({@link #STOPPED}: izvor je možda zaustavljen; {@link #TARGET}: na
 * cilju je djelomični {@code <base>/<svc>} ovog posla; {@link #COMMITTED}: commit s novim nodeom postoji;
 * {@link #CLEANUP}: gašenje i premještanje izvora). Ishod: {@code ok}, {@code rolled-back}, {@code aborted} (ništa
 * nije promijenjeno), {@code failed} (povratak nije uspio). Red koji je {@code running} pri pokretanju kontrolera
 * postaje {@code interrupted} ({@link ServiceMove} tada izvor vraća u rad ako commit nije pushan). Za
 * {@code failed} i {@code interrupted} servis ima pažnju dok je korisnik ne odbaci ili je ne zamijeni uspjeh.
 */
@ApplicationScoped
public class MoveRuns {

    public static final String RUNNING = "running";
    public static final String OK = "ok";
    public static final String ROLLED_BACK = "rolled-back";
    public static final String ABORTED = "aborted";
    public static final String FAILED = "failed";
    public static final String INTERRUPTED = "interrupted";
    public static final String DISMISSED = "dismissed";
    /**
     * Push commita premještanja javio je grešku, a remote nije pročitan: servis je čuvan ({@link #GUARD_REASON} u
     * {@link ServiceBusy}, i nakon restarta kontrolera), watcher ga ne primjenjuje i Caddy se ne mijenja dok
     * {@link ServiceMove} stanje ne razriješi (povratak kad je commit na remoteu, čišćenje cilja kad nije). Ova pažnja
     * se ne može odbaciti.
     */
    public static final String COMMIT_UNKNOWN = "commit-unknown";
    /**
     * Nakon pada kontrolera remote nije pročitan, a posao je mogao doći do commita: usklađivanje se ponavlja
     * ({@link ServiceMove#resolvePending}).
     */
    public static final String RECONCILE = "reconcile-pending";
    /**
     * Povratak je commitan i izvor radi, ali Caddy ruta još ide na cilj: cilj se gasi čim primjena Caddyja uspije
     * ({@link ServiceMove#resolvePending}); do tada radi na oba noda.
     */
    public static final String TARGET_DOWN_PENDING = "target-down-pending";
    /** Razlog zauzeća servisa dok je stanje commita premještanja nepoznato. */
    public static final String GUARD_REASON = "premještanje: stanje commita nepoznato";

    public static final String STARTED = "started";
    public static final String STOPPED = "stopped";
    public static final String TARGET = "target";
    public static final String COMMITTED = "committed";
    public static final String CLEANUP = "cleanup";

    private static final List<String> PHASES = List.of(STARTED, STOPPED, TARGET, COMMITTED, CLEANUP);
    private static final Logger LOG = Logger.getLogger(MoveRuns.class);

    /** Jedan red tablice. */
    public record Run(String job, String service, String source, String target, String phase, String state,
            String detail, String startedAt) {}

    private static final String COLUMNS = "job, service, source, target, phase, state, detail, started_at";

    private final DataSource ds;

    @Inject
    public MoveRuns(DataSource ds) {
        this.ds = ds;
    }

    /** Početak posla, prije ikakve promjene; baca kad se red ne može zapisati (posao tada ne kreće). */
    public void start(String job, String service, String source, String target) {
        update("INSERT INTO move_run (job, service, started_at, source, target, phase, state) VALUES (?, ?, ?, ?, ?, ?,"
                + " ?)", job, service, Instant.now().toString(), source, target, STARTED, RUNNING);
    }

    /** Nova faza, prije koraka koji je čini mogućom; baca kad zapis ne uspije (korak se tada ne radi). */
    public void phase(String job, String phase) {
        if (!PHASES.contains(phase)) {
            throw new IllegalArgumentException("Nepoznata faza premještanja: " + phase);
        }
        update("UPDATE move_run SET phase = ? WHERE job = ?", phase, job);
    }

    /** Kraj posla s ishodom i kratkim opisom (bez tajni). */
    public void done(String job, String outcome, String detail) {
        if (!List.of(OK, ROLLED_BACK, ABORTED, FAILED, COMMIT_UNKNOWN, TARGET_DOWN_PENDING).contains(outcome)) {
            throw new IllegalArgumentException("Nepoznat ishod premještanja: " + outcome);
        }
        update("UPDATE move_run SET state = ?, detail = ?, finished_at = ? WHERE job = ?", outcome, detail,
                Instant.now().toString(), job);
    }

    /** Novo stanje reda (usklađivanje nakon pada, ručno razrješenje), uz opis. */
    public void setState(String job, String state, String detail) {
        if (!List.of(INTERRUPTED, FAILED, ROLLED_BACK, COMMIT_UNKNOWN, RECONCILE, TARGET_DOWN_PENDING)
                .contains(state)) {
            throw new IllegalArgumentException("Nepoznato stanje premještanja: " + state);
        }
        update("UPDATE move_run SET state = ?, detail = ? WHERE job = ?", state, detail, job);
    }

    /** Redovi u stanju {@code state}, najstariji prvi. */
    public List<Run> inState(String state) {
        return query("SELECT " + COLUMNS + " FROM move_run WHERE state = ? ORDER BY started_at", state);
    }

    /** Dopuna opisa (npr. ishod usklađivanja nakon pada kontrolera). */
    public void note(String job, String detail) {
        update("UPDATE move_run SET detail = ? WHERE job = ?", detail, job);
    }

    /** Pri pokretanju kontrolera: {@code running} redovi postaju {@code interrupted}; vraća ih (s fazom). */
    public List<Run> markInterrupted() {
        List<Run> out = query("SELECT " + COLUMNS + " FROM move_run WHERE state = ? ORDER BY started_at", RUNNING);
        update("UPDATE move_run SET state = ? WHERE state = ?", INTERRUPTED, RUNNING);
        return out;
    }

    /** Premještanja čije stanje commita nije razriješeno ({@link #COMMIT_UNKNOWN}), najstarija prva. */
    public List<Run> unknown() {
        return query("SELECT " + COLUMNS + " FROM move_run WHERE state = ? ORDER BY started_at", COMMIT_UNKNOWN);
    }

    /** Korisnik je pregledao servis: pažnja premještanja nestaje ({@link #COMMIT_UNKNOWN} ostaje). */
    public void dismiss(String service) {
        update("UPDATE move_run SET state = ? WHERE service = ? AND state IN (?, ?)", DISMISSED, service, FAILED,
                INTERRUPTED);
    }

    /**
     * Pažnja servisa: zadnje premještanje je prekinuto padom kontrolera ili nije uspjelo ni vratiti stanje. Uspjeh,
     * povratak i odbacivanje je skidaju; pokušaj koji ništa nije promijenio ne skriva raniji neuspjeh. Greška baze se
     * samo bilježi.
     */
    public List<String> attention(String service) {
        return issues(service).stream().map(Attention::message).toList();
    }

    public static final String INTERRUPTED_KIND = "move-interrupted";
    public static final String FAILED_KIND = "move-failed";
    /** Stanje commita premještanja nepoznato; nema „Pregledano“, nego „Riješeno ručno“ kad se ne razriješi samo. */
    public static final String UNKNOWN_KIND = "move-commit-unknown";
    /** Usklađivanje nakon pada se ponavlja (remote nije pročitan); nema „Pregledano“. */
    public static final String RECONCILE_KIND = "move-reconcile-pending";
    /** Cilj se gasi čim Caddy ruta ide na izvor; nema „Pregledano“. */
    public static final String TARGET_DOWN_KIND = "move-target-down-pending";

    /** Kao {@link #attention(String)}, s vrstom ({@link #INTERRUPTED_KIND}, {@link #FAILED_KIND}) i težinom. */
    public List<Attention> issues(String service) {
        try {
            List<Run> rows = query("SELECT " + COLUMNS + " FROM move_run WHERE service = ? ORDER BY started_at DESC,"
                    + " rowid DESC LIMIT 50", service);
            // nerazriješen commit je uvijek prvi, bez obzira na kasnije pokušaje
            for (Run r : rows) {
                String extra = r.detail() == null || r.detail().isBlank() ? "" : ": " + r.detail();
                if (COMMIT_UNKNOWN.equals(r.state())) {
                    return List.of(new Attention(UNKNOWN_KIND, "error", "Premještanje " + r.source() + " na "
                            + r.target() + ": stanje commita nije poznato. Servis se ne primjenjuje i njegova Caddy"
                            + " ruta ostaje na " + r.source() + " dok se stanje ne razriješi (ponavlja se automatski)."
                            + " Ako se ne razriješi samo, provjeri da servis radi samo na jednom nodeu i da git to"
                            + " kaže (Povijest), pa potvrdi „Riješeno ručno“ u Postavkama" + extra));
                }
                if (RECONCILE.equals(r.state())) {
                    return List.of(new Attention(RECONCILE_KIND, "warn", "Premještanje " + r.source() + " na "
                            + r.target() + " prekinuto; usklađivanje čeka dostupan remote (ponavlja se automatski)"
                            + extra));
                }
                if (TARGET_DOWN_PENDING.equals(r.state())) {
                    return List.of(new Attention(TARGET_DOWN_KIND, "error", "Premještanje " + r.source() + " na "
                            + r.target() + " je vraćeno, ali Caddy ruta još ide na " + r.target() + ": servis radi na"
                            + " oba noda dok se Caddy ne primijeni, a tada se " + r.target() + " gasi automatski"
                            + extra));
                }
            }
            for (Run r : rows) {
                switch (r.state()) {
                    case OK, ROLLED_BACK, DISMISSED -> {
                        return List.of();
                    }
                    case INTERRUPTED, FAILED -> {
                        String what = INTERRUPTED.equals(r.state()) ? "Premještanje prekinuto usred posla"
                                : "Premještanje nije uspjelo i povratak nije uspio; servis možda ne radi";
                        boolean failed = FAILED.equals(r.state());
                        return List.of(new Attention(failed ? FAILED_KIND : INTERRUPTED_KIND, failed ? "error" : "warn",
                                what + " (" + r.source() + " na " + r.target() + ", faza " + r.phase() + ")"
                                + (r.detail() == null || r.detail().isBlank() ? "" : ": " + r.detail())));
                    }
                    default -> {
                        // aborted ili running: dalje prema starijima
                    }
                }
            }
            return List.of();
        } catch (RuntimeException e) {
            LOG.warnf("Čitanje move_run za %s nije uspjelo: %s", service, e.getMessage());
            return List.of();
        }
    }

    private List<Run> query(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            List<Run> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Run(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje move_run nije uspjelo", e);
        }
    }

    private void update(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis move_run nije uspio", e);
        }
    }
}
