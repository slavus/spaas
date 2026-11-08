package net.slavus.spaas.auth;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import java.util.Map;

@Path("/api/auth")
@Produces(MediaType.APPLICATION_JSON)
public class AuthResource {

    /** Hash za usporedbu kad korisnik ne postoji, da vrijeme odgovora ne otkriva postojanje računa. */
    private static final String DUMMY_HASH = PasswordHasher.hash("nepostojeci-korisnik".toCharArray());
    private static final String GENERIC_FAILURE = "Neispravno korisničko ime ili lozinka";

    public record LoginRequest(String username, String password) {}

    @Inject
    UserStore users;

    @Inject
    SessionStore sessions;

    @Inject
    Audit audit;

    @POST
    @Path("/login")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response login(LoginRequest req) {
        String username = req == null || req.username() == null ? "" : req.username();
        char[] password = req == null || req.password() == null ? new char[0] : req.password().toCharArray();
        String hash = users.passwordHash(username).orElse(null);
        boolean ok = PasswordHasher.verify(password, hash != null ? hash : DUMMY_HASH) && hash != null;
        if (!ok) {
            audit.record(username, "prijava odbijena", null);
            return Response.status(Response.Status.UNAUTHORIZED).entity(Map.of("error", GENERIC_FAILURE)).build();
        }
        String token = sessions.create(username);
        audit.record(username, "prijava", null);
        return Response.noContent().cookie(cookie(token, (int) SessionStore.TTL.toSeconds())).build();
    }

    @POST
    @Path("/logout")
    public Response logout(@CookieParam(SessionFilter.COOKIE) String token, @Context ContainerRequestContext ctx) {
        sessions.delete(token);
        Object user = ctx.getProperty(SessionFilter.USER_PROPERTY);
        audit.record(user == null ? null : user.toString(), "odjava", null);
        return Response.noContent().cookie(cookie("", 0)).build();
    }

    @GET
    @Path("/me")
    public Map<String, String> me(@Context ContainerRequestContext ctx) {
        return Map.of("username", String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY)));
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
