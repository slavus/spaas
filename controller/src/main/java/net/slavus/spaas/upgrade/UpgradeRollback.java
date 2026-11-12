package net.slavus.spaas.upgrade;


import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreRollback;
import net.slavus.spaas.backup.RestoreService;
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
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.JobService;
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
    public static final int LOG_LIMIT = 500;
    static final int INODE_MISMATCH_EXIT = DataDirShell.INODE_MISMATCH_EXIT;
    static final Duration SHORT = Duration.ofMinutes(2);
    static final Duration STOP = Duration.ofMinutes(10);
    static final Duration MOVE = Duration.ofMinutes(5);
    private static final Pattern COMMIT_ID = Pattern.compile("^[0-9a-f]{7,40}$");
    private static final Pattern KEPT_TS = Pattern.compile("^\\d{8}-\\d{6}$");
    static final Pattern INODE = Pattern.compile("^\\d+:\\d+$");
    static final Pattern OWNER = Pattern.compile("^\\d+(:\\d+)?$");
    static final Logger LOG = Logger.getLogger(UpgradeRollback.class);

    /** Postgres kontejner čija se glavna verzija razlikuje između stanja prije commita i sada. */
    record PgChange(String container, String dataDir, String currentTag, String parentTag) {}

    /** Provjeren zahtjev (bez noda). {@code kept} je upis starog direktorija (način kept-dir) ili null. */
    record Resolved(CommitInfo commit, String svc, ServiceSpec spec, String base, String snapshotTs,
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

        /**
         * {@code app.yml} roditelja s trenutnim nodeom, stanjem preuzimanja, oznakama, {@code admins}, {@code hostPort}
         * i L4 rutama (kao vraćanje snimke; prava pristupa i javni portovi se povratkom ne vraćaju).
         */
        ServiceSpec rollbackSpec() {
            return UpgradeRollback.rollbackSpec(parentSpec, spec);
        }
    }

    final GitStore git;
    final NodeExecutors executors;
    final JobService jobs;
    final NodeOps nodeOps;
    final ServiceBusy busy;
    final BackupStatusService backups;
    final RestoreService restore;
    final ChangeService changes;
    final KeptDirs kept;
    final PostgresMajorUpgrade pgMajor;
    private final Function<String, Optional<String>> syncProblem;
    final ServiceDeployer deployer;
    final Clock clock;
    /**
     * Dešifriranje .env.age iz povijesti gita (trenutni i umirovljeni ključevi): „.env se promijenio“ se uspoređuje po
     * sadržaju, jer rotacija ključa ili novi recovery ključ mijenjaju šifrat bez promjene sadržaja.
     */
    private final java.util.function.UnaryOperator<byte[]> envDecrypt;
    /** Čekanja prije svakog pokušaja vraćanja direktorija (nova SSH veza); testovi ih skraćuju. */
    volatile List<Duration> reconnectDelays = List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15));

    @Inject
    public UpgradeRollback(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            BackupStatusService backups, RestoreService restore, ChangeService changes, KeptDirs kept,
            PostgresMajorUpgrade pgMajor, UpgradeService upgrades, net.slavus.spaas.secrets.AgeIdentity identity) {
        this(git, executors, jobs, nodeOps, busy, backups, restore, changes, kept, pgMajor, upgrades::syncProblem,
                new ServiceDeployer(), Clock.systemUTC(),
                cipher -> new net.slavus.spaas.secrets.JaggedAgeCrypto().decryptAny(cipher, identity.all()));
    }

    /**
     * {@code busy} i {@code nodeOps} moraju biti isti kao u ChangeService i watcheru; {@code syncProblem}: zašto
     * node ne radi ono što je u gitu (drift, „Samo commitaj“, primjena s remotea koja čeka), ili prazno.
     */
    public UpgradeRollback(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            BackupStatusService backups, RestoreService restore, ChangeService changes, KeptDirs kept,
            PostgresMajorUpgrade pgMajor, Function<String, Optional<String>> syncProblem, ServiceDeployer deployer,
            Clock clock, java.util.function.UnaryOperator<byte[]> envDecrypt) {
        this.envDecrypt = envDecrypt;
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
        String ts = KeptDirs.ts(clock.instant());
        PgDataLayout layout = r.pg() == null ? null : new PgDataLayout(this, r, ts);
        // posao ponovno provjerava node i compose pod RepoLockom nakon zauzimanja (RestoreService.run)
        return restore.start(r.svc(), r.snapshotTs(), RestorePlan.ALL, RestorePlan.INPLACE, null, confirmName, user,
                new RestoreRollback(r.title(), r.message(), r.spec().node(), r.currentCompose(),
                        java.util.Map.of(CommitTrailers.ROLLBACK, ts), layout));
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
            return jobs.start(r.title(), user, svc, job -> {
                try {
                    nodeOps.asOwner(node, () -> busy.asOwner(svc, () -> {
                        new KeptDirRollback(this, job, r, user, KeptDirs.ts(clock.instant())).run();
                        return null;
                    }));
                } finally {
                    // nedovršen povratak (trajni upis prije premještanja) drži servis zauzetim: posao ga predaje
                    // čuvaru bez trenutka u kojem je slobodan
                    pgMajor.handOver(svc);
                    nodeOps.release(node);
                }
            });
        } catch (RuntimeException e) {
            if (claimed) busy.release(svc);
            nodeOps.release(node);
            throw e;
        }
    }

    // ---- usklađivanje nakon pada kontrolera ----

    void onStart(@Observes StartupEvent ev) {
        try {
            reconcile();
        } catch (RuntimeException e) {
            LOG.warn("Usklađivanje nedovršenih povrataka nije uspjelo", e);
        }
    }

    /**
     * Povratak koji je commitao, a kontroler je pao prije završnog upisa: commit s trailerom
     * {@code Spaas-Rollback: <ts>} postoji, a upis {@code _old/...-rollback-<ts>} je još {@link KeptDirs#RUNNING}.
     * Upis trenutnih podataka dobiva rok {@value #KEEP_DAYS} dana, upis starih (sada u {@code _data}) se briše, a čuvar
     * pušta servis kad više nema nedovršenih upisa. Vraća broj dovršenih povrataka.
     */
    public int reconcile() {
        int done = 0;
        java.util.Set<String> touched = new java.util.LinkedHashSet<>();
        for (KeptDirs.Entry e : kept.running()) {
            java.util.regex.Matcher m = ROLLBACK_ASIDE.matcher(e.path());
            if (!KeptDirs.ROLE_CURRENT.equals(e.roleOrDefault()) || !m.find()) continue;
            String ts = m.group(1);
            boolean committed = RepoLock.run(() -> git.log(50, RepoPaths.serviceDir(e.service()))).stream()
                    .anyMatch(c -> ts.equals(c.rollbackTs()));
            if (!committed) continue;
            for (KeptDirs.Entry o : kept.list(e.service())) {
                if (KeptDirs.RUNNING.equals(o.reason()) && KeptDirs.ROLE_OLD.equals(o.roleOrDefault())
                        && o.node().equals(e.node()) && o.expected().equals(e.expected())) {
                    kept.forget(o.node(), o.path());
                }
            }
            kept.keep(e.service(), e.node(), e.path(), REASON, kept.today().plusDays(KEEP_DAYS));
            LOG.infof("Povratak %s (%s) je commitan prije pada kontrolera; %s se čuva %d dana", e.service(), ts,
                    e.path(), KEEP_DAYS);
            touched.add(e.service());
            done++;
        }
        for (String svc : touched) {
            boolean running = kept.list(svc).stream().anyMatch(x -> KeptDirs.RUNNING.equals(x.reason()));
            if (!running && busy.reason(svc).orElse("").startsWith(KeptDirs.GUARD_REASON)) busy.release(svc);
        }
        return done;
    }

    private static final Pattern ROLLBACK_ASIDE = Pattern.compile("-rollback-(\\d{8}-\\d{6})$");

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
        if (keptEntry != null) {
            // način kept-dir commita compose i app.yml roditelja: moraju proći današnja pravila prije ikakve promjene
            ServiceSpec target = rollbackSpec(parentSpec, spec);
            try {
                NodeConfig n = net.slavus.spaas.change.ChangeChecks.preCheck(svc, target, state);
                net.slavus.spaas.change.ChangeChecks.validateCompose(parentCompose, target, state, n);
            } catch (ValidationException e) {
                throw invalid("ROLLBACK_UNSUPPORTED", "Stanje prije " + c.shortId() + " ne prolazi današnja pravila ("
                        + String.join("; ", e.violations().stream().map(Violation::message).toList())
                        + "); vrati ručno");
            }
        }
        byte[] parentEnv = git.readAt(parent, RepoPaths.envAge(svc)).orElse(null);
        byte[] env = git.read(RepoPaths.envAge(svc)).orElse(null);
        return new Resolved(c, svc, spec, base, snapshotTs, parentCompose, parentSpec, current,
                envChanged(parentEnv, env), later, pg, keptEntry);
    }

    /** Po dešifriranom sadržaju; ako se jedan od njih ne može dešifrirati, smatra se promijenjenim (upozorenje). */
    private boolean envChanged(byte[] parentEnv, byte[] env) {
        if (parentEnv == null || env == null || Arrays.equals(parentEnv, env)) return !Arrays.equals(parentEnv, env);
        try {
            return !Arrays.equals(envDecrypt.apply(parentEnv), envDecrypt.apply(env));
        } catch (RuntimeException e) {
            return true;
        }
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

    static String tag(String image) {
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

    /**
     * {@code app.yml} povratka: roditeljev, ali node, stanje preuzimanja, oznake, {@code admins}, {@code hostPort} i L4
     * su trenutni (prava pristupa i portovi na edgeu traže druga prava i povratkom se ne vraćaju).
     */
    static ServiceSpec rollbackSpec(ServiceSpec parent, ServiceSpec current) {
        return new ServiceSpec(parent.name(), current.node(), current.labels(), parent.domain(), parent.expose(),
                current.hostPort(), parent.backup(), current.admins(), current.adoption(), current.l4());
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    private static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

}
