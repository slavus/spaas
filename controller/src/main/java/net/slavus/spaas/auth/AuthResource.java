package net.slavus.spaas.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.LoginResult.NeedEnroll;
import net.slavus.spaas.auth.LoginResult.NeedTotp;
import net.slavus.spaas.auth.LoginResult.Ok;
import net.slavus.spaas.auth.LoginResult.Refused;
import net.slavus.spaas.auth.LoginResult.Throttled;
import net.slavus.spaas.auth.LoginResult.Unavailable;
import net.slavus.spaas.i18n.Languages;
import net.slavus.spaas.provision.UserSshKeys;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.rbac.ServiceRef;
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

    @Inject
    ProxySecret proxy;

    @Inject
    UserStore users;

    @Inject
    Access access;

    @Inject
    RbacState rbac;

    @Inject
    net.slavus.spaas.ldap.LdapUsers ldapUsers;

    @Inject
    UserSshKeys sshKeys;

    @Inject
    UserPrefs prefs;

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
            case BUSY -> error(Response.Status.SERVICE_UNAVAILABLE, LoginService.BUSY);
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

    /**
     * Tko sam i što smijem: {@code {username, displayName, source, mfa, viewAs, lang, cluster: [perm], services: {ime:
     * [perm]}, anyService: [perm], createTeams: [tim], rbacInvalid}}. U načinu „prikaži kao“ prava su prava gledanog korisnika
     * ({@code viewAs}), a ostalo je prijavljenog. Uz neispravan {@code rbac.yml} prava su prazna (osim breakglassa), a
     * {@code rbacInvalid} nosi razlog. Prava su redom kataloga, servisi samo oni sa {@code svc.view}.
     */
    @AnyUser
    @GET
    @Path("/me")
    public Map<String, Object> me(@Context ContainerRequestContext ctx) {
        Principal p = principal(ctx);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", p.username());
        UserStore.LocalUser local = p.local() ? users.find(p.username()).orElse(null) : null;
        String displayName = local != null ? local.displayName()
                : Principal.LDAP.equals(p.source())
                        ? ldapUsers.find(p.username()).map(net.slavus.spaas.ldap.LdapUsers.Cached::displayName)
                                .orElse(null)
                        : null;
        out.put("displayName", displayName);
        out.put("source", p.source());
        out.put("mfa", local != null && local.totpEnabled());
        out.put("viewAs", p.viewAs());
        // jezik prijavljenog korisnika (i u načinu „prikaži kao“); null dok ga nije birao
        out.put("lang", prefs.lang(p.username()).orElse(null));
        List<String> cluster = List.of();
        Map<String, List<String>> services = new LinkedHashMap<>();
        List<String> anyService = List.of();
        List<String> createTeams = List.of();
        try {
            Grants g = access.grants();
            cluster = ids(g.cluster());
            for (ServiceRef s : rbac.services()) {
                if (g.can(Perm.SVC_VIEW, s)) {
                    services.put(s.name(), ids(g.on(s)));
                }
            }
            anyService = java.util.Arrays.stream(Perm.values()).filter(g::canAnyService).map(Perm::id).toList();
            createTeams = g.labelValues(Perm.SVC_CREATE, net.slavus.spaas.change.ServiceCreation.TEAM_LABEL);
        } catch (RbacInvalidException e) {
            // bez prava; razlog je u rbacInvalid
        }
        out.put("cluster", cluster);
        out.put("services", services);
        out.put("anyService", anyService);
        // timovi (opseg label:tim=…) u kojima smije kreirati servis i u koje smije premjestiti servis
        out.put("createTeams", createTeams);
        // točan razlog (poruka parsera, sadržaj datoteke) samo breakglassu, koji jedini tada može popraviti rbac.yml
        out.put("rbacInvalid", rbac.invalid().map(r -> access.breakglass() ? r : RBAC_INVALID_GENERIC).orElse(null));
        return out;
    }

    public static final String RBAC_INVALID_GENERIC = "Konfiguracija prava (cluster/rbac.yml) nije ispravna; obavijesti"
            + " administratora";

    private static List<String> ids(java.util.Set<Perm> perms) {
        return java.util.Arrays.stream(Perm.values()).filter(perms::contains).map(Perm::id).toList();
    }

    /** Kod jezika iz {@link Languages#SUPPORTED}. */
    public record LangRequest(String lang) {}

    /**
     * Jezik sučelja prijavljenog korisnika (lokalnog ili LDAP). Dopušten i u načinu „prikaži kao“
     * ({@code AuthorizationFilter.VIEW_AS_WRITES}): mijenja jezik prijavljenog, ne gledanog korisnika. 204; 422
     * {@code LANG_UNKNOWN}.
     */
    @AnyUser
    @PUT
    @Path("/lang")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setLang(LangRequest req, @Context ContainerRequestContext ctx) {
        String lang = req == null ? null : req.lang();
        if (!Languages.isSupported(lang)) {
            return error(UNPROCESSABLE, "LANG_UNKNOWN", "Nepoznat jezik; podržani su " + Languages.SUPPORTED);
        }
        prefs.setLang(principal(ctx).username(), lang);
        return Response.noContent().build();
    }

    public record ViewAsRequest(String username) {}

    /**
     * „Prikaži kao“: sesija dalje radi s pravima korisnika {@code username}, samo za čitanje (filtar prava odbija
     * izmjene s {@code VIEW_AS_READ_ONLY}). 204; 404 {@code USER_NOT_FOUND}; 422 {@code VIEW_AS_BREAKGLASS} i
     * {@code VIEW_AS_SELF}. Zapisuje se u audit.
     */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/view-as")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response viewAs(ViewAsRequest req, @CookieParam(SessionFilter.COOKIE) String token,
            @Context ContainerRequestContext ctx, @Context HttpServerRequest http) {
        Principal p = principal(ctx);
        String target = req == null || req.username() == null ? "" : req.username().trim();
        if (Breakglass.isName(target)) {
            return error(UNPROCESSABLE, "VIEW_AS_BREAKGLASS",
                    "Račun breakglass se ne može prikazati");
        }
        if (target.equalsIgnoreCase(p.username())) {
            return error(UNPROCESSABLE, "VIEW_AS_SELF", "Ne možeš prikazati sam sebe");
        }
        // lokalni račun ili poznati (aktivan) LDAP korisnik, s grupama iz predmemorije (ldap_user)
        if (target.isEmpty() || !users.exists(target) && ldapUsers.active(target).isEmpty()) {
            return error(Response.Status.NOT_FOUND.getStatusCode(), "USER_NOT_FOUND", "Korisnik ne postoji");
        }
        sessions.setViewAs(token, target);
        audit.record(p.username(), VIEW_AS_ACTION, target, null, ip(http));
        return Response.noContent().build();
    }

    static final String VIEW_AS_ACTION = "prikaz kao";

    /** Izlaz iz načina „prikaži kao“ (dopušten i u tom načinu); 204 i kad način nije bio uključen. */
    @AnyUser
    @DELETE
    @Path("/view-as")
    public Response endViewAs(@CookieParam(SessionFilter.COOKIE) String token, @Context ContainerRequestContext ctx,
            @Context HttpServerRequest http) {
        Principal p = principal(ctx);
        if (p.viewAs() != null) {
            sessions.setViewAs(token, null);
            audit.record(p.username(), "kraj prikaza kao", p.viewAs(), null, ip(http));
        }
        return Response.noContent().build();
    }

    /** Javni SSH ključ (jedan redak) za {@code PUT …/ssh-key}. */
    public record SshKeyRequest(String key) {}

    /**
     * Moj SSH ključ za nodeove: {@code {key, fingerprint}} (oba null kad ga nema). Na nodeove ide samo uz
     * {@code node.manage} na klasteru.
     */
    @AnyUser
    @GET
    @Path("/ssh-key")
    public Map<String, Object> mySshKey(@Context ContainerRequestContext ctx) {
        return sshKeyView(sshKeys, principal(ctx).username());
    }

    /**
     * Postavlja moj SSH ključ (commit izvora gui, upis na nodeove kad imam {@code node.manage} na klasteru). Nije
     * dopušteno u načinu „prikaži kao“ (filtar prava, {@code VIEW_AS_READ_ONLY}). 422 {@code SSH_KEY_INVALID}.
     */
    @AnyUser
    @PUT
    @Path("/ssh-key")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putMySshKey(SshKeyRequest req, @Context ContainerRequestContext ctx) {
        String user = principal(ctx).username();
        return putSshKey(sshKeys, user, req == null ? null : req.key(), user);
    }

    /** Uklanja moj SSH ključ iz gita i s nodeova; 404 kad ga nema. */
    @AnyUser
    @DELETE
    @Path("/ssh-key")
    public Response deleteMySshKey(@Context ContainerRequestContext ctx) {
        String user = principal(ctx).username();
        return deleteSshKey(sshKeys, user, user);
    }

    /**
     * {@code {key, fingerprint, setBy, ldapSyncOff}} ključa korisnika (javni ključ, nije tajna). {@code setBy}: tko ga
     * je zadnji postavio (autor commita); {@code ldapSyncOff}: LDAP korisnik čiji ključ ne ide na nodeove jer
     * periodička LDAP sinkronizacija nije uključena.
     */
    public static Map<String, Object> sshKeyView(UserSshKeys keys, String user) {
        Map<String, Object> out = new LinkedHashMap<>();
        var k = keys.key(user);
        out.put("key", k.map(UserSshKeys.Key::key).orElse(null));
        out.put("fingerprint", k.map(UserSshKeys.Key::fingerprint).orElse(null));
        out.put("setBy", k.map(UserSshKeys.Key::setBy).orElse(null));
        out.put("ldapSyncOff", keys.ldapSyncOff(user));
        return out;
    }

    /** Zajedničko za {@code /api/auth/ssh-key} i {@code /api/users/{u}/ssh-key}. */
    public static Response putSshKey(UserSshKeys keys, String user, String key, String actor) {
        try {
            UserSshKeys.Change c = keys.put(user, key, actor);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("commit", c.commit());
            out.put("fingerprint", c.fingerprint());
            out.put("jobId", c.jobId());
            return Response.ok(out).build();
        } catch (UserSshKeys.LdapSyncOffException e) {
            return error(UNPROCESSABLE, "SSH_KEY_LDAP_SYNC_OFF", e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(UNPROCESSABLE, "SSH_KEY_INVALID", e.getMessage());
        }
    }

    public static Response deleteSshKey(UserSshKeys keys, String user, String actor) {
        try {
            UserSshKeys.Change c = keys.remove(user, actor);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("commit", c.commit());
            out.put("jobId", c.jobId());
            return Response.ok(out).build();
        } catch (jakarta.ws.rs.NotFoundException e) {
            return error(Response.Status.NOT_FOUND.getStatusCode(), "SSH_KEY_NOT_FOUND", "Korisnik nema SSH ključ");
        }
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

    /** Adresa klijenta; iza Caddyja iz zaglavlja uz tajnu proxyja ({@link ProxySecret}). */
    private String ip(HttpServerRequest http) {
        return proxy.clientIp(http);
    }

    /** 422 (nije u {@code Response.Status} ove verzije Jakarta REST-a). */
    private static final int UNPROCESSABLE = 422;

    private static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", code, "error", message)).build();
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
