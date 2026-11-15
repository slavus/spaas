package net.slavus.spaas.system;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.deploy.ImageEnsure;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoFormat;
import net.slavus.spaas.upgrade.ImageRef;
import net.slavus.spaas.upgrade.RefreshTooSoonException;
import net.slavus.spaas.upgrade.RegistryClient;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import net.slavus.spaas.upgrade.RegistryCredentials;
import net.slavus.spaas.upgrade.TagCache;
import net.slavus.spaas.upgrade.TagScheme;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Nadogradnja samog spaasa (spec §17b), po uzoru na nadogradnju servisa: noviji tagovi
 * {@code <prefiks>/spaas-controller} iz predmemorije ({@link TagCache}, dohvat u pozadini), plan s blokadama i posao.
 *
 * <p>Posao drži {@link NodeOps} edgea (redoslijed NodeOps → RepoLock; pod RepoLockom se samo čita git, bez mreže):
 * <ol>
 *   <li>{@code docker pull} novog imagea na edgeu i labela {@value #FORMAT_LABEL}; manja od formata repoa (ili od
 *       {@link RepoFormat#CURRENT}) je {@value #REPO_FORMAT_OLDER} (novi kontroler bi repo samo čitao);</li>
 *   <li>portovi GUI-ja i agenta iz {@code <composeDir>/.env} ({@code SPAAS_GUI_PORT}, {@code SPAAS_AGENT_PORT}) moraju
 *       biti slobodni ili ih već objavljuje trenutni kontroler ({@value #PORT_IN_USE});</li>
 *   <li>ponovna provjera da ništa drugo ne radi, pa backup: {@code VACUUM INTO <state>/upgrade/<id>/spaas.db} i kopija
 *       ključeva u {@code keys/} (0700);</li>
 *   <li>zapis {@code <state>/self-upgrade.json} ({@link SelfUpgradeMarker}, {@code pending}) i audit;</li>
 *   <li>pomoćni kontejner {@code spaas-self-upgrade} (image {@link SpaasImages#node()}) na edgeu, izvan kontrolera:
 *       zamjena imagea, čekanje spremnosti i povratak (vidi {@code images/node/spaas-self-upgrade}).</li>
 * </ol>
 * Do zapisa se ništa ne mijenja; neuspjelo pokretanje pomoćnog kontejnera zapis označava {@code failed}.
 * {@code metrics.db} se ne backupira ni ne vraća (migracije metrika samo dodaju, {@code ignore-migration-patterns}).
 */
@ApplicationScoped
public class SelfUpgradeService {

    public static final String NOT_NEWER = "NOT_NEWER";
    public static final String JOBS_RUNNING = "JOBS_RUNNING";
    public static final String SERVICE_BUSY = "SERVICE_BUSY";
    public static final String NETWORK_MIGRATION_ACTIVE = "NETWORK_MIGRATION_ACTIVE";
    public static final String DISK_LOW = "DISK_LOW";
    public static final String SELF_IMAGE_UNKNOWN = "SELF_IMAGE_UNKNOWN";
    public static final String SELF_UPGRADE_RUNNING = "SELF_UPGRADE_RUNNING";
    public static final String REPO_FORMAT_OLDER = "REPO_FORMAT_OLDER";
    public static final String PORT_IN_USE = "PORT_IN_USE";

    static final String FORMAT_LABEL = "net.slavus.spaas.repo-format";
    static final String HELPER = "spaas-self-upgrade";
    static final String WHAT = "nadogradnja spaasa";
    static final long DISK_RESERVE = 200L * 1024 * 1024;
    static final Duration PULL_TIMEOUT = Duration.ofSeconds(315);
    static final Duration SHORT = Duration.ofSeconds(60);
    static final Duration MIN_REFRESH = Duration.ofMinutes(5);
    /** Zapis {@code pending} mlađi od ovoga znači da pomoćni kontejner još radi (2 × 300 s čekanja + rezerva). */
    static final Duration PENDING_ACTIVE = Duration.ofMinutes(15);
    /** Najdulje zamrzavanje prije pokretanja pomoćnog kontejnera (backup baze i zapis traju sekunde). */
    static final Duration PRE_HELPER_FREEZE = Duration.ofMinutes(10);
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern DIR = Pattern.compile("/[A-Za-z0-9._/-]+");
    private static final Pattern IMAGE_ID = Pattern.compile("sha256:[0-9a-f]{64}");
    /** Male datoteke stanja koje se backupiraju i vraćaju uz bazu (pomoćni kontejner ih vraća iz {@code state/}). */
    static final List<String> STATE_FILES = List.of("setup.done", "repo-url", "init-pushed", "remote-push-failed");
    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);
    private static final Logger LOG = Logger.getLogger(SelfUpgradeService.class);

    /** Tagovi novijih izdanja (bez pre-releasea), samo iz predmemorije. */
    public record Options(String current, String image, List<String> tags, Instant checkedAt, String error,
            boolean refreshing) {}

    /** {@code GET /api/system/upgrade}: {@code head} je za {@code expectedHead} pri pokretanju. */
    public record Overview(String current, Options options, SelfUpgradeMarker.Marker marker, String head) {}

    public record Blocker(String code, String message) {}

    public record Plan(String from, String to, String fromImage, String toImage, String head, List<String> steps,
            List<Blocker> blockers) {}

    /** Stanje repoa pročitano pod RepoLockom. */
    private record RepoView(String head, String edge, boolean migrationActive, OptionalInt format) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final NodeOps nodeOps;
    private final ServiceBusy busy;
    private final TagCache cache;
    private final RegistryClient registry;
    private final RegistryCredentials credentials;
    private final DataSource ds;
    private final SpaasVersion version;
    private final SelfUpgradeMarker markers;
    private final Audit audit;
    private final net.slavus.spaas.change.ControllerRestart restart;
    private final Path stateDir;
    private final Path keysDir;
    private final String composeDir;
    /** Slobodno mjesto na disku stanja (zamjenjivo u testu). */
    ToLongFunction<Path> usableSpace = SelfUpgradeService::usable;
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Instant lastRefresh;

    @Inject
    public SelfUpgradeService(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps,
            ServiceBusy busy, TagCache cache, RegistryClient registry, RegistryCredentials credentials, DataSource ds,
            SpaasVersion version, SelfUpgradeMarker markers, Audit audit,
            net.slavus.spaas.change.ControllerRestart restart,
            @ConfigProperty(name = "spaas.state-dir") String stateDir,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.self.compose-dir", defaultValue = "/opt/spaas") String composeDir) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.cache = cache;
        this.registry = registry;
        this.credentials = credentials;
        this.ds = ds;
        this.version = version;
        this.markers = markers;
        this.audit = audit;
        this.restart = restart;
        this.stateDir = Path.of(stateDir);
        this.keysDir = Path.of(keysDir);
        if (!DIR.matcher(composeDir).matches() || composeDir.contains("..")) {
            throw new IllegalStateException("spaas.self.compose-dir mora biti apsolutna putanja: " + composeDir);
        }
        this.composeDir = composeDir.endsWith("/") && composeDir.length() > 1
                ? composeDir.substring(0, composeDir.length() - 1) : composeDir;
    }

    // ------------------------------------------------------------------ čitanje

    public Overview overview() {
        String head = RepoLock.run(git::head);
        return new Overview(version.current(), options(), markers.readOrNull(), head);
    }

    /** Trenutna verzija i noviji tagovi izdanja (bez pre-releasea), samo iz predmemorije. */
    public Options options() {
        ImageRef ref = controllerRef();
        TagCache.Entry e = cache.get(ref.cacheKey()).orElse(null);
        List<String> tags = e == null ? List.of() : newer(e.tags());
        return new Options(version.current(), version.image(), tags, e == null ? null : e.fetchedAt(),
                e == null ? null : e.error(), refreshing.get());
    }

    private List<String> newer(List<String> tags) {
        return TagScheme.newer(version.current(), tags).stream().map(TagScheme.Candidate::tag)
                .filter(SelfUpgradeService::release).toList();
    }

    /** Izdanje: verzija bez sufiksa (npr. {@code 0.9.1}, ne {@code 0.9.2-rc1}). */
    private static boolean release(String tag) {
        return tag != null && TAG.matcher(tag).matches()
                && TagScheme.parse(tag).map(v -> v.suffix().isEmpty()).orElse(false);
    }

    private ImageRef controllerRef() {
        return ImageRef.parse(SpaasImages.controllerRepo() + ":" + version.current());
    }

    /** Plan bez promjene: koraci i blokade. */
    public Plan plan(String tag) {
        RepoView repo = repo();
        return plan(tag, repo);
    }

    private Plan plan(String tag, RepoView repo) {
        List<Blocker> blockers = new ArrayList<>();
        boolean valid = release(tag) && !newer(List.of(tag)).isEmpty();
        String toImage = valid ? SpaasImages.controllerRepo() + ":" + tag : null;
        if (!valid) {
            blockers.add(new Blocker(NOT_NEWER, "Tag " + tag + " nije izdanje novije od trenutne verzije "
                    + version.current()));
        }
        if (version.image() == null) {
            blockers.add(new Blocker(SELF_IMAGE_UNKNOWN, "SPAAS_CONTROLLER_IMAGE nije postavljen (kontroler nije "
                    + "instaliran kroz install.sh u " + composeDir + "), pa se ne može nadograditi sam"));
        }
        if (active.get() || pendingActive()) {
            blockers.add(new Blocker(SELF_UPGRADE_RUNNING, "Nadogradnja spaasa je već u tijeku"));
        }
        String jobsBusy = otherWork(null);
        if (jobsBusy != null) blockers.add(new Blocker(JOBS_RUNNING, "U tijeku je " + jobsBusy
                + "; nadogradnja ponovno pokreće kontroler, pa pričekaj da završi"));
        var services = busy.claimed();
        if (!services.isEmpty()) {
            blockers.add(new Blocker(SERVICE_BUSY, "Servisi su zauzeti: " + String.join(", ",
                    new java.util.TreeSet<>(services))));
        }
        if (repo.migrationActive()) {
            blockers.add(new Blocker(NETWORK_MIGRATION_ACTIVE, "Prebacivanje mreže nije dovršeno; nastavi ga ili "
                    + "vrati prije nadogradnje spaasa"));
        }
        long db = databaseSize();
        long free = usableSpace.applyAsLong(stateDir);
        if (free < 2 * db + DISK_RESERVE) {
            blockers.add(new Blocker(DISK_LOW, "Na disku stanja je slobodno " + mb(free) + " MB, a backup traži "
                    + mb(2 * db + DISK_RESERVE) + " MB (2 × baza + 200 MB)"));
        }
        List<String> steps = List.of(
                "docker pull " + (toImage == null ? "?" : toImage) + " na gatewayu " + repo.edge()
                        + " i provjera formata repoa",
                "provjera portova GUI-ja i agenta (SPAAS_GUI_PORT, SPAAS_AGENT_PORT iz " + composeDir + "/.env)",
                "backup baze (VACUUM INTO) i ključeva u " + stateDir.resolve(SelfUpgradeMarker.UPGRADE_DIR),
                "pomoćni kontejner " + HELPER + " zamijeni image u " + composeDir + " i čeka spremnost (3 × UP u 300 s)",
                "kod neuspjeha se vraćaju stari image, compose.yml, .env i spaas.db",
                "GUI je nedostupan oko minutu");
        return new Plan(version.current(), tag, version.image(), toImage, repo.head(), steps,
                List.copyOf(blockers));
    }

    private boolean pendingActive() {
        return pendingActive(null);
    }

    /** Zapis {@code pending} (za {@code id}, ili bilo koji kad je null) mlađi od {@link #PENDING_ACTIVE}. */
    private boolean pendingActive(String id) {
        SelfUpgradeMarker.Marker m = markers.readOrNull();
        if (m == null || !SelfUpgradeMarker.PENDING.equals(m.status())) return false;
        if (id != null && !id.equals(m.id())) return false;
        try {
            return Instant.parse(m.startedAt()).plus(PENDING_ACTIVE).isAfter(Instant.now());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Opis posla ili operacije na nodeu koja radi (osim posla {@code self}, i edgea koji on drži), ili null. */
    private String otherWork(Job self) {
        for (Job j : jobs.runningJobs()) {
            if (self == null || !j.id().equals(self.id())) return "posao „" + j.title() + "“";
        }
        for (var e : nodeOps.all().entrySet()) {
            if (self != null && WHAT.equals(e.getValue()) && nodeOps.owns(e.getKey())) continue;
            return "operacija na nodeu " + e.getKey() + " (" + e.getValue() + ")";
        }
        return null;
    }

    /** Mreža gatewaya klastera ({@code spaas-network}, ili {@code edge} na klasteru postavljenom prije plana 13). */
    private String gatewayNetwork() {
        return RepoLock.run(() -> ClusterState.load(git).cluster().gatewayNetworkName());
    }

    private RepoView repo() {
        return RepoLock.run(() -> {
            String head = git.head();
            ClusterState s = ClusterState.load(git);
            ClusterConfig c = s.cluster();
            OptionalInt f;
            try {
                f = RepoFormat.at(git);
            } catch (IllegalArgumentException e) {
                f = OptionalInt.empty();
            }
            return new RepoView(head, c.edgeNode(), c.networkMigration() != null, f);
        });
    }

    // ------------------------------------------------------------------ pokretanje

    /**
     * Pokreće posao nadogradnje; vraća id posla. 409 kad se repo pomaknuo od {@code expectedHead}, kod blokade
     * ({@link SelfUpgradeBlockedException}) ili kad je edge zauzet.
     */
    public String start(String tag, String expectedHead, String user) {
        RepoView repo = repo();
        if (expectedHead != null && !Objects.equals(expectedHead, repo.head())) {
            throw new ConflictException(repo.head());
        }
        Plan plan = plan(tag, repo);
        if (!plan.blockers().isEmpty()) {
            Blocker b = plan.blockers().getFirst();
            throw new SelfUpgradeBlockedException(b.code(), b.message());
        }
        String edge = repo.edge();
        // kontroler sam označi done čim je spreman, a pomoćni kontejner prethodne nadogradnje još čeka 3 × UP (ili
        // vraća): dok postoji, nova nadogradnja čeka (SSH izvan RepoLocka)
        if (helperExists(edge)) {
            throw new SelfUpgradeBlockedException(SELF_UPGRADE_RUNNING, "Pomoćni kontejner " + HELPER + " prethodne "
                    + "nadogradnje još radi na gatewayu; pokušaj ponovno za minutu");
        }
        if (!active.compareAndSet(false, true)) {
            throw new SelfUpgradeBlockedException(SELF_UPGRADE_RUNNING, "Nadogradnja spaasa je već u tijeku");
        }
        try {
            nodeOps.claimWaiting(edge, WHAT);
        } catch (RuntimeException e) {
            active.set(false);
            throw e;
        }
        try {
            return jobs.start("Nadogradnja spaasa na " + tag, user, job -> {
                try {
                    nodeOps.asOwner(edge, () -> run(job, plan, edge, user));
                } finally {
                    nodeOps.release(edge);
                    active.set(false);
                }
            });
        } catch (RuntimeException e) {
            nodeOps.release(edge);
            active.set(false);
            throw e;
        }
    }

    /**
     * Postoji li na edgeu kontejner {@value #HELPER} (radi ili čeka brisanje, {@code --rm}). Greška SSH-a nije blokada:
     * {@code docker run} istog imena bi ionako pao (ime je zauzeto), a posao to javlja.
     */
    private boolean helperExists(String edge) {
        try (NodeExecutor ex = executors.forNode(edge)) {
            ExecResult r = ex.exec("docker ps -aq --filter name=^" + HELPER + "$", SHORT);
            return r.ok() && !r.stdout().isBlank();
        } catch (RuntimeException e) {
            LOG.debugf("provjera pomoćnog kontejnera nije uspjela: %s", e.getMessage());
            return false;
        }
    }

    /** Korak nije uspio; posao završava s kodom {@code code} (može biti null). */
    static final class StepFailed extends IllegalStateException {
        StepFailed(String msg) {
            super(msg);
        }
    }

    private static StepFailed fail(Job job, JobStep step, String code, String msg) {
        if (code != null) job.code(code);
        step.fail(msg);
        return new StepFailed(msg);
    }

    private void run(Job job, Plan plan, String edge, String user) {
        String to = plan.toImage();
        try (NodeExecutor ex = executors.forNode(edge)) {
            // 1. image, njegov ID i format repoa
            JobStep pull = job.step("Image " + to + " na gatewayu " + edge);
            ExecResult r = ex.exec("timeout 300 docker pull -q " + quote(to), PULL_TIMEOUT);
            if (!r.ok()) throw fail(job, pull, null, "docker pull nije uspio: " + output(r));
            r = ex.exec("docker image inspect --format '{{.Id}} {{index .Config.Labels \"" + FORMAT_LABEL + "\"}}' "
                    + quote(to), SHORT);
            String[] idLabel = r.stdout().strip().split(" ", 2);
            String imageId = idLabel[0];
            String label = idLabel.length > 1 ? idLabel[1].strip() : "";
            if (!r.ok() || !IMAGE_ID.matcher(imageId).matches()) {
                throw fail(job, pull, null, "ID imagea " + to + " nije pročitan: " + output(r));
            }
            if (!label.matches("\\d{1,4}")) {
                throw fail(job, pull, null, "Image " + to + " nije kontroler spaasa (nema labele " + FORMAT_LABEL
                        + ": " + label + ")");
            }
            int supported = Integer.parseInt(label);
            int repoFormat = Math.max(RepoFormat.CURRENT, RepoLock.run(() -> {
                try {
                    return RepoFormat.at(git).orElse(RepoFormat.CURRENT);
                } catch (IllegalArgumentException e) {
                    return RepoFormat.CURRENT;
                }
            }));
            if (supported < repoFormat) {
                throw fail(job, pull, REPO_FORMAT_OLDER, "Image " + to + " podržava format repoa " + supported
                        + ", a repo je u formatu " + repoFormat + "; nova verzija bi repo samo čitala");
            }
            pull.ok("povučen (" + imageId.substring(0, 19) + "…); format repoa " + supported);

            // 2. image pomoćnog kontejnera: pull ili build (minute) prije backupa i zamrzavanja
            JobStep nodeImage = job.step("Image " + SpaasImages.node() + " na gatewayu");
            try {
                ImageEnsure.Result ensured = ImageEnsure.ensure(ex, SpaasImages.node(), SpaasImages.NODE_CONTEXT_SHA256,
                        BackupInstaller::nodeImageContext, LOG::debug);
                nodeImage.ok(ensured.detail());
            } catch (RuntimeException e) {
                throw fail(job, nodeImage, null, "spaas-node image nije dostupan: " + e.getMessage());
            }

            // 3. portovi
            JobStep ports = job.step("Portovi GUI-ja i agenta na gatewayu");
            r = ex.exec(portCheck(), SHORT);
            if (!r.ok() || r.stdout().contains("noss")) {
                throw fail(job, ports, null, "Provjera portova nije uspjela: "
                        + (r.ok() ? "na gatewayu nema naredbe ss (iproute2)" : output(r)));
            }
            List<String> taken = r.stdout().lines().filter(l -> l.startsWith("busy ")).map(l -> l.substring(5))
                    .toList();
            if (!taken.isEmpty()) {
                throw fail(job, ports, PORT_IN_USE, "Port " + String.join(", ", taken) + " na gatewayu je zauzet, a "
                        + "nova verzija ga objavljuje; oslobodi ga ili promijeni SPAAS_GUI_PORT / SPAAS_AGENT_PORT u "
                        + composeDir + "/.env");
            }
            ports.ok("slobodni ili ih već objavljuje kontroler");

            // 4. zamrzavanje do restarta, ponovna provjera i backup
            JobStep backup = job.step("Backup baze, ključeva i stanja");
            String id = newId();
            AtomicBoolean helperStarted = new AtomicBoolean();
            // do pokretanja pomoćnog kontejnera najviše PRE_HELPER_FREEZE, nakon njega dok je zapis pending (15 min)
            Instant frozenAt = Instant.now();
            restart.pending(WHAT + " na " + plan.to(), () -> helperStarted.get() ? pendingActive(id)
                    : Instant.now().isBefore(frozenAt.plus(PRE_HELPER_FREEZE)));
            try {
                String other = otherWork(job);
                if (other != null) {
                    restart.clear();
                    throw fail(job, backup, JOBS_RUNNING, "U međuvremenu je pokrenut " + other
                            + "; nadogradnja je prekinuta prije ikakve promjene");
                }
                Path dir = stateDir.resolve(SelfUpgradeMarker.UPGRADE_DIR).resolve(id);
                try {
                    backup(dir);
                } catch (RuntimeException e) {
                    restart.clear();
                    throw fail(job, backup, null, "Backup nije uspio: " + e.getMessage());
                }
                backup.ok(SelfUpgradeMarker.UPGRADE_DIR + "/" + id);

                // 5. zapis
                JobStep record = job.step("Zapis nadogradnje");
                SelfUpgradeMarker.Marker m = new SelfUpgradeMarker.Marker(id, plan.from(), plan.to(), plan.fromImage(),
                        to, plan.head(), SelfUpgradeMarker.UPGRADE_DIR + "/" + id, SelfUpgradeMarker.PENDING,
                        Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), user, null, null, null, null, null);
                try {
                    markers.write(m);
                    audit.record(user, WHAT, plan.from() + " → " + plan.to(), "image " + to + " (" + imageId
                            + "), backup " + m.backupDir(), null);
                } catch (RuntimeException e) {
                    restart.clear();
                    throw fail(job, record, null, "Zapis nije uspio: " + e.getMessage());
                }
                record.ok(SelfUpgradeMarker.FILE);

                // 6. pomoćni kontejner, uz zadnju provjeru da ništa drugo ne radi
                JobStep helper = job.step("Pomoćni kontejner " + HELPER + " na gatewayu");
                String why = null;
                other = otherWork(job);
                if (other != null) {
                    job.code(JOBS_RUNNING);
                    why = "u međuvremenu je pokrenut " + other;
                } else {
                    try {
                        r = ex.exec(helperCommand(id, to, imageId, gatewayNetwork()), SHORT);
                        if (!r.ok()) why = "pomoćni kontejner nije pokrenut: " + output(r);
                    } catch (RuntimeException e) {
                        why = "pomoćni kontejner nije pokrenut: " + e.getMessage();
                    }
                }
                if (why != null) {
                    markers.write(m.withStatus(SelfUpgradeMarker.FAILED, why, Instant.now()
                            .truncatedTo(ChronoUnit.SECONDS).toString()));
                    restart.clear();
                    throw fail(job, helper, null, why);
                }
                helperStarted.set(true);
                helper.ok(r.stdout().strip());
                job.step("Kontroler se ponovno pokreće").ok("GUI je nedostupan oko minutu; ako nova verzija ne postane "
                        + "spremna u 300 s, vraća se " + plan.from());
            } finally {
                // neočekivana greška (npr. zapis failed na punom disku) ne smije ostaviti kontroler zamrznut
                if (!helperStarted.get()) restart.clear();
            }
        }
    }

    /** {@code docker run} pomoćnog kontejnera (dira samo {@code controller} projekta {@code spaas}). */
    String helperCommand(String id, String toImage, String imageId, String network) {
        String d = quote(composeDir);
        return "docker run -d --rm --name " + HELPER + " --network " + quote(network)
                + " -v /var/run/docker.sock:/var/run/docker.sock -v " + d + ":" + d
                + " " + quote(SpaasImages.node()) + " " + HELPER + " " + d + " " + quote(id) + " " + quote(toImage)
                + " " + quote(imageId);
    }

    /**
     * Ispisuje {@code busy <port>} za svaki port GUI-ja i agenta (iz {@code .env}, zadano 8080 i 7080) koji sluša na
     * hostu edgea, a ne objavljuje ga trenutni kontroler; {@code noss} kad nema {@code ss}. Iz {@code .env} se čitaju
     * samo ta dva ključa (u njemu su i tajne).
     */
    String portCheck() {
        return portCheck(composeDir);
    }

    static String portCheck(String composeDir) {
        String env = quote(composeDir + "/.env");
        return "envget() { sed -n \"s/^$1=//p\" " + env + " 2>/dev/null | tail -n 1 | tr -d \"\\\"'\"; }; "
                + "gp=$(envget SPAAS_GUI_PORT); gp=${gp:-8080}; ap=$(envget SPAAS_AGENT_PORT); ap=${ap:-7080}; "
                + "command -v ss >/dev/null 2>&1 || { echo noss; exit 0; }; "
                + "cid=$(docker ps -q --filter label=com.docker.compose.project=spaas"
                + " --filter label=com.docker.compose.service=controller | head -n 1); "
                + "ours=''; if [ -n \"$cid\" ]; then ours=$(docker port \"$cid\" 2>/dev/null); fi; "
                + "for p in \"$gp\" \"$ap\"; do case \"$p\" in ''|*[!0-9]*) echo \"busy $p\"; continue;; esac; "
                + "if [ -n \"$(ss -Hltn \"sport = :$p\")\" ] && ! printf '%s\\n' \"$ours\" | grep -Eq \":$p\\$\";"
                + " then echo \"busy $p\"; fi; done";
    }

    private void backup(Path dir) {
        try {
            Files.createDirectories(dir.getParent());
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, dir.resolve("spaas.db").toAbsolutePath().toString());
                ps.execute();
            }
            Path small = dir.resolve("state");
            Files.createDirectory(small, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            for (String f : STATE_FILES) {
                Path src = stateDir.resolve(f);
                if (Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
                    Files.copy(src, small.resolve(f), StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
            Path keys = dir.resolve("keys");
            Files.createDirectory(keys, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            if (Files.isDirectory(keysDir)) {
                try (Stream<Path> s = Files.walk(keysDir)) {
                    for (Path p : s.toList()) {
                        if (p.equals(keysDir) || Files.isSymbolicLink(p)) continue;
                        Path t = keys.resolve(keysDir.relativize(p).toString());
                        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                            Files.createDirectories(t);
                            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx------"));
                        } else {
                            Files.copy(p, t, StandardCopyOption.COPY_ATTRIBUTES);
                            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rw-------"));
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e.getMessage(), e);
        } catch (SQLException e) {
            throw new IllegalStateException("VACUUM INTO: " + e.getMessage(), e);
        }
    }

    private long databaseSize() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            long count;
            long size;
            try (ResultSet rs = st.executeQuery("PRAGMA page_count")) {
                count = rs.next() ? rs.getLong(1) : 0;
            }
            try (ResultSet rs = st.executeQuery("PRAGMA page_size")) {
                size = rs.next() ? rs.getLong(1) : 0;
            }
            return count * size;
        } catch (SQLException e) {
            throw new IllegalStateException("Veličina baze nije pročitana: " + e.getMessage(), e);
        }
    }

    private static long usable(Path p) {
        try {
            Files.createDirectories(p);
            return Files.getFileStore(p).getUsableSpace();
        } catch (IOException e) {
            return 0;
        }
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }

    static String newId() {
        byte[] b = new byte[3];
        new SecureRandom().nextBytes(b);
        return ID_TIME.format(Instant.now()) + "-" + HexFormat.of().formatHex(b);
    }

    private static String output(ExecResult r) {
        String s = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        if (s.isEmpty()) s = "izlaz " + r.exitCode();
        return s.length() > 400 ? s.substring(0, 400) + "…" : s;
    }

    // ------------------------------------------------------------------ tagovi iz registryja

    /** Ručno osvježavanje tagova: dohvat u pozadini; prečesto 429 {@code REFRESH_TOO_SOON}. */
    public void refresh() {
        Instant last = lastRefresh;
        Instant now = Instant.now();
        if (last != null && last.plus(MIN_REFRESH).isAfter(now)) {
            throw new RefreshTooSoonException("Tagovi spaasa su nedavno provjereni", Duration.between(now,
                    last.plus(MIN_REFRESH)));
        }
        if (!refreshing.compareAndSet(false, true)) {
            throw new RefreshTooSoonException("Osvježavanje tagova spaasa je već u tijeku", Duration.ofSeconds(5));
        }
        lastRefresh = now;
        Thread.ofVirtual().name("spaas-self-tags").start(() -> {
            try {
                fetch();
            } finally {
                refreshing.set(false);
            }
        });
    }

    @Scheduled(every = "6h", delayed = "10m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledRefresh() {
        if (version.image() == null) return;
        try {
            fetch();
        } catch (RuntimeException e) {
            LOG.warnf("Provjera novih verzija spaasa nije uspjela: %s", e.getMessage());
        }
    }

    /** Dohvat tagova (mreža izvan RepoLocka; vjerodajnice i insecure iz {@code cluster.yml} pod njim). */
    void fetch() {
        ImageRef ref = controllerRef();
        record Access(Optional<RegistryCredentials.Creds> creds, boolean insecure) {}
        Access a;
        try {
            a = RepoLock.run(() -> {
                ClusterConfig.Registry reg = ClusterState.load(git).cluster()
                        .registry(RegistryCredentials.normalizeHost(ref.registry()));
                return new Access(credentials.get(ref.registry()), reg != null && reg.insecure());
            });
        } catch (RuntimeException e) {
            a = new Access(Optional.empty(), false);
        }
        TagList r;
        try {
            r = registry.listTags(ref, a.creds(), a.insecure());
        } catch (RuntimeException e) {
            r = new TagList.Failed("dohvat tagova nije uspio: " + e.getClass().getSimpleName());
        }
        cache.store(ref.cacheKey(), r, Instant.now());
    }
}
