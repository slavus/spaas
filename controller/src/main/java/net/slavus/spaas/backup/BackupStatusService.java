package net.slavus.spaas.backup;

import net.slavus.spaas.Mappers;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import org.jboss.logging.Logger;

/**
 * Stanje backupa: svakih 5 minuta (i nakon ručnog backupa) čita s nodea {@code last.json} i sažetke
 * {@code manifest.json} svakog usklađenog servisa (jedan SSH exec po nodeu) te ih sinkronizira u
 * {@code backup_snapshot}. Offsite stanje dolazi iz {@code restic snapshots} najviše jednom na sat po servisu.
 *
 * <p>Zadnji {@code last.json} i interval rasporeda drže se u memoriji (obnavljaju se pri svakoj sinkronizaciji);
 * neuspjeli backup nema manifest, pa je u tablici iz {@code last.json} i ostaje {@value #FAILED_KEPT_DAYS} dana.
 * {@code progress.json} (backup u tijeku, i kad ga je pokrenuo cron) čita se istom naredbom.
 */
@ApplicationScoped
public class BackupStatusService {

    static final Duration RUN_TIMEOUT = Duration.ofHours(6);
    static final Duration READ_TIMEOUT = Duration.ofMinutes(2);
    static final Duration RESTIC_TIMEOUT = Duration.ofMinutes(10);
    static final Duration OFFSITE_EVERY = Duration.ofHours(1);
    static final Duration DEFAULT_INTERVAL = Duration.ofHours(24);
    /** Koliko dana neuspjeli pokušaj ostaje u tablici snimki nakon što ga pregazi sljedeći backup. */
    static final int FAILED_KEPT_DAYS = 7;
    static final String OK = "ok";
    static final String FAILED = "failed";

    private static final Logger LOG = Logger.getLogger(BackupStatusService.class);
    private static final ObjectMapper JSON = Mappers.json();
    private static final Pattern CRON_LINE = Pattern.compile(
            "^(\\S+\\s+\\S+\\s+\\S+\\s+\\S+\\s+\\S+)\\s+" + Pattern.quote(BackupInstaller.ETC_BACKUP)
                    + "/(\\S+)\\.sh(?:\\s.*)?$");
    private static final Pattern SNAPSHOT_DIR = Pattern.compile("/backups/[^/]+/(\\d{4})(\\d{2})(\\d{2})T(\\d{2})"
            + "(\\d{2})(\\d{2})Z$");
    private static final Pattern STEP_HOURS = Pattern.compile("\\*/(\\d{1,2})");

    /**
     * Redak {@code backup_snapshot}; {@code verified} je 1 nakon provjere vraćanjem. {@code images}: kontejner →
     * image s tagom iz composea u trenutku snimke ({@code imageRefs} u manifestu; prazno kod starih snimki).
     */
    public record Snapshot(String ts, String status, Long sizeBytes, Long durationSec, String commit,
            String location, boolean verified, String reason, String mode, Map<String, String> images) {

        public Snapshot {
            images = images == null ? Map.of() : Map.copyOf(images);
        }

        public Snapshot(String ts, String status, Long sizeBytes, Long durationSec, String commit, String location,
                boolean verified, String reason, String mode) {
            this(ts, status, sizeBytes, durationSec, commit, location, verified, reason, mode, Map.of());
        }
    }

    /** Broj uspješnih i neuspješnih backupa u zadnja 24 h (svi usklađeni servisi). */
    public record Last24h(int ok, int failed) {}

    /**
     * Sažetak servisa za {@code GET /api/backups}. {@code backup} je sekcija iz {@code app.yml} kako je zapisana
     * (null kad je nema, tada vrijede zadane vrijednosti); {@code verify} je stvarno stanje tjedne provjere
     * (izričito iz {@code app.yml}, inače uključena za servis s bazom); {@code issues} su ista upozorenja kao
     * {@code attention}, s vrstom i težinom za GUI.
     */
    public record Summary(String service, String node, String lastStatus, String lastTs, String lastOkTs,
            int snapshots, boolean offsite, List<String> attention, ServiceSpec.Backup backup, boolean verify,
            List<Issue> issues, BackupState state) {}

    /**
     * Upozorenje za GUI. {@code kind}: backup-failed | backup-late | install-failed | maintenance-failed |
     * verify-failed; {@code severity}: error | warn.
     */
    public record Issue(String kind, String severity, String message,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String ref) {

        /** {@code ref} razlikuje više stavki iste vrste (vrsta održavanja restica); null kad je stavka jedna. */
        public Issue(String kind, String severity, String message) {
            this(kind, severity, message, null);
        }
    }

    /** Zadnji pokušaj backupa za GUI (status ok ili failed, greška samo kad nije uspio). */
    public record LastBackup(String status, String error, String ts) {}

    /**
     * Stanje backupa za popis servisa: {@code ok | running | failed | none}. {@code percent} je napredak dok backup
     * traje, a null kad nije poznat (korak koji ga ne mjeri).
     */
    public record BackupState(String state, Integer percent) {}

    /** Sadržaj {@code last.json}; {@code reason} i {@code mode} su null kod starih skripti ili nepoznate vrijednosti. */
    record LastRun(String ts, String status, Long durationSec, Long sizeBytes, String error, String reason,
            String mode) {}

    /** Povodi snimke koje skripta prihvaća ({@code SPAAS_REASON}); drugo se ne prenosi u GUI. */
    static final java.util.Set<String> REASONS = java.util.Set.of("schedule", "manual", "final", "safety", "verify",
            "upgrade", "move");

    /** Sadržaj svježeg {@code progress.json}: backup radi na nodeu (i kad ga je pokrenuo cron). */
    record Progress(String phase, Integer percent) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final DataSource ds;
    private final BackupInstallErrors installErrors;
    private final JobService jobs;
    private final Supplier<Instant> now;
    private final NodeOps nodeOps;
    private final ReentrantLock syncLock = new ReentrantLock();
    private final Map<String, LastRun> last = new ConcurrentHashMap<>();
    private final Map<String, Progress> progress = new ConcurrentHashMap<>();
    private final Map<String, Duration> intervals = new ConcurrentHashMap<>();
    private final Map<String, Instant> offsiteChecked = new ConcurrentHashMap<>();
    /** Zauzeti servisi (isti kao u ChangeService); ručni backup zauzetog servisa se odbija. Null u testovima. */
    @Inject
    net.slavus.spaas.change.ServiceBusy serviceBusy;
    /** servisi čiji ručni backup trenutno radi na nodeu */
    private final java.util.Set<String> running = ConcurrentHashMap.newKeySet();

    @Inject
    public BackupStatusService(GitStore git, NodeExecutors executors, DataSource ds,
            BackupInstallErrors installErrors, JobService jobs, NodeOps nodeOps) {
        this(git, executors, ds, installErrors, jobs, Instant::now, nodeOps);
    }

    public BackupStatusService(GitStore git, NodeExecutors executors, DataSource ds,
            BackupInstallErrors installErrors, JobService jobs) {
        this(git, executors, ds, installErrors, jobs, Instant::now, new NodeOps());
    }

    public BackupStatusService(GitStore git, NodeExecutors executors, DataSource ds,
            BackupInstallErrors installErrors, JobService jobs, Supplier<Instant> now) {
        this(git, executors, ds, installErrors, jobs, now, new NodeOps());
    }

    /** {@code nodeOps}: ručni backup drži node servisa dok radi ({@link #run}). */
    public BackupStatusService(GitStore git, NodeExecutors executors, DataSource ds,
            BackupInstallErrors installErrors, JobService jobs, Supplier<Instant> now, NodeOps nodeOps) {
        this.nodeOps = nodeOps;
        this.git = git;
        this.executors = executors;
        this.ds = ds;
        this.installErrors = installErrors;
        this.jobs = jobs;
        this.now = now;
    }

    /** Način postavljanja: bez repoa nema što sinkronizirati (null izvan CDI-ja). */
    @Inject
    net.slavus.spaas.setup.SetupState setup;

    @Scheduled(every = "5m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledSync() {
        if (setup != null && setup.required()) return;
        try {
            sync();
        } catch (RuntimeException e) {
            LOG.warn("Sinkronizacija stanja backupa nije uspjela", e);
        }
    }

    // ---- čitanje ----

    /** Snimke servisa, od najnovije. */
    public List<Snapshot> snapshots(String svc) {
        List<Snapshot> out = new ArrayList<>(loadRows(svc).values());
        out.sort((a, b) -> b.ts().compareTo(a.ts()));
        return out;
    }

    /** Zadnji pokušaj backupa servisa iz {@code last.json}; null dok ga nije bilo. */
    public LastBackup lastBackup(String svc) {
        LastRun l = last.get(svc);
        return l == null ? null : new LastBackup(l.status(), l.error(), l.ts());
    }

    /** Stanje za popis servisa: backup u tijeku, zadnji pokušaj (ok / failed) ili none dok ga nije bilo. */
    public BackupState state(String svc) {
        Progress p = progress.get(svc);
        if (running.contains(svc) || p != null) {
            return new BackupState("running", p == null ? null : p.percent());
        }
        LastRun l = last.get(svc);
        if (l == null) {
            return new BackupState("none", null);
        }
        return new BackupState(FAILED.equals(l.status()) ? "failed" : "ok", null);
    }

    /** Sažetak za svaki usklađeni servis. */
    public List<Summary> summaries() {
        return summaries(s -> true);
    }

    /** Sažetak za svaki usklađeni servis za koji {@code visible} vrijedi. */
    public List<Summary> summaries(java.util.function.Predicate<String> visible) {
        ClusterState state = ClusterState.load(git);
        List<Summary> out = new ArrayList<>();
        for (ServiceSpec spec : state.services().values()) {
            if (!spec.isManaged() || !visible.test(spec.name())) {
                continue;
            }
            List<Snapshot> snaps = snapshots(spec.name());
            LastRun l = last.get(spec.name());
            String lastOk = snaps.stream().filter(s -> OK.equals(s.status())).map(Snapshot::ts).findFirst()
                    .orElse(null);
            boolean offsite = snaps.stream().anyMatch(s -> !"local".equals(s.location()));
            List<Issue> issues = issues(spec.name());
            out.add(new Summary(spec.name(), spec.node(), l == null ? null : l.status(), l == null ? null : l.ts(),
                    lastOk, (int) snaps.stream().filter(s -> OK.equals(s.status())).count(), offsite,
                    issues.stream().map(Issue::message).toList(), spec.backup(), verifyEnabled(state, spec), issues,
                    state(spec.name())));
        }
        return out;
    }

    /**
     * Uspješni i neuspješni backupi servisa iz tablice u zadnja 24 h. Neuspjeli pokušaj ostaje u tablici
     * {@value #FAILED_KEPT_DAYS} dana ({@link #store}), pa ga ne briše sljedeći uspješan backup.
     */
    /** Snimke i neuspjeli pokušaji od {@code ?} (ISO, UTC) naovamo; ograničeno indeksom {@code backup_snapshot_ts}. */
    static final String LAST_24H_SQL = "SELECT service, ts, status FROM backup_snapshot WHERE ts >= ?";

    public Last24h last24h() {
        return last24h(s -> true);
    }

    /** Kao {@link #last24h()}, samo za servise za koje {@code visible} vrijedi. */
    public Last24h last24h(java.util.function.Predicate<String> visible) {
        java.util.Set<String> managed = new java.util.HashSet<>();
        ClusterState.load(git).services().values().stream().filter(ServiceSpec::isManaged)
                .filter(s -> visible.test(s.name())).forEach(s -> managed.add(s.name()));
        Instant from = now.get().minus(Duration.ofHours(24));
        int ok = 0;
        int failed = 0;
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(LAST_24H_SQL)) {
            // ts je ISO u UTC sa sekundama (2026-11-10T08:03:00Z), pa se po njemu može uspoređivati kao tekst
            ps.setString(1, from.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Instant ts = parseInstant(rs.getString(2));
                    if (!managed.contains(rs.getString(1)) || ts == null || ts.isBefore(from)) {
                        continue;
                    }
                    if (OK.equals(rs.getString(3))) {
                        ok++;
                    } else if (FAILED.equals(rs.getString(3))) {
                        failed++;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje snimki backupa nije uspjelo", e);
        }
        return new Last24h(ok, failed);
    }

    /** Neispravan compose ili {@code backup.verify} ne smije srušiti pregled: tada se provjera prikazuje uključenom. */
    private static boolean verifyEnabled(ClusterState state, ServiceSpec spec) {
        try {
            return VerifyService.enabled(spec, ComposeFile.parse(state.compose(spec.name())));
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Upozorenja za servis: zadnji backup nije uspio, zadnji uspješan je stariji od 2 x interval rasporeda
     * (iz instaliranog crontaba), instalacija backupa nije uspjela, zadnji restic check / prune nije uspio
     * ({@link ResticMaintenance}) ili zadnja provjera vraćanja nije uspjela ({@link VerifyService}).
     */
    public List<String> attention(String svc) {
        return issues(svc).stream().map(Issue::message).toList();
    }

    /** Isto kao {@link #attention(String)}, s vrstom i težinom svakog upozorenja. */
    public List<Issue> issues(String svc) {
        List<Issue> out = new ArrayList<>();
        LastRun l = last.get(svc);
        if (l != null && FAILED.equals(l.status())) {
            out.add(new Issue("backup-failed", "error",
                    "backup nije uspio" + (l.error() == null || l.error().isBlank() ? "" : ": " + l.error())));
        }
        String lastOk = snapshots(svc).stream().filter(s -> OK.equals(s.status())).map(Snapshot::ts).findFirst()
                .orElse(null);
        if (lastOk != null) {
            Duration limit = intervals.getOrDefault(svc, DEFAULT_INTERVAL).multipliedBy(2);
            Instant ts = parseInstant(lastOk);
            if (ts != null && Duration.between(ts, now.get()).compareTo(limit) > 0) {
                out.add(new Issue("backup-late", "warn", "backup kasni"));
            }
        }
        String installError = installErrors.all().get(svc);
        if (installError != null) {
            out.add(new Issue("install-failed", "error", "instalacija backupa nije uspjela: " + installError));
        }
        ResticMaintenance.attentionByKind(ds, svc).forEach((kind, m) -> out.add(new Issue("maintenance-failed",
                "error", m, kind)));
        VerifyService.attention(ds, svc, s -> VerifyService.enabledInRepo(git, s))
                .forEach(m -> out.add(m.startsWith(VerifyService.SKIPPED_ATTENTION)
                        ? new Issue("verify-skipped", "warn", m) : new Issue("verify-failed", "error", m)));
        return out;
    }

    /**
     * Označava snimku ({@code ts} ISO) provjerenom vraćanjem ({@code verified = 1}). Ako snimka još nije
     * sinkronizirana, upisuje se lokalni redak; sljedeća sinkronizacija ga dopuni i zadrži oznaku.
     */
    public void markVerified(String svc, String ts) {
        try (Connection c = ds.getConnection();
                PreparedStatement up = c.prepareStatement("UPDATE backup_snapshot SET verified = 1 WHERE service = ?"
                        + " AND ts = ?");
                PreparedStatement ins = c.prepareStatement("INSERT OR IGNORE INTO backup_snapshot(service, ts,"
                        + " status, location, verified) VALUES (?, ?, ?, 'local', 1)")) {
            up.setString(1, svc);
            up.setString(2, ts);
            if (up.executeUpdate() == 0) {
                ins.setString(1, svc);
                ins.setString(2, ts);
                ins.setString(3, OK);
                ins.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Oznaka provjerene snimke nije zapisana", e);
        }
    }

    /**
     * Razmak između backupa iz izraza crontaba s 5 polja: <code>*&#47;n</code> sati je n h, svaki sat je 1 h,
     * a sve ostalo (dnevni raspored, popisi, nepoznato) 24 h.
     */
    static Duration interval(String cron) {
        if (cron == null) {
            return DEFAULT_INTERVAL;
        }
        String[] f = cron.strip().split("\\s+");
        if (f.length != 5) {
            return DEFAULT_INTERVAL;
        }
        if (f[1].equals("*")) {
            return Duration.ofHours(1);
        }
        Matcher m = STEP_HOURS.matcher(f[1]);
        if (m.matches() && Integer.parseInt(m.group(1)) > 0) {
            return Duration.ofHours(Integer.parseInt(m.group(1)));
        }
        return DEFAULT_INTERVAL;
    }

    // ---- ručni backup ----

    /**
     * Pokreće skriptu servisa na nodeu kao posao (do 6 h) i vraća id posla. Posao je uspješan samo ako
     * {@code last.json} nakon izvođenja kaže {@code ok} s novijim {@code ts} nego prije; zatim se stanje sinkronizira.
     */
    public String run(String svc, String user) {
        return run(svc, user, "manual");
    }

    /**
     * Kao {@link #run(String, String)}, s povodom snimke {@code reason} (manual; verify kad provjera vraćanja nema
     * lokalnu snimku).
     */
    public String run(String svc, String user, String reason) {
        if (!REASONS.contains(reason)) {
            throw new IllegalArgumentException("Nepoznat povod snimke: " + reason);
        }
        ServiceName.validate(svc);
        ServiceSpec spec = ClusterState.load(git).services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (!spec.isManaged()) {
            throw new IllegalArgumentException("Servis " + svc + " nije usklađen, backup se ne može pokrenuti");
        }
        // zauzet servis (posao ili nedovršena nova glavna verzija Postgresa): snimka praznog ili napola zamijenjenog
        // _data ne smije retencijom potisnuti dobre snimke (409 SERVICE_BUSY)
        if (serviceBusy != null) serviceBusy.checkFree(svc);
        String node = spec.node();
        // backup može zaustaviti kontejnere (način stop): drži node cijelo vrijeme posla; pozivatelj koji node već
        // drži (ažuriranje OS-a prije restarta) ga ne zauzima ponovno
        boolean claim = !nodeOps.owns(node);
        if (claim) nodeOps.claimWaiting(node, "ručni backup " + svc);
        try {
            return jobs.start("Backup " + svc, user, svc, job -> {
                try {
                    runJob(job, svc, node, reason);
                } finally {
                    if (claim) nodeOps.release(node);
                }
            });
        } catch (RuntimeException e) {
            if (claim) nodeOps.release(node);
            throw e;
        }
    }

    /**
     * Ručni backup kao dio postojećeg posla (prvi backup nakon instalacije novog servisa): isto kao {@link #run}, ali
     * u pozivateljevu poslu i niti; čeka i drži node dok traje. Baca kad backup nije uspio.
     */
    public void runInJob(Job job, String svc) {
        ServiceName.validate(svc);
        ServiceSpec spec = ClusterState.load(git).services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        String node = spec.node();
        boolean claim = !nodeOps.owns(node);
        if (claim) nodeOps.claimWaiting(node, "prvi backup " + svc);
        try {
            runJob(job, svc, node, "manual");
        } finally {
            if (claim) nodeOps.release(node);
        }
    }

    private void runJob(Job job, String svc, String node, String reason) {
        running.add(svc);
        try (NodeExecutor ex = executors.forNode(node)) {
            runScript(ex, job, svc, null, false, null, reason);
        } finally {
            running.remove(svc);
            try {
                sync(svc);
            } catch (RuntimeException e) {
                LOG.warn("Sinkronizacija stanja backupa nakon ručnog backupa nije uspjela", e);
            }
        }
    }

    /**
     * Izvodi instaliranu skriptu servisa (s {@code SPAAS_MODE=<mode>} ako {@code mode} nije null) kao dva koraka
     * posla i vraća {@code ts} novog {@code last.json}. Baca ako backup nije uspio ili {@code last.json} nije novi.
     * Ne sinkronizira stanje (pozivatelj zove {@link #sync(String)}).
     */
    String runScript(NodeExecutor ex, Job job, String svc, String mode) {
        return runScript(ex, job, svc, mode, false, null, "manual");
    }

    /**
     * Sigurnosna snimka prije vraćanja (povod {@code safety}): {@code SPAAS_IGNORE_RESTORE_MARKER=1}, jer je vraćanje
     * već zapisalo oznaku. Inače kao {@link #runScript(NodeExecutor, Job, String, String)}.
     */
    public String runSafety(NodeExecutor ex, Job job, String svc, String mode) {
        return runScript(ex, job, svc, mode, true, null, "safety");
    }

    /**
     * Završni backup prije brisanja servisa: način full-stop, zaobilazi oznaku vraćanja (koju brisanje drži dok radi)
     * i označava snimku za čuvanje do {@code keepUntil} ({@link BackupScript#KEEP_UNTIL_FILE}, resticova oznaka
     * {@code keep-until-<datum>}). Vraća {@code ts} snimke (ISO); baca ako backup nije uspio, kao
     * {@link #runScript(NodeExecutor, Job, String, String)}.
     *
     * @param keepUntil datum {@code YYYYMMDD} (UTC)
     */
    public String runFinal(NodeExecutor ex, Job job, String svc, String keepUntil) {
        if (keepUntil == null || !keepUntil.matches("\\d{8}")) {
            throw new IllegalArgumentException("keepUntil mora biti YYYYMMDD: " + keepUntil);
        }
        return runScript(ex, job, svc, BackupPlanner.FULL_STOP, true, keepUntil, "final");
    }

    /**
     * Snimka prije nadogradnje (povod {@code upgrade}), u načinu servisa; servis se nakon nje pokreće kao i inače.
     * Vraća {@code ts} snimke; baca ako backup nije uspio, kao {@link #runFinal}. Pozivatelj drži bravu noda.
     * <p>
     * Kad baci (i kad skripta nije ni krenula, npr. stara skripta odbije povod), pozivatelj u {@code finally} mora
     * servis vratiti u rad ({@code <cmd> up -d} sa starim composeom): trap skripte pokreće samo kontejnere koje je
     * sam zaustavio, a SSH prekid ili istek vremena ne prolaze kroz njega.
     */
    public String runForUpgrade(NodeExecutor ex, Job job, String svc) {
        return runScript(ex, job, svc, null, false, null, "upgrade", false);
    }

    /**
     * Snimka prije premještanja (povod {@code move}): full-stop, a servis nakon kopije ostaje zaustavljen
     * ({@code SPAAS_LEAVE_STOPPED=1}), da se podaci više ne mijenjaju; zaobilazi oznaku vraćanja. Vraća {@code ts};
     * baca ako backup nije uspio. O ponovnom pokretanju (izvor ili cilj) odlučuje pozivatelj.
     * <p>
     * Ugovor pozivatelja: na svaki izuzetak servis se u {@code finally} ponovno pokreće na izvoru, a dok servis stoji
     * stanje „zaustavljen zbog premještanja“ mora biti zapisano (npr. red posla u SQLiteu), da ga kontroler nakon
     * pada vrati u rad. Skripta uz {@code SPAAS_LEAVE_STOPPED} na neuspjeh ostavlja {@code /backups/<svc>/.stopped}
     * (sljedeći backup ili entrypoint pokreću te kontejnere), a briše ga tek zajedno sa zapisom {@code ok} u
     * last.json; nakon uspjeha je servis zaustavljen bez tog popisa i odgovornost je samo kontrolerova.
     */
    public String runForMove(NodeExecutor ex, Job job, String svc) {
        return runScript(ex, job, svc, BackupPlanner.FULL_STOP, true, null, "move", true);
    }

    private String runScript(NodeExecutor ex, Job job, String svc, String mode, boolean ignoreRestoreMarker,
            String keepUntil, String reason) {
        return runScript(ex, job, svc, mode, ignoreRestoreMarker, keepUntil, reason, false);
    }

    /** @param reason povod snimke ({@code SPAAS_REASON}): manual | final | safety | verify | upgrade | move */
    private String runScript(NodeExecutor ex, Job job, String svc, String mode, boolean ignoreRestoreMarker,
            String keepUntil, String reason, boolean leaveStopped) {
        if (leaveStopped && !BackupPlanner.FULL_STOP.equals(mode)) {
            throw new IllegalArgumentException("SPAAS_LEAVE_STOPPED radi samo uz način full-stop");
        }
        ServiceName.validate(svc);
        if (mode != null && !BackupPlanner.MODES.contains(mode)) {
            throw new IllegalArgumentException("Nepoznat način backupa: " + mode);
        }
        Optional<LastRun> before = readLast(ex, svc);
        var run = job.step(mode == null ? "Izvođenje skripte backupa" : "Izvođenje skripte backupa (način " + mode + ")");
        String env = (mode == null ? "" : "-e SPAAS_MODE=" + mode + " ")
                + (ignoreRestoreMarker ? "-e SPAAS_IGNORE_RESTORE_MARKER=1 " : "")
                + (keepUntil == null ? "" : "-e SPAAS_KEEP_UNTIL=" + keepUntil + " ")
                + (leaveStopped ? "-e SPAAS_LEAVE_STOPPED=1 " : "")
                + "-e SPAAS_REASON=" + reason + " ";
        String command = "docker exec " + env + BackupInstaller.NODE_PROJECT + " " + BackupInstaller.ETC_BACKUP + "/"
                + svc + ".sh";
        ExecResult r = ex.exec(command, RUN_TIMEOUT);
        String output = (r.stdout() + r.stderr()).strip();
        if (!output.isEmpty()) {
            job.log(output);
        }
        run.ok("izlaz " + r.exitCode());
        var check = job.step("Provjera last.json");
        Optional<LastRun> after = readLast(ex, svc);
        String problem = problem(before.orElse(null), after.orElse(null));
        if (problem != null) {
            check.fail(problem);
            throw new IllegalStateException(problem);
        }
        check.ok(after.get().ts());
        return after.get().ts();
    }

    private static String problem(LastRun before, LastRun after) {
        if (after == null) {
            return "Skripta nije zapisala last.json";
        }
        if (!OK.equals(after.status())) {
            return "Backup nije uspio" + (after.error() == null || after.error().isBlank() ? "" : ": " + after.error());
        }
        Instant a = parseInstant(after.ts());
        Instant b = before == null ? null : parseInstant(before.ts());
        if (a == null || (b != null && !a.isAfter(b))) {
            return "last.json nije ažuriran nakon izvođenja skripte";
        }
        return null;
    }

    private static Optional<LastRun> readLast(NodeExecutor ex, String svc) {
        return ex.read("/backups/" + svc + "/last.json").map(b -> {
            try {
                return lastRun(JSON.readTree(b));
            } catch (tools.jackson.core.JacksonException e) {
                return null;
            }
        });
    }

    // ---- sinkronizacija ----

    /** Svi usklađeni servisi, po nodeu. Greška jednog noda ne dira ostale ni stare retke. */
    public void sync() {
        ClusterState state = ClusterState.load(git);
        Map<String, List<String>> byNode = new TreeMap<>();
        state.services().values().stream().filter(ServiceSpec::isManaged)
                .forEach(s -> byNode.computeIfAbsent(s.node(), k -> new ArrayList<>()).add(s.name()));
        syncLock.lock();
        try {
            byNode.forEach((node, svcs) -> syncNode(state, node, svcs));
        } finally {
            syncLock.unlock();
        }
    }

    /** Samo jedan servis (nakon ručnog backupa). */
    public void sync(String svc) {
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(svc);
        if (spec == null || !spec.isManaged()) {
            return;
        }
        syncLock.lock();
        try {
            syncNode(state, spec.node(), List.of(svc));
        } finally {
            syncLock.unlock();
        }
    }

    private record NodeSvc(LastRun last, Map<String, Snapshot> local, Progress progress) {}

    private void syncNode(ClusterState state, String node, List<String> svcs) {
        try (NodeExecutor ex = executors.forNode(node)) {
            ExecResult r = ex.exec(readCommand(svcs), READ_TIMEOUT);
            if (!r.ok()) {
                LOG.warnf("Čitanje stanja backupa s noda %s nije uspjelo: %s", node,
                        (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip());
                return;
            }
            Map<String, NodeSvc> parsed = new LinkedHashMap<>();
            Map<String, String> crons = new LinkedHashMap<>();
            parseOutput(r.stdout(), parsed, crons);
            ClusterConfig.BackupTarget target = state.cluster().backup();
            for (String svc : svcs) {
                NodeSvc n = parsed.get(svc);
                if (n == null) {
                    continue;
                }
                intervals.put(svc, interval(crons.get(svc)));
                if (n.last() == null) {
                    last.remove(svc);
                } else {
                    last.put(svc, n.last());
                }
                if (n.progress() == null) {
                    progress.remove(svc);
                } else {
                    progress.put(svc, n.progress());
                }
                store(svc, n, offsite(ex, svc, target));
            }
        } catch (RuntimeException e) {
            LOG.warnf("Sinkronizacija stanja backupa za node %s nije uspjela: %s", node, e.getMessage());
        }
    }

    /** Jedna naredba po nodeu: po servisu last.json i sažetak manifesta, na kraju crontab. jq je u spaas-node. */
    static String readCommand(List<String> svcs) {
        String script = "for s in " + String.join(" ", svcs) + "; do\n"
                + "  d=/backups/$s\n"
                + "  last=$(jq -c . \"$d/last.json\" 2>/dev/null) || last=null\n"
                + "  [ -n \"$last\" ] || last=null\n"
                // backup u tijeku (i kad ga je pokrenuo cron): progress.json koji skripta osvježava; stariji od
                // 10 min (backup prekinut bez čišćenja) se ne računa
                + "  prog=null\n"
                + "  if [ -n \"$(find \"$d\"/progress.json -mmin -10 2>/dev/null)\" ]; then\n"
                + "    prog=$(jq -c 'select(type == \"object\") | {phase, percent}' \"$d/progress.json\""
                + " 2>/dev/null) || prog=null\n"
                + "    [ -n \"$prog\" ] || prog=null\n"
                + "  fi\n"
                + "  snaps=$(for f in \"$d\"/*/manifest.json; do\n"
                + "    [ -f \"$f\" ] && jq -c 'select(type == \"object\" and .ts != null)"
                + " | {ts, sizeBytes, commit, reason, mode, imageRefs, complete: 1}' \"$f\" 2>/dev/null\n"
                + "  done | jq -cs . 2>/dev/null) || snaps=\n"
                + "  [ -n \"$snaps\" ] || snaps='[]'\n"
                + "  printf '{\"service\":\"%s\",\"last\":%s,\"progress\":%s,\"snapshots\":%s}\\n'"
                + " \"$s\" \"$last\" \"$prog\" \"$snaps\"\n"
                + "done\n"
                + "jq -Rs '{crontab: .}' " + BackupInstaller.CRONTAB + " 2>/dev/null"
                + " || echo '{\"crontab\":\"\"}'\n";
        return "docker exec " + BackupInstaller.NODE_PROJECT + " sh -c " + quote(script);
    }

    private static void parseOutput(String out, Map<String, NodeSvc> services, Map<String, String> crons) {
        for (String line : out.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode n;
            try {
                n = JSON.readTree(line);
            } catch (tools.jackson.core.JacksonException e) {
                continue;
            }
            if (n.hasNonNull("crontab")) {
                for (String l : n.get("crontab").asString("").split("\n")) {
                    Matcher m = CRON_LINE.matcher(l.strip());
                    if (m.matches()) {
                        crons.put(m.group(2), m.group(1));
                    }
                }
            } else if (n.hasNonNull("service")) {
                services.put(n.get("service").asString(""), nodeSvc(n));
            }
        }
    }

    private static NodeSvc nodeSvc(JsonNode n) {
        LastRun l = lastRun(n.get("last"));
        Map<String, Snapshot> local = new LinkedHashMap<>();
        JsonNode snaps = n.get("snapshots");
        if (snaps != null && snaps.isArray()) {
            for (JsonNode s : snaps) {
                if (s.hasNonNull("ts") && s.path("complete").asInt(0) == 1) {
                    String ts = s.get("ts").asString("");
                    local.put(ts, new Snapshot(ts, OK, longOrNull(s, "sizeBytes"), null,
                            s.hasNonNull("commit") ? s.get("commit").asString("") : null, "local", false,
                            reason(s), mode(s), imageRefs(s.get("imageRefs"))));
                }
            }
        }
        JsonNode p = n.get("progress");
        Progress progress = p != null && p.isObject()
                ? new Progress(text(p, "phase"), p.path("percent").canConvertToInt() && p.hasNonNull("percent")
                        ? p.get("percent").asInt(0) : null)
                : null;
        return new NodeSvc(l, local, progress);
    }

    private static String text(JsonNode n, String field) {
        return n.hasNonNull(field) ? n.get(field).asString("") : null;
    }

    private static LastRun lastRun(JsonNode n) {
        if (n == null || !n.isObject() || !n.hasNonNull("ts") || !n.hasNonNull("status")) {
            return null;
        }
        return new LastRun(n.get("ts").asString(""), n.get("status").asString(""), longOrNull(n, "durationSec"),
                longOrNull(n, "sizeBytes"), n.hasNonNull("error") ? n.get("error").asString("") : null, reason(n),
                mode(n));
    }

    private static String reason(JsonNode n) {
        String r = text(n, "reason");
        return r != null && REASONS.contains(r) ? r : null;
    }

    /** Najviše toliko kontejnera iz manifesta; više je znak pokvarenog ili podmetnutog manifesta. */
    private static final int MAX_IMAGE_REFS = 64;

    /** {@code imageRefs} iz manifesta: samo tekstualne vrijednosti razumne duljine; drugo se preskače. */
    static Map<String, String> imageRefs(JsonNode n) {
        Map<String, String> out = new LinkedHashMap<>();
        if (n == null || !n.isObject()) return out;
        for (var e : n.properties()) {
            if (out.size() >= MAX_IMAGE_REFS) break;
            if (e.getKey().length() <= 64 && e.getValue().isTextual() && e.getValue().asString("").length() <= 512) {
                out.put(e.getKey(), e.getValue().asString(""));
            }
        }
        return out;
    }

    private static String mode(JsonNode n) {
        String m = text(n, "mode");
        return m != null && BackupPlanner.MODES.contains(m) ? m : null;
    }

    private static Long longOrNull(JsonNode n, String field) {
        return n.hasNonNull(field) && n.get(field).canConvertToLong() ? n.get(field).asLong(0) : null;
    }

    /**
     * Vremena (ISO) snimki u restic repozitoriju servisa ili {@code null} kad se offsite ovaj put ne osvježava
     * (nije prošao sat ili restic nije uspio), pa vrijedi ono što je u tablici. Bez cilja backupa je prazno.
     */
    private java.util.Set<String> offsite(NodeExecutor ex, String svc, ClusterConfig.BackupTarget target) {
        if (target == null || target.url() == null || target.url().isBlank()) {
            return java.util.Set.of();
        }
        Instant checked = offsiteChecked.get(svc);
        if (checked != null && Duration.between(checked, now.get()).compareTo(OFFSITE_EVERY) < 0) {
            return null;
        }
        offsiteChecked.put(svc, now.get());
        String repo = target.url().replaceAll("/+$", "") + "/spaas/" + svc;
        try {
            ExecResult r = ex.exec("docker exec " + BackupInstaller.NODE_PROJECT + " sh -c "
                    + quote(snapshotsCommand(repo, svc)), RESTIC_TIMEOUT);
            if (!r.ok()) {
                LOG.warnf("restic snapshots za %s nije uspio: %s", svc, r.stderr().strip());
                return null;
            }
            java.util.Set<String> out = new java.util.TreeSet<>();
            for (JsonNode s : JSON.readTree(r.stdout())) {
                for (JsonNode p : s.path("paths")) {
                    Matcher m = SNAPSHOT_DIR.matcher(p.asString(""));
                    if (m.find()) {
                        out.add(m.group(1) + "-" + m.group(2) + "-" + m.group(3) + "T" + m.group(4) + ":"
                                + m.group(5) + ":" + m.group(6) + "Z");
                    }
                }
            }
            return out;
        } catch (RuntimeException e) {
            LOG.warnf("restic snapshots za %s nije uspio: %s", svc, e.getMessage());
            return null;
        }
    }

    /** {@code restic snapshots} servisa u {@code spaas-node} (vjerodajnice noda, lozinka servisa; sftp: ključ noda). */
    static String snapshotsCommand(String repo, String svc) {
        return "set -a; . " + BackupInstaller.NODE_ENV + "; set +a; RESTIC_REPOSITORY=" + quote(repo)
                + " RESTIC_PASSWORD_FILE=" + quote(BackupInstaller.ETC_RESTIC + "/" + svc + ".pass")
                // samo čitanje: kratko čekanje na tuđi isključivi lock (prune), inače vrijedi stanje iz tablice
                + " restic" + SftpTarget.resticOption(repo) + " snapshots --json --tag " + quote(svc)
                + " --retry-lock 1m";
    }

    /** Zamjenjuje retke servisa: lokalno s noda, offsite novo ili prethodno stanje; {@code verified} se čuva. */
    private void store(String svc, NodeSvc n, java.util.Set<String> freshOffsite) {
        Map<String, Snapshot> existing = loadRows(svc);
        java.util.Set<String> offsite = freshOffsite;
        if (offsite == null) {
            offsite = new java.util.TreeSet<>();
            for (Snapshot s : existing.values()) {
                if (!"local".equals(s.location())) {
                    offsite.add(s.ts());
                }
            }
        }
        Map<String, Snapshot> local = new LinkedHashMap<>(n.local());
        if (n.last() != null && FAILED.equals(n.last().status()) && !local.containsKey(n.last().ts())) {
            local.put(n.last().ts(), new Snapshot(n.last().ts(), FAILED, n.last().sizeBytes(),
                    n.last().durationSec(), null, "local", false, n.last().reason(), n.last().mode()));
        }
        Map<String, Snapshot> merged = new TreeMap<>();
        for (Snapshot s : local.values()) {
            Snapshot old = existing.get(s.ts());
            Long dur = s.durationSec();
            if (n.last() != null && s.ts().equals(n.last().ts()) && n.last().durationSec() != null) {
                dur = n.last().durationSec();
            } else if (dur == null && old != null) {
                dur = old.durationSec();
            }
            boolean both = offsite.contains(s.ts()) && OK.equals(s.status());
            merged.put(s.ts(), new Snapshot(s.ts(), s.status(), s.sizeBytes(), dur, s.commit(),
                    both ? "both" : "local", old != null && old.verified(), s.reason(), s.mode(), s.images()));
        }
        for (String ts : offsite) {
            if (!merged.containsKey(ts)) {
                Snapshot old = existing.get(ts);
                merged.put(ts, new Snapshot(ts, OK, old == null ? null : old.sizeBytes(),
                        old == null ? null : old.durationSec(), old == null ? null : old.commit(), "offsite",
                        old != null && old.verified(), old == null ? null : old.reason(),
                        old == null ? null : old.mode(), old == null ? Map.of() : old.images()));
            }
        }
        // neuspjeli pokušaji koje je pregazio sljedeći backup ostaju neko vrijeme (sažetak zadnja 24 h ih broji)
        Instant keepFrom = now.get().minus(Duration.ofDays(FAILED_KEPT_DAYS));
        for (Snapshot old : existing.values()) {
            Instant ts = parseInstant(old.ts());
            if (FAILED.equals(old.status()) && !merged.containsKey(old.ts()) && ts != null
                    && !ts.isBefore(keepFrom)) {
                merged.put(old.ts(), old);
            }
        }
        replaceRows(svc, merged.values());
    }

    // ---- SQLite ----

    private Map<String, Snapshot> loadRows(String svc) {
        Map<String, Snapshot> out = new LinkedHashMap<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT ts, status, size_bytes, duration_sec, \"commit\","
                        + " location, verified, reason, mode, images FROM backup_snapshot WHERE service = ?"
                        + " ORDER BY ts")) {
            ps.setString(1, svc);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), new Snapshot(rs.getString(1), rs.getString(2),
                            nullableLong(rs, 3), nullableLong(rs, 4), rs.getString(5), rs.getString(6),
                            rs.getInt(7) != 0, rs.getString(8), rs.getString(9), imagesFromDb(rs.getString(10))));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje snimki backupa nije uspjelo", e);
        }
        return out;
    }

    private static Map<String, String> imagesFromDb(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return imageRefs(JSON.readTree(json));
        } catch (tools.jackson.core.JacksonException e) {
            return Map.of();
        }
    }

    private static String imagesToDb(Map<String, String> images) {
        if (images.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(new java.util.TreeMap<>(images));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Long nullableLong(ResultSet rs, int col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private void replaceRows(String svc, Iterable<Snapshot> rows) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement del = c.prepareStatement("DELETE FROM backup_snapshot WHERE service = ?");
                    PreparedStatement ins = c.prepareStatement("INSERT INTO backup_snapshot(service, ts, status,"
                            + " size_bytes, duration_sec, \"commit\", location, verified, reason, mode, images)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                del.setString(1, svc);
                del.executeUpdate();
                for (Snapshot s : rows) {
                    ins.setString(1, svc);
                    ins.setString(2, s.ts());
                    ins.setString(3, s.status());
                    ins.setObject(4, s.sizeBytes());
                    ins.setObject(5, s.durationSec());
                    ins.setString(6, s.commit());
                    ins.setString(7, s.location());
                    ins.setInt(8, s.verified() ? 1 : 0);
                    ins.setString(9, s.reason());
                    ins.setString(10, s.mode());
                    ins.setString(11, imagesToDb(s.images()));
                    ins.executeUpdate();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis snimki backupa nije uspio", e);
        }
    }

    private static Instant parseInstant(String ts) {
        try {
            return ts == null ? null : Instant.parse(ts);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }
}
