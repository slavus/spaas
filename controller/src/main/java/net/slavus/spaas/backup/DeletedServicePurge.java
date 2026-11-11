package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;

/**
 * Obrisani servisi na stranici Backupi i trajno brisanje njihovog backupa nakon isteka čuvanja završne snimke
 * ({@link DeletedServices}).
 *
 * <p>Trajno brisanje je posao koji drži node obrisanog servisa ({@link NodeOps}) i radi redom: sve snimke iz restic
 * repozitorija ({@link ResticMaintenance#forgetAll}), lokalne snimke {@code /backups/<svc>/<TS>/} (i
 * {@code final-*-data/} samo uz izričit {@code includeData} s vlastitom potvrdom), pa commit koji briše
 * {@code secrets/restic/<svc>.age}. Lozinka se briše tek kad su offsite snimke obrisane (inače bi ostale nečitljive),
 * a redak tek kad je sve uspjelo.
 */
@ApplicationScoped
public class DeletedServicePurge {

    static final String AUDIT_PURGED = "backup obrisanog servisa trajno obrisan";
    static final Duration TIMEOUT = Duration.ofMinutes(30);

    /** Redak za GUI; {@code purgeable}: čuvanje je isteklo. */
    public record View(String service, String node, String repository, String finalTs, LocalDate keepUntil,
            boolean purgeable) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final ResticMaintenance restic;
    private final DeletedServices deleted;
    private final NodeOps nodeOps;
    private final Audit audit;
    private final Supplier<Instant> now;
    private final ServiceBusy busy;

    @Inject
    public DeletedServicePurge(GitStore git, NodeExecutors executors, JobService jobs, ResticMaintenance restic,
            DeletedServices deleted, NodeOps nodeOps, Audit audit, ServiceBusy busy) {
        this(git, executors, jobs, restic, deleted, nodeOps, audit, Instant::now, busy);
    }

    public DeletedServicePurge(GitStore git, NodeExecutors executors, JobService jobs, ResticMaintenance restic,
            DeletedServices deleted, NodeOps nodeOps, Audit audit, Supplier<Instant> now) {
        this(git, executors, jobs, restic, deleted, nodeOps, audit, now, new ServiceBusy());
    }

    /**
     * {@code busy}: ime servisa je zauzeto za vrijeme trajnog brisanja, pa novi servis istog imena (koji bi dijelio
     * restic repozitorij i lozinku) ne može nastati dok posao radi ({@code ChangeService} ga odbija, 409).
     */
    public DeletedServicePurge(GitStore git, NodeExecutors executors, JobService jobs, ResticMaintenance restic,
            DeletedServices deleted, NodeOps nodeOps, Audit audit, Supplier<Instant> now, ServiceBusy busy) {
        this.busy = busy;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.restic = restic;
        this.deleted = deleted;
        this.nodeOps = nodeOps;
        this.audit = audit;
        this.now = now;
    }

    private LocalDate today() {
        return LocalDate.ofInstant(now.get(), ZoneOffset.UTC);
    }

    private Set<String> liveServices() {
        return RepoLock.run(() -> ClusterState.load(git)).services().keySet();
    }

    /** Obrisani servisi (bez onih čije ime opet postoji u gitu), s time jesu li spremni za trajno brisanje. */
    public List<View> list() {
        LocalDate today = today();
        return deleted.list(liveServices()).stream().map(e -> new View(e.service(), e.node(), e.repository(),
                e.finalTs(), e.keepUntil(), e.expired(today))).toList();
    }

    /**
     * Pokreće trajno brisanje kao posao; vraća id posla.
     *
     * @throws ValidationException CONFIRM_MISMATCH, CONFIRM_DATA_MISMATCH ({@code includeData} bez upisa imena i za
     *     podatke), PURGE_TOO_EARLY (čuvanje još traje)
     * @throws ServiceNotFoundException nema obrisanog servisa tog imena (ili ponovno postoji u gitu)
     */
    public String purge(String svc, String confirmName, boolean includeData, String confirmData, String user) {
        ServiceName.validate(svc);
        DeletedServices.Entry e = deleted.list(liveServices()).stream().filter(d -> d.service().equals(svc))
                .findFirst().orElseThrow(() -> new ServiceNotFoundException(svc));
        if (!svc.equals(confirmName)) {
            throw new ValidationException(List.of(new Violation("CONFIRM_MISMATCH", null,
                    "Za trajno brisanje upiši točno ime servisa (" + svc + ")")));
        }
        if (includeData && !svc.equals(confirmData)) {
            throw new ValidationException(List.of(new Violation("CONFIRM_DATA_MISMATCH", null,
                    "Za brisanje i premještenih podataka (final-*-data) ime servisa upiši i u polje za podatke")));
        }
        if (!e.expired(today())) {
            throw new ValidationException(List.of(new Violation("PURGE_TOO_EARLY", null,
                    "Završna snimka servisa " + svc + " čuva se do " + e.keepUntil() + "; trajno brisanje je moguće"
                            + " od sljedećeg dana.")));
        }
        String reason = "trajno brisanje backupa " + svc;
        if (!busy.claim(svc, reason)) {
            throw new ServiceBusyException(svc, busy.reason(svc).orElse(reason));
        }
        boolean started = false;
        try {
            // nakon zauzimanja imena (pod RepoLockom): stvaranje istog imena je ili već commitano ili će biti odbijeno
            if (liveServices().contains(svc)) {
                throw new ServiceNotFoundException(svc);
            }
            nodeOps.claimWaiting(e.node(), reason);
            try {
                String id = jobs.start("Trajno brisanje backupa servisa " + svc, user, svc, job -> {
                    try {
                        nodeOps.asOwner(e.node(), () -> run(job, e, includeData, user));
                    } finally {
                        nodeOps.release(e.node());
                        busy.release(svc);
                    }
                });
                started = true;
                return id;
            } catch (RuntimeException ex) {
                nodeOps.release(e.node());
                throw ex;
            }
        } finally {
            if (!started) busy.release(svc);
        }
    }

    private void run(Job job, DeletedServices.Entry e, boolean includeData, String user) {
        String svc = e.service();
        boolean ok = true;

        // prethodni pokušaj je već obrisao lozinku (commit trajnog brisanja), a nije završio npr. zbog noda
        String purgeCommit = RepoLock.run(() -> git.read(RepoPaths.resticPassword(svc)).isPresent() ? null
                : previousPurgeCommit(svc));
        boolean nodeGone = RepoLock.run(() -> !ClusterState.load(git).nodes().containsKey(e.node()));

        // 1. offsite snimke; bez njihova brisanja lozinka ostaje
        JobStep s = job.step(e.repository() == null ? "Offsite repozitorij (nema)"
                : "Brisanje svih snimki iz " + e.repository());
        boolean offsiteGone;
        if (e.repository() == null) {
            s.ok("servis nije imao offsite cilj");
            offsiteGone = true;
        } else if (purgeCommit != null) {
            s.ok("već obrisane: lozinku je obrisao commit " + shortId(purgeCommit) + " prethodnog trajnog brisanja");
            offsiteGone = true;
        } else {
            try {
                int n = restic.forgetAll(svc, e.repository(), job);
                s.ok(n + " snimki obrisano");
                offsiteGone = true;
            } catch (RuntimeException ex) {
                s.fail(message(ex));
                offsiteGone = false;
                ok = false;
            }
        }

        // 2. lokalne snimke na nodeu
        s = job.step(includeData ? "Brisanje lokalnih snimki i premještenih podataka u /backups/" + svc
                : "Brisanje lokalnih snimki u /backups/" + svc + " (final-*-data ostaje)");
        if (nodeGone) {
            // node je napustio klaster: do njegovog diska kontroler više ne dolazi
            s.ok("preskočeno: node " + e.node() + " više nije u klasteru; lokalne snimke na njemu nisu dostupne");
        } else {
            try (NodeExecutor ex = executors.forNode(e.node())) {
                ExecResult r = ex.exec(localPurge(svc, includeData), TIMEOUT);
                if (r.ok()) {
                    s.ok("");
                } else {
                    s.fail((r.stderr().isBlank() ? r.stdout() : r.stderr()).strip());
                    ok = false;
                }
            } catch (RuntimeException ex) {
                s.fail(message(ex));
                ok = false;
            }
        }

        // 3. lozinka repozitorija iz gita
        s = job.step("Commit: brisanje " + RepoPaths.resticPassword(svc));
        if (!offsiteGone) {
            s.fail("preskočeno: offsite snimke nisu obrisane, bez lozinke bi ostale nečitljive");
            ok = false;
        } else if (purgeCommit != null) {
            s.ok("već obrisana commitom " + shortId(purgeCommit));
        } else {
            try {
                String commit = RepoLock.run(() -> {
                    git.fetchAndFastForward();
                    if (ClusterState.load(git).services().containsKey(svc)) {
                        throw new IllegalStateException("Servis " + svc + " ponovno postoji u gitu; lozinka ostaje");
                    }
                    if (git.read(RepoPaths.resticPassword(svc)).isEmpty()) {
                        return null; // već obrisana (npr. drugi kontroler ili ručno nakon brisanja snimki)
                    }
                    return CommitPush.run(git, git.head(), Map.of(), Set.of(RepoPaths.resticPassword(svc)),
                            svc + PURGE_MESSAGE, user);
                });
                s.ok(commit == null ? "lozinke već nema u gitu" : "commit " + shortId(commit));
            } catch (RuntimeException ex) {
                s.fail(message(ex));
                ok = false;
            }
        }

        if (!ok) {
            throw new IllegalStateException("Trajno brisanje backupa servisa " + svc + " nije potpuno; ponovi ga s"
                    + " stranice Backupi");
        }
        deleted.purged(svc);
        audit.record(user, AUDIT_PURGED, svc);
        job.log("Backup servisa " + svc + " trajno je obrisan.");
    }

    /**
     * Na nodeu (POSIX sh): direktoriji snimki {@code <TS>} i stanje skripte; {@code final-*-data} samo uz
     * {@code includeData}. Prazan {@code /backups/<svc>} nestaje.
     */
    static String localPurge(String svc, boolean includeData) {
        String d = quote(BackupInstaller.BACKUPS + "/" + svc);
        return "d=" + d + "; [ -d \"$d\" ] || exit 0; for s in \"$d\"/*/; do s=\"${s%/}\"; case \"${s##*/}\" in"
                + " [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]T[0-9][0-9][0-9][0-9][0-9][0-9]Z) rm -rf -- \"$s\" ;;"
                + " esac; done; rm -f -- \"$d/last.json\" \"$d/backup.log\" \"$d/.lock\" \"$d/"
                + BackupScript.RESTORE_MARKER + "\"; "
                + (includeData ? "for s in \"$d\"/final-*-data; do if [ -e \"$s\" ]; then rm -rf -- \"$s\"; fi; done; "
                        : "")
                + "rmdir -- \"$d\" 2>/dev/null || true";
    }

    /** Poruka commita koji briše lozinku: {@code <svc>: trajno obrisan backup}. */
    static final String PURGE_MESSAGE = ": trajno obrisan backup";

    /** Zadnji commit koji je dirao lozinku servisa, ako je to commit trajnog brisanja; inače null. Pod RepoLockom. */
    private String previousPurgeCommit(String svc) {
        List<net.slavus.spaas.repo.CommitInfo> log = git.log(1, RepoPaths.resticPassword(svc));
        if (log.isEmpty()) return null;
        net.slavus.spaas.repo.CommitInfo c = log.getFirst();
        return c.message() != null && c.message().strip().equals(svc + PURGE_MESSAGE) ? c.id() : null;
    }

    private static String shortId(String commit) {
        return commit.substring(0, Math.min(7, commit.length()));
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }
}
