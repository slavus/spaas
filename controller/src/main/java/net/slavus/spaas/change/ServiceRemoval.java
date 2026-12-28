package net.slavus.spaas.change;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupScript;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.DeletedServices;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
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
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import org.jboss.logging.Logger;

/**
 * Brisanje usklađenog servisa i otpuštanje preuzetog (spec 17, Postavke).
 *
 * <p><b>Brisanje</b> je posao koji cijelo vrijeme drži node servisa ({@link NodeOps}, prije RepoLocka) i servis
 * ({@link ServiceBusy}: spremanje, primjena s remotea, vraćanje i provjera vraćanja se odbijaju ili odgađaju). Redom:
 * <ol>
 *   <li>provjera da su {@code _data} i {@code /backups} na istom datotečnom sustavu (inače se ne premješta nego bi se
 *       kopiralo, pa se brisanje odbija prije ičega) i oznaka {@value BackupScript#RESTORE_MARKER} (raspored backupa
 *       do kraja posla ne radi snimke)</li>
 *   <li>instalacija trenutne skripte backupa i završni backup (full-stop) s oznakom čuvanja
 *       ({@link BackupScript#KEEP_UNTIL_FILE}, danas + {@value BackupScript#FINAL_KEEP_DAYS} dana); bez uspješne i
 *       označene snimke posao staje i ništa nije promijenjeno</li>
 *   <li>{@code docker compose down} bez {@code -v}</li>
 *   <li>jedan commit: {@code services/<svc>/} i ruta iz Caddyfilea; restic lozinka ostaje u gitu (završna snimka
 *       mora ostati čitljiva)</li>
 *   <li>Caddy reload i vlasnici domena</li>
 *   <li>{@code _data} se premješta ({@code mv}, nikad kopija ni brisanje) u
 *       {@code /backups/<svc>/final-<snimka>-data/}; uklanjaju se samo spaasove datoteke servisa (compose.yml,
 *       app.yml, .env)</li>
 *   <li>s noda se miču skripta backupa, redak crontaba i restic lozinka servisa</li>
 * </ol>
 * {@code _data} koji je simbolička poveznica se odbija u prvom koraku. Ako {@code down} ili commit ne uspiju, servis se
 * ponovno pokreće ({@code up -d}). Nakon commita servis se zapisuje u {@link DeletedServices} (održavanje restica i
 * trajno brisanje nakon isteka čuvanja), a svaki daljnji korak ima vlastiti try/catch: neuspjeh (i prekinuta SSH veza)
 * ne preskače ostale, a posao završava neuspjehom s popisom onoga što je ostalo.
 *
 * <p><b>Otpuštanje</b> vrijedi samo za preuzeti servis koji nije usklađen: commit briše {@code services/<svc>/} (s
 * kopijama izvornih datoteka), a na nodeu se ništa ne dira, pa izvorni projekt radi dalje.
 */
@ApplicationScoped
public class ServiceRemoval {

    static final String AUDIT_DELETED = "servis obrisan";
    static final String AUDIT_RELEASED = "servis otpušten";
    static final String BACKUPS = "/backups";
    static final int DIFFERENT_FS_EXIT = 3;
    static final int SYMLINK_EXIT = 5;
    static final Duration SHORT_TIMEOUT = Duration.ofMinutes(2);
    static final Duration DOWN_TIMEOUT = Duration.ofMinutes(10);
    static final Duration MOVE_TIMEOUT = Duration.ofMinutes(10);
    static final int MAX_OUTPUT = 2000;

    private static final Logger LOG = Logger.getLogger(ServiceRemoval.class);
    private static final DateTimeFormatter SNAP_DIR = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final BackupStatusService backups;
    private final BackupInstaller installer;
    private final ApplyState applyState;
    private final ServiceBusy busy;
    private final NodeOps nodeOps;
    private final Audit audit;
    private final CaddyApplier caddy;
    private final DeletedServices deleted;
    private final Supplier<Instant> now;

    /** Isporuka certifikata (null u testovima koji je ne trebaju). */
    @Inject
    net.slavus.spaas.tls.CertDeliveryService certs;

    /** Javni ključ kontrolera za skriptu edgea kad brisanje mijenja L4 portove ({@code l4Allow}). */
    private Supplier<String> controlKey = () -> "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJzZXN0ZXN0ZXN0ZXN0ZXN0ZXN0"
            + "ZXN0ZXN0ZXN0ZXN0 " + net.slavus.spaas.provision.ClusterKeys.CONTROL;

    @Inject
    public ServiceRemoval(GitStore git, NodeExecutors executors, JobService jobs, BackupStatusService backups,
            BackupInstaller installer, ApplyState applyState, ServiceBusy busy, NodeOps nodeOps, Audit audit,
            DeletedServices deleted,
            @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, backups, installer, applyState, busy, nodeOps, audit, new CaddyApplier(nodeOps),
                deleted,
                Instant::now);
        this.controlKey = () -> net.slavus.spaas.node.SshKeys.publicOpenSsh(java.nio.file.Path.of(keysDir,
                "id_ed25519")) + " " + net.slavus.spaas.provision.ClusterKeys.CONTROL;
    }

    /** {@code busy} i {@code nodeOps} moraju biti isti kao u {@link ChangeService}, watcheru i vraćanju backupa. */
    public ServiceRemoval(GitStore git, NodeExecutors executors, JobService jobs, BackupStatusService backups,
            BackupInstaller installer, ApplyState applyState, ServiceBusy busy, NodeOps nodeOps, Audit audit,
            CaddyApplier caddy, DeletedServices deleted, Supplier<Instant> now) {
        this.deleted = deleted;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.backups = backups;
        this.installer = installer;
        this.applyState = applyState;
        this.busy = busy;
        this.nodeOps = nodeOps;
        this.audit = audit;
        this.caddy = caddy;
        this.now = now;
    }

    // ---- brisanje ----

    /**
     * Provjerava potvrdu i servis, zauzima node i servis te pokreće posao brisanja; vraća id posla.
     *
     * @throws ValidationException CONFIRM_MISMATCH ({@code confirmName} nije točno ime servisa), SERVICE_UNMANAGED
     * @throws ServiceNotFoundException servis ne postoji
     * @throws ServiceBusyException servis je zauzet (npr. vraćanje backupa)
     * @throws net.slavus.spaas.node.NodeBusyException na nodeu radi druga operacija
     */
    public String delete(String svc, String confirmName, String user) {
        ServiceName.validate(svc);
        if (!svc.equals(confirmName)) {
            throw new ValidationException(List.of(new Violation("CONFIRM_MISMATCH", null,
                    "Za brisanje upiši točno ime servisa (" + svc + ")")));
        }
        ServiceSpec spec = RepoLock.run(() -> ClusterState.load(git)).services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (!spec.isManaged()) {
            throw new ValidationException(List.of(new Violation("SERVICE_UNMANAGED", null,
                    spec.adoption().state() == ServiceSpec.Adoption.State.CONVERTING
                            ? "Servis " + svc + " se upravo usklađuje; obrisati se može tek kad je usklađen."
                            : "Preuzeti servis koji nije usklađen ne briše se nego otpušta: miče se iz gita, a"
                                    + " izvorni projekt radi dalje.")));
        }
        // prije završnog backupa i zaustavljanja: brisanje koje bi se pri commitu odbilo ne smije ni krenuti
        RepoLock.run(() -> without(ClusterState.load(git), svc));
        busy.checkFree(svc);
        String node = spec.node();
        nodeOps.claimWaiting(node, "brisanje servisa " + svc);
        boolean claimed = false;
        try {
            if (!busy.claim(svc, "brisanje servisa u tijeku")) {
                throw new ServiceBusyException(svc, busy.reason(svc).orElse("zauzet"));
            }
            claimed = true;
            return jobs.start("Brisanje servisa " + svc, user, svc, job -> {
                try {
                    nodeOps.asOwner(node, () -> run(job, svc, user));
                } finally {
                    busy.release(svc);
                    nodeOps.release(node);
                }
            });
        } catch (RuntimeException e) {
            if (claimed) {
                busy.release(svc);
            }
            nodeOps.release(node);
            throw e;
        }
    }

    /** Ishod commita brisanja (pod RepoLockom). */
    private record Removal(String commit, byte[] caddyfile, List<ServiceSpec> routable,
            List<net.slavus.spaas.routes.ExternalRoute> routes, ClusterState state) {}

    private void run(Job job, String svc, String user) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(svc);
        if (spec == null || !spec.isManaged()) {
            throw new IllegalStateException("Servis " + svc + " više ne postoji u repou ili nije usklađen");
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + spec.node());
        }
        String base = basePath(node, state.cluster());
        String svcDir = base + "/" + svc;
        String data = svcDir + "/_data";
        String backupsDir = BACKUPS + "/" + svc;
        String marker = backupsDir + "/" + BackupScript.RESTORE_MARKER;
        String cmd = ComposeCmd.forService(base, spec);
        LocalDate keepUntil = LocalDate.ofInstant(now.get(), ZoneOffset.UTC).plusDays(BackupScript.FINAL_KEEP_DAYS);
        String keepUntilTag = keepUntil.format(DateTimeFormatter.BASIC_ISO_DATE);
        boolean markerWritten = false;
        boolean stopped = false;
        boolean committed = false;
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            try {
                // 1. podaci se premještaju, nikad kopiraju; oznaka zaustavlja raspored backupa do kraja posla
                JobStep s = job.step("Provjera prije brisanja");
                ExecResult r = ex.exec(sameFilesystem(data, backupsDir), SHORT_TIMEOUT);
                if (r.exitCode() == SYMLINK_EXIT) {
                    fail(s, data + " je simbolička poveznica: premjestila bi se samo poveznica, a podaci ostali na"
                            + " cilju poveznice. Zamijeni poveznicu stvarnim direktorijem (ili premjesti podatke ručno)"
                            + " pa ponovi brisanje.");
                }
                if (r.exitCode() == DIFFERENT_FS_EXIT) {
                    fail(s, "_data servisa (" + data + ") i " + BACKUPS + " su na različitim datotečnim sustavima, pa"
                            + " bi se podaci kopirali umjesto premjestili. Premjesti " + data + " ručno ili postavi "
                            + BACKUPS + " na isti datotečni sustav pa ponovi brisanje.");
                }
                must(s, r, "Provjera datotečnih sustava nije uspjela");
                markerWritten = true;
                must(s, ex.exec("mkdir -p -- " + quote(backupsDir) + " && touch -- " + quote(marker), SHORT_TIMEOUT),
                        "Oznaka za raspored backupa nije zapisana");
                s.ok("_data i " + BACKUPS + " na istom datotečnom sustavu");

                // 2. trenutna skripta (zna označiti završnu snimku) i završni backup
                s = job.step("Instalacija trenutne skripte backupa");
                installer.installService(svc);
                String installError = installer.errors().get(svc);
                if (installError == null) {
                    s.ok("");
                } else {
                    job.log("Upozorenje: " + installError);
                    s.ok("s upozorenjem; odlučuje oznaka završne snimke");
                }
                String ts;
                try {
                    ts = backups.runFinal(ex, job, svc, keepUntilTag);
                } finally {
                    syncBackups(svc);
                }
                s = job.step("Provjera oznake završne snimke");
                String snapDir = backupsDir + "/" + SNAP_DIR.format(Instant.parse(ts));
                String mark = ex.read(snapDir + "/" + BackupScript.KEEP_UNTIL_FILE)
                        .map(b -> new String(b, StandardCharsets.UTF_8).strip()).orElse(null);
                if (!keepUntilTag.equals(mark)) {
                    fail(s, "Završna snimka " + ts + " nema oznaku " + BackupScript.KEEP_UNTIL_FILE + " (" + keepUntilTag
                            + "); skripta backupa na nodeu je možda stara. Pokreni instalaciju backupa na nodeu pa"
                            + " ponovi brisanje.");
                }
                s.ok("snimka " + ts + " čuva se do " + keepUntil);

                // 3. kontejneri (volumeni ostaju)
                s = job.step("Zaustavljanje i uklanjanje kontejnera (docker compose down, bez -v)");
                touch(ex, marker);
                stopped = true;
                must(s, ex.exec(cmd + " down", DOWN_TIMEOUT), "docker compose down nije uspio");
                s.ok("");

                // 4. git
                s = job.step("Commit: brisanje services/" + svc + "/ i rute iz Caddyfilea");
                Removal removal = RepoLock.run(() -> commitRemoval(svc, ts, keepUntil, user));
                committed = true;
                s.ok("commit " + removal.commit().substring(0, Math.min(7, removal.commit().length())));
                audit.record(user, AUDIT_DELETED, svc);

                // nakon commita servis više nije u gitu: svaki korak radi i kad prethodni ne uspije (npr. SSH veza
                // pukne), a što ostaje za ručno ide na kraj posla
                List<String> remaining = new ArrayList<>();
                String target = backupsDir + "/final-" + SNAP_DIR.format(Instant.parse(ts)) + "-data";
                afterCommit(job, "Evidencija završne snimke (čuva se do " + keepUntil + ")", remaining,
                        "evidencija obrisanog servisa za održavanje i trajno brisanje backupa", () -> {
                            applyState.removePending(svc);
                            applyState.clearCommitOnly(svc);
                            applyState.forgetPostInstall(svc);
                            deleted.record(new DeletedServices.Entry(svc, spec.node(),
                                    repository(removal.state().cluster(), svc), ts, keepUntil,
                                    now.get().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()));
                            return "";
                        });

                // certifikati (spaas.tls.*) servisa: direktorij na nodeu i stanje isporuke; ime ostaje u Caddyju dok
                // ga traži drugi servis
                if (certs != null) {
                    afterCommit(job, "Brisanje isporučenih certifikata", remaining,
                            "direktorij " + svcDir + "/_data/certs na nodeu " + spec.node(), () -> {
                                certs.onRemoved(svc, spec.node(), base);
                                return "";
                            });
                }

                // Caddy (neuspjeh ponavlja watcher)
                afterCommit(job, "Caddy reload", remaining, "Caddy ruta (primjena se ponavlja automatski)", () -> {
                    String caddyError = applyCaddy(removal);
                    if (caddyError != null) {
                        applyState.setCaddyPending(true);
                        throw new IllegalStateException(caddyError + "; primjena Caddyfilea se ponavlja automatski");
                    }
                    applyState.caddyApplied(ChangeChecks.routeOwners(removal.routable(), removal.routes()));
                    return "";
                });

                // vatrozid edgea (L4 portovi servisa), nakon Caddyja; neuspjeh ostaje na čekanju za watcher
                if (applyState.edgeFirewallPending() && !applyState.caddyPending()) {
                    afterCommit(job, "Vatrozid gatewaya (L4 portovi)", remaining, "vatrozid gatewaya (čeka)", () -> {
                        String edgeName = removal.state().cluster().edgeNode();
                        String err = nodeOps.hold(edgeName, "vatrozid gatewaya (L4 portovi)", () -> {
                            try (NodeExecutor edgeEx = executors.forNode(edgeName)) {
                                return net.slavus.spaas.caddy.EdgeFirewall.applyPending(git, edgeEx, edgeName);
                            }
                        });
                        if (err != null) throw new IllegalStateException(err);
                        applyState.setEdgeFirewallPending(false);
                        return "";
                    });
                }

                // podaci: mv, nikad brisanje
                boolean moved = afterCommit(job, "Premještanje _data u " + target, remaining,
                        data + " (nije premješten u " + target + ")", () -> {
                            touch(ex, marker);
                            ExecResult m = ex.exec(moveData(data, backupsDir, target), MOVE_TIMEOUT);
                            if (!m.ok()) {
                                throw new IllegalStateException("_data nije premješten i ostaje u " + data + ": "
                                        + output(m));
                            }
                            return m.stdout().strip();
                        });
                if (moved) {
                    afterCommit(job, "Uklanjanje datoteka servisa (compose.yml, app.yml, .env)", remaining,
                            svcDir + "/{compose.yml,app.yml,.env}", () -> {
                                removeServiceFiles(ex, svcDir);
                                return "";
                            });
                }

                // backup servisa na nodeu (vlastita veza)
                afterCommit(job, "Uklanjanje skripte backupa, retka crontaba i restic lozinke s noda", remaining,
                        "skripta backupa, redak crontaba i restic lozinka servisa na nodeu " + spec.node(), () -> {
                            installer.uninstallService(spec.node(), svc);
                            return "snimke u " + backupsDir + " ostaju";
                        });

                if (remaining.isEmpty()) {
                    job.log("Servis " + svc + " obrisan. Završna snimka " + ts + " čuva se do " + keepUntil
                            + "; podaci su u " + target + ".");
                } else {
                    job.log("Servis " + svc + " je obrisan iz gita, ali nije sve počišćeno. Ostalo je: "
                            + String.join("; ", remaining) + ". Završna snimka " + ts + " čuva se do " + keepUntil
                            + ".");
                }
            } catch (RuntimeException e) {
                if (!stopped) {
                    job.log("Brisanje prekinuto prije zaustavljanja servisa: ništa nije obrisano.");
                } else if (!committed) {
                    restart(ex, job, cmd);
                }
                throw e;
            } finally {
                if (markerWritten) {
                    try {
                        ExecResult r = ex.exec("rm -f -- " + quote(marker), SHORT_TIMEOUT);
                        if (!r.ok()) {
                            job.log("Oznaka " + marker + " nije obrisana: " + output(r));
                        }
                    } catch (RuntimeException e) {
                        // zastarjelu oznaku (starija od 12 h) skripta backupa ionako zanemaruje
                        job.log("Oznaka " + marker + " nije obrisana: " + message(e));
                    }
                }
            }
        }
    }

    /**
     * Izlazi s {@value #DIFFERENT_FS_EXIT} kad {@code _data} postoji, a nije na istom uređaju kao {@code /backups}
     * (rename između njih ne radi i {@code mv} bi kopirao). Stvara {@code /backups/<svc>}.
     */
    static String sameFilesystem(String data, String backupsDir) {
        return "if [ -L " + quote(data) + " ]; then echo SYMLINK; exit " + SYMLINK_EXIT + "; fi; "
                + "mkdir -p -- " + quote(backupsDir) + " && if [ -e " + quote(data) + " ] && [ \"$(stat -c %d -- "
                + quote(data) + ")\" != \"$(stat -c %d -- " + quote(backupsDir) + ")\" ]; then echo DIFFERENT_FS;"
                + " exit " + DIFFERENT_FS_EXIT + "; fi";
    }

    /** {@code mv -T}, uz ponovnu provjeru uređaja; nepostojeći {@code _data} nije greška, postojeći cilj jest. */
    static String moveData(String data, String backupsDir, String target) {
        return "if [ -L " + quote(data) + " ]; then echo '_data je simbolička poveznica' >&2; exit " + SYMLINK_EXIT
                + "; fi; "
                + "if [ ! -e " + quote(data) + " ]; then echo 'nema _data'; exit 0; fi; "
                + "if [ -e " + quote(target) + " ]; then echo 'cilj već postoji: " + target + "' >&2; exit 4; fi; "
                + "if [ \"$(stat -c %d -- " + quote(data) + ")\" != \"$(stat -c %d -- " + quote(backupsDir) + ")\" ];"
                + " then echo 'različiti datotečni sustavi' >&2; exit " + DIFFERENT_FS_EXIT + "; fi; "
                + "mv -T -- " + quote(data) + " " + quote(target) + " && echo " + quote(target);
    }

    /** Samo datoteke koje je zapisao spaas (konfiguracija je u gitu i u završnoj snimci); prazan direktorij nestaje. */
    private static void removeServiceFiles(NodeExecutor ex, String svcDir) {
        ExecResult r = ex.exec("rm -f -- " + quote(svcDir + "/compose.yml") + " " + quote(svcDir + "/app.yml") + " "
                + quote(svcDir + "/.env") + " && { rmdir -- " + quote(svcDir) + " 2>/dev/null || true; }", SHORT_TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Datoteke servisa u " + svcDir + " nisu uklonjene: " + output(r));
        }
    }

    /**
     * Korak nakon commita u vlastitom koraku posla: iznimka (i prekinuta SSH veza) ne prekida ostale korake, nego
     * dodaje {@code leftover} u popis onoga što ostaje za ručno. Vraća je li korak uspio.
     */
    private static boolean afterCommit(Job job, String name, List<String> remaining, String leftover,
            Supplier<String> body) {
        JobStep s = job.step(name);
        try {
            s.ok(body.get());
            return true;
        } catch (RuntimeException e) {
            s.fail(message(e));
            remaining.add(leftover);
            return false;
        }
    }

    /** Restic repozitorij servisa pod trenutnim ciljem ili null bez offsite cilja. */
    private static String repository(ClusterConfig c, String svc) {
        ClusterConfig.BackupTarget t = c.backup();
        return t == null || t.url() == null || t.url().isBlank() ? null
                : t.url().replaceAll("/+$", "") + "/spaas/" + svc;
    }

    /** Servisi i rute Caddyfilea bez servisa {@code svc}, uz Caddyfile repoa. */
    private record Without(byte[] existing, List<ServiceSpec> routable,
            List<net.slavus.spaas.routes.ExternalRoute> routes) {}

    /**
     * Iscrtavanje bez servisa {@code svc}, uz provjere prije brisanja: ručni dio Caddyfilea se mora moći raščlaniti, a
     * L4 slušatelj drugog vlasnika ne smije nestati ({@link net.slavus.spaas.caddy.L4ListenerGuard}, npr. terminate sa
     * SNI-jem domene ovog servisa). Zovi unutar RepoLocka.
     *
     * @throws ValidationException {@code CADDYFILE_MANUAL_INVALID} ili {@code L4_LISTENER_LOST}
     */
    private Without without(ClusterState state, String svc) {
        Map<String, ServiceSpec> services = new HashMap<>(state.services());
        services.remove(svc);
        byte[] existing = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
        ChangeChecks.requireManualParsable(existing);
        Map<String, String> excluded = new HashMap<>();
        List<ServiceSpec> routable = ChangeChecks.renderable(state, services, state::compose,
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of()), excluded, existing);
        var routes = ChangeChecks.renderableRoutes(state, routable, existing, applyState.domainOwners(), excluded);
        net.slavus.spaas.caddy.L4ListenerGuard.check(
                net.slavus.spaas.caddy.L4ListenerGuard.current(state, existing, applyState.domainOwners()),
                net.slavus.spaas.caddy.L4ListenerGuard.of(state, routable, routes, existing, excluded), Set.of(svc));
        return new Without(existing, routable, routes);
    }

    private Removal commitRemoval(String svc, String ts, LocalDate keepUntil, String user) {
        SyncResult sync = git.fetchAndFastForward();
        if (sync.diverged()) {
            SyncResult reset = git.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
            audit.record(user, ChangeService.AUDIT_DISCARDED, reset.oldHead());
        }
        String oldHead = git.head();
        ClusterState state = ClusterState.load(git);
        if (!state.services().containsKey(svc)) {
            throw new IllegalStateException("Servis " + svc + " više nije u repou");
        }
        Without without = without(state, svc);
        byte[] existing = without.existing();
        List<ServiceSpec> routable = without.routable();
        var routes = without.routes();
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(), existing,
                state::compose);
        Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
        writes.put(RepoPaths.caddyfile(state.cluster()), caddyfile);
        // L4 portovi servisa se zatvaraju u istom commitu (l4Allow i skripta edgea)
        var fw = net.slavus.spaas.caddy.EdgeFirewall.plan(git, state, existing, caddyfile,
                () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes);
        String commit = CommitPush.run(git, oldHead, writes,
                Set.of(RepoPaths.serviceDir(svc)), svc + ": obrisan (završni backup " + ts + " čuva se do " + keepUntil
                        + ")", user);
        if (fw.changed()) applyState.setEdgeFirewallPending(true);
        return new Removal(commit, caddyfile, routable, routes, state);
    }

    /** Null kad je Caddyfile primijenjen, inače poruka. */
    private String applyCaddy(Removal r) {
        ClusterConfig c = r.state().cluster();
        NodeConfig edge = r.state().nodes().get(c.edgeNode());
        if (edge == null) {
            return "Gateway ne postoji u nodes/: " + c.edgeNode();
        }
        try (NodeExecutor ex = executors.forNode(c.edgeNode())) {
            DeployResult d = caddy.apply(ex, edge.name(), edge.basePath(), c.caddyTarget(), r.caddyfile(),
                    r.state().caddyConfFiles(), true);
            if (d.ok()) applyState.setCaddyAppliedSha(d.applied());
            return d.ok() ? null : d.error();
        } catch (RuntimeException e) {
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + message(e);
        }
    }

    /** Down ili commit nisu uspjeli: servis ostaje u gitu, pa se ponovno pokreće. */
    private static void restart(NodeExecutor ex, Job job, String cmd) {
        try {
            ExecResult r = ex.exec(cmd + " up -d", DOWN_TIMEOUT);
            job.log(r.ok() ? "Servis je ponovno pokrenut (docker compose up -d); ostaje u gitu."
                    : "Ponovno pokretanje servisa nije uspjelo: " + output(r));
        } catch (RuntimeException e) {
            job.log("Ponovno pokretanje servisa nije uspjelo: " + message(e));
        }
    }

    private void syncBackups(String svc) {
        try {
            backups.sync(svc);
        } catch (RuntimeException e) {
            LOG.warn("Sinkronizacija stanja backupa nakon završne snimke nije uspjela", e);
        }
    }

    private static void touch(NodeExecutor ex, String marker) {
        ex.exec("touch -- " + quote(marker), SHORT_TIMEOUT);
    }

    private static void must(JobStep s, ExecResult r, String what) {
        if (!r.ok()) {
            fail(s, what + ": " + output(r));
        }
    }

    private static void fail(JobStep s, String message) {
        s.fail(message);
        throw new IllegalStateException(message);
    }

    private static String output(ExecResult r) {
        String out = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        if (out.isEmpty()) {
            out = "izlaz " + r.exitCode();
        }
        return out.length() <= MAX_OUTPUT ? out : "…" + out.substring(out.length() - MAX_OUTPUT);
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }

    static String basePath(NodeConfig node, ClusterConfig c) {
        return node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
    }

    // ---- otpuštanje ----

    /**
     * Preuzeti servis koji nije usklađen izlazi iz gita (commit briše {@code services/<svc>/}); na nodeu se ništa ne
     * dira, pa izvorni projekt radi dalje. Vraća commit.
     *
     * @throws ValidationException SERVICE_MANAGED (usklađeni se briše), SERVICE_CONVERTING
     * @throws ServiceNotFoundException servis ne postoji
     */
    public String release(String svc, String user) {
        ServiceName.validate(svc);
        return RepoLock.run(() -> {
            SyncResult sync = git.fetchAndFastForward();
            if (sync.diverged()) {
                SyncResult reset = git.resetToRemote();
                audit.record(user, ChangeService.AUDIT_DISCARDED, reset.oldHead());
            }
            String oldHead = git.head();
            ServiceSpec spec = ClusterState.load(git).services().get(svc);
            if (spec == null) {
                throw new ServiceNotFoundException(svc);
            }
            if (spec.adoption() == null || spec.adoption().state() == ServiceSpec.Adoption.State.MANAGED) {
                throw new ValidationException(List.of(new Violation("SERVICE_MANAGED", null,
                        "Otpustiti se može samo preuzeti servis koji nije usklađen. Usklađeni servis se briše u"
                                + " Postavkama (sa završnim backupom).")));
            }
            if (spec.adoption().state() == ServiceSpec.Adoption.State.CONVERTING) {
                throw new ValidationException(List.of(new Violation("SERVICE_CONVERTING", null,
                        "Servis " + svc + " se upravo usklađuje; otpustiti se može tek kad se usklađivanje vrati.")));
            }
            busy.checkFree(svc);
            String commit = CommitPush.run(git, oldHead, Map.of(), Set.of(RepoPaths.serviceDir(svc)),
                    svc + ": otpušten (izvorni projekt " + spec.adoption().project() + " radi dalje)", user);
            applyState.removePending(svc);
            audit.record(user, AUDIT_RELEASED, svc);
            return commit;
        });
    }
}
