package net.slavus.spaas.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.Map;
import net.slavus.spaas.auth.LoginResult.NeedEnroll;
import net.slavus.spaas.auth.LoginResult.NeedTotp;
import net.slavus.spaas.auth.LoginResult.Ok;
import net.slavus.spaas.auth.LoginResult.Refused;
import net.slavus.spaas.auth.LoginResult.Throttled;
import net.slavus.spaas.auth.LoginResult.Unavailable;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Public;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.rbac.RbacInvalidException;

/**
 * Prijava u koracima: {@code POST /login} vraća 204 s cookiejem ili 200 {@code {step: totp|enroll, ticket, secret?,
 * uri?}}, a {@code POST /totp} i {@code POST /totp/enroll} završavaju prijavu kodom. 401 neuspjeh, 429 throttle
 * ({@code Retry-After}), 503 nedostupan vanjski izvor računa.
 */
@Path("/api/auth")
@Produces(MediaType.APPLICATION_JSON)
public class AuthResource {

    public record LoginRequest(String username, String password) {}

    public record TotpRequest(String ticket, String code) {}

    /** JSON {@code {old, new}}; {@code new} nije ispravno ime komponente recorda. */
    public record PasswordRequest(String old, @JsonProperty("new") String password) {}

    @Inject
    LoginService login;

    @Inject
    SessionStore sessions;

    @Inject
    Breakglass breakglass;

    @Inject
    Audit audit;

    @Public
    @POST
    @Path("/login")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response login(LoginRequest req, @CookieParam(SessionFilter.COOKIE) String current,
            @Context HttpServerRequest http) {
        String username = req == null ? null : req.username();
        char[] password = req == null || req.password() == null ? null : req.password().toCharArray();
        return respond(login.login(username, password, ip(http)), current);
    }

    @Public
    @POST
    @Path("/totp")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response totp(TotpRequest req, @CookieParam(SessionFilter.COOKIE) String current,
            @Context HttpServerRequest http) {
        return respond(login.totp(req == null ? null : req.ticket(), req == null ? null : req.code(), ip(http)),
                current);
    }

    @Public
    @POST
    @Path("/totp/enroll")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response enroll(TotpRequest req, @CookieParam(SessionFilter.COOKIE) String current,
            @Context HttpServerRequest http) {
        return respond(login.enroll(req == null ? null : req.ticket(), req == null ? null : req.code(), ip(http)),
                current);
    }

    @AnyUser
    @POST
    @Path("/password")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response password(PasswordRequest req, @CookieParam(SessionFilter.COOKIE) String token,
            @Context ContainerRequestContext ctx, @Context HttpServerRequest http) {
        Principal p = principal(ctx);
        LoginService.PasswordChange r = login.changePassword(p, req == null || req.old() == null ? null
                : req.old().toCharArray(), req == null || req.password() == null ? null
                : req.password().toCharArray(), token, ip(http));
        return switch (r) {
            case OK -> Response.noContent().build();
            case WRONG_PASSWORD -> error(Response.Status.FORBIDDEN, "Stara lozinka nije ispravna");
            case TOO_SHORT -> error(Response.Status.BAD_REQUEST,
                    "Nova lozinka mora imati najmanje " + LoginService.MIN_PASSWORD + " znakova");
            case TOO_LONG -> error(Response.Status.BAD_REQUEST, "Nova lozinka je predugačka");
            case NOT_LOCAL -> error(Response.Status.BAD_REQUEST,
                    "Lozinka LDAP računa mijenja se u LDAP-u, ne u spaasu");
            case THROTTLED -> Response.status(429).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "Previše neuspjelih pokušaja, pokušaj kasnije")).build();
        };
    }

    @AnyUser
    @POST
    @Path("/logout")
    public Response logout(@CookieParam(SessionFilter.COOKIE) String token, @Context ContainerRequestContext ctx,
            @Context HttpServerRequest http) {
        sessions.delete(token);
        Object user = ctx.getProperty(SessionFilter.USER_PROPERTY);
        audit.record(user == null ? null : user.toString(), "odjava", null, null, ip(http));
        return Response.noContent().cookie(cookie("", 0)).build();
    }

    @AnyUser
    @GET
    @Path("/me")
    public Map<String, String> me(@Context ContainerRequestContext ctx) {
        Principal p = principal(ctx);
        return Map.of("username", p.username(), "source", p.source());
    }

    /** Admin (ne sam breakglass) označava upotrebu breakglassa pregledanom. */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/breakglass-used")
    public Response breakglassReviewed(@Context ContainerRequestContext ctx) {
        Principal p = principal(ctx);
        boolean admin;
        try {
            admin = !Breakglass.USER.equals(p.username()) && login.grants(p).canCluster(Perm.USERS_MANAGE);
        } catch (RbacInvalidException e) {
            admin = false;
        }
        if (!admin) {
            return error(Response.Status.FORBIDDEN, "Upotrebu breakglassa pregledava admin koji nije breakglass");
        }
        breakglass.markReviewed(p.username());
        return Response.noContent().build();
    }

    private Response respond(LoginResult r, String currentToken) {
        return switch (r) {
            case Ok ok -> {
                // nova sesija pri svakoj prijavi; stari token iz istog preglednika više ne vrijedi
                sessions.delete(currentToken);
                yield Response.noContent().cookie(cookie(ok.token(), (int) SessionStore.TTL.toSeconds())).build();
            }
            case NeedTotp t -> Response.ok(Map.of("step", "totp", "ticket", t.ticket())).build();
            case NeedEnroll e -> {
                Map<String, String> body = new LinkedHashMap<>();
                body.put("step", "enroll");
                body.put("ticket", e.ticket());
                body.put("secret", e.secret());
                body.put("uri", e.uri());
                yield Response.ok(body).build();
            }
            case Refused f -> error(Response.Status.UNAUTHORIZED, f.message());
            case Throttled t -> Response.status(429).type(MediaType.APPLICATION_JSON)
                    .header("Retry-After", Math.max(1, (t.retryAfter().toMillis() + 999) / 1000))
                    .entity(Map.of("error", "Previše neuspjelih pokušaja, pokušaj kasnije")).build();
            case Unavailable u -> error(Response.Status.SERVICE_UNAVAILABLE, u.message());
        };
    }

    private static Principal principal(ContainerRequestContext ctx) {
        return (Principal) ctx.getProperty(Principal.PROPERTY);
    }

    /** Adresa klijenta; iza Caddyja iz X-Forwarded-For (quarkus.http.proxy, samo od pouzdanih adresa). */
    static String ip(HttpServerRequest http) {
        if (http == null || http.remoteAddress() == null) {
            return "";
        }
        String host = http.remoteAddress().hostAddress();
        return host == null ? "" : host;
    }

    private static Response error(Response.Status status, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(Map.of("error", message)).build();
    }

    private static NewCookie cookie(String value, int maxAge) {
        return new NewCookie.Builder(SessionFilter.COOKIE)
                .value(value)
                .path("/")
                .maxAge(maxAge)
                .httpOnly(true)
                .secure(true)
                .sameSite(NewCookie.SameSite.STRICT)
                .build();
    }
}
