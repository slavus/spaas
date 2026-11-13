package net.slavus.spaas.sync;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Public;
import net.slavus.spaas.rbac.Requires;

/**
 * {@code POST /api/webhook/git} je jedina putanja koja prolazi bez sesije ({@link SessionFilter#WEBHOOK_PATH});
 * upravljanje tajnom i stanje traže prijavu.
 */
@Path("/api/webhook")
@Produces(MediaType.APPLICATION_JSON)
public class WebhookResource {

    /** Najveće tijelo poziva (GitHub šalje do 25 MB, ali push događaji su mali; ionako se ništa ne čita iz njih). */
    static final int MAX_BODY = 1024 * 1024;

    /** Najviše tijela koja se istovremeno čitaju (svako do {@link #MAX_BODY}), prije provjere potpisa. */
    static final int MAX_READERS = 4;
    private static final java.util.concurrent.Semaphore READERS = new java.util.concurrent.Semaphore(MAX_READERS);

    private static final Map<String, String> UNAUTHORIZED = Map.of("error", "Poziv webhooka nije potpisan ispravno");

    @Inject
    WebhookService webhook;

    @Public
    @POST
    @Path("/git")
    @Consumes(MediaType.WILDCARD)
    public Response receive(InputStream in,
            @HeaderParam("Content-Length") String contentLength,
            @HeaderParam("X-Hub-Signature-256") String hubSignature256,
            @HeaderParam("X-Gitea-Signature") String giteaSignature,
            @HeaderParam("X-Gitlab-Token") String gitlabToken) throws IOException {
        // javni poziv: isključen webhook ne čita tijelo, a istovremeno se čita najviše MAX_READERS tijela; ograničenje
        // učestalosti (WebhookService) dolazi tek nakon potpisa, da nepotpisani pozivi ne troše mjesto ispravnima
        WebhookService.Outcome early = webhook.precheck();
        if (early != null) return outcome(early);
        if (tooLarge(contentLength)) {
            return error(Response.Status.REQUEST_ENTITY_TOO_LARGE, "Tijelo poziva je preveliko");
        }
        if (!READERS.tryAcquire()) return outcome(WebhookService.Outcome.RATE_LIMITED);
        try {
            // sirovi bajtovi, prije ikakvog parsiranja: potpis je nad točno ovim tijelom
            byte[] body = in == null ? new byte[0] : in.readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) {
                return error(Response.Status.REQUEST_ENTITY_TOO_LARGE, "Tijelo poziva je preveliko");
            }
            return outcome(webhook.handle(body, hubSignature256, giteaSignature, gitlabToken));
        } finally {
            READERS.release();
        }
    }

    private static Response outcome(WebhookService.Outcome o) {
        return switch (o) {
            case DISABLED -> error(Response.Status.NOT_FOUND, "Webhook nije uključen");
            // detalji (errorId) su samo u logu kontrolera
            case UNAVAILABLE -> error(Response.Status.SERVICE_UNAVAILABLE, "Webhook trenutno nije dostupan");
            case REJECTED -> Response.status(Response.Status.UNAUTHORIZED).entity(UNAUTHORIZED).build();
            case RATE_LIMITED -> Response.status(429).header("Retry-After", "1")
                    .entity(Map.of("error", "Previše poziva webhooka; promjena se dohvaća u sljedećem krugu"))
                    .build();
            case ACCEPTED -> Response.accepted(Map.of("status", "sinkronizacija pokrenuta")).build();
        };
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public WebhookService.Status status() {
        return webhook.status();
    }

    /** Nova tajna (i zamjena postojeće): {@code {secret, commit}}; tajna se nikad više ne prikazuje. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/secret")
    public WebhookService.Rotated rotate(@Context ContainerRequestContext ctx) {
        return webhook.rotate(user(ctx));
    }

    /** Isključuje webhook (briše tajnu): {@code {commit}}, ili 204 kad tajne nije ni bilo. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/secret")
    public Response disable(@Context ContainerRequestContext ctx) {
        String commit = webhook.disable(user(ctx));
        return commit == null ? Response.noContent().build() : Response.ok(Map.of("commit", commit)).build();
    }

    private static boolean tooLarge(String contentLength) {
        if (contentLength == null) {
            return false;
        }
        try {
            return Long.parseLong(contentLength.strip()) > MAX_BODY;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static Response error(Response.Status status, String message) {
        return Response.status(status).entity(Map.of("error", message)).build();
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
