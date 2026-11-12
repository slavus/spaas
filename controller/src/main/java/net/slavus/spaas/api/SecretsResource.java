package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupInstallJobs;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.secrets.ClusterKeyRotation;
import net.slavus.spaas.secrets.RecipientsFile;
import net.slavus.spaas.secrets.ReencryptService;
import net.slavus.spaas.secrets.SecretsInventory;

/**
 * Postavke → Tajne: popis {@code *.age} datoteka u repou i age primatelji s oznakama, recovery ključevi i rotacija
 * ključa klastera. Vrijednosti tajni i privatni ključevi se nikad ne vraćaju; recovery ključ se zadaje samo kao javni
 * ({@code age1…}).
 */
@Path("/api/secrets")
@Produces(MediaType.APPLICATION_JSON)
public class SecretsResource {

    /**
     * @param cluster ime klastera (potvrda rotacije)
     * @param recipientsState jesu li sve datoteke šifrirane za trenutne primatelje ({@code CURRENT}, {@code STALE},
     *     {@code UNKNOWN})
     * @param rotationJob posao rotacije ključa klastera koji upravo traje (GUI ga prati i nakon povratka na stranicu)
     */
    public record Overview(List<SecretsInventory.SecretFile> files, List<RecipientsFile.Entry> recipients,
            String cluster, SecretsInventory.RecipientsState recipientsState, String rotationJob) {}

    public record AddRecipient(String label, String recipient) {}

    /**
     * {@code nodesJobId}: posao koji osvježava kopije env.age na nodeovima (backup); {@code skipped}: {@code *.age}
     * datoteke koje nisu poznata vrsta tajne, a kontroler ih ne čita (ostale su kakve jesu).
     */
    public record Reencrypted(String commit, String nodesJobId, List<String> skipped) {}

    public record RotateRequest(String confirm) {}

    @Inject
    SecretsInventory inventory;

    @Inject
    GitStore git;

    @Inject
    ReencryptService reencrypt;

    @Inject
    ClusterKeyRotation rotation;

    @Inject
    BackupInstallJobs backupJobs;

    /** Osvježavanje kopija env.age na nodeovima nakon ponovnog šifriranja (u testovima isključeno). */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.secrets.refresh-nodes", defaultValue = "true")
    boolean refreshNodes;

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public Overview overview() {
        return RepoLock.run(() -> new Overview(inventory.list(), RecipientsFile.read(git),
                ClusterState.load(git).cluster().name(), inventory.recipientsState(),
                rotation.runningJobId().orElse(null)));
    }

    /** Dodaje recovery ključ: sve {@code *.age} se ponovno šifriraju u jednom commitu. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/recipients")
    @Consumes(MediaType.APPLICATION_JSON)
    public Reencrypted addRecipient(AddRecipient req, @Context ContainerRequestContext ctx) {
        String user = author(ctx);
        ReencryptService.Result r = reencrypt.addRecovery(req == null ? null : req.label(),
                req == null ? null : req.recipient(), user);
        return new Reencrypted(r.commit(), refreshNodes ? backupJobs.all(user) : null, r.skipped());
    }

    /** Uklanja recovery ključ (ključ klastera se ne može ukloniti). */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/recipients/{recipient}")
    public Reencrypted removeRecipient(@PathParam("recipient") String recipient,
            @Context ContainerRequestContext ctx) {
        String user = author(ctx);
        ReencryptService.Result r = reencrypt.removeRecovery(recipient, user);
        return new Reencrypted(r.commit(), refreshNodes ? backupJobs.all(user) : null, r.skipped());
    }

    /** Rotacija ključa klastera kao posao; potvrda je ime klastera. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/rotate")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> rotate(RotateRequest req, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", rotation.start(req == null ? null : req.confirm(), author(ctx)));
    }

    private static String author(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
