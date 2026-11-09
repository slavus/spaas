package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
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
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Vraćanje snimke (spec 11): opseg {@code all|db|files}, cilj {@code inplace} (preko postojećeg, uz sigurnosnu
 * snimku i potvrdu imenom) ili {@code copy} (novi servis {@code <svc>-restore} bez domene; original se ne dira).
 *
 * <p>Posao radi redom: snimka u radni direktorij {@code /backups/<svc>/.restore-<ts>} (tvrda kopija lokalne ili
 * {@code restic restore}), provjera sha256 prema manifestu i provjera sadržaja (prije ikakve promjene), sigurnosna
 * snimka (inplace) ili kreiranje kopije, {@code compose stop}, datoteke, baze, konfiguracija (inplace, opseg
 * {@code all}: commit kroz {@link ChangeService}), {@code up -d} i zdravlje. Radni direktorij se uvijek briše, a
 * sigurnosna snimka nikad. Ako vraćanje pukne nakon zaustavljanja servisa, servis se ponovno pokreće.
 */
@ApplicationScoped
public class RestoreService {

    static final Duration TIMEOUT = Duration.ofHours(6);
    static final Duration SHORT_TIMEOUT = Duration.ofMinutes(2);
    static final String COPY_SUFFIX = "-restore";
    static final String WORK_PREFIX = ".restore-";
    static final int MAX_OUTPUT = 4000;

    private static final Logger LOG = Logger.getLogger(RestoreService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TS_DIR = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})T(\\d{2})(\\d{2})(\\d{2})Z$");
    private static final Pattern TS_ISO = Pattern.compile(
            "^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})Z$");

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final ChangeService changes;
    private final BackupStatusService status;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ServiceBusy busy;

    @Inject
    public RestoreService(GitStore git, NodeExecutors executors, JobService jobs, ChangeService changes,
            BackupStatusService status, ServiceBusy busy, @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, changes, status, busy, new JaggedAgeCrypto(),
                () -> AgeKeys.load(Path.of(keysDir, "age.key")), new ServiceDeployer());
    }

    /** {@code busy} mora biti isti kao u {@code changes} i u watcheru (zauzeće cilja tijekom vraćanja). */
    public RestoreService(GitStore git, NodeExecutors executors, JobService jobs, ChangeService changes,
            BackupStatusService status, ServiceBusy busy, AgeCrypto crypto, Supplier<String> identity,
            ServiceDeployer deployer) {
        this.busy = busy;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.changes = changes;
        this.status = status;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
    }

    // ---- plan ----

    /**
     * Plan vraćanja za GUI i posao. Provjerava ulaz i gleda na nodeu je li snimka lokalna; ako nije, uzima se iz
     * resticovog repozitorija servisa. Kopija se zasad radi samo na nodeu servisa: usklađeni servisi rade samo na
     * edge nodeu, a lokalna snimka i restic lozinka servisa su na nodeu servisa.
     *
     * @param ts vrijeme snimke kao ime direktorija ({@code 20261110T030000Z}) ili ISO ({@code 2026-11-10T03:00:00Z})
     */
    public RestorePlan plan(String svc, String ts, String scope, String target, String copyNode) {
        ServiceName.validate(svc);
        String dirTs = normalizeTs(ts);
        if (scope == null || !RestorePlan.SCOPES.contains(scope)) {
            throw new IllegalArgumentException("Opseg vraćanja mora biti all, db ili files: " + scope);
        }
        if (target == null || !RestorePlan.TARGETS.contains(target)) {
            throw new IllegalArgumentException("Cilj vraćanja mora biti inplace ili copy: " + target);
        }
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (!spec.isManaged()) {
            throw new IllegalArgumentException("Servis " + svc + " nije usklađen, vraćanje nije moguće");
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalArgumentException("Node ne postoji u nodes/: " + spec.node());
        }
        boolean copy = RestorePlan.COPY.equals(target);
        String targetSvc = svc;
        if (copy) {
            targetSvc = svc + COPY_SUFFIX;
            if (!ServiceName.isValid(targetSvc)) {
                throw new IllegalArgumentException("Ime kopije " + targetSvc + " nije ispravno ime servisa (predugo)");
            }
            if (state.services().containsKey(targetSvc)) {
                throw new ValidationException(List.of(new Violation("RESTORE_COPY_EXISTS", null,
                        "Servis " + targetSvc + " već postoji. Obriši ga prije novog vraćanja kao kopija.")));
            }
            if (copyNode != null && !copyNode.isBlank() && !copyNode.equals(spec.node())) {
                throw new IllegalArgumentException("Kopija se zasad može napraviti samo na nodeu servisa ("
                        + spec.node() + "): usklađeni servisi rade samo na edge nodeu, a snimka i restic lozinka"
                        + " servisa su na njegovom nodeu");
            }
        }
        String snapDir = BackupInstaller.BACKUPS + "/" + svc + "/" + dirTs;
        boolean local;
        List<String> extra = new ArrayList<>();
        ComposeFile currentCompose = parseOrNull(state.compose(svc));
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            local = ex.exec("test -f " + quote(snapDir + "/manifest.json"), SHORT_TIMEOUT).ok();
            if (local && !copy && RestorePlan.ALL.equals(scope) && currentCompose != null) {
                // samo za upozorenje: snimka još nije provjerena (posao ponavlja provjeru nakon sha256)
                try {
                    ex.read(snapDir + "/config/compose.yml").map(RestoreService::parseOrNull)
                            .ifPresent(snap -> extra.addAll(imageWarnings(snap, currentCompose)));
                } catch (RuntimeException e) {
                    LOG.debugf("compose.yml snimke nije pročitan za upozorenja: %s", e.getMessage());
                }
            }
        }
        if (!RestorePlan.FILES.equals(scope) && currentCompose != null && currentCompose.containers().stream()
                .anyMatch(k -> Strategy.of(currentCompose, k) == Strategy.REDIS)) {
            extra.add("Ako redis koristi AOF (appendonly) preko vlastitog redis.conf, vraćeni dump.rdb se zanemaruje;"
                    + " appendonly u command se provjerava i odbija.");
        }
        String repository = null;
        if (!local) {
            ClusterConfig.BackupTarget t = state.cluster().backup();
            if (t == null || t.url() == null || t.url().isBlank()) {
                throw new IllegalArgumentException("Snimka " + iso(dirTs) + " ne postoji lokalno na nodeu "
                        + spec.node() + ", a offsite cilj backupa nije postavljen");
            }
            repository = t.url().replaceAll("/+$", "") + "/spaas/" + svc;
        }
        return new RestorePlan(svc, dirTs, scope, target, spec.node(), targetSvc, repository,
                steps(svc, dirTs, scope, copy, targetSvc, spec.node(), repository),
                warnings(svc, scope, copy, targetSvc, repository, extra));
    }

    private static ComposeFile parseOrNull(byte[] yaml) {
        try {
            if (yaml == null) {
                return null;
            }
            ComposeFile f = ComposeFile.parse(yaml);
            f.containers();
            return f;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Kontejner baze čiji se image u snimci razlikuje od trenutnog (inplace, opseg all). */
    static List<String> imageWarnings(ComposeFile snap, ComposeFile current) {
        List<String> out = new ArrayList<>();
        for (String k : snap.containers()) {
            if (!Strategy.of(snap, k).isDatabase() || !current.containers().contains(k)) {
                continue;
            }
            String was = snap.image(k);
            String now = current.image(k);
            if (was != null && now != null && !was.equals(now)) {
                out.add("Image baze " + k + " u snimci (" + was + ") razlikuje se od trenutnog (" + now + "): dump se"
                        + " vraća u trenutni image, a zatim se primjenjuje image iz snimke. Kod druge glavne verzije"
                        + " baze provjeri kompatibilnost.");
            }
        }
        return out;
    }

    private static List<String> steps(String svc, String ts, String scope, boolean copy, String targetSvc,
            String node, String repository) {
        List<String> s = new ArrayList<>();
        s.add(repository == null ? "Priprema lokalne snimke " + iso(ts)
                : "Dohvat snimke " + iso(ts) + " iz resticovog repozitorija " + repository);
        s.add("Provjera sha256 svih datoteka iz manifesta; neslaganje prekida vraćanje prije ikakve promjene");
        if (copy) {
            s.add("Kreiranje servisa " + targetSvc + " na nodeu " + node + " iz konfiguracije snimke, bez domene");
        } else {
            s.add("Sigurnosna snimka trenutnog stanja servisa " + svc + " (način full-stop)");
        }
        s.add("Zaustavljanje servisa " + targetSvc + " (docker compose stop)");
        if (!RestorePlan.DB.equals(scope)) {
            s.add("Vraćanje datoteka: rsync -a --delete data/<dir>/ u _data/<dir>/");
        }
        if (!RestorePlan.FILES.equals(scope)) {
            s.add("Vraćanje baza: postgres (pg_restore --clean --if-exists), mariadb, redis (dump.rdb dok je"
                    + " zaustavljen), sqlite (zamjena datoteke)");
        }
        if (!copy && RestorePlan.ALL.equals(scope)) {
            s.add("Vraćanje compose.yml, app.yml i .env iz snimke commitom „" + svc + ": vraćen backup od " + iso(ts)
                    + "“, primjena i provjera zdravlja");
        } else {
            s.add("Pokretanje servisa " + targetSvc + " (docker compose up -d) i provjera zdravlja");
        }
        return s;
    }

    private static List<String> warnings(String svc, String scope, boolean copy, String targetSvc,
            String repository, List<String> extra) {
        List<String> w = new ArrayList<>();
        if (copy) {
            w.add("Original " + svc + " se ne dira. Kopija " + targetSvc + " nema domenu, objavljene portove ni mrežu"
                    + " edge.");
            w.add("Kopija radi s produkcijskim .env iz snimke: e-pošta, webhookovi, plaćanja i druge vanjske"
                    + " integracije djeluju stvarno. Po potrebi ih isključi u kopiji odmah nakon vraćanja.");
            w.add("Kopija je zaseban servis u gitu s vlastitim backupom; obriši je kad više ne treba.");
        } else {
            w.add("Servis " + svc + " ne radi tijekom sigurnosne snimke i vraćanja.");
            w.add("Trenutni podaci servisa bit će zamijenjeni podacima iz snimke. Sigurnosna snimka ostaje za povratak.");
            if (RestorePlan.DB.equals(scope)) {
                w.add(".env ostaje trenutni, pa se globalni objekti postgresa (uloge i lozinke) ne vraćaju. Dump"
                        + " mariadb vraća i korisnike i lozinke iz vremena snimke, pa aplikacija s novijom lozinkom"
                        + " iz .env možda neće moći do baze.");
            }
        }
        if (!RestorePlan.FILES.equals(scope)) {
            w.add("Vraćanje dumpova (postgres, mariadb) ne briše baze nastale nakon snimke: ostaju uz vraćene.");
        }
        w.addAll(extra);
        if (repository != null) {
            w.add("Snimke nema lokalno: dohvaća se iz offsite repozitorija, što može potrajati.");
        }
        return w;
    }

    // ---- pokretanje ----

    /**
     * Provjerava potvrdu (za {@code inplace} {@code confirmName} mora biti ime servisa), radi plan i pokreće posao.
     * Isti servis ne može imati dva vraćanja odjednom.
     *
     * @throws ValidationException CONFIRM_MISMATCH, RESTORE_RUNNING, RESTORE_COPY_EXISTS
     */
    public String start(String svc, String ts, String scope, String target, String copyNode, String confirmName,
            String user) {
        ServiceName.validate(svc);
        if (RestorePlan.INPLACE.equals(target) && !svc.equals(confirmName)) {
            throw new ValidationException(List.of(new Violation("CONFIRM_MISMATCH", null,
                    "Za vraćanje preko postojećeg upiši ime servisa (" + svc + ")")));
        }
        if (!inFlight.add(svc)) {
            throw new ValidationException(List.of(new Violation("RESTORE_RUNNING", null,
                    "Za servis " + svc + " već radi vraćanje")));
        }
        String claimed = null;
        try {
            RestorePlan p = plan(svc, ts, scope, target, copyNode);
            // cilj je zauzet do kraja posla: spremanje i primjena s remotea se odbijaju ili odgađaju
            if (!busy.claim(p.targetService(), "vraćanje backupa u tijeku")) {
                throw new ValidationException(List.of(new Violation("RESTORE_RUNNING", null,
                        "Servis " + p.targetService() + " je zauzet: " + busy.reason(p.targetService()).orElse(""))));
            }
            claimed = p.targetService();
            return jobs.start("Vraćanje servisa " + svc + " (" + iso(p.ts()) + ", " + p.scope() + ", " + p.target()
                    + ")", user, job -> {
                        try {
                            run(p, user, job);
                        } finally {
                            busy.release(p.targetService());
                            inFlight.remove(svc);
                        }
                    });
        } catch (RuntimeException e) {
            if (claimed != null) {
                busy.release(claimed);
            }
            inFlight.remove(svc);
            throw e;
        }
    }

    // ---- posao ----

    /** Sadržaj snimke potreban za vraćanje, pročitan nakon provjere manifesta. */
    record Snapshot(ComposeFile compose, byte[] composeBytes, ServiceSpec spec, EnvFile env,
            Map<String, String> strategies, Set<String> files) {}

    /** Konfiguracija koja se commita (kopija ili inplace s opsegom all), ili null. */
    private record Config(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env, String message,
            boolean create) {}

    public void run(RestorePlan p, String user, Job job) {
        String svc = p.service();
        // cilj je već zauzet (start); RepoLock je i barijera: spremanje ili primjena s remotea koja je u tijeku
        // završava prije ovoga, a ona koja čeka bravu nakon nje vidi zauzeće (ChangeService i watcher provjeravaju
        // pod RepoLockom) i odbija se ili odgađa
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec current = state.services().get(svc);
        NodeConfig node = state.nodes().get(p.node());
        if (current == null || node == null) {
            throw new IllegalStateException("Servis " + svc + " ili node " + p.node() + " više ne postoji u repou");
        }
        String base = basePath(node, state.cluster());
        String snapDir = BackupInstaller.BACKUPS + "/" + svc + "/" + p.ts();
        String work = BackupInstaller.BACKUPS + "/" + svc + "/" + WORK_PREFIX + p.ts();
        String targetDir = base + "/" + p.targetService();
        String cmd = ComposeCmd.of(base, p.targetService());
        String markerDir = BackupInstaller.BACKUPS + "/" + p.targetService();
        String marker = markerDir + "/" + BackupScript.RESTORE_MARKER;
        boolean markerWritten = false;
        boolean stopped = false;
        boolean safetyAttempted = false;
        String safetyTs = null;
        try (NodeExecutor ex = executors.forNode(p.node())) {
            try {
                // 1. snimka u radni direktorij
                JobStep s = job.step(p.repository() == null ? "Priprema lokalne snimke" : "Dohvat snimke iz restica");
                mustInNode(ex, job, s, p.repository() == null ? RestoreSteps.prepareLocal(snapDir, work)
                        : RestoreSteps.prepareRestic(p.repository(), svc, snapDir, work), TIMEOUT,
                        "Snimka " + iso(p.ts()) + " nije pripremljena");
                s.ok(work);

                // 2. sha256 prema manifestu
                s = job.step("Provjera kontrolnih zbrojeva");
                ExecResult r = inNode(ex, RestoreSteps.verifyManifest(work), TIMEOUT);
                if (r.exitCode() == RestoreSteps.MANIFEST_MISMATCH_EXIT) {
                    log(job, r);
                    String msg = RestoreSteps.MANIFEST_MISMATCH + ": snimka " + iso(p.ts())
                            + " se ne slaže s manifestom, vraćanje odbijeno (ništa nije promijenjeno)";
                    s.fail(msg);
                    throw new IllegalStateException(msg);
                }
                must(job, s, r, "Provjera kontrolnih zbrojeva nije uspjela");
                s.ok(r.stdout().strip());

                // 3. sadržaj snimke i provjere prije promjena
                s = job.step("Provjera sadržaja snimke");
                Snapshot snap = readSnapshot(ex, work, crypto, identity);
                boolean copy = !p.inplace();
                Config config = config(p, state, current, snap);
                // compose u kojem kontejneri cilja rade tijekom vraćanja (kopija: compose snimke)
                ComposeFile targetCompose = copy ? snap.compose() : ComposeFile.parse(state.compose(svc));
                List<String> targetContainers = targetCompose.containers();
                boolean globals = snap.env() != null && (copy || RestorePlan.ALL.equals(p.scope()));
                RestoreSteps steps = new RestoreSteps(work, targetDir, cmd, snap.compose(), snap.strategies(),
                        snap.files(), p.includesDb(), p.includesFiles(), globals);
                List<String> problems = new ArrayList<>(steps.problems(targetCompose));
                if (config != null) {
                    problems.addAll(configProblems(config, state));
                }
                if (!problems.isEmpty()) {
                    String msg = "Vraćanje odbijeno (ništa nije promijenjeno): " + String.join("; ", problems);
                    s.fail(msg);
                    throw new IllegalStateException(msg);
                }
                s.ok(snap.files().size() + " datoteka, " + snap.compose().containers().size() + " kontejnera");
                if (!copy && config != null) {
                    imageWarnings(snap.compose(), ComposeFile.parse(state.compose(svc)))
                            .forEach(w -> job.log("Upozorenje: " + w));
                }

                // oznaka za skriptu backupa cilja, prije sigurnosne snimke: raspored nakon nje ne radi snimku (nema
                // utrke između flocka skripte i oznake). Zaostala oznaka (pad kontrolera) se samo osvježava: ovaj
                // kontroler jamči jedno vraćanje po servisu (inFlight i ServiceBusy).
                s = job.step("Oznaka vraćanja za raspored backupa");
                markerWritten = true;
                mustInNode(ex, job, s, "mkdir -p -- " + quote(markerDir) + " && touch -- " + quote(marker),
                        SHORT_TIMEOUT, "Oznaka vraćanja nije zapisana");
                s.ok(marker);

                // 4. sigurnosna snimka (zaobilazi oznaku) ili kopija
                if (copy) {
                    s = job.step("Kreiranje kopije " + p.targetService());
                    save(job, s, config, user);
                    s.ok("bez domene, na nodeu " + p.node());
                } else {
                    safetyAttempted = true;
                    job.log("Sigurnosna snimka trenutnog stanja (full-stop)");
                    safetyTs = status.runScript(ex, job, svc, BackupPlanner.FULL_STOP, true);
                    job.log("Sigurnosna snimka: " + safetyTs);
                }

                // 5. zaustavljanje
                s = job.step("Zaustavljanje servisa " + p.targetService());
                refreshMarker(ex, job, marker);
                stopped = true;
                must(job, s, ex.exec(cmd + " stop", TIMEOUT), "docker compose stop nije uspio");
                s.ok("");

                // 6. datoteke
                String filesShell = steps.filesShell();
                if (filesShell != null) {
                    s = job.step("Vraćanje datoteka");
                    refreshMarker(ex, job, marker);
                    mustInNode(ex, job, s, filesShell, TIMEOUT, "Vraćanje datoteka nije uspjelo");
                    s.ok("");
                }

                // 7. baze
                String stoppedDb = steps.stoppedDbShell();
                List<String> live = steps.liveDbContainers();
                if (stoppedDb != null || !live.isEmpty()) {
                    s = job.step("Vraćanje baza");
                    if (stoppedDb != null) {
                        refreshMarker(ex, job, marker);
                        mustInNode(ex, job, s, stoppedDb, TIMEOUT, "Vraćanje baza (zaustavljenih) nije uspjelo");
                    }
                    if (!live.isEmpty()) {
                        refreshMarker(ex, job, marker);
                        String quoted = String.join(" ", live.stream().map(ComposeCmd::quote).toList());
                        must(job, s, ex.exec(cmd + " up -d " + quoted, TIMEOUT), "Pokretanje baza nije uspjelo");
                        DeployResult ready = deployer.waitReady(ex, cmd, live);
                        if (!ready.ok()) {
                            fail(s, "Baze nisu spremne: " + ready.error());
                        }
                        mustInNode(ex, job, s, steps.liveDbShell(), TIMEOUT, "Vraćanje dumpova nije uspjelo");
                    }
                    s.ok("");
                }

                // 8. konfiguracija (inplace, all) ili pokretanje
                if (!copy && config != null) {
                    s = job.step("Vraćanje konfiguracije");
                    refreshMarker(ex, job, marker);
                    String commit = save(job, s, config, user);
                    s.ok("commit " + commit);
                } else {
                    s = job.step("Pokretanje i provjera zdravlja");
                    refreshMarker(ex, job, marker);
                    must(job, s, ex.exec(cmd + " up -d", TIMEOUT), "docker compose up -d nije uspio");
                    DeployResult ready = deployer.waitReady(ex, cmd, targetContainers);
                    if (!ready.ok()) {
                        fail(s, ready.error());
                    }
                    s.ok("svi kontejneri rade");
                }
                stopped = false;
                job.log("Vraćanje gotovo: " + p.targetService() + " iz snimke " + iso(p.ts()));
            } catch (RuntimeException e) {
                if (stopped) {
                    recover(ex, job, p, cmd, safetyTs);
                }
                throw e;
            } finally {
                if (markerWritten) {
                    removeMarker(ex, job, marker);
                }
                cleanup(ex, job, work);
            }
        } finally {
            if (safetyAttempted) {
                try {
                    status.sync(svc);
                } catch (RuntimeException e) {
                    LOG.warn("Sinkronizacija stanja backupa nakon sigurnosne snimke nije uspjela", e);
                }
            }
        }
    }

    /**
     * Manifest i config/ iz radnog direktorija; datoteke iz config/ koriste se samo ako su u manifestu. Dijeli ga
     * provjera vraćanja ({@link VerifyService}).
     */
    static Snapshot readSnapshot(NodeExecutor ex, String work, AgeCrypto crypto, Supplier<String> identity) {
        JsonNode manifest;
        try {
            manifest = JSON.readTree(ex.read(work + "/manifest.json")
                    .orElseThrow(() -> new IllegalStateException("Snimka nema manifest.json")));
        } catch (IOException e) {
            throw new IllegalStateException("manifest.json nije ispravan: " + e.getMessage(), e);
        }
        Set<String> files = new LinkedHashSet<>();
        manifest.path("files").fieldNames().forEachRemaining(files::add);
        Map<String, String> strategies = new LinkedHashMap<>();
        manifest.path("strategies").fields().forEachRemaining(e -> strategies.put(e.getKey(), e.getValue().asText()));
        for (String required : List.of("config/compose.yml", "config/app.yml")) {
            if (!files.contains(required)) {
                throw new IllegalStateException("Snimka nema " + required);
            }
        }
        byte[] compose = ex.read(work + "/config/compose.yml")
                .orElseThrow(() -> new IllegalStateException("Snimka nema config/compose.yml"));
        byte[] appYml = ex.read(work + "/config/app.yml")
                .orElseThrow(() -> new IllegalStateException("Snimka nema config/app.yml"));
        EnvFile env = null;
        if (files.contains("config/env.age")) {
            byte[] cipher = ex.read(work + "/config/env.age")
                    .orElseThrow(() -> new IllegalStateException("Snimka nema config/env.age"));
            env = EnvFile.parse(crypto.decrypt(cipher, identity.get()));
        }
        ComposeFile cf;
        ServiceSpec spec;
        try {
            cf = ComposeFile.parse(compose);
            cf.containers();
            spec = RepoYaml.read(appYml, ServiceSpec.class);
        } catch (RuntimeException e) {
            throw new IllegalStateException("config/ u snimci nije ispravan: " + e.getMessage(), e);
        }
        return new Snapshot(cf, compose, spec, env, strategies, files);
    }

    /**
     * Što se commita: kopija dobiva konfiguraciju snimke (ime {@code <svc>-restore}, node cilja, bez domene,
     * hostPorta i preuzimanja; compose bez portova, container_name i mreže edge) i {@code .env} snimke (ili
     * trenutni ako ga snimka nema). Inplace s opsegom {@code all} vraća compose.yml, app.yml (node ostaje trenutni)
     * i {@code .env} iz snimke ({@code .env} ostaje trenutni ako ga snimka nema).
     */
    private Config config(RestorePlan p, ClusterState state, ServiceSpec current, Snapshot snap) {
        String svc = p.service();
        if (!p.inplace()) {
            ServiceSpec s = snap.spec();
            ServiceSpec spec = new ServiceSpec(p.targetService(), p.node(), s.labels(), null, s.expose(), null,
                    s.backup(), s.admins(), null);
            EnvFile env = snap.env() != null ? snap.env() : state.env(svc, crypto, identity.get());
            return new Config(p.targetService(), snap.compose().isolatedCopy().toYaml(), spec, env.entries(),
                    p.targetService() + ": kopija backupa " + svc + " od " + iso(p.ts()), true);
        }
        if (!RestorePlan.ALL.equals(p.scope())) {
            return null;
        }
        ServiceSpec s = snap.spec();
        // node i stanje preuzimanja su trenutni (gdje servis radi i da je usklađen), ostalo je iz snimke
        ServiceSpec spec = new ServiceSpec(s.name(), current.node(), s.labels(), s.domain(), s.expose(), s.hostPort(),
                s.backup(), s.admins(), current.adoption());
        return new Config(svc, snap.composeBytes(), spec, snap.env() == null ? null : snap.env().entries(),
                svc + ": vraćen backup od " + iso(p.ts()), false);
    }

    /** Ista pravila kao spremanje ({@link ChangeService}), prije ikakve promjene. */
    private static List<String> configProblems(Config c, ClusterState state) {
        List<String> out = new ArrayList<>();
        if (!c.service().equals(c.spec().name())) {
            out.add("app.yml u snimci pripada servisu " + c.spec().name());
            return out;
        }
        try {
            NodeConfig node = ChangeChecks.preCheck(c.service(), c.spec(), state);
            ChangeChecks.validateCompose(c.compose(), c.spec(), state, node);
        } catch (ValidationException e) {
            e.violations().forEach(v -> out.add(v.message()));
        }
        return out;
    }

    /** Commit (i primjena) kroz ChangeService; autor je korisnik koji je pokrenuo vraćanje. */
    private String save(Job job, JobStep s, Config c, String user) {
        String head = RepoLock.run(() -> {
            git.fetchAndFastForward();
            return git.head();
        });
        ChangeResult r;
        try {
            // servis je zauzet ovim vraćanjem; samo ovaj posao ga smije spremiti
            r = busy.asOwner(c.service(), () -> changes.save(new ChangeRequest(c.service(), c.compose(), c.spec(),
                    c.env(), c.message(), true, head, user, c.create())));
        } catch (RuntimeException e) {
            fail(s, "Commit nije uspio: " + e.getMessage());
            throw e;
        }
        job.log("commit " + r.commit());
        if (!r.applied()) {
            fail(s, "Commit " + r.commit() + " je pushan, ali primjena nije uspjela: " + r.applyError());
        }
        return r.commit();
    }

    /** Nakon neuspjeha iza zaustavljanja: ponovno pokretanje (inplace) i jasna poruka što je ostalo. */
    private void recover(NodeExecutor ex, Job job, RestorePlan p, String cmd, String safetyTs) {
        if (!p.inplace()) {
            job.log("Vraćanje u kopiju " + p.targetService() + " nije uspjelo; original " + p.service()
                    + " nije diran. Kopija može biti nepotpuna: obriši je ili ponovi vraćanje.");
            return;
        }
        JobStep s = job.step("Ponovno pokretanje servisa nakon neuspjeha");
        try {
            ExecResult r = ex.exec(cmd + " up -d", TIMEOUT);
            log(job, r);
            if (r.ok()) {
                s.ok("servis je ponovno pokrenut, ali podaci mogu biti djelomično vraćeni");
            } else {
                s.fail("docker compose up -d nije uspio: " + tail(r));
            }
        } catch (RuntimeException e) {
            s.fail("docker compose up -d nije uspio: " + e.getMessage());
        }
        job.log(safetyTs == null ? "Vraćanje nije uspjelo nakon zaustavljanja servisa " + p.service() + "."
                : "Vraćanje nije uspjelo nakon zaustavljanja servisa " + p.service() + ". Sigurnosna snimka "
                        + safetyTs + " je sačuvana: vrati je (preko postojećeg, opseg all) ako servis ne radi"
                        + " ispravno.");
    }

    /**
     * Osvježava oznaku vraćanja prije dugog koraka, da vraćanje dulje od roka oznake
     * ({@value BackupScript#RESTORE_MARKER_MAX_AGE_MINUTES} min) ostane zaštićeno. Neuspjeh se samo bilježi.
     */
    private static void refreshMarker(NodeExecutor ex, Job job, String marker) {
        try {
            ExecResult r = inNode(ex, "touch -- " + quote(marker), SHORT_TIMEOUT);
            if (!r.ok()) {
                job.log("Osvježavanje oznake vraćanja " + marker + " nije uspjelo: " + tail(r));
            }
        } catch (RuntimeException e) {
            job.log("Osvježavanje oznake vraćanja " + marker + " nije uspjelo: " + e.getMessage());
        }
    }

    private static void removeMarker(NodeExecutor ex, Job job, String marker) {
        try {
            ExecResult r = inNode(ex, "rm -f -- " + quote(marker), SHORT_TIMEOUT);
            if (!r.ok()) {
                job.log("Brisanje oznake vraćanja " + marker + " nije uspjelo (raspored je preskače nakon "
                        + BackupScript.RESTORE_MARKER_MAX_AGE_MINUTES / 60 + " h): " + tail(r));
            }
        } catch (RuntimeException e) {
            job.log("Brisanje oznake vraćanja " + marker + " nije uspjelo: " + e.getMessage());
        }
    }

    private static void cleanup(NodeExecutor ex, Job job, String work) {
        try {
            ExecResult r = inNode(ex, RestoreSteps.cleanup(work), SHORT_TIMEOUT);
            if (!r.ok()) {
                job.log("Brisanje radnog direktorija " + work + " nije uspjelo: " + tail(r));
            }
        } catch (RuntimeException e) {
            job.log("Brisanje radnog direktorija " + work + " nije uspjelo: " + e.getMessage());
        }
    }

    // ---- pomoćno ----

    /** Skripta u kontejneru spaas-node (alati i /backups), bash. */
    static ExecResult inNode(NodeExecutor ex, String script, Duration timeout) {
        return ex.exec("docker exec " + BackupInstaller.NODE_PROJECT + " bash -c " + quote(script), timeout);
    }

    static void mustInNode(NodeExecutor ex, Job job, JobStep s, String script, Duration timeout,
            String what) {
        must(job, s, inNode(ex, script, timeout), what);
    }

    static void must(Job job, JobStep s, ExecResult r, String what) {
        log(job, r);
        if (!r.ok()) {
            fail(s, what + ": " + tail(r));
        }
    }

    static void fail(JobStep s, String msg) {
        s.fail(msg);
        throw new IllegalStateException(msg);
    }

    static void log(Job job, ExecResult r) {
        String out = (r.stdout().strip() + "\n" + r.stderr().strip()).strip();
        if (!out.isEmpty()) {
            job.log(out.length() <= MAX_OUTPUT ? out : "…" + out.substring(out.length() - MAX_OUTPUT));
        }
    }

    static String tail(ExecResult r) {
        String err = r.stderr().strip();
        String out = err.isEmpty() ? r.stdout().strip() : err;
        if (out.isEmpty()) {
            return "izlaz " + r.exitCode();
        }
        String[] lines = out.split("\n");
        String last = lines[lines.length - 1].strip();
        return last.length() <= 300 ? last : last.substring(0, 300) + "…";
    }

    static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    /** Ime direktorija snimke iz oblika direktorija ili ISO; drugo (i nepostojeći datum) je greška. */
    static String normalizeTs(String ts) {
        Matcher m = ts == null ? null : TS_DIR.matcher(ts);
        if (m == null || !m.matches()) {
            m = ts == null ? null : TS_ISO.matcher(ts);
        }
        if (m == null || !m.matches()) {
            throw new IllegalArgumentException("Neispravno vrijeme snimke: " + ts);
        }
        String iso = m.group(1) + "-" + m.group(2) + "-" + m.group(3) + "T" + m.group(4) + ":" + m.group(5) + ":"
                + m.group(6);
        try {
            LocalDateTime.parse(iso);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Neispravno vrijeme snimke: " + ts);
        }
        return m.group(1) + m.group(2) + m.group(3) + "T" + m.group(4) + m.group(5) + m.group(6) + "Z";
    }

    static String iso(String dirTs) {
        return dirTs.substring(0, 4) + "-" + dirTs.substring(4, 6) + "-" + dirTs.substring(6, 8) + "T"
                + dirTs.substring(9, 11) + ":" + dirTs.substring(11, 13) + ":" + dirTs.substring(13, 15) + "Z";
    }
}
