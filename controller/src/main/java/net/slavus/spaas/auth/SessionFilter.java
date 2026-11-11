package net.slavus.spaas.auth;

import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Štiti sve /api/* osim koraka prijave ({@link #LOGIN_PATHS}, POST) i {@value #WEBHOOK_PATH} (POST); SPA, statika i
 * /q/* prolaze bez sesije. Za valjanu sesiju postavlja {@link #USER_PROPERTY} i {@link Principal#PROPERTY}.
 */
@Provider
@PreMatching
public class SessionFilter implements ContainerRequestFilter {

    public static final String COOKIE = "spaas_session";
    public static final String USER_PROPERTY = "spaas.username";
    /** Webhook za push u repo: bez sesije, provjera potpisa u {@code WebhookResource}. */
    public static final String WEBHOOK_PATH = "/api/webhook/git";
    /** Koraci prijave bez sesije: lozinka, TOTP kod i upis TOTP-a. */
    static final Set<String> LOGIN_PATHS = Set.of("/api/auth/login", "/api/auth/totp", "/api/auth/totp/enroll");

    @Inject
    SessionStore sessions;

    @Override
    public void filter(ContainerRequestContext ctx) {
        String path = ctx.getUriInfo().getPath();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (!(path.equals("/api") || path.startsWith("/api/"))) {
            return;
        }
        if (LOGIN_PATHS.contains(path) && "POST".equals(ctx.getMethod())) {
            return;
        }
        // webhook se provjerava potpisom; točno ta putanja i metoda, ne prefiks (upravljanje tajnom traži sesiju)
        if (path.equals(WEBHOOK_PATH) && "POST".equals(ctx.getMethod())) {
            return;
        }
        Cookie cookie = ctx.getCookies().get(COOKIE);
        Optional<Principal> principal = sessions.principal(cookie == null ? null : cookie.getValue());
        if (principal.isEmpty()) {
            ctx.abortWith(Response.status(Response.Status.UNAUTHORIZED)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "Prijava je obavezna"))
                    .build());
            return;
        }
        ctx.setProperty(USER_PROPERTY, principal.get().username());
        ctx.setProperty(Principal.PROPERTY, principal.get());
    }
}
