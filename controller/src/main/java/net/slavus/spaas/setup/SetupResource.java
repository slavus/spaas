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
 * {@code /apps/spaas/.env}. Redom: kad postavljanje nije potrebno (ili zahtjev dolazi kroz proxy, npr. Caddy s
 * {@code X-Forwarded-For}, ili s adrese koja nije localhost ni Dockerov gateway kontejnera, tj. ne kroz SSH tunel)
 * 404 kao da ruta ne postoji; nakon {@value #MAX_PER_MINUTE} pogrešnih tokena u minuti s iste adrese 429
 * {@code SETUP_RATE_LIMITED}; pogrešan ili prazan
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

    /** Vremena pogrešnih tokena u zadnjoj minuti, po adresi klijenta. */
    private final Map<String, Deque<Long>> failures = new java.util.HashMap<>();
    /** Najviše adresa u ograničenju (zaštita memorije); najstarija se zaboravlja. */
    static final int MAX_TRACKED = 1024;
    LongSupplier clock = System::nanoTime;
    /** Gatewayevi kontejnera (Dockerov NAT/proxy za objavljeni port 127.0.0.1:8080 hosta). */
    java.util.function.Supplier<java.util.Set<String>> gateways = SetupResource::routeGateways;

    @Public
    @GET
    public Response info(@Context HttpHeaders headers, @Context io.vertx.core.http.HttpServerRequest http) {
        return guard(headers, peer(http)).orElseGet(() -> Response.ok(service.info()).build());
    }

    @Public
    @POST
    @Path("/repo-probe")
    public Response probe(@Context HttpHeaders headers, @Context io.vertx.core.http.HttpServerRequest http,
            SetupService.RepoProbeRequest req) {
        return guard(headers, peer(http)).orElseGet(() -> Response.ok(service.probe(req)).build());
    }

    @Public
    @POST
    public Response setup(@Context HttpHeaders headers, @Context io.vertx.core.http.HttpServerRequest http,
            SetupService.SetupRequest req) {
        return guard(headers, peer(http)).orElseGet(() -> {
            try {
                return Response.accepted(service.run(req)).build();
            } catch (SetupService.SetupBusyException e) {
                return json(Response.Status.CONFLICT, e.getMessage(), SetupService.CODE_RUNNING, null);
            } catch (SetupService.SetupNotRequiredException e) {
                return notFound();
            }
        });
    }

    private static String peer(io.vertx.core.http.HttpServerRequest http) {
        return http == null || http.remoteAddress() == null ? null : http.remoteAddress().hostAddress();
    }

    Optional<Response> guard(HttpHeaders headers, String peer) {
        boolean proxied = headers.getHeaderString("X-Forwarded-For") != null
                || headers.getHeaderString(ProxySecret.SECRET_HEADER) != null
                || headers.getHeaderString(ProxySecret.CLIENT_IP_HEADER) != null;
        if (proxied || !viaTunnel(peer) || !state.required()) return Optional.of(notFound());
        long wait = blockedFor(peer);
        if (wait > 0) {
            return Optional.of(json(Response.Status.TOO_MANY_REQUESTS, "Previše pogrešnih tokena postavljanja; pokušaj"
                    + " za " + wait + " s", RATE_LIMITED, wait));
        }
        if (!state.tokenMatches(headers.getHeaderString(HEADER))) {
            recordFailure(peer);
            return Optional.of(json(Response.Status.UNAUTHORIZED, "Token postavljanja nije ispravan: otvori"
                    + " poveznicu koju je ispisao install.sh", TOKEN_INVALID, null));
        }
        return Optional.empty();
    }

    /** Localhost ili gateway kontejnera: veza je došla kroz port objavljen na 127.0.0.1 hosta (SSH tunel). */
    private boolean viaTunnel(String peer) {
        if (peer == null) return false;
        String p = peer.startsWith("::ffff:") && peer.indexOf('.') > 0 ? peer.substring(7) : peer;
        if (p.equals("::1") || p.equals("0:0:0:0:0:0:0:1") || p.startsWith("127.")) return true;
        return gateways.get().contains(p);
    }

    /** IPv4 gatewayevi iz tablice ruta kontejnera ({@code /proc/net/route}); prazno kad je nema. */
    static java.util.Set<String> routeGateways() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of("/proc/net/route"))) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 3 || !f[2].matches("[0-9A-Fa-f]{8}") || f[2].equals("00000000")) continue;
                long g = Long.parseLong(f[2], 16);
                out.add((g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff));
            }
        } catch (java.io.IOException | RuntimeException e) {
            return java.util.Set.of();
        }
        return out;
    }

    /** 0 kad pogrešnih tokena s adrese u zadnjoj minuti ima manje od ograničenja, inače sekunde do prvog mjesta. */
    private synchronized long blockedFor(String peer) {
        long now = clock.getAsLong();
        failures.values().forEach(d -> {
            while (!d.isEmpty() && now - d.peekFirst() >= WINDOW_NANOS) d.pollFirst();
        });
        failures.values().removeIf(Deque::isEmpty);
        Deque<Long> d = failures.get(peer);
        if (d == null || d.size() < MAX_PER_MINUTE) return 0;
        return Math.max(1, (WINDOW_NANOS - (now - d.peekFirst()) + 999_999_999L) / 1_000_000_000L);
    }

    private synchronized void recordFailure(String peer) {
        if (!failures.containsKey(peer) && failures.size() >= MAX_TRACKED) {
            failures.remove(failures.keySet().iterator().next());
        }
        failures.computeIfAbsent(peer, k -> new ArrayDeque<>()).addLast(clock.getAsLong());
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
