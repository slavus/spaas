package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupInstallJobs;
import net.slavus.spaas.backup.BackupPlan;
import net.slavus.spaas.backup.BackupPlanner;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.BackupTargetService;
import net.slavus.spaas.backup.DeletedServicePurge;
import net.slavus.spaas.backup.ResticMaintenance;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.backup.VerifyService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;

/** Cilj backupa i administratorske vjerodajnice (vjerodajnice noda su u {@link NodeResource}). GET nikad ne vraća vrijednosti tajni, samo imena ključeva. */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class BackupResource {

    public record CredentialsRequest(Map<String, String> env) {}

    /** Tijelo plana i pokretanja vraćanja; {@code confirmName} treba samo pokretanje. */
    public record RestoreRequest(String ts, String scope, String target, String copyNode, String confirmName) {}

    @Inject
    RestoreService restore;

    @Inject
    BackupTargetService backup;

    @Inject
    BackupInstallJobs installJobs;

    @Inject
    BackupStatusService status;

    @Inject
    ResticMaintenance maintenance;

    @Inject
    VerifyService verify;

    @Inject
    DeletedServicePurge purge;

    @Inject
    GitStore git;

    @Inject
    net.slavus.spaas.rbac.Access access;

    /** 204 dok cilj nije postavljen. */
    @GET
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/target")
    public Response target() {
        BackupTarget t = backup.target();
        return t == null ? Response.noContent().build() : Response.ok(t).build();
    }

    @PUT
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/target")
    public Map<String, String> putTarget(BackupTarget target, @Context ContainerRequestContext ctx) {
        String commit = backup.putTarget(target, author(ctx));
        // skripte svih servisa nose adresu cilja; instalacija ide u posao
        return Map.of("commit", commit, "jobId", installJobs.all(author(ctx)));
    }

    /** Cilj „isključeno“: 204 kad cilja nije ni bilo, inače commit i posao ponovne instalacije skripti. */
    @DELETE
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/target")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Response deleteTarget(@Context ContainerRequestContext ctx) {
        String commit = backup.removeTarget(author(ctx));
        if (commit == null) {
            return Response.noContent().build();
        }
        return Response.ok(Map.of("commit", commit, "jobId", installJobs.all(author(ctx)))).build();
    }

    public record ProbeRequest(String url) {}

    /**
     * Host ključ SFTP cilja (bez prijave) za potvrdu: {@code {fingerprint, hostKey}}. Korisnik provjeri otisak i
     * šalje {@code hostKey} kao {@code sftpHostKey} u {@code PUT /api/backup/target}; ništa se ne sprema ovdje.
     * 422 za neispravnu adresu, 502 kad se poslužitelj ne može dosegnuti.
     */
    @POST
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/target/probe")
    public Response probe(ProbeRequest req) {
        String url = req == null ? null : req.url();
        BackupTargetService.SftpProbe p;
        try {
            p = backup.probeSftp(url);
        } catch (net.slavus.spaas.change.ValidationException e) {
            throw e;
        } catch (RuntimeException e) {
            return Response.status(502).entity(Map.of("error", "Dohvat host ključa SFTP cilja nije uspio: "
                    + e.getMessage())).build();
        }
        return Response.ok(Map.of("fingerprint", p.fingerprint(), "hostKey", p.hostKey())).build();
    }

    /** Imena ključeva vjerodajnica svih nodeova ({@code {node: [ključ]}}), za postavke s mnogo nodeova. */
    @GET
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/node-credentials")
    public Map<String, List<String>> nodeCredentials() {
        return backup.nodeCredentialKeys();
    }

    @GET
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/admin-credentials")
    public Map<String, List<String>> adminCredentials() {
        return Map.of("keys", backup.adminCredentialKeys());
    }

    @PUT
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/admin-credentials")
    public Map<String, Object> putAdminCredentials(CredentialsRequest req, @Context ContainerRequestContext ctx) {
        String commit = backup.putAdminCredentials(req == null ? null : req.env(), author(ctx));
        return Map.of("commit", commit, "keys", backup.adminCredentialKeys());
    }

    /** Imena ključeva vjerodajnica za čitanje (dohvat snimke na drugom nodeu); vrijednosti nikad. */
    @GET
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/reader-credentials")
    public Map<String, List<String>> readerCredentials() {
        return Map.of("keys", backup.readerCredentialKeys());
    }

    @PUT
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/reader-credentials")
    public Map<String, Object> putReaderCredentials(CredentialsRequest req, @Context ContainerRequestContext ctx) {
        String commit = backup.putReaderCredentials(req == null ? null : req.env(), author(ctx));
        return Map.of("commit", commit, "keys", backup.readerCredentialKeys());
    }

    /** {@code [{ts,status,sizeBytes,durationSec,commit,location,verified}]}, od najnovije. */
    @GET
    @Path("/services/{name}/backups")
    @Requires(value = Perm.SVC_VIEW, scope = Requires.Target.SERVICE)
    public List<BackupStatusService.Snapshot> snapshots(@PathParam("name") String name) {
        ServiceName.validate(name);
        return status.snapshots(name);
    }

    /** Sažetak po usklađenom servisu koji korisnik vidi: zadnji status, broj snimki, offsite i upozorenja. */
    @GET
    @Path("/backups")
    @AnyUser
    public List<BackupStatusService.Summary> summaries() {
        return status.summaries(access::canView);
    }

    /** Broj uspješnih i neuspješnih backupa vidljivih servisa u zadnja 24 h, za meta redak stranice Backupi. */
    @GET
    @Path("/backups/last24h")
    @AnyUser
    public BackupStatusService.Last24h last24h() {
        return status.last24h(access::canView);
    }

    /** Trajno brisanje backupa obrisanog servisa; {@code confirmData} treba samo uz {@code includeData}. */
    public record PurgeRequest(String confirmName, boolean includeData, String confirmData) {}

    /** Obrisani servisi čija se završna snimka čuva ili je spremna za trajno brisanje ({@code purgeable}). */
    @GET
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backups/deleted")
    public List<DeletedServicePurge.View> deleted() {
        return purge.list();
    }

    /**
     * Trajno brisanje backupa obrisanog servisa nakon isteka čuvanja: offsite snimke, lokalne snimke i restic lozinka
     * (final-*-data samo uz {@code includeData}). 200 {@code {jobId}}; 422 CONFIRM_MISMATCH, CONFIRM_DATA_MISMATCH,
     * PURGE_TOO_EARLY; 404 nepoznat obrisani servis.
     */
    @POST
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backups/deleted/{name}/purge")
    public Map<String, String> purgeDeleted(@PathParam("name") String name, PurgeRequest req,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        PurgeRequest r = req == null ? new PurgeRequest(null, false, null) : req;
        return Map.of("jobId", purge.purge(name, r.confirmName(), r.includeData(), r.confirmData(), author(ctx)));
    }

    /** Pokreće backup odmah; 200 {@code {jobId}}, tijek je na {@code /api/jobs/{id}}. */
    @POST
    @Path("/services/{name}/backups/run")
    @Requires(value = Perm.SVC_BACKUP, scope = Requires.Target.SERVICE)
    @Consumes(MediaType.WILDCARD)
    public Map<String, String> run(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        return Map.of("jobId", status.run(name, author(ctx)));
    }

    /**
     * Provjera vraćanja odmah: zadnja lokalna snimka vraća se u privremenu kopiju {@code <svc>-verify} izvan gita,
     * provjeri se zdravlje i kopija se briše; 200 {@code {jobId}}, 409 dok traje vraćanje servisa.
     */
    @POST
    @Path("/services/{name}/backups/verify")
    @Requires(value = Perm.SVC_BACKUP, scope = Requires.Target.SERVICE)
    @Consumes(MediaType.WILDCARD)
    public Map<String, String> verify(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        return Map.of("jobId", verify.start(name, author(ctx)));
    }

    /** Održavanje restic repozitorija svih servisa odmah ({@code check} ili {@code prune}); 200 {@code {jobId}}. */
    @POST
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Path("/backup/maintenance/{kind: check|prune}")
    @Consumes(MediaType.WILDCARD)
    public Map<String, String> maintenance(@PathParam("kind") String kind, @Context ContainerRequestContext ctx) {
        ResticMaintenance.Kind k = ResticMaintenance.Kind.valueOf(kind.toUpperCase(java.util.Locale.ROOT));
        return Map.of("jobId", maintenance.start(k, author(ctx)));
    }

    /** Plan vraćanja prije potvrde: {@code {steps, warnings}}. */
    @POST
    @Path("/services/{name}/restore/plan")
    @Requires(value = Perm.SVC_RESTORE, scope = Requires.Target.SERVICE)
    public Map<String, List<String>> restorePlan(@PathParam("name") String name, RestoreRequest req) {
        ServiceName.validate(name);
        RestoreRequest r = req == null ? new RestoreRequest(null, null, null, null, null) : req;
        requireNodeManageForOtherNode(name, r);
        RestorePlan p = restore.plan(name, r.ts(), r.scope(), r.target(), r.copyNode());
        return Map.of("steps", p.steps(), "warnings", p.warnings());
    }

    /**
     * Pokreće vraćanje kao posao; 200 {@code {jobId}}. Za {@code inplace} {@code confirmName} mora biti ime servisa,
     * inače 422 {@code CONFIRM_MISMATCH}.
     */
    @POST
    @Path("/services/{name}/restore")
    @Requires(value = Perm.SVC_RESTORE, scope = Requires.Target.SERVICE)
    public Map<String, String> restore(@PathParam("name") String name, RestoreRequest req,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        RestoreRequest r = req == null ? new RestoreRequest(null, null, null, null, null) : req;
        requireNodeManageForOtherNode(name, r);
        return Map.of("jobId", restore.start(name, r.ts(), r.scope(), r.target(), r.copyNode(), r.confirmName(),
                author(ctx)));
    }

    /** Kopija na node koji nije node servisa smješta servis na drugi node: uz svc.restore i node.manage. */
    private void requireNodeManageForOtherNode(String name, RestoreRequest r) {
        if (!RestorePlan.COPY.equals(r.target()) || r.copyNode() == null || r.copyNode().isBlank()) {
            return;
        }
        ServiceSpec spec = ClusterState.load(git).services().get(name);
        if (spec == null || !r.copyNode().strip().equals(spec.node())) {
            access.requireCluster(Perm.NODE_MANAGE);
        }
    }

    /** Plan backupa za trenutno stanje gita (koraci s bash isječcima i stablo snimke), za GUI. */
    @GET
    @Path("/services/{name}/backup-plan")
    @Requires(value = Perm.SVC_VIEW, scope = Requires.Target.SERVICE)
    public BackupPlan plan(@PathParam("name") String name) {
        ServiceName.validate(name);
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(name);
        byte[] compose = state.compose(name);
        if (spec == null || compose == null) {
            throw new ServiceNotFoundException(name);
        }
        if (!spec.isManaged()) {
            throw new IllegalArgumentException("Servis " + name + " nije usklađen, nema plana backupa");
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalArgumentException("Node ne postoji u nodes/: " + spec.node());
        }
        var target = state.cluster().backup();
        return BackupPlanner.plan(spec, ComposeFile.parse(compose), state.cluster(), node, git.head(),
                target == null ? null : target.url());
    }

    private static String author(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
