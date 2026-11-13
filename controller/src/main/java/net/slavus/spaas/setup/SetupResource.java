package net.slavus.spaas.setup;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.rbac.Public;

/**
 * Čarobnjak postavljanja, bez sesije ({@link Public}): svaki zahtjev traži zaglavlje {@value #HEADER} s tokenom iz
 * {@code /opt/spaas/.env}. Redom: kad postavljanje nije potrebno (ili zahtjev dolazi kroz proxy, npr. Caddy s
 * {@code X-Forwarded-For}) 404 kao da ruta ne postoji; najviše {@value #MAX_PER_MINUTE} zahtjeva u minuti za sve
 * klijente zajedno (429 {@code SETUP_RATE_LIMITED}, prije provjere tokena); pogrešan ili prazan token 401
 * {@code SETUP_TOKEN_INVALID}. Kontroler je u načinu postavljanja objavljen samo na {@code 127.0.0.1:8080} hosta (SSH
 * tunel); token sam ne otkriva ništa ni u jednom odgovoru.
 */
@Path("/api/setup")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.inject.Singleton
public class SetupResource {

    public static final String HEADER = "X-Spaas-Setup-Token";
    static final int MAX_PER_MINUTE = 5;
    static final String TOKEN_INVALID = "SETUP_TOKEN_INVALID";
    static final String RATE_LIMITED = "SETUP_RATE_LIMITED";
    private static final long WINDOW_NANOS = 60_000_000_000L;

    @Inject
    SetupState state;

    @Inject
    SetupService service;

    /** Vremena zahtjeva u zadnjoj minuti (svi klijenti; iza Dockerovog NAT-a su ionako ista adresa). */
    private final Deque<Long> recent = new ArrayDeque<>();
    LongSupplier clock = System::nanoTime;

    @Public
    @GET
    public Response info(@Context HttpHeaders headers, @Context HttpServerRequest http) {
        return guard(headers, http).orElseGet(() -> Response.ok(service.info()).build());
    }

    @Public
    @POST
    @Path("/repo-probe")
    public Response probe(@Context HttpHeaders headers, @Context HttpServerRequest http,
            SetupService.RepoProbeRequest req) {
        return guard(headers, http).orElseGet(() -> Response.ok(service.probe(req)).build());
    }

    @Public
    @POST
    public Response setup(@Context HttpHeaders headers, @Context HttpServerRequest http,
            SetupService.SetupRequest req) {
        return guard(headers, http).orElseGet(() -> {
            try {
                return Response.accepted(service.run(req)).build();
            } catch (SetupService.SetupBusyException e) {
                return json(Response.Status.CONFLICT, e.getMessage(), SetupService.CODE_RUNNING, null);
            }
        });
    }

    private Optional<Response> guard(HttpHeaders headers, HttpServerRequest http) {
        boolean proxied = headers.getHeaderString("X-Forwarded-For") != null
                || headers.getHeaderString(ProxySecret.SECRET_HEADER) != null
                || headers.getHeaderString(ProxySecret.CLIENT_IP_HEADER) != null;
        if (proxied || !state.required()) {
            return Optional.of(Response.status(Response.Status.NOT_FOUND).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "Ne postoji")).build());
        }
        long wait = admit();
        if (wait > 0) {
            return Optional.of(json(Response.Status.TOO_MANY_REQUESTS, "Previše zahtjeva postavljanja; pokušaj za "
                    + wait + " s", RATE_LIMITED, wait));
        }
        if (!state.tokenMatches(headers.getHeaderString(HEADER))) {
            return Optional.of(json(Response.Status.UNAUTHORIZED, "Token postavljanja nije ispravan: otvori"
                    + " poveznicu koju je ispisao install.sh", TOKEN_INVALID, null));
        }
        return Optional.empty();
    }

    /** 0 kad je zahtjev dopušten, inače sekunde do sljedećeg mjesta u prozoru. */
    private synchronized long admit() {
        long now = clock.getAsLong();
        while (!recent.isEmpty() && now - recent.peekFirst() >= WINDOW_NANOS) recent.pollFirst();
        if (recent.size() >= MAX_PER_MINUTE) {
            return Math.max(1, (WINDOW_NANOS - (now - recent.peekFirst()) + 999_999_999L) / 1_000_000_000L);
        }
        recent.addLast(now);
        return 0;
    }

    /** Samo testovi. */
    synchronized void resetLimitForTests() {
        recent.clear();
    }

    private static Response json(Response.Status status, String message, String code, Long retryAfter) {
        Response.ResponseBuilder b = Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", message, "code", code));
        if (retryAfter != null) b.header("Retry-After", retryAfter);
        return b.build();
    }
}
