package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.caddy.ExternalCaddyService;
import net.slavus.spaas.caddy.ManualCaddyService;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.routes.ExternalRouteService;

/**
 * Postavke → Caddy: ručni dio Caddyfilea po blokovima, datoteke {@code caddy/conf/*} i pretvaranje ručnog bloka u
 * vanjsku rutu ili domenu servisa. Pisanja idu kroz {@link ManualCaddyService}.
 */
@Path("/api/caddy")
@Produces(MediaType.APPLICATION_JSON)
public class CaddyResource {

    @Inject
    ManualCaddyService manual;

    @Inject
    ExternalCaddyService external;

    /** {@code container}: ime Docker kontejnera korisnikova Caddyja na gatewayu. */
    public record ContainerRequest(String container) {}

    public record JobStarted(String jobId) {}

    public record TextRequest(String text, String expectedHead) {}

    /** {@code expectedBlock}: {@code sha256} bloka iz pregleda; drugačiji blok na tom indeksu daje 409 BLOCK_CHANGED. */
    public record BlockRequest(String text, String expectedHead, String expectedBlock) {}

    public record ConfRequest(String path, String text, String expectedHead) {}

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/manual")
    public ManualCaddyService.View view() {
        return manual.view();
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/manual")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved saveManual(TextRequest req, @Context ContainerRequestContext ctx) {
        if (req == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        return manual.saveManual(req.text(), req.expectedHead(), author(ctx));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/manual/blocks/{index}")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved saveBlock(@PathParam("index") int index, BlockRequest req,
            @Context ContainerRequestContext ctx) {
        if (req == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        return manual.saveBlock(index, req.text(), req.expectedBlock(), req.expectedHead(), author(ctx));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/manual/blocks/{index}/convert")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved convert(@PathParam("index") int index, ManualCaddyService.ConvertRequest req,
            @Context ContainerRequestContext ctx) {
        return manual.convert(index, req, author(ctx));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/conf")
    public ManualCaddyService.ConfView conf(@QueryParam("path") String path) {
        return manual.conf(path);
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/conf")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved saveConf(ConfRequest req, @Context ContainerRequestContext ctx) {
        if (req == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        return manual.saveConf(req.path(), req.text(), req.expectedHead(), author(ctx));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/external")
    public ExternalCaddyService.View external() {
        return external.view();
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/external/check")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalCaddyService.Check checkExternal(ContainerRequest req) {
        return external.check(req == null ? null : req.container());
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/external/enable")
    @Consumes(MediaType.APPLICATION_JSON)
    public JobStarted enableExternal(ContainerRequest req, @Context ContainerRequestContext ctx) {
        return new JobStarted(external.enable(req == null ? null : req.container(), author(ctx)));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/external/disable")
    public JobStarted disableExternal(@Context ContainerRequestContext ctx) {
        return new JobStarted(external.disable(author(ctx)));
    }

    private static String author(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
