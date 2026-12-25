package net.slavus.spaas.backup;

import net.slavus.spaas.Mappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.RecipientsFile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Backup stanja kontrolera ({@code spaas.db} i {@code keys/}) na cilj backupa klastera, u zaseban restic repozitorij
 * {@code <cilj>/}{@value #REPO_NAME} (oznaka {@value #TAG}). restic radi u procesu kontrolera ({@link ResticProcess},
 * samo {@code s3:} i {@code rest:}), s administratorskim vjerodajnicama cilja; ništa ne ide na node. Lozinka
 * repozitorija je u gitu ({@link RepoPaths#controllerResticPassword()}), šifrirana za ključ klastera i sve recovery
 * ključeve: nakon gubitka gatewaya vraća se recovery ključem (docs/guide/manual-operation.md).
 *
 * <p>Raspored: dnevno u 03:30 lokalnog vremena kontrolera uz jitter po procesu, nadoknada kad zadnjeg pokušaja nije
 * bilo {@link #CATCH_UP}, i {@link #DEBOUNCE} nakon promjene lokalnih korisnika ili {@code keys/} (nova promjena pomiče
 * rok; neuspjeli backup nakon promjene ponavlja se jednom). Promjena se prepoznaje otiskom (SHA-256): u memoriji
 * zadnji viđeni, u {@code controller_backup.fingerprint} otisak zadnjeg uspješnog backupa (promjena dok kontroler ne
 * radi). Najviše jedan backup u tijeku.
 *
 * <p>Pod {@link RepoLock} se samo čita git (i jednom commita nova lozinka); restic, kopija baze i mrežni I/O su izvan
 * njega. Tajne su samo u okolini podprocesa; izlaz restica se redigira prije zapisa ({@code controller_backup}), loga i
 * audita.
 */
@ApplicationScoped
public class ControllerBackupService {

    public static final String FAILED = "CONTROLLER_BACKUP_FAILED";
    public static final String STALE = "CONTROLLER_BACKUP_STALE";
    public static final String UNAVAILABLE = "CONTROLLER_BACKUP_UNAVAILABLE";
    public static final String UNSUPPORTED_TARGET = "CONTROLLER_BACKUP_UNSUPPORTED_TARGET";
    public static final String NO_TARGET = "CONTROLLER_BACKUP_NO_TARGET";
    public static final String NO_ADMIN = "CONTROLLER_BACKUP_NO_ADMIN_CREDENTIALS";
    public static final String RUNNING = "CONTROLLER_BACKUP_RUNNING";

    public static final String KIND_FAILED = "controller-backup-failed";
    public static final String KIND_STALE = "controller-backup-stale";
    public static final String KIND_NO_RECOVERY = "controller-backup-no-recovery-key";
    public static final String KIND_UNSUPPORTED = "controller-backup-unsupported-target";
    public static final String KIND_MAINTENANCE_FAILED = "controller-backup-maintenance-failed";

    public static final String REPO_NAME = "spaas-controller";
    public static final String TAG = "controller";
    public static final String HOST = "spaas-controller";
    /** Pravila čuvanja snimki kontrolera (i u mjesečnom pruneu, {@link ResticMaintenance}). */
    public static final int KEEP_DAILY = 7;
    public static final int KEEP_WEEKLY = 4;
    public static final int KEEP_MONTHLY = 6;

    static final String AUDIT_FAILED = "backup kontrolera nije uspio";
    static final String COMMIT = "backup kontrolera: restic lozinka";
    static final Duration TIMEOUT = Duration.ofHours(1);
    static final Duration DEBOUNCE = Duration.ofMinutes(5);
    static final Duration STALE_AFTER = Duration.ofHours(48);
    static final Duration CATCH_UP = Duration.ofHours(25);
    static final Duration MAX_JITTER = Duration.ofMinutes(20);
    static final int MAX_DETAIL = 300;

    private static final Logger LOG = Logger.getLogger(ControllerBackupService.class);
    private static final ObjectMapper JSON = Mappers.json();
    private static final Pattern NOT_EXIST = Pattern.compile(
            "(?i)does not exist|no such file or directory|NoSuchKey|status code 404|404 Not Found");
    private static final Pattern ACCESS_ERROR = Pattern.compile("(?i)access denied|AccessDenied|permission denied"
            + "|forbidden|unauthori[sz]ed|\\b40[13]\\b|InvalidAccessKeyId|SignatureDoesNotMatch"
            + "|authentication failed|wrong password|no key found");
    private static final int EXIT_NO_REPOSITORY = 10;

    /** Što je pokrenulo backup (u tablici i API-ju). */
    public enum Trigger {
        SCHEDULE, CHANGE, MANUAL;

        public String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** Ishod jednog pokretanja; {@code code} je kod greške ili null. */
    public record Result(boolean ok, String code, String snapshotId) {}

    /**
     * Stanje za GUI. {@code unavailableCode}: zašto se backup ne radi ({@link #UNAVAILABLE}, {@link #NO_TARGET},
     * {@link #UNSUPPORTED_TARGET}) ili null. Bez adrese repozitorija i ikakve tajne.
     */
    public record Status(boolean available, String unavailableCode, boolean running, String lastAttempt,
            String lastSuccess, String snapshotId, String errorCode, String errorDetail, String trigger,
            int recoveryKeys, String nextRun) {}

    /** Backup je već u tijeku (ručno pokretanje: 409). */
    public static final class BusyException extends IllegalStateException {
        public BusyException() {
            super("Backup kontrolera je već u tijeku");
        }
    }

    private final GitStore git;
    private final DataSource ds;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ResticProcess restic;
    private final Audit audit;
    private final JobService jobs;
    private final Path stateDir;
    private final Path keysDir;
    private final Supplier<Instant> now;
    private final ZoneId zone;
    private final ReentrantLock runLock = new ReentrantLock();
    /** Jitter dnevnog backupa (po procesu); testovi ga fiksiraju. */
    Duration jitter = Duration.ofSeconds(ThreadLocalRandom.current().nextLong(MAX_JITTER.toSeconds()));

    private final Object tickLock = new Object();
    private String lastSeen;
    private Instant changeDeadline;
    /** Neuspjeli backup nakon promjene ponavlja se jednom (nakon još jednog debouncea). */
    private boolean changeRetried;
    private Instant nextDaily;

    @Inject
    public ControllerBackupService(GitStore git, DataSource ds, AgeIdentity identity, ResticProcess restic,
            Audit audit, JobService jobs, @ConfigProperty(name = "spaas.state-dir") String stateDir,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, ds, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity::current, restic, audit, jobs,
                Path.of(stateDir), Path.of(keysDir), Instant::now, ZoneId.systemDefault());
    }

    public ControllerBackupService(GitStore git, DataSource ds, AgeCrypto crypto, Supplier<String> identity,
            ResticProcess restic, Audit audit, JobService jobs, Path stateDir, Path keysDir, Supplier<Instant> now,
            ZoneId zone) {
        this.git = git;
        this.ds = ds;
        this.crypto = crypto;
        this.identity = identity;
        this.restic = restic;
        this.audit = audit;
        this.jobs = jobs;
        this.stateDir = stateDir;
        this.keysDir = keysDir;
        this.now = now;
        this.zone = zone;
    }

    void onStart(@Observes StartupEvent ev) {
        ControllerSnapshot.removeStale(stateDir);
    }

    @Scheduled(every = "60s", delayed = "90s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledTick() {
        try {
            tick();
        } catch (RuntimeException e) {
            LOG.warnf(e, "Raspored backupa kontrolera nije uspio");
        }
    }

    /** Jedno otkucavanje rasporeda: promjene (debounce), dnevni termin i nadoknada. */
    void tick() {
        Instant t = now.get();
        Trigger trigger;
        synchronized (tickLock) {
            String fp = fingerprint();
            if (lastSeen == null) {
                // prvo otkucavanje: promjena od zadnjeg uspješnog backupa (npr. dok kontroler nije radio)
                lastSeen = fp;
                Row row = row();
                if (row != null && row.fingerprint() != null && !row.fingerprint().equals(fp)) {
                    changeDeadline = t.plus(DEBOUNCE);
                }
            } else if (!fp.equals(lastSeen)) {
                lastSeen = fp;
                changeDeadline = t.plus(DEBOUNCE);
                changeRetried = false;
            }
            if (nextDaily == null) {
                nextDaily = nextDaily(t, zone, jitter);
            }
            if (changeDeadline != null && !t.isBefore(changeDeadline)) {
                trigger = Trigger.CHANGE;
            } else if (!t.isBefore(nextDaily) || catchUp(t)) {
                trigger = Trigger.SCHEDULE;
            } else {
                return;
            }
            if (inactiveReason() != null) {
                changeDeadline = null;
                nextDaily = nextDaily(t, zone, jitter);
                return;
            }
        }
        Result r = run(trigger, null, null);
        synchronized (tickLock) {
            if (!RUNNING.equals(r.code())) {
                if (trigger == Trigger.CHANGE) {
                    if (!r.ok() && !changeRetried) {
                        changeRetried = true;
                        changeDeadline = now.get().plus(DEBOUNCE);
                    } else {
                        changeRetried = false;
                        changeDeadline = null;
                    }
                }
                nextDaily = nextDaily(now.get(), zone, jitter);
            }
        }
    }

    private boolean catchUp(Instant t) {
        Row row = row();
        Instant last = row == null || row.lastAttempt() == null ? null : Instant.parse(row.lastAttempt());
        return last == null || !t.isBefore(last.plus(CATCH_UP));
    }

    /** Sljedeći dnevni termin (03:30 lokalno + jitter) strogo nakon {@code after}. */
    static Instant nextDaily(Instant after, ZoneId zone, Duration jitter) {
        ZonedDateTime day = after.atZone(zone).toLocalDate().atTime(3, 30).atZone(zone).plus(jitter);
        while (!day.toInstant().isAfter(after)) {
            day = day.toLocalDate().plusDays(1).atTime(3, 30).atZone(zone).plus(jitter);
        }
        return day.toInstant();
    }

    /**
     * Ručni backup kao posao. @return id posla
     *
     * @throws BusyException backup je u tijeku
     */
    public String start(String user) {
        String who = user == null || user.isBlank() ? Audit.SYSTEM_USER : user;
        if (runLock.isLocked()) {
            throw new BusyException();
        }
        return jobs.start("backup kontrolera", who, job -> {
            Result r = run(Trigger.MANUAL, job, who);
            if (!r.ok()) {
                job.code(r.code());
                throw new IllegalStateException(r.code().equals(RUNNING) ? new BusyException().getMessage()
                        : "Backup kontrolera nije uspio (" + r.code() + ")");
            }
        });
    }

    /** Ulazi iz gita (pod RepoLockom): adresa repozitorija, šifrirane vjerodajnice i lozinka. */
    private record Inputs(String repository, byte[] admin, byte[] password, String skipCode) {}

    /**
     * Jedan backup. Bez restica, bez cilja ili sa SFTP ciljem ne radi ništa i ne zapisuje pokušaj.
     *
     * @param job posao za korake i log ili null
     * @param user korisnik za audit ili null (sustav)
     */
    public Result run(Trigger trigger, Job job, String user) {
        if (!runLock.tryLock()) {
            return new Result(false, RUNNING, null);
        }
        try {
            if (!restic.available()) {
                log(job, "restic nije dostupan u ovom imageu kontrolera (JVM); backup kontrolera radi native image");
                return new Result(false, UNAVAILABLE, null);
            }
            Instant started = now.get().truncatedTo(ChronoUnit.SECONDS);
            Inputs in;
            try {
                in = RepoLock.run(this::inputs);
            } catch (RuntimeException e) {
                return fail(started, trigger, user, job, FAILED, message(e), List.of());
            }
            if (in.skipCode() != null) {
                if (NO_ADMIN.equals(in.skipCode())) {
                    return fail(started, trigger, user, job, NO_ADMIN,
                            "administratorske vjerodajnice backupa nisu postavljene", List.of());
                }
                log(job, in.skipCode().equals(NO_TARGET) ? "Cilj backupa nije postavljen"
                        : "Backup kontrolera radi samo sa s3: i rest: ciljem");
                return new Result(false, in.skipCode(), null);
            }
            return backup(in, started, trigger, user, job);
        } finally {
            runLock.unlock();
        }
    }

    private Inputs inputs() {
        BackupTarget target = ClusterState.load(git).cluster().backup();
        String skip = skipCode(target);
        if (skip != null) {
            return new Inputs(null, null, null, skip);
        }
        byte[] admin = git.read(RepoPaths.backupAdmin()).orElse(null);
        if (admin == null) {
            return new Inputs(null, null, null, NO_ADMIN);
        }
        byte[] password = git.read(RepoPaths.controllerResticPassword()).orElse(null);
        if (password == null) {
            git.fetchAndFastForward();
            password = git.read(RepoPaths.controllerResticPassword()).orElse(null);
            if (password == null) {
                password = crypto.encrypt(BackupSecrets.newPassword().getBytes(StandardCharsets.UTF_8),
                        Recipients.read(git));
                CommitPush.run(git, git.head(), Map.of(RepoPaths.controllerResticPassword(), password), Set.of(),
                        COMMIT, BackupSecrets.SYSTEM_AUTHOR);
            }
        }
        return new Inputs(repository(target.url()), admin, password, null);
    }

    /** {@link #NO_TARGET}, {@link #UNSUPPORTED_TARGET} ili null kad cilj odgovara. */
    private static String skipCode(BackupTarget target) {
        if (target == null || target.url() == null || target.url().isBlank()) {
            return NO_TARGET;
        }
        return ResticMaintenance.onController(target.url().strip()) ? null : UNSUPPORTED_TARGET;
    }

    /** {@code <cilj>/spaas-controller}. */
    public static String repository(String targetUrl) {
        return targetUrl.strip().replaceAll("/+$", "") + "/" + REPO_NAME;
    }

    private Result backup(Inputs in, Instant started, Trigger trigger, String user, Job job) {
        List<String> secrets = new ArrayList<>();
        Map<String, String> env;
        try {
            EnvFile admin = EnvFile.parse(crypto.decrypt(in.admin(), identity.get()));
            admin.entries().stream().map(EnvEntry::value).forEach(secrets::add);
            String password = new String(crypto.decrypt(in.password(), identity.get()), StandardCharsets.UTF_8)
                    .strip();
            secrets.add(password);
            env = new LinkedHashMap<>(ResticMaintenance.adminEnv(admin, job));
            env.put("RESTIC_REPOSITORY", in.repository());
            env.put("RESTIC_PASSWORD", password);
            env = Map.copyOf(env);
        } catch (RuntimeException e) {
            return fail(started, trigger, user, job, FAILED, message(e), secrets);
        }
        String fp;
        try {
            fp = fingerprint();
        } catch (RuntimeException e) {
            return fail(started, trigger, user, job, FAILED, message(e), secrets);
        }
        try (ControllerSnapshot snap = ControllerSnapshot.create(ds, stateDir, keysDir)) {
            log(job, "Kopija baze (SQLite online backup) i ključeva spremna" + (snap.lockedCopy()
                    ? "; zbog stalnih pisanja ostatak kopije baze je napravljen pod kratkim write lockom" : ""));
            ExecResult cat = restic(List.of("cat", "config"), env, null);
            if (!cat.ok()) {
                String out = cat.stdout() + "\n" + cat.stderr();
                boolean missing = (cat.exitCode() == EXIT_NO_REPOSITORY || NOT_EXIST.matcher(out).find())
                        && !ACCESS_ERROR.matcher(out).find();
                if (!missing) {
                    return fail(started, trigger, user, job, FAILED, out, secrets);
                }
                log(job, "Repozitorij " + REPO_NAME + " ne postoji, stvaram ga (restic init)");
                ExecResult init = restic(List.of("init"), env, null);
                if (!init.ok()) {
                    return fail(started, trigger, user, job, FAILED, init.stdout() + "\n" + init.stderr(), secrets);
                }
            }
            ExecResult b = restic(List.of("--retry-lock", ResticMaintenance.RETRY_LOCK, "backup", "--json", "--tag",
                    TAG, "--host", HOST, ControllerSnapshot.DB, ControllerSnapshot.KEYS), env, snap.dir());
            if (!b.ok()) {
                return fail(started, trigger, user, job, FAILED, b.stdout() + "\n" + b.stderr(), secrets);
            }
            String id = snapshotId(b.stdout());
            log(job, "Snimka " + (id == null ? "?" : id) + " spremljena u " + REPO_NAME);
            ExecResult f = restic(List.of("--retry-lock", ResticMaintenance.RETRY_LOCK, "forget", "--tag", TAG,
                    "--host", HOST, "--keep-daily", String.valueOf(KEEP_DAILY), "--keep-weekly",
                    String.valueOf(KEEP_WEEKLY), "--keep-monthly", String.valueOf(KEEP_MONTHLY)), env, null);
            if (!f.ok()) {
                String s = ResticMaintenance.summary(ResticMaintenance.redact(f.stderr(), secrets));
                LOG.warnf("restic forget za backup kontrolera nije uspio: %s", s);
                log(job, "restic forget nije uspio (snimka je spremljena): " + s);
            }
            store(started, started, id, null, null, trigger, fp);
            return new Result(true, null, id);
        } catch (RuntimeException e) {
            return fail(started, trigger, user, job, FAILED, message(e), secrets);
        }
    }

    private ExecResult restic(List<String> args, Map<String, String> env, Path workDir) {
        return restic.run(args, env, TIMEOUT, workDir);
    }

    /** {@code snapshot_id} iz zadnje poruke {@code summary} izlaza {@code restic backup --json}. */
    static String snapshotId(String stdout) {
        String id = null;
        for (String line : stdout.split("\n")) {
            String l = line.strip();
            if (!l.startsWith("{")) {
                continue;
            }
            try {
                JsonNode n = JSON.readTree(l);
                if ("summary".equals(n.path("message_type").asString("")) && n.hasNonNull("snapshot_id")) {
                    id = n.get("snapshot_id").asString("");
                }
            } catch (tools.jackson.core.JacksonException e) {
                // redak koji nije JSON
            }
        }
        return id;
    }

    private Result fail(Instant started, Trigger trigger, String user, Job job, String code, String output,
            List<String> secrets) {
        String detail = ResticMaintenance.summary(ResticMaintenance.redact(output, secrets));
        if (detail.length() > MAX_DETAIL) {
            detail = detail.substring(0, MAX_DETAIL) + "…";
        }
        Row old = row();
        store(started, old == null ? null : old.lastSuccess(), old == null ? null : old.snapshotId(), code, detail,
                trigger, old == null ? null : old.fingerprint());
        try {
            audit.record(user == null ? Audit.SYSTEM_USER : user, AUDIT_FAILED, code);
        } catch (RuntimeException e) {
            LOG.warn("Zapis neuspjelog backupa kontrolera u audit nije uspio", e);
        }
        LOG.warnf("Backup kontrolera nije uspio (%s): %s", code, detail);
        log(job, "✗ " + code + (detail.isEmpty() ? "" : ": " + detail));
        return new Result(false, code, null);
    }

    private static void log(Job job, String line) {
        if (job != null) {
            job.log(line);
        }
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }

    // ---- stanje ----

    private record Row(String lastAttempt, String lastSuccess, String snapshotId, String errorCode,
            String errorDetail, String trigger, String fingerprint) {}

    private Row row() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT last_attempt, last_success, snapshot_id, error_code,"
                        + " error_detail, trigger, fingerprint FROM controller_backup WHERE id = 1")) {
            return rs.next() ? new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getString(5), rs.getString(6), rs.getString(7)) : null;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje stanja backupa kontrolera nije uspjelo: " + e.getMessage(), e);
        }
    }

    private void store(Instant attempt, String lastSuccess, String snapshotId, String code, String detail,
            Trigger trigger, String fingerprint) {
        store(attempt, lastSuccess == null ? null : Instant.parse(lastSuccess), snapshotId, code, detail, trigger,
                fingerprint);
    }

    private void store(Instant attempt, Instant lastSuccess, String snapshotId, String code, String detail,
            Trigger trigger, String fingerprint) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT OR REPLACE INTO controller_backup(id, last_attempt, last_success, snapshot_id, error_code,"
                        + " error_detail, trigger, fingerprint) VALUES (1, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, attempt.toString());
            ps.setString(2, lastSuccess == null ? null : lastSuccess.toString());
            ps.setString(3, snapshotId);
            ps.setString(4, code);
            ps.setString(5, detail);
            ps.setString(6, trigger.id());
            ps.setString(7, fingerprint);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("Zapis stanja backupa kontrolera nije uspio", e);
        }
    }

    /** Zašto se backup ne radi ({@link #UNAVAILABLE}, {@link #NO_TARGET}, {@link #UNSUPPORTED_TARGET}) ili null. */
    private String inactiveReason() {
        if (!restic.available()) {
            return UNAVAILABLE;
        }
        return skipCode(ClusterState.load(git).cluster().backup());
    }

    private int recoveryKeys() {
        return (int) RecipientsFile.read(git).stream().filter(e -> e.kind() == RecipientsFile.Kind.RECOVERY).count();
    }

    public Status status() {
        Row r = row();
        String reason = inactiveReason();
        Instant next;
        synchronized (tickLock) {
            next = changeDeadline != null ? changeDeadline : nextDaily;
        }
        return new Status(restic.available(), reason, runLock.isLocked(), r == null ? null : r.lastAttempt(),
                r == null ? null : r.lastSuccess(), r == null ? null : r.snapshotId(),
                r == null ? null : r.errorCode(), r == null ? null : r.errorDetail(), r == null ? null : r.trigger(),
                recoveryKeys(), reason == null && next != null ? next.toString() : null);
    }

    /**
     * Pažnja klastera (samo dok se backup radi: restic i s3/rest cilj): zadnji pokušaj nije uspio, više od
     * {@link #STALE_AFTER} bez uspjeha, klaster bez recovery ključa (backup se tada ne može vratiti).
     */
    public List<Attention> attention() {
        String reason = inactiveReason();
        if (UNSUPPORTED_TARGET.equals(reason)) {
            return List.of(new Attention(KIND_UNSUPPORTED, "warn", "Backup kontrolera (baza i ključevi) se ne radi: "
                    + UNSUPPORTED_TARGET + " (radi samo sa s3: i rest: ciljem, a cilj je SFTP)"));
        }
        if (reason != null) {
            return List.of();
        }
        List<Attention> out = new ArrayList<>();
        Row r = row();
        if (r != null && r.errorCode() != null) {
            out.add(new Attention(KIND_FAILED, "error", "Backup kontrolera (baza i ključevi) nije uspio: "
                    + r.errorCode() + (r.errorDetail() == null || r.errorDetail().isEmpty() ? ""
                            : " (" + r.errorDetail() + ")")));
        }
        if (r != null && r.lastSuccess() != null
                && now.get().isAfter(Instant.parse(r.lastSuccess()).plus(STALE_AFTER))) {
            out.add(new Attention(KIND_STALE, "warn", "Backup kontrolera (baza i ključevi) nije uspio više od 48 h;"
                    + " zadnji uspjeh " + r.lastSuccess()));
        }
        out.addAll(maintenanceAttention());
        if (recoveryKeys() == 0) {
            out.add(new Attention(KIND_NO_RECOVERY, "warn", "Klaster nema recovery ključ: backup kontrolera se nakon"
                    + " gubitka gatewaya ne može vratiti (lozinka repozitorija je šifrirana ključem klastera koji je"
                    + " na gatewayu). Dodaj recovery ključ u Postavke → Tajne."));
        }
        return out;
    }

    /** Zadnje održavanje repozitorija kontrolera ({@link ResticMaintenance}, {@code _controller}) po vrsti, ako nije uspjelo. */
    private List<Attention> maintenanceAttention() {
        List<Attention> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT m.kind, m.output FROM restic_maintenance m WHERE m.service = ? AND m.ok = 0 AND m.ts ="
                        + " (SELECT max(ts) FROM restic_maintenance WHERE service = m.service AND kind = m.kind)"
                        + " ORDER BY m.kind")) {
            ps.setString(1, ResticMaintenance.CONTROLLER);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String kind = rs.getString(1);
                    String summary = ResticMaintenance.summary(rs.getString(2));
                    out.add(new Attention(KIND_MAINTENANCE_FAILED, "error", "Održavanje repozitorija backupa"
                            + " kontrolera (restic " + kind + ") nije uspjelo" + (summary.isEmpty() ? "" : ": " + summary),
                            kind));
                }
            }
        } catch (SQLException e) {
            LOG.warn("Čitanje održavanja repozitorija kontrolera nije uspjelo", e);
        }
        return out;
    }

    // ---- otisak promjena ----

    /**
     * SHA-256 lokalnih korisnika (bez vremena prijave i TOTP koraka) i datoteka {@code keys/}. Nikad se ne logira;
     * u bazi je samo otisak zadnjeg uspješnog backupa (jednosmjerni hash, ulazi su hashevi i ključevi visoke entropije).
     */
    String fingerprint() {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT username, password_hash, display_name, totp_secret,"
                        + " totp_enabled, disabled FROM users ORDER BY username")) {
            while (rs.next()) {
                for (int i = 1; i <= 6; i++) {
                    byte[] v = rs.getBytes(i);
                    md.update(v == null ? new byte[] {0} : v);
                    md.update((byte) 0x1f);
                }
                md.update((byte) 0x1e);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje korisnika nije uspjelo: " + e.getMessage(), e);
        }
        if (Files.isDirectory(keysDir)) {
            try (Stream<Path> s = Files.walk(keysDir)) {
                for (Path p : s.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                    md.update(keysDir.relativize(p).toString().getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                    md.update(Files.readAllBytes(p));
                    md.update((byte) 0x1e);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Čitanje ključeva nije uspjelo: " + e.getMessage(), e);
            }
        }
        return java.util.HexFormat.of().formatHex(md.digest());
    }
}
