package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.AdoptService;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.auth.SessionFilter;

@Path("/api/adopt")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class AdoptResource {

    public record ImportRequest(String node, String project, String service) {}

    public record NodeRequest(String node) {}

    /** Plan preuzimanja Caddyja bez bajtova datoteka. */
    public record CaddyPlanView(List<String> domains, List<String> networks, List<String> warnings) {}

    @Inject
    AdoptService adopt;

    @Inject
    CaddyTakeover caddy;

    @POST
    @Path("/import")
    public AdoptService.ImportResult importProject(ImportRequest req, @Context ContainerRequestContext ctx) {
        if (req == null || req.node() == null || req.project() == null) {
            throw new IllegalArgumentException("Nedostaje node ili projekt");
        }
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return adopt.importProject(req.node(), req.project(), req.service(), user);
    }

    @POST
    @Path("/caddy/plan")
    public CaddyPlanView caddyPlan(NodeRequest req) {
        CaddyTakeover.TakeoverPlan p = caddy.plan(requireNode(req));
        return new CaddyPlanView(p.domains(), p.networks(), p.warnings());
    }

    /** Pokreće preuzimanje kao posao; stanje se prati na {@code /api/jobs/{jobId}}. */
    @POST
    @Path("/caddy/takeover")
    public Map<String, String> caddyTakeover(NodeRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", caddy.start(requireNode(req), user));
    }

    private static String requireNode(NodeRequest req) {
        if (req == null || req.node() == null || req.node().isBlank()) {
            throw new IllegalArgumentException("Nedostaje node");
        }
        return req.node();
    }
}
