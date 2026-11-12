package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.AdoptService;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.adopt.ConversionPlan;
import net.slavus.spaas.adopt.ConversionService;
import net.slavus.spaas.adopt.NodeHardening;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;

@Path("/api/adopt")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class AdoptResource {

    public record ImportRequest(String node, String project, String service) {}

    public record NodeRequest(String node) {}

    /** Plan preuzimanja Caddyja bez bajtova datoteka. */
    public record CaddyPlanView(List<String> domains, List<String> networks, List<String> warnings) {}

    public record ConvertRequest(String service, String domain, String exposeContainer, Integer exposePort) {}

    /** Plan usklađivanja bez bajtova i bez .env vrijednosti; compose je tekst. */
    public record ConversionPlanView(String service, String compose, List<String> volumeMoves,
            List<String> originalPorts, String domain, List<String> notes, boolean inPlace) {}

    @Inject
    AdoptService adopt;

    @Inject
    ConversionService conversion;

    @Inject
    CaddyTakeover caddy;

    @Inject
    NodeHardening hardening;

    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/import")
    public AdoptService.ImportResult importProject(ImportRequest req, @Context ContainerRequestContext ctx) {
        if (req == null || req.node() == null || req.project() == null) {
            throw new IllegalArgumentException("Nedostaje node ili projekt");
        }
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return adopt.importProject(req.node(), req.project(), req.service(), user);
    }

    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/caddy/plan")
    public CaddyPlanView caddyPlan(NodeRequest req) {
        CaddyTakeover.TakeoverPlan p = caddy.plan(requireNode(req));
        return new CaddyPlanView(p.domains(), p.networks(), p.warnings());
    }

    /** Pokreće preuzimanje kao posao; stanje se prati na {@code /api/jobs/{jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/caddy/takeover")
    public Map<String, String> caddyTakeover(NodeRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", caddy.start(requireNode(req), user));
    }

    /** Prekid preuzimanja Caddyja koje je prekinuo pad kontrolera; vraća {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/caddy/abort")
    public Map<String, String> caddyAbort(NodeRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", caddy.abort(requireNode(req), user));
    }

    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/convert/plan")
    public ConversionPlanView convertPlan(ConvertRequest req) {
        ConversionPlan p = conversion.plan(requireService(req), req.domain(), req.exposeContainer(),
                req.exposePort());
        return new ConversionPlanView(p.service(), new String(p.newCompose(), StandardCharsets.UTF_8),
                p.volumeMoves(), p.originalPorts(), p.domain(), p.notes(), p.inPlace());
    }

    /** Pokreće usklađivanje kao posao; stanje se prati na {@code /api/jobs/{jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/convert")
    public Map<String, String> convert(ConvertRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", conversion.start(requireService(req), req.domain(), req.exposeContainer(),
                req.exposePort(), user));
    }

    /** Prekid usklađivanja koje je ostalo u stanju {@code converting} bez aktivnog posla; vraća {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/convert/abort")
    public Map<String, String> convertAbort(ConvertRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", conversion.abort(requireService(req), user));
    }

    /** Postupno ojačavanje preuzetog servera: koraci sa stanjem ({@code todo|done|skipped}) i rizicima. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{node}/hardening")
    public NodeHardening.HardeningView hardening(@PathParam("node") String node) {
        return hardening.steps(node);
    }

    /**
     * Pokreće korak ojačavanja kao posao; tijelo {@code {confirm: true}} (za {@code firewall-deny} i
     * {@code ports}, za {@code profile} po potrebi {@code confirmSelinux}). Vraća {@code {jobId}}.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{node}/hardening/{id}")
    public Map<String, String> hardeningStep(@PathParam("node") String node, @PathParam("id") String id,
            NodeHardening.StepRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", hardening.start(node, id, req, user));
    }

    /** Povratak koraka iz kopije na nodeu ({@code {confirm: true}}); vraća {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{node}/hardening/{id}/revert")
    public Map<String, String> hardeningRevert(@PathParam("node") String node, @PathParam("id") String id,
            NodeHardening.StepRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", hardening.revert(node, id, req, user));
    }

    /** Preskakanje koraka ({@code {confirm: true}}); vraća korake noda. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{node}/hardening/{id}/skip")
    public NodeHardening.HardeningView hardeningSkip(@PathParam("node") String node, @PathParam("id") String id,
            NodeHardening.StepRequest req, @Context ContainerRequestContext ctx) {
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return hardening.skip(node, id, req, user);
    }

    private static String requireService(ConvertRequest req) {
        if (req == null || req.service() == null || req.service().isBlank()) {
            throw new IllegalArgumentException("Nedostaje servis");
        }
        return req.service();
    }

    private static String requireNode(NodeRequest req) {
        if (req == null || req.node() == null || req.node().isBlank()) {
            throw new IllegalArgumentException("Nedostaje node");
        }
        return req.node();
    }
}
