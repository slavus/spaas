package net.slavus.spaas.dev;

import io.quarkus.arc.profile.IfBuildProfile;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

/**
 * Samo za razvoj (profili dev i stack): stranice GUI-ja otvorene na Quarkusu (:8080) preusmjerava na Vite (:5173).
 * Vert.x odbija sirove {@code [ ]} u putanji, a SvelteKit u dev načinu tako učitava module stranica s parametrom
 * ({@code /src/routes/services/[name]/+page.svelte}), pa bi detalj servisa na :8080 pukao. API ({@code /api}) i
 * Quarkus ({@code /q}) ostaju na :8080; preusmjeravaju se samo HTML navigacije preglednika.
 */
@IfBuildProfile(anyOf = {"dev", "stack"})
@ApplicationScoped
public class DevGuiRedirect {

    static final int VITE_PORT = 5173;

    void routes(@Observes Router router) {
        router.route().order(-1000).handler(ctx -> {
            var req = ctx.request();
            String path = req.path();
            String accept = req.getHeader("Accept");
            boolean page = req.method() == HttpMethod.GET && accept != null && accept.contains("text/html")
                    && !path.startsWith("/api") && !path.startsWith("/q/");
            String host = req.authority() == null ? null : req.authority().host();
            if (!page || host == null) {
                ctx.next();
                return;
            }
            String query = req.query() == null ? "" : "?" + req.query();
            ctx.response().setStatusCode(302)
                    .putHeader("Location", "http://" + host + ":" + VITE_PORT + path + query)
                    .end();
        });
    }
}
