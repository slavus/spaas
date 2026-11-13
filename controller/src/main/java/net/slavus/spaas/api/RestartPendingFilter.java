package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.AuthResource;
import net.slavus.spaas.change.ClusterSettingsService;
import net.slavus.spaas.change.RestartPendingException;
import net.slavus.spaas.sync.WebhookResource;
import org.jboss.resteasy.reactive.server.ServerRequestFilter;
import org.jboss.resteasy.reactive.server.SimpleResourceInfo;

/**
 * Dok kontroler čeka restart nakon promjene git remotea ili nadogradnje samog spaasa ({@link
 * net.slavus.spaas.change.ControllerRestart}), izmjene se odbijaju s 409 {@code RESTART_PENDING}: radna
 * kopija još gura na stari remote, pa bi nova izmjena mogla ostati samo tamo. Čitanja prolaze, kao i metode koje ne
 * commitaju u git ({@link #ALLOWED}, po resursu i metodi, ne po putanji): cijela prijava (lozinka, TOTP, upis TOTP-a),
 * odjava, lozinka i jezik korisnika, „prikaži kao“ i izlaz iz njega te webhook (samo dohvat). Commitovi poslova koji
 * još rade idu na novi remote prije izlaza ({@link ClusterSettingsService#pushToNewRemote()}). Poslovi se ne mogu
 * otkazati kroz API, pa za to nema iznimke.
 */
public class RestartPendingFilter {

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    /** {@code Klasa#metoda} resursa koje ne mijenjaju git. */
    static final Set<String> ALLOWED = Set.of(
            key(AuthResource.class, "login"), key(AuthResource.class, "totp"), key(AuthResource.class, "enroll"),
            key(AuthResource.class, "logout"), key(AuthResource.class, "password"),
            key(AuthResource.class, "setLang"), key(AuthResource.class, "viewAs"),
            key(AuthResource.class, "endViewAs"), key(WebhookResource.class, "receive"));

    @Inject
    ClusterSettingsService settings;

    @Inject
    net.slavus.spaas.change.ControllerRestart restart;

    static String key(Class<?> type, String method) {
        return type.getName() + "#" + method;
    }

    @ServerRequestFilter(priority = Priorities.USER)
    public Optional<Response> filter(ContainerRequestContext ctx, SimpleResourceInfo info) {
        if (READS.contains(ctx.getMethod())) return Optional.empty();
        Optional<String> other = restart == null ? Optional.empty() : restart.reason();
        if (!settings.restartPending() && other.isEmpty()) return Optional.empty();
        if (info != null && info.getResourceClass() != null
                && ALLOWED.contains(key(info.getResourceClass(), info.getMethodName()))) {
            return Optional.empty();
        }
        return Optional.of(Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", RestartPendingException.CODE, "error", other.map(r -> "Kontroler se ponovno "
                        + "pokreće (" + r + "); izmjene su moguće nakon restarta").orElse("Kontroler se ponovno "
                        + "pokreće s novim git remoteom; izmjene su moguće nakon restarta")))
                .build());
    }
}
