package net.slavus.spaas.backup;

import net.slavus.spaas.Mappers;
import static net.slavus.spaas.backup.RestoreService.inNode;
import static net.slavus.spaas.backup.RestoreService.iso;
import static net.slavus.spaas.backup.RestoreService.log;
import static net.slavus.spaas.backup.RestoreService.must;
import static net.slavus.spaas.backup.RestoreService.mustInNode;
import static net.slavus.spaas.backup.RestoreService.tail;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import javax.sql.DataSource;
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
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Tjedna provjera vraćanja (spec 11): zadnja potpuna lokalna snimka servisa vraća se u privremenu kopiju, kopija
 * mora proći provjeru zdravlja i zatim se briše.
 *
 * <p>Kopija se podiže <b>bez gita</b> (nema commita, Caddyja ni {@code domain_owner}), izravno kroz
 * {@link ServiceDeployer#writeFiles} i {@code docker compose}, na nodeu servisa (tamo su lokalna snimka i podaci):
 * <ul>
 *   <li>projekt {@code <svc>-verify}, direktorij {@code <base>/.verify/<svc>/}; nijedna naredba ne cilja projekt
 *       ni direktorij originala</li>
 *   <li>compose snimke kroz {@link ComposeFile#isolatedCopy()}: bez objavljenih portova, {@code container_name} i
 *       mreže {@code edge}; mreže i (nepostojeći) imenovani volumeni dobivaju prefiks projekta</li>
 *   <li>svaki kontejner kopije ima {@code restart: "no"}: nakon restarta noda ili dockera kopija se ne diže
 *       sama</li>
 *   <li>odbija se snimka čiji se compose ne može izolirati ({@link VerifyIsolation}) i provjera za koju na baznoj
 *       putanji nema dovoljno slobodnog prostora (veličina snimke × 1,2 + 1 GiB)</li>
 *   <li>vraćanje datoteka i baza kao u {@link RestoreService} ({@link RestoreSteps}), opseg {@code all}, prije
 *       prvog pokretanja aplikacije (aplikacija nikad ne radi s praznom bazom)</li>
 *   <li>kopija radi s produkcijskim {@code .env} iz snimke, pa posao bilježi upozorenje: e-pošta, webhookovi i
 *       druge vanjske integracije mogu djelovati stvarno dok kopija radi</li>
 * </ul>
 *
 * <p>Čišćenje je uvijek ({@code finally}), i na početku (ostaci provjere prekinute padom kontrolera):
 * {@code docker compose ... down -v --remove-orphans} pa {@code rm -rf} direktorija kopije (putanja se strogo
 * provjerava, {@link #verifyDir}) i radnog direktorija snimke {@code /backups/<svc>/.verify-<ts>} (skriven, pa ga
 * retencija i stanje backupa ne broje kao snimku).
 *
 * <p>Zaostale kopije (pad kontrolera ili noda usred provjere) briše i {@link #sweepLeftovers()}, pri pokretanju
 * kontrolera i na svakom ticku rasporeda.
 *
 * <p>Ne radi dok traje vraćanje istog servisa ({@link ServiceBusy} ili svježa oznaka
 * {@value BackupScript#RESTORE_MARKER} na nodeu). Uspjeh postavlja {@code backup_snapshot.verified = 1}, a
 * neuspjeh je upozorenje servisa ({@code backup_verify}, {@link BackupStatusService#attention}).
 *
 * <p>Raspored: subotom od 03:30 UTC plus pomak po servisu (0 do {@value #MAX_OFFSET_MINUTES} min, iz CRC32 imena),
 * za servise s {@code backup.verify: weekly}; bez vrijednosti je uključeno za servise s bazom (postgres, mariadb,
 * redis, sqlite), a {@code off} isključuje. Servisi se provjeravaju jedan po jedan.
 */
@ApplicationScoped
public class VerifyService {

    static final String PROJECT_SUFFIX = "-verify";
    static final String COMPOSE_LS = "docker compose ls --all --format json";
    static final String VERIFY_DIR = ".verify";
    static final String WORK_PREFIX = ".verify-";
    static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(180);
    static final LocalTime START = LocalTime.of(3, 30);
    static final int MAX_OFFSET_MINUTES = 120;
    static final String SCHEDULER_USER = "spaas";
    static final String OK = "ok";
    static final String FAILED = "failed";
    static final String SKIPPED = "skipped";
    /** Početak poruke preskočene zakazane provjere bez lokalne snimke (upozorenje servisa, {@link #attention}). */
    static final String NO_LOCAL_SNAPSHOT = "Nema lokalne snimke";
    /** Početak upozorenja za preskočenu zakazanu provjeru (vrsta {@code verify-skipped}). */
    static final String SKIPPED_ATTENTION = "zakazana provjera vraćanja preskočena";
    static final int KEEP_ROWS = 20;
    static final Duration JOB_WAIT = Duration.ofHours(8);
    static final long DISK_MARGIN = 1024L * 1024 * 1024;
    private static final String RESTORE_RUNNING = "RESTORE_RUNNING";
    private static final Pattern TS_DIR = Pattern.compile("^\\d{8}T\\d{6}Z$");
    private static final Pattern SAFE_BASE = Pattern.compile("^(/[A-Za-z0-9._-]+)+\\z");
    private static final Set<Strategy> DATABASES = Set.of(Strategy.POSTGRES, Strategy.MARIADB, Strategy.REDIS,
            Strategy.SQLITE);
    private static final Logger LOG = Logger.getLogger(VerifyService.class);
    private static final ObjectMapper JSON = Mappers.json();

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final BackupStatusService status;
    private final ServiceBusy busy;
    private final DataSource ds;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    /** Svi ključevi (trenutni i umirovljeni) za env.age iz snimke. */
    private final Supplier<java.util.List<String>> history;
    private final ServiceDeployer deployer;
    private final Supplier<Instant> now;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    /** Pokušaji čiji ishod nije zapisan u bazu (greška SQLite): raspored ih ne ponavlja iste subote. */
    private final Map<String, Instant> unrecorded = new ConcurrentHashMap<>();
    private boolean sweepOnStart;

    @Inject
    public VerifyService(GitStore git, NodeExecutors executors, JobService jobs, BackupStatusService status,
            ServiceBusy busy, DataSource ds, AgeIdentity identity,
            @ConfigProperty(name = "spaas.verify.sweep-on-start", defaultValue = "true") boolean sweepOnStart) {
        this(git, executors, jobs, status, busy, ds, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity),
                identity::current, identity::all,
                new ServiceDeployer(VerifyService::sleep, Duration.ofSeconds(2), HEALTH_TIMEOUT), Instant::now);
        this.sweepOnStart = sweepOnStart;
    }

    /** {@code deployer} određuje rok provjere zdravlja (u produkciji {@link #HEALTH_TIMEOUT}). */
    public VerifyService(GitStore git, NodeExecutors executors, JobService jobs, BackupStatusService status,
            ServiceBusy busy, DataSource ds, AgeCrypto crypto, Supplier<String> identity, ServiceDeployer deployer,
            Supplier<Instant> now) {
        this(git, executors, jobs, status, busy, ds, crypto, identity, () -> java.util.List.of(identity.get()),
                deployer, now);
    }

    /** Kao gornji; {@code history}: svi ključevi za env.age iz snimke ({@code AgeIdentity#all}). */
    public VerifyService(GitStore git, NodeExecutors executors, JobService jobs, BackupStatusService status,
            ServiceBusy busy, DataSource ds, AgeCrypto crypto, Supplier<String> identity,
            Supplier<java.util.List<String>> history, ServiceDeployer deployer, Supplier<Instant> now) {
        this.history = history;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.status = status;
        this.busy = busy;
        this.ds = ds;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
        this.now = now;
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Prekinuto tijekom čekanja", e);
        }
    }

    // ---- zaostale kopije ----

    /**
     * Pri pokretanju kontrolera, u pozadini (ne blokira i ne ruši pokretanje kad nodeovi nisu dostupni): kopije za
     * provjeru koje je ostavio pad kontrolera ili noda ne smiju raditi s produkcijskim .env do sljedeće provjere.
     */
    void onStart(@Observes StartupEvent ev) {
        if (!sweepOnStart) {
            return;
        }
        Thread.ofVirtual().name("verify-sweep").start(() -> {
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    sweepLeftovers();
                    return;
                } catch (RuntimeException e) {
                    LOG.warnf("Čišćenje zaostalih kopija za provjeru vraćanja nije uspjelo (pokušaj %d): %s", attempt,
                            e.getMessage());
                }
                try {
                    Thread.sleep(Duration.ofMinutes(1));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    /**
     * Na svakom nodeu briše zaostale kopije za provjeru: compose projekte {@code <svc>-verify} gdje je {@code <svc>}
     * servis iz repoa, {@code <svc>-verify} nije servis iz repoa, a provjera servisa ne radi u ovom kontroleru
     * ({@code down -v --remove-orphans} i isti provjereni {@code rm -rf} kao čišćenje provjere). Nedostupan node se
     * preskače.
     *
     * @return obrisani projekti
     * @throws RuntimeException ako se stanje repoa ne može učitati
     */
    public List<String> sweepLeftovers() {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        Set<String> services = state.services().keySet();
        List<String> swept = new ArrayList<>();
        for (NodeConfig node : new TreeMap<>(state.nodes()).values()) {
            try (NodeExecutor ex = executors.forNode(node.name())) {
                ExecResult r = ex.exec(COMPOSE_LS, RestoreService.SHORT_TIMEOUT);
                if (!r.ok()) {
                    LOG.warnf("Popis compose projekata na nodeu %s nije uspio: %s", node.name(), tail(r));
                    continue;
                }
                String base = RestoreService.basePath(node, state.cluster());
                for (JsonNode p : JSON.readTree(r.stdout().isBlank() ? "[]" : r.stdout())) {
                    String project = p.path("Name").asText("");
                    if (!project.endsWith(PROJECT_SUFFIX) || services.contains(project)) {
                        continue;
                    }
                    String svc = project.substring(0, project.length() - PROJECT_SUFFIX.length());
                    // zauzimanje kao provjera: ručna provjera tog servisa za to vrijeme dobije VERIFY_RUNNING
                    if (!services.contains(svc) || !inFlight.add(svc)) {
                        continue;
                    }
                    try {
                        if (cleanup(ex, m -> LOG.warn(m), base, svc, project, null)) {
                            LOG.infof("Obrisana zaostala kopija za provjeru vraćanja %s na nodeu %s", project,
                                    node.name());
                            swept.add(project);
                        }
                    } finally {
                        inFlight.remove(svc);
                    }
                }
            } catch (RuntimeException e) {
                LOG.warnf("Čišćenje zaostalih kopija za provjeru na nodeu %s nije uspjelo: %s", node.name(),
                        e.getMessage());
            }
        }
        return swept;
    }

    // ---- raspored ----

    @Scheduled(cron = "0 0/5 * ? * SAT", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        try {
            runDue();
        } catch (RuntimeException e) {
            LOG.warn("Raspored provjere vraćanja nije uspio", e);
        }
    }

    /**
     * Provjerava (jedan po jedan, čekajući kraj posla) servise s uključenom provjerom kojima je pomak ove subote
     * prošao, a od njega još nema pokušaja. Servis s vraćanjem u tijeku preskače se bez zapisa, pa se pokušava
     * ponovno sljedeći put.
     *
     * @return servisi za koje je pokrenut posao provjere
     */
    public List<String> runDue() {
        Instant t = now.get();
        try {
            sweepLeftovers();
        } catch (RuntimeException e) {
            LOG.warnf("Čišćenje zaostalih kopija za provjeru vraćanja nije uspjelo: %s", e.getMessage());
        }
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        List<String> ran = new ArrayList<>();
        for (ServiceSpec spec : new TreeMap<>(state.services()).values()) {
            String svc = spec.name();
            if (!spec.isManaged()) {
                continue;
            }
            try {
                if (!enabled(spec, ComposeFile.parse(state.compose(svc)))) {
                    continue;
                }
                Instant due = dueAt(svc, t);
                if (t.isBefore(due) || attemptedSince(svc, due)) {
                    continue;
                }
                if (busy.reason(svc).isPresent() || inFlight.contains(svc) || restoreRunningOnNode(spec.node(), svc)) {
                    LOG.infof("Provjera vraćanja servisa %s preskočena: vraćanje ili provjera u tijeku", svc);
                    continue;
                }
                String id = start(svc, SCHEDULER_USER);
                ran.add(svc);
                jobs.get(id).ifPresent(j -> j.await(JOB_WAIT));
            } catch (RuntimeException e) {
                LOG.warnf("Provjera vraćanja servisa %s nije pokrenuta: %s", svc, e.getMessage());
            }
        }
        return ran;
    }

    /** Ove subote (UTC) u 03:30 plus pomak servisa; za drugi dan prethodna subota. */
    static Instant dueAt(String svc, Instant at) {
        return at.atZone(ZoneOffset.UTC).toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY))
                .atTime(START).plusMinutes(minuteOffset(svc)).toInstant(ZoneOffset.UTC);
    }

    /** Deterministički pomak u minutama, 0 do {@value #MAX_OFFSET_MINUTES} - 1. */
    static int minuteOffset(String svc) {
        CRC32 crc = new CRC32();
        crc.update(svc.getBytes(StandardCharsets.UTF_8));
        return (int) (crc.getValue() % MAX_OFFSET_MINUTES);
    }

    /** Uključena provjera: izričito {@code backup.verify}, inače ima li servis bazu. */
    static boolean enabled(ServiceSpec spec, ComposeFile compose) {
        Boolean setting = verifySetting(spec.backup());
        return setting != null ? setting : hasDatabase(compose);
    }

    /**
     * {@code backup.verify}: {@code weekly} (i {@code true}, {@code on}, {@code yes}) uključuje, {@code off} (i
     * {@code false}, {@code no}, {@code none}, {@code never}; YAML 1.1 može {@code off} pročitati kao
     * {@code false}) isključuje, bez vrijednosti null (zadano). Drugo je greška.
     */
    static Boolean verifySetting(ServiceSpec.Backup b) {
        String v = b == null ? null : b.verify();
        if (v == null || v.isBlank()) {
            return null;
        }
        return switch (v.strip().toLowerCase(Locale.ROOT)) {
            case "weekly", "true", "on", "yes" -> Boolean.TRUE;
            case "off", "false", "no", "none", "never" -> Boolean.FALSE;
            default -> throw new IllegalArgumentException("Nepoznata vrijednost backup.verify: " + v
                    + " (dopušteno weekly ili off)");
        };
    }

    static boolean hasDatabase(ComposeFile compose) {
        return compose.containers().stream().anyMatch(k -> DATABASES.contains(Strategy.of(compose, k)));
    }

    // ---- pokretanje ----

    /**
     * Pokreće provjeru kao posao i vraća njegov id.
     *
     * @throws ServiceBusyException ako je u tijeku vraćanje servisa
     * @throws ValidationException  VERIFY_RUNNING ako provjera servisa već radi
     */
    public String start(String svc, String user) {
        ServiceName.validate(svc);
        ServiceSpec spec = RepoLock.run(() -> ClusterState.load(git)).services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (!spec.isManaged()) {
            throw new IllegalArgumentException("Servis " + svc + " nije usklađen, provjera vraćanja nije moguća");
        }
        busy.reason(svc).ifPresent(r -> {
            throw new ServiceBusyException(svc, r);
        });
        if (!inFlight.add(svc)) {
            throw new ValidationException(List.of(new Violation("VERIFY_RUNNING", null,
                    "Za servis " + svc + " već radi provjera vraćanja")));
        }
        try {
            return jobs.start("Provjera vraćanja servisa " + svc, user, svc, job -> {
                try {
                    run(svc, job);
                } finally {
                    inFlight.remove(svc);
                }
            });
        } catch (RuntimeException e) {
            inFlight.remove(svc);
            throw e;
        }
    }

    /** Preskočena provjera; {@code recorded}: zapisuje se kao pokušaj (raspored ga ne ponavlja iste subote). */
    static final class SkippedException extends IllegalStateException {
        final boolean recorded;

        SkippedException(String message, boolean recorded) {
            super(message);
            this.recorded = recorded;
        }
    }

    /** Ishod se bilježi u {@code backup_verify}; vraćanje u tijeku se ne bilježi. */
    public void run(String svc, Job job) {
        Instant started = now.get().truncatedTo(ChronoUnit.SECONDS);
        String[] snapshotTs = new String[1];
        try {
            verify(svc, job, snapshotTs);
            record(svc, started, snapshotTs[0], OK, "snimka " + snapshotTs[0] + " vraćena, kopija zdrava");
        } catch (SkippedException e) {
            // preskakanje nije neuspjeh: posao završava bez greške, s porukom zašto
            job.log("Preskočeno: " + e.getMessage());
            if (e.recorded) {
                record(svc, started, null, SKIPPED, e.getMessage());
            }
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName()
                    : e.getMessage();
            record(svc, started, snapshotTs[0], FAILED, msg);
            LOG.warnf("Provjera vraćanja servisa %s nije uspjela: %s", svc, msg);
            throw e;
        }
    }

    private void verify(String svc, Job job, String[] snapshotTs) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(svc);
        if (spec == null || !spec.isManaged()) {
            throw new IllegalStateException("Servis " + svc + " više ne postoji u repou ili nije usklađen");
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + spec.node());
        }
        String project = svc + PROJECT_SUFFIX;
        if (state.services().containsKey(project)) {
            throw new IllegalStateException("U repou postoji servis " + project + ": projekt kopije za provjeru bi"
                    + " se sudario s njim, provjera vraćanja nije moguća");
        }
        String base = RestoreService.basePath(node, state.cluster());
        String dir = verifyDir(base, svc);
        String cmd = composeCmd(dir, project);
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            JobStep s = job.step("Provjera vraćanja u tijeku");
            if (restoreRunning(ex, svc)) {
                s.ok("vraćanje u tijeku");
                throw new SkippedException("Za servis " + svc + " je u tijeku vraćanje backupa, provjera vraćanja je"
                        + " preskočena", false);
            }
            s.ok("nema vraćanja u tijeku");
            String work = null;
            boolean cleaned;
            try {
                s = job.step("Čišćenje ostataka prethodne provjere");
                if (!cleanup(ex, job::log, base, svc, project, null)) {
                    RestoreService.fail(s, "Ostaci prethodne provjere nisu obrisani");
                }
                s.ok(dir);
                work = restoreIntoCopy(ex, job, state, base, svc, dir, project, cmd, snapshotTs);
            } finally {
                JobStep c = job.step("Brisanje kopije za provjeru");
                cleaned = cleanup(ex, job::log, base, svc, project, work);
                if (cleaned) {
                    c.ok("docker compose down -v, rm -rf " + dir);
                } else {
                    c.fail("Kopija " + project + " ili " + dir + " nije potpuno obrisana");
                }
            }
            if (!cleaned) {
                throw new IllegalStateException("Kopija za provjeru " + project + " nije potpuno obrisana (" + dir
                        + "); briše se pri sljedećoj provjeri");
            }
        }
        status.markVerified(svc, snapshotTs[0]);
        job.log("Provjera vraćanja uspjela: snimka " + snapshotTs[0] + " servisa " + svc);
    }

    /** Koraci od snimke do zdrave kopije; vraća radni direktorij snimke (za čišćenje). */
    private String restoreIntoCopy(NodeExecutor ex, Job job, ClusterState state, String base, String svc, String dir,
            String project, String cmd, String[] snapshotTs) {
        // 1. zadnja potpuna lokalna snimka (manifest.json se zapisuje zadnji), tvrda kopija u skriveni direktorij
        JobStep s = job.step("Zadnja lokalna snimka");
        String ts = latestLocal(ex, svc);
        if (ts == null && SCHEDULER_USER.equals(job.user())) {
            // zakazana provjera ne pokreće backup sama (zaustavljanje servisa u neočekivano vrijeme): preskače se,
            // a servis dobiva upozorenje dok provjera ili backup ne uspiju
            s.ok("nema lokalne snimke, zakazana provjera ne pokreće backup");
            throw new SkippedException(NO_LOCAL_SNAPSHOT + ": servis " + svc + " nema lokalnu snimku na nodeu, pa"
                    + " zakazana provjera vraćanja nije pokrenula backup; pokreni backup ili provjeru ručno", true);
        }
        if (ts == null) {
            // ručna provjera bez lokalne snimke (npr. novi servis): prvo snimka s povodom verify (vlastiti posao backupa, drži
            // node), pa provjera nje; ako snimka ne uspije, vidi se kao neuspjeli backup, a provjera se preskače
            String backupJob = status.run(svc, job.user(), "verify");
            s.ok("nema lokalne snimke: snimka za provjeru, posao " + backupJob);
            Job b = jobs.get(backupJob).orElse(null);
            if (b != null && !b.await(BackupStatusService.RUN_TIMEOUT)) {
                job.log("Snimka za provjeru nije završila na vrijeme (posao " + backupJob + ")");
            } else if (b != null && !Job.OK.equals(b.status())) {
                job.log("Snimka za provjeru nije uspjela (posao " + backupJob + ")");
            }
            s = job.step("Zadnja lokalna snimka");
            ts = latestLocal(ex, svc);
        }
        if (ts == null) {
            s.ok("nema lokalne snimke, provjera se preskače");
            throw new SkippedException("Servis " + svc + " nema potpunu lokalnu snimku na nodeu, provjera vraćanja"
                    + " je preskočena", true);
        }
        snapshotTs[0] = iso(ts);
        String work = BackupInstaller.BACKUPS + "/" + svc + "/" + WORK_PREFIX + ts;
        mustInNode(ex, job, s, RestoreSteps.prepareLocal(BackupInstaller.BACKUPS + "/" + svc + "/" + ts, work),
                RestoreService.TIMEOUT, "Snimka " + snapshotTs[0] + " nije pripremljena");
        s.ok(snapshotTs[0]);

        // 2. sha256 prema manifestu, prije ičega drugoga
        s = job.step("Provjera kontrolnih zbrojeva");
        ExecResult r = inNode(ex, RestoreSteps.verifyManifest(work), RestoreService.TIMEOUT);
        if (r.exitCode() == RestoreSteps.MANIFEST_MISMATCH_EXIT) {
            log(job, r);
            RestoreService.fail(s, RestoreSteps.MANIFEST_MISMATCH + ": snimka " + snapshotTs[0]
                    + " se ne slaže s manifestom");
        }
        must(job, s, r, "Provjera kontrolnih zbrojeva nije uspjela");
        s.ok(r.stdout().strip());

        // 3. sadržaj snimke i izolacija kopije
        s = job.step("Provjera sadržaja snimke i izolacije kopije");
        RestoreService.Snapshot snap = RestoreService.readSnapshot(ex, work, crypto, history);
        // restart "no": kopija koju ostavi pad kontrolera ne diže se sama nakon restarta noda ili dockera
        ComposeFile copy = snap.compose().isolatedCopy().withRestart("no");
        RestoreSteps steps = new RestoreSteps(work, dir, cmd, snap.compose(), snap.strategies(), snap.files(), true,
                true, snap.env() != null);
        List<String> problems = new ArrayList<>(VerifyIsolation.problems(copy));
        problems.addAll(steps.problems(copy));
        if (!problems.isEmpty()) {
            RestoreService.fail(s, "Provjera vraćanja odbijena: " + String.join("; ", problems));
        }
        EnvFile env = snap.env() != null ? snap.env() : state.env(svc, crypto, identity.get());
        s.ok(snap.files().size() + " datoteka, " + copy.containers().size() + " kontejnera");
        job.log("Upozorenje: kopija " + project + " radi s produkcijskim .env iz snimke: e-pošta, webhookovi,"
                + " plaćanja i druge vanjske integracije mogu djelovati stvarno dok kopija radi.");

        // 4. slobodan prostor za datoteke i baze kopije
        s = job.step("Slobodan prostor");
        long free = freeBytes(ex, base);
        long need = neededBytes(ex, work);
        if (free < need) {
            RestoreService.fail(s, "Premalo slobodnog prostora na " + base + " za kopiju: treba oko " + gib(need)
                    + " GiB (snimka × 1,2 + 1 GiB), slobodno " + gib(free) + " GiB");
        }
        s.ok(gib(free) + " GiB slobodno, treba oko " + gib(need) + " GiB");

        // 5. kopija bez gita: samo datoteke u <base>/.verify/<svc>; ništa se još ne pokreće
        s = job.step("Kopija " + project);
        ServiceSpec copySpec = new ServiceSpec(project, snap.spec().node(), snap.spec().labels(), null, null, null,
                null, null, null);
        DeployResult w = deployer.writeFiles(ex, dir, copy.toYaml(), RepoYaml.write(copySpec), env);
        if (!w.ok()) {
            RestoreService.fail(s, "Datoteke kopije nisu zapisane: " + w.error());
        }
        s.ok(dir + ", bez domene, objavljenih portova i mreže gatewaya");

        // 6. datoteke i baze kao u vraćanju (Task 7), prije prvog pokretanja aplikacije
        String filesShell = steps.filesShell();
        if (filesShell != null) {
            s = job.step("Vraćanje datoteka");
            mustInNode(ex, job, s, filesShell, RestoreService.TIMEOUT, "Vraćanje datoteka nije uspjelo");
            s.ok("");
        }
        String stoppedDb = steps.stoppedDbShell();
        List<String> live = steps.liveDbContainers();
        if (stoppedDb != null || !live.isEmpty()) {
            s = job.step("Vraćanje baza");
            if (stoppedDb != null) {
                mustInNode(ex, job, s, stoppedDb, RestoreService.TIMEOUT, "Vraćanje baza (zaustavljenih) nije uspjelo");
            }
            if (!live.isEmpty()) {
                String quoted = String.join(" ", live.stream().map(ComposeCmd::quote).toList());
                must(job, s, ex.exec(cmd + " up -d " + quoted, RestoreService.TIMEOUT), "Pokretanje baza nije uspjelo");
                DeployResult ready = deployer.waitReady(ex, cmd, live);
                if (!ready.ok()) {
                    RestoreService.fail(s, "Baze nisu spremne: " + ready.error());
                }
                mustInNode(ex, job, s, steps.liveDbShell(), RestoreService.TIMEOUT, "Vraćanje dumpova nije uspjelo");
            }
            s.ok("");
        }

        // 7. pokretanje i zdravlje: svi kontejneri running (i healthy ako imaju health check)
        s = job.step("Pokretanje i provjera zdravlja");
        must(job, s, ex.exec(cmd + " up -d", RestoreService.TIMEOUT), "docker compose up -d nije uspio");
        DeployResult ready = deployer.waitReady(ex, cmd, copy.containers());
        if (!ready.ok()) {
            RestoreService.fail(s, ready.error());
        }
        s.ok("svi kontejneri rade");
        return work;
    }

    // ---- na nodeu ----

    /** Slobodni bajtovi na baznoj putanji ({@code df} u spaas-node, gdje je bazna putanja montirana). */
    private static long freeBytes(NodeExecutor ex, String base) {
        ExecResult r = inNode(ex, "df -PB1 -- " + quote(base) + " | awk 'NR == 2 { print $4 }'",
                RestoreService.SHORT_TIMEOUT);
        try {
            if (r.ok()) {
                return Long.parseLong(r.stdout().strip());
            }
        } catch (NumberFormatException e) {
            // ispod
        }
        throw new IllegalStateException("Slobodan prostor na " + base + " nije pročitan: " + tail(r));
    }

    /** Veličina snimke iz manifesta × 1,2 + 1 GiB; bez veličine samo 1 GiB. */
    private static long neededBytes(NodeExecutor ex, String work) {
        long size = 0;
        try {
            JsonNode m = JSON.readTree(ex.read(work + "/manifest.json").orElse(new byte[0]));
            size = m == null ? 0 : Math.max(0, m.path("sizeBytes").asLong(0));
        } catch (tools.jackson.core.JacksonException e) {
            LOG.debugf("sizeBytes iz manifesta nije pročitan: %s", e.getMessage());
        }
        return size + size / 5 + DISK_MARGIN;
    }

    private static String gib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / (double) DISK_MARGIN);
    }

    /**
     * {@code <base>/.verify/<svc>}; baza mora biti apsolutna, normalizirana putanja (bez {@code .}, {@code ..},
     * {@code //} i posebnih znakova) koja nije {@code /}, a ime servisa ispravno. Jedino ovako dobivena putanja ide
     * u {@code rm -rf}.
     */
    static String verifyDir(String base, String svc) {
        if (base == null) {
            throw new IllegalArgumentException("Bazna putanja nije postavljena");
        }
        String b = base.replaceAll("/+$", "");
        if (b.isEmpty() || !SAFE_BASE.matcher(b).matches()) {
            throw new IllegalArgumentException("Bazna putanja nije sigurna za kopiju provjere: " + base);
        }
        for (String seg : b.substring(1).split("/", -1)) {
            if (seg.equals(".") || seg.equals("..")) {
                throw new IllegalArgumentException("Bazna putanja nije sigurna za kopiju provjere: " + base);
            }
        }
        if (!ServiceName.isValid(svc)) {
            throw new IllegalArgumentException("Neispravno ime servisa: " + svc);
        }
        String dir = b + "/" + VERIFY_DIR + "/" + svc;
        if (!Path.of(dir).normalize().toString().equals(dir) || !dir.startsWith(b + "/" + VERIFY_DIR + "/")) {
            throw new IllegalArgumentException("Direktorij kopije nije siguran: " + dir);
        }
        return dir;
    }

    static String composeCmd(String dir, String project) {
        return "docker compose -f " + quote(dir + "/compose.yml") + " --project-name " + quote(project);
    }

    /** Svježa oznaka vraćanja (mlađa od roka koji poštuje i skripta backupa). */
    private static boolean restoreRunning(NodeExecutor ex, String svc) {
        String marker = BackupInstaller.BACKUPS + "/" + svc + "/" + BackupScript.RESTORE_MARKER;
        ExecResult r = inNode(ex, "if [ -n \"$(find " + quote(marker) + " -maxdepth 0 -mmin -"
                + BackupScript.RESTORE_MARKER_MAX_AGE_MINUTES + " 2>/dev/null)\" ]; then echo " + RESTORE_RUNNING
                + "; fi", RestoreService.SHORT_TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Provjera oznake vraćanja nije uspjela: " + tail(r));
        }
        return r.stdout().strip().equals(RESTORE_RUNNING);
    }

    private boolean restoreRunningOnNode(String node, String svc) {
        try (NodeExecutor ex = executors.forNode(node)) {
            return restoreRunning(ex, svc);
        }
    }

    /** Ime direktorija zadnje snimke s {@code manifest.json} ili null. */
    private static String latestLocal(NodeExecutor ex, String svc) {
        String script = "for d in " + quote(BackupInstaller.BACKUPS + "/" + svc) + "/*/; do\n"
                + "  if [ -f \"${d}manifest.json\" ]; then\n"
                + "    d=\"${d%/}\"\n"
                + "    printf '%s\\n' \"${d##*/}\"\n"
                + "  fi\n"
                + "done\n";
        ExecResult r = inNode(ex, script, RestoreService.SHORT_TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Popis lokalnih snimki nije pročitan: " + tail(r));
        }
        String latest = null;
        for (String line : r.stdout().split("\n")) {
            String ts = line.strip();
            if (TS_DIR.matcher(ts).matches() && (latest == null || ts.compareTo(latest) > 0)) {
                try {
                    latest = RestoreService.normalizeTs(ts);
                } catch (IllegalArgumentException e) {
                    LOG.debugf("Preskačem neispravno ime snimke %s", ts);
                }
            }
        }
        return latest;
    }

    /**
     * {@code down -v} projekta kopije (s njezinim compose.yml ako postoji, inače samo po imenu projekta, npr. kad
     * je pad ostavio kontejnere bez direktorija) i {@code rm -rf} direktorija kopije i radnih direktorija snimke.
     * Ne baca; vraća je li sve uspjelo.
     */
    private static boolean cleanup(NodeExecutor ex, Consumer<String> log, String base, String svc, String project,
            String work) {
        String dir = verifyDir(base, svc);
        String byProject = "docker compose --project-name " + quote(project) + " down -v --remove-orphans";
        String down = "if [ -f " + quote(dir + "/compose.yml") + " ]; then " + composeCmd(dir, project)
                + " down -v --remove-orphans || " + byProject + "; else " + byProject + "; fi";
        boolean ok = run(ex, log, down, false, "docker compose down -v kopije " + project);
        // putanje su provjerene (verifyDir, ServiceName, ts); glob hvata ostatke ranijih provjera
        String rm = "rm -rf -- " + quote(dir) + "\n"
                + (work == null ? "" : "rm -rf -- " + quote(work) + "\n")
                + "rm -rf -- " + quote(BackupInstaller.BACKUPS + "/" + svc) + "/" + WORK_PREFIX + "*\n";
        return run(ex, log, rm, true, "Brisanje " + dir) && ok;
    }

    private static boolean run(NodeExecutor ex, Consumer<String> log, String command, boolean inNode, String what) {
        try {
            ExecResult r = inNode ? inNode(ex, command, RestoreService.SHORT_TIMEOUT)
                    : ex.exec(command, RestoreService.TIMEOUT);
            if (!r.ok()) {
                log.accept(what + " nije uspjelo: " + tail(r));
            }
            return r.ok();
        } catch (RuntimeException e) {
            log.accept(what + " nije uspjelo: " + e.getMessage());
            return false;
        }
    }

    // ---- tablica ----

    /**
     * Upozorenje servisa: zadnja provjera (ne računajući preskočene) nije uspjela, ili je zadnja zakazana provjera
     * preskočena jer nema lokalne snimke; samo dok je provjera uključena.
     */
    public List<String> attention(String svc) {
        return attention(ds, svc, s -> enabledInRepo(git, s));
    }

    /**
     * Isto kao {@link #attention(String)}, za {@link BackupStatusService} (ista baza). {@code enabled} se pita samo
     * kad postoji neuspjeh. Ne baca.
     */
    static List<String> attention(DataSource ds, String svc, Predicate<String> enabled) {
        try (Connection c = ds.getConnection();
                PreparedStatement last = c.prepareStatement("SELECT status, output FROM backup_verify WHERE service = ?"
                        + " ORDER BY ts DESC LIMIT 1");
                PreparedStatement ps = c.prepareStatement("SELECT status, output FROM backup_verify WHERE service = ?"
                        + " AND status <> '" + SKIPPED + "' ORDER BY ts DESC LIMIT 1")) {
            last.setString(1, svc);
            try (ResultSet rs = last.executeQuery()) {
                // zadnja zakazana provjera je preskočena jer nema lokalne snimke: ne smije proći nezapaženo
                if (rs.next() && SKIPPED.equals(rs.getString(1)) && rs.getString(2) != null
                        && rs.getString(2).startsWith(NO_LOCAL_SNAPSHOT) && enabled.test(svc)) {
                    return List.of(SKIPPED_ATTENTION + ": nema lokalne snimke (pokreni backup)");
                }
            }
            ps.setString(1, svc);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && FAILED.equals(rs.getString(1)) && enabled.test(svc)) {
                    String s = ResticMaintenance.summary(rs.getString(2));
                    return List.of("provjera vraćanja nije uspjela" + (s.isEmpty() ? "" : ": " + s));
                }
            }
        } catch (SQLException e) {
            LOG.warn("Čitanje provjera vraćanja nije uspjelo", e);
        }
        return List.of();
    }

    /** Je li provjera servisa uključena prema trenutnom repou; greška čitanja znači uključena (pažnja ostaje). */
    static boolean enabledInRepo(GitStore git, String svc) {
        try {
            ClusterState state = ClusterState.load(git);
            ServiceSpec spec = state.services().get(svc);
            return spec != null && enabled(spec, ComposeFile.parse(state.compose(svc)));
        } catch (RuntimeException e) {
            return true;
        }
    }

    private boolean attemptedSince(String svc, Instant since) {
        Instant mem = unrecorded.get(svc);
        if (mem != null && !mem.isBefore(since)) {
            return true;
        }
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT 1 FROM backup_verify WHERE service = ? AND ts >= ?"
                        + " LIMIT 1")) {
            ps.setString(1, svc);
            ps.setString(2, since.truncatedTo(ChronoUnit.SECONDS).toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            LOG.warn("Čitanje provjera vraćanja nije uspjelo", e);
            return false;
        }
    }

    private void record(String svc, Instant ts, String snapshotTs, String result, String output) {
        try (Connection c = ds.getConnection();
                PreparedStatement ins = c.prepareStatement("INSERT OR REPLACE INTO backup_verify(service, ts,"
                        + " snapshot_ts, status, output) VALUES (?,?,?,?,?)");
                PreparedStatement trim = c.prepareStatement("DELETE FROM backup_verify WHERE service = ? AND ts"
                        + " NOT IN (SELECT ts FROM backup_verify WHERE service = ? ORDER BY ts DESC LIMIT "
                        + KEEP_ROWS + ")")) {
            ins.setString(1, svc);
            ins.setString(2, ts.toString());
            ins.setString(3, snapshotTs);
            ins.setString(4, result);
            ins.setString(5, ResticMaintenance.truncate(output));
            ins.executeUpdate();
            trim.setString(1, svc);
            trim.setString(2, svc);
            trim.executeUpdate();
        } catch (SQLException e) {
            unrecorded.put(svc, ts);
            LOG.warn("Zapis provjere vraćanja nije uspio", e);
        }
    }
}
