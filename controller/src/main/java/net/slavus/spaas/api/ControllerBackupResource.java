package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.ControllerBackupService;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;

/**
 * Backup kontrolera ({@code spaas.db} i {@code keys/}) u Postavke → Backup, uz {@code cluster.settings}. Stanje nikad
 * ne sadrži adresu repozitorija ni tajne.
 */
@Path("/api/system/controller-backup")
@Produces(MediaType.APPLICATION_JSON)
public class ControllerBackupResource {

    @Inject
    ControllerBackupService backup;

    @GET
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    public ControllerBackupService.Status status() {
        return backup.status();
    }

    /**
     * Backup odmah, kao posao: {@code {jobId}}. 422 kad se backup ne može raditi ({@code CONTROLLER_BACKUP_UNAVAILABLE},
     * {@code CONTROLLER_BACKUP_NO_TARGET}, {@code CONTROLLER_BACKUP_UNSUPPORTED_TARGET}); 409
     * {@code CONTROLLER_BACKUP_RUNNING} dok jedan traje.
     */
    @POST
    @Path("/run")
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @Consumes(MediaType.WILDCARD)
    public Map<String, String> run(@Context ContainerRequestContext ctx) {
        String reason = backup.status().unavailableCode();
        if (reason != null) {
            throw error(422, reason, "Backup kontrolera se ne može pokrenuti (" + reason + ")");
        }
        try {
            return Map.of("jobId", backup.start(ctx.getProperty(SessionFilter.USER_PROPERTY) instanceof String u ? u : null));
        } catch (ControllerBackupService.BusyException e) {
            throw error(409, ControllerBackupService.RUNNING, e.getMessage());
        }
    }

    private static WebApplicationException error(int status, String code, String message) {
        return new WebApplicationException(Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", code, "message", message)).build());
    }
}
