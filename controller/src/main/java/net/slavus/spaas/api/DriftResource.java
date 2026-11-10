package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.QueryParam;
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
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;

@Path("/api/drift")
@Produces(MediaType.APPLICATION_JSON)
public class DriftResource {

    @Inject
    DriftService drift;

    @Inject
    GitStore git;

    @Inject
    ApplyStatus applyStatus;

    @GET
    public List<Drift> list() {
        return drift.list();
    }

    /**
     * Stanje noda postaje commit; odgovor nosi taj commit. Servis s commitom koji je samo commitan prihvaća se samo uz
     * {@code ?revertUnapplied=true} (inače 422 {@code COMMIT_NOT_APPLIED}), jer to poništava taj commit.
     */
    @POST
    @Path("/{service}/accept")
    public Map<String, String> accept(@PathParam("service") String service,
            @QueryParam("revertUnapplied") @DefaultValue("false") boolean revertUnapplied,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(service);
        drift.accept(service, user(ctx), revertUnapplied);
        return Map.of("commit", String.valueOf(git.head()));
    }

    /**
     * Servis se ponovno primjenjuje iz gita; nema novog commita. {@code applyError}: servis je primijenjen, a Caddyfile
     * ili vatrozid edgea (samo commitan servis) nisu (ponavljaju se automatski).
     */
    @POST
    @Path("/{service}/overwrite")
    public Map<String, String> overwrite(@PathParam("service") String service,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(service);
        String applyError = drift.overwrite(service, user(ctx));
        applyStatus.record(service, true);
        return applyError == null ? Map.of() : Map.of("applyError", applyError);
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
