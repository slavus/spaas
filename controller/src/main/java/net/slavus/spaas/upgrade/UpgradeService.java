package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupScript;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.HttpsProbe;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeEdit;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.CommitTrailers;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.repo.TextDiff;
import org.jboss.logging.Logger;

/**
 * Nadogradnja jednog kontejnera na novi tag (spec 12) kao posao: provjera da node radi ono što je u gitu (compose,
 * zdravlje, ID starog imagea, HTTPS), backup prije (u načinu servisa), oznaka za raspored backupa, novi
 * {@code compose.yml} na nodeu, pull (privremeni {@code DOCKER_CONFIG} za privatni registry), pokretanje kontejnera pa
 * ostalih, provjera HTTPS-a i na kraju commit pod {@link RepoLock} s trailerima {@code Spaas-Backup} i
 * {@code Spaas-Upgrade}.
 *
 * <p>Posao drži {@link NodeOps} noda i {@link ServiceBusy} servisa cijelo vrijeme (redoslijed NodeOps → RepoLock;
 * pod RepoLockom se ne čeka na node). Povratak (svježa SSH veza, uz ponovne pokušaje):
 * <ul>
 *   <li>prije ponovnog stvaranja kontejnera (npr. pull nije uspio) samo se vraća stari {@code compose.yml};</li>
 *   <li>nakon njega stari compose, provjera da je stari image (po ID-u) još na nodeu, {@code up -d --pull never} i
 *       zdravlje;</li>
 *   <li>snimka iz backupa prije vraća se samo kad je servis prije nadogradnje bio zdrav, novi image nije prošao
 *       pokretanje ili HTTPS, stari image je potvrđen, {@code up -d} je uspio, a stari image ipak nije zdrav. Greška
 *       veze, sukob s remoteom ili commit nikad ne vraćaju podatke.</li>
 * </ul>
 * Ishod ide u {@code upgrade_run} ({@link UpgradeRuns}); neuspio povratak ostaje kao pažnja servisa.
 *
 * <p>Nova glavna verzija Postgresa (backup prije je obavezan): umjesto pokretanja kontejnera radi se dump, stari
 * direktorij podataka u {@code _old/}, prazni novi i restore ({@link PostgresMajorUpgrade}); povratak tada vraća stari
 * direktorij i stari image, nikad snimku.
 */
@ApplicationScoped
public class UpgradeService {

    static final Duration TIMEOUT = Duration.ofMinutes(10);
    static final String NODE_PROJECT = "spaas-node";
    static final String BUSY_REASON = "nadogradnja u tijeku";
    private static final String PENDING = "";
    private static final Pattern IMAGE_ID = Pattern.compile("^sha256:[0-9a-f]{64}$");
    private static final Logger LOG = Logger.getLogger(UpgradeService.class);

    /** Provjeren zahtjev: servis, kontejner, stari i novi image, compose iz gita i novi compose. */
    private record Target(ClusterState state, ServiceSpec spec, String base, String container, byte[] compose,
            byte[] newCompose, String fromImage, String toImage, ImageRef from, ImageRef to, boolean pgMajor,
            String pgDataDir) {}

    /** Korak posla nije uspio (naš ishod provjere), za razliku od greške veze s nodeom. */
    static final class StepFailed extends IllegalStateException {
        StepFailed(String msg) {
            super(msg);
        }
    }

    /** Git se u međuvremenu promijenio tako da commit nadogradnje nije moguć. */
    static final class UpgradeConflict extends IllegalStateException {
        UpgradeConflict(String why) {
            super("UPGRADE_CONFLICT: " + why + "; nadogradnja se vraća");
        }
    }

    /** Push nove glavne verzije Postgresa je javio grešku, a remote se ne može provjeriti: bez povratka. */
    static final class AmbiguousPush extends IllegalStateException {
        AmbiguousPush(String why) {
            super("Ishod pusha nije poznat: " + why);
        }
    }

    /** Dokle je posao došao kad je pukao. */
    private enum Phase { PREPARE, PULL, START, HTTPS, COMMIT }

    /** Stanje jednog posla. */
    private static final class Run {
        final Job job;
        final Target t;
        final String user;
        final String svc;
        final String k;
        final String cmd;
        final String composePath;
        /** Kontejneri čije se zdravlje čeka (bez jednokratnih koji su prije nadogradnje uspješno završili). */
        List<String> all;
        String backupTs;
        byte[] nodeCompose;
        boolean baselineHealthy;
        boolean httpsBaselineOk;
        String oldImageId;
        boolean nodeChanged;
        boolean recreated;
        Phase phase = Phase.PREPARE;
        String outcome = UpgradeRuns.ABORTED;
        /** Nova glavna verzija Postgresa: posao je ušao u {@link PostgresMajorUpgrade#run} (povratak ide kroz nju). */
        PostgresMajorUpgrade.Context pg;
        /** Povratak nove glavne verzije Postgresa: podaci nisu bili premješteni (ishod {@code aborted}). */
        boolean pgNothingMoved;

        Run(Job job, Target t, String user) {
            this.job = job;
            this.t = t;
            this.user = user;
            this.svc = t.spec().name();
            this.k = t.container();
            this.cmd = ComposeCmd.of(t.base(), svc);
            this.composePath = t.base() + "/" + svc + "/compose.yml";
            this.all = ComposeFile.parse(t.compose()).containers();
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final NodeOps nodeOps;
    private final ServiceBusy busy;
    private final TagCache tags;
    private final RegistryCredentials credentials;
    private final BackupStatusService backups;
    private final BackupInstaller installer;
    private final RestoreService restore;
    private final UpgradeRuns runs;
    private final ApplyState applyState;
    private final Predicate<String> drifted;
    private final ServiceDeployer deployer;
    /** Jedno čitanje stanja kontejnera (zdravlje prije nadogradnje), bez čekanja. */
    private final ServiceDeployer snapshot = new ServiceDeployer(d -> {}, Duration.ofSeconds(1), Duration.ZERO);
    private final int httpsAttempts;
    private final Duration httpsDelay;
    private final PostgresMajorUpgrade pgMajor;
    private final Map<String, String> active = new ConcurrentHashMap<>();
    /** Čekanja prije svakog pokušaja povratka (nova SSH veza); testovi ih skraćuju. */
    volatile List<Duration> reconnectDelays = List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15));

    @Inject
    public UpgradeService(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            TagCache tags, RegistryCredentials credentials, BackupStatusService backups, BackupInstaller installer,
            RestoreService restore, UpgradeRuns runs, ApplyState applyState, DriftService drift,
            PostgresMajorUpgrade pgMajor) {
        // HTTPS nakon nadogradnje: do 2 min (24 x 5 s) za spori start aplikacije
        this(git, executors, jobs, nodeOps, busy, tags, credentials, backups, installer, restore, runs, applyState,
                svc -> drift.find(net.slavus.spaas.drift.Drift.SERVICE, svc).isPresent(), new ServiceDeployer(), 24,
                Duration.ofSeconds(5), pgMajor);
    }

    /**
     * {@code busy} i {@code nodeOps} moraju biti isti kao u ChangeService i watcheru; {@code drifted}: servis ima
     * prijavljen drift (node se razlikuje od gita).
     */
    public UpgradeService(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            TagCache tags, RegistryCredentials credentials, BackupStatusService backups, BackupInstaller installer,
            RestoreService restore, UpgradeRuns runs, ApplyState applyState, Predicate<String> drifted,
            ServiceDeployer deployer, int httpsAttempts, Duration httpsDelay, PostgresMajorUpgrade pgMajor) {
        this.pgMajor = pgMajor;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.tags = tags;
        this.credentials = credentials;
        this.backups = backups;
        this.installer = installer;
        this.restore = restore;
        this.runs = runs;
        this.applyState = applyState;
        this.drifted = drifted;
        this.deployer = deployer;
        this.httpsAttempts = httpsAttempts;
        this.httpsDelay = httpsDelay;
    }

    // ---- nakon pada kontrolera ----

    void onStart(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent ev) {
        Thread t = new Thread(this::sweepAfterRestart, "upgrade-registry-sweep");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Na nodeovima servisa s nedovršenom nadogradnjom brišu se privremeni direktoriji vjerodajnica registryja
     * ({@code spaas-registry.*}, bez obzira na starost: nijedan pull ovog kontrolera više ne radi). Ne baca.
     */
    void sweepAfterRestart() {
        try {
            List<String> svcs = runs.unfinishedServices();
            if (svcs.isEmpty()) return;
            ClusterState state = RepoLock.run(() -> ClusterState.load(git));
            java.util.Set<String> nodes = new java.util.TreeSet<>();
            for (String s : svcs) {
                ServiceSpec spec = state.services().get(s);
                if (spec != null) nodes.add(spec.node());
            }
            for (String n : nodes) {
                try (NodeExecutor ex = executors.forNode(n)) {
                    RegistryPull.sweepAfterRestart(ex);
                } catch (RuntimeException e) {
                    LOG.warnf("Vjerodajnice registryja na nodeu %s nisu provjerene: %s", n, e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            LOG.warnf("Čišćenje vjerodajnica registryja nakon pokretanja nije uspjelo: %s", e.getMessage());
        }
    }

    // ---- plan ----

    /**
     * Pregled nadogradnje bez ikakve promjene.
     *
     * @throws ValidationException SERVICE_UNMANAGED, CONTAINER_UNKNOWN, TAG_NOT_OFFERED, COMPOSE_UNSUPPORTED
     */
    public UpgradePlan plan(String svc, String container, String tag, boolean backupBefore) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        Target t = resolve(state, svc, container, tag);
        boolean backup = backupBefore || t.pgMajor();
        List<Violation> warnings = new ArrayList<>();
        PostgresMajorUpgrade.PlanInfo pg = t.pgMajor() ? pgPlanInfo(t) : PostgresMajorUpgrade.PlanInfo.UNKNOWN;
        Integer downtime = pg.minutes();
        if (t.pgMajor()) {
            warnings.add(new Violation("PG_MAJOR", t.container(), "Nova glavna verzija Postgresa (" + t.from().tag()
                    + " na " + t.to().tag() + ") ide kroz dump i restore baze: servis ne radi"
                    + (downtime == null ? " dok traje" : " oko " + downtime + " min") + ". Stari direktorij"
                    + " podataka čuva se " + PostgresMajorUpgrade.KEEP_DAYS + " dana."));
            warnings.add(new Violation("PG_CONFIG", t.container(), "Novi klaster počinje sa zadanim postgresql.conf"
                    + " i pg_hba.conf; izmjene u direktoriju podataka i postavke iz ALTER SYSTEM"
                    + (pg.systemSettings() == null ? "" : " (ovdje " + pg.systemSettings() + ")") + " se ne"
                    + " prenose, ostaju u _old/."));
            if (pg.md5Roles() != null && pg.md5Roles() > 0
                    && PostgresMajorUpgrade.major(tag) >= PostgresMajorUpgrade.SCRAM_MAJOR) {
                warnings.add(new Violation("PG_MD5_PASSWORDS", t.container(),
                        PostgresMajorUpgrade.md5Message(pg.md5Roles(), tag) + " Nadogradnja se odbija dok je tako."));
            }
        }
        syncProblem(svc).ifPresent(p -> warnings.add(new Violation("SERVICE_NOT_IN_SYNC", null, p)));
        if (backupRunning(svc)) {
            warnings.add(new Violation("BACKUP_RUNNING", null, "Backup servisa " + svc + " upravo radi; nadogradnja"
                    + " čeka da završi (pokušaj ponovno za koju minutu)."));
        }
        if (TagScheme.parse(tag).isPresent() && TagScheme.parse(t.from().tag()).isPresent()
                && TagScheme.newer(t.from().tag(), List.of(tag)).isEmpty()) {
            warnings.add(new Violation("DOWNGRADE", t.container(), "Tag " + tag + " nije noviji od trenutnog "
                    + t.from().tag() + ": to je povratak na stariju verziju ili druga grana. Starija verzija možda"
                    + " ne zna pročitati podatke koje je zapisala novija."));
        }
        if (!backup) {
            warnings.add(new Violation("NO_BACKUP", null, "Bez backupa prije nadogradnje povratak vraća samo stari"
                    + " image: podaci koje novi image promijeni (npr. migracija baze) ostaju promijenjeni."));
        }
        return new UpgradePlan(svc, t.container(), t.fromImage(), t.toImage(), backup, t.pgMajor(), t.pgMajor(),
                steps(t, backup, downtime), TextDiff.unified(t.compose(), t.newCompose()), warnings, downtime);
    }

    /** Procjena zastoja i lozinke md5 s noda (kratko zapamćeno); nepoznato kad se ne može pročitati. */
    private PostgresMajorUpgrade.PlanInfo pgPlanInfo(Target t) {
        return pgMajor.planInfo(t.spec().name(), t.container(), () -> executors.forNode(t.spec().node()),
                ComposeCmd.of(t.base(), t.spec().name()));
    }

    private List<String> steps(Target t, boolean backup, Integer downtime) {
        String svc = t.spec().name();
        String k = t.container();
        String cmd = "docker compose";
        List<String> s = new ArrayList<>();
        s.add("Provjera da compose.yml na nodeu " + t.spec().node() + " odgovara gitu, stanje kontejnera i ID"
                + " trenutnog imagea " + k + (t.spec().domain() == null ? "" : ", HTTPS prije nadogradnje"));
        if (backup) {
            s.add("Instalacija trenutne skripte backupa i backup servisa " + svc + " u njegovom načinu (povod"
                    + " nadogradnja)");
        }
        s.add("Oznaka za raspored backupa (" + BackupScript.RESTORE_MARKER + "), da zakazani backup ne krene usred"
                + " nadogradnje");
        s.add("Novi compose.yml na nodeu: " + k + " " + t.fromImage() + " na " + t.toImage());
        s.add(cmd + " pull " + k + (t.to().registry().equals(ImageRef.DOCKER_HUB) ? ""
                : " (vjerodajnice registryja " + t.to().registry() + " samo za taj pull, ako su spremljene)"));
        if (t.pgMajor()) {
            s.addAll(PostgresMajorUpgrade.steps(svc, k, t.pgDataDir(), t.from().tag(), t.to().tag(), downtime));
        } else {
            s.add(cmd + " up -d " + k + " i čekanje da je spreman");
        }
        s.add(cmd + " up -d za ostale kontejnere i čekanje da su spremni");
        if (t.spec().domain() != null) {
            s.add("Provjera https://" + t.spec().domain() + " s gatewaya (do " + httpsAttempts * httpsDelay.toSeconds()
                    + " s); odlučuje o povratku samo ako je HTTPS radio prije nadogradnje");
        }
        s.add("Commit „" + svc + ": " + k + " " + t.from().tag() + " na " + t.to().tag() + "“"
                + (backup ? " s vezom na snimku" : ""));
        if (t.pgMajor()) {
            s.add(PostgresMajorUpgrade.rollbackStep(t.pgDataDir(), t.to().tag()));
            return s;
        }
        s.add("Ako pull ne uspije: vraća se samo stari compose.yml. Ako pokretanje, zdravlje, HTTPS ili commit ne"
                + " uspiju: stari compose.yml, " + cmd + " up -d --pull never sa starim imageom i provjera zdravlja"
                + (backup ? "; ako ni stari image nije zdrav (a servis je prije bio zdrav), vraćanje snimke iz"
                        + " backupa prije" : "")
                + ", bez commita");
        return s;
    }

    // ---- pokretanje ----

    /**
     * Provjerava zahtjev, zauzima node ({@code claimWaiting}, izvan RepoLocka) i servis te pokreće posao; vraća id
     * posla.
     *
     * @throws ValidationException SERVICE_UNMANAGED, CONTAINER_UNKNOWN, TAG_NOT_OFFERED, COMPOSE_UNSUPPORTED,
     *         PG_DATA_UNSUPPORTED, SERVICE_NOT_IN_SYNC, BACKUP_RUNNING
     * @throws ConflictException repo se pomaknuo od {@code expectedHead}
     * @throws ServiceBusyException servis je zauzet drugim poslom
     * @throws net.slavus.spaas.node.NodeBusyException na nodeu radi druga operacija
     */
    public String start(String svc, String container, String tag, boolean backupBefore, String expectedHead,
            String user) {
        Target first = resolve(RepoLock.run(() -> ClusterState.load(git)), svc, container, tag);
        // nova glavna verzija Postgresa: backup prije je obavezan
        boolean withBackup = backupBefore || first.pgMajor();
        refuseOutOfSync(svc);
        refuseWhileBackupRunning(svc);
        String node = first.spec().node();
        nodeOps.claimWaiting(node, "nadogradnja " + svc + " (" + first.container() + ")");
        boolean claimed = false;
        boolean registered = false;
        try {
            if (!busy.claim(svc, BUSY_REASON)) {
                throw new ServiceBusyException(svc, busy.reason(svc).orElse("zauzet"));
            }
            claimed = true;
            // nakon zauzimanja: spremanje koje je bilo u tijeku je gotovo, a novo se odbija (ServiceBusy)
            Target t = RepoLock.run(() -> {
                git.fetchAndFastForward();
                String head = git.head();
                if (head == null ? expectedHead != null : !head.equals(expectedHead)) {
                    throw new ConflictException(head);
                }
                return resolve(ClusterState.load(git), svc, container, tag);
            });
            if (!node.equals(t.spec().node())) {
                throw new ConflictException(git.head());
            }
            refuseOutOfSync(svc);
            refuseWhileBackupRunning(svc);
            String detail = t.container() + ": " + t.from().tag() + " na " + t.to().tag();
            // posao je vidljiv kao aktivan čim start vrati id (GUI odmah prati korake)
            active.put(svc, PENDING);
            registered = true;
            String id = jobs.start("Nadogradnja " + svc + " (" + detail + ")", user, svc, job -> {
                active.put(svc, job.id());
                Run[] run = {null};
                try {
                    runs.start(svc, job.id(), detail);
                    nodeOps.asOwner(node, () -> busy.asOwner(svc, () -> {
                        run[0] = new Run(job, t, user);
                        run(run[0], withBackup || t.pgMajor());
                        return null;
                    }));
                } finally {
                    try {
                        runs.done(job.id(), outcome(run[0]));
                    } catch (RuntimeException e) {
                        LOG.warnf("Zapis kraja nadogradnje %s nije uspio: %s", svc, e.getMessage());
                    }
                    active.remove(svc, job.id());
                    // nedovršena nova glavna verzija Postgresa (stari podaci u _old/) drži servis zauzetim: posao ga
                    // predaje čuvaru bez trenutka u kojem je slobodan
                    if (t.pgMajor()) pgMajor.handOver(svc);
                    else busy.release(svc);
                    nodeOps.release(node);
                }
            });
            active.replace(svc, PENDING, id);
            return id;
        } catch (RuntimeException e) {
            if (registered) active.remove(svc, PENDING);
            if (claimed) busy.release(svc);
            nodeOps.release(node);
            throw e;
        }
    }

    /**
     * Ishod za {@code upgrade_run}: posao koji je promijenio node, a nije završio uspjehom ni povratkom (npr. Error
     * usred koraka), je {@code failed}, ne {@code aborted}.
     */
    private static String outcome(Run r) {
        if (r == null) return UpgradeRuns.ABORTED;
        if (r.pgNothingMoved) return UpgradeRuns.ABORTED;
        if (UpgradeRuns.ABORTED.equals(r.outcome) && (r.nodeChanged || r.pg != null)) return UpgradeRuns.FAILED;
        return r.outcome;
    }

    /** Posao nadogradnje koji trenutno radi za servis. */
    public Optional<String> activeJob(String svc) {
        return Optional.ofNullable(active.get(svc)).filter(id -> !id.equals(PENDING));
    }

    private boolean backupRunning(String svc) {
        return "running".equals(backups.state(svc).state());
    }

    private void refuseWhileBackupRunning(String svc) {
        if (backupRunning(svc)) {
            throw new ValidationException(List.of(new Violation("BACKUP_RUNNING", null, "Backup servisa " + svc
                    + " upravo radi; nadogradnja čeka backup. Pokušaj ponovno kad završi.")));
        }
    }

    /** Node ne radi ono što je u gitu: drift, „Samo commitaj“ ili primjena s remotea koja čeka. */
    Optional<String> syncProblem(String svc) {
        if (drifted.test(svc)) {
            return Optional.of("Servis " + svc + " ima drift (node se razlikuje od gita); najprije ga prihvati ili"
                    + " pregazi, pa nadogradi.");
        }
        if (applyState.commitOnly(svc).isPresent()) {
            return Optional.of("Servis " + svc + " ima commitanu, a neprimijenjenu promjenu; najprije je primijeni.");
        }
        if (applyState.pendingServices().contains(svc)) {
            return Optional.of("Primjena servisa " + svc + " s remotea još čeka ili nije uspjela; najprije je"
                    + " dovrši.");
        }
        return Optional.empty();
    }

    private void refuseOutOfSync(String svc) {
        syncProblem(svc).ifPresent(p -> {
            throw new ValidationException(List.of(new Violation("SERVICE_NOT_IN_SYNC", null, p)));
        });
    }

    // ---- provjere ----

    private Target resolve(ClusterState state, String svc, String container, String tag) {
        ServiceName.validate(svc);
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) throw new ServiceNotFoundException(svc);
        if (!spec.isManaged()) {
            throw invalid("SERVICE_UNMANAGED", null, "Servis " + svc + " je preuzet i nije usklađen; nadogradnja je"
                    + " moguća tek nakon usklađivanja.");
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) throw new IllegalArgumentException("Node ne postoji u nodes/: " + spec.node());
        byte[] compose = state.compose(svc);
        ComposeFile cf;
        try {
            cf = compose == null ? null : ComposeFile.parse(compose);
        } catch (RuntimeException e) {
            cf = null;
        }
        if (cf == null || container == null || !cf.containers().contains(container)) {
            throw invalid("CONTAINER_UNKNOWN", container, "Servis " + svc + " nema kontejner " + container);
        }
        String fromImage = cf.image(container);
        ImageRef from;
        try {
            from = ImageRef.parse(fromImage);
        } catch (IllegalArgumentException e) {
            throw invalid("CONTAINER_UNKNOWN", container, "Image kontejnera " + container + " se ne može pročitati ("
                    + fromImage + "); promijeni ga na kartici Compose");
        }
        if (from.tag() == null) {
            throw invalid("TAG_NOT_OFFERED", container, "Image kontejnera " + container + " je zakačen digestom bez"
                    + " taga; promijeni ga na kartici Compose");
        }
        String toImage;
        try {
            toImage = from.withTag(tag);
        } catch (IllegalArgumentException e) {
            throw invalid("TAG_NOT_OFFERED", container, "Neispravan tag: " + tag);
        }
        if (tag.equals(from.tag()) && from.digest() == null) {
            throw invalid("TAG_NOT_OFFERED", container, "Kontejner " + container + " već koristi tag " + tag);
        }
        // zaštita od tipfelera: tag mora biti među tagovima repozitorija iz predmemorije (ponuđeni noviji su podskup)
        List<String> known = tags.get(from.cacheKey()).map(TagCache.Entry::tags).orElse(List.of());
        if (!known.contains(tag)) {
            throw invalid("TAG_NOT_OFFERED", container, "Tag " + tag + " nije poznat za " + from.cacheKey()
                    + " (provjeri naziv ili osvježi popis tagova)");
        }
        boolean pgMajor = PostgresMajorUpgrade.applies(cf, container, from.tag(), tag);
        String pgDataDir = null;
        if (pgMajor) {
            pgDataDir = PostgresMajorUpgrade.dataDir(cf, container).orElseThrow(() -> invalid("PG_DATA_UNSUPPORTED",
                    container, "Nova glavna verzija Postgresa traži podatke kontejnera " + container + " u jednom"
                            + " direktoriju ./_data/<ime> montiranom na /var/lib/postgresql/data (ili"
                            + " /var/lib/postgresql), bez PGDATA u composeu"));
            if (PostgresMajorUpgrade.major(tag) < PostgresMajorUpgrade.MIN_TARGET_MAJOR) {
                throw invalid("PG_MAJOR_UNSUPPORTED", container, "Nova glavna verzija Postgresa mora biti "
                        + PostgresMajorUpgrade.MIN_TARGET_MAJOR + " ili novija (provjera restorea po SQLSTATE kodu)");
            }
        }
        ComposeEdit edit = ComposeEdit.of(compose);
        if (!edit.setImage(container, toImage) || pgMajor && !PostgresMajorUpgrade.editMount(edit, cf, container, tag)
                || !edit.matchesModel()) {
            throw invalid("COMPOSE_UNSUPPORTED", container, "Image kontejnera " + container + " nije zapisan u"
                    + " jednom retku (image: …)" + (pgMajor ? " ili se mount podataka ne može promijeniti" : "")
                    + "; promijeni ga na kartici Compose");
        }
        return new Target(state, spec, basePath(node, state.cluster()), container, compose, edit.bytes(), fromImage,
                toImage, from, ImageRef.parse(toImage), pgMajor, pgDataDir);
    }

    private static ValidationException invalid(String code, String container, String message) {
        return new ValidationException(List.of(new Violation(code, container, message)));
    }

    private static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    // ---- posao ----

    private void run(Run r, boolean backupBefore) {
        Job job = r.job;
        Target t = r.t;
        String marker = "/backups/" + r.svc + "/" + BackupScript.RESTORE_MARKER;
        String commit;
        try (NodeExecutor ex = executors.forNode(t.spec().node())) {
            // 0. node radi ono što je u gitu; zdravlje, ID starog imagea i HTTPS prije ikakve promjene
            prepare(ex, r);

            // 1. backup prije: ništa još nije promijenjeno, pa neuspjeh samo završava posao
            if (backupBefore) r.backupTs = backupBefore(ex, r);

            // 2. oznaka: zakazani backup ne kreće usred nadogradnje
            JobStep s = job.step("Oznaka nadogradnje za raspored backupa");
            ExecResult mr = inNode(ex, "mkdir -p -- " + quote("/backups/" + r.svc) + " && touch -- " + quote(marker));
            if (!mr.ok()) fail(s, "Oznaka nije zapisana: " + tail(mr));
            // zakazani backup koji je krenuo prije oznake (između provjere i oznake): nadogradnja staje, ništa nije
            // promijenjeno; oznaka se briše u finally ispod
            if (backupLocked(ex, r.svc)) {
                removeMarker(ex, job, marker);
                fail(s, "BACKUP_RUNNING: backup servisa " + r.svc + " je krenuo usred pripreme; nadogradnja nije"
                        + " krenula (ništa nije promijenjeno), pokušaj ponovno kad završi.");
            }
            s.ok(marker);

            try {
                // 3. novi compose na nodeu i pull (kontejneri još rade sa starim imageom)
                s = job.step("Novi compose.yml na nodeu");
                r.nodeChanged = true;
                ex.write(r.composePath, t.newCompose(), "0644");
                s.ok(r.k + ": " + t.fromImage() + " na " + t.toImage());

                r.phase = Phase.PULL;
                s = job.step("Dohvat imagea " + t.toImage());
                String registry = t.to().registry();
                // insecure (HTTP) registry nikad ne dobiva vjerodajnice, ni preko docker pulla
                RegistryPull.pull(ex, r.cmd, r.k, t.to(),
                        credentials.insecure(registry) ? Optional.empty() : credentials.get(registry), s);

                // 4.-5. pokretanje kontejnera pa ostalih
                r.phase = Phase.START;
                if (t.pgMajor()) {
                    // nova glavna verzija Postgresa: dump, stari direktorij u _old/, prazni novi, restore
                    r.pg = new PostgresMajorUpgrade.Context(ex, job, t.base(), r.svc, r.k, t.pgDataDir(),
                            t.from().tag(), t.to().tag(), t.newCompose(), r.nodeCompose, t.spec().node(),
                            pgMajor.newTs());
                    pgMajor.run(r.pg);
                } else {
                    s = job.step("Pokretanje " + r.k);
                    r.recreated = true;
                    up(ex, job, s, r.cmd + " up -d " + quote(r.k));
                    ready(ex, s, r.cmd, List.of(r.k));
                    s.ok(r.k + " radi");
                }

                s = job.step("Pokretanje ostalih kontejnera");
                up(ex, job, s, r.cmd + " up -d");
                ready(ex, s, r.cmd, r.all);
                s.ok("svi kontejneri rade");

                // 6. HTTPS: odlučuje o povratku samo ako je radio prije nadogradnje
                if (t.spec().domain() != null) {
                    r.phase = Phase.HTTPS;
                    https(r);
                }

                // 7. commit pod RepoLockom (vlasnik brava ne čeka sam sebe; na node se ovdje ne čeka)
                r.phase = Phase.COMMIT;
                commit = commitStep(r);
            } catch (AmbiguousPush e) {
                // ništa se ne vraća: upisi pg-major-running ostaju, servis ostaje zauzet (KeptDirs.handOver)
                r.outcome = UpgradeRuns.FAILED;
                job.log("Ishod pusha nije poznat. Stari podaci su u " + r.pg.oldDir() + ", dump u " + r.pg.dump()
                        + ". Kad remote ima commit (Spaas-UpgradeTs: " + r.pg.ts() + "), servis se pušta sam pri"
                        + " potvrdi ili pokretanju kontrolera; inače vrati stari direktorij ručno pa potvrdi.");
                throw e;
            } catch (RuntimeException e) {
                if (r.pg != null) pgRollback(r);
                else if (r.nodeChanged) rollback(r, e);
                throw e;
            } finally {
                removeMarker(ex, job, marker);
            }
        }
        r.outcome = UpgradeRuns.OK;
        if (r.pg != null) pgMajor.keepAfterSuccess(r.pg);
        job.log("Nadogradnja gotova: " + r.k + " " + t.fromImage() + " na " + t.toImage() + ", commit " + commit);
        // 8. skripta backupa dobiva novi commit (manifest, imageRefs); izvan RepoLocka, nikad ne baca
        installer.installAfterApply(r.svc);
    }

    /**
     * Compose na nodeu mora biti točno onaj iz gita (inače bi nadogradnja tiho primijenila drift ili neprimijenjen
     * commit, a povratak vratio nešto što nije radilo). Bilježi zdravlje, ID trenutnog imagea i HTTPS prije promjena.
     */
    private void prepare(NodeExecutor ex, Run r) {
        JobStep s = r.job.step("Stanje servisa na nodeu");
        byte[] onNode = ex.read(r.composePath).orElse(null);
        if (onNode == null || !Arrays.equals(onNode, r.t.compose())) {
            fail(s, "SERVICE_NOT_IN_SYNC: compose.yml na nodeu " + (onNode == null ? "ne postoji"
                    : "se razlikuje od gita (drift ili neprimijenjena promjena)") + "; najprije uskladi servis."
                    + " Ništa nije promijenjeno.");
        }
        r.nodeCompose = onNode;
        // backup koji upravo radi na nodeu (zakazani ili ručni; predmemorija stanja kasni do 5 min): njegov flock je
        // zauzet. Nadogradnja ne kreće, a ne pokreće ni kontejnere koje je backup zaustavio.
        if (backupLocked(ex, r.svc)) {
            fail(s, "BACKUP_RUNNING: backup servisa " + r.svc + " upravo radi na nodeu; nadogradnja čeka backup."
                    + " Ništa nije promijenjeno, pokušaj ponovno kad završi.");
        }
        excludeOneShots(ex, r);
        DeployResult health = snapshot.waitReady(ex, r.cmd, r.all);
        r.baselineHealthy = health.ok();
        r.oldImageId = imageId(ex, r.cmd, r.k);
        if (!r.baselineHealthy) {
            r.job.log("Upozorenje: servis već prije nadogradnje nije zdrav (" + health.error() + "); snimka se pri"
                    + " neuspjehu neće automatski vraćati.");
        }
        if (r.oldImageId == null) {
            r.job.log("Upozorenje: ID trenutnog imagea " + r.k + " nije pročitan; snimka se pri neuspjehu neće"
                    + " automatski vraćati.");
        }
        if (r.t.spec().domain() != null) {
            HttpsProbe.Result h = HttpsProbe.check(executors, r.t.state(), r.t.spec().domain(), 2, httpsDelay);
            r.httpsBaselineOk = h instanceof HttpsProbe.Ok;
            if (!r.httpsBaselineOk) {
                r.job.log("Upozorenje: prije nadogradnje " + h.message() + "; HTTPS neće odlučivati o povratku.");
            }
        }
        s.ok((r.baselineHealthy ? "kontejneri rade" : "kontejneri nisu svi zdravi")
                + (r.oldImageId == null ? "" : ", image " + r.oldImageId.substring(0, 19)));
    }

    /**
     * Jednokratni kontejneri (bez {@code restart} ili {@code restart: "no"}) koji su prije nadogradnje uspješno
     * završili ne čekaju se kao „spremni“: inače bi servis s init kontejnerom uvijek bio nezdrav. Kontejner koji se
     * nadograđuje se uvijek čeka.
     */
    private static void excludeOneShots(NodeExecutor ex, Run r) {
        List<String> done;
        try {
            ExecResult ps = ex.exec(r.cmd + " ps -a --format json", Duration.ofMinutes(1));
            done = ps.ok() ? ServiceDeployer.exitedCleanly(ps.stdout()) : List.of();
        } catch (RuntimeException e) {
            return;
        }
        ComposeFile cf = ComposeFile.parse(r.t.compose());
        List<String> oneShots = done.stream().filter(c -> r.all.contains(c) && !c.equals(r.k))
                .filter(c -> cf.restart(c) == null || cf.restart(c).equals("no") || cf.restart(c).equals("false"))
                .toList();
        if (oneShots.isEmpty()) return;
        r.all = r.all.stream().filter(c -> !oneShots.contains(c)).toList();
        r.job.log("Jednokratni kontejneri koji su uspješno završili ne čekaju se: " + String.join(", ", oneShots));
    }

    /** ID imagea kontejnera koji trenutno radi ({@code sha256:…}) ili null. */
    private static String imageId(NodeExecutor ex, String cmd, String k) {
        try {
            ExecResult r = ex.exec(cmd + " ps -q " + quote(k) + " | head -n 1 | xargs -r docker inspect -f"
                    + " '{{.Image}}'", Duration.ofMinutes(1));
            String id = r.stdout().strip();
            return r.ok() && IMAGE_ID.matcher(id).matches() ? id : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void https(Run r) {
        String domain = r.t.spec().domain();
        JobStep s = r.job.step("Provjera HTTPS-a");
        if (!r.httpsBaselineOk) {
            HttpsProbe.Result h = HttpsProbe.check(executors, r.t.state(), domain, 1, Duration.ZERO);
            s.ok("upozorenje: " + h.message() + " (ni prije nadogradnje nije radio, ne odlučuje o povratku)");
            return;
        }
        HttpsProbe.Result h = HttpsProbe.check(executors, r.t.state(), domain, httpsAttempts, httpsDelay);
        switch (h) {
            case HttpsProbe.Ok ok -> s.ok(ok.message());
            case HttpsProbe.BadStatus bad -> fail(s, bad.message());
            case HttpsProbe.Unreachable u -> {
                // greška veze s edgeom ne govori ništa o servisu: nadogradnja ostaje
                r.job.log("Upozorenje: " + u.message());
                s.ok("upozorenje: " + u.message());
            }
        }
    }

    /**
     * Commit; ako push pukne nejasno (ne odbijanje), provjerava je li remote ipak primio commit nadogradnje, da se
     * uspjela nadogradnja ne vrati, a watcher kasnije ne primijeni novi image.
     */
    private String commitStep(Run r) {
        JobStep s = r.job.step("Commit");
        try {
            String commit = RepoLock.run(() -> commit(r.t, r.backupTs, r.user, r.pg == null ? null : r.pg.ts()));
            s.ok(commit);
            return commit;
        } catch (ConflictException | UpgradeConflict e) {
            fail(s, "Commit nije uspio: " + message(e));
            throw e;
        } catch (RuntimeException e) {
            Optional<String> landed;
            try {
                landed = RepoLock.run(() -> landed(r.t));
            } catch (RuntimeException check) {
                if (r.pg != null) {
                    // nova glavna verzija Postgresa: ako je remote ipak primio commit, watcher bi poslije primijenio
                    // compose nove verzije na stare podatke; zato nema povratka, a servis ostaje zauzet dok se ishod
                    // ne razjasni (usklađivanje po Spaas-UpgradeTs ili potvrda s provjerom na nodeu)
                    s.fail("Push je javio grešku (" + message(e) + "), a remote se ne može provjeriti ("
                            + message(check) + "); servis ostaje na novoj verziji i zauzet dok se ishod ne razjasni");
                    throw new AmbiguousPush(message(e));
                }
                landed = Optional.empty();
            }
            if (landed.isPresent()) {
                r.job.log("Push je javio grešku (" + message(e) + "), ali remote ima commit nadogradnje "
                        + landed.get());
                s.ok(landed.get());
                return landed.get();
            }
            fail(s, "Commit nije uspio: " + message(e));
            throw e;
        }
    }

    /** Remote HEAD servisa je commit ove nadogradnje (isti kontejner i tagovi, novi image u composeu). */
    private Optional<String> landed(Target t) {
        git.fetchAndFastForward();
        String svc = t.spec().name();
        List<CommitInfo> log = git.log(1, RepoPaths.serviceDir(svc));
        if (log.isEmpty()) return Optional.empty();
        CommitInfo.UpgradeInfo u = log.getFirst().upgrade();
        byte[] compose = git.read(RepoPaths.composeYml(svc)).orElse(null);
        if (u == null || compose == null || !u.container().equals(t.container()) || !u.from().equals(t.from().tag())
                || !u.to().equals(t.to().tag())) {
            return Optional.empty();
        }
        try {
            return t.toImage().equals(ComposeFile.parse(compose).image(t.container()))
                    ? Optional.of(log.getFirst().id()) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Instalira trenutnu skriptu backupa (starija ne prihvaća povod {@code upgrade}) i radi backup u načinu servisa.
     * Ako bilo što ne uspije, servis se pokreće sa starim composeom (koji je još na nodeu) i posao završava.
     */
    private String backupBefore(NodeExecutor ex, Run r) {
        Job job = r.job;
        String svc = r.svc;
        JobStep s = job.step("Instalacija skripte backupa");
        installer.installService(svc);
        String error = installer.errors().get(svc);
        if (error != null) {
            fail(s, "Skripta backupa nije instalirana, nadogradnja nije krenula (ništa nije promijenjeno): " + error);
        }
        s.ok("");
        try {
            String ts = backups.runForUpgrade(ex, job, svc);
            job.log("Backup prije nadogradnje: " + ts);
            return ts;
        } catch (RuntimeException e) {
            if (backupNotRun(ex, svc)) {
                // naša snimka nije ni krenula (drugi backup drži flock ili je preskočena): kontejnere je zaustavio
                // (i pokrenut će) taj drugi backup, pa ih ovdje ne diramo
                job.log("Backup prije nadogradnje nije izveden (drugi backup radi); kontejneri se ne pokreću ovdje");
            } else if (!ensureRunning(r)) {
                // servis je možda ostao zaustavljen (način stop): to nije „ništa nije promijenjeno“
                r.outcome = UpgradeRuns.FAILED;
            }
            throw new IllegalStateException("Backup prije nadogradnje nije uspio, nadogradnja nije krenula: "
                    + message(e), e);
        } finally {
            try {
                backups.sync(svc);
            } catch (RuntimeException e) {
                LOG.warnf("Sinkronizacija stanja backupa %s nije uspjela: %s", svc, e.getMessage());
            }
        }
    }

    /**
     * Na nodeu (kontejner {@code spaas-node}, ondje radi skripta backupa): flock {@code /backups/<svc>/.lock} je
     * zauzet, tj. backup servisa upravo radi. Greška provjere se tretira kao zauzeto (sigurnija strana).
     */
    private static boolean backupLocked(NodeExecutor ex, String svc) {
        return !"FREE".equals(lockState(ex, svc));
    }

    /** {@code FREE}, {@code LOCKED} ili null kad se ne zna (greška veze ili naredbe). */
    private static String lockState(NodeExecutor ex, String svc) {
        String lock = quote("/backups/" + svc + "/.lock");
        try {
            ExecResult r = inNode(ex, "if [ ! -e " + lock + " ]; then echo FREE; exit 0; fi; if flock -n " + lock
                    + " true; then echo FREE; else echo LOCKED; fi");
            String out = r.stdout().strip();
            return r.ok() && (out.equals("FREE") || out.equals("LOCKED")) ? out : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Nakon neuspjelog backupa prije nadogradnje: flock sigurno drži drugi backup (naša snimka nije ni krenula, a
     * kontejnere je zaustavio i pokrenut će taj backup). Kad se ne zna, false (servis se pokreće kao i prije).
     */
    private static boolean backupNotRun(NodeExecutor ex, String svc) {
        return "LOCKED".equals(lockState(ex, svc));
    }

    /**
     * Nakon neuspjelog backupa: {@code up -d} sa starim composeom preko nove SSH veze (stara je možda pala), uz
     * ponovne pokušaje, da servis ne ostane zaustavljen. False kad nije uspjelo; ne baca.
     */
    private boolean ensureRunning(Run r) {
        JobStep s = r.job.step("Pokretanje servisa nakon neuspjelog backupa");
        String problem = null;
        for (Duration wait : reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = executors.forNode(r.t.spec().node())) {
                ExecResult up = ex.exec(RegistryPull.bounded(TIMEOUT, r.cmd + " up -d --pull never"),
                        TIMEOUT.plusMinutes(1));
                if (up.ok()) {
                    s.ok("servis radi sa starim imageom");
                    return true;
                }
                problem = tail(up);
                break;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
            }
        }
        s.fail("up -d nije uspio: " + problem);
        return false;
    }

    /** Commit nadogradnje; zovi pod RepoLockom. Image u gitu promijenjen u međuvremenu je UPGRADE_CONFLICT. */
    private String commit(Target t, String backupTs, String user, String pgTs) {
        String svc = t.spec().name();
        String k = t.container();
        SyncResult sync = git.fetchAndFastForward();
        if (sync.diverged()) {
            throw new UpgradeConflict("lokalna grana se razišla s remoteom");
        }
        String oldHead = git.head();
        ClusterState now = ClusterState.load(git);
        ServiceSpec spec = now.services().get(svc);
        byte[] current = now.compose(svc);
        if (spec == null || !spec.isManaged() || !t.spec().node().equals(spec.node()) || current == null) {
            throw new UpgradeConflict("servis " + svc + " je u gitu u međuvremenu obrisan, premješten ili preuzet");
        }
        ComposeFile cf;
        try {
            cf = ComposeFile.parse(current);
        } catch (RuntimeException e) {
            throw new UpgradeConflict("compose.yml u gitu se više ne može pročitati");
        }
        if (!cf.containers().contains(k) || !t.fromImage().equals(cf.image(k))) {
            throw new UpgradeConflict("image kontejnera " + k + " u gitu je u međuvremenu promijenjen ("
                    + (cf.containers().contains(k) ? cf.image(k) : "kontejner ne postoji") + ")");
        }
        ComposeEdit edit = ComposeEdit.of(current);
        if (!edit.setImage(k, t.toImage()) || t.pgMajor() && !t.pgDataDir().equals(PostgresMajorUpgrade.dataDir(cf, k)
                .orElse(null)) || t.pgMajor() && !PostgresMajorUpgrade.editMount(edit, cf, k, t.to().tag())
                || !edit.matchesModel()) {
            throw new UpgradeConflict("image kontejnera " + k + " u gitu se više ne može promijeniti");
        }
        Map<String, String> trailers = new LinkedHashMap<>();
        if (backupTs != null) trailers.put(CommitTrailers.BACKUP, backupTs);
        trailers.put(CommitTrailers.UPGRADE, CommitTrailers.upgradeValue(k, t.from().tag(), t.to().tag(),
                t.pgMajor()));
        // nova glavna verzija Postgresa: oznaka posla, da se nakon pada kontrolera prepozna commitan posao
        if (pgTs != null) trailers.put(CommitTrailers.UPGRADE_TS, pgTs);
        return CommitPush.run(CommitSource.GUI, git, oldHead, Map.of(RepoPaths.composeYml(svc), edit.bytes()),
                Set.of(), svc + ": " + k + " " + t.from().tag() + " na " + t.to().tag(), user, trailers);
    }

    // ---- povratak ----

    /** Ishod jednog pokušaja povratka. */
    private enum Back { DONE, HEALTH_FAILED, NO_RESTORE }

    /**
     * Povratak preko nove SSH veze (do {@link #reconnectDelays} pokušaja). Prije ponovnog stvaranja kontejnera samo
     * stari compose; inače stari compose, potvrđen stari image, {@code up -d --pull never} i zdravlje. Snimka se
     * vraća samo kad {@link #restoreAllowed}, stari image je potvrđen po ID-u, {@code up -d} je uspio, a zdravlje
     * nije prošlo. Ishod upisuje u {@link Run#outcome}; ne baca.
     */
    private void rollback(Run r, RuntimeException cause) {
        Job job = r.job;
        JobStep s = job.step("Povratak na " + r.t.fromImage());
        boolean[] verified = {false};
        String problem = null;
        Back result = null;
        for (Duration wait : reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = executors.forNode(r.t.spec().node())) {
                ex.write(r.composePath, r.nodeCompose, "0644");
                if (!r.recreated) {
                    s.ok("stari compose.yml vraćen na node; kontejneri nisu dirani i rade sa starim imageom");
                    job.rolledBack();
                    r.outcome = UpgradeRuns.ROLLED_BACK;
                    return;
                }
                String missing = ensureOldImage(ex, r, verified);
                if (missing != null) {
                    problem = missing;
                    result = Back.NO_RESTORE;
                    break;
                }
                ExecResult up = ex.exec(RegistryPull.bounded(TIMEOUT, r.cmd + " up -d --pull never"),
                        TIMEOUT.plusMinutes(1));
                logOutput(job, up);
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    result = Back.NO_RESTORE;
                    break;
                }
                DeployResult d = deployer.waitReady(ex, r.cmd, r.all);
                if (d.ok()) {
                    s.ok("servis radi na " + r.t.fromImage() + ", bez commita");
                    job.rolledBack();
                    r.outcome = UpgradeRuns.ROLLED_BACK;
                    return;
                }
                problem = "stari image nije zdrav: " + d.error();
                result = Back.HEALTH_FAILED;
                break;
            } catch (RuntimeException e) {
                // veza s nodeom: novi pokušaj s novom vezom; snimka se zbog toga nikad ne vraća
                problem = "veza s nodeom: " + message(e);
                job.log("Povratak: " + problem);
            }
        }
        s.fail("Povratak nije uspio: " + problem);
        r.outcome = UpgradeRuns.FAILED;
        String why = result == Back.HEALTH_FAILED ? restoreBlocker(r, cause, verified[0]) : "povratak nije došao do"
                + " provjere zdravlja starog imagea";
        if (why != null) {
            job.log("Snimka se ne vraća automatski (" + why + "). Servis " + r.svc + " možda ne radi: provjeri"
                    + " kontejnere na nodeu " + r.t.spec().node()
                    + (r.backupTs == null ? "." : "; snimka " + r.backupTs + " je sačuvana za ručno vraćanje."));
            return;
        }
        JobStep rs = job.step("Vraćanje snimke " + r.backupTs);
        try {
            RestorePlan p = restore.plan(r.svc, r.backupTs, RestorePlan.ALL, RestorePlan.INPLACE, null);
            restore.run(p, r.user, job);
            rs.ok("servis vraćen na snimku prije nadogradnje");
            job.rolledBack();
            r.outcome = UpgradeRuns.ROLLED_BACK;
        } catch (RuntimeException e) {
            rs.fail("Vraćanje snimke nije uspjelo: " + message(e) + "; snimka " + r.backupTs + " je sačuvana");
        }
    }

    /**
     * Povratak nove glavne verzije Postgresa ({@link PostgresMajorUpgrade#rollback}): stari direktorij podataka i stari
     * image; snimka se ne vraća (stari direktorij su podaci prije nadogradnje). Ne baca.
     */
    private void pgRollback(Run r) {
        try {
            switch (pgMajor.rollback(r.pg, () -> executors.forNode(r.t.spec().node()), reconnectDelays,
                    r.baselineHealthy)) {
                case ROLLED_BACK -> {
                    r.job.rolledBack();
                    r.outcome = UpgradeRuns.ROLLED_BACK;
                }
                // podaci nisu premješteni, servis radi sa starim composeom: kao da posao nije ni krenuo
                case NOTHING_MOVED -> r.pgNothingMoved = true;
                case FAILED -> r.outcome = UpgradeRuns.FAILED;
            }
        } catch (RuntimeException e) {
            r.job.log("Povratak nije uspio: " + message(e));
            r.outcome = UpgradeRuns.FAILED;
        }
    }

    /** Null kad se snimka smije vratiti, inače razlog. */
    private static String restoreBlocker(Run r, RuntimeException cause, boolean oldImageVerified) {
        if (r.backupTs == null) return "nema backupa prije nadogradnje";
        if (!(cause instanceof StepFailed) || (r.phase != Phase.START && r.phase != Phase.HTTPS)) {
            return "nadogradnja nije pala na pokretanju ni HTTPS-u novog imagea, nego: " + message(cause);
        }
        if (!r.baselineHealthy) return "servis ni prije nadogradnje nije bio zdrav";
        if (!oldImageVerified) return "stari image nije potvrđen po ID-u";
        return null;
    }

    /**
     * Stari image mora biti onaj koji je radio prije (po ID-u): tag koji u međuvremenu pokazuje na drugi image
     * ponovno se veže na stari ID ({@code docker tag}). Null kad je u redu (ili ID nije poznat, tada
     * {@code verified} ostaje false), inače poruka; tada se {@code up -d} ne radi (ne smije povući drugi sadržaj).
     */
    private static String ensureOldImage(NodeExecutor ex, Run r, boolean[] verified) {
        if (r.oldImageId == null) return null;
        ExecResult cur = ex.exec("docker image inspect -f '{{.Id}}' " + quote(r.t.fromImage()), Duration.ofMinutes(1));
        if (cur.ok() && cur.stdout().strip().equals(r.oldImageId)) {
            verified[0] = true;
            return null;
        }
        ExecResult has = ex.exec("docker image inspect -f '{{.Id}}' " + quote(r.oldImageId), Duration.ofMinutes(1));
        if (!has.ok() || !has.stdout().strip().equals(r.oldImageId)) {
            return "stari image " + r.oldImageId + " više nije na nodeu; ponovni pull taga " + r.t.fromImage()
                    + " mogao bi dati drugi sadržaj, pa se ne radi";
        }
        ExecResult tag = ex.exec("docker tag " + quote(r.oldImageId) + " " + quote(r.t.fromImage()),
                Duration.ofMinutes(1));
        if (!tag.ok()) return "docker tag starog imagea nije uspio: " + tail(tag);
        verified[0] = true;
        return null;
    }

    private static void sleep(Duration d) {
        if (d.isZero()) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void up(NodeExecutor ex, Job job, JobStep s, String command) {
        ExecResult r = ex.exec(RegistryPull.bounded(TIMEOUT, command), TIMEOUT.plusMinutes(1));
        logOutput(job, r);
        if (!r.ok()) fail(s, command.substring(command.indexOf(" up ") + 1) + " nije uspio: " + tail(r));
    }

    private void ready(NodeExecutor ex, JobStep s, String cmd, List<String> containers) {
        DeployResult d = deployer.waitReady(ex, cmd, containers);
        if (!d.ok()) fail(s, d.error());
    }

    private static void removeMarker(NodeExecutor ex, Job job, String marker) {
        try {
            ExecResult r = inNode(ex, "rm -f -- " + quote(marker));
            if (!r.ok()) job.log("Brisanje oznake " + marker + " nije uspjelo (raspored je preskače nakon "
                    + BackupScript.RESTORE_MARKER_MAX_AGE_MINUTES / 60 + " h): " + tail(r));
        } catch (RuntimeException e) {
            job.log("Brisanje oznake " + marker + " nije uspjelo (raspored je preskače nakon "
                    + BackupScript.RESTORE_MARKER_MAX_AGE_MINUTES / 60 + " h): " + message(e));
        }
    }

    /** Skripta u kontejneru {@code spaas-node} (ondje je {@code /backups}). */
    private static ExecResult inNode(NodeExecutor ex, String script) {
        return ex.exec("docker exec " + NODE_PROJECT + " bash -c " + quote(script), Duration.ofMinutes(2));
    }

    private static void fail(JobStep s, String msg) {
        s.fail(msg);
        throw new StepFailed(msg);
    }

    private static void logOutput(Job job, ExecResult r) {
        String out = (r.stdout().strip() + "\n" + r.stderr().strip()).strip();
        if (!out.isEmpty()) job.log(out.length() <= 4000 ? out : "…" + out.substring(out.length() - 4000));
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
