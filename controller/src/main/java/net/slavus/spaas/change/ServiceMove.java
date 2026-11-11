package net.slavus.spaas.change;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.backup.SftpTarget;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.upgrade.KeptDirs;
import org.jboss.logging.Logger;

/**
 * Premještanje usklađenog servisa na drugi node (spec 17, Postavke: okvir „node“). Ova klasa daje pregled
 * ({@link MoveOptionsCalc}), provjere i pokretanje posla ({@link MoveJob}); usklađivanje nakon pada kontrolera je u
 * {@link MoveReconciler}.
 *
 * <p>Nodeovi nemaju SSH jedan prema drugom, pa podaci idu kroz offsite cilj backupa: provjera čitanja repozitorija s
 * cilja dok izvor još radi, hladna snimka na izvoru (servis ostaje zaustavljen), restic na cilju s vjerodajnicama
 * klastera samo za čitanje ({@link RestoreService#restoreOnto}: samo podaci, aplikacija se ne pokreće), commit s novim
 * nodeom kroz {@link ChangeService}, HTTPS, backup na cilju, pa gašenje izvora i premještanje {@code <base>/<svc>} u
 * {@code <base>/.spaas-moved/<svc>-<ts>} ({@value #KEEP_DAYS} dana, {@code /backups/<svc>} {@value #BACKUPS_KEEP_DAYS}
 * dana, {@link KeptDirs}).
 *
 * <p>Posao drži {@link NodeOps} oba noda (uvijek abecednim redom, {@code claimWaiting} izvan RepoLocka) i
 * {@link ServiceBusy} servisa cijelo vrijeme; faza je trajno zapisana ({@link MoveRuns}) prije svakog koraka koji nešto
 * mijenja.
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
     * {@code note}), procjena zastoja u sekundama, ostali nodeovi, {@code problems} koji priječe svako premještanje
     * (npr. {@code BACKUP_READER_MISSING}), {@code requirements} (što ciljni node treba) i pažnja prijašnjeg
     * premještanja ({@code attention} s vrstom; {@code move-interrupted}/{@code move-failed} se odbacuju kroz
     * {@code DELETE …/move/attention}, {@code move-commit-unknown} ne).
     */
    public record MoveOptions(Long dataBytes, Integer downtimeSeconds, List<Candidate> candidates, String note,
            List<Violation> problems, List<String> requirements, List<Attention> attention) {
        public MoveOptions {
            candidates = List.copyOf(candidates);
            problems = List.copyOf(problems);
            requirements = List.copyOf(requirements);
            attention = List.copyOf(attention);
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
    static final Logger LOG = Logger.getLogger(ServiceMove.class);

    /** Provjeren zahtjev. */
    record Target(ClusterState state, ServiceSpec spec, byte[] compose, String source, String target,
            String sourceBase, String targetBase) {}

    /** Korak posla nije uspio (naš ishod provjere). */
    static final class StepFailed extends IllegalStateException {
        StepFailed(String msg) {
            super(msg);
        }
    }

    final GitStore git;
    final NodeExecutors executors;
    final JobService jobs;
    final NodeOps nodeOps;
    final ServiceBusy busy;
    final ChangeService changes;
    final RestoreService restore;
    final BackupStatusService backups;
    final BackupInstaller installer;
    final KeptDirs kept;
    final MoveRuns runs;
    final ApplyState applyState;
    final Predicate<String> drifted;
    final Function<String, ServiceCreation.NodeMemory> memory;
    final ServiceDeployer deployer;
    final CaddyApplier caddy;
    final int httpsAttempts;
    final Duration httpsDelay;
    final MoveOptionsCalc optionsCalc;
    /** Vjerodajnice registryja za pull imagea na cilju (null: bez njih, npr. u testovima). */
    net.slavus.spaas.upgrade.RegistryCredentials registries;
    /** Redovi s nepoznatim commitom čiji je izvor nakon pokretanja kontrolera već pokrenut. */
    final java.util.Set<String> startedAfterBoot = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Čekanja prije svakog pokušaja nakon greške (nova SSH veza, ponovni push); testovi ih skraćuju. */
    volatile List<Duration> reconnectDelays = List.of(Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(15));
    /**
     * Čekanja prije ponovnog dohvata remotea u poslu kad je stanje commita nepoznato (oko 7 min ukupno); nakon toga
     * čuvar ostaje, a razrješava ga {@link #resolvePending} svakih nekoliko minuta i pri pokretanju kontrolera.
     */
    volatile List<Duration> unknownDelays = List.of(Duration.ofSeconds(30), Duration.ofMinutes(1),
            Duration.ofMinutes(2), Duration.ofMinutes(4));

    @Inject
    public ServiceMove(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            ChangeService changes, RestoreService restore, BackupStatusService backups, BackupInstaller installer,
            KeptDirs kept, MoveRuns runs, ApplyState applyState, DriftService drift, NodeService nodes,
            net.slavus.spaas.upgrade.RegistryCredentials registries) {
        this(git, executors, jobs, nodeOps, busy, changes, restore, backups, installer, kept, runs, applyState,
                svc -> drift.find(net.slavus.spaas.drift.Drift.SERVICE, svc).isPresent(), n -> {
                    NodeService.Memory m = nodes.cachedMemory(n);
                    return new ServiceCreation.NodeMemory(m.totalMb(), m.availableMb());
                }, new ServiceDeployer(), new CaddyApplier(nodeOps), 24, Duration.ofSeconds(5));
        this.registries = registries;
    }

    /**
     * {@code busy} i {@code nodeOps} moraju biti isti kao u ChangeService, RestoreService i watcheru;
     * {@code drifted}: servis ima prijavljen drift; {@code memory}: RAM noda iz predmemorije; {@code caddy}: ponovna
     * primjena Caddyfilea iz gita kad primjena povratka ne dođe do nje.
     */
    public ServiceMove(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            ChangeService changes, RestoreService restore, BackupStatusService backups, BackupInstaller installer,
            KeptDirs kept, MoveRuns runs, ApplyState applyState, Predicate<String> drifted,
            Function<String, ServiceCreation.NodeMemory> memory, ServiceDeployer deployer, CaddyApplier caddy,
            int httpsAttempts, Duration httpsDelay) {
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
        this.caddy = caddy;
        this.httpsAttempts = httpsAttempts;
        this.httpsDelay = httpsDelay;
        this.optionsCalc = new MoveOptionsCalc(this);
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

    /** Pregled premještanja ({@link MoveOptionsCalc}). */
    public MoveOptions options(String svc) {
        return optionsCalc.options(svc);
    }

    /** Pravila spremanja ({@link ChangeChecks#preCheck}, compose) za servis na nodeu {@code node}. */
    static List<Violation> placementProblems(ClusterState state, ServiceSpec spec, NodeConfig node) {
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

    /**
     * Problemi klastera koji priječu svako premještanje: nema offsite cilja ({@code MOVE_NEEDS_OFFSITE}) ili, za
     * S3/rest, vjerodajnica samo za čitanje ({@code BACKUP_READER_MISSING}).
     */
    List<Violation> clusterProblems(ClusterState state) {
        ClusterConfig.BackupTarget backup = state.cluster().backup();
        if (backup == null || backup.url() == null || backup.url().isBlank()) {
            return List.of(new Violation("MOVE_NEEDS_OFFSITE", null, "Premještanje prenosi snimku kroz offsite cilj"
                    + " backupa (nodeovi nemaju SSH jedan prema drugom), a cilj backupa nije postavljen u cluster.yml"));
        }
        if (!SftpTarget.isSftp(backup.url()) && !restore.hasReader()) {
            return List.of(new Violation("BACKUP_READER_MISSING", null, RestoreService.READER_MISSING));
        }
        return List.of();
    }

    // ---- pokretanje ----

    /**
     * Provjerava zahtjev, zauzima oba noda abecednim redom ({@code claimWaiting}, izvan RepoLocka) i servis te
     * pokreće posao; vraća id posla.
     *
     * @throws ValidationException SERVICE_UNMANAGED, MOVE_SAME_NODE, MOVE_NEEDS_OFFSITE, BACKUP_READER_MISSING,
     *         MOVE_TARGET_NO_BACKUP_CREDS, DATA_DIR_NOT_EMPTY, CONFIRM_MISMATCH, SERVICE_NOT_IN_SYNC, BACKUP_RUNNING i
     *         greške {@link ChangeChecks#preCheck} za cilj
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
                    svc, job -> {
                        MoveJob run = new MoveJob(this, job, t, user);
                        try {
                            runs.start(job.id(), svc, t.source(), t.target());
                            nodeOps.asOwner(order.get(0), () -> nodeOps.asOwner(order.get(1),
                                    () -> busy.asOwner(svc, () -> {
                                        run.run();
                                        return null;
                                    })));
                        } finally {
                            try {
                                runs.done(job.id(), run.guard ? MoveRuns.COMMIT_UNKNOWN : run.outcome, run.detail);
                            } catch (RuntimeException e) {
                                LOG.warnf("Zapis kraja premještanja %s nije uspio: %s", svc, e.getMessage());
                            }
                            // nepoznato stanje commita: servis ostaje čuvan bez trenutka u kojem je slobodan
                            if (run.guard) {
                                if (!busy.replace(svc, MoveRuns.GUARD_REASON)) busy.claim(svc, MoveRuns.GUARD_REASON);
                            } else {
                                net.slavus.spaas.caddy.MovePins.unpin(svc);
                                busy.release(svc);
                            }
                            order.forEach(nodeOps::release);
                        }
                    });
        } catch (RuntimeException e) {
            if (claimedBusy) busy.release(svc);
            claimed.forEach(nodeOps::release);
            throw e;
        }
    }

    Target resolve(ClusterState state, String svc, String targetNode) {
        ServiceSpec spec = managed(state, svc);
        if (targetNode == null || !ServiceName.isValid(targetNode)) {
            throw new IllegalArgumentException("Neispravno ime noda: " + targetNode);
        }
        if (targetNode.equals(spec.node())) {
            throw invalid("MOVE_SAME_NODE", "Servis " + svc + " je već na nodeu " + targetNode);
        }
        NodeConfig src = state.nodes().get(spec.node());
        if (src == null) throw new IllegalArgumentException("Node ne postoji u nodes/: " + spec.node());
        List<Violation> cluster = clusterProblems(state);
        if (!cluster.isEmpty()) throw new ValidationException(cluster);
        NodeConfig target = state.nodes().get(targetNode);
        if (target == null) {
            throw invalid("NODE_NOT_FOUND", "Node ne postoji u nodes/: " + targetNode);
        }
        if (SftpTarget.isSftp(state.cluster().backup().url())
                && (target.backupSshKey() == null || target.backupSshKey().isBlank())) {
            throw invalid("MOVE_TARGET_NO_BACKUP_CREDS", "Na nodeu " + targetNode + " backup još nije instaliran"
                    + " (nema SSH ključa backupa): pokreni instalaciju backupa na nodeu i dodaj njegov ključ na SFTP"
                    + " poslužitelj, pa ponovi premještanje");
        }
        byte[] compose = state.compose(svc);
        if (compose == null) throw new IllegalStateException("Servis " + svc + " nema compose.yml u gitu");
        List<Violation> problems = placementProblems(state, spec, target);
        if (!problems.isEmpty()) throw new ValidationException(problems);
        Violation creds = targetCredsMissing(state, targetNode);
        if (creds != null) throw new ValidationException(List.of(creds));
        return new Target(state, spec, compose, spec.node(), targetNode, base(src, state.cluster()),
                base(target, state.cluster()));
    }

    /** S3/rest: ciljni node nema vlastitih vjerodajnica backupa (bez njih servis nakon premještanja nema backup). */
    Violation targetCredsMissing(ClusterState state, String targetNode) {
        ClusterConfig.BackupTarget backup = state.cluster().backup();
        if (backup == null || backup.url() == null || SftpTarget.isSftp(backup.url())) return null;
        String path = net.slavus.spaas.repo.RepoPaths.nodeBackupCreds(targetNode);
        if (RepoLock.run(() -> git.read(path).isPresent())) return null;
        return new Violation("MOVE_TARGET_NO_BACKUP_CREDS", null, "Node " + targetNode + " nema vjerodajnica backupa ("
                + path + "): nakon premještanja servis ne bi imao backup. Unesi ih u Postavke → Backup, pa ponovi"
                + " premještanje");
    }

    static ServiceSpec managed(ClusterState state, String svc) {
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
    Boolean targetDirExists(Target t) {
        try (NodeExecutor ex = executors.forNode(t.target())) {
            ExecResult r = ex.exec(existsCommand(t), SHORT);
            return r.exitCode() == 0 ? Boolean.TRUE : r.exitCode() == 1 ? Boolean.FALSE : null;
        } catch (RuntimeException e) {
            LOG.debugf("Provjera direktorija na %s nije uspjela: %s", t.target(), e.getMessage());
            return null;
        }
    }

    static String existsCommand(Target t) {
        String d = quote(t.targetBase() + "/" + t.spec().name());
        return "if [ -e " + d + " ] || [ -L " + d + " ]; then exit 0; else exit 1; fi";
    }

    static ValidationException targetNotEmpty(Target t) {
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

    // ---- ručno razrješenje ----

    /**
     * Administrator potvrđuje (upisom imena) da je premještanje s nepoznatim stanjem commita, usklađivanjem koje čeka
     * ili cilj koji se nije ugasio razriješeno ručno: oba noda se zauzmu, čuvar i prikvačena Caddy ruta nestaju, a
     * red postaje {@code failed} (pažnja koja se može odbaciti). Ništa se ne pokreće ni ne gasi.
     *
     * @throws ValidationException CONFIRM_MISMATCH, MOVE_NOTHING_TO_RESOLVE
     * @throws ServiceBusyException servis drži posao (npr. razrješenje u tijeku)
     */
    public void resolveManually(String svc, String confirmName, String user) {
        ServiceName.validate(svc);
        if (!svc.equals(confirmName)) {
            throw invalid("CONFIRM_MISMATCH", "Za ručno razrješenje upiši ime servisa (" + svc + ")");
        }
        List<MoveRuns.Run> rows = new ArrayList<>();
        for (String state : List.of(MoveRuns.COMMIT_UNKNOWN, MoveRuns.RECONCILE, MoveRuns.TARGET_DOWN_PENDING)) {
            runs.inState(state).stream().filter(r -> r.service().equals(svc)).forEach(rows::add);
        }
        if (rows.isEmpty()) {
            throw invalid("MOVE_NOTHING_TO_RESOLVE", "Servis " + svc + " nema premještanje koje čeka razrješenje");
        }
        String reason = busy.reason(svc).orElse("");
        if (!reason.isEmpty() && !reason.startsWith(MoveRuns.GUARD_REASON)) {
            throw new ServiceBusyException(svc, reason);
        }
        java.util.TreeSet<String> nodes = new java.util.TreeSet<>();
        rows.forEach(r -> {
            nodes.add(r.source());
            nodes.add(r.target());
        });
        List<String> claimed = new ArrayList<>();
        try {
            for (String n : nodes) {
                nodeOps.claimWaiting(n, "ručno razrješenje premještanja " + svc);
                claimed.add(n);
            }
            for (MoveRuns.Run r : rows) {
                runs.setState(r.job(), MoveRuns.FAILED, "riješeno ručno (" + user + ")"
                        + (r.detail() == null || r.detail().isBlank() ? "" : "; prije: " + r.detail()));
            }
            net.slavus.spaas.caddy.MovePins.unpin(svc);
            if (busy.reason(svc).orElse("").startsWith(MoveRuns.GUARD_REASON)) busy.release(svc);
            // Caddy koji je čekao čuvara primjenjuje se iz gita
            applyState.setCaddyPending(true);
            LOG.warnf("Premještanje servisa %s riješeno ručno (%s)", svc, user);
        } finally {
            claimed.forEach(nodeOps::release);
        }
    }

    // ---- nakon pada kontrolera ----

    void onStart(@Observes StartupEvent ev) {
        // prije prvog kruga watchera: servisi s nerazriješenim commitom premještanja ostaju čuvani
        try {
            new MoveReconciler(this).guardUnknown();
        } catch (RuntimeException e) {
            LOG.warn("Čuvanje premještanja s nepoznatim stanjem commita nije uspjelo", e);
        }
        Thread.ofVirtual().name("move-reconcile").start(() -> {
            try {
                reconcile();
            } catch (RuntimeException e) {
                LOG.warn("Usklađivanje prekinutih premještanja nije uspjelo", e);
            }
        });
    }

    /** Premještanja prekinuta padom kontrolera ({@link MoveReconciler}); zatim razrješenje nepoznatih commitova. */
    void reconcile() {
        MoveReconciler r = new MoveReconciler(this);
        r.reconcile();
        r.resolvePending();
    }

    /** Svakih nekoliko minuta: nepoznato stanje commita premještanja (dohvat remotea, povratak ili čišćenje cilja). */
    @io.quarkus.scheduler.Scheduled(every = "3m", delayed = "3m",
            concurrentExecution = io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP)
    void resolvePendingScheduled() {
        try {
            resolvePending();
        } catch (RuntimeException e) {
            LOG.warn("Razrješenje premještanja nije uspjelo", e);
        }
    }

    /** Pokreće posao razrješenja za svaki nerazriješen commit čiji je remote dostupan; vraća id-eve poslova. */
    List<String> resolvePending() {
        return new MoveReconciler(this).resolvePending();
    }

    // ---- pomoćno ----

    /**
     * Prikvači rutu servisa na smještaj prije premještanja ({@code original}, null kad nije poznat: tada se Caddyfile s
     * rutom tog servisa ne primjenjuje) dok je stanje commita nepoznato ({@link net.slavus.spaas.caddy.MovePins}).
     */
    static void pin(ClusterState state, String svc, String domain, ServiceSpec original) {
        net.slavus.spaas.caddy.MovePins.pin(net.slavus.spaas.caddy.MovePins.of(svc, domain, original, state.cluster(),
                state.nodes()));
    }

    /** Spec na novom nodeu; {@code hostPort} (i L4 host portove) dodjeljuje ChangeService za cilj. */
    static ServiceSpec movedSpec(ServiceSpec s, String node) {
        return new ServiceSpec(s.name(), node, s.labels(), s.domain(), s.expose(), null, s.backup(), s.admins(),
                s.adoption(), s.l4(), s.internal());
    }

    /**
     * Compose za cilj prije {@link ChangeService#placeOnNode}: bez objava na wg IP-u izvora (HTTP i L4 host portovi
     * servisa); na ne-edge cilju (WireGuard) bez mreže {@code edge} (i za L4 kontejnere: ondje ih objavljuje host port
     * na wg IP-u), a na edge cilju izloženi kontejner servisa s domenom na mreži {@code edge}. Mreža spaas-ldap (interni LDAP)
     * postoji samo na edge nodeu, pa je drugi cilj nema. Bez promjene isti
     * bajtovi.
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
            boolean remoteWg = target != null && ComposeValidator.isRemoteWg(state.cluster(), target);
            if (remoteWg) {
                out = out.withoutEdgeNetwork();
            } else if (target != null && spec.domain() != null && spec.expose() != null
                    && out.containers().contains(spec.expose().container())) {
                out = out.withEdgeNetwork(List.of(spec.expose().container()));
            }
            if (target != null && !target.name().equals(state.cluster().edgeNode())) {
                out = out.withoutNetwork(ComposeValidator.LDAP_NETWORK);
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

    static String base(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    static void fail(JobStep s, String msg) {
        s.fail(msg);
        throw new StepFailed(msg);
    }

    static void sleep(Duration d) {
        if (d.isZero()) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void log(Job job, ExecResult r) {
        String out = (r.stdout().strip() + "\n" + r.stderr().strip()).strip();
        if (!out.isEmpty()) job.log(out.length() <= 4000 ? out : "…" + out.substring(out.length() - 4000));
    }

    static String tail(ExecResult r) {
        String out = r.stderr().isBlank() ? r.stdout().strip() : r.stderr().strip();
        if (out.isEmpty()) return "izlaz " + r.exitCode();
        String[] lines = out.split("\n");
        String last = lines[lines.length - 1].strip();
        return last.length() <= 300 ? last : last.substring(0, 300) + "…";
    }

    static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
