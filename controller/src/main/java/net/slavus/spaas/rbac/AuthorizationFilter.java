package net.slavus.spaas.rbac;

import io.vertx.core.http.HttpServerRequest;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.change.ServiceNotFoundException;

/**
 * Provjera prava za svaku metodu resursa, nakon {@code SessionFilter}-a. Fail-closed: metoda bez {@link Requires},
 * {@link AnyUser} ili {@link Public} daje 403 {@code NO_POLICY}. Redom: način „prikaži kao“ je samo za čitanje
 * ({@code VIEW_AS_READ_ONLY}), neispravan {@code rbac.yml} odbija sve osim breakglassa ({@code RBAC_INVALID}), zatim
 * pravo iz {@link Requires} ({@code FORBIDDEN}); servis koji korisnik ne vidi daje 404 kao nepostojeći.
 */
@Provider
@Priority(Priorities.AUTHORIZATION)
public class AuthorizationFilter implements ContainerRequestFilter {

    /** U načinu „prikaži kao“ dopuštene izmjene: izlaz iz tog načina i odjava. */
    static final Set<String> VIEW_AS_WRITES = Set.of("DELETE /api/auth/view-as", "POST /api/auth/logout");
    /** Uz neispravan {@code rbac.yml} i dalje dostupno: tko sam (GUI prikazuje razlog) i odjava. */
    static final Set<String> RBAC_INVALID_ALLOWED = Set.of("GET /api/auth/me", "POST /api/auth/logout");
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    @Context
    ResourceInfo info;

    @Context
    HttpServerRequest http;

    @Inject
    Access access;

    @Inject
    RbacState rbac;

    @Override
    public void filter(ContainerRequestContext ctx) {
        Method m = info.getResourceMethod();
        if (m == null) {
            return;
        }
        String path = ctx.getUriInfo().getPath();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String request = ctx.getMethod() + " " + path;
        Principal p = (Principal) ctx.getProperty(Principal.PROPERTY);
        access.init(p, ctx.getMethod(), path, ip());

        Public pub = m.getAnnotation(Public.class);
        AnyUser any = m.getAnnotation(AnyUser.class);
        Requires req = m.getAnnotation(Requires.class);
        if ((pub != null ? 1 : 0) + (any != null ? 1 : 0) + (req != null ? 1 : 0) != 1) {
            abort(ctx, access.deny(ForbiddenException.NO_POLICY, null,
                    "Endpoint nema zadana prava i odbija se"));
            return;
        }
        if (pub != null) {
            return;
        }
        if (p == null) {
            ctx.abortWith(json(Response.Status.UNAUTHORIZED, Map.of("error", "Prijava je obavezna")));
            return;
        }
        if (p.viewAs() != null && !READS.contains(ctx.getMethod()) && !VIEW_AS_WRITES.contains(request)) {
            abort(ctx, access.deny(ForbiddenException.VIEW_AS_READ_ONLY, null,
                    "U načinu „prikaži kao“ ništa se ne može mijenjati"));
            return;
        }
        if (!access.breakglass() && !RBAC_INVALID_ALLOWED.contains(request)) {
            var invalid = rbac.invalid();
            if (invalid.isPresent()) {
                abort(ctx, rbacInvalid(invalid.get()));
                return;
            }
        }
        if (any != null) {
            return;
        }
        Grants g;
        try {
            g = access.grants();
        } catch (RbacInvalidException e) {
            abort(ctx, rbacInvalid(e.getMessage()));
            return;
        }
        Perm[] perms = req.value();
        switch (req.scope()) {
            case CLUSTER -> {
                if (Arrays.stream(perms).noneMatch(g::canCluster)) {
                    abort(ctx, access.denied(perms[0]));
                }
            }
            case ANY_SERVICE -> {
                if (Arrays.stream(perms).noneMatch(g::canAnyService)) {
                    abort(ctx, access.denied(perms[0]));
                }
            }
            case SERVICE -> {
                String svc = ctx.getUriInfo().getPathParameters().getFirst(req.param());
                ServiceRef ref = access.ref(svc);
                if (svc == null || !g.can(Perm.SVC_VIEW, ref)) {
                    ServiceNotFoundException e = new ServiceNotFoundException(String.valueOf(svc));
                    ctx.abortWith(json(Response.Status.NOT_FOUND, Map.of("error", e.getMessage())));
                    return;
                }
                if (Arrays.stream(perms).noneMatch(x -> g.can(x, ref))) {
                    abort(ctx, access.denied(perms[0]));
                }
            }
        }
    }

    private ForbiddenException rbacInvalid(String reason) {
        return access.deny(ForbiddenException.RBAC_INVALID, null, "Konfiguracija prava (cluster/rbac.yml) nije"
                + " ispravna: " + reason + ". Radi samo račun breakglass.");
    }

    private static void abort(ContainerRequestContext ctx, ForbiddenException e) {
        ctx.abortWith(json(Response.Status.FORBIDDEN, e.body()));
    }

    private static Response json(Response.Status status, Object body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body).build();
    }

    private String ip() {
        if (http == null || http.remoteAddress() == null) {
            return "";
        }
        String host = http.remoteAddress().hostAddress();
        return host == null ? "" : host;
    }
}
