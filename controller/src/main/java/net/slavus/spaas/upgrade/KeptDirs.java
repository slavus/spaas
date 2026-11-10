package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import org.jboss.logging.Logger;

/**
 * Tablica {@code kept_dir}: direktoriji koje je spaas sam napravio na nodeu i čuva do roka (Postgres prije nove glavne
 * verzije, dump nadogradnje, izvorni direktorij premještenog servisa). Briše ih samo {@link #purgeExpired}, i to samo
 * kad je rok prošao, putanja odgovara strogom uzorku ({@link #allowed}), node je slobodan ({@link NodeOps#tryClaim};
 * zauzet se preskače do sljedećeg dana), a na nodeu ni putanja ni ijedan njezin dio nije simbolička veza. Upis koji
 * ne prođe provjeru ostaje u tablici s problemom i daje pažnju servisa {@value #ATTENTION_KIND}.
 */
@ApplicationScoped
public class KeptDirs {

    public static final String ATTENTION_KIND = "kept-dir-invalid";
    static final int SYMLINK_EXIT = 5;
    static final String INVALID = "putanja ne odgovara uzorku direktorija koje spaas čuva";
    static final String SYMLINK = "putanja je ili prolazi kroz simboličku vezu";
    private static final Pattern NAME = Pattern.compile("^[a-z0-9_.-]+$");
    private static final Pattern TS = Pattern.compile("^\\d{8}-\\d{6}$");
    private static final java.time.format.DateTimeFormatter TS_FORMAT = java.time.format.DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneOffset.UTC);
    private static final Pattern BASE = Pattern.compile("^(/[A-Za-z0-9_.-]+)+$");
    private static final Logger LOG = Logger.getLogger(KeptDirs.class);

    /** Jedan upis; {@code problem} je null dok čišćenje nije odbilo putanju. */
    public record Entry(long id, String service, String node, String path, String reason, LocalDate until,
            String problem) {}

    private final DataSource ds;
    private final GitStore git;
    private final NodeExecutors executors;
    private final NodeOps nodeOps;
    private final Clock clock;

    @Inject
    public KeptDirs(DataSource ds, GitStore git, NodeExecutors executors, NodeOps nodeOps) {
        this(ds, git, executors, nodeOps, Clock.systemUTC());
    }

    public KeptDirs(DataSource ds, GitStore git, NodeExecutors executors, NodeOps nodeOps, Clock clock) {
        this.ds = ds;
        this.git = git;
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.clock = clock;
    }

    /**
     * Oznaka {@code <ts>} u imenima direktorija koje čuva ova klasa ({@code yyyyMMdd-HHmmss}, UTC): samo znamenke i
     * crtica, pa prolazi i uzorak imena u {@code _old/}.
     */
    public static String ts(java.time.Instant at) {
        return TS_FORMAT.format(at);
    }

    /** Danas (UTC) po satu ove klase. */
    public LocalDate today() {
        return LocalDate.now(clock.withZone(java.time.ZoneOffset.UTC));
    }

    /** Upisuje (ili produžuje) direktorij {@code path} na nodeu do {@code until}; problem se briše. */
    public void keep(String svc, String node, String path, String reason, LocalDate until) {
        update("INSERT INTO kept_dir (service, node, path, reason, keep_until, created_at) VALUES (?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT (node, path) DO UPDATE SET service = excluded.service, reason = excluded.reason,"
                + " keep_until = excluded.keep_until, problem = NULL",
                svc, node, path, reason, until.toString(), clock.instant().toString());
    }

    /** Upisi servisa, najstariji prvi. */
    public List<Entry> list(String svc) {
        return query("SELECT id, service, node, path, reason, keep_until, problem FROM kept_dir WHERE service = ?"
                + " ORDER BY id", svc);
    }

    /** Pažnja servisa: upisi koje čišćenje nije smjelo obrisati. Greška baze se samo bilježi. */
    public List<String> attention(String svc) {
        try {
            List<String> out = new ArrayList<>();
            for (Entry e : list(svc)) {
                if (e.problem() != null) {
                    out.add("Stari direktorij " + e.path() + " na nodeu " + e.node() + " nije obrisan: " + e.problem()
                            + "; provjeri ga i ukloni ručno");
                }
            }
            return out;
        } catch (RuntimeException e) {
            LOG.warnf("Čitanje kept_dir za %s nije uspjelo: %s", svc, e.getMessage());
            return List.of();
        }
    }

    /**
     * Putanja je jedna od onih koje spaas sam stvara: {@code <base>/<svc>/_old/<ime>},
     * {@code <base>/.spaas-moved/<svc>-<ts>} ili {@code /backups/<svc>/upgrade-<ts>}; {@code <ime>} je
     * {@code [a-z0-9_.-]+} bez {@code ..}, a {@code <ts>} iz {@link #ts}.
     */
    public static boolean allowed(String base, String svc, String path) {
        if (base == null || svc == null || path == null || !ServiceName.isValid(svc) || !BASE.matcher(base).matches()
                || base.contains("/./") || base.contains("/../") || base.endsWith("/.") || base.endsWith("/..")) {
            return false;
        }
        String old = base + "/" + svc + "/_old/";
        if (path.startsWith(old)) {
            String name = path.substring(old.length());
            return NAME.matcher(name).matches() && !name.contains("..") && !name.equals(".");
        }
        String moved = base + "/.spaas-moved/" + svc + "-";
        if (path.startsWith(moved)) return TS.matcher(path.substring(moved.length())).matches();
        String upgrade = "/backups/" + svc + "/upgrade-";
        if (path.startsWith(upgrade)) return TS.matcher(path.substring(upgrade.length())).matches();
        return false;
    }

    /** Svaki dan u 04:30: briše upise kojima je rok prošao (vidi opis klase). */
    @Scheduled(cron = "0 30 4 * * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void purgeExpired() {
        try {
            purge();
        } catch (RuntimeException e) {
            LOG.warn("Čišćenje starih direktorija nije uspjelo", e);
        }
    }

    /** Jedno čišćenje; vraća broj obrisanih upisa. */
    public int purge() {
        List<Entry> due = query("SELECT id, service, node, path, reason, keep_until, problem FROM kept_dir"
                + " WHERE keep_until < ? AND problem IS NULL ORDER BY id", today().toString());
        if (due.isEmpty()) return 0;
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        Map<String, List<Entry>> byNode = new LinkedHashMap<>();
        for (Entry e : due) byNode.computeIfAbsent(e.node(), n -> new ArrayList<>()).add(e);
        int removed = 0;
        for (var n : byNode.entrySet()) {
            NodeConfig node = state.nodes().get(n.getKey());
            if (node == null) {
                // node više nije u repou: ne zna se bazna putanja, upis ostaje
                n.getValue().forEach(e -> problem(e, "node " + e.node() + " više ne postoji u repou"));
                continue;
            }
            String base = basePath(node, state.cluster());
            List<Entry> valid = new ArrayList<>();
            for (Entry e : n.getValue()) {
                if (allowed(base, e.service(), e.path())) valid.add(e);
                else problem(e, INVALID);
            }
            if (valid.isEmpty()) continue;
            if (!nodeOps.tryClaim(n.getKey(), "čišćenje starih direktorija")) {
                LOG.infof("Node %s je zauzet; stari direktoriji se brišu sutra", n.getKey());
                continue;
            }
            try (NodeExecutor ex = executors.forNode(n.getKey())) {
                for (Entry e : valid) {
                    ExecResult r = ex.exec(removeScript(root(base, e.path()), e.path()), Duration.ofMinutes(30));
                    if (r.ok()) {
                        update("DELETE FROM kept_dir WHERE id = ?", Long.toString(e.id()));
                        removed++;
                        LOG.infof("Obrisan stari direktorij %s na nodeu %s (%s)", e.path(), e.node(), e.reason());
                    } else if (r.exitCode() == SYMLINK_EXIT) {
                        problem(e, SYMLINK);
                    } else {
                        LOG.warnf("Brisanje %s na nodeu %s nije uspjelo (pokušava se sutra): %s", e.path(), e.node(),
                                r.stderr().strip());
                    }
                }
            } catch (RuntimeException ex) {
                LOG.warnf("Čišćenje starih direktorija na nodeu %s nije uspjelo (pokušava se sutra): %s", n.getKey(),
                        ex.getMessage());
            } finally {
                nodeOps.release(n.getKey());
            }
        }
        return removed;
    }

    /** Korijen putanje koju je {@link #allowed} prihvatio: {@code /backups} ili bazna putanja noda. */
    static String root(String base, String path) {
        return path.startsWith("/backups/") ? "/backups" : base;
    }

    /**
     * Briše {@code path} samo ako ni on ni ijedan njegov dio ispod {@code root} nije simbolička veza
     * ({@code test ! -L} i {@code readlink -f} putanje jednak razriješenom korijenu s ostatkom putanje; sam korijen
     * smije biti na simboličkoj vezi, npr. {@code /services} na drugom disku). Nepostojeća putanja nije greška. Ne
     * prelazi na drugi datotečni sustav.
     */
    static String removeScript(String root, String path) {
        String p = quote(path);
        String rest = path.substring(root.length());
        return "if [ -L " + p + " ]; then echo 'simbolička veza' >&2; exit " + SYMLINK_EXIT + "; fi; "
                + "if [ ! -e " + p + " ]; then exit 0; fi; "
                + "r=\"$(readlink -f -- " + quote(root) + ")\" && [ -n \"$r\" ] || exit 1; "
                + "if [ \"$(readlink -f -- " + p + ")\" != \"$r\"" + quote(rest) + " ]; then echo 'putanja prolazi"
                + " kroz simboličku vezu' >&2; exit " + SYMLINK_EXIT + "; fi; "
                + "test ! -L " + p + " && rm -rf --one-file-system -- " + p;
    }

    private void problem(Entry e, String why) {
        LOG.warnf("Stari direktorij %s na nodeu %s se ne briše: %s", e.path(), e.node(), why);
        update("UPDATE kept_dir SET problem = ? WHERE id = ?", why, Long.toString(e.id()));
    }

    private static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    private List<Entry> query(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            List<Entry> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Entry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), LocalDate.parse(rs.getString(6)), rs.getString(7)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje kept_dir nije uspjelo", e);
        }
    }

    private void update(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis kept_dir nije uspio", e);
        }
    }
}
