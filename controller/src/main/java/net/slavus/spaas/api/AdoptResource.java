package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import net.slavus.spaas.adopt.AdoptService;
import net.slavus.spaas.auth.SessionFilter;

@Path("/api/adopt")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class AdoptResource {

    public record ImportRequest(String node, String project, String service) {}

    @Inject
    AdoptService adopt;

    @POST
    @Path("/import")
    public AdoptService.ImportResult importProject(ImportRequest req, @Context ContainerRequestContext ctx) {
        if (req == null || req.node() == null || req.project() == null) {
            throw new IllegalArgumentException("Nedostaje node ili projekt");
        }
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return adopt.importProject(req.node(), req.project(), req.service(), user);
    }
}
