package net.slavus.spaas.agent;

import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.zip.GZIPInputStream;
import net.slavus.spaas.metrics.MetricsCollector;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Zaseban HTTP poslužitelj za agente nodeova ({@code spaas.agent.port}, zadano 7080; na edgeu objavljen kao
 * {@code 7080}, a nodeovi ga zovu preko wg0 na {@code <wg IP edgea>:7080}). Nije GUI ni API: nema sesije, CSRF-a ni
 * JAX-RS-a, samo dvije rute, a sve ostalo je 404.
 * <ul>
 *   <li>{@code POST /agent/v1/samples}: base64(gzip(uzorci)) kolektora (format iz plana 8, isto kao izlaz
 *       {@code spaas-metrics read}; busybox wget ne šalje binarno tijelo), najviše 2 MiB (raspakirano 4 MiB), u
 *       {@link MetricsCollector#ingest};</li>
 *   <li>{@code POST /agent/v1/events}: JSON redovi {@code docker events}, najviše 256 KiB, u {@link AgentEvents}.</li>
 * </ul>
 * Prije čitanja tijela izvor veze mora biti wg IP noda u agent načinu imenovanog u {@code X-Spaas-Node} (inače 401
 * bez spremanja tijela; veći ostatak zatvara vezu), pa neprijavljeni klijent (javna adresa na edgeu s vatrozidom
 * {@code deferred}, kontejner na mreži {@code edge}) ne može slati tijela ni trošiti memoriju. Zaglavlja {@code X-Spaas-Node},
 * {@code X-Spaas-Timestamp} i {@code X-Spaas-Signature} zatim provjerava {@link AgentAuth}
 * (uz izvornu IP adresu veze; zaglavlja proxyja se ne čitaju). Odgovori: 204; 401 za svaki neuspjeh autentikacije, uvijek
 * isto tijelo {@code {"error":"unauthorized"}}; 409 ponovljen zahtjev; 413 preveliko tijelo; 429 više od 4 zahtjeva u
 * sekundi po nodeu; 503 više od 8 tijela odjednom (2 po nodeu); 400 neispravno tijelo. Veze s adresa koje nisu
 * wg IP noda u agent načinu zatvaraju se pri prihvatu, a zahtjev ima rok od 15 s. Tijelo odgovora nikad ne sadrži ništa iz zahtjeva.
 */
@Startup
@ApplicationScoped
public class AgentListener {

    private static final Logger LOG = Logger.getLogger(AgentListener.class);

    public static final String SAMPLES = "/agent/v1/samples";
    public static final String EVENTS = "/agent/v1/events";
    static final int MAX_SAMPLES = 2 * 1024 * 1024;
    /**
     * Raspakirani uzorci jednog zahtjeva (u memoriji prije upisa); uzorak je 10–50 KiB, a push nosi jedan uzorak, pa je
     * ovo zaostatak od stotinjak uzoraka.
     */
    public static final int MAX_SAMPLES_INFLATED = 4 * 1024 * 1024;
    static final int MAX_EVENTS = 256 * 1024;
    static final int RATE_PER_SECOND = 4;
    /** Najviše tijela koja se istodobno čitaju i obrađuju (heap kontrolera je 256 MiB). */
    static final int MAX_IN_FLIGHT = 8;
    /** Najviše tijela jednog noda odjednom (lokalni korisnik na nodeu bez ključa ne zauzme sva mjesta). */
    static final int MAX_IN_FLIGHT_PER_NODE = 2;
    /** Rok cijelog zahtjeva (zaglavlja do odgovora); spori klijent se zatvara. */
    volatile long requestDeadlineMs = 15_000;
    /** Osvježavanje snimke nodeova (adrese za prihvat veza i provjera izvora). */
    static final long REFRESH_MS = 2_000;

    static final String UNAUTHORIZED = "{\"error\":\"unauthorized\"}";
    private static final String NOT_FOUND = "{\"error\":\"not found\"}";
    private static final String REPLAY = "{\"error\":\"replay\"}";
    private static final String TOO_LARGE = "{\"error\":\"too large\"}";
    private static final String TOO_MANY = "{\"error\":\"too many requests\"}";
    private static final String BAD_REQUEST = "{\"error\":\"bad request\"}";
    private static final String UNAVAILABLE = "{\"error\":\"unavailable\"}";

    /** Obrada tijela provjerenog zahtjeva; {@link IOException} je neispravno tijelo (400), {@link TooLarge} 413. */
    @FunctionalInterface
    public interface Handler {
        void handle(String node, byte[] body) throws IOException;
    }

    /** Raspakirano tijelo je veće od granice. */
    public static final class TooLarge extends IOException {
        public TooLarge() {
            super("tijelo je preveliko", null);
        }
    }

    private final Vertx vertx;
    private final AgentAuth auth;
    private final Handler samples;
    private final Handler events;
    private final LongSupplier millis;
    private final Map<String, long[]> rate = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong bodyBytesRead = new java.util.concurrent.atomic.AtomicLong();
    private volatile HttpServer server;
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> perNode = new ConcurrentHashMap<>();
    private volatile long refreshTimer = -1;

    private boolean enabled;
    private String host = "0.0.0.0";
    private int port = 7080;

    @Inject
    public AgentListener(Vertx vertx, AgentAuth auth, MetricsCollector collector, AgentEvents agentEvents,
            @ConfigProperty(name = "spaas.agent.enabled", defaultValue = "true") boolean enabled,
            @ConfigProperty(name = "spaas.agent.host", defaultValue = "0.0.0.0") String host,
            @ConfigProperty(name = "spaas.agent.port", defaultValue = "7080") int port) {
        this(vertx, auth, samplesHandler(collector),
                (node, body) -> agentEvents.accept(node, AgentEvents.parse(body)), System::currentTimeMillis);
        this.enabled = enabled;
        this.host = host;
        this.port = port;
    }

    public AgentListener(Vertx vertx, AgentAuth auth, Handler samples, Handler events, LongSupplier millis) {
        this.vertx = vertx;
        this.auth = auth;
        this.samples = samples;
        this.events = events;
        this.millis = millis;
    }

    @PostConstruct
    void startOnBoot() {
        if (!enabled) return;
        start(host, port).onSuccess(p -> LOG.infof("Slušatelj agenata na %s:%d", host, p))
                .onFailure(e -> LOG.errorf("Slušatelj agenata na %s:%d se nije pokrenuo: %s (nodeovi u agent "
                        + "načinu ostaju na SSH čitanju)", host, port, e.getMessage()));
    }

    @PreDestroy
    void stop() {
        cancelRefresh();
        HttpServer s = server;
        if (s != null) s.close();
    }

    private void cancelRefresh() {
        long t = refreshTimer;
        if (t >= 0) vertx.cancelTimer(t);
        refreshTimer = -1;
    }

    /** Pokreće poslužitelj; vraća stvarni port (za {@code 0} slučajni). */
    public Future<Integer> start(String host, int port) {
        HttpServerOptions o = new HttpServerOptions().setHost(host).setPort(port).setIdleTimeout(30)
                .setMaxInitialLineLength(1024).setMaxHeaderSize(8192).setCompressionSupported(false)
                .setDecompressionSupported(false).setHttp2ClearTextEnabled(false);
        // snimka nodeova za provjeru izvora prije tijela (event loop ne čita repo): odmah i svakih 10 s
        Runnable refresh = () -> vertx.executeBlocking(() -> {
            auth.refresh();
            return null;
        }, false).onFailure(e -> LOG.debugf("Snimka nodeova za agente nije osvježena: %s", e.getMessage()));
        return vertx.executeBlocking(() -> {
            auth.refresh();
            return null;
        }, false).recover(e -> Future.succeededFuture()).compose(v -> vertx.createHttpServer(o)
                .connectionHandler(c -> {
                    // samo wg IP-ovi nodeova u agent načinu: ostali (javna adresa, mreža edge) se zatvaraju odmah,
                    // pa ne drže utičnice ni međuspremnike zaglavlja (slowloris)
                    if (c.remoteAddress() == null || !auth.isAgentIp(c.remoteAddress().hostAddress())) c.close();
                })
                .requestHandler(this::handle).listen()).map(s -> {
                    server = s;
                    cancelRefresh();
                    refreshTimer = vertx.setPeriodic(REFRESH_MS, id -> refresh.run());
                    return s.actualPort();
                });
    }

    /**
     * Sve provjere koje ne trebaju tijelo idu prije čitanja tijela: ruta (404), izvor mora biti wg IP noda u agent
     * načinu iz {@code X-Spaas-Node} (401 bez čitanja tijela), {@code Content-Length} preko granice (413), više od
     * {@value #RATE_PER_SECOND} zahtjeva u sekundi po nodeu (429) i najviše {@value #MAX_IN_FLIGHT} tijela (po nodeu
     * {@value #MAX_IN_FLIGHT_PER_NODE}) koja se čitaju
     * istodobno (503). Tijelo bez {@code Content-Length} prestaje se čitati čim prijeđe granicu (413).
     */
    private void handle(HttpServerRequest req) {
        long deadline = vertx.setTimer(requestDeadlineMs, id -> {
            if (!req.response().ended()) req.connection().close();
        });
        req.response().endHandler(v -> vertx.cancelTimer(deadline));
        req.response().closeHandler(v -> vertx.cancelTimer(deadline));
        boolean isSamples = SAMPLES.equals(req.path());
        boolean isEvents = EVENTS.equals(req.path());
        if (req.method() != HttpMethod.POST || !(isSamples || isEvents)) {
            reject(req, 404, NOT_FOUND);
            return;
        }
        String node = req.getHeader("X-Spaas-Node");
        String ip = req.remoteAddress() == null ? null : AgentAuth.normalizeIp(req.remoteAddress().hostAddress());
        AgentAuth.NodeInfo info = node == null ? null : auth.cached(node);
        if (info == null || !info.agent() || info.wgIp() == null || !info.wgIp().equals(ip)) {
            LOG.debugf("Zahtjev agenta s %s odbijen prije tijela", ip);
            reject(req, 401, UNAUTHORIZED);
            return;
        }
        int limit = isSamples ? MAX_SAMPLES : MAX_EVENTS;
        long length = contentLength(req);
        if (length > limit) {
            reject(req, 413, TOO_LARGE);
            return;
        }
        if (!allow(node)) {
            reject(req, 429, TOO_MANY);
            return;
        }
        java.util.concurrent.atomic.AtomicInteger mine = perNode.computeIfAbsent(node,
                k -> new java.util.concurrent.atomic.AtomicInteger());
        if (inFlight.incrementAndGet() > MAX_IN_FLIGHT | mine.incrementAndGet() > MAX_IN_FLIGHT_PER_NODE) {
            inFlight.decrementAndGet();
            mine.decrementAndGet();
            reject(req, 503, UNAVAILABLE);
            return;
        }
        java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                inFlight.decrementAndGet();
                mine.decrementAndGet();
            }
        };
        req.connection().closeHandler(v -> release.run());
        Buffer body = Buffer.buffer((int) Math.max(0, Math.min(length, limit)));
        boolean[] over = {false};
        req.handler(chunk -> {
            if (over[0]) return;
            bodyBytesRead.addAndGet(chunk.length());
            if (body.length() + chunk.length() > limit) {
                over[0] = true;
                release.run();
                reject(req, 413, TOO_LARGE);
            } else {
                body.appendBuffer(chunk);
            }
        });
        req.exceptionHandler(e -> {
            release.run();
            LOG.debugf("Zahtjev agenta prekinut: %s", e.getMessage());
        });
        req.endHandler(v -> {
            if (over[0]) return;
            process(req, node, ip, isSamples ? samples : events, body.getBytes(), release);
        });
    }

    private static long contentLength(HttpServerRequest req) {
        String cl = req.getHeader("Content-Length");
        if (cl == null) return -1;
        try {
            return Long.parseLong(cl.strip());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private void process(HttpServerRequest req, String node, String ip, Handler handler, byte[] body,
            Runnable release) {
        String ts = req.getHeader("X-Spaas-Timestamp");
        String sig = req.getHeader("X-Spaas-Signature");
        if (ts == null || sig == null) {
            release.run();
            respond(req, 401, UNAUTHORIZED);
            return;
        }
        long now = millis.getAsLong() / 1000;
        vertx.executeBlocking(() -> {
            AgentAuth.Result r = auth.verify(node, ts, sig, body, ip, now);
            if (r == AgentAuth.Result.REPLAY) return 409;
            if (r != AgentAuth.Result.OK) {
                LOG.debugf("Zahtjev agenta odbijen: %s (%s)", r, ip);
                return 401;
            }
            try {
                handler.handle(node, body);
                return 204;
            } catch (TooLarge e) {
                return 413;
            } catch (IOException e) {
                LOG.debugf("Neispravno tijelo agenta noda %s: %s", node, e.getMessage());
                return 400;
            }
        }, false).onComplete(ar -> {
            release.run();
            if (ar.failed()) {
                LOG.warnf("Zahtjev agenta nije obrađen: %s", ar.cause().toString());
                respond(req, 503, UNAVAILABLE);
                return;
            }
            int code = ar.result();
            respond(req, code, switch (code) {
                case 204 -> null;
                case 409 -> REPLAY;
                case 413 -> TOO_LARGE;
                case 400 -> BAD_REQUEST;
                default -> UNAUTHORIZED;
            });
        });
    }

    /**
     * Najviše {@value #RATE_PER_SECOND} zahtjeva u sekundi po nodeu. Ključevi su samo nodeovi koji su prošli provjeru
     * izvora (nodeovi u agent načinu), pa je tablica ograničena brojem nodeova.
     */
    boolean allow(String node) {
        long now = millis.getAsLong();
        long[] w = rate.compute(node, (k, v) -> {
            if (v == null || now - v[0] >= 1000 || now < v[0]) return new long[] {now, 1};
            v[1]++;
            return v;
        });
        return w[1] <= RATE_PER_SECOND;
    }

    /** Najviše toliko bajtova odbijenog zahtjeva se odbaci prije zatvaranja (inače se veza zatvara odmah). */
    static final int REJECT_DISCARD = 64 * 1024;

    /**
     * Odgovor bez spremanja i obrade tijela. Mali ostatak tijela (do {@value #REJECT_DISCARD} B) se samo odbaci i veza
     * ostaje (zatvaranje s nepročitanim podacima šalje RST, pa bi klijent izgubio odgovor); veći ostatak zatvara vezu
     * odmah. Neaktivna veza se zatvara nakon 30 s (idle timeout).
     */
    private void reject(HttpServerRequest req, int status, String json) {
        if (req.response().ended() || req.response().closed()) return;
        if (!req.isEnded()) {
            long[] discarded = {0};
            req.handler(chunk -> {
                discarded[0] += chunk.length();
                if (discarded[0] > REJECT_DISCARD) req.connection().close();
            });
            req.exceptionHandler(e -> req.connection().close());
            req.resume();
        }
        req.response().setStatusCode(status).putHeader("Content-Type", "application/json")
                .putHeader("Connection", "close").end(json);
    }

    /** Bajtovi tijela predani obradi (testovi: odbijeni zahtjevi se ne čitaju). */
    long bodyBytesRead() {
        return bodyBytesRead.get();
    }

    /** Tijela koja se upravo čitaju ili obrađuju. */
    int inFlight() {
        return inFlight.get();
    }

    private static void respond(HttpServerRequest req, int status, String json) {
        if (req.response().ended() || req.response().closed()) return;
        req.response().setStatusCode(status);
        if (json == null) {
            req.response().end();
        } else {
            req.response().putHeader("Content-Type", "application/json").end(json);
        }
    }

    // ---------------------------------------------------------------- uzorci

    /**
     * Obrada uzoraka u produkciji: base64(gzip) se najprije cijelo raspakira u ograničen međuspremnik
     * ({@value #MAX_SAMPLES_INFLATED} B; više je {@link TooLarge}, neispravno je {@link IOException}), pa se tek onda
     * upisuje. Neispravan push tako ne upiše ništa i ne broji se kao greška upisa (pažnja „metrike nedostupne“);
     * greška samog upisa (baza) je 503.
     */
    public static Handler samplesHandler(MetricsCollector collector) {
        return (node, body) -> {
            byte[] text = samples(body, MAX_SAMPLES_INFLATED);
            MetricsCollector.ReadResult r;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(text),
                    StandardCharsets.UTF_8))) {
                r = collector.ingest(node, reader, MetricsCollector.SOURCE_AGENT);
            }
            if (r.error() != null) throw new IllegalStateException(r.error());
        };
    }

    /** Raspakirani uzorci iz base64(gzip), najviše {@code limit} bajtova (testovi i provjere). */
    static byte[] samples(byte[] body, int limit) throws IOException {
        try (Limited in = new Limited(new GZIPInputStream(base64(body)), limit)) {
            return in.readAllBytes();
        }
    }

    /** base64 tijela (bez završnih praznina); neispravan base64 je {@link IOException}. */
    private static InputStream base64(byte[] body) throws IOException {
        int end = body.length;
        while (end > 0 && Character.isWhitespace(body[end - 1])) end--;
        try {
            return new ByteArrayInputStream(java.util.Base64.getDecoder().decode(java.util.Arrays.copyOf(body, end)));
        } catch (IllegalArgumentException e) {
            throw new IOException("tijelo nije base64", e);
        }
    }

    /** Tok koji nakon {@code limit} bajtova baca {@link TooLarge} (i pamti to). */
    private static final class Limited extends FilterInputStream {
        private long left;
        volatile boolean over;

        Limited(InputStream in, long limit) {
            super(in);
            this.left = limit;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0 && --left < 0) throw tooLarge();
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                left -= n;
                if (left < 0) throw tooLarge();
            }
            return n;
        }

        private TooLarge tooLarge() {
            over = true;
            return new TooLarge();
        }
    }
}
