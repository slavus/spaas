package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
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
import net.slavus.spaas.change.ServiceBusy;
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
    public static final String RUNNING_KIND = "pg-major-unfinished";
    /** Razlog upisa prije premještanja podataka: posao nove glavne verzije Postgresa nije dovršen. */
    public static final String RUNNING = "pg-major-running";
    /** Korisnik je odbacio pažnju nedovršenog posla: upis ostaje, bez roka i bez pažnje. */
    public static final String INTERRUPTED = "pg-major-interrupted";
    /** Rok upisa koji se nikad ne briše automatski. */
    public static final LocalDate NEVER = LocalDate.of(9999, 12, 31);
    static final String GUARD_REASON = "nova glavna verzija Postgresa nije dovršena";
    static final int SYMLINK_EXIT = 5;
    static final int IN_USE_EXIT = 8;
    static final String INVALID = "putanja ne odgovara uzorku direktorija koje spaas čuva";
    static final String SYMLINK = "putanja je ili prolazi kroz simboličku vezu";
    static final String IN_USE = "direktorij je u upotrebi (mount kontejnera, simbolička veza iz _data ili mount"
            + " ispod njega)";
    private static final Pattern NAME = Pattern.compile("^[a-z0-9_.-]+$");
    private static final Pattern TS = Pattern.compile("^\\d{8}-\\d{6}$");
    private static final java.time.format.DateTimeFormatter TS_FORMAT = java.time.format.DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneOffset.UTC);
    private static final Pattern BASE = Pattern.compile("^(/[A-Za-z0-9_.-]+)+$");
    private static final Logger LOG = Logger.getLogger(KeptDirs.class);

    /** Jedan upis; {@code problem} je null dok čišćenje nije odbilo putanju. */
    public record Entry(long id, String service, String node, String path, String reason, LocalDate until,
            String problem, String inode) {}

    private static final String COLUMNS = "id, service, node, path, reason, keep_until, problem, inode";

    private final DataSource ds;
    private final GitStore git;
    private final NodeExecutors executors;
    private final NodeOps nodeOps;
    private final ServiceBusy busy;
    private final Clock clock;

    @Inject
    public KeptDirs(DataSource ds, GitStore git, NodeExecutors executors, NodeOps nodeOps, ServiceBusy busy) {
        this(ds, git, executors, nodeOps, busy, Clock.systemUTC());
    }

    /** {@code busy} mora biti isti kao u ChangeService, watcheru i driftu. */
    public KeptDirs(DataSource ds, GitStore git, NodeExecutors executors, NodeOps nodeOps, ServiceBusy busy,
            Clock clock) {
        this.ds = ds;
        this.git = git;
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.clock = clock;
    }

    /** Pri pokretanju kontrolera: servisi s nedovršenom novom glavnom verzijom Postgresa ostaju zauzeti. */
    void onStart(@Observes StartupEvent ev) {
        try {
            for (Entry e : query("SELECT " + COLUMNS + " FROM kept_dir WHERE reason = ? ORDER BY id", RUNNING)) {
                if (guard(e.service())) {
                    LOG.warnf("Servis %s: nova glavna verzija Postgresa nije dovršena (%s); servis ostaje zauzet do"
                            + " odbacivanja pažnje %s", e.service(), e.path(), RUNNING_KIND);
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("Provjera nedovršenih nadogradnji Postgresa nije uspjela", e);
        }
    }

    /**
     * Servis s nedovršenim poslom (upis {@link #RUNNING}) ostaje zauzet ({@link ServiceBusy}), da pregazivanje drifta,
     * primjena ili spremanje ne pokrenu stari image na praznom direktoriju dok su stari podaci u {@code _old/}. Zovi
     * nakon što posao pusti servis. Vraća je li servis zauzet ovim razlogom.
     */
    public boolean guard(String svc) {
        boolean running = query("SELECT " + COLUMNS + " FROM kept_dir WHERE service = ? AND reason = ?", svc, RUNNING)
                .stream().findAny().isPresent();
        return running && (busy.claim(svc, GUARD_REASON + "; provjeri pažnju servisa")
                || busy.reason(svc).orElse("").startsWith(GUARD_REASON));
    }

    /**
     * Korisnik je riješio nedovršen posao (pažnja „nije dovršena“): upisi {@link #RUNNING} postaju
     * {@link #INTERRUPTED} (bez roka, ne brišu se) i servis se pušta. Dok posao radi, ne radi ništa.
     */
    public void dismiss(String svc) {
        if (!busy.reason(svc).orElse("").startsWith(GUARD_REASON)) return;
        update("UPDATE kept_dir SET reason = ?, keep_until = ? WHERE service = ? AND reason = ?", INTERRUPTED,
                NEVER.toString(), svc, RUNNING);
        busy.release(svc);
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
        keep(svc, node, path, reason, until, null);
    }

    /** Kao {@link #keep(String, String, String, String, LocalDate)}, s uređajem i inodeom ({@code dev:ino}). */
    public void keep(String svc, String node, String path, String reason, LocalDate until, String inode) {
        update("INSERT INTO kept_dir (service, node, path, reason, keep_until, created_at, inode) VALUES (?, ?, ?, ?,"
                + " ?, ?, ?) ON CONFLICT (node, path) DO UPDATE SET service = excluded.service, reason ="
                + " excluded.reason, keep_until = excluded.keep_until, problem = NULL, inode = COALESCE(excluded.inode,"
                + " kept_dir.inode)",
                svc, node, path, reason, until.toString(), clock.instant().toString(), inode);
    }

    /** Upis putanje na nodeu. */
    public java.util.Optional<Entry> find(String node, String path) {
        return query("SELECT " + COLUMNS + " FROM kept_dir WHERE node = ? AND path = ?", node, path).stream()
                .findFirst();
    }

    /** Briše upis (direktorij više nije ondje, npr. vraćen na mjesto). */
    public void forget(String node, String path) {
        update("DELETE FROM kept_dir WHERE node = ? AND path = ?", node, path);
    }

    /** Upisi servisa, najstariji prvi. */
    public List<Entry> list(String svc) {
        return query("SELECT " + COLUMNS + " FROM kept_dir WHERE service = ? ORDER BY id", svc);
    }

    /**
     * Pažnja servisa: nedovršena nova glavna verzija Postgresa (gdje su stari podaci i dump) i upisi koje čišćenje
     * nije smjelo obrisati. Greška baze se samo bilježi.
     */
    public List<String> attention(String svc) {
        try {
            List<String> out = new ArrayList<>();
            List<Entry> entries = list(svc);
            List<String> running = entries.stream().filter(e -> RUNNING.equals(e.reason())).map(Entry::path).toList();
            if (!running.isEmpty()) {
                out.add("Nova glavna verzija Postgresa nije dovršena (posao radi ili je prekinut): stari podaci i dump"
                        + " su u " + String.join(", ", running) + ". Ne pregazi drift i ne primjenjuj promjene dok"
                        + " stari direktorij nije vraćen u _data (ili dok nisi provjerio da nova verzija radi s"
                        + " vraćenim podacima); zatim odbaci pažnju");
            }
            for (Entry e : entries) {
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
        List<Entry> due = query("SELECT " + COLUMNS + " FROM kept_dir WHERE keep_until < ? AND problem IS NULL"
                + " AND reason NOT IN (?, ?) ORDER BY id", today().toString(), RUNNING, INTERRUPTED);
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
                    ExecResult r = ex.exec(removeScript(root(base, e.path()), e.path(),
                            base + "/" + e.service() + "/_data"), Duration.ofMinutes(30));
                    if (r.ok()) {
                        update("DELETE FROM kept_dir WHERE id = ?", Long.toString(e.id()));
                        removed++;
                        LOG.infof("Obrisan stari direktorij %s na nodeu %s (%s)", e.path(), e.node(), e.reason());
                    } else if (r.exitCode() == SYMLINK_EXIT) {
                        problem(e, SYMLINK);
                    } else if (r.exitCode() == IN_USE_EXIT) {
                        problem(e, IN_USE);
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
     * Briše {@code path} samo ako:
     * <ul>
     *   <li>ni on ni ijedan njegov dio ispod {@code root} nije simbolička veza ({@code test ! -L} i
     *       {@code readlink -f} putanje jednak razriješenom korijenu s ostatkom putanje; sam korijen smije biti na
     *       simboličkoj vezi, npr. {@code /services} na drugom disku) — inače izlaz {@value #SYMLINK_EXIT};</li>
     *   <li>nije u upotrebi: nijedna simbolička veza u {@code svcData} ({@code <base>/<svc>/_data/*}) ne pokazuje u
     *       njega, nijedan kontejner koji radi ga ne montira i ispod njega nema mounta — inače izlaz
     *       {@value #IN_USE_EXIT}.</li>
     * </ul>
     * Nepostojeća putanja nije greška. Gdje {@code rm} zna {@code --one-file-system} (GNU), koristi ga; inače
     * (BusyBox) štiti ga provjera mountova.
     */
    static String removeScript(String root, String path, String svcData) {
        String p = quote(path);
        String rest = path.substring(root.length());
        return "if [ -L " + p + " ]; then echo 'simbolička veza' >&2; exit " + SYMLINK_EXIT + "; fi; "
                + "if [ ! -e " + p + " ]; then exit 0; fi; "
                + "r=\"$(readlink -f -- " + quote(root) + ")\" && [ -n \"$r\" ] || exit 1; "
                + "rp=\"$r\"" + quote(rest) + "; "
                + "if [ \"$(readlink -f -- " + p + ")\" != \"$rp\" ]; then echo 'putanja prolazi kroz simboličku vezu'"
                + " >&2; exit " + SYMLINK_EXIT + "; fi; "
                + "for x in " + quote(svcData) + "/*; do if [ -L \"$x\" ]; then case \"$(readlink -f -- \"$x\")\" in"
                + " \"$rp\"|\"$rp\"/*) echo \"$x pokazuje u $rp\" >&2; exit " + IN_USE_EXIT + ";; esac; fi; done; "
                + "if command -v docker >/dev/null 2>&1; then m=\"$(docker ps -q | xargs -r docker inspect -f"
                + " '{{range .Mounts}}{{println .Source}}{{end}}')\" || exit 1; for x in $m; do case \"$x\" in"
                + " \"$rp\"|\"$rp\"/*) echo \"kontejner montira $x\" >&2; exit " + IN_USE_EXIT + ";; esac; done; fi; "
                + "if awk -v p=\"$rp\" '$5 == p || index($5, p \"/\") == 1 { f = 1 } END { exit f ? 0 : 1 }'"
                + " /proc/self/mountinfo; then echo 'mount ispod putanje' >&2; exit " + IN_USE_EXIT + "; fi; "
                + "test ! -L " + p + " || exit " + SYMLINK_EXIT + "; "
                + "if rm --help 2>&1 | grep -q one-file-system; then rm -rf --one-file-system -- " + p + "; else rm -rf"
                + " -- " + p + "; fi";
    }

    private void problem(Entry e, String why) {
        LOG.warnf("Stari direktorij %s na nodeu %s se ne briše (pažnja %s): %s", e.path(), e.node(), ATTENTION_KIND,
                why);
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
                            rs.getString(5), LocalDate.parse(rs.getString(6)), rs.getString(7), rs.getString(8)));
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
