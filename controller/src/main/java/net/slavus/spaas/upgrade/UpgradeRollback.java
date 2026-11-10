package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import net.slavus.spaas.backup.BackupPlanner;
import net.slavus.spaas.backup.BackupScript;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreRollback;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.CommitTrailers;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import org.jboss.logging.Logger;

/**
 * „Vrati na stanje prije“ iz Povijesti (spec 11, 12, 17): commit s trailerom {@code Spaas-Backup} vraća se na stanje
 * prije sebe. Kasniji commitovi servisa time se poništavaju (GUI ih navodi prije potvrde), a novo stanje je novi
 * commit {@code <svc>: vraćeno na stanje prije <short>} s trailerom {@code Spaas-Backup} sigurnosne snimke.
 *
 * <p>Odbija se kad snimke nema (ili nije uspjela), kad je servis u međuvremenu premješten na drugi node (tada samo
 * ručno, kroz karticu Backup), kad servis nije usklađen ili node ne radi ono što je u gitu.
 *
 * <p>Načini:
 * <ul>
 *   <li>{@value RollbackPlan#KEPT_DIR}: commit je nova glavna verzija Postgresa, a stari direktorij podataka iz
 *       {@code kept_dir} još postoji (isti inode). Posao drži {@link NodeOps} i {@link ServiceBusy}: sigurnosna snimka,
 *       {@code stop}, trajan upis ({@link KeptDirs#RUNNING}) pa dva preimenovanja (trenutni u
 *       {@code _old/<dir>.<nova>-rollback-<ts>}, stari na mjesto), compose roditelja, {@code up -d}, zdravlje, commit
 *       (compose i {@code app.yml} roditelja; {@code .env} ostaje trenutni). Neuspjeh prije commita vraća direktorije i
 *       trenutni compose.</li>
 *   <li>{@value RollbackPlan#RESTORE}: inače {@link RestoreService} (preko postojećeg, opseg {@code all}). Kad snimka
 *       ima drugu glavnu verziju Postgresa nego servis sada, dump se nikad ne vraća u trenutni direktorij i image: nakon
 *       zaustavljanja trenutni direktorij ide u {@code _old/} (trajan upis), na mjesto dolazi prazni, a na node compose
 *       snimke (stari image i stari mount) ({@link RestoreRollback.DataLayout}).</li>
 * </ul>
 */
@ApplicationScoped
public class UpgradeRollback {

    static final String BUSY_REASON = "vraćanje na stanje prije u tijeku";
    /** Razlog upisa direktorija koji je povratak stavio na stranu (rok {@value #KEEP_DAYS} dana). */
    static final String REASON = "rollback";
    static final int KEEP_DAYS = 7;
    static final int LOG_LIMIT = 500;
    static final int INODE_MISMATCH_EXIT = 6;
    static final Duration SHORT = Duration.ofMinutes(2);
    static final Duration STOP = Duration.ofMinutes(10);
    static final Duration MOVE = Duration.ofMinutes(5);
    private static final Pattern COMMIT_ID = Pattern.compile("^[0-9a-f]{7,40}$");
    private static final Pattern KEPT_TS = Pattern.compile("^\\d{8}-\\d{6}$");
    private static final Pattern INODE = Pattern.compile("^\\d+:\\d+$");
    private static final Pattern OWNER = Pattern.compile("^\\d+(:\\d+)?$");
    private static final Logger LOG = Logger.getLogger(UpgradeRollback.class);

    /** Postgres kontejner čija se glavna verzija razlikuje između stanja prije commita i sada. */
    record PgChange(String container, String dataDir, String currentTag, String parentTag) {}

    /** Provjeren zahtjev (bez noda). {@code kept} je upis starog direktorija (način kept-dir) ili null. */
    private record Resolved(CommitInfo commit, String svc, ServiceSpec spec, String base, String snapshotTs,
            byte[] parentCompose, ServiceSpec parentSpec, byte[] currentCompose, boolean envChanged,
            List<CommitInfo> later, PgChange pg, KeptDirs.Entry kept) {

        String method() {
            return kept != null ? RollbackPlan.KEPT_DIR : RollbackPlan.RESTORE;
        }

        String shortId() {
            return commit.shortId();
        }

        String message() {
            return svc + ": vraćeno na stanje prije " + shortId();
        }

        String title() {
            return "Vraćanje servisa " + svc + " na stanje prije " + shortId();
        }

        String cmd() {
            return ComposeCmd.of(base, svc);
        }

        String svcDir() {
            return base + "/" + svc;
        }

        String composePath() {
            return svcDir() + "/compose.yml";
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final NodeOps nodeOps;
    private final ServiceBusy busy;
    private final BackupStatusService backups;
    private final RestoreService restore;
    private final ChangeService changes;
    private final KeptDirs kept;
    private final PostgresMajorUpgrade pgMajor;
    private final Function<String, Optional<String>> syncProblem;
    private final ServiceDeployer deployer;
    private final Clock clock;
    /** Čekanja prije svakog pokušaja vraćanja direktorija (nova SSH veza); testovi ih skraćuju. */
    volatile List<Duration> reconnectDelays = List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15));

    @Inject
    public UpgradeRollback(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            BackupStatusService backups, RestoreService restore, ChangeService changes, KeptDirs kept,
            PostgresMajorUpgrade pgMajor, UpgradeService upgrades) {
        this(git, executors, jobs, nodeOps, busy, backups, restore, changes, kept, pgMajor, upgrades::syncProblem,
                new ServiceDeployer(), Clock.systemUTC());
    }

    /**
     * {@code busy} i {@code nodeOps} moraju biti isti kao u ChangeService i watcheru; {@code syncProblem}: zašto
     * node ne radi ono što je u gitu (drift, „Samo commitaj“, primjena s remotea koja čeka), ili prazno.
     */
    public UpgradeRollback(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            BackupStatusService backups, RestoreService restore, ChangeService changes, KeptDirs kept,
            PostgresMajorUpgrade pgMajor, Function<String, Optional<String>> syncProblem, ServiceDeployer deployer,
            Clock clock) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.backups = backups;
        this.restore = restore;
        this.changes = changes;
        this.kept = kept;
        this.pgMajor = pgMajor;
        this.syncProblem = syncProblem;
        this.deployer = deployer;
        this.clock = clock;
    }

    // ---- pregled ----

    /**
     * Pregled bez ikakve promjene. Za način {@code restore} provjerava i snimku na nodeu ili u offsite repozitoriju
     * ({@link RestoreService#plan}).
     *
     * @throws ValidationException ROLLBACK_NO_BACKUP, ROLLBACK_SNAPSHOT_MISSING, ROLLBACK_NODE_CHANGED,
     *         ROLLBACK_UNSUPPORTED, SERVICE_UNMANAGED
     * @throws NotFoundException commit ne postoji među zadnjih {@value #LOG_LIMIT} commitova
     */
    public RollbackPlan plan(String commit) {
        Resolved r = RepoLock.run(() -> resolve(commit, ClusterState.load(git)));
        List<String> steps = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        warnings.add("Promjene podataka nakon " + r.snapshotTs() + " (snimka prije " + r.shortId() + ") se gube."
                + " Prije povratka radi se sigurnosna snimka trenutnog stanja, pa se i to može vratiti.");
        if (!r.later().isEmpty()) {
            warnings.add("Povratak poništava i " + r.later().size() + (r.later().size() == 1 ? " kasniji commit"
                    : " kasnijih commitova") + " servisa " + r.svc() + " (popis ispod).");
        }
        syncProblem.apply(r.svc()).ifPresent(p -> warnings.add(p + " Povratak se do tada odbija."));
        if (RollbackPlan.KEPT_DIR.equals(r.method())) {
            keptDirSteps(r, steps);
            if (r.envChanged()) {
                warnings.add(".env se od tada promijenio i ostaje trenutni (vraćaju se compose.yml i app.yml).");
            }
        } else {
            RestorePlan p = restore.plan(r.svc(), r.snapshotTs(), RestorePlan.ALL, RestorePlan.INPLACE, null);
            if (r.pg() != null) {
                steps.add("Postgres " + r.pg().container() + " u snimci je " + r.pg().parentTag() + ", a sada "
                        + r.pg().currentTag() + ": nakon zaustavljanja _data/" + r.pg().dataDir() + " se preimenuje u "
                        + "_old/" + r.pg().dataDir() + "." + PostgresMajorUpgrade.major(r.pg().currentTag())
                        + "-rollback-<ts> (čuva se " + KEEP_DAYS + " dana), a dump se vraća u prazni direktorij sa"
                        + " starim imageom i mountom");
            }
            if (p != null) {
                steps.addAll(p.steps());
                // u načinu zamjene direktorija dump se ne vraća u trenutni image
                p.warnings().stream().filter(w -> r.pg() == null || !w.startsWith("Image baze ")).forEach(warnings::add);
            }
            if (r.pg() != null) {
                steps.add("Ako vraćanje ne uspije prije commita: trenutni direktorij natrag u _data/" + r.pg().dataDir()
                        + ", trenutni compose.yml i pokretanje");
            }
        }
        return new RollbackPlan(r.commit().id(), r.svc(), r.snapshotTs(), r.method(), r.later(), steps, warnings);
    }

    private static void keptDirSteps(Resolved r, List<String> s) {
        PgChange pg = r.pg();
        String data = "_data/" + pg.dataDir();
        s.add("Provjera da compose.yml na nodeu odgovara gitu i da je " + r.kept().path() + " upisani stari direktorij"
                + " (isti inode, isti mount kao _data)");
        s.add("Sigurnosna snimka trenutnog stanja servisa " + r.svc() + " (način full-stop)");
        s.add("Zaustavljanje servisa " + r.svc());
        s.add(data + " (Postgres " + pg.currentTag() + ") se preimenuje u _old/" + pg.dataDir() + "."
                + PostgresMajorUpgrade.major(pg.currentTag()) + "-rollback-<ts> (čuva se " + KEEP_DAYS + " dana)");
        s.add(r.kept().path() + " (Postgres " + pg.parentTag() + ") se vraća u " + data);
        s.add("compose.yml i app.yml iz stanja prije " + r.shortId() + ", docker compose up -d i provjera zdravlja");
        s.add("Commit „" + r.message() + "“ s vezom na sigurnosnu snimku");
        s.add("Ako bilo što prije commita ne uspije: direktoriji natrag, trenutni compose.yml i pokretanje");
    }

    // ---- pokretanje ----

    /**
     * Provjerava zahtjev i potvrdu ({@code confirmName} mora biti ime servisa) i pokreće posao; vraća id posla.
     *
     * @throws ValidationException CONFIRM_MISMATCH, SERVICE_NOT_IN_SYNC i kodovi iz {@link #plan}
     * @throws ServiceBusyException servis je zauzet drugim poslom
     * @throws net.slavus.spaas.node.NodeBusyException na nodeu radi druga operacija
     */
    public String start(String commit, String confirmName, String user) {
        Resolved r = RepoLock.run(() -> resolve(commit, ClusterState.load(git)));
        if (!r.svc().equals(confirmName)) {
            throw invalid("CONFIRM_MISMATCH", "Za povratak upiši ime servisa (" + r.svc() + ")");
        }
        refuseOutOfSync(r.svc());
        if (RollbackPlan.KEPT_DIR.equals(r.method())) {
            return startKeptDir(r, commit, user);
        }
        PgLayout layout = r.pg() == null ? null : new PgLayout(r, KeptDirs.ts(clock.instant()));
        return restore.start(r.svc(), r.snapshotTs(), RestorePlan.ALL, RestorePlan.INPLACE, null, confirmName, user,
                new RestoreRollback(r.title(), r.message(), r.spec().node(), layout));
    }

    private void refuseOutOfSync(String svc) {
        syncProblem.apply(svc).ifPresent(p -> {
            throw invalid("SERVICE_NOT_IN_SYNC", p);
        });
    }

    private String startKeptDir(Resolved first, String commit, String user) {
        String svc = first.svc();
        String node = first.spec().node();
        nodeOps.claimWaiting(node, "vraćanje " + svc + " na stanje prije " + first.shortId());
        boolean claimed = false;
        try {
            if (!busy.claim(svc, BUSY_REASON)) {
                throw new ServiceBusyException(svc, busy.reason(svc).orElse("zauzet"));
            }
            claimed = true;
            // nakon zauzimanja: spremanje koje je bilo u tijeku je gotovo, novo se odbija; provjera iznova
            Resolved r = RepoLock.run(() -> {
                git.fetchAndFastForward();
                return resolve(commit, ClusterState.load(git));
            });
            if (!RollbackPlan.KEPT_DIR.equals(r.method()) || !node.equals(r.spec().node())) {
                throw invalid("ROLLBACK_CHANGED", "Stanje servisa " + svc + " se u međuvremenu promijenilo; otvori"
                        + " pregled povratka ponovno");
            }
            refuseOutOfSync(svc);
            return jobs.start(r.title(), user, job -> {
                try {
                    nodeOps.asOwner(node, () -> busy.asOwner(svc, () -> {
                        new KeptDirRun(job, r, user, KeptDirs.ts(clock.instant())).run();
                        return null;
                    }));
                } finally {
                    busy.release(svc);
                    // nedovršen povratak (trajni upis prije premještanja) drži servis zauzetim
                    pgMajor.guard(svc);
                    nodeOps.release(node);
                }
            });
        } catch (RuntimeException e) {
            if (claimed) busy.release(svc);
            nodeOps.release(node);
            throw e;
        }
    }

    // ---- provjere ----

    private Resolved resolve(String commitId, ClusterState state) {
        if (commitId == null || !COMMIT_ID.matcher(commitId).matches()) {
            throw new IllegalArgumentException("Neispravan identifikator commita: " + commitId);
        }
        CommitInfo c = git.log(LOG_LIMIT, null).stream().filter(x -> x.id().startsWith(commitId)).findFirst()
                .orElseThrow(() -> new NotFoundException("Commit ne postoji (ili nije među zadnjih " + LOG_LIMIT
                        + "): " + commitId));
        String svc = c.service();
        if (c.backupTs() == null || svc == null) {
            throw invalid("ROLLBACK_NO_BACKUP", "Commit " + c.shortId() + " nema snimku prije promjene"
                    + " (Spaas-Backup); vrati ga ručno kroz karticu Backup servisa");
        }
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) throw new ServiceNotFoundException(svc);
        if (!spec.isManaged()) {
            throw invalid("SERVICE_UNMANAGED", "Servis " + svc + " je preuzet i nije usklađen; povratak nije moguć");
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) throw new IllegalArgumentException("Node ne postoji u nodes/: " + spec.node());
        String wanted = normalizeTs(c.backupTs());
        String snapshotTs = backups.snapshots(svc).stream()
                .filter(s -> wanted.equals(normalizeTs(s.ts())) && "ok".equals(s.status()))
                .map(BackupStatusService.Snapshot::ts).findFirst()
                .orElseThrow(() -> invalid("ROLLBACK_SNAPSHOT_MISSING", "Snimka " + c.backupTs() + " servisa " + svc
                        + " ne postoji (obrisana retencijom) ili nije uspjela; povratak nije moguć"));
        String parent = c.id() + "^";
        byte[] parentApp = git.readAt(parent, RepoPaths.appYml(svc)).orElse(null);
        byte[] parentCompose = git.readAt(parent, RepoPaths.composeYml(svc)).orElse(null);
        if (parentApp == null || parentCompose == null) {
            throw invalid("ROLLBACK_UNSUPPORTED", "Prije commita " + c.shortId() + " servis " + svc + " nije postojao"
                    + " u gitu");
        }
        ServiceSpec parentSpec;
        try {
            parentSpec = RepoYaml.read(parentApp, ServiceSpec.class);
        } catch (RuntimeException e) {
            throw invalid("ROLLBACK_UNSUPPORTED", "app.yml prije commita " + c.shortId() + " se ne može pročitati");
        }
        if (!spec.node().equals(parentSpec.node())) {
            throw invalid("ROLLBACK_NODE_CHANGED", "Servis " + svc + " je od snimke premješten (bio je na nodeu "
                    + parentSpec.node() + ", sada je na " + spec.node() + "); vrati snimku ručno kroz karticu Backup");
        }
        List<CommitInfo> history = git.log(LOG_LIMIT, RepoPaths.serviceDir(svc));
        int at = -1;
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i).id().equals(c.id())) {
                at = i;
                break;
            }
        }
        if (at < 0) {
            throw invalid("ROLLBACK_UNSUPPORTED", "Commit " + c.shortId() + " nije među zadnjih " + LOG_LIMIT
                    + " commitova servisa " + svc);
        }
        List<CommitInfo> later = history.subList(0, at);
        byte[] current = state.compose(svc);
        if (current == null) throw invalid("ROLLBACK_UNSUPPORTED", "Servis " + svc + " nema compose.yml u gitu");
        PgChange pg = pgChange(parentCompose, current);
        String base = basePath(node, state.cluster());
        KeptDirs.Entry keptEntry = null;
        CommitInfo.UpgradeInfo u = c.upgrade();
        if (pg != null && u != null && u.pgMajor() && u.container().equals(pg.container())) {
            keptEntry = keptDir(svc, spec.node(), base, pg, c).orElse(null);
        }
        byte[] parentEnv = git.readAt(parent, RepoPaths.envAge(svc)).orElse(null);
        byte[] env = git.read(RepoPaths.envAge(svc)).orElse(null);
        return new Resolved(c, svc, spec, base, snapshotTs, parentCompose, parentSpec, current,
                !Arrays.equals(parentEnv, env), later, pg, keptEntry);
    }

    /**
     * Postgres kontejner koji je i prije commita i sada u composeu, s drugom glavnom verzijom; null kad ga nema.
     * Takav kontejner mora imati isti direktorij podataka ({@link PostgresMajorUpgrade#dataDir}) u oba composea, i
     * smije biti samo jedan.
     */
    static PgChange pgChange(byte[] parentCompose, byte[] currentCompose) {
        ComposeFile p;
        ComposeFile c;
        try {
            p = ComposeFile.parse(parentCompose);
            c = ComposeFile.parse(currentCompose);
            p.containers();
            c.containers();
        } catch (RuntimeException e) {
            throw invalid("ROLLBACK_UNSUPPORTED", "compose.yml se ne može pročitati: " + e.getMessage());
        }
        List<PgChange> out = new ArrayList<>();
        for (String k : c.containers()) {
            if (!p.containers().contains(k)) continue;
            String now = tag(c.image(k));
            String was = tag(p.image(k));
            if (now == null || was == null) continue;
            if (!PostgresMajorUpgrade.applies(c, k, now, was) && !PostgresMajorUpgrade.applies(p, k, was, now)) continue;
            String dir = PostgresMajorUpgrade.dataDir(c, k).orElse(null);
            if (dir == null || !dir.equals(PostgresMajorUpgrade.dataDir(p, k).orElse(null))) {
                throw invalid("ROLLBACK_UNSUPPORTED", "Postgres " + k + " je prije bio " + was + ", a sada je " + now
                        + ", ali direktorij podataka nije isti jedan ./_data/<ime> u oba stanja; vrati ručno");
            }
            out.add(new PgChange(k, dir, now, was));
        }
        if (out.size() > 1) {
            throw invalid("ROLLBACK_UNSUPPORTED", "Više Postgres kontejnera mijenja glavnu verziju; vrati ručno");
        }
        return out.isEmpty() ? null : out.getFirst();
    }

    private static String tag(String image) {
        try {
            return image == null ? null : ImageRef.parse(image).tag();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Stari direktorij nove glavne verzije iz {@code kept_dir}: {@code <base>/<svc>/_old/<dir>.<stara>-<ts>} s
     * razlogom {@link PostgresMajorUpgrade#REASON}, bez problema, s inodeom i rokom koji nije prošao; od više njih
     * najnoviji koji nije mlađi od commita.
     */
    private Optional<KeptDirs.Entry> keptDir(String svc, String node, String base, PgChange pg, CommitInfo c) {
        String prefix = base + "/" + svc + "/_old/" + pg.dataDir() + "." + PostgresMajorUpgrade.major(pg.parentTag())
                + "-";
        String latest = KeptDirs.ts(c.time());
        LocalDate today = kept.today();
        return kept.list(svc).stream()
                .filter(e -> e.node().equals(node) && e.path().startsWith(prefix)
                        && KEPT_TS.matcher(e.path().substring(prefix.length())).matches()
                        && e.path().substring(prefix.length()).compareTo(latest) <= 0
                        && PostgresMajorUpgrade.REASON.equals(e.reason()) && e.problem() == null
                        && e.inode() != null && INODE.matcher(e.inode()).matches() && !e.until().isBefore(today)
                        && KeptDirs.allowed(base, svc, e.path()))
                .max(Comparator.comparing(KeptDirs.Entry::path));
    }

    /** {@code 2026-11-10T09:00:00Z}, {@code 2026-11-10T09:00:00.123Z} i {@code 20261110T090000Z} su isto vrijeme. */
    static String normalizeTs(String ts) {
        return ts == null ? "" : ts.replaceAll("\\.\\d+", "").replace("-", "").replace(":", "");
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    private static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    // ---- način kept-dir ----

    /** Jedan posao povratka na stari direktorij podataka (vidi opis klase). */
    private final class KeptDirRun {
        final Job job;
        final Resolved r;
        final String user;
        final String data;
        final String aside;
        final String keptPath;
        final String keptInode;
        final String marker;
        String curInode;
        String safetyTs;
        boolean safetyAttempted;
        boolean stopped;
        boolean recorded;
        boolean committed;

        KeptDirRun(Job job, Resolved r, String user, String ts) {
            this.job = job;
            this.r = r;
            this.user = user;
            this.data = r.svcDir() + "/_data/" + r.pg().dataDir();
            this.aside = r.svcDir() + "/_old/" + r.pg().dataDir() + "." + PostgresMajorUpgrade.major(r.pg().currentTag())
                    + "-rollback-" + ts;
            this.keptPath = r.kept().path();
            this.keptInode = r.kept().inode();
            this.marker = "/backups/" + r.svc() + "/" + BackupScript.RESTORE_MARKER;
        }

        void run() {
            String svc = r.svc();
            String cmd = r.cmd();
            try (NodeExecutor ex = executors.forNode(r.spec().node())) {
                try {
                    // 0. node radi ono što je u gitu; stari direktorij je onaj upisani
                    JobStep s = job.step("Stanje servisa na nodeu");
                    byte[] onNode = ex.read(r.composePath()).orElse(null);
                    if (onNode == null || !Arrays.equals(onNode, r.currentCompose())) {
                        fail(s, "SERVICE_NOT_IN_SYNC: compose.yml na nodeu " + (onNode == null ? "ne postoji"
                                : "se razlikuje od gita") + "; najprije uskladi servis. Ništa nije promijenjeno.");
                    }
                    ExecResult pre = ex.exec(preflight(r.svcDir(), r.pg().dataDir(), aside, keptPath), SHORT);
                    String[] f = pre.stdout().strip().split("\\s+");
                    if (!pre.ok() || f.length != 2 || !INODE.matcher(f[0]).matches() || !INODE.matcher(f[1]).matches()) {
                        fail(s, "Direktoriji podataka: " + (pre.ok() ? "neočekivan izlaz " + pre.stdout().strip()
                                : tail(pre)) + ". Ništa nije promijenjeno.");
                    }
                    if (!f[1].equals(keptInode)) {
                        fail(s, keptPath + " nije upisani stari direktorij (inode " + f[1] + ", upisan " + keptInode
                                + "). Ništa nije promijenjeno.");
                    }
                    curInode = f[0];
                    s.ok(data + " " + curInode + ", " + keptPath + " " + keptInode);

                    // 1. oznaka za raspored backupa i sigurnosna snimka (zaobilazi oznaku)
                    s = job.step("Oznaka vraćanja za raspored backupa");
                    ExecResult mr = inNode(ex, "mkdir -p -- " + quote("/backups/" + svc) + " && touch -- "
                            + quote(marker));
                    if (!mr.ok()) fail(s, "Oznaka nije zapisana: " + tail(mr));
                    s.ok(marker);
                    safetyAttempted = true;
                    job.log("Sigurnosna snimka trenutnog stanja (full-stop)");
                    safetyTs = backups.runSafety(ex, job, svc, BackupPlanner.FULL_STOP);
                    job.log("Sigurnosna snimka: " + safetyTs);

                    // 2. zaustavljanje
                    s = job.step("Zaustavljanje servisa " + svc);
                    stopped = true;
                    exec(ex, s, RegistryPull.bounded(STOP, cmd + " stop"), STOP.plusMinutes(1), "stop");
                    s.ok("");

                    // 3. trajan upis prije premještanja: nakon pada servis ostaje zauzet, a pažnja navodi oba direktorija
                    s = job.step("Trenutni direktorij podataka u _old/");
                    try {
                        kept.keep(svc, r.spec().node(), aside, KeptDirs.RUNNING, KeptDirs.NEVER, curInode);
                        kept.keep(svc, r.spec().node(), keptPath, KeptDirs.RUNNING, KeptDirs.NEVER, keptInode);
                    } catch (RuntimeException e) {
                        fail(s, "Upis direktorija nije uspio, podaci se ne premještaju: " + message(e));
                    }
                    recorded = true;
                    ExecResult mv = ex.exec(putAside(data, aside, curInode), MOVE);
                    if (!mv.ok()) fail(s, moveError(mv));
                    s.ok(data + " → " + aside);

                    // 4. stari direktorij na mjesto
                    s = job.step("Stari direktorij podataka natrag");
                    mv = ex.exec(bringIn(keptPath, data, keptInode), MOVE);
                    if (!mv.ok()) fail(s, moveError(mv));
                    s.ok(keptPath + " → " + data);

                    // 5. compose roditelja, pokretanje i zdravlje
                    s = job.step("compose.yml iz stanja prije " + r.shortId() + " i pokretanje");
                    ex.write(r.composePath(), r.parentCompose(), "0644");
                    exec(ex, s, RegistryPull.bounded(UpgradeService.TIMEOUT, cmd + " up -d"),
                            UpgradeService.TIMEOUT.plusMinutes(1), "up -d");
                    DeployResult d = deployer.waitReady(ex, cmd, ComposeFile.parse(r.parentCompose()).containers());
                    if (!d.ok()) fail(s, d.error());
                    s.ok("svi kontejneri rade (" + r.pg().container() + " " + r.pg().parentTag() + ")");

                    // 6. commit (compose i app.yml roditelja) kroz ChangeService, uz trailer sigurnosne snimke
                    s = job.step("Commit");
                    String commit = commit(s);
                    s.ok(commit);

                    // 7. stari direktorij je opet u _data; trenutni se čuva do roka
                    keepAfter();
                    job.log("Vraćeno na stanje prije " + r.shortId() + ", commit " + commit + ". Direktorij " + aside
                            + " čuva se do " + kept.today().plusDays(KEEP_DAYS) + ".");
                } catch (RuntimeException e) {
                    if (stopped && !committed) undo();
                    throw e;
                } finally {
                    removeMarker(ex);
                }
            } finally {
                if (safetyAttempted) {
                    try {
                        backups.sync(svc);
                    } catch (RuntimeException e) {
                        LOG.warnf("Sinkronizacija stanja backupa %s nije uspjela: %s", svc, e.getMessage());
                    }
                }
            }
        }

        private String commit(JobStep s) {
            String head = RepoLock.run(() -> {
                git.fetchAndFastForward();
                return git.head();
            });
            ServiceSpec p = r.parentSpec();
            ServiceSpec spec = new ServiceSpec(p.name(), r.spec().node(), p.labels(), p.domain(), p.expose(),
                    p.hostPort(), p.backup(), p.admins(), r.spec().adoption(), p.l4());
            Map<String, String> trailers = safetyTs == null ? Map.of() : Map.of(CommitTrailers.BACKUP, safetyTs);
            ChangeResult cr;
            try {
                cr = busy.asOwner(r.svc(), () -> changes.save(new ChangeRequest(r.svc(), r.parentCompose(), spec,
                        null, r.message(), true, head, user, false, false, null, trailers)));
            } catch (RuntimeException e) {
                fail(s, "Commit nije uspio: " + message(e));
                throw e;
            }
            committed = true;
            if (!cr.applied()) {
                // podaci i compose na nodeu su već stanje prije; ne vraća se ništa
                keepAfter();
                fail(s, "Commit " + cr.commit() + " je pushan, ali primjena nije uspjela: " + cr.applyError());
            }
            return cr.commit();
        }

        private void keepAfter() {
            try {
                kept.forget(r.spec().node(), keptPath);
                kept.keep(r.svc(), r.spec().node(), aside, REASON, kept.today().plusDays(KEEP_DAYS));
            } catch (RuntimeException e) {
                job.log("Upis " + aside + " za čišćenje nije uspio (ostaje dok se ne ukloni ručno): " + message(e));
            }
        }

        /**
         * Neuspjeh prije commita: preko nove veze (uz ponovne pokušaje) stari direktorij natrag u {@code _old/},
         * trenutni na mjesto, trenutni compose i pokretanje. Ravna se po inodeima na nodeu, pa se smije ponoviti. Ne
         * baca; kad ne uspije, upisi {@link KeptDirs#RUNNING} ostaju (servis ostaje zauzet, pažnja navodi direktorije).
         */
        private void undo() {
            JobStep s = job.step("Povratak na trenutno stanje");
            String problem = "nema pokušaja";
            for (Duration wait : reconnectDelays) {
                sleep(wait);
                try (NodeExecutor ex = executors.forNode(r.spec().node())) {
                    ExecResult stop = ex.exec(RegistryPull.bounded(STOP, r.cmd() + " stop"), STOP.plusMinutes(1));
                    if (!stop.ok()) {
                        problem = "stop nije uspio: " + tail(stop);
                        continue;
                    }
                    if (recorded) {
                        ExecResult back = ex.exec(undoKept(data, aside, curInode, keptPath, keptInode), MOVE);
                        if (!back.ok()) {
                            problem = "direktoriji nisu vraćeni (" + tail(back) + ")";
                            break;
                        }
                    }
                    ex.write(r.composePath(), r.currentCompose(), "0644");
                    ExecResult up = ex.exec(RegistryPull.bounded(UpgradeService.TIMEOUT, r.cmd() + " up -d --pull"
                            + " never"), UpgradeService.TIMEOUT.plusMinutes(1));
                    if (!up.ok()) {
                        problem = "up -d nije uspio: " + tail(up);
                        break;
                    }
                    if (recorded) forgetRunning();
                    DeployResult d = deployer.waitReady(ex, r.cmd(), ComposeFile.parse(r.currentCompose()).containers());
                    if (!d.ok()) {
                        s.fail("Direktoriji su vraćeni, ali servis nije zdrav: " + d.error());
                        return;
                    }
                    s.ok("servis radi kao prije povratka (" + r.pg().container() + " " + r.pg().currentTag() + ")");
                    return;
                } catch (RuntimeException e) {
                    problem = "veza s nodeom: " + message(e);
                    job.log("Povratak: " + problem);
                }
            }
            s.fail("Povratak na trenutno stanje nije uspio: " + problem);
            job.log("Servis " + r.svc() + " možda ne radi. Trenutni podaci: " + aside + " ili " + data
                    + "; stari podaci: " + keptPath + " ili " + data + ". Ništa se ne briše automatski; servis ostaje"
                    + " zauzet dok se pažnja ne odbaci.");
        }

        /** Direktoriji su opet gdje su bili prije posla: upis trenutnog se briše, stari dobiva prijašnji razlog i rok. */
        private void forgetRunning() {
            try {
                kept.forget(r.spec().node(), aside);
                kept.keep(r.svc(), r.spec().node(), keptPath, r.kept().reason(), r.kept().until(), keptInode);
            } catch (RuntimeException e) {
                job.log("Upisi direktorija nisu vraćeni (" + message(e) + "); provjeri pažnju servisa");
            }
        }

        private void removeMarker(NodeExecutor ex) {
            try {
                ExecResult m = inNode(ex, "rm -f -- " + quote(marker));
                if (!m.ok()) job.log("Brisanje oznake " + marker + " nije uspjelo: " + tail(m));
            } catch (RuntimeException e) {
                job.log("Brisanje oznake " + marker + " nije uspjelo: " + message(e));
            }
        }
    }

    // ---- način restore sa zamjenom direktorija (druga glavna verzija Postgresa u snimci) ----

    /** {@link RestoreRollback.DataLayout} za {@link RestoreService}: vidi opis klase. */
    final class PgLayout implements RestoreRollback.DataLayout {
        final Resolved r;
        final String ts;
        final String data;
        final String aside;
        final String failedDir;
        String curInode;
        byte[] nodeCompose;
        byte[] snapshotCompose;
        boolean recorded;

        PgLayout(Resolved r, String ts) {
            this.r = r;
            this.ts = ts;
            PgChange pg = r.pg();
            this.data = r.svcDir() + "/_data/" + pg.dataDir();
            this.aside = r.svcDir() + "/_old/" + pg.dataDir() + "." + PostgresMajorUpgrade.major(pg.currentTag())
                    + "-rollback-" + ts;
            this.failedDir = r.svcDir() + "/_old/" + pg.dataDir() + "." + PostgresMajorUpgrade.major(pg.parentTag())
                    + "-failed-rollback-" + ts;
        }

        @Override
        public void prepare(NodeExecutor ex, Job job, byte[] snapCompose) {
            PgChange pg = r.pg();
            JobStep s = job.step("Prazni direktorij podataka za Postgres " + pg.parentTag());
            ComposeFile sc;
            try {
                sc = ComposeFile.parse(snapCompose);
            } catch (RuntimeException e) {
                throw failed(s, "compose.yml snimke se ne može pročitati: " + e.getMessage());
            }
            String snapTag = sc.containers().contains(pg.container()) ? tag(sc.image(pg.container())) : null;
            if (snapTag == null || PostgresMajorUpgrade.major(snapTag) != PostgresMajorUpgrade.major(pg.parentTag())
                    || !pg.dataDir().equals(PostgresMajorUpgrade.dataDir(sc, pg.container()).orElse(null))) {
                throw failed(s, "Snimka nema očekivani Postgres " + pg.container() + " " + pg.parentTag() + " s"
                        + " direktorijem _data/" + pg.dataDir() + "; ništa nije premješteno");
            }
            snapshotCompose = snapCompose;
            nodeCompose = ex.read(r.composePath()).orElse(null);
            if (nodeCompose == null) throw failed(s, "compose.yml na nodeu ne postoji; ništa nije premješteno");
            ExecResult pre = ex.exec(preflight(r.svcDir(), pg.dataDir(), aside, null), SHORT);
            String out = pre.stdout().strip();
            if (!pre.ok() || !INODE.matcher(out).matches()) {
                throw failed(s, "Direktorij podataka " + data + ": " + (pre.ok() ? "neočekivan izlaz " + out
                        : tail(pre)) + "; ništa nije premješteno");
            }
            curInode = out;
            try {
                kept.keep(r.svc(), r.spec().node(), aside, KeptDirs.RUNNING, KeptDirs.NEVER, curInode);
            } catch (RuntimeException e) {
                throw failed(s, "Upis direktorija nije uspio, podaci se ne premještaju: " + message(e));
            }
            recorded = true;
            String owner = sc.labels(pg.container()).get(ServiceDeployer.OWNER_LABEL);
            ExecResult mv = ex.exec(putAside(data, aside, curInode) + "; " + mkEmpty(data, owner != null
                    && OWNER.matcher(owner).matches() ? owner : null, aside), MOVE);
            if (!mv.ok()) throw failed(s, moveError(mv));
            ex.write(r.composePath(), snapCompose, "0644");
            s.ok(data + " → " + aside + "; prazni " + data + " i compose.yml snimke");
        }

        @Override
        public void awaitInitialized(NodeExecutor ex, Job job, List<String> live) {
            PgChange pg = r.pg();
            if (!live.contains(pg.container())) return;
            JobStep s = job.step("Inicijalizacija Postgresa " + pg.parentTag());
            PostgresMajorUpgrade.Context c = new PostgresMajorUpgrade.Context(ex, job, r.base(), r.svc(),
                    pg.container(), pg.dataDir(), pg.currentTag(), pg.parentTag(), snapshotCompose, nodeCompose,
                    r.spec().node(), ts);
            pgMajor.waitInitialized(c, s);
            String target = PostgresMajorUpgrade.mountTarget(snapshotCompose, pg.container());
            String dir;
            try {
                dir = PostgresMajorUpgrade.clusterInfo(ex, r.cmd(), pg.container()).dataDirectory();
            } catch (IllegalStateException e) {
                throw failed(s, e.getMessage());
            }
            if (!PostgresMajorUpgrade.under(dir, target)) {
                throw failed(s, "data_directory " + dir + " nije ispod mounta " + target + " (PGDATA iz .env?)");
            }
            s.ok(pg.container() + " radi (" + dir + ")");
        }

        @Override
        public void done(Job job) {
            try {
                kept.keep(r.svc(), r.spec().node(), aside, REASON, kept.today().plusDays(KEEP_DAYS));
                job.log("Prijašnji direktorij podataka " + aside + " čuva se do " + kept.today().plusDays(KEEP_DAYS));
            } catch (RuntimeException e) {
                job.log("Upis " + aside + " za čišćenje nije uspio (ostaje dok se ne ukloni ručno): " + message(e));
            }
        }

        @Override
        public boolean undo(NodeExecutor first, Job job) {
            JobStep s = job.step("Povratak trenutnog direktorija podataka");
            String problem = "nema pokušaja";
            boolean useFirst = true;
            for (Duration wait : reconnectDelays) {
                sleep(wait);
                NodeExecutor fresh = null;
                try {
                    NodeExecutor ex = useFirst ? first : (fresh = executors.forNode(r.spec().node()));
                    useFirst = false;
                    ExecResult stop = ex.exec(RegistryPull.bounded(STOP, r.cmd() + " stop"), STOP.plusMinutes(1));
                    if (!stop.ok()) {
                        problem = "stop nije uspio: " + tail(stop);
                        continue;
                    }
                    boolean failedKept = false;
                    if (recorded) {
                        ExecResult back = ex.exec(undoLayout(data, aside, curInode, failedDir), MOVE);
                        if (!back.ok()) {
                            problem = "trenutni direktorij nije vraćen (" + tail(back) + ")";
                            break;
                        }
                        failedKept = back.stdout().contains("FAILED_KEPT");
                    }
                    if (nodeCompose != null) ex.write(r.composePath(), nodeCompose, "0644");
                    ExecResult up = ex.exec(RegistryPull.bounded(UpgradeService.TIMEOUT, r.cmd() + " up -d --pull"
                            + " never"), UpgradeService.TIMEOUT.plusMinutes(1));
                    if (!up.ok()) {
                        problem = "up -d nije uspio: " + tail(up);
                        break;
                    }
                    if (recorded) {
                        try {
                            kept.forget(r.spec().node(), aside);
                            if (failedKept) {
                                kept.keep(r.svc(), r.spec().node(), failedDir, REASON, kept.today().plusDays(KEEP_DAYS));
                            }
                        } catch (RuntimeException e) {
                            job.log("Upisi direktorija nisu ažurirani (" + message(e) + "); provjeri pažnju servisa");
                        }
                    }
                    s.ok("servis radi s trenutnim podacima (" + r.pg().container() + " " + r.pg().currentTag() + ")"
                            + (failedKept ? "; djelomično vraćeni direktorij je u " + failedDir + " (čuva se " + KEEP_DAYS
                                    + " dana)" : ""));
                    return true;
                } catch (RuntimeException e) {
                    problem = "veza s nodeom: " + message(e);
                    job.log("Povratak: " + problem);
                } finally {
                    if (fresh != null) fresh.close();
                }
            }
            s.fail("Povratak trenutnog direktorija nije uspio: " + problem);
            job.log("Servis " + r.svc() + " možda ne radi. Trenutni podaci: " + aside + " ili " + data + ". Ništa se ne"
                    + " briše automatski; servis ostaje zauzet dok se pažnja ne odbaci.");
            return false;
        }

        @Override
        public void released() {
            pgMajor.guard(r.svc());
        }
    }

    // ---- skripte (na hostu noda, POSIX sh; preimenovanje bez kopiranja s provjerom inodea) ----

    private static String inodeOf(String quoted) {
        return "\"$(stat -c %d:%i -- " + quoted + ")\"";
    }

    private static String mountOf(String quoted) {
        return "\"$(df -P -- " + quoted + " | awk 'NR==2{print $6}')\"";
    }

    /**
     * Prije ikakve promjene: {@code _data/<dir>} postoji, nije simbolička veza (ni dio putanje) ni mount, na istom je
     * uređaju i mountu kao {@code _old/} (preimenovanje, ne kopija), {@code aside} ne postoji; uz {@code keptPath} i
     * on postoji kao pravi direktorij u {@code _old/} na istom uređaju. Ispisuje {@code dev:inode} podataka (i starog
     * direktorija).
     */
    static String preflight(String svcDir, String dataDir, String aside, String keptPath) {
        String d = quote(svcDir + "/_data/" + dataDir);
        String sd = quote(svcDir);
        String old = quote(svcDir + "/_old");
        String a = quote(aside);
        StringBuilder sb = new StringBuilder()
                .append("if [ -L ").append(d).append(" ] || [ ! -d ").append(d).append(" ]; then echo 'direktorij")
                .append(" podataka ne postoji ili je simbolička veza' >&2; exit 5; fi; ")
                .append("r=\"$(readlink -f -- ").append(sd).append(")\"; if [ \"$(readlink -f -- ").append(d)
                .append(")\" != \"$r\"/_data/").append(quote(dataDir)).append(" ]; then echo 'putanja prolazi kroz")
                .append(" simboličku vezu' >&2; exit 5; fi; ")
                .append("mkdir -p -- ").append(old).append(" || exit 1; ")
                .append("if [ -L ").append(old).append(" ] || [ ! -d ").append(old).append(" ]; then echo '_old nije")
                .append(" direktorij' >&2; exit 4; fi; ")
                .append("if [ -e ").append(a).append(" ] || [ -L ").append(a).append(" ]; then echo 'cilj već")
                .append(" postoji' >&2; exit 4; fi; ")
                .append("if [ \"$(stat -c %d -- ").append(d).append(")\" != \"$(stat -c %d -- ").append(old)
                .append(")\" ] || [ ").append(mountOf(d)).append(" != ").append(mountOf(old)).append(" ] || [ ")
                .append(mountOf(d)).append(" = \"$(readlink -f -- ").append(d).append(")\" ]; then echo 'direktorij")
                .append(" podataka nije na istom mountu kao _old (ili je sam mount); preimenovanje bi kopiralo' >&2;")
                .append(" exit 3; fi; ");
        if (keptPath != null) {
            String k = quote(keptPath);
            String name = keptPath.substring(keptPath.lastIndexOf('/') + 1);
            sb.append("if [ -L ").append(k).append(" ] || [ ! -d ").append(k).append(" ]; then echo 'stari")
                    .append(" direktorij ne postoji ili je simbolička veza' >&2; exit 7; fi; ")
                    .append("if [ \"$(readlink -f -- ").append(k).append(")\" != \"$r\"/_old/").append(quote(name))
                    .append(" ]; then echo 'putanja starog direktorija prolazi kroz simboličku vezu' >&2; exit 5; fi; ")
                    .append("if [ \"$(stat -c %d -- ").append(k).append(")\" != \"$(stat -c %d -- ").append(d)
                    .append(")\" ]; then echo 'stari direktorij nije na istom uređaju' >&2; exit 3; fi; ")
                    .append("echo ").append(inodeOf(d)).append(" ").append(inodeOf(k));
        } else {
            sb.append("echo ").append(inodeOf(d));
        }
        return sb.toString();
    }

    /** {@code data} (s upisanim {@code inode}) se preimenuje u {@code aside}; nakon toga {@code aside} ima isti inode. */
    static String putAside(String data, String aside, String inode) {
        String d = quote(data);
        String a = quote(aside);
        String exp = quote(inode);
        return PostgresMajorUpgrade.RENAME_FN
                + "if [ -L " + d + " ] || [ -e " + a + " ] || [ -L " + a + " ]; then echo 'direktorij se promijenio'"
                + " >&2; exit 4; fi; "
                + "if [ ! -d " + d + " ] || [ " + inodeOf(d) + " != " + exp + " ]; then echo 'direktorij podataka"
                + " nije onaj provjereni' >&2; exit " + INODE_MISMATCH_EXIT + "; fi; "
                + "rn " + d + " " + a + " || exit 1; "
                + "if [ -L " + a + " ] || [ " + inodeOf(a) + " != " + exp + " ]; then echo 'cilj nema isti inode"
                + " (kopija umjesto preimenovanja)' >&2; exit " + INODE_MISMATCH_EXIT + "; fi";
    }

    /** Novi prazni {@code data} (0700) s vlasnikom {@code owner} ({@code spaas.owner}), inače vlasnikom {@code aside}. */
    static String mkEmpty(String data, String owner, String aside) {
        String d = quote(data);
        return "mkdir -m 700 -- " + d + " && " + (owner != null ? "chown " + owner + " -- " + d
                : "chown \"$(stat -c %u:%g -- " + quote(aside) + ")\" -- " + d);
    }

    /** Stari direktorij {@code src} (upisani {@code inode}) na mjesto {@code data}, koje mora biti prazno mjesto. */
    static String bringIn(String src, String data, String inode) {
        String s = quote(src);
        String d = quote(data);
        String exp = quote(inode);
        return PostgresMajorUpgrade.RENAME_FN
                + "if [ -L " + s + " ] || [ -e " + d + " ] || [ -L " + d + " ]; then echo 'na mjestu podataka nešto"
                + " postoji ili je stari direktorij simbolička veza' >&2; exit 4; fi; "
                + "if [ ! -d " + s + " ] || [ " + inodeOf(s) + " != " + exp + " ]; then echo 'stari direktorij nije"
                + " onaj upisani' >&2; exit " + INODE_MISMATCH_EXIT + "; fi; "
                + "rn " + s + " " + d + " || exit 1; "
                + "if [ " + inodeOf(d) + " != " + exp + " ]; then echo 'vraćeni direktorij nema upisani inode' >&2;"
                + " exit " + INODE_MISMATCH_EXIT + "; fi";
    }

    /**
     * Povratak načina kept-dir, smije se ponoviti: ako je u {@code data} već trenutni direktorij ({@code cur}), ništa;
     * inače stari ({@code keptInode}) iz {@code data} natrag u {@code keptPath} (ako je ondje), pa {@code aside}
     * (mora imati {@code cur}) na mjesto. Ništa se ne briše ni ne prepisuje.
     */
    static String undoKept(String data, String aside, String cur, String keptPath, String keptInode) {
        String d = quote(data);
        String a = quote(aside);
        String k = quote(keptPath);
        String c = quote(cur);
        return PostgresMajorUpgrade.RENAME_FN
                + "if [ -L " + d + " ] || [ -L " + a + " ] || [ -L " + k + " ]; then echo 'simbolička veza' >&2;"
                + " exit 5; fi; "
                + "if [ -e " + d + " ] && [ " + inodeOf(d) + " = " + c + " ]; then :; else "
                + "if [ -e " + d + " ]; then if [ " + inodeOf(d) + " = " + quote(keptInode) + " ] && [ ! -e " + k
                + " ]; then rn " + d + " " + k + " || exit 1; else echo 'u _data je nepoznat direktorij' >&2; exit "
                + INODE_MISMATCH_EXIT + "; fi; fi; "
                + "if [ ! -d " + a + " ] || [ " + inodeOf(a) + " != " + c + " ]; then echo 'trenutni direktorij nije u"
                + " _old' >&2; exit 7; fi; "
                + "rn " + a + " " + d + " || exit 1; fi; "
                + "if [ " + inodeOf(d) + " != " + c + " ]; then echo 'vraćeni direktorij nema upisani inode' >&2; exit "
                + INODE_MISMATCH_EXIT + "; fi";
    }

    /**
     * Povratak zamjene direktorija, smije se ponoviti: ako je u {@code data} već trenutni ({@code cur}), ništa; inače
     * djelomično vraćeni iz {@code data} ide u {@code failed}, a {@code aside} (mora imati {@code cur}) na mjesto.
     * Ispisuje {@code FAILED_KEPT} kad {@code failed} postoji.
     */
    static String undoLayout(String data, String aside, String cur, String failed) {
        String d = quote(data);
        String a = quote(aside);
        String f = quote(failed);
        String c = quote(cur);
        return PostgresMajorUpgrade.RENAME_FN
                + "if [ -L " + d + " ] || [ -L " + a + " ] || [ -L " + f + " ]; then echo 'simbolička veza' >&2;"
                + " exit 5; fi; "
                + "if [ -e " + d + " ] && [ " + inodeOf(d) + " = " + c + " ]; then :; else "
                + "if [ -e " + d + " ]; then if [ -e " + f + " ]; then echo 'cilj već postoji: " + failed + "' >&2;"
                + " exit 4; fi; rn " + d + " " + f + " || exit 1; fi; "
                + "if [ ! -d " + a + " ] || [ " + inodeOf(a) + " != " + c + " ]; then echo 'trenutni direktorij nije u"
                + " _old' >&2; exit 7; fi; "
                + "rn " + a + " " + d + " || exit 1; fi; "
                + "if [ " + inodeOf(d) + " != " + c + " ]; then echo 'vraćeni direktorij nema upisani inode' >&2; exit "
                + INODE_MISMATCH_EXIT + "; fi; "
                + "if [ -e " + f + " ]; then echo FAILED_KEPT; fi";
    }

    // ---- pomoćno ----

    private static String moveError(ExecResult mv) {
        return (mv.exitCode() == INODE_MISMATCH_EXIT ? "Premještanje nije bilo preimenovanje ili direktorij nije onaj"
                + " upisani (inode); " : "Premještanje nije uspjelo: ") + tail(mv);
    }

    private static ExecResult inNode(NodeExecutor ex, String script) {
        return ex.exec("docker exec " + UpgradeService.NODE_PROJECT + " bash -c " + quote(script), SHORT);
    }

    private static void exec(NodeExecutor ex, JobStep s, String command, Duration timeout, String what) {
        ExecResult r = ex.exec(command, timeout);
        if (!r.ok()) fail(s, what + " nije uspio: " + tail(r));
    }

    private static void fail(JobStep s, String msg) {
        throw failed(s, msg);
    }

    private static IllegalStateException failed(JobStep s, String msg) {
        s.fail(msg);
        return new UpgradeService.StepFailed(msg);
    }

    private static void sleep(Duration d) {
        if (d.isZero()) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String tail(ExecResult r) {
        String out = r.stderr().isBlank() ? r.stdout().strip() : r.stderr().strip();
        if (out.isEmpty()) return "izlaz " + r.exitCode();
        String[] lines = out.split("\n");
        String last = lines[lines.length - 1].strip();
        return last.length() <= 300 ? last : last.substring(0, 300) + "…";
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
