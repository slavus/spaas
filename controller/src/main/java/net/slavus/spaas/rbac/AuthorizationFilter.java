package net.slavus.spaas.rbac;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.change.ServiceNotFoundException;
import org.jboss.resteasy.reactive.server.ServerRequestFilter;
import org.jboss.resteasy.reactive.server.SimpleResourceInfo;

/**
 * Provjera prava za svaku metodu resursa, nakon {@code SessionFilter}-a. Pravilo metode dolazi iz
 * {@link EndpointPolicies} po klasi, imenu i tipovima parametara ({@link SimpleResourceInfo}, bez refleksije, pa radi
 * i u native imageu). Fail-closed: metoda bez pravila (i zahtjev bez podataka o metodi) daje 403 {@code NO_POLICY}.
 * Redom: način „prikaži kao“ je samo za čitanje ({@code VIEW_AS_READ_ONLY}), neispravan {@code rbac.yml} odbija sve
 * osim breakglassa ({@code RBAC_INVALID}), zatim pravo iz {@link Requires} ({@code FORBIDDEN}); servis koji korisnik
 * ne vidi daje 404 kao nepostojeći.
 */
public class AuthorizationFilter {

    /**
     * U načinu „prikaži kao“ dopuštene izmjene: izlaz iz tog načina, odjava i jezik sučelja (prijavljenog, ne
     * gledanog korisnika).
     */
    static final Set<String> VIEW_AS_WRITES = Set.of("DELETE /api/auth/view-as", "POST /api/auth/logout",
            "PUT /api/auth/lang");
    /**
     * Uz neispravan {@code rbac.yml} i dalje dostupno: tko sam (GUI prikazuje razlog), izlaz iz „prikaži kao“ i
     * odjava.
     */
    static final Set<String> RBAC_INVALID_ALLOWED = Set.of("GET /api/auth/me", "DELETE /api/auth/view-as",
            "POST /api/auth/logout");
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    @Inject
    Access access;

    @Inject
    RbacState rbac;

    @Inject
    ProxySecret proxy;

    @ServerRequestFilter(priority = Priorities.AUTHORIZATION)
    public Optional<Response> filter(ContainerRequestContext ctx, SimpleResourceInfo info, HttpServerRequest http) {
        String path = ctx.getUriInfo().getPath();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String request = ctx.getMethod() + " " + path;
        Principal p = (Principal) ctx.getProperty(Principal.PROPERTY);
        access.init(p, ctx.getMethod(), path, proxy.clientIp(http));

        Optional<Policy> found = info == null || info.getResourceClass() == null ? Optional.empty()
                : EndpointPolicies.of(EndpointPolicies.key(info.getResourceClass(), info.getMethodName(),
                        info.parameterTypes()));
        if (found.isEmpty()) {
            return forbidden(access.deny(ForbiddenException.NO_POLICY, null, "Endpoint nema zadana prava i odbija se"));
        }
        Policy policy = found.get();
        if (policy.kind() == Policy.Kind.PUBLIC) {
            return Optional.empty();
        }
        if (p == null) {
            return Optional.of(json(Response.Status.UNAUTHORIZED, Map.of("error", "Prijava je obavezna")));
        }
        if (p.viewAs() != null && !READS.contains(ctx.getMethod()) && !VIEW_AS_WRITES.contains(request)) {
            return forbidden(access.deny(ForbiddenException.VIEW_AS_READ_ONLY, null,
                    "U načinu „prikaži kao“ ništa se ne može mijenjati"));
        }
        if (!access.breakglass() && !RBAC_INVALID_ALLOWED.contains(request)) {
            Optional<String> invalid = rbac.invalid();
            if (invalid.isPresent()) {
                return forbidden(rbacInvalid(invalid.get()));
            }
        }
        if (policy.kind() == Policy.Kind.ANY_USER) {
            return Optional.empty();
        }
        Grants g;
        try {
            g = access.grants();
        } catch (RbacInvalidException e) {
            return forbidden(rbacInvalid(e.getMessage()));
        }
        Perm first = policy.perms().getFirst();
        switch (policy.scope()) {
            case CLUSTER -> {
                if (policy.perms().stream().noneMatch(g::canCluster)) {
                    return forbidden(access.denied(first));
                }
            }
            case ANY_SERVICE -> {
                if (policy.perms().stream().noneMatch(g::canAnyService)) {
                    return forbidden(access.denied(first));
                }
            }
            case SERVICE -> {
                String svc = ctx.getUriInfo().getPathParameters().getFirst(policy.param());
                ServiceRef ref = access.ref(svc);
                if (svc == null || !g.can(Perm.SVC_VIEW, ref)) {
                    ServiceNotFoundException e = new ServiceNotFoundException(String.valueOf(svc));
                    return Optional.of(json(Response.Status.NOT_FOUND, Map.of("error", e.getMessage())));
                }
                if (policy.perms().stream().noneMatch(x -> g.can(x, ref))) {
                    return forbidden(access.denied(first));
                }
            }
        }
        return Optional.empty();
    }

    private ForbiddenException rbacInvalid(String reason) {
        return access.deny(ForbiddenException.RBAC_INVALID, null, "Konfiguracija prava (cluster/rbac.yml) nije"
                + " ispravna: " + reason + ". Radi samo račun breakglass.");
    }

    private static Optional<Response> forbidden(ForbiddenException e) {
        return Optional.of(json(Response.Status.FORBIDDEN, e.body()));
    }

    private static Response json(Response.Status status, Object body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body).build();
    }
}
