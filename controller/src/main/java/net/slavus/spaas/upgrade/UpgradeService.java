package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupScript;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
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
import net.slavus.spaas.compose.BackupKind;
import net.slavus.spaas.compose.ComposeEdit;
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
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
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
 * Nadogradnja jednog kontejnera na novi tag (spec 12) kao posao: backup prije (u načinu servisa), oznaka za raspored
 * backupa, novi {@code compose.yml} na nodeu, pull (privremeni {@code DOCKER_CONFIG} za privatni registry), pokretanje
 * kontejnera pa ostalih, provjera HTTPS-a i na kraju commit pod {@link RepoLock} s trailerima {@code Spaas-Backup} i
 * {@code Spaas-Upgrade}.
 *
 * <p>Posao drži {@link NodeOps} noda i {@link ServiceBusy} servisa cijelo vrijeme (redoslijed NodeOps → RepoLock;
 * pod RepoLockom se ne čeka na node). Kad pull, pokretanje, zdravlje, HTTPS ili commit ne uspiju, na node se vraća
 * compose iz gita ({@code up -d}, zdravlje); ako ni stari image nije zdrav, a backup prije postoji, vraća se ta snimka
 * (inplace, opseg all) unutar istog posla. Posao tada završava kao {@link Job#ROLLED_BACK}, bez commita nadogradnje.
 */
@ApplicationScoped
public class UpgradeService {

    static final Duration TIMEOUT = Duration.ofMinutes(10);
    static final String NODE_PROJECT = "spaas-node";
    static final String BUSY_REASON = "nadogradnja u tijeku";
    private static final String BACKUP_LABEL = "spaas.backup";
    private static final Logger LOG = Logger.getLogger(UpgradeService.class);

    /** Provjeren zahtjev: servis, kontejner, stari i novi image, compose iz gita i novi compose. */
    private record Target(ClusterState state, ServiceSpec spec, String base, String container, byte[] compose,
            byte[] newCompose, String fromImage, String toImage, ImageRef from, ImageRef to, boolean pgMajor) {}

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
    private final ServiceDeployer deployer;
    private final int httpsAttempts;
    private final Duration httpsDelay;
    private final Map<String, String> active = new ConcurrentHashMap<>();

    @Inject
    public UpgradeService(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            TagCache tags, RegistryCredentials credentials, BackupStatusService backups, BackupInstaller installer,
            RestoreService restore, UpgradeRuns runs) {
        this(git, executors, jobs, nodeOps, busy, tags, credentials, backups, installer, restore, runs,
                new ServiceDeployer(), 5, Duration.ofSeconds(3));
    }

    /** {@code busy} i {@code nodeOps} moraju biti isti kao u ChangeService i watcheru. */
    public UpgradeService(GitStore git, NodeExecutors executors, JobService jobs, NodeOps nodeOps, ServiceBusy busy,
            TagCache tags, RegistryCredentials credentials, BackupStatusService backups, BackupInstaller installer,
            RestoreService restore, UpgradeRuns runs, ServiceDeployer deployer, int httpsAttempts,
            Duration httpsDelay) {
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
        this.deployer = deployer;
        this.httpsAttempts = httpsAttempts;
        this.httpsDelay = httpsDelay;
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
        if (t.pgMajor()) {
            warnings.add(new Violation("PG_MAJOR", t.container(), "Nova glavna verzija Postgresa (" + t.from().tag()
                    + " na " + t.to().tag() + ") traži dump i restore baze; zasad nije podržana kroz nadogradnju."));
        }
        if (backupRunning(svc)) {
            warnings.add(new Violation("BACKUP_RUNNING", null, "Backup servisa " + svc + " upravo radi; nadogradnja"
                    + " čeka da završi (pokušaj ponovno za koju minutu)."));
        }
        if (!backup) {
            warnings.add(new Violation("NO_BACKUP", null, "Bez backupa prije nadogradnje povratak vraća samo stari"
                    + " image: podaci koje novi image promijeni (npr. migracija baze) ostaju promijenjeni."));
        }
        return new UpgradePlan(svc, t.container(), t.fromImage(), t.toImage(), backup, t.pgMajor(), t.pgMajor(),
                steps(t, backup), TextDiff.unified(t.compose(), t.newCompose()), warnings, null);
    }

    private List<String> steps(Target t, boolean backup) {
        String svc = t.spec().name();
        String k = t.container();
        String cmd = "docker compose";
        List<String> s = new ArrayList<>();
        if (backup) {
            s.add("Instalacija trenutne skripte backupa i backup servisa " + svc + " u njegovom načinu (povod"
                    + " nadogradnja)");
        }
        s.add("Oznaka za raspored backupa (" + BackupScript.RESTORE_MARKER + "), da zakazani backup ne krene usred"
                + " nadogradnje");
        s.add("Novi compose.yml na nodeu " + t.spec().node() + ": " + k + " " + t.fromImage() + " na "
                + t.toImage());
        s.add(cmd + " pull " + k + (t.to().registry().equals(ImageRef.DOCKER_HUB) ? ""
                : " (vjerodajnice registryja " + t.to().registry() + " samo za taj pull, ako su spremljene)"));
        s.add(cmd + " up -d " + k + " i čekanje da je spreman");
        s.add(cmd + " up -d za ostale kontejnere i čekanje da su spremni");
        if (t.spec().domain() != null) {
            s.add("Provjera https://" + t.spec().domain() + " s edgea");
        }
        s.add("Commit „" + svc + ": " + k + " " + t.from().tag() + " na " + t.to().tag() + "“"
                + (backup ? " s vezom na snimku" : ""));
        s.add("Ako bilo što od pulla do commita ne uspije: stari compose.yml na nodeu, up -d i provjera zdravlja"
                + (backup ? "; ako ni stari image nije zdrav, vraćanje snimke iz prvog koraka" : "")
                + ", bez commita");
        return s;
    }

    // ---- pokretanje ----

    /**
     * Provjerava zahtjev, zauzima node ({@code claimWaiting}, izvan RepoLocka) i servis te pokreće posao; vraća id
     * posla.
     *
     * @throws ValidationException SERVICE_UNMANAGED, CONTAINER_UNKNOWN, TAG_NOT_OFFERED, COMPOSE_UNSUPPORTED,
     *         BACKUP_RUNNING, PG_MAJOR_UNSUPPORTED
     * @throws ConflictException repo se pomaknuo od {@code expectedHead}
     * @throws ServiceBusyException servis je zauzet drugim poslom
     * @throws net.slavus.spaas.node.NodeBusyException na nodeu radi druga operacija
     */
    public String start(String svc, String container, String tag, boolean backupBefore, String expectedHead,
            String user) {
        Target first = resolve(RepoLock.run(() -> ClusterState.load(git)), svc, container, tag);
        if (first.pgMajor()) {
            throw new ValidationException(List.of(new Violation("PG_MAJOR_UNSUPPORTED", first.container(),
                    "Nova glavna verzija Postgresa (" + first.from().tag() + " na " + first.to().tag() + ") traži"
                            + " dump i restore baze; obična nadogradnja imagea ne bi pokrenula bazu.")));
        }
        refuseWhileBackupRunning(svc);
        String node = first.spec().node();
        nodeOps.claimWaiting(node, "nadogradnja " + svc + " (" + first.container() + ")");
        boolean claimed = false;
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
            refuseWhileBackupRunning(svc);
            String detail = t.container() + ": " + t.from().tag() + " na " + t.to().tag();
            return jobs.start("Nadogradnja " + svc + " (" + detail + ")", user, job -> {
                try {
                    active.put(svc, job.id());
                    runs.start(svc, job.id(), detail);
                    nodeOps.asOwner(node, () -> busy.asOwner(svc, () -> {
                        run(job, t, backupBefore, user);
                        return null;
                    }));
                } finally {
                    try {
                        runs.done(job.id());
                    } catch (RuntimeException e) {
                        LOG.warnf("Zapis kraja nadogradnje %s nije uspio: %s", svc, e.getMessage());
                    }
                    active.remove(svc, job.id());
                    busy.release(svc);
                    nodeOps.release(node);
                }
            });
        } catch (RuntimeException e) {
            if (claimed) busy.release(svc);
            nodeOps.release(node);
            throw e;
        }
    }

    /** Posao nadogradnje koji trenutno radi za servis. */
    public Optional<String> activeJob(String svc) {
        return Optional.ofNullable(active.get(svc));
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
        ComposeEdit edit = ComposeEdit.of(compose);
        if (!edit.setImage(container, toImage) || !edit.matchesModel()) {
            throw invalid("COMPOSE_UNSUPPORTED", container, "Image kontejnera " + container + " nije zapisan u"
                    + " jednom retku (image: …); promijeni ga na kartici Compose");
        }
        String label = cf.labels(container).get(BACKUP_LABEL);
        boolean postgres = label != null ? label.equals(BackupKind.POSTGRES.label())
                : BackupKind.detect(fromImage, !cf.volumes(container).isEmpty()) == BackupKind.POSTGRES;
        Optional<Integer> a = TagScheme.major(from.tag());
        Optional<Integer> b = TagScheme.major(tag);
        boolean pgMajor = postgres && a.isPresent() && b.isPresent() && !a.get().equals(b.get());
        return new Target(state, spec, basePath(node, state.cluster()), container, compose, edit.bytes(), fromImage,
                toImage, from, ImageRef.parse(toImage), pgMajor);
    }

    private static ValidationException invalid(String code, String container, String message) {
        return new ValidationException(List.of(new Violation(code, container, message)));
    }

    private static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    // ---- posao ----

    private void run(Job job, Target t, boolean backupBefore, String user) {
        String svc = t.spec().name();
        String k = t.container();
        String cmd = ComposeCmd.of(t.base(), svc);
        String composePath = t.base() + "/" + svc + "/compose.yml";
        List<String> all = ComposeFile.parse(t.compose()).containers();
        String marker = "/backups/" + svc + "/" + BackupScript.RESTORE_MARKER;
        try (NodeExecutor ex = executors.forNode(t.spec().node())) {
            // 1. backup prije: ništa još nije promijenjeno, pa neuspjeh samo završava posao
            String backupTs = backupBefore ? backupBefore(ex, job, svc, cmd) : null;

            // 2. oznaka: zakazani backup ne kreće usred nadogradnje
            JobStep s = job.step("Oznaka nadogradnje za raspored backupa");
            ExecResult mr = inNode(ex, "mkdir -p -- " + quote("/backups/" + svc) + " && touch -- " + quote(marker));
            if (!mr.ok()) fail(s, "Oznaka nije zapisana: " + tail(mr));
            s.ok(marker);

            boolean nodeChanged = false;
            String commit;
            try {
                // 3.-4. novi compose na nodeu, pull, pokretanje kontejnera
                s = job.step("Novi compose.yml na nodeu");
                nodeChanged = true;
                ex.write(composePath, t.newCompose(), "0644");
                s.ok(k + ": " + t.fromImage() + " na " + t.toImage());

                s = job.step("Dohvat imagea " + t.toImage());
                // insecure (HTTP) registry nikad ne dobiva vjerodajnice, ni preko docker pulla
                String registry = t.to().registry();
                RegistryPull.pull(ex, cmd, k, t.to(),
                        credentials.insecure(registry) ? Optional.empty() : credentials.get(registry), s);

                s = job.step("Pokretanje " + k);
                up(ex, job, s, cmd + " up -d " + quote(k));
                ready(ex, s, cmd, List.of(k));
                s.ok(k + " radi");

                // 5. ostali kontejneri (ovisnosti o novom kontejneru)
                s = job.step("Pokretanje ostalih kontejnera");
                up(ex, job, s, cmd + " up -d");
                ready(ex, s, cmd, all);
                s.ok("svi kontejneri rade");

                // 6. HTTPS
                if (t.spec().domain() != null) {
                    s = job.step("Provjera HTTPS-a");
                    Optional<String> problem = HttpsProbe.check(executors, t.state(), t.spec().domain(),
                            httpsAttempts, httpsDelay);
                    if (problem.isPresent()) fail(s, problem.get());
                    s.ok("https://" + t.spec().domain() + " odgovara");
                }

                // 7. commit pod RepoLockom (vlasnik brava ne čeka sam sebe; na node se ovdje ne čeka)
                s = job.step("Commit");
                JobStep cs = s;
                String ts = backupTs;
                try {
                    commit = RepoLock.run(() -> commit(t, ts, user));
                } catch (RuntimeException e) {
                    fail(cs, "Commit nije uspio: " + message(e));
                    throw e;
                }
                s.ok(commit);
            } catch (RuntimeException e) {
                if (nodeChanged) rollback(ex, job, t, cmd, composePath, all, backupTs, user);
                throw e;
            } finally {
                removeMarker(ex, job, marker);
            }
            job.log("Nadogradnja gotova: " + k + " " + t.fromImage() + " na " + t.toImage() + ", commit " + commit);
        }
        // 8. skripta backupa dobiva novi commit (manifest, imageRefs); izvan RepoLocka, nikad ne baca
        installer.installAfterApply(svc);
    }

    /**
     * Instalira trenutnu skriptu backupa (starija ne prihvaća povod {@code upgrade}) i radi backup u načinu servisa.
     * Ako bilo što ne uspije, servis se pokreće sa starim composeom (koji je još na nodeu) i posao završava.
     */
    private String backupBefore(NodeExecutor ex, Job job, String svc, String cmd) {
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
            ensureRunning(ex, job, cmd);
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

    /** Nakon neuspjelog backupa: {@code up -d} sa starim composeom, da servis ne ostane zaustavljen. Ne baca. */
    private static void ensureRunning(NodeExecutor ex, Job job, String cmd) {
        JobStep s = job.step("Pokretanje servisa nakon neuspjelog backupa");
        try {
            ExecResult r = ex.exec(cmd + " up -d", TIMEOUT);
            if (r.ok()) s.ok("servis radi sa starim imageom"); else s.fail("up -d nije uspio: " + tail(r));
        } catch (RuntimeException e) {
            s.fail("up -d nije uspio: " + message(e));
        }
    }

    /** Commit nadogradnje; zovi pod RepoLockom. Image u gitu promijenjen u međuvremenu je UPGRADE_CONFLICT. */
    private String commit(Target t, String backupTs, String user) {
        String svc = t.spec().name();
        String k = t.container();
        SyncResult sync = git.fetchAndFastForward();
        if (sync.diverged()) {
            throw conflict("lokalna grana se razišla s remoteom");
        }
        String oldHead = git.head();
        ClusterState now = ClusterState.load(git);
        ServiceSpec spec = now.services().get(svc);
        byte[] current = now.compose(svc);
        if (spec == null || !spec.isManaged() || !t.spec().node().equals(spec.node()) || current == null) {
            throw conflict("servis " + svc + " je u gitu u međuvremenu obrisan, premješten ili preuzet");
        }
        ComposeFile cf;
        try {
            cf = ComposeFile.parse(current);
        } catch (RuntimeException e) {
            throw conflict("compose.yml u gitu se više ne može pročitati");
        }
        if (!cf.containers().contains(k) || !t.fromImage().equals(cf.image(k))) {
            throw conflict("image kontejnera " + k + " u gitu je u međuvremenu promijenjen ("
                    + (cf.containers().contains(k) ? cf.image(k) : "kontejner ne postoji") + ")");
        }
        ComposeEdit edit = ComposeEdit.of(current);
        if (!edit.setImage(k, t.toImage()) || !edit.matchesModel()) {
            throw conflict("image kontejnera " + k + " u gitu se više ne može promijeniti");
        }
        Map<String, String> trailers = new LinkedHashMap<>();
        if (backupTs != null) trailers.put(CommitTrailers.BACKUP, backupTs);
        trailers.put(CommitTrailers.UPGRADE, CommitTrailers.upgradeValue(k, t.from().tag(), t.to().tag(), false));
        return CommitPush.run(CommitSource.GUI, git, oldHead, Map.of(RepoPaths.composeYml(svc), edit.bytes()),
                Set.of(), svc + ": " + k + " " + t.from().tag() + " na " + t.to().tag(), user, trailers);
    }

    private static IllegalStateException conflict(String why) {
        return new IllegalStateException("UPGRADE_CONFLICT: " + why + "; nadogradnja se vraća");
    }

    /**
     * Stari compose iz gita na node, {@code up -d}, zdravlje; ako ni stari image nije zdrav, a backup prije postoji,
     * vraćanje te snimke (inplace, all) u istom poslu, kao vlasnik brava. Uspjeh označava posao kao vraćen.
     */
    private void rollback(NodeExecutor ex, Job job, Target t, String cmd, String composePath, List<String> all,
            String backupTs, String user) {
        String svc = t.spec().name();
        JobStep s = job.step("Povratak na " + t.fromImage());
        String problem;
        try {
            ex.write(composePath, t.compose(), "0644");
            ExecResult r = ex.exec(cmd + " up -d", TIMEOUT);
            logOutput(job, r);
            if (!r.ok()) {
                problem = "up -d nije uspio: " + tail(r);
            } else {
                DeployResult d = deployer.waitReady(ex, cmd, all);
                problem = d.ok() ? null : d.error();
            }
        } catch (RuntimeException e) {
            problem = message(e);
        }
        if (problem == null) {
            s.ok("servis radi na " + t.fromImage() + ", bez commita");
            job.rolledBack();
            return;
        }
        s.fail("Stari image nije zdrav: " + problem);
        if (backupTs == null) {
            job.log("Servis " + svc + " ne radi ispravno ni na " + t.fromImage() + ", a backupa prije nadogradnje"
                    + " nema: provjeri kontejnere na nodeu " + t.spec().node() + ".");
            return;
        }
        JobStep r = job.step("Vraćanje snimke " + backupTs);
        try {
            RestorePlan p = restore.plan(svc, backupTs, RestorePlan.ALL, RestorePlan.INPLACE, null);
            restore.run(p, user, job);
            r.ok("servis vraćen na snimku prije nadogradnje");
            job.rolledBack();
        } catch (RuntimeException e) {
            r.fail("Vraćanje snimke nije uspjelo: " + message(e) + "; snimka " + backupTs + " je sačuvana");
        }
    }

    private static void up(NodeExecutor ex, Job job, JobStep s, String command) {
        ExecResult r = ex.exec(command, TIMEOUT);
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
            job.log("Brisanje oznake " + marker + " nije uspjelo: " + message(e));
        }
    }

    /** Skripta u kontejneru {@code spaas-node} (ondje je {@code /backups}). */
    private static ExecResult inNode(NodeExecutor ex, String script) {
        return ex.exec("docker exec " + NODE_PROJECT + " bash -c " + quote(script), Duration.ofMinutes(2));
    }

    private static void fail(JobStep s, String msg) {
        s.fail(msg);
        throw new IllegalStateException(msg);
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
