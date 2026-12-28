package net.slavus.spaas.api;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import net.slavus.spaas.caddy.CaddyValidateUnavailableException;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.node.NodeBusyException;
import net.slavus.spaas.templates.CatalogConflictException;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** Pretvara domenske iznimke u JSON odgovore s hrvatskim porukama. */
public class ErrorMapper {

    private static final Logger LOG = Logger.getLogger(ErrorMapper.class);

    @ServerExceptionMapper
    public Response conflict(ConflictException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("currentHead", String.valueOf(e.currentHead()),
                "error", e.getMessage()));
    }

    /** Neispravan raspon grafa ({@code ?range=}): 400 {@code {code: RANGE_INVALID, error}}. */
    @ServerExceptionMapper
    public Response rangeInvalid(net.slavus.spaas.metrics.Range.InvalidException e) {
        return json(Response.Status.BAD_REQUEST.getStatusCode(),
                Map.of("code", net.slavus.spaas.metrics.Range.InvalidException.CODE, "error", e.getMessage()));
    }

    /** Servis je zauzet dugotrajnim poslom (vraćanje backupa): 409 {@code {code: SERVICE_BUSY, error}}. */
    @ServerExceptionMapper
    public Response serviceBusy(ServiceBusyException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("code", "SERVICE_BUSY", "error", e.getMessage()));
    }

    /** Blokada nadogradnje samog spaasa: 409 ili 422 {@code {code, error}} (vidi {@code SelfUpgradeBlockedException}). */
    @ServerExceptionMapper
    public Response selfUpgradeBlocked(net.slavus.spaas.system.SelfUpgradeBlockedException e) {
        return json(e.status(), Map.of("code", e.code(), "error", e.getMessage()));
    }

    /** Restart kontrolera bi prekinuo posao ili operaciju na nodeu: 409 {@code {code: JOBS_RUNNING, error}}. */
    @ServerExceptionMapper
    public Response jobsRunning(net.slavus.spaas.change.JobsRunningException e) {
        return json(Response.Status.CONFLICT.getStatusCode(),
                Map.of("code", net.slavus.spaas.change.JobsRunningException.CODE, "error", e.getMessage()));
    }

    /** Commit nakon zadnjeg pusha prije restarta (novi git remote): 409 {@code {code: RESTART_PENDING, error}}. */
    @ServerExceptionMapper
    public Response restartPending(net.slavus.spaas.change.RestartPendingException e) {
        return json(Response.Status.CONFLICT.getStatusCode(),
                Map.of("code", net.slavus.spaas.change.RestartPendingException.CODE, "error", e.getMessage()));
    }

    /**
     * Repo je u novijem formatu (kontroler je stariji od repoa i radi samo za čitanje): 409
     * {@code {code: REPO_FORMAT_NEWER, error, repoFormat, supported}}.
     */
    @ServerExceptionMapper
    public Response repoFormatNewer(net.slavus.spaas.repo.RepoFormatNewerException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("code",
                net.slavus.spaas.repo.RepoFormatNewerException.CODE, "error", e.getMessage(), "repoFormat",
                e.repoFormat(), "supported", e.supported()));
    }

    /** Na nodeu radi druga operacija: 409 {@code {code: NODE_BUSY, error, node, holder}}. */
    @ServerExceptionMapper
    public Response nodeBusy(NodeBusyException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("code", "NODE_BUSY", "error", e.getMessage(),
                "node", e.node(), "holder", e.holder()));
    }

    /** Nedovršena nova glavna verzija Postgresa nije riješena na nodeu: 409 {@code {code, error, paths}}. */
    @ServerExceptionMapper
    public Response pgMajorUnresolved(net.slavus.spaas.upgrade.PgMajorUnresolvedException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("code",
                net.slavus.spaas.upgrade.PgMajorUnresolvedException.CODE, "error", e.getMessage(), "paths", e.paths()));
    }

    /** Katalog predložaka: osvježavanje u tijeku ili promijenjen od pregleda; 409 {@code {code, error}}. */
    @ServerExceptionMapper
    public Response catalogConflict(CatalogConflictException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("code", e.code(), "error", e.getMessage()));
    }

    /** Radnja vrijedi samo za spaasov Caddy, a gateway koristi korisnikov: 409 {@code {code: CADDY_EXTERNAL, error}}. */
    @ServerExceptionMapper
    public Response caddyExternal(net.slavus.spaas.caddy.CaddyExternalException e) {
        return json(Response.Status.CONFLICT.getStatusCode(),
                Map.of("code", net.slavus.spaas.caddy.CaddyExternalException.CODE, "error", e.getMessage()));
    }

    /** Ručni Caddy blok se promijenio otkad ga je korisnik otvorio: 409 {@code {code: BLOCK_CHANGED, error}}. */
    @ServerExceptionMapper
    public Response blockChanged(net.slavus.spaas.caddy.BlockChangedException e) {
        return json(Response.Status.CONFLICT.getStatusCode(),
                Map.of("code", net.slavus.spaas.caddy.BlockChangedException.CODE, "error", e.getMessage()));
    }

    /** Provjera Caddy konfiguracije na edgeu nije izvršena (Caddy ne radi, edge): 503 {@code {code, error}}. */
    @ServerExceptionMapper
    public Response caddyUnavailable(CaddyValidateUnavailableException e) {
        return json(Response.Status.SERVICE_UNAVAILABLE.getStatusCode(),
                Map.of("code", CaddyValidateUnavailableException.CODE, "error", e.getMessage()));
    }

    /** Ručno osvježavanje tagova prečesto: 429 {@code {code: REFRESH_TOO_SOON, error}} i {@code Retry-After}. */
    @ServerExceptionMapper
    public Response refreshTooSoon(net.slavus.spaas.upgrade.RefreshTooSoonException e) {
        return Response.status(429).type(MediaType.APPLICATION_JSON)
                .header("Retry-After", Math.max(1, e.retryAfter().toSeconds()))
                .entity(Map.of("code", net.slavus.spaas.upgrade.RefreshTooSoonException.CODE, "error", e.getMessage()))
                .build();
    }

    /** Nedostaje pravo (provjera u kodu, {@code Access}): 403 {@code {error, code, perm}}; već je u auditu. */
    @ServerExceptionMapper
    public Response forbidden(net.slavus.spaas.rbac.ForbiddenException e) {
        return json(Response.Status.FORBIDDEN.getStatusCode(), e.body());
    }

    /** Neispravan {@code rbac.yml} otkriven tek u kodu: 403 {@code RBAC_INVALID}. */
    @ServerExceptionMapper
    public Response rbacInvalid(net.slavus.spaas.rbac.RbacInvalidException e) {
        return json(Response.Status.FORBIDDEN.getStatusCode(), Map.of("code",
                net.slavus.spaas.rbac.ForbiddenException.RBAC_INVALID, "error", String.valueOf(e.getMessage())));
    }

    @ServerExceptionMapper
    public Response validation(ValidationException e) {
        return json(422, Map.of("violations", visibleViolations(e.violations())));
    }

    /** Kršenja (npr. sukob domene ili host porta) ne otkrivaju imena servisa koje korisnik ne vidi. */
    static java.util.List<net.slavus.spaas.compose.Violation> visibleViolations(
            java.util.List<net.slavus.spaas.compose.Violation> violations) {
        io.quarkus.arc.ArcContainer arc = io.quarkus.arc.Arc.container();
        if (arc == null || !arc.requestContext().isActive()) {
            return violations;
        }
        net.slavus.spaas.rbac.Access access = arc.instance(net.slavus.spaas.rbac.Access.class).get();
        return violations.stream().map(v -> new net.slavus.spaas.compose.Violation(v.code(), v.container(),
                access.hideInvisibleServices(v.message()))).toList();
    }

    @ServerExceptionMapper
    public Response illegalArgument(IllegalArgumentException e) {
        return json(422, Map.of("error", String.valueOf(e.getMessage())));
    }

    @ServerExceptionMapper
    public Response notFound(ServiceNotFoundException e) {
        return json(Response.Status.NOT_FOUND.getStatusCode(), Map.of("error", e.getMessage()));
    }

    /** Neočekivano stanje (repo, node, git): 500 s porukom i oznakom u logu umjesto generičke stranice greške. */
    @ServerExceptionMapper
    public Response illegalState(IllegalStateException e) {
        return internal("Greška na kontroleru: " + e.getMessage(), e);
    }

    /**
     * Sve ostalo što nije namjerni HTTP odgovor: 500 s vrstom i porukom iznimke te oznakom {@code errorId} koja je i
     * u logu uz cijeli stack trace, da se greška iz GUI-ja može naći u logu.
     */
    @ServerExceptionMapper
    public Response unexpected(Exception e) {
        if (e instanceof WebApplicationException w) {
            return w.getResponse();
        }
        return internal("Neočekivana greška na kontroleru (" + e.getClass().getSimpleName() + "): "
                + String.valueOf(e.getMessage()), e);
    }

    private static Response internal(String message, Throwable e) {
        String id = Long.toHexString(ThreadLocalRandom.current().nextLong() & 0xffffffffffL);
        LOG.errorf(e, "[%s] %s", id, message);
        return json(500, Map.of("error", message, "errorId", id));
    }

    private static Response json(int status, Object body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body).build();
    }
}
