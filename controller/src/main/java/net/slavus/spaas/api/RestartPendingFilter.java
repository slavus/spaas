package net.slavus.spaas.api;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.ClusterSettingsService;

/**
 * Dok kontroler čeka restart nakon promjene git remotea, izmjene se odbijaju s 409 {@value #CODE}: radna kopija još
 * gura na stari remote, pa bi nova izmjena mogla ostati samo tamo. Čitanja, prijava, odjava i webhook (samo dohvat)
 * prolaze. Commitovi poslova koji još rade idu na novi remote prije izlaza
 * ({@link ClusterSettingsService#pushToNewRemote()}).
 */
@Provider
@Priority(Priorities.USER)
public class RestartPendingFilter implements ContainerRequestFilter {

    public static final String CODE = "RESTART_PENDING";
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Set<String> ALLOWED = Set.of("/api/auth/login", "/api/auth/logout");

    @Inject
    ClusterSettingsService settings;

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (READS.contains(ctx.getMethod()) || !settings.restartPending()) return;
        String path = "/" + ctx.getUriInfo().getPath().replaceFirst("^/", "");
        if (ALLOWED.contains(path) || path.startsWith("/api/auth/login/") || path.startsWith("/api/webhook/")) return;
        ctx.abortWith(Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", CODE, "error", "Kontroler se ponovno pokreće s novim git remoteom; izmjene "
                        + "su moguće nakon restarta"))
                .build());
    }
}
