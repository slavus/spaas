package net.slavus.spaas.change;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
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
import net.slavus.spaas.repo.CommitTrailers;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.upgrade.DataDirShell;
import net.slavus.spaas.upgrade.KeptDirs;
import net.slavus.spaas.upgrade.RegistryPull;
import org.jboss.logging.Logger;

/**
 * Premještanje usklađenog servisa na drugi node (spec 17, Postavke: okvir „node“) kao posao. Nodeovi nemaju SSH jedan
 * prema drugom, pa podaci idu kroz offsite cilj backupa: hladna snimka na izvoru (servis ostaje zaustavljen), restic na
 * cilju s vjerodajnicama backupa ciljnog noda ({@link RestoreService#restoreOnto}: samo podaci, aplikacija se ne
 * pokreće), commit s novim nodeom kroz {@link ChangeService} (compose i {@code hostPort} za cilj, primjena, Caddy ruta
 * prema novom upstreamu), HTTPS, backup na cilju, pa gašenje izvora i premještanje {@code <base>/<svc>} u
 * {@code <base>/.spaas-moved/<svc>-<ts>} (čuva se {@value #KEEP_DAYS} dana, {@code /backups/<svc>}
 * {@value #BACKUPS_KEEP_DAYS} dana, {@link KeptDirs}).
 *
 * <p>Posao drži {@link NodeOps} oba noda (uvijek abecednim redom, {@code claimWaiting} izvan RepoLocka) i
 * {@link ServiceBusy} servisa cijelo vrijeme. Izvor ostaje netaknut dok cilj nije zdrav i commit pushan. Povratak:
 * <ul>
 *   <li>greška prije commita: na cilju {@code down} i brisanje {@code <base>/<svc>} (samo kad ga je stvorio ovaj posao),
 *       izvor {@code up -d};</li>
 *   <li>greška nakon commita (primjena, HTTPS): novi commit vraća izvorni node (ChangeService, primjena pokreće izvor i
 *       vraća Caddy rutu), cilj ide u {@code down}, a njegov direktorij u {@code .spaas-moved/} ({@value #KEEP_DAYS}
 *       dana).</li>
 * </ul>
 * Faza posla je trajno zapisana ({@link MoveRuns}) prije svakog koraka koji nešto mijenja; nakon pada kontrolera izvor
 * se ponovno pokreće ako commit s novim nodeom nije pushan ({@link #reconcile}).
 */
@ApplicationScoped
public class ServiceMove {

    /** Kandidat za premještanje: RAM ({@code null} kad nije poznat) i upozorenja; {@code fits}: servis stane. */
    public record Candidate(String node, Long availableMb, long reservedMb, Long totalMb, boolean fits,
            List<Violation> warnings) {
        public Candidate {
            warnings = List.copyOf(warnings);
        }
    }

    /**
     * Pregled premještanja: veličina {@code _data} na izvoru ({@code null} kad {@code du} nije uspio, tada
     * {@code note}), procjena zastoja u sekundama i ostali nodeovi.
     */
    public record MoveOptions(Long dataBytes, Integer downtimeSeconds, List<Candidate> candidates, String note) {
        public MoveOptions {
            candidates = List.copyOf(candidates);
        }
    }

    public static final String BUSY_REASON = "premještanje u tijeku";
    /** Razlog upisa u {@code kept_dir}. */
    public static final String REASON = "move";
    static final int KEEP_DAYS = 7;
    static final int BACKUPS_KEEP_DAYS = 30;
    /** Protok kad nema izmjerenog (40 MB/s). */
    static final double DEFAULT_RATE = 40_000_000d;
    /** Upozorenja kandidata koja ne priječe premještanje. */
    public static final Set<String> SOFT_WARNINGS = Set.of("LOW_RAM", "NODE_CORDONED");
    static final Duration TIMEOUT = Duration.ofMinutes(10);
    static final Duration SHORT = Duration.ofMinutes(1);
    static final Duration DU_TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern DIGITS = Pattern.compile("^\\d+$");
    private static final Pattern INODE = Pattern.compile("^\\d+:\\d+$");
    private static final Logger LOG = Logger.getLogger(ServiceMove.class);

    /** Provjeren zahtjev. */
    private record Target(ClusterState state, ServiceSpec spec, byte[] compose, String source, String target,
            String sourceBase, String targetBase) {}

    /** Korak posla nije uspio (naš ishod provjere). */
    static final class StepFailed extends IllegalStateException {
        StepFailed(String msg) {
            super(msg);
        }
    }

    /** Stanje jednog posla. */
    private static final class Run {
        final Job job;
        final Target t;
        final String user;
        final String svc;
        final String srcCmd;
        final String tgtCmd;
        final String ts = KeptDirs.ts(Instant.now());
        final List<String> containers;
        String backupTs;
        boolean httpsBaselineOk;
        boolean targetCreated;
        String commit;
        String outcome = MoveRuns.ABORTED;
        String detail;

        Run(Job job, Target t, String user) {
            this.job = job;
            this.t = t;
            this.user = user;
            this.svc = t.spec().name();
            this.srcCmd = ComposeCmd.of(t.sourceBase(), svc);
            this.tgtCmd = ComposeCmd.of(t.targetBase(), svc);
            this.containers = ComposeFile.parse(t.compose()).containers();
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final NodeOps nodeOps;
    private final ServiceBusy busy;
    private final ChangeService changes;
    private final RestoreService restore;
    private final BackupStatusService backups;
    private final BackupInstaller installer;
    private final KeptDirs kept;
    private final MoveRuns runs;
    private final ApplyState applyState;
    private final Predicate<String> drifted;
    private final Function<String, ServiceCreation.NodeMemory> memory;
    private final ServiceDeployer deployer;
    private final int httpsAttempts;
    private final Duration httpsDelay;
    /** Čekanja prije svakog pokušaja na izvoru nakon greške (nova SSH veza); testovi ih skraćuju. */
    volatile List<Duration> reconnectDelays = List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15));

    @Inject
    public ServiceMove(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            ChangeService changes, RestoreService restore, BackupStatusService backups, BackupInstaller installer,
            KeptDirs kept, MoveRuns runs, ApplyState applyState, DriftService drift, NodeService nodes) {
        this(git, executors, jobs, nodeOps, busy, changes, restore, backups, installer, kept, runs, applyState,
                svc -> drift.find(net.slavus.spaas.drift.Drift.SERVICE, svc).isPresent(), n -> {
                    NodeService.Memory m = nodes.cachedMemory(n);
                    return new ServiceCreation.NodeMemory(m.totalMb(), m.availableMb());
                }, new ServiceDeployer(), 24, Duration.ofSeconds(5));
    }

    /**
     * {@code busy} i {@code nodeOps} moraju biti isti kao u ChangeService, RestoreService i watcheru;
     * {@code drifted}: servis ima prijavljen drift; {@code memory}: RAM noda iz predmemorije.
     */
    public ServiceMove(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            ChangeService changes, RestoreService restore, BackupStatusService backups, BackupInstaller installer,
            KeptDirs kept, MoveRuns runs, ApplyState applyState, Predicate<String> drifted,
            Function<String, ServiceCreation.NodeMemory> memory, ServiceDeployer deployer, int httpsAttempts,
            Duration httpsDelay) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.changes = changes;
        this.restore = restore;
        this.backups = backups;
        this.installer = installer;
        this.kept = kept;
        this.runs = runs;
        this.applyState = applyState;
        this.drifted = drifted;
        this.memory = memory;
        this.deployer = deployer;
        this.httpsAttempts = httpsAttempts;
        this.httpsDelay = httpsDelay;
    }

    // ---- pregled ----

    /**
     * Zastoj u sekundama: {@code 60 + 3 * bytes / rate} (snimka, restic na cilju, restore); {@code rate} je izmjereni
     * protok zadnje uspješne snimke u B/s, inače {@value #DEFAULT_RATE}.
     */
    public static int estimateSeconds(long bytes, Double measuredBytesPerSec) {
        double rate = measuredBytesPerSec == null || measuredBytesPerSec <= 0 ? DEFAULT_RATE : measuredBytesPerSec;
        double s = 60 + 3 * Math.max(0, bytes) / rate;
        return s >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.round(s);
    }

    /**
     * Veličina podataka, procjena zastoja i ostali nodeovi s RAM-om ({@code reservedMb}: zbroj limita servisa na
     * nodeu; {@code fits}: slobodni RAM, a kad nije poznat ukupni bez rezerviranog, pokriva limite servisa) i
     * upozorenjima ({@code LOW_RAM}, {@code NODE_CORDONED}; ostala, npr. {@code EDGE_SERVICES_DISABLED}, priječe
     * premještanje).
     */
    public MoveOptions options(String svc) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = managed(state, svc);
        NodeConfig src = state.nodes().get(spec.node());
        long need = limitsMb(state.compose(svc));
        Long bytes = null;
        String note = null;
        if (src == null) {
            note = "Node " + spec.node() + " ne postoji u nodes/";
        } else {
            String data = base(src, state.cluster()) + "/" + svc + "/_data";
            try (NodeExecutor ex = executors.forNode(src.name())) {
                ExecResult r = ex.exec("du -sb -- " + quote(data) + " | cut -f1", DU_TIMEOUT);
                String out = r.stdout().strip();
                if (r.ok() && DIGITS.matcher(out).matches()) {
                    bytes = Long.parseLong(out);
                } else {
                    note = "Veličina " + data + " nije pročitana: " + tail(r);
                }
            } catch (RuntimeException e) {
                note = "Veličina " + data + " nije pročitana: " + message(e);
            }
        }
        List<Candidate> candidates = new ArrayList<>();
        for (String n : state.nodes().keySet().stream().sorted().toList()) {
            if (!n.equals(spec.node())) candidates.add(candidate(state, spec, n, need));
        }
        return new MoveOptions(bytes, bytes == null ? null : estimateSeconds(bytes, measuredRate(svc)), candidates,
                note);
    }

    /** Protok zadnje uspješne snimke ({@code sizeBytes / durationSec}) ili null. */
    private Double measuredRate(String svc) {
        try {
            return backups.snapshots(svc).stream()
                    .filter(s -> "ok".equals(s.status()) && s.sizeBytes() != null && s.durationSec() != null
                            && s.sizeBytes() > 0 && s.durationSec() > 0)
                    .findFirst().map(s -> (double) s.sizeBytes() / s.durationSec()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Candidate candidate(ClusterState state, ServiceSpec spec, String name, long need) {
        NodeConfig node = state.nodes().get(name);
        ServiceCreation.NodeMemory m = memory.apply(name);
        Long avail = m == null ? null : m.availableMb();
        Long total = m != null && m.totalMb() != null ? m.totalMb() : node.hw() == null ? null : node.hw().memMb();
        long reserved = 0;
        for (ServiceSpec other : state.services().values()) {
            if (name.equals(other.node()) && !other.name().equals(spec.name())) {
                reserved += limitsMb(state.compose(other.name()));
            }
        }
        boolean fits = avail != null ? avail >= need : total == null || total - reserved >= need;
        List<Violation> warnings = new ArrayList<>(placementProblems(state, spec, node));
        if (!node.acceptsNewServices()) {
            warnings.add(new Violation("NODE_CORDONED", null, "Node " + name + " je isključen iz smještaja novih"
                    + " servisa (ne smještaj nove); premještanje je ipak moguće."));
        }
        if (!fits) {
            warnings.add(new Violation("LOW_RAM", null, "Node " + name + " ima " + (avail != null ? avail
                    + " MB slobodnog" : (total - reserved) + " MB nerezerviranog") + " RAM-a, a limiti servisa "
                    + spec.name() + " traže " + need + " MB."));
        }
        return new Candidate(name, avail, reserved, total, fits, warnings);
    }

    /** Pravila spremanja ({@link ChangeChecks#preCheck}, compose) za servis na nodeu {@code node}. */
    private static List<Violation> placementProblems(ClusterState state, ServiceSpec spec, NodeConfig node) {
        ServiceSpec moved = movedSpec(spec, node.name());
        ChangeService.Placed placed = ChangeService.placeOnNode(moved, movedCompose(state, spec,
                state.compose(spec.name()), node), spec, state, node, false);
        List<Violation> out = new ArrayList<>();
        try {
            NodeConfig n = ChangeChecks.preCheck(spec.name(), placed.spec(), state);
            ChangeChecks.validateCompose(placed.compose(), placed.spec(), state, n);
        } catch (ValidationException e) {
            out.addAll(e.violations());
        }
        return out;
    }

    // ---- pokretanje ----

    /**
     * Provjerava zahtjev, zauzima oba noda abecednim redom ({@code claimWaiting}, izvan RepoLocka) i servis te
     * pokreće posao; vraća id posla.
     *
     * @throws ValidationException SERVICE_UNMANAGED, MOVE_SAME_NODE, MOVE_NEEDS_OFFSITE, DATA_DIR_NOT_EMPTY,
     *         CONFIRM_MISMATCH, SERVICE_NOT_IN_SYNC, BACKUP_RUNNING i greške {@link ChangeChecks#preCheck} za cilj
     * @throws ServiceBusyException servis je zauzet
     * @throws net.slavus.spaas.node.NodeBusyException na jednom od nodeova radi druga operacija
     */
    public String start(String svc, String targetNode, String confirmName, String user) {
        Target first = resolve(RepoLock.run(() -> ClusterState.load(git)), svc, targetNode);
        if (!svc.equals(confirmName)) {
            throw invalid("CONFIRM_MISMATCH", "Za premještanje upiši ime servisa (" + svc + ")");
        }
        refuseOutOfSync(svc);
        refuseWhileBackupRunning(svc);
        if (targetDirExists(first) == Boolean.TRUE) {
            throw targetNotEmpty(first);
        }
        List<String> order = List.of(first.source(), first.target()).stream().sorted().toList();
        String what = "premještanje " + svc + " (" + first.source() + " na " + first.target() + ")";
        List<String> claimed = new ArrayList<>();
        boolean claimedBusy = false;
        try {
            for (String n : order) {
                nodeOps.claimWaiting(n, what);
                claimed.add(n);
            }
            if (!busy.claim(svc, BUSY_REASON)) {
                throw new ServiceBusyException(svc, busy.reason(svc).orElse("zauzet"));
            }
            claimedBusy = true;
            // nakon zauzimanja: spremanje koje je bilo u tijeku je gotovo, a novo se odbija (ServiceBusy)
            Target t = RepoLock.run(() -> {
                git.fetchAndFastForward();
                return resolve(ClusterState.load(git), svc, targetNode);
            });
            if (!t.source().equals(first.source())) {
                throw new ConflictException(git.head());
            }
            refuseOutOfSync(svc);
            refuseWhileBackupRunning(svc);
            return jobs.start("Premještanje servisa " + svc + " (" + t.source() + " na " + t.target() + ")", user,
                    job -> {
                        Run run = new Run(job, t, user);
                        try {
                            runs.start(job.id(), svc, t.source(), t.target());
                            nodeOps.asOwner(order.get(0), () -> nodeOps.asOwner(order.get(1),
                                    () -> busy.asOwner(svc, () -> {
                                        run(run);
                                        return null;
                                    })));
                        } finally {
                            try {
                                runs.done(job.id(), run.outcome, run.detail);
                            } catch (RuntimeException e) {
                                LOG.warnf("Zapis kraja premještanja %s nije uspio: %s", svc, e.getMessage());
                            }
                            busy.release(svc);
                            order.forEach(nodeOps::release);
                        }
                    });
        } catch (RuntimeException e) {
            if (claimedBusy) busy.release(svc);
            claimed.forEach(nodeOps::release);
            throw e;
        }
    }

    private Target resolve(ClusterState state, String svc, String targetNode) {
        ServiceSpec spec = managed(state, svc);
        if (targetNode == null || !ServiceName.isValid(targetNode)) {
            throw new IllegalArgumentException("Neispravno ime noda: " + targetNode);
        }
        if (targetNode.equals(spec.node())) {
            throw invalid("MOVE_SAME_NODE", "Servis " + svc + " je već na nodeu " + targetNode);
        }
        NodeConfig src = state.nodes().get(spec.node());
        if (src == null) throw new IllegalArgumentException("Node ne postoji u nodes/: " + spec.node());
        ClusterConfig.BackupTarget backup = state.cluster().backup();
        if (backup == null || backup.url() == null || backup.url().isBlank()) {
            throw invalid("MOVE_NEEDS_OFFSITE", "Premještanje prenosi snimku kroz offsite cilj backupa (nodeovi nemaju"
                    + " SSH jedan prema drugom), a cilj backupa nije postavljen u cluster.yml");
        }
        NodeConfig target = state.nodes().get(targetNode);
        if (target == null) {
            throw invalid("NODE_NOT_FOUND", "Node ne postoji u nodes/: " + targetNode);
        }
        byte[] compose = state.compose(svc);
        if (compose == null) throw new IllegalStateException("Servis " + svc + " nema compose.yml u gitu");
        List<Violation> problems = placementProblems(state, spec, target);
        if (!problems.isEmpty()) throw new ValidationException(problems);
        return new Target(state, spec, compose, spec.node(), targetNode, base(src, state.cluster()),
                base(target, state.cluster()));
    }

    private static ServiceSpec managed(ClusterState state, String svc) {
        ServiceName.validate(svc);
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) throw new ServiceNotFoundException(svc);
        if (!spec.isManaged()) {
            throw invalid("SERVICE_UNMANAGED", "Servis " + svc + " je preuzet i nije usklađen; premještanje je moguće"
                    + " tek nakon usklađivanja.");
        }
        return spec;
    }

    /** True: {@code <base>/<svc>} postoji na cilju; false: ne postoji; null: nije provjereno (SSH). */
    private Boolean targetDirExists(Target t) {
        try (NodeExecutor ex = executors.forNode(t.target())) {
            ExecResult r = ex.exec(existsCommand(t), SHORT);
            return r.exitCode() == 0 ? Boolean.TRUE : r.exitCode() == 1 ? Boolean.FALSE : null;
        } catch (RuntimeException e) {
            LOG.debugf("Provjera direktorija na %s nije uspjela: %s", t.target(), e.getMessage());
            return null;
        }
    }

    private static String existsCommand(Target t) {
        String d = quote(t.targetBase() + "/" + t.spec().name());
        return "if [ -e " + d + " ] || [ -L " + d + " ]; then exit 0; else exit 1; fi";
    }

    private static ValidationException targetNotEmpty(Target t) {
        return invalid("DATA_DIR_NOT_EMPTY", "Na nodeu " + t.target() + " već postoji " + t.targetBase() + "/"
                + t.spec().name() + " (ostatak prijašnjeg servisa?). Premjesti ili obriši taj direktorij na nodeu,"
                + " pa ponovi premještanje.");
    }

    private void refuseOutOfSync(String svc) {
        String problem = drifted.test(svc) ? "Servis " + svc + " ima drift (node se razlikuje od gita); najprije ga"
                + " prihvati ili pregazi, pa premjesti."
                : applyState.commitOnly(svc).isPresent() ? "Servis " + svc + " ima commitanu, a neprimijenjenu"
                        + " promjenu; najprije je primijeni."
                : applyState.pendingServices().contains(svc) ? "Primjena servisa " + svc + " s remotea još čeka ili"
                        + " nije uspjela; najprije je dovrši." : null;
        if (problem != null) throw invalid("SERVICE_NOT_IN_SYNC", problem);
    }

    private void refuseWhileBackupRunning(String svc) {
        if ("running".equals(backups.state(svc).state())) {
            throw invalid("BACKUP_RUNNING", "Backup servisa " + svc + " upravo radi; premještanje čeka backup."
                    + " Pokušaj ponovno kad završi.");
        }
    }

    // ---- posao ----

    private void run(Run r) {
        Job job = r.job;
        Target t = r.t;
        // 0.-2. izvor: stanje, skripta backupa, hladna snimka (servis ostaje zaustavljen)
        try (NodeExecutor src = executors.forNode(t.source())) {
            prepare(src, r);
            JobStep s = job.step("Instalacija skripte backupa na nodeu " + t.source());
            installer.installService(r.svc);
            String error = installer.errors().get(r.svc);
            if (error != null) {
                fail(s, "Skripta backupa nije instalirana, premještanje nije krenulo (ništa nije promijenjeno): "
                        + error);
            }
            s.ok("");
            // trajni zapis prije zaustavljanja: nakon pada kontrolera izvor se vraća u rad
            runs.phase(job.id(), MoveRuns.STOPPED);
            try {
                r.backupTs = backups.runForMove(src, job, r.svc);
                job.log("Snimka za premještanje: " + r.backupTs + " (servis " + r.svc + " je zaustavljen)");
            } catch (RuntimeException e) {
                sourceBack(r, "Backup prije premještanja nije uspio: " + message(e));
                throw e;
            } finally {
                try {
                    backups.sync(r.svc);
                } catch (RuntimeException e) {
                    LOG.warnf("Sinkronizacija stanja backupa %s nije uspjela: %s", r.svc, e.getMessage());
                }
            }
        }

        // 3. cilj: samo podaci (aplikacija se ne pokreće na praznom _data)
        try {
            runs.phase(job.id(), MoveRuns.TARGET);
            r.targetCreated = true;
            RestorePlan p = restore.planMove(r.svc, r.backupTs, t.target());
            restore.restoreOnto(p, job);
        } catch (RuntimeException e) {
            cleanTarget(r);
            sourceBack(r, "Vraćanje podataka na " + t.target() + " nije uspjelo: " + message(e));
            throw e;
        }

        // 4.-5. commit s novim nodeom (primjena na cilju, Caddy ruta) i HTTPS
        try {
            commit(r);
            runs.phase(job.id(), MoveRuns.COMMITTED);
            if (t.spec().domain() != null) https(r);
        } catch (RuntimeException e) {
            if (r.commit == null) {
                cleanTarget(r);
                sourceBack(r, "Commit nije uspio: " + message(e));
            } else {
                revert(r, message(e));
            }
            throw e;
        }

        // 6. backup na cilju, gašenje i premještanje izvora
        r.outcome = MoveRuns.OK;
        backupOnTarget(r);
        runs.phase(job.id(), MoveRuns.CLEANUP);
        cleanSource(r);
        // servis koji se vratio na node na kojem je prije bio: /backups/<svc> ondje su opet njegove snimke
        try {
            kept.forget(t.target(), KeptDirs.backupsOf(r.svc));
        } catch (RuntimeException e) {
            job.log("Upis " + KeptDirs.backupsOf(r.svc) + " na " + t.target() + " nije obrisan: " + message(e));
        }
        r.detail = t.source() + " na " + t.target() + ", commit " + r.commit;
        job.log("Premještanje gotovo: " + r.svc + " radi na nodeu " + t.target() + " (commit " + r.commit + ")");
    }

    /** Compose na izvoru je onaj iz gita, cilj nema {@code <base>/<svc>}, HTTPS prije promjena. */
    private void prepare(NodeExecutor src, Run r) {
        Target t = r.t;
        JobStep s = r.job.step("Stanje servisa na nodeovima " + t.source() + " i " + t.target());
        byte[] onNode = src.read(t.sourceBase() + "/" + r.svc + "/compose.yml").orElse(null);
        if (onNode == null || !Arrays.equals(onNode, t.compose())) {
            fail(s, "SERVICE_NOT_IN_SYNC: compose.yml na nodeu " + t.source() + (onNode == null ? " ne postoji"
                    : " se razlikuje od gita (drift ili neprimijenjena promjena)") + "; najprije uskladi servis. Ništa"
                    + " nije promijenjeno.");
        }
        Boolean exists;
        try (NodeExecutor tgt = executors.forNode(t.target())) {
            ExecResult e = tgt.exec(existsCommand(t), SHORT);
            exists = e.exitCode() == 0 ? Boolean.TRUE : e.exitCode() == 1 ? Boolean.FALSE : null;
        }
        if (exists == null) fail(s, "Direktorij " + t.targetBase() + "/" + r.svc + " na " + t.target() + " nije"
                + " provjeren; ništa nije promijenjeno");
        if (exists) fail(s, targetNotEmpty(t).violations().getFirst().message() + " Ništa nije promijenjeno.");
        if (t.spec().domain() != null) {
            HttpsProbe.Result h = HttpsProbe.check(executors, t.state(), t.spec().domain(), 2, httpsDelay);
            r.httpsBaselineOk = h instanceof HttpsProbe.Ok;
            if (!r.httpsBaselineOk) {
                r.job.log("Upozorenje: prije premještanja " + h.message() + "; HTTPS neće odlučivati o povratku.");
            }
        }
        s.ok("compose.yml odgovara gitu, " + t.targetBase() + "/" + r.svc + " na " + t.target() + " ne postoji");
    }

    /** Commit kroz ChangeService (vlasnik oba noda i servisa): compose i hostPort za cilj, primjena, Caddy. */
    private void commit(Run r) {
        Target t = r.t;
        JobStep s = r.job.step("Commit s nodeom " + t.target() + " i primjena");
        String head = RepoLock.run(() -> {
            git.fetchAndFastForward();
            return git.head();
        });
        ClusterState now = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec current = now.services().get(r.svc);
        if (current == null || !current.isManaged() || !t.source().equals(current.node())
                || !Arrays.equals(t.compose(), now.compose(r.svc))) {
            fail(s, "Servis " + r.svc + " se u gitu u međuvremenu promijenio (obrisan, premješten ili izmijenjen);"
                    + " premještanje se vraća");
        }
        Map<String, String> trailers = Map.of(CommitTrailers.BACKUP, r.backupTs);
        ChangeResult res;
        try {
            res = changes.save(new ChangeRequest(r.svc, movedCompose(now, current, t.compose(),
                    now.nodes().get(t.target())), movedSpec(current, t.target()), null,
                    r.svc + ": premješten s " + t.source() + " na " + t.target(), true, head, r.user, false, false, null,
                    trailers));
        } catch (RuntimeException e) {
            Optional<String> landed = landedOn(r.svc, t.target());
            if (landed.isEmpty()) {
                fail(s, "Commit nije uspio: " + message(e));
            }
            // push je javio grešku, ali remote ima commit: primjena nije izvedena
            r.commit = landed.get();
            fail(s, "Push je javio grešku (" + message(e) + "), ali remote ima commit " + r.commit
                    + "; primjena nije izvedena");
            return;
        }
        r.commit = res.commit();
        r.job.log("commit " + res.commit());
        if (!res.applied()) {
            fail(s, "Commit " + res.commit() + " je pushan, ali primjena na " + t.target() + " nije uspjela: "
                    + res.applyError());
        }
        s.ok("commit " + res.commit() + ", servis radi na " + t.target());
    }

    /** Remote HEAD ima servis na nodeu {@code node}: id commita servisa. */
    private Optional<String> landedOn(String svc, String node) {
        try {
            return RepoLock.run(() -> {
                git.fetchAndFastForward();
                ServiceSpec s = ClusterState.load(git).services().get(svc);
                if (s == null || !node.equals(s.node())) return Optional.<String>empty();
                var log = git.log(1, RepoPaths.serviceDir(svc));
                return log.isEmpty() ? Optional.<String>empty() : Optional.of(log.getFirst().id());
            });
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private void https(Run r) {
        String domain = r.t.spec().domain();
        JobStep s = r.job.step("Provjera HTTPS-a");
        ClusterState now = RepoLock.run(() -> ClusterState.load(git));
        if (!r.httpsBaselineOk) {
            HttpsProbe.Result h = HttpsProbe.check(executors, now, domain, 1, Duration.ZERO);
            s.ok("upozorenje: " + h.message() + " (ni prije premještanja nije radio, ne odlučuje o povratku)");
            return;
        }
        HttpsProbe.Result h = HttpsProbe.check(executors, now, domain, httpsAttempts, httpsDelay);
        switch (h) {
            case HttpsProbe.Ok ok -> s.ok(ok.message());
            case HttpsProbe.BadStatus bad -> fail(s, bad.message());
            case HttpsProbe.Unreachable u -> {
                r.job.log("Upozorenje: " + u.message());
                s.ok("upozorenje: " + u.message());
            }
        }
    }

    /** Skripta, raspored i restic lozinka prate servis na cilj; izvor gubi svoje. Ne baca. */
    private void backupOnTarget(Run r) {
        JobStep s = r.job.step("Backup na nodeu " + r.t.target());
        List<String> problems = new ArrayList<>();
        try {
            installer.uninstallService(r.t.source(), r.svc);
        } catch (RuntimeException e) {
            problems.add("skripta na " + r.t.source() + " nije uklonjena: " + message(e));
        }
        installer.installService(r.svc);
        String error = installer.errors().get(r.svc);
        if (error != null) problems.add("instalacija na " + r.t.target() + ": " + error);
        if (problems.isEmpty()) {
            s.ok("skripta i raspored na " + r.t.target());
        } else {
            r.job.log("Upozorenje: " + String.join("; ", problems));
            s.ok("upozorenje: " + String.join("; ", problems));
        }
    }

    /**
     * Izvor: {@code down} (bez {@code -v}), pa {@code <base>/<svc>} preimenovanjem u
     * {@code <base>/.spaas-moved/<svc>-<ts>} (upis s inodeom prije preimenovanja) i {@code /backups/<svc>} na
     * {@value #BACKUPS_KEEP_DAYS} dana. Neuspjeh ostavlja direktorij na mjestu s pažnjom; servis je već premješten,
     * pa posao ne pada. Ne baca.
     */
    private void cleanSource(Run r) {
        Target t = r.t;
        JobStep s = r.job.step("Gašenje servisa na nodeu " + t.source());
        String dir = t.sourceBase() + "/" + r.svc;
        String dest = t.sourceBase() + "/.spaas-moved/" + r.svc + "-" + r.ts;
        String problem = null;
        for (Duration wait : reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = executors.forNode(t.source())) {
                ExecResult down = ex.exec(RegistryPull.bounded(TIMEOUT, r.srcCmd + " down"), TIMEOUT.plusMinutes(1));
                if (!down.ok()) {
                    problem = "docker compose down nije uspio: " + tail(down);
                    break;
                }
                ExecResult pre = ex.exec(DataDirShell.bounded(Duration.ofMinutes(5),
                        DataDirShell.movePreflight(dir, dest)), Duration.ofMinutes(6));
                String inode = pre.stdout().strip();
                if (!pre.ok() || !INODE.matcher(inode).matches()) {
                    problem = "provjera prije premještanja direktorija nije prošla: " + tail(pre);
                    break;
                }
                kept.keep(r.svc, t.source(), dest, REASON, kept.today().plusDays(KEEP_DAYS), inode, KeptDirs.ROLE_OLD,
                        null);
                ExecResult mv = ex.exec(DataDirShell.bounded(Duration.ofMinutes(5), DataDirShell.putAside(dir, dest,
                        inode)), Duration.ofMinutes(6));
                if (!mv.ok()) {
                    if (mv.exitCode() == DataDirShell.NOT_MOVED_EXIT
                            || mv.exitCode() == DataDirShell.RENAME_FAILED_EXIT) {
                        kept.forget(t.source(), dest);
                    }
                    problem = "premještanje " + dir + " nije uspjelo: " + tail(mv);
                    break;
                }
                kept.keep(r.svc, t.source(), KeptDirs.backupsOf(r.svc), REASON,
                        kept.today().plusDays(BACKUPS_KEEP_DAYS));
                s.ok(dir + " je u " + dest + " (" + KEEP_DAYS + " dana), " + KeptDirs.backupsOf(r.svc) + " "
                        + BACKUPS_KEEP_DAYS + " dana");
                return;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
                r.job.log("Gašenje izvora: " + problem);
            }
        }
        try {
            kept.hold(r.svc, t.source(), dir, "servis je premješten na " + t.target() + ", ali izvor nije počišćen ("
                    + problem + ")");
        } catch (RuntimeException e) {
            LOG.warnf("Upis izvora %s nije uspio: %s", dir, e.getMessage());
        }
        r.job.log("Upozorenje: " + problem + "; " + dir + " na " + t.source() + " ostaje (vidi pažnju servisa)");
        s.ok("upozorenje: " + problem);
    }

    // ---- povratak ----

    /**
     * Prije commita: izvor {@code up -d} preko nove veze (uz ponovne pokušaje); ishod u {@link Run#outcome}. Ne baca.
     */
    private void sourceBack(Run r, String why) {
        r.detail = why;
        if (startSource(r)) {
            r.job.rolledBack();
            r.outcome = MoveRuns.ROLLED_BACK;
        } else {
            r.outcome = MoveRuns.FAILED;
        }
    }

    private boolean startSource(Run r) {
        JobStep s = r.job.step("Ponovno pokretanje na nodeu " + r.t.source());
        String problem = null;
        for (Duration wait : reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = executors.forNode(r.t.source())) {
                ExecResult up = ex.exec(RegistryPull.bounded(TIMEOUT, r.srcCmd + " up -d --pull never"),
                        TIMEOUT.plusMinutes(1));
                log(r.job, up);
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    break;
                }
                DeployResult d = deployer.waitReady(ex, r.srcCmd, r.containers);
                if (d.ok()) {
                    s.ok("servis radi na " + r.t.source() + ", bez commita");
                    return true;
                }
                problem = "servis nije zdrav: " + d.error();
                break;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
                r.job.log("Pokretanje izvora: " + problem);
            }
        }
        s.fail("Servis na " + r.t.source() + " nije ponovno pokrenut: " + problem);
        return false;
    }

    /** Cilj: {@code down} i brisanje {@code <base>/<svc>} koji je stvorio ovaj posao. Ne baca. */
    private void cleanTarget(Run r) {
        if (!r.targetCreated) return;
        Target t = r.t;
        JobStep s = r.job.step("Čišćenje na nodeu " + t.target());
        String dir = t.targetBase() + "/" + r.svc;
        String d = quote(dir);
        try (NodeExecutor ex = executors.forNode(t.target())) {
            ExecResult down = ex.exec("if [ -f " + quote(dir + "/compose.yml") + " ]; then " + r.tgtCmd
                    + " down; fi", TIMEOUT);
            log(r.job, down);
            ExecResult rm = ex.exec("if [ -L " + d + " ]; then echo 'simbolička veza' >&2; exit 5; fi; if [ -e " + d
                    + " ]; then rm -rf -- " + d + "; fi", TIMEOUT);
            if (!rm.ok()) {
                s.fail(dir + " nije obrisan: " + tail(rm));
                return;
            }
            s.ok(dir + " obrisan");
        } catch (RuntimeException e) {
            s.fail(dir + " na " + t.target() + " nije počišćen: " + message(e) + "; obriši ga ručno");
        }
    }

    /**
     * Nakon commita: novi commit vraća izvorni node (ChangeService s primjenom pokreće izvor i vraća Caddy rutu), pa
     * cilj ide u {@code down}, a njegov direktorij u {@code .spaas-moved/}. Ne baca.
     */
    private void revert(Run r, String why) {
        Target t = r.t;
        r.detail = why;
        JobStep s = r.job.step("Povratak na node " + t.source());
        ChangeResult res;
        try {
            String head = RepoLock.run(() -> {
                git.fetchAndFastForward();
                return git.head();
            });
            res = changes.save(new ChangeRequest(r.svc, t.compose(), t.spec(), null, r.svc
                    + ": premještanje na " + t.target() + " vraćeno", true, head, r.user, false, false, null,
                    Map.of()));
        } catch (RuntimeException e) {
            s.fail("Commit povratka nije uspio: " + message(e) + "; servis ostaje na " + t.target() + ", a izvor je"
                    + " zaustavljen");
            r.outcome = MoveRuns.FAILED;
            r.detail = why + "; commit povratka nije uspio: " + message(e);
            return;
        }
        r.job.log("commit povratka " + res.commit());
        boolean sourceUp = res.applied();
        if (!sourceUp) {
            r.job.log("Primjena povratka nije uspjela (" + res.applyError() + "); pokreće se izvor");
            sourceUp = startSource(r);
        }
        if (!sourceUp) {
            s.fail("Commit povratka " + res.commit() + " je pushan, ali izvor nije pokrenut: " + res.applyError());
            r.outcome = MoveRuns.FAILED;
            r.detail = why + "; izvor nije pokrenut";
            return;
        }
        s.ok("commit " + res.commit() + ", servis radi na " + t.source());
        moveTargetAside(r);
        // primjena commita premještanja instalirala je backup na cilju; ondje servisa više nema
        try {
            installer.uninstallService(t.target(), r.svc);
        } catch (RuntimeException e) {
            r.job.log("Upozorenje: skripta backupa na " + t.target() + " nije uklonjena: " + message(e));
        }
        r.job.rolledBack();
        r.outcome = MoveRuns.ROLLED_BACK;
    }

    /** Cilj nakon povratka: {@code down} i direktorij u {@code .spaas-moved/} na {@value #KEEP_DAYS} dana. Ne baca. */
    private void moveTargetAside(Run r) {
        Target t = r.t;
        JobStep s = r.job.step("Gašenje na nodeu " + t.target());
        String dir = t.targetBase() + "/" + r.svc;
        String dest = t.targetBase() + "/.spaas-moved/" + r.svc + "-" + r.ts;
        try (NodeExecutor ex = executors.forNode(t.target())) {
            ExecResult down = ex.exec(RegistryPull.bounded(TIMEOUT, r.tgtCmd + " down"), TIMEOUT.plusMinutes(1));
            if (!down.ok()) {
                s.fail("docker compose down na " + t.target() + " nije uspio: " + tail(down));
                return;
            }
            ExecResult pre = ex.exec(DataDirShell.bounded(Duration.ofMinutes(5), DataDirShell.movePreflight(dir,
                    dest)), Duration.ofMinutes(6));
            String inode = pre.stdout().strip();
            if (!pre.ok() || !INODE.matcher(inode).matches()) {
                s.ok("upozorenje: " + dir + " ostaje na " + t.target() + " (" + tail(pre) + "); obriši ga ručno");
                return;
            }
            kept.keep(r.svc, t.target(), dest, REASON, kept.today().plusDays(KEEP_DAYS), inode, KeptDirs.ROLE_OLD,
                    null);
            ExecResult mv = ex.exec(DataDirShell.bounded(Duration.ofMinutes(5), DataDirShell.putAside(dir, dest,
                    inode)), Duration.ofMinutes(6));
            if (!mv.ok()) {
                if (mv.exitCode() == DataDirShell.NOT_MOVED_EXIT || mv.exitCode() == DataDirShell.RENAME_FAILED_EXIT) {
                    kept.forget(t.target(), dest);
                }
                s.ok("upozorenje: " + dir + " ostaje na " + t.target() + " (" + tail(mv) + "); obriši ga ručno");
                return;
            }
            s.ok(dir + " je u " + dest + " (" + KEEP_DAYS + " dana)");
        } catch (RuntimeException e) {
            s.fail("Gašenje na " + t.target() + " nije uspjelo: " + message(e));
        }
    }

    // ---- nakon pada kontrolera ----

    void onStart(@Observes StartupEvent ev) {
        Thread.ofVirtual().name("move-reconcile").start(() -> {
            try {
                reconcile();
            } catch (RuntimeException e) {
                LOG.warn("Usklađivanje prekinutih premještanja nije uspjelo", e);
            }
        });
    }

    /**
     * Premještanja prekinuta padom kontrolera: red postaje {@code interrupted} (pažnja servisa). Ako je izvor mogao
     * ostati zaustavljen, a git (nakon dohvata s remotea) servis i dalje drži na izvoru, izvor se pokreće
     * ({@code up -d --pull never}); ako commit s novim nodeom postoji, izvor ostaje zaustavljen. Djelomični direktorij
     * na cilju se ne briše automatski (navodi ga pažnja).
     */
    void reconcile() {
        for (MoveRuns.Run row : runs.markInterrupted()) {
            if (MoveRuns.STARTED.equals(row.phase())) {
                runs.note(row.job(), "ništa nije promijenjeno");
                continue;
            }
            String note;
            try {
                note = reconcileOne(row);
            } catch (RuntimeException e) {
                note = "usklađivanje nije uspjelo: " + message(e);
            }
            LOG.warnf("Premještanje %s (%s na %s) prekinuto u fazi %s: %s", row.service(), row.source(), row.target(),
                    row.phase(), note);
            try {
                runs.note(row.job(), note);
            } catch (RuntimeException e) {
                LOG.warnf("Zapis usklađivanja premještanja %s nije uspio: %s", row.service(), e.getMessage());
            }
        }
    }

    private String reconcileOne(MoveRuns.Run row) {
        ClusterState state;
        try {
            state = RepoLock.run(() -> {
                git.fetchAndFastForward();
                return ClusterState.load(git);
            });
        } catch (RuntimeException e) {
            return "git nije dohvaćen (" + message(e) + "); provjeri na kojem nodeu servis radi";
        }
        ServiceSpec spec = state.services().get(row.service());
        NodeConfig src = state.nodes().get(row.source());
        NodeConfig tgt = state.nodes().get(row.target());
        String partial = tgt == null ? "" : "; djelomični " + base(tgt, state.cluster()) + "/" + row.service() + " na "
                + row.target() + " možda ostaje, obriši ga ručno";
        if (spec == null || src == null || !row.source().equals(spec.node())) {
            return "commit s novim nodeom postoji: izvor " + row.source() + " ostaje zaustavljen, a "
                    + (src == null ? "" : base(src, state.cluster()) + "/") + row.service() + " ondje ostaje dok ga"
                    + " ne ukloniš ručno";
        }
        String cmd = ComposeCmd.of(base(src, state.cluster()), row.service());
        if (!nodeOps.tryClaim(row.source(), "pokretanje nakon prekinutog premještanja " + row.service())) {
            return "node " + row.source() + " je zauzet; servis pokreni ručno (" + cmd + " up -d)"
                    + (MoveRuns.TARGET.equals(row.phase()) ? partial : "");
        }
        if (!busy.claim(row.service(), "pokretanje nakon prekinutog premještanja")) {
            nodeOps.release(row.source());
            return "servis je zauzet; pokreni ga ručno";
        }
        try (NodeExecutor ex = executors.forNode(row.source())) {
            ExecResult up = ex.exec(RegistryPull.bounded(TIMEOUT, cmd + " up -d --pull never"),
                    TIMEOUT.plusMinutes(1));
            return (up.ok() ? "izvor " + row.source() + " ponovno pokrenut"
                    : "pokretanje izvora " + row.source() + " nije uspjelo: " + tail(up))
                    + (MoveRuns.TARGET.equals(row.phase()) ? partial : "");
        } catch (RuntimeException e) {
            return "pokretanje izvora " + row.source() + " nije uspjelo: " + message(e);
        } finally {
            busy.release(row.service());
            nodeOps.release(row.source());
        }
    }

    // ---- pomoćno ----

    /** Spec na novom nodeu; {@code hostPort} (i L4 host portove) dodjeljuje ChangeService za cilj. */
    static ServiceSpec movedSpec(ServiceSpec s, String node) {
        return new ServiceSpec(s.name(), node, s.labels(), s.domain(), s.expose(), null, s.backup(), s.admins(),
                s.adoption(), s.l4());
    }

    /**
     * Compose za cilj prije {@link ChangeService#placeOnNode}: bez objava na wg IP-u izvora (HTTP i L4 host portovi
     * servisa), a na edge nodeu izloženi kontejner servisa s domenom na mreži {@code edge}. Bez promjene isti bajtovi.
     */
    static byte[] movedCompose(ClusterState state, ServiceSpec spec, byte[] compose, NodeConfig target) {
        NodeConfig src = state.nodes().get(spec.node());
        try {
            ComposeFile cf = ComposeFile.parse(compose);
            ComposeFile out = cf;
            Set<Integer> owned = new LinkedHashSet<>();
            if (spec.hostPort() != null) owned.add(spec.hostPort());
            spec.l4Entries().forEach(l -> {
                if (l.hostPort() != null) owned.add(l.hostPort());
            });
            if (src != null && src.wgIp() != null && !owned.isEmpty()) {
                out = out.withL4Publishes(src.wgIp(), owned, Map.of());
            }
            if (target != null && !ComposeValidator.isRemoteWg(state.cluster(), target) && spec.domain() != null
                    && spec.expose() != null && out.containers().contains(spec.expose().container())) {
                out = out.withEdgeNetwork(List.of(spec.expose().container()));
            }
            byte[] bytes = out.toYaml();
            return Arrays.equals(bytes, cf.toYaml()) ? compose : bytes;
        } catch (RuntimeException e) {
            return compose; // neispravan compose prijavljuje validateCompose
        }
    }

    /** Zbroj memorijskih limita kontejnera ({@code deploy.resources.limits.memory}) u MB. */
    static long limitsMb(byte[] compose) {
        if (compose == null) return 0;
        try {
            ComposeFile cf = ComposeFile.parse(compose);
            long sum = 0;
            for (String c : cf.containers()) {
                Long mb = cf.memoryLimitMb(c);
                sum += mb == null ? 0 : mb;
            }
            return sum;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String base(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    private static void fail(JobStep s, String msg) {
        s.fail(msg);
        throw new StepFailed(msg);
    }

    private static void sleep(Duration d) {
        if (d.isZero()) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void log(Job job, ExecResult r) {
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
