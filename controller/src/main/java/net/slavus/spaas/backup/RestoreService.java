package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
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
import net.slavus.spaas.compose.ComposeValidator;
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
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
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
    /** Svi ključevi (trenutni i umirovljeni): env.age u snimci može biti šifriran prije rotacije ključa. */
    private final Supplier<List<String>> history;
    private final ServiceDeployer deployer;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ServiceBusy busy;
    private final NodeOps nodeOps;
    /** Ime privremenog direktorija za vjerodajnice na ciljnom nodeu (kopija na drugi node); testovi ga fiksiraju. */
    public Supplier<String> tempNames = () -> NodeTempDir.randomName("restore");

    @Inject
    public RestoreService(GitStore git, NodeExecutors executors, JobService jobs, ChangeService changes,
            BackupStatusService status, ServiceBusy busy, NodeOps nodeOps,
            AgeIdentity identity) {
        this(git, executors, jobs, changes, status, busy, nodeOps, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity),
                identity::current, identity::all, new ServiceDeployer());
    }

    /**
     * {@code busy} mora biti isti kao u {@code changes} i u watcheru (zauzeće cilja tijekom vraćanja), a
     * {@code nodeOps} isti kao u pripremi i ažuriranjima noda (kopija zauzima ciljni node).
     */
    public RestoreService(GitStore git, NodeExecutors executors, JobService jobs, ChangeService changes,
            BackupStatusService status, ServiceBusy busy, NodeOps nodeOps, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer) {
        this(git, executors, jobs, changes, status, busy, nodeOps, crypto, identity, () -> List.of(identity.get()),
                deployer);
    }

    /** Kao gornji; {@code history}: svi ključevi za env.age iz snimki ({@code AgeIdentity#all}). */
    public RestoreService(GitStore git, NodeExecutors executors, JobService jobs, ChangeService changes,
            BackupStatusService status, ServiceBusy busy, NodeOps nodeOps, AgeCrypto crypto,
            Supplier<String> identity, Supplier<List<String>> history, ServiceDeployer deployer) {
        this.history = history;
        this.busy = busy;
        this.nodeOps = nodeOps;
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
     * resticovog repozitorija servisa. Kopija na drugom nodeu ({@code copyNode}) uvijek se vraća iz restica na tom
     * nodeu (lokalna snimka i restic lozinka servisa su na nodeu servisa), uz lozinku repozitorija i vjerodajnice za
     * čitanje u privremenom direktoriju ciljnog noda.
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
        }
        String targetNode = spec.node();
        if (copy && copyNode != null && !copyNode.isBlank() && !copyNode.equals(spec.node())) {
            if (!ServiceName.isValid(copyNode) || !state.nodes().containsKey(copyNode)) {
                throw new IllegalArgumentException("Node za kopiju ne postoji u nodes/: " + copyNode);
            }
            targetNode = copyNode;
        }
        boolean crossNode = !targetNode.equals(spec.node());
        String snapDir = BackupInstaller.BACKUPS + "/" + svc + "/" + dirTs;
        boolean local = false;
        List<String> extra = new ArrayList<>();
        ComposeFile currentCompose = parseOrNull(state.compose(svc));
        if (!crossNode) {
            // kopija na drugom nodeu uvijek ide iz restica na ciljnom nodeu: lokalna snimka je na nodeu servisa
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
                throw new IllegalArgumentException(crossNode
                        ? "Kopija na drugom nodeu (" + targetNode + ") vraća se iz offsite repozitorija, a offsite"
                                + " cilj backupa nije postavljen"
                        : "Snimka " + iso(dirTs) + " ne postoji lokalno na nodeu " + spec.node()
                                + ", a offsite cilj backupa nije postavljen");
            }
            repository = t.url().replaceAll("/+$", "") + "/spaas/" + svc;
            if (crossNode && !SftpTarget.isSftp(t.url()) && !hasReader()) {
                throw readerMissing();
            }
            NodeConfig tn = state.nodes().get(targetNode);
            if (crossNode && SftpTarget.isSftp(t.url()) && (tn.backupSshKey() == null || tn.backupSshKey().isBlank())) {
                throw new IllegalArgumentException("Na nodeu " + targetNode + " backup još nije instaliran (nema SSH"
                        + " ključa backupa): pokreni instalaciju backupa na nodeu i dodaj njegov ključ na SFTP"
                        + " poslužitelj, pa ponovi vraćanje");
            }
        }
        boolean hostPort = copy && copyPublishesOnWg(state, state.nodes().get(targetNode));
        return new RestorePlan(svc, dirTs, scope, target, targetNode, spec.node(), targetSvc, repository,
                steps(svc, dirTs, scope, copy, targetSvc, targetNode, repository),
                warnings(svc, scope, copy, targetSvc, targetNode, hostPort, repository, extra));
    }

    /**
     * Kopija na ne-edge nodeu u WireGuard načinu (s wg IP-om): izloženi kontejner iz snimke dobiva vlastiti host port
     * na tom nodeu, objavljen samo na wg IP-u. Port dodjeljuje {@link ChangeService} pod RepoLockom, u istom koraku
     * kao commit ({@link ChangeRequest#publishWithoutDomain}).
     */
    static boolean copyPublishesOnWg(ClusterState state, NodeConfig node) {
        return node != null && node.wgIp() != null && ComposeValidator.isRemote(state.cluster(), node);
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

    private static List<String> warnings(String svc, String scope, boolean copy, String targetSvc, String node,
            boolean hostPort, String repository, List<String> extra) {
        List<String> w = new ArrayList<>();
        if (copy) {
            w.add(hostPort
                    ? "Original " + svc + " se ne dira. Kopija " + targetSvc + " nema domenu ni mrežu gatewaya; ako snimka"
                            + " ima izloženi kontejner, on dobiva vlastiti host port na nodeu " + node
                            + ", objavljen samo na wg IP-u."
                    : "Original " + svc + " se ne dira. Kopija " + targetSvc + " nema domenu, objavljene portove ni"
                            + " mrežu gatewaya.");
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

    // ---- premještanje ----

    /**
     * Plan premještanja ({@link RestorePlan#MOVE}): snimka {@code ts} servisa {@code svc} iz restica servisa na
     * ciljnom nodeu {@code targetNode}, u {@code <base>/<svc>} tog noda. Nodeovi nemaju SSH jedan prema drugom, pa
     * snimka uvijek ide kroz offsite cilj; ciljni node je čita vjerodajnicama klastera samo za čitanje
     * ({@link RepoPaths#backupReader()}; za SFTP svojim ključem), nikad administratorskim. Ne dira nodeove.
     *
     * @throws ValidationException MOVE_NEEDS_OFFSITE kad offsite cilja nema, BACKUP_READER_MISSING bez vjerodajnica
     *         za čitanje, MOVE_TARGET_NO_BACKUP_CREDS kad SFTP ključa ciljnog noda nema
     * @throws IllegalArgumentException isti ili nepostojeći node, servis koji nije usklađen
     */
    public RestorePlan planMove(String svc, String ts, String targetNode) {
        ServiceName.validate(svc);
        String dirTs = normalizeTs(ts);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (!spec.isManaged()) {
            throw new IllegalArgumentException("Servis " + svc + " nije usklađen, premještanje nije moguće");
        }
        if (targetNode == null || !ServiceName.isValid(targetNode) || !state.nodes().containsKey(targetNode)) {
            throw new IllegalArgumentException("Ciljni node ne postoji u nodes/: " + targetNode);
        }
        if (targetNode.equals(spec.node())) {
            throw new IllegalArgumentException("Servis " + svc + " je već na nodeu " + targetNode);
        }
        ClusterConfig.BackupTarget t = state.cluster().backup();
        if (t == null || t.url() == null || t.url().isBlank()) {
            throw new ValidationException(List.of(new Violation("MOVE_NEEDS_OFFSITE", null, "Premještanje prenosi"
                    + " snimku kroz offsite cilj backupa (nodeovi nemaju SSH jedan prema drugom), a cilj nije"
                    + " postavljen u cluster.yml")));
        }
        NodeConfig tn = state.nodes().get(targetNode);
        if (SftpTarget.isSftp(t.url()) && (tn.backupSshKey() == null || tn.backupSshKey().isBlank())) {
            throw new ValidationException(List.of(new Violation("MOVE_TARGET_NO_BACKUP_CREDS", null, "Na nodeu "
                    + targetNode + " backup još nije instaliran (nema SSH ključa backupa): pokreni instalaciju backupa"
                    + " na nodeu i dodaj njegov ključ na SFTP poslužitelj, pa ponovi premještanje")));
        }
        if (!SftpTarget.isSftp(t.url()) && !hasReader()) {
            throw readerMissing();
        }
        String repository = t.url().replaceAll("/+$", "") + "/spaas/" + svc;
        List<String> steps = List.of(
                "Dohvat snimke " + iso(dirTs) + " iz resticovog repozitorija " + repository + " na nodeu " + targetNode
                        + " (vjerodajnice za čitanje, u privremenom direktoriju)",
                "Provjera sha256 svih datoteka iz manifesta; neslaganje prekida premještanje prije ikakve promjene",
                "Podaci u " + basePath(tn, state.cluster()) + "/" + svc + " na nodeu " + targetNode + ": datoteke"
                        + " (rsync), baze (pokreću se samo za restore dumpa, pa zaustavljaju); aplikacija se ne"
                        + " pokreće");
        List<String> warnings = new ArrayList<>(moveRequirements(svc, targetNode, t.url()));
        return new RestorePlan(svc, dirTs, RestorePlan.ALL, RestorePlan.MOVE, targetNode, spec.node(), svc,
                repository, steps, warnings);
    }

    /** Poruka kad vjerodajnica za čitanje nema (kopija na drugi node, premještanje). */
    public static final String READER_MISSING = "Vjerodajnice za čitanje backupa (" + RepoPaths.backupReader()
            + ") nisu postavljene. Snimka se na drugi node dohvaća samo ključem koji smije čitati (npr. S3 GetObject i"
            + " ListBucket na spaas/*), nikad administratorskim; unesi ga u Postavke → Backup → vjerodajnice za"
            + " čitanje.";

    /** Jesu li postavljene vjerodajnice za čitanje backupa ({@link RepoPaths#backupReader()}). */
    public boolean hasReader() {
        return RepoLock.run(() -> git.read(RepoPaths.backupReader()).isPresent());
    }

    private static ValidationException readerMissing() {
        return new ValidationException(List.of(new Violation("BACKUP_READER_MISSING", null, READER_MISSING)));
    }

    /** Što ciljni node treba za premještanje (za pregled i dijalog); {@code targetNode} null: bilo koji cilj. */
    public static List<String> moveRequirements(String svc, String targetNode, String url) {
        String who = targetNode == null ? "ciljnog noda" : "noda " + targetNode;
        List<String> out = new ArrayList<>();
        if (SftpTarget.isSftp(url)) {
            out.add("SFTP ključ " + who + " mora moći čitati spaas/" + svc + " (provjerava se prije zaustavljanja"
                    + " servisa) i nakon premještanja pisati u njega.");
        } else {
            out.add("Vjerodajnice za čitanje (" + RepoPaths.backupReader() + ") moraju moći čitati spaas/" + svc
                    + "; provjerava se s " + who + " prije zaustavljanja servisa.");
            out.add("Vjerodajnice backupa " + who + " moraju nakon premještanja moći pisati u spaas/" + svc
                    + ", jer backup servisa ide s tog noda.");
        }
        return out;
    }

    /**
     * Premještanje: samo podaci snimke (datoteke i dumpovi baza) u {@code <base>/<svc>} ciljnog noda. Ne commita i ne
     * pokreće aplikaciju: compose na cilju je izolirana kopija snimke (bez portova i mreže edge), baze se pokreću samo
     * za {@code pg_restore}/{@code mariadb} i zatim zaustavljaju. Radni direktorij se uvijek briše. Pozivatelj drži
     * oba noda i servis; neuspjeh baca, a pozivatelj briše djelomični direktorij cilja (stvorio ga je njegov posao).
     */
    public void restoreOnto(RestorePlan p, Job job) {
        if (!p.move()) {
            throw new IllegalArgumentException("restoreOnto je samo za premještanje");
        }
        String svc = p.service();
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        NodeConfig node = state.nodes().get(p.node());
        if (node == null || !state.services().containsKey(svc)) {
            throw new IllegalStateException("Servis " + svc + " ili node " + p.node() + " više ne postoji u repou");
        }
        String base = basePath(node, state.cluster());
        String snapDir = BackupInstaller.BACKUPS + "/" + svc + "/" + p.ts();
        String work = BackupInstaller.BACKUPS + "/" + svc + "/" + WORK_PREFIX + p.ts();
        String targetDir = base + "/" + svc;
        String cmd = ComposeCmd.of(base, svc);
        boolean dbStarted = false;
        try (NodeExecutor ex = executors.forNode(p.node())) {
            try {
                JobStep s = job.step("Dohvat snimke iz restica na nodeu " + p.node());
                fetchWithTempCreds(ex, job, s, p, snapDir, work);
                s.ok(work);

                s = job.step("Provjera kontrolnih zbrojeva");
                ExecResult r = inNode(ex, RestoreSteps.verifyManifest(work), TIMEOUT);
                if (r.exitCode() == RestoreSteps.MANIFEST_MISMATCH_EXIT) {
                    log(job, r);
                    fail(s, RestoreSteps.MANIFEST_MISMATCH + ": snimka " + iso(p.ts()) + " se ne slaže s manifestom,"
                            + " premještanje odbijeno");
                }
                must(job, s, r, "Provjera kontrolnih zbrojeva nije uspjela");
                s.ok(r.stdout().strip());

                s = job.step("Provjera sadržaja snimke");
                Snapshot snap = readSnapshot(ex, work, crypto, history);
                if (!svc.equals(snap.spec().name())) {
                    fail(s, "app.yml u snimci pripada servisu " + snap.spec().name());
                }
                RestoreSteps steps = new RestoreSteps(work, targetDir, cmd, snap.compose(), snap.strategies(),
                        snap.files(), true, true, snap.env() != null);
                List<String> problems = steps.problems(snap.compose());
                if (!problems.isEmpty()) {
                    fail(s, "Premještanje odbijeno: " + String.join("; ", problems));
                }
                s.ok(snap.files().size() + " datoteka, " + snap.compose().containers().size() + " kontejnera");

                // direktorij servisa na cilju: izolirani compose (bez portova, container_name i mreže edge), app.yml i
                // .env snimke; pravi compose za taj node piše tek primjena commita
                s = job.step("Direktorij servisa na nodeu " + p.node());
                EnvFile env = snap.env() != null ? snap.env() : state.env(svc, crypto, identity.get());
                DeployResult files = deployer.writeFiles(ex, targetDir, snap.compose().isolatedCopy().toYaml(),
                        RepoYaml.write(snap.spec()), env);
                if (!files.ok()) {
                    fail(s, "Direktorij " + targetDir + " nije pripremljen: " + files.error());
                }
                s.ok(targetDir);

                String filesShell = steps.filesShell();
                if (filesShell != null) {
                    s = job.step("Vraćanje datoteka");
                    mustInNode(ex, job, s, filesShell, TIMEOUT, "Vraćanje datoteka nije uspjelo");
                    s.ok("");
                }
                String stoppedDb = steps.stoppedDbShell();
                List<String> live = steps.liveDbContainers();
                if (stoppedDb != null || !live.isEmpty()) {
                    s = job.step("Vraćanje baza");
                    if (stoppedDb != null) {
                        mustInNode(ex, job, s, stoppedDb, TIMEOUT, "Vraćanje baza (zaustavljenih) nije uspjelo");
                    }
                    if (!live.isEmpty()) {
                        String quoted = String.join(" ", live.stream().map(ComposeCmd::quote).toList());
                        dbStarted = true;
                        must(job, s, ex.exec(cmd + " up -d " + quoted, TIMEOUT), "Pokretanje baza nije uspjelo");
                        DeployResult ready = deployer.waitReady(ex, cmd, live);
                        if (!ready.ok()) {
                            fail(s, "Baze nisu spremne: " + ready.error());
                        }
                        mustInNode(ex, job, s, steps.liveDbShell(), TIMEOUT, "Vraćanje dumpova nije uspjelo");
                        must(job, s, ex.exec(cmd + " stop", TIMEOUT), "Zaustavljanje baza nakon restorea nije uspjelo");
                        dbStarted = false;
                    }
                    s.ok("");
                }
                job.log("Podaci snimke " + iso(p.ts()) + " su u " + targetDir + " na nodeu " + p.node()
                        + "; aplikacija se pokreće tek primjenom commita");
            } catch (RuntimeException e) {
                if (dbStarted) {
                    try {
                        ex.exec(cmd + " stop", SHORT_TIMEOUT);
                    } catch (RuntimeException stop) {
                        job.log("Zaustavljanje baza na nodeu " + p.node() + " nije uspjelo: " + stop.getMessage());
                    }
                }
                throw e;
            } finally {
                cleanup(ex, job, work);
            }
        }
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
        return start(svc, ts, scope, target, copyNode, confirmName, user, null);
    }

    /**
     * Kao {@link #start(String, String, String, String, String, String, String)}; {@code rollback} (ili null) je
     * povratak na stanje prije commita ({@link RestoreRollback}), samo preko postojećeg s opsegom {@code all}.
     */
    public String start(String svc, String ts, String scope, String target, String copyNode, String confirmName,
            String user, RestoreRollback rollback) {
        ServiceName.validate(svc);
        if (rollback != null && (!RestorePlan.INPLACE.equals(target) || !RestorePlan.ALL.equals(scope))) {
            throw new IllegalArgumentException("Povratak na stanje prije vraća cijelu snimku preko postojećeg");
        }
        if (RestorePlan.INPLACE.equals(target) && !svc.equals(confirmName)) {
            throw new ValidationException(List.of(new Violation("CONFIRM_MISMATCH", null,
                    "Za vraćanje preko postojećeg upiši ime servisa (" + svc + ")")));
        }
        if (!inFlight.add(svc)) {
            throw new ValidationException(List.of(new Violation("RESTORE_RUNNING", null,
                    "Za servis " + svc + " već radi vraćanje")));
        }
        String claimed = null;
        String claimedNode = null;
        try {
            RestorePlan p = plan(svc, ts, scope, target, copyNode);
            // node je zauzet cijelo vrijeme posla (i preko postojećeg: servis je zaustavljen): restart, ažuriranje,
            // ojačavanje, akcije i primjena drugih servisa na tom nodeu čekaju (NodeOps → RepoLock)
            nodeOps.claimWaiting(p.node(), (p.inplace() ? "vraćanje backupa " : "vraćanje kopije ")
                    + p.targetService());
            claimedNode = p.node();
            // cilj je zauzet do kraja posla: spremanje i primjena s remotea se odbijaju ili odgađaju
            if (!busy.claim(p.targetService(), "vraćanje backupa u tijeku")) {
                if (rollback != null) {
                    throw new net.slavus.spaas.change.ServiceBusyException(p.targetService(),
                            busy.reason(p.targetService()).orElse("zauzet"));
                }
                throw new ValidationException(List.of(new Violation("RESTORE_RUNNING", null,
                        "Servis " + p.targetService() + " je zauzet: " + busy.reason(p.targetService()).orElse(""))));
            }
            claimed = p.targetService();
            String nodeToRelease = claimedNode;
            String title = rollback != null ? rollback.title() : "Vraćanje servisa " + svc + " (" + iso(p.ts()) + ", "
                    + p.scope() + ", " + p.target() + ")";
            return jobs.start(title, user, svc, job -> {
                        try {
                            nodeOps.asOwner(p.node(), () -> run(p, user, job, rollback));
                        } finally {
                            if (rollback != null && rollback.layout() != null) {
                                // nedovršena zamjena direktorija podataka (trajni upis) drži servis zauzetim bez
                                // trenutka u kojem je slobodan; inače ga zamjena pušta
                                handOver(rollback.layout(), p.targetService());
                            } else {
                                busy.release(p.targetService());
                            }
                            if (nodeToRelease != null) {
                                nodeOps.release(nodeToRelease);
                            }
                            inFlight.remove(svc);
                        }
                    });
        } catch (RuntimeException e) {
            if (claimed != null) {
                busy.release(claimed);
            }
            if (claimedNode != null) {
                nodeOps.release(claimedNode);
            }
            inFlight.remove(svc);
            throw e;
        }
    }

    /** Zamjena direktorija predaje servis; ako baci, servis ostaje zauzet (sigurnija strana). */
    private static void handOver(RestoreRollback.DataLayout layout, String svc) {
        try {
            layout.handOver();
        } catch (RuntimeException e) {
            LOG.warnf("Predaja servisa %s nakon povratka nije uspjela (%s); servis ostaje zauzet", svc,
                    e.getMessage());
        }
    }

    // ---- posao ----

    /** Sadržaj snimke potreban za vraćanje, pročitan nakon provjere manifesta. */
    record Snapshot(ComposeFile compose, byte[] composeBytes, ServiceSpec spec, EnvFile env,
            Map<String, String> strategies, Set<String> files) {}

    /** Konfiguracija koja se commita (kopija ili inplace s opsegom all), ili null. */
    private record Config(String service, byte[] compose, ServiceSpec spec, EnvFile env, String message,
            boolean create) {}

    public void run(RestorePlan p, String user, Job job) {
        run(p, user, job, null);
    }

    /**
     * Posao vraćanja; {@code rollback} (ili null): povratak na stanje prije commita ({@link RestoreRollback}). Uz
     * {@code layout} servis nakon zaustavljanja dobiva prazni direktorij podataka i compose snimke, a neuspjeh prije
     * commita vraća trenutni direktorij ({@link RestoreRollback.DataLayout#undo}) umjesto običnog ponovnog pokretanja.
     */
    public void run(RestorePlan p, String user, Job job, RestoreRollback rollback) {
        String svc = p.service();
        RestoreRollback.DataLayout layout = rollback == null ? null : rollback.layout();
        // cilj je već zauzet (start); RepoLock je i barijera: spremanje ili primjena s remotea koja je u tijeku
        // završava prije ovoga, a ona koja čeka bravu nakon nje vidi zauzeće (ChangeService i watcher provjeravaju
        // pod RepoLockom) i odbija se ili odgađa
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec current = state.services().get(svc);
        NodeConfig node = state.nodes().get(p.node());
        if (current == null || node == null) {
            throw new IllegalStateException("Servis " + svc + " ili node " + p.node() + " više ne postoji u repou");
        }
        if (rollback != null && !rollback.expectedNode().equals(current.node())) {
            throw new IllegalStateException("ROLLBACK_NODE_CHANGED: servis " + svc + " je u međuvremenu premješten na"
                    + " node " + current.node() + "; ništa nije promijenjeno");
        }
        if (rollback != null && rollback.expectedCompose() != null
                && !java.util.Arrays.equals(rollback.expectedCompose(), state.compose(svc))) {
            throw new IllegalStateException("ROLLBACK_CHANGED: compose.yml servisa " + svc + " se u međuvremenu"
                    + " promijenio; otvori pregled povratka ponovno. Ništa nije promijenjeno");
        }
        String base = basePath(node, state.cluster());
        String snapDir = BackupInstaller.BACKUPS + "/" + svc + "/" + p.ts();
        // na drugom nodeu radni direktorij pripada kopiji (tamo /backups/<svc> ne postoji)
        String work = BackupInstaller.BACKUPS + "/" + (p.crossNode() ? p.targetService() : svc) + "/" + WORK_PREFIX
                + p.ts();
        String targetDir = base + "/" + p.targetService();
        String cmd = ComposeCmd.of(base, p.targetService());
        String markerDir = BackupInstaller.BACKUPS + "/" + p.targetService();
        String marker = markerDir + "/" + BackupScript.RESTORE_MARKER;
        boolean markerWritten = false;
        boolean stopped = false;
        boolean safetyAttempted = false;
        String safetyTs = null;
        boolean layoutTouched = false;
        boolean layoutFinished = false;
        boolean[] committed = {false};
        try (NodeExecutor ex = executors.forNode(p.node())) {
            try {
                // 1. snimka u radni direktorij
                JobStep s = job.step(p.repository() == null ? "Priprema lokalne snimke" : "Dohvat snimke iz restica");
                if (p.crossNode()) {
                    fetchWithTempCreds(ex, job, s, p, snapDir, work);
                } else {
                    mustInNode(ex, job, s, p.repository() == null ? RestoreSteps.prepareLocal(snapDir, work)
                            : RestoreSteps.prepareRestic(p.repository(), svc, snapDir, work), TIMEOUT,
                            "Snimka " + iso(p.ts()) + " nije pripremljena");
                }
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
                Snapshot snap = readSnapshot(ex, work, crypto, history);
                boolean copy = !p.inplace();
                Config config = config(p, state, current, snap, rollback);
                // compose u kojem kontejneri cilja rade tijekom vraćanja (kopija i zamjena direktorija: compose snimke)
                ComposeFile targetCompose = copy || layout != null ? snap.compose()
                        : ComposeFile.parse(state.compose(svc));
                List<String> targetContainers = targetCompose.containers();
                boolean globals = snap.env() != null && (copy || RestorePlan.ALL.equals(p.scope()));
                RestoreSteps steps = new RestoreSteps(work, targetDir, cmd, snap.compose(), snap.strategies(),
                        snap.files(), p.includesDb(), p.includesFiles(), globals);
                List<String> problems = new ArrayList<>(steps.problems(targetCompose));
                if (config != null) {
                    problems.addAll(configProblems(config, state));
                    problems.addAll(snapshotHookProblems(config.spec(), current, targetContainers));
                }
                if (!problems.isEmpty()) {
                    String msg = "Vraćanje odbijeno (ništa nije promijenjeno): " + String.join("; ", problems);
                    s.fail(msg);
                    throw new IllegalStateException(msg);
                }
                s.ok(snap.files().size() + " datoteka, " + snap.compose().containers().size() + " kontejnera");
                if (!copy && config != null && layout == null) {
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
                    save(job, s, config, user, Map.of(), committed);
                    s.ok("bez domene, na nodeu " + p.node());
                } else {
                    safetyAttempted = true;
                    job.log("Sigurnosna snimka trenutnog stanja (full-stop)");
                    safetyTs = status.runSafety(ex, job, svc, BackupPlanner.FULL_STOP);
                    job.log("Sigurnosna snimka: " + safetyTs);
                }

                // 5. zaustavljanje
                s = job.step("Zaustavljanje servisa " + p.targetService());
                refreshMarker(ex, job, marker);
                stopped = true;
                must(job, s, ex.exec(cmd + " stop", TIMEOUT), "docker compose stop nije uspio");
                s.ok("");

                // 5a. snimka druge glavne verzije Postgresa: trenutni direktorij na stranu, prazni i compose snimke
                if (layout != null) {
                    refreshMarker(ex, job, marker);
                    layoutTouched = true;
                    layout.prepare(ex, job, snap.composeBytes());
                }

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
                        if (layout != null) {
                            layout.awaitInitialized(ex, job, live);
                        }
                        mustInNode(ex, job, s, steps.liveDbShell(), TIMEOUT, "Vraćanje dumpova nije uspjelo");
                    }
                    s.ok("");
                }

                // 8. konfiguracija (inplace, all) ili pokretanje
                if (!copy && config != null) {
                    s = job.step("Vraćanje konfiguracije");
                    refreshMarker(ex, job, marker);
                    Map<String, String> trailers = new java.util.LinkedHashMap<>();
                    if (rollback != null && safetyTs != null) {
                        trailers.put(net.slavus.spaas.repo.CommitTrailers.BACKUP, safetyTs);
                    }
                    if (rollback != null) {
                        trailers.putAll(rollback.trailers());
                    }
                    String commit = save(job, s, config, user, trailers, committed);
                    s.ok("commit " + commit);
                } else {
                    s = job.step("Pokretanje i provjera zdravlja");
                    refreshMarker(ex, job, marker);
                    // certifikati (spaas.tls.*) nisu u backupu: isporuka prije starta; kontejner bez certifikata
                    // pokreće posao čekanja certifikata
                    StringBuilder certLog = new StringBuilder();
                    java.util.Set<String> deferred = ServiceDeployer.beforeStart(ex, base,
                            config != null ? config.spec() : state.services().get(svc),
                            config != null ? config.compose() : state.compose(svc),
                            config != null ? config.env() : state.env(svc, crypto, identity.get()), certLog);
                    if (!certLog.isEmpty()) job.log(certLog.toString().strip());
                    List<String> startNow = targetContainers.stream().filter(c -> !deferred.contains(c)).toList();
                    must(job, s, ex.exec(cmd + " up -d" + (deferred.isEmpty() ? "" : " " + String.join(" ",
                            startNow.stream().map(ComposeCmd::quote).toList())), TIMEOUT),
                            "docker compose up -d nije uspio");
                    DeployResult ready = deployer.waitReady(ex, cmd, startNow);
                    if (!ready.ok()) {
                        fail(s, ready.error());
                    }
                    s.ok("svi kontejneri rade");
                }
                stopped = false;
                if (layout != null) {
                    layout.done(job);
                }
                // zamjena je završena: pad post hooka je ne završava ponovno niti je poništava (podaci su vraćeni)
                layoutFinished = true;
                runPostHooks(ex, job, config != null ? config.spec() : current, targetDir);
                job.log("Vraćanje gotovo: " + p.targetService() + " iz snimke " + iso(p.ts()));
            } catch (RuntimeException e) {
                if (layout != null && committed[0] && !layoutFinished) {
                    // commit postoji (primjena nije uspjela): podaci su stanje snimke, direktorij na strani do roka
                    layout.done(job);
                }
                if (layoutTouched && !committed[0] && !layoutFinished) {
                    // trenutni direktorij podataka i compose natrag (nikad pokretanje na praznom direktoriju)
                    layout.undo(ex, job);
                    logSafety(job, p, safetyTs);
                } else if (stopped) {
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
    static Snapshot readSnapshot(NodeExecutor ex, String work, AgeCrypto crypto, Supplier<List<String>> keys) {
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
            // snimka prije rotacije ključa je za stari ključ; .env se sprema ponovno šifriran (ChangeService)
            env = EnvFile.parse(crypto.decryptAny(cipher, keys.get()));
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
     * Što se commita: kopija dobiva konfiguraciju snimke (ime {@code <svc>-restore}, node cilja, bez domene i
     * preuzimanja; compose bez portova, container_name i mreže edge; na ne-edge nodeu izloženi kontejner iz snimke
     * dobiva vlastiti {@code hostPort} tamo, objavljen samo na wg IP-u: dodjeljuje ga {@link ChangeService} pod
     * RepoLockom pri commitu, {@link ChangeRequest#publishWithoutDomain}) i {@code .env} snimke (ili
     * trenutni ako ga snimka nema). Inplace s opsegom {@code all} vraća compose.yml, app.yml (node ostaje trenutni)
     * i {@code .env} iz snimke ({@code .env} ostaje trenutni ako ga snimka nema).
     */
    private Config config(RestorePlan p, ClusterState state, ServiceSpec current, Snapshot snap,
            RestoreRollback rollback) {
        String svc = p.service();
        // oznake (tim) i admins su prava pristupa: uvijek trenutni izvora, nikad iz snimke (vraćanje ne smije vratiti
        // vlasnika ili tim koji je u međuvremenu uklonjen)
        Map<String, String> labels = current == null ? null : current.labels();
        List<String> admins = current == null ? null : current.admins();
        if (!p.inplace()) {
            ServiceSpec s = snap.spec();
            ServiceSpec spec = new ServiceSpec(p.targetService(), p.node(), labels, null, s.expose(), null,
                    s.backup(), admins, null);
            EnvFile env = snap.env() != null ? snap.env() : state.env(svc, crypto, identity.get());
            return new Config(p.targetService(), snap.compose().isolatedCopy().toYaml(), spec, env,
                    p.targetService() + ": kopija backupa " + svc + " od " + iso(p.ts()), true);
        }
        if (!RestorePlan.ALL.equals(p.scope())) {
            return null;
        }
        ServiceSpec s = snap.spec();
        // node i stanje preuzimanja su trenutni (gdje servis radi i da je usklađen); L4 i hostPort (portovi na edgeu i
        // wg IP-u, traže cluster.settings) također, da vraćanje ne otvori port koji je u međuvremenu zatvoren; ostalo
        // je iz snimke
        ServiceSpec spec = new ServiceSpec(s.name(), current.node(), labels, s.domain(), s.expose(),
                current.hostPort(), s.backup(), admins, current.adoption(), current.l4());
        return new Config(svc, snap.composeBytes(), spec, snap.env(),
                rollback != null ? rollback.message() : svc + ": vraćen backup od " + iso(p.ts()), false);
    }

    /**
     * Backup hookovi iz app.yml snimke koje servis danas nema u gitu: izvode se kao root na nodeu (post odmah nakon
     * vraćanja, pre i post kod idućih backupa nakon vraćanja {@code all}), a snimka je mogla nastati prije današnjih
     * pravila ili biti izmijenjena u spremištu. Moraju proći pravila hookova kataloga
     * ({@link net.slavus.spaas.templates.CatalogPolicy#hookProblem}); hook jednak onom u trenutnoj specifikaciji je
     * admin već spremio.
     */
    static List<String> snapshotHookProblems(ServiceSpec snap, ServiceSpec current, List<String> containers) {
        List<String> out = new ArrayList<>();
        if (snap == null || snap.backup() == null) return out;
        List<String> trusted = new ArrayList<>();
        if (current != null && current.backup() != null) {
            if (current.backup().pre() != null) trusted.addAll(current.backup().pre());
            if (current.backup().post() != null) trusted.addAll(current.backup().post());
        }
        java.util.Map<String, List<String>> hooks = new java.util.LinkedHashMap<>();
        hooks.put("pre", snap.backup().pre());
        hooks.put("post", snap.backup().post());
        hooks.forEach((which, list) -> {
            if (list == null) return;
            for (String h : list) {
                if (trusted.contains(h)) continue;
                String why = net.slavus.spaas.templates.CatalogPolicy.hookProblem(h, containers);
                if (why != null) {
                    out.add("backup." + which + " hook „" + h + "“ iz snimke nije u trenutnom app.yml i nije dopušten ("
                            + net.slavus.spaas.templates.CatalogPolicy.HOOK_NOTE + "): " + why
                            + ". Ako je hook ispravan, najprije ga dodaj u backup." + which + " u app.yml servisa"
                            + " (Postavke ili git), pa ponovi vraćanje; inače vrati noviju snimku");
                }
            }
        });
        return out;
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

    /**
     * Commit (i primjena) kroz ChangeService; autor je korisnik koji je pokrenuo vraćanje. {@code committed[0]} je
     * true čim commit postoji (i kad primjena nije uspjela).
     */
    private String save(Job job, JobStep s, Config c, String user, Map<String, String> trailers,
            boolean[] committed) {
        String head = RepoLock.run(() -> {
            git.fetchAndFastForward();
            return git.head();
        });
        ChangeResult r;
        try {
            // servis je zauzet ovim vraćanjem; samo ovaj posao ga smije spremiti. Kopija (create): host port na
            // ne-edge nodeu dodjeljuje ChangeService pod istim RepoLockom kao commit (nema kasnog duplikata)
            r = busy.asOwner(c.service(), () -> changes.save(new ChangeRequest(c.service(), c.compose(), c.spec(),
                    c.env() == null ? null : c.env().entries(), c.message(), true, head, user, c.create(),
                    c.create(), c.env() == null ? null : c.env().footer(), trailers)));
        } catch (RuntimeException e) {
            fail(s, "Commit nije uspio: " + e.getMessage());
            throw e;
        }
        committed[0] = true;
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
        logSafety(job, p, safetyTs);
    }

    private static void logSafety(Job job, RestorePlan p, String safetyTs) {
        job.log(safetyTs == null ? "Vraćanje nije uspjelo nakon zaustavljanja servisa " + p.service() + "."
                : "Vraćanje nije uspjelo nakon zaustavljanja servisa " + p.service() + ". Sigurnosna snimka "
                        + safetyTs + " je sačuvana: vrati je (preko postojećeg, opseg all) ako servis ne radi"
                        + " ispravno.");
    }

    /**
     * Snimka iz restic repozitorija servisa, resticom na ciljnom nodeu (kopija na drugi node i premještanje): lozinka
     * repozitorija i vjerodajnice za čitanje ({@link RepoPaths#backupReader()}: samo čitanje, za S3/rest; za SFTP
     * prazno, vrijedi ključ ciljnog noda) idu samo u datoteke 0600 u privremenom direktoriju 0700 s imenom s
     * kontrolera, koji se briše u {@code finally} odmah nakon dohvata; ništa tajno nije u naredbi ni u logu.
     * Administratorske vjerodajnice (pravo brisanja) nikad ne idu na node.
     */
    private void fetchWithTempCreds(NodeExecutor ex, Job job, JobStep s, RestorePlan p, String snapDir, String work) {
        String error = withTempCreds(ex, job, p.service(), p.node(), p.repository(),
                dir -> RestoreSteps.fetchResticWithTempCreds(p.repository(), p.service(), snapDir, work, dir));
        if (error != null) {
            fail(s, "Snimka " + iso(p.ts()) + " nije pripremljena: " + error);
        }
    }

    /**
     * Prije premještanja, dok izvor još radi: ciljni node čita repozitorij servisa ({@code restic cat config}) istim
     * privremenim vjerodajnicama kao dohvat snimke. Baca s porukom kad ne može (ništa nije promijenjeno).
     */
    public void probeRead(String svc, String targetNode, Job job) {
        ServiceName.validate(svc);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ClusterConfig.BackupTarget t = state.cluster().backup();
        if (t == null || t.url() == null || t.url().isBlank()) {
            throw new IllegalStateException("Offsite cilj backupa nije postavljen");
        }
        String repository = t.url().replaceAll("/+$", "") + "/spaas/" + svc;
        JobStep s = job.step("Provjera čitanja repozitorija " + repository + " s noda " + targetNode);
        String error;
        try (NodeExecutor ex = executors.forNode(targetNode)) {
            error = withTempCreds(ex, job, svc, targetNode, repository,
                    dir -> RestoreSteps.probeResticWithTempCreds(repository, dir));
        }
        if (error != null) {
            fail(s, "MOVE_TARGET_CANNOT_READ: node " + targetNode + " ne može čitati " + repository + " (" + error
                    + "). Provjeri vjerodajnice za čitanje backupa (Postavke → Backup)" + (SftpTarget.isSftp(t.url())
                            ? " i SFTP ključ noda " + targetNode : "") + ". Ništa nije promijenjeno.");
        }
        s.ok("node " + targetNode + " čita repozitorij");
    }

    /**
     * Zaostali privremeni direktoriji s vjerodajnicama za čitanje ({@code spaas-restore.*}, npr. nakon pada
     * kontrolera usred dohvata) stariji od najduljeg dohvata ({@link #TIMEOUT} + 1 h) se brišu. Ne baca.
     */
    static void sweepStaleTempDirs(NodeExecutor ex) {
        try {
            ExecResult r = ex.exec("find /dev/shm /tmp -maxdepth 1 -type d -name 'spaas-restore.*' -mmin +"
                    + (TIMEOUT.toMinutes() + 60) + " -exec rm -rf -- {} +", SHORT_TIMEOUT);
            if (!r.ok()) LOG.debugf("Čišćenje zaostalih vjerodajnica za čitanje: %s", r.stderr().strip());
        } catch (RuntimeException e) {
            LOG.debugf("Čišćenje zaostalih vjerodajnica za čitanje nije uspjelo: %s", e.getMessage());
        }
    }

    /** Vraća null ili poruku greške (bez tajni). */
    private String withTempCreds(NodeExecutor ex, Job job, String svc, String node, String repository,
            java.util.function.Function<String, String> command) {
        record Secrets(byte[] password, byte[] env, List<String> values) {}
        Secrets secrets;
        String name = tempNames.get();
        try {
            NodeTempDir.validate(name);
            Secrets read = RepoLock.run(() -> {
                byte[] pass = git.read(RepoPaths.resticPassword(svc)).orElseThrow(() -> new IllegalStateException(
                        "Servis " + svc + " nema restic lozinku (" + RepoPaths.resticPassword(svc) + ")"));
                byte[] reader = SftpTarget.isSftp(repository) ? null : git.read(RepoPaths.backupReader())
                        .orElseThrow(() -> new IllegalStateException(READER_MISSING));
                return new Secrets(pass, reader, List.of());
            });
            byte[] password = crypto.decrypt(read.password(), identity.get());
            EnvFile reader = read.env() == null ? new EnvFile(List.of())
                    : EnvFile.parse(crypto.decrypt(read.env(), identity.get()));
            List<String> values = new ArrayList<>(reader.entries().stream().map(EnvEntry::value).toList());
            values.add(new String(password, java.nio.charset.StandardCharsets.UTF_8).strip());
            secrets = new Secrets(password, ResticMaintenance.dockerEnvFile(reader), values);
        } catch (RuntimeException e) {
            return e.getMessage();
        }
        String where = "nodeu " + node;
        String error = null;
        sweepStaleTempDirs(ex);
        try {
            String dir = NodeTempDir.create(ex, name, where);
            ex.write(dir + "/env", secrets.env(), "600");
            ex.write(dir + "/pass", secrets.password(), "600");
            ExecResult r = ex.exec(command.apply(dir), TIMEOUT);
            String out = ResticMaintenance.redact((r.stdout().strip() + "\n" + r.stderr().strip()).strip(),
                    secrets.values());
            if (!out.isEmpty()) {
                job.log(out.length() <= MAX_OUTPUT ? out : "…" + out.substring(out.length() - MAX_OUTPUT));
            }
            if (!r.ok()) {
                String[] lines = out.isEmpty() ? new String[] {"izlaz " + r.exitCode()} : out.split("\n");
                error = lines[lines.length - 1].strip();
            }
        } catch (RuntimeException e) {
            error = ResticMaintenance.redact(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    secrets.values());
        } finally {
            NodeTempDir.remove(ex, name, where);
        }
        return error;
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

    /**
     * Post hookovi servisa ({@code backup.post} specifikacije koja vrijedi nakon vraćanja) nakon pokretanja: snimka
     * nastaje nakon pre hookova (npr. uključen način održavanja), pa vraćeni podaci nose to stanje dok ga post hook
     * ne poništi. Pre hookovi se ne izvode. Neuspjeh ruši posao, ali ne vraća sigurnosnu snimku: podaci su vraćeni
     * i servis radi.
     */
    private static void runPostHooks(NodeExecutor ex, Job job, ServiceSpec spec, String targetDir) {
        List<String> post = spec == null || spec.backup() == null || spec.backup().post() == null ? List.of()
                : spec.backup().post();
        for (String h : post) {
            JobStep s = job.step("Post hook: " + h.trim());
            mustInNode(ex, job, s, BackupPlanner.hookShell(targetDir, h), TIMEOUT,
                    "Post hook nije uspio (podaci su vraćeni i servis radi; izvedi ga ručno)");
            s.ok("");
        }
    }

    // ---- pomoćno ----

    /** Skripta u kontejneru spaas-node (alati i /backups), bash. */
    public static ExecResult inNode(NodeExecutor ex, String script, Duration timeout) {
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
