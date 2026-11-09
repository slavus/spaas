package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupTargetService;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;

/** Cilj backupa i administratorske vjerodajnice (vjerodajnice noda su u {@link NodeResource}). GET nikad ne vraća vrijednosti tajni, samo imena ključeva. */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class BackupResource {

    public record CredentialsRequest(Map<String, String> env) {}

    @Inject
    BackupTargetService backup;

    @Inject
    BackupInstaller installer;

    /** 204 dok cilj nije postavljen. */
    @GET
    @Path("/backup/target")
    public Response target() {
        BackupTarget t = backup.target();
        return t == null ? Response.noContent().build() : Response.ok(t).build();
    }

    @PUT
    @Path("/backup/target")
    public Map<String, String> putTarget(BackupTarget target, @Context ContainerRequestContext ctx) {
        String commit = backup.putTarget(target, author(ctx));
        // skripte svih servisa nose adresu cilja; greške instalacije bilježi instalater
        installer.installAll();
        return Map.of("commit", commit);
    }

    @GET
    @Path("/backup/admin-credentials")
    public Map<String, List<String>> adminCredentials() {
        return Map.of("keys", backup.adminCredentialKeys());
    }

    @PUT
    @Path("/backup/admin-credentials")
    public Map<String, Object> putAdminCredentials(CredentialsRequest req, @Context ContainerRequestContext ctx) {
        String commit = backup.putAdminCredentials(req == null ? null : req.env(), author(ctx));
        return Map.of("commit", commit, "keys", backup.adminCredentialKeys());
    }

    private static String author(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
