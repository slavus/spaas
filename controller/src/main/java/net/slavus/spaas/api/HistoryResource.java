package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.upgrade.RollbackPlan;
import net.slavus.spaas.upgrade.UpgradeRollback;

@Path("/api/history")
@Produces(MediaType.APPLICATION_JSON)
public class HistoryResource {

    private static final Pattern COMMIT_ID = Pattern.compile("^[0-9a-f]{7,40}$");
    private static final int MAX_LIMIT = 500;

    @Inject
    GitStore git;

    @Inject
    JobService jobs;

    @Inject
    UpgradeRollback rollback;

    @Inject
    Access access;

    /**
     * Commiti vidljivi korisniku ({@link Access#canSeePaths}): {@code limit} vrijedi za vidljive, pa se povijest čita
     * dalje dok ih nema dovoljno (najviše {@value #MAX_SCAN} commitova). Poslovi u tijeku samo vidljivi
     * ({@link Access#canSeeJob}). Povijest servisa koji korisnik ne vidi je 404 kao nepostojeći servis.
     */
    @AnyUser
    @GET
    public Timeline list(@QueryParam("limit") @DefaultValue("50") int limit,
            @QueryParam("service") String service, @QueryParam("area") String area) {
        String prefix = null;
        if (service != null && !service.isBlank()) {
            ServiceName.validate(service);
            access.require(Perm.SVC_VIEW, service);
            prefix = RepoPaths.serviceDir(service);
        } else if ("caddy".equals(area)) {
            // Postavke → Caddy: commiti koji mijenjaju Caddyfile ili caddy/conf/*
            prefix = "caddy";
        } else if (area != null && !area.isBlank()) {
            throw new IllegalArgumentException("Nepoznato područje povijesti: " + area);
        }
        List<RunningJob> running = jobs.runningJobs().stream()
                .filter(access::canSeeJob)
                .map(Job::snapshot)
                .map(s -> new RunningJob(s.id(), s.title(), s.startedAt()))
                .toList();
        return new Timeline(visibleLog(Math.max(1, Math.min(limit, MAX_LIMIT)), prefix), running);
    }

    /** Najviše commitova koje filtrirani popis pregleda da bi skupio {@code limit} vidljivih. */
    static final int MAX_SCAN = 5000;

    private List<CommitInfo> visibleLog(int limit, String prefix) {
        int n = limit;
        while (true) {
            List<CommitInfo> log = git.log(n, prefix);
            List<CommitInfo> visible = log.stream().filter(c -> access.canSeePaths(c.paths())).limit(limit).toList();
            if (visible.size() >= limit || log.size() < n || n >= MAX_SCAN) {
                return visible;
            }
            n = Math.min(MAX_SCAN, n * 4);
        }
    }

    /** Commiti (najnoviji prvi) i poslovi koji još traju. */
    public record Timeline(List<CommitInfo> commits, List<RunningJob> running) {}

    public record RunningJob(String jobId, String title, Instant startedAt) {}

    /** Diff commita; commit koji korisnik ne vidi (isto pravilo kao popis) je 404 kao nepostojeći. */
    @AnyUser
    @GET
    @Path("/{id}")
    public Map<String, String> diff(@PathParam("id") String id) {
        if (!COMMIT_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Neispravan identifikator commita: " + id);
        }
        List<String> paths;
        try {
            paths = git.changedPaths(id);
        } catch (RuntimeException e) {
            throw new NotFoundException("Commit ne postoji: " + id);
        }
        if (!access.canSeePaths(paths)) {
            throw new NotFoundException("Commit ne postoji: " + id);
        }
        try {
            return Map.of("diff", git.diff(id));
        } catch (RuntimeException e) {
            throw new NotFoundException("Commit ne postoji: " + id);
        }
    }

    /** Potvrda povratka: upisano ime servisa. */
    public record RollbackRequest(String confirmName) {}

    /**
     * Pregled „Vrati na stanje prije“ za commit sa snimkom: način, snimka, kasniji commitovi servisa koje povratak
     * poništava, koraci i upozorenja. 422 ROLLBACK_NO_BACKUP, ROLLBACK_SNAPSHOT_MISSING, ROLLBACK_NODE_CHANGED...
     */
    @Requires(value = Perm.SVC_RESTORE, scope = Requires.Target.ANY_SERVICE)
    @GET
    @Path("/{id}/rollback")
    public RollbackPlan rollbackPlan(@PathParam("id") String id) {
        requireRestoreOnCommit(id);
        return rollback.plan(id);
    }

    /**
     * {@code svc.restore} na servisu commita (prije ikakvog čitanja snimki); commit bez servisa ili izvan zadnjih
     * {@value UpgradeRollback#LOG_LIMIT} odbija sam povratak (422 ili 404).
     */
    private void requireRestoreOnCommit(String id) {
        if (id == null || !COMMIT_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Neispravan identifikator commita: " + id);
        }
        CommitInfo c = git.log(UpgradeRollback.LOG_LIMIT, null).stream().filter(x -> x.id().startsWith(id))
                .findFirst().orElseThrow(() -> new NotFoundException("Commit ne postoji: " + id));
        if (c.service() != null) {
            access.require(Perm.SVC_RESTORE, c.service());
        }
    }

    /** Pokreće povratak: {@code {jobId}}. 422 i CONFIRM_MISMATCH, 409 NODE_BUSY ili SERVICE_BUSY. */
    @Requires(value = Perm.SVC_RESTORE, scope = Requires.Target.ANY_SERVICE)
    @POST
    @Path("/{id}/rollback")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> rollback(@PathParam("id") String id, RollbackRequest req,
            @Context ContainerRequestContext ctx) {
        requireRestoreOnCommit(id);
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", rollback.start(id, req == null ? null : req.confirmName(), user));
    }
}
