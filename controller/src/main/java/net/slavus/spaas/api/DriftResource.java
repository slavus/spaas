package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;

/**
 * Drift svih vrsta ({@code service}, {@code caddy}, {@code node}): popis, prihvaćanje u git i pregazivanje. Stari
 * putovi {@code /api/drift/{service}/accept|overwrite} ostaju kao alias za vrstu {@code service}.
 */
@Path("/api/drift")
@Produces(MediaType.APPLICATION_JSON)
public class DriftResource {

    /** Predmet drifta Caddyja ili noda: ime noda. */
    private static final Pattern SUBJECT = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

    @Inject
    DriftService drift;

    @Inject
    GitStore git;

    @Inject
    ApplyStatus applyStatus;

    /**
     * Tijelo prihvaćanja: {@code files} prazno ili izostavljeno znači sve datoteke; {@code acceptMissingEnv} izričito
     * prihvaća .env koji na nodeu nedostaje (briše vrijednosti iz gita).
     */
    public record AcceptRequest(List<String> files, Boolean revertUnapplied, Boolean acceptMissingEnv) {}

    @Inject
    Access access;

    /** Drift koji korisnik vidi: servisni uz {@code svc.view} na servisu, Caddy i nodeovi uz {@code node.view}. */
    @AnyUser
    @GET
    public List<Drift> list() {
        boolean nodeView = access.canCluster(Perm.NODE_VIEW);
        return drift.list().stream()
                .filter(d -> Drift.SERVICE.equals(d.kind()) ? access.canView(d.subject()) : nodeView)
                .toList();
    }

    /**
     * Stanje noda postaje commit; odgovor nosi taj commit. Servis s commitom koji je samo commitan prihvaća se samo uz
     * {@code ?revertUnapplied=true} (inače 422 {@code COMMIT_NOT_APPLIED}), jer to poništava taj commit.
     */
    @Requires(value = Perm.SVC_DEPLOY, scope = Requires.Target.SERVICE, param = "service")
    @POST
    @Path("/{service}/accept")
    public Map<String, Object> accept(@PathParam("service") String service,
            @QueryParam("revertUnapplied") @DefaultValue("false") boolean revertUnapplied,
            @Context ContainerRequestContext ctx) {
        return accept(Drift.SERVICE, service, revertUnapplied, null, ctx);
    }

    /**
     * Prihvaćanje drifta vrste {@code kind}: {@code files} bira datoteke (za servis ostale ostaju iz gita), a drift s
     * {@code acceptBlocked} daje 422 {@code DRIFT_NOT_ACCEPTABLE} s razlogom.
     */
    @Requires(value = {Perm.CLUSTER_SETTINGS, Perm.SVC_DEPLOY}, scope = Requires.Target.ANY_SERVICE)
    @POST
    @Path("/{kind}/{subject}/accept")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, Object> accept(@PathParam("kind") String kind, @PathParam("subject") String subject,
            @QueryParam("revertUnapplied") @DefaultValue("false") boolean revertUnapplied, AcceptRequest body,
            @Context ContainerRequestContext ctx) {
        validate(kind, subject);
        authorize(kind, subject);
        boolean revert = revertUnapplied || (body != null && Boolean.TRUE.equals(body.revertUnapplied()));
        Set<String> files = body == null || body.files() == null ? Set.of() : Set.copyOf(body.files());
        boolean missingEnv = body != null && Boolean.TRUE.equals(body.acceptMissingEnv());
        DriftService.AcceptOutcome o = drift.acceptWithOutcome(kind, subject, files, revert, missingEnv, user(ctx));
        // Caddy i node: commit prihvaćanja (Caddy: null kad ništa nije commitano), greška primjene i upozorenja;
        // servis: HEAD
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("commit", Drift.CADDY.equals(kind) || o.commit() != null ? o.commit() : String.valueOf(git.head()));
        if (o.applyError() != null) out.put("applyError", o.applyError());
        if (!o.warnings().isEmpty()) out.put("warnings", o.warnings());
        return out;
    }

    /**
     * Servis se ponovno primjenjuje iz gita; nema novog commita. {@code applyError}: servis je primijenjen, a Caddyfile
     * ili vatrozid edgea (samo commitan servis) nisu (ponavljaju se automatski).
     */
    @Requires(value = Perm.SVC_DEPLOY, scope = Requires.Target.SERVICE, param = "service")
    @POST
    @Path("/{service}/overwrite")
    public Map<String, String> overwrite(@PathParam("service") String service,
            @Context ContainerRequestContext ctx) {
        return overwrite(Drift.SERVICE, service, ctx);
    }

    @Requires(value = {Perm.CLUSTER_SETTINGS, Perm.SVC_DEPLOY}, scope = Requires.Target.ANY_SERVICE)
    @POST
    @Path("/{kind}/{subject}/overwrite")
    public Map<String, String> overwrite(@PathParam("kind") String kind, @PathParam("subject") String subject,
            @Context ContainerRequestContext ctx) {
        validate(kind, subject);
        authorize(kind, subject);
        if (Drift.NODE.equals(kind)) {
            // posao pod NodeOps noda: jobId za praćenje; note za preuzeti server (stavke profila kroz ojačavanje)
            var o = drift.overwriteNode(subject, user(ctx));
            Map<String, String> out = new java.util.LinkedHashMap<>();
            if (o.jobId() != null) out.put("jobId", o.jobId());
            if (o.note() != null) out.put("note", o.note());
            return out;
        }
        String applyError = drift.overwrite(kind, subject, user(ctx));
        if (Drift.SERVICE.equals(kind)) {
            applyStatus.record(subject, true);
        }
        return applyError == null ? Map.of() : Map.of("applyError", applyError);
    }

    /** Servis: {@code svc.deploy} na tom servisu; Caddy i node: {@code cluster.settings}. */
    private void authorize(String kind, String subject) {
        if (Drift.SERVICE.equals(kind)) {
            access.require(Perm.SVC_DEPLOY, subject);
        } else {
            access.requireCluster(Perm.CLUSTER_SETTINGS);
        }
    }

    private static void validate(String kind, String subject) {
        if (!Drift.KINDS.contains(kind)) {
            throw new IllegalArgumentException("Nepoznata vrsta drifta: " + kind);
        }
        if (Drift.SERVICE.equals(kind)) {
            ServiceName.validate(subject);
        } else if (!SUBJECT.matcher(subject).matches()) {
            throw new IllegalArgumentException("Neispravan predmet drifta: " + subject);
        }
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
