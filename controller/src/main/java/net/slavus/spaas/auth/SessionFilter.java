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
 * Štiti sve /api/* osim koraka prijave ({@link #LOGIN_PATHS}, POST), {@value #PUBLIC_PATH} (GET),
 * {@value #SETUP_PATH} (GET, POST; token postavljanja) i {@value #WEBHOOK_PATH} (POST); SPA, statika i
 * /q/* prolaze bez sesije. Za valjanu sesiju postavlja {@link #USER_PROPERTY} i {@link Principal#PROPERTY}. Izmjene
 * s druge stranice (CSRF, {@link #crossSite}) odbija s 403 {@code CROSS_SITE}, osim webhooka.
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
    /** Podaci stranice prijave (zadani jezik), bez sesije i bez ičega osjetljivog ({@code PublicResource}). */
    static final String PUBLIC_PATH = "/api/public";
    /** Čarobnjak postavljanja: bez sesije, uz token postavljanja ({@code setup/SetupResource}). */
    static final String SETUP_PATH = "/api/setup";
    private static final Set<String> UNSAFE = Set.of("POST", "PUT", "DELETE", "PATCH");

    @Inject
    SessionStore sessions;

    @Inject
    jakarta.enterprise.inject.Instance<net.slavus.spaas.ldap.LdapConfig> ldap;

    private boolean ldapEnabled() {
        try {
            return ldap.get().settings().map(net.slavus.spaas.rbac.LdapSettings::enabled).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        String path = ctx.getUriInfo().getPath();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (!(path.equals("/api") || path.startsWith("/api/"))) {
            return;
        }
        // webhook se provjerava potpisom; točno ta putanja i metoda, ne prefiks (upravljanje tajnom traži sesiju)
        if (path.equals(WEBHOOK_PATH) && "POST".equals(ctx.getMethod())) {
            return;
        }
        if (crossSite(ctx)) {
            ctx.abortWith(Response.status(Response.Status.FORBIDDEN)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "Zahtjev s druge stranice je odbijen", "code", "CROSS_SITE"))
                    .build());
            return;
        }
        if (LOGIN_PATHS.contains(path) && "POST".equals(ctx.getMethod())) {
            return;
        }
        if (path.equals(PUBLIC_PATH) && "GET".equals(ctx.getMethod())) {
            return;
        }
        // čarobnjak postavljanja: vlastiti jednokratni token i 404 izvan načina postavljanja (SetupResource)
        if ((path.equals(SETUP_PATH) || path.startsWith(SETUP_PATH + "/"))
                && ("GET".equals(ctx.getMethod()) || "POST".equals(ctx.getMethod()))) {
            return;
        }
        Cookie cookie = ctx.getCookies().get(COOKIE);
        // LDAP sesija vrijedi samo dok je LDAP uključen (i kad je isključen mimo GUI-ja, npr. git pushom)
        Optional<Principal> principal = sessions.principal(cookie == null ? null : cookie.getValue())
                .filter(p -> !Principal.LDAP.equals(p.source()) || ldapEnabled());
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

    /**
     * CSRF: izmjena (POST, PUT, DELETE, PATCH) iz preglednika s druge stranice. Servisi su na poddomenama iste bazne
     * domene (isti „site“), pa SameSite=Strict cookie sam ne štiti. Odbija se {@code Sec-Fetch-Site} različit od
     * {@code same-origin}/{@code none} i {@code Origin} čiji host i port nisu {@code Host} zahtjeva. Klijenti bez tih
     * zaglavlja (curl, skripte) prolaze, jer ih preglednik uvijek šalje.
     */
    static boolean crossSite(ContainerRequestContext ctx) {
        if (!UNSAFE.contains(ctx.getMethod())) {
            return false;
        }
        return fromOtherSite(ctx);
    }

    /**
     * Zahtjev bilo koje metode koji preglednik šalje s druge stranice ({@code Sec-Fetch-Site}, {@code Origin}): za
     * čitanja koja se ne smiju otvoriti s poddomene servisa, npr. tok logova ({@code EventSource} s cookiejem).
     */
    public static boolean fromOtherSite(ContainerRequestContext ctx) {
        String site = ctx.getHeaderString("Sec-Fetch-Site");
        if (site != null && !site.equalsIgnoreCase("same-origin") && !site.equalsIgnoreCase("none")) {
            return true;
        }
        String origin = ctx.getHeaderString("Origin");
        if (origin == null || origin.isEmpty()) {
            return false;
        }
        String host = ctx.getHeaderString("Host");
        try {
            java.net.URI o = java.net.URI.create(origin.strip());
            if (o.getHost() == null || host == null) {
                return true;
            }
            String authority = o.getPort() < 0 ? o.getHost() : o.getHost() + ":" + o.getPort();
            return !authority.equalsIgnoreCase(withoutDefaultPort(host.strip(), o.getScheme()));
        } catch (IllegalArgumentException e) {
            // "null" (sandbox, file:) i neispravan Origin
            return true;
        }
    }

    private static String withoutDefaultPort(String host, String scheme) {
        if (("https".equalsIgnoreCase(scheme) && host.endsWith(":443"))
                || ("http".equalsIgnoreCase(scheme) && host.endsWith(":80"))) {
            return host.substring(0, host.lastIndexOf(':'));
        }
        return host;
    }
}
