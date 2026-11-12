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
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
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

    /**
     * Jedan upis; {@code problem} je null dok čišćenje nije odbilo putanju. {@code role} i {@code expect} (V19) te
     * {@code op} (V24) nemaju backfill: stariji redovi (samo razvojne baze) vrijede kao stari podaci s vlastitim inodeom,
     * bez oznake posla (ne usklađuju se po commitu).
     */
    public record Entry(long id, String service, String node, String path, String reason, LocalDate until,
            String problem, String inode, String role, String expect) {

        /** Uloga; bez upisane uloge {@link #ROLE_OLD}. */
        public String roleOrDefault() {
            return role == null ? ROLE_OLD : role;
        }

        /** Inodeovi koji u {@code _data/<dir>} znače da je posao riješen; bez upisa samo vlastiti. */
        public List<String> expected() {
            if (expect == null || expect.isBlank()) return inode == null ? List.of() : List.of(inode);
            return List.of(expect.split(","));
        }
    }

    /** Stari podaci (prije nove glavne verzije ili prije povratka). */
    public static final String ROLE_OLD = "old-data";
    /** Trenutni (najnoviji) podaci koje je povratak stavio na stranu. */
    public static final String ROLE_CURRENT = "current-data";
    /** Dump nadogradnje. */
    public static final String ROLE_DUMP = "dump";

    private static final String COLUMNS = "id, service, node, path, reason, keep_until, problem, inode, role, expect";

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
        // trajni čuvar: servis s upisima RUNNING je zauzet i kad ga kontroler nije uspio zauzeti u memoriji (npr. greška
        // baze pri pokretanju); greška čitanja znači „zauzeto“ (ServiceBusy)
        busy.persistentGuard(svc -> hasRunning(svc) ? GUARD_REASON + "; provjeri pažnju servisa" : null);
    }

    /** Datoteka u {@code /backups/<svc>/} koju skripta backupa poštuje bez roka: dok postoji, backup se preskače. */
    public static final String HOLD_MARKER = net.slavus.spaas.backup.BackupScript.HOLD_MARKER;

    /** Servisi noda s nedovršenim poslom (upis {@link #RUNNING}); restart noda bi ih pokrenuo na praznom direktoriju. */
    public List<String> guardedServices(String node) {
        return query("SELECT " + COLUMNS + " FROM kept_dir WHERE node = ? AND reason = ? ORDER BY id", node, RUNNING)
                .stream().map(Entry::service).distinct().toList();
    }

    /** Oznaka posla nove glavne verzije Postgresa u stupcu {@code op}. */
    public static String pgMajorOp(String ts) {
        return "pg-major:" + ts;
    }

    /**
     * Posao nove glavne verzije Postgresa koji je commitao, a nije stigao dovršiti upise (pad kontrolera, greška baze
     * u {@code keepAfterSuccess}): upisi {@link #RUNNING} s {@code op = pg-major:<ts>} čiji commit (trailer
     * {@code Spaas-UpgradeTs: <ts>}) postoji u lokalnom gitu dobivaju razlog {@code pg-major} i rok
     * {@value PostgresMajorUpgrade#KEEP_DAYS} dana, a servis se pušta kad više nema nedovršenih upisa ({@code svc}
     * null: svi servisi). Vraća broj usklađenih poslova; ne baca.
     */
    public int reconcileCommitted(String svc) {
        return reconcileCommitted(svc, false);
    }

    /**
     * Kao {@link #reconcileCommitted(String)}; uz {@code fetch} najprije dohvaća remote (push s nejasnim ishodom je
     * mogao stići na remote, a lokalna grana je vraćena). Greška dohvata se samo bilježi.
     */
    public int reconcileCommitted(String svc, boolean fetch) {
        int done = 0;
        if (fetch) {
            try {
                if (svc == null ? !running().isEmpty() : hasRunning(svc)) RepoLock.run(git::fetchAndFastForward);
            } catch (RuntimeException e) {
                LOG.warnf("Dohvat remotea za usklađivanje nadogradnje %s nije uspio: %s", svc, e.getMessage());
            }
        }
        try {
            Map<String, String> ops = new LinkedHashMap<>();
            String sql = "SELECT service, op FROM kept_dir WHERE reason = ? AND op LIKE 'pg-major:%'"
                    + (svc == null ? "" : " AND service = ?");
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, RUNNING);
                if (svc != null) ps.setString(2, svc);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) ops.putIfAbsent(rs.getString(2), rs.getString(1));
                }
            }
            for (var e : ops.entrySet()) {
                String op = e.getKey();
                String service = e.getValue();
                String ts = op.substring("pg-major:".length());
                boolean committed = RepoLock.run(() -> git.log(200, net.slavus.spaas.repo.RepoPaths
                        .serviceDir(service))).stream().anyMatch(ci -> ts.equals(ci.upgradeTs()));
                if (!committed) continue;
                update("UPDATE kept_dir SET reason = ?, keep_until = ? WHERE service = ? AND op = ? AND reason = ?",
                        PostgresMajorUpgrade.REASON, today().plusDays(PostgresMajorUpgrade.KEEP_DAYS).toString(),
                        service, op, RUNNING);
                done++;
                LOG.infof("Servis %s: nova glavna verzija Postgresa (%s) je commitana prije pada; stari direktorij i"
                        + " dump čuvaju se %d dana", service, ts, PostgresMajorUpgrade.KEEP_DAYS);
                if (!hasRunning(service)) {
                    if (busy.reason(service).orElse("").startsWith(GUARD_REASON)) busy.release(service);
                    clearHold(service);
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warnf("Usklađivanje commitanih nadogradnji Postgresa nije uspjelo: %s", e.getMessage());
        }
        return done;
    }

    /** Briše {@code /backups/<svc>/}{@value #HOLD_MARKER} na nodeu servisa (backup opet radi). Ne baca. */
    public void clearHold(String svc) {
        try {
            String node = RepoLock.run(() -> ClusterState.load(git)).services().get(svc).node();
            try (NodeExecutor ex = executors.forNode(node)) {
                ExecResult r = ex.exec("rm -f -- " + quote(backupsOf(svc) + "/" + HOLD_MARKER), Duration.ofMinutes(1));
                if (!r.ok()) LOG.warnf("Oznaka %s servisa %s nije obrisana: %s", HOLD_MARKER, svc, r.stderr().strip());
            }
        } catch (RuntimeException e) {
            LOG.warnf("Oznaka %s servisa %s nije obrisana (backup se preskače dok se ne obriše): %s", HOLD_MARKER, svc,
                    e.getMessage());
        }
    }

    /** Pri pokretanju kontrolera: servisi s nedovršenom novom glavnom verzijom Postgresa ostaju zauzeti. */
    void onStart(@Observes StartupEvent ev) {
        // posao koji je commitao prije pada nije nedovršen: upisi dobivaju rok, servis se ne zauzima
        reconcileCommitted(null, true);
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
     * Posao koji je držao servis predaje ga: s upisima {@link #RUNNING} servis ostaje zauzet razlogom čuvara bez
     * trenutka u kojem je slobodan ({@link ServiceBusy#replace}); bez njih se pušta. Kad se upisi ne mogu pročitati,
     * servis ostaje zauzet (sigurnija strana). Ne baca.
     */
    public void handOver(String svc) {
        // commitan posao čiji završni upis nije uspio (npr. greška baze): ovdje ili pri sljedećem pokretanju
        reconcileCommitted(svc);
        boolean running;
        try {
            running = hasRunning(svc);
        } catch (RuntimeException e) {
            LOG.warnf("Upisi nedovršene nadogradnje %s nisu pročitani (%s); servis ostaje zauzet", svc, e.getMessage());
            running = true;
        }
        if (!running) {
            busy.release(svc);
            clearHold(svc);
        } else if (!busy.replace(svc, GUARD_REASON + "; provjeri pažnju servisa")) {
            busy.claim(svc, GUARD_REASON + "; provjeri pažnju servisa");
        }
    }

    private boolean hasRunning(String svc) {
        return !query("SELECT " + COLUMNS + " FROM kept_dir WHERE service = ? AND reason = ?", svc, RUNNING).isEmpty();
    }

    /**
     * Upisuje direktorij bez roka s problemom (pažnja, nikad se ne briše automatski), npr. putanja na kojoj je
     * direktorij s drugim inodeom.
     */
    public void hold(String svc, String node, String path, String problem) {
        keep(svc, node, path, PostgresMajorUpgrade.REASON, NEVER);
        update("UPDATE kept_dir SET problem = ? WHERE node = ? AND path = ?", problem, node, path);
    }

    /** Ime u {@code _old/}: {@code <dir>.<major>-[<vrsta>-]<ts>}. */
    private static final Pattern OLD_NAME = Pattern.compile("^(.+)\\.\\d+-(?:[a-z]+-)?\\d{8}-\\d{6}$");

    /**
     * Korisnik potvrđuje (ime servisa) da je nedovršen posao riješen. Na nodeu se za svaki upis {@link #RUNNING} s
     * inodeom provjerava da direktorij više ne postoji ili da je upisani direktorij opet u {@code _data/<dir>}; inače
     * {@link PgMajorUnresolvedException} (409) i ništa se ne mijenja. Nakon provjere upisi nepostojećih putanja se
     * brišu, ostali postaju {@link #INTERRUPTED} (bez roka, samo informativna pažnja), a servis se pušta.
     *
     * @throws ValidationException CONFIRM_MISMATCH
     * @throws net.slavus.spaas.change.ServiceBusyException servis drži posao (ne čuvar)
     * @throws net.slavus.spaas.node.NodeBusyException na nodeu radi druga operacija
     */
    public void releasePgMajor(String svc, String confirm) {
        ServiceName.validate(svc);
        if (!svc.equals(confirm)) {
            throw new ValidationException(List.of(new Violation("CONFIRM_MISMATCH", null, "Za potvrdu upiši ime"
                    + " servisa " + svc)));
        }
        // commitan posao (Spaas-UpgradeTs u gitu, i na remoteu nakon pusha nejasnog ishoda) se pušta bez provjere na
        // nodeu
        reconcileCommitted(svc, true);
        List<Entry> running = query("SELECT " + COLUMNS + " FROM kept_dir WHERE service = ? AND reason = ? ORDER BY"
                + " id", svc, RUNNING);
        String reason = busy.reason(svc).orElse("");
        if (running.isEmpty()) {
            if (reason.startsWith(GUARD_REASON)) busy.release(svc);
            return;
        }
        if (reason.isEmpty() && busy.claim(svc, GUARD_REASON + "; provjeri pažnju servisa")) {
            // nedovršeni upisi bez čuvara (npr. greška baze pri pokretanju): nijedan posao ne radi, čuvar preuzima
            reason = GUARD_REASON;
        }
        if (!reason.startsWith(GUARD_REASON)) {
            throw new net.slavus.spaas.change.ServiceBusyException(svc, reason.isEmpty() ? "nadogradnja u tijeku"
                    : reason);
        }
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        Map<Entry, String> verdict = new LinkedHashMap<>();
        Map<String, List<Entry>> byNode = new LinkedHashMap<>();
        for (Entry e : running) byNode.computeIfAbsent(e.node(), n -> new ArrayList<>()).add(e);
        for (var n : byNode.entrySet()) {
            NodeConfig node = state.nodes().get(n.getKey());
            if (node == null) {
                n.getValue().forEach(e -> verdict.put(e, "UNSAFE"));
                continue;
            }
            String base = basePath(node, state.cluster());
            nodeOps.claim(n.getKey(), "provjera nedovršene nadogradnje " + svc);
            try (NodeExecutor ex = executors.forNode(n.getKey())) {
                for (Entry e : n.getValue()) {
                    if (ROLE_DUMP.equals(e.role()) || e.inode() == null && e.path().startsWith("/backups/")) {
                        verdict.put(e, "KEEP");
                        continue;
                    }
                    String data = dataFor(base, svc, e.path());
                    List<String> expected = e.expected();
                    if (data == null || expected.isEmpty()
                            || !expected.stream().allMatch(i -> INODE_PATTERN.matcher(i).matches())) {
                        verdict.put(e, "UNSAFE");
                        continue;
                    }
                    ExecResult r = ex.exec(resolvedScript(e.path(), data, expected), Duration.ofMinutes(1));
                    String out = r.stdout().strip();
                    verdict.put(e, r.ok() && (out.equals("GONE") || out.equals("BACK")) ? out : "UNSAFE");
                }
            } finally {
                nodeOps.release(n.getKey());
            }
        }
        List<String> unsafe = verdict.entrySet().stream().filter(v -> v.getValue().equals("UNSAFE"))
                .map(v -> v.getKey().path()).toList();
        if (!unsafe.isEmpty()) throw new PgMajorUnresolvedException(svc, unsafe);
        verdict.forEach((e, v) -> {
            if (v.equals("GONE")) {
                forget(e.node(), e.path());
            } else if (!e.until().equals(NEVER)) {
                // upis s rokom (stari direktorij nove glavne verzije u povratku kept-dir): prijašnji razlog i rok
                update("UPDATE kept_dir SET reason = ? WHERE id = ?", PostgresMajorUpgrade.REASON,
                        Long.toString(e.id()));
            } else {
                update("UPDATE kept_dir SET reason = ?, keep_until = ? WHERE id = ?", INTERRUPTED, NEVER.toString(),
                        Long.toString(e.id()));
            }
        });
        if (busy.reason(svc).orElse("").startsWith(GUARD_REASON)) busy.release(svc);
        clearHold(svc);
        LOG.infof("Servis %s: nedovršena nadogradnja Postgresa riješena (%s)", svc, verdict.values());
    }

    private static final Pattern INODE_PATTERN = Pattern.compile("^\\d+:\\d+$");

    /** {@code <base>/<svc>/_data/<dir>} za upis {@code <base>/<svc>/_old/<dir>.<major>-…}; null kad ne odgovara. */
    static String dataFor(String base, String svc, String path) {
        String prefix = base + "/" + svc + "/_old/";
        if (!allowed(base, svc, path) || !path.startsWith(prefix)) return null;
        java.util.regex.Matcher m = OLD_NAME.matcher(path.substring(prefix.length()));
        return m.matches() ? base + "/" + svc + "/_data/" + m.group(1) : null;
    }

    /**
     * Na nodeu: {@code GONE} kad {@code path} ne postoji, {@code BACK} kad je u {@code data} direktorij s jednim od
     * očekivanih inodeova ({@code expected}), inače {@code UNSAFE}.
     */
    static String resolvedScript(String path, String data, List<String> expected) {
        String p = quote(path);
        String d = quote(data);
        StringBuilder alts = new StringBuilder();
        for (String i : expected) alts.append(alts.isEmpty() ? "" : "|").append(quote(i));
        return "if [ ! -e " + p + " ] && [ ! -L " + p + " ]; then echo GONE; elif [ -d " + d + " ] && [ ! -L " + d
                + " ]; then case \"$(stat -c %d:%i -- " + d + ")\" in " + alts + ") echo BACK;; *) echo UNSAFE;; esac;"
                + " else echo UNSAFE; fi";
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
        keep(svc, node, path, reason, until, inode, null, null);
    }

    /**
     * Upis s ulogom ({@link #ROLE_OLD}, {@link #ROLE_CURRENT}, {@link #ROLE_DUMP}) i inodeovima koji u
     * {@code _data/<dir>} znače da je nedovršen posao riješen ({@code expect}); null zadržava postojeće.
     */
    public void keep(String svc, String node, String path, String reason, LocalDate until, String inode, String role,
            List<String> expect) {
        keep(svc, node, path, reason, until, inode, role, expect, null);
    }

    /** Kao gore, s oznakom posla {@code op} (npr. {@link #pgMajorOp}); null zadržava postojeću. */
    public void keep(String svc, String node, String path, String reason, LocalDate until, String inode, String role,
            List<String> expect, String op) {
        update("INSERT INTO kept_dir (service, node, path, reason, keep_until, created_at, inode, role, expect, op)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (node, path) DO UPDATE SET service ="
                + " excluded.service, reason = excluded.reason, keep_until = excluded.keep_until, problem = NULL, inode ="
                + " COALESCE(excluded.inode, kept_dir.inode), role = COALESCE(excluded.role, kept_dir.role), expect ="
                + " COALESCE(excluded.expect, kept_dir.expect), op = COALESCE(excluded.op, kept_dir.op)",
                svc, node, path, reason, until.toString(), clock.instant().toString(), inode, role,
                expect == null ? null : String.join(",", expect), op);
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

    /** Ishod {@link #dismissGone}: uklonjeni upisi i putanje koje na nodeu još postoje (ili se nisu mogle provjeriti). */
    public record Dismissed(int removed, List<String> present) {}

    /**
     * Pažnja starog direktorija ({@link #KEPT_DIR_KIND}: prekinuta nova glavna verzija koja se ne briše automatski, ili
     * upis koji čišćenje nije smjelo obrisati) nestaje kad direktorija na nodeu više nema: kontroler to provjerava
     * ({@code test -e}/{@code -L}) i briše samo takve upise. Upisi u tijeku ({@link #RUNNING}) se ne diraju (za njih je
     * {@link #releasePgMajor}). {@code svc} null: svi servisi (čišćenje).
     */
    public Dismissed dismissGone(String svc) {
        List<Entry> entries = svc == null
                ? query("SELECT " + COLUMNS + " FROM kept_dir WHERE reason != ? AND (reason = ? OR problem IS NOT NULL)"
                        + " ORDER BY id", RUNNING, INTERRUPTED)
                : query("SELECT " + COLUMNS + " FROM kept_dir WHERE service = ? AND reason != ? AND (reason = ? OR"
                        + " problem IS NOT NULL) ORDER BY id", svc, RUNNING, INTERRUPTED);
        if (entries.isEmpty()) return new Dismissed(0, List.of());
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        int removed = 0;
        List<String> present = new ArrayList<>();
        Map<String, List<Entry>> byNode = new LinkedHashMap<>();
        for (Entry e : entries) byNode.computeIfAbsent(e.node(), n -> new ArrayList<>()).add(e);
        for (var n : byNode.entrySet()) {
            if (state.nodes().get(n.getKey()) == null) {
                n.getValue().forEach(e -> present.add(e.path() + " (node " + e.node() + " nije u repou)"));
                continue;
            }
            try (NodeExecutor ex = executors.forNode(n.getKey())) {
                for (Entry e : n.getValue()) {
                    ExecResult r = ex.exec("test -e " + quote(e.path()) + " || test -L " + quote(e.path()),
                            Duration.ofSeconds(30));
                    if (r.exitCode() == 1) {
                        update("DELETE FROM kept_dir WHERE id = ?", Long.toString(e.id()));
                        removed++;
                    } else {
                        present.add(e.path() + (r.ok() ? "" : " (provjera nije uspjela)"));
                    }
                }
            } catch (RuntimeException ex) {
                n.getValue().forEach(e -> present.add(e.path() + " (node " + e.node() + " nedostupan)"));
            }
        }
        return new Dismissed(removed, present);
    }

    /** Svi nedovršeni upisi ({@link #RUNNING}), najstariji prvi. */
    public List<Entry> running() {
        return query("SELECT " + COLUMNS + " FROM kept_dir WHERE reason = ? ORDER BY id", RUNNING);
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
        return issues(svc).stream().map(net.slavus.spaas.change.Attention::message).toList();
    }

    /** Vrsta pažnje nedovršene nove glavne verzije Postgresa (pušta je samo {@link #releasePgMajor}). */
    public static final String PG_MAJOR_KIND = "pg-major-unresolved";
    /** Vrsta pažnje starog direktorija koji se ne briše automatski ili nije obrisan. */
    public static final String KEPT_DIR_KIND = "kept-dir";

    /** Kao {@link #attention(String)}, s vrstom ({@link #PG_MAJOR_KIND}, {@link #KEPT_DIR_KIND}) i težinom. */
    public List<net.slavus.spaas.change.Attention> issues(String svc) {
        try {
            List<net.slavus.spaas.change.Attention> out = new ArrayList<>();
            List<Entry> entries = list(svc);
            List<Entry> running = entries.stream().filter(e -> RUNNING.equals(e.reason())).toList();
            if (!running.isEmpty()) {
                List<String> parts = new ArrayList<>();
                for (Entry e : running) {
                    String p = e.path();
                    int i = p.indexOf("/_old/");
                    java.util.regex.Matcher m = i < 0 ? null : OLD_NAME.matcher(p.substring(i + 6));
                    String data = m != null && m.matches() ? p.substring(0, i) + "/_data/" + m.group(1) : null;
                    parts.add(switch (e.roleOrDefault()) {
                        case ROLE_DUMP -> "dump u " + p;
                        case ROLE_CURRENT -> "trenutni podaci u " + (data == null ? "" : data + " ili ") + p;
                        default -> e.path().startsWith("/backups/") ? "dump u " + p
                                : "stari podaci u " + (data == null ? "" : data + " ili ") + p;
                    });
                }
                out.add(new net.slavus.spaas.change.Attention(PG_MAJOR_KIND, "error",
                        "Nova glavna verzija Postgresa ili povratak nije dovršen (posao radi ili je prekinut): "
                        + String.join("; ", parts) + ". Ne pregazi drift i ne primjenjuj promjene dok direktoriji nisu"
                        + " na mjestu; servis se pušta tek potvrdom, kad provjera na nodeu pokaže da je upisani"
                        + " direktorij u _data ili da ga u _old više nema"));
            }
            for (Entry e : entries) {
                if (INTERRUPTED.equals(e.reason()) && e.problem() == null) {
                    out.add(new net.slavus.spaas.change.Attention(KEPT_DIR_KIND, "warn", "Stari direktorij "
                            + e.path() + " na nodeu " + e.node() + " ostaje (ne briše se automatski); ukloni ga ručno"
                            + " kad više ne treba", e.node() + ":" + e.path()));
                }
                if (e.problem() != null) {
                    out.add(new net.slavus.spaas.change.Attention(KEPT_DIR_KIND, "warn", "Stari direktorij "
                            + e.path() + " na nodeu " + e.node() + " nije obrisan: " + e.problem()
                            + "; provjeri ga i ukloni ručno", e.node() + ":" + e.path()));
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
        // lokalne snimke na izvoru premještenog servisa (čišćenje ga preskače dok je servis opet na tom nodeu)
        return path.equals(backupsOf(svc));
    }

    /** {@code /backups/<svc>}: lokalne snimke servisa na nodeu. */
    public static String backupsOf(String svc) {
        return "/backups/" + svc;
    }

    /** Svaki dan u 04:30: briše upise kojima je rok prošao (vidi opis klase). */
    @Scheduled(cron = "0 30 4 * * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void purgeExpired() {
        try {
            purge();
        } catch (RuntimeException e) {
            LOG.warn("Čišćenje starih direktorija nije uspjelo", e);
        }
        try {
            // pažnja za direktorije koje je admin u međuvremenu ručno uklonio
            dismissGone(null);
        } catch (RuntimeException e) {
            LOG.warn("Provjera ručno uklonjenih starih direktorija nije uspjela", e);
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
                ServiceSpec live = state.services().get(e.service());
                if (e.path().equals(backupsOf(e.service())) && live != null && n.getKey().equals(live.node())) {
                    // servis je opet na tom nodeu: /backups/<svc> su opet njegove lokalne snimke
                    forget(e.node(), e.path());
                    continue;
                }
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
                + "n=" + quote(path.substring(path.lastIndexOf('/') + 1)) + "; c=" + quote(svcData.endsWith("/_data")
                        ? svcData.substring(0, svcData.length() - "/_data".length()) + "/compose.yml" : svcData)
                + "; if [ -f \"$c\" ] && grep -q -F -- \"$n\" \"$c\"; then echo \"compose.yml servisa spominje $n\" >&2;"
                + " exit " + IN_USE_EXIT + "; fi; "
                // bez popisa kontejnera (docker ne radi) se ne briše ništa
                + "ids=\"$(docker ps -q)\" || { echo 'popis kontejnera nije pročitan' >&2; exit 1; }; "
                + "m=\"$(printf '%s\\n' \"$ids\" | xargs -r docker inspect -f '{{range .Mounts}}{{println .Source}}{{end}}')\""
                + " || { echo 'mountovi kontejnera nisu pročitani' >&2; exit 1; }; "
                + "for x in $m; do case \"$x\" in \"$rp\"|\"$rp\"/*) echo \"kontejner montira $x\" >&2; exit "
                + IN_USE_EXIT + ";; esac; done; "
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
                            rs.getString(5), LocalDate.parse(rs.getString(6)), rs.getString(7), rs.getString(8),
                            rs.getString(9), rs.getString(10)));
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
