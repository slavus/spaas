package net.slavus.spaas.setup;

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
 * {@code X-Forwarded-For}) 404 kao da ruta ne postoji; nakon {@value #MAX_PER_MINUTE} pogrešnih tokena u minuti (za
 * sve klijente zajedno; iza Dockerova NAT-a su ionako ista adresa) 429 {@code SETUP_RATE_LIMITED}; pogrešan ili prazan
 * token 401 {@code SETUP_TOKEN_INVALID}. Ispravni zahtjevi (ponovno učitavanje, probe) se ne broje. Kontroler je
 * objavljen samo na localhostu hosta (SSH tunel); token sam ne otkriva ništa ni u jednom odgovoru.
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

    /** Vremena pogrešnih tokena u zadnjoj minuti. */
    private final Deque<Long> failures = new ArrayDeque<>();
    LongSupplier clock = System::nanoTime;

    @Public
    @GET
    public Response info(@Context HttpHeaders headers) {
        return guard(headers).orElseGet(() -> Response.ok(service.info()).build());
    }

    @Public
    @POST
    @Path("/repo-probe")
    public Response probe(@Context HttpHeaders headers, SetupService.RepoProbeRequest req) {
        return guard(headers).orElseGet(() -> Response.ok(service.probe(req)).build());
    }

    @Public
    @POST
    public Response setup(@Context HttpHeaders headers, SetupService.SetupRequest req) {
        return guard(headers).orElseGet(() -> {
            try {
                return Response.accepted(service.run(req)).build();
            } catch (SetupService.SetupBusyException e) {
                return json(Response.Status.CONFLICT, e.getMessage(), SetupService.CODE_RUNNING, null);
            } catch (SetupService.SetupNotRequiredException e) {
                return notFound();
            }
        });
    }

    private Optional<Response> guard(HttpHeaders headers) {
        boolean proxied = headers.getHeaderString("X-Forwarded-For") != null
                || headers.getHeaderString(ProxySecret.SECRET_HEADER) != null
                || headers.getHeaderString(ProxySecret.CLIENT_IP_HEADER) != null;
        if (proxied || !state.required()) return Optional.of(notFound());
        long wait = blockedFor();
        if (wait > 0) {
            return Optional.of(json(Response.Status.TOO_MANY_REQUESTS, "Previše pogrešnih tokena postavljanja; pokušaj"
                    + " za " + wait + " s", RATE_LIMITED, wait));
        }
        if (!state.tokenMatches(headers.getHeaderString(HEADER))) {
            recordFailure();
            return Optional.of(json(Response.Status.UNAUTHORIZED, "Token postavljanja nije ispravan: otvori"
                    + " poveznicu koju je ispisao install.sh", TOKEN_INVALID, null));
        }
        return Optional.empty();
    }

    /** 0 kad pogrešnih tokena u zadnjoj minuti ima manje od ograničenja, inače sekunde do prvog mjesta. */
    private synchronized long blockedFor() {
        long now = clock.getAsLong();
        while (!failures.isEmpty() && now - failures.peekFirst() >= WINDOW_NANOS) failures.pollFirst();
        if (failures.size() < MAX_PER_MINUTE) return 0;
        return Math.max(1, (WINDOW_NANOS - (now - failures.peekFirst()) + 999_999_999L) / 1_000_000_000L);
    }

    private synchronized void recordFailure() {
        failures.addLast(clock.getAsLong());
    }

    /** Samo testovi. */
    synchronized void resetLimitForTests() {
        failures.clear();
    }

    private static Response notFound() {
        return Response.status(Response.Status.NOT_FOUND).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", "Ne postoji")).build();
    }

    private static Response json(Response.Status status, String message, String code, Long retryAfter) {
        Response.ResponseBuilder b = Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", message, "code", code));
        if (retryAfter != null) b.header("Retry-After", retryAfter);
        return b.build();
    }
}
