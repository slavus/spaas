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
 *       {@code spaas-metrics read}; busybox wget ne šalje binarno tijelo), najviše 2 MiB (raspakirano 16 MiB), u
 *       {@link MetricsCollector#ingest};</li>
 *   <li>{@code POST /agent/v1/events}: JSON redovi {@code docker events}, najviše 256 KiB, u {@link AgentEvents}.</li>
 * </ul>
 * Zaglavlja {@code X-Spaas-Node}, {@code X-Spaas-Timestamp} i {@code X-Spaas-Signature} provjerava {@link AgentAuth}
 * (uz izvornu IP adresu veze; zaglavlja proxyja se ne čitaju). Odgovori: 204; 401 za svaki neuspjeh autentikacije, uvijek
 * isto tijelo {@code {"error":"unauthorized"}}; 409 ponovljen zahtjev; 413 preveliko tijelo; 429 više od 4 zahtjeva u
 * sekundi po nodeu (i adresi); 400 neispravno tijelo. Tijelo odgovora nikad ne sadrži ništa iz zahtjeva.
 */
@Startup
@ApplicationScoped
public class AgentListener {

    private static final Logger LOG = Logger.getLogger(AgentListener.class);

    public static final String SAMPLES = "/agent/v1/samples";
    public static final String EVENTS = "/agent/v1/events";
    static final int MAX_SAMPLES = 2 * 1024 * 1024;
    static final int MAX_SAMPLES_INFLATED = 16 * 1024 * 1024;
    static final int MAX_EVENTS = 256 * 1024;
    /** Preko ovoliko puta granice tijelo se više ni ne čita: veza se zatvara bez odgovora. */
    static final int DRAIN_FACTOR = 4;
    static final int RATE_PER_SECOND = 4;
    private static final int RATE_KEYS_MAX = 10_000;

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
    private volatile HttpServer server;

    private boolean enabled;
    private String host = "0.0.0.0";
    private int port = 7080;

    @Inject
    public AgentListener(Vertx vertx, AgentAuth auth, MetricsCollector collector, AgentEvents agentEvents,
            @ConfigProperty(name = "spaas.agent.enabled", defaultValue = "true") boolean enabled,
            @ConfigProperty(name = "spaas.agent.host", defaultValue = "0.0.0.0") String host,
            @ConfigProperty(name = "spaas.agent.port", defaultValue = "7080") int port) {
        this(vertx, auth, (node, body) -> ingest(collector, node, body),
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
        HttpServer s = server;
        if (s != null) s.close();
    }

    /** Pokreće poslužitelj; vraća stvarni port (za {@code 0} slučajni). */
    public Future<Integer> start(String host, int port) {
        HttpServerOptions o = new HttpServerOptions().setHost(host).setPort(port).setIdleTimeout(30)
                .setMaxInitialLineLength(1024).setMaxHeaderSize(8192).setCompressionSupported(false)
                .setDecompressionSupported(false);
        return vertx.createHttpServer(o).requestHandler(this::handle).listen().map(s -> {
            server = s;
            return s.actualPort();
        });
    }

    private void handle(HttpServerRequest req) {
        boolean isSamples = SAMPLES.equals(req.path());
        boolean isEvents = EVENTS.equals(req.path());
        if (req.method() != HttpMethod.POST || !(isSamples || isEvents)) {
            respond(req, 404, NOT_FOUND);
            return;
        }
        int limit = isSamples ? MAX_SAMPLES : MAX_EVENTS;
        Buffer body = Buffer.buffer();
        long[] seen = {0};
        req.handler(chunk -> {
            seen[0] += chunk.length();
            if (seen[0] > (long) limit * DRAIN_FACTOR) {
                req.connection().close();
            } else if (seen[0] <= limit) {
                body.appendBuffer(chunk);
            }
        });
        req.exceptionHandler(e -> LOG.debugf("Zahtjev agenta prekinut: %s", e.getMessage()));
        req.endHandler(v -> {
            if (seen[0] > limit) {
                respond(req, 413, TOO_LARGE);
            } else {
                process(req, isSamples ? samples : events, body.getBytes());
            }
        });
    }

    private void process(HttpServerRequest req, Handler handler, byte[] body) {
        String node = req.getHeader("X-Spaas-Node");
        String ts = req.getHeader("X-Spaas-Timestamp");
        String sig = req.getHeader("X-Spaas-Signature");
        String ip = req.remoteAddress() == null ? null : req.remoteAddress().hostAddress();
        if (node == null || ts == null || sig == null || ip == null) {
            respond(req, 401, UNAUTHORIZED);
            return;
        }
        if (!allow(node + "@" + ip)) {
            respond(req, 429, TOO_MANY);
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

    /** Najviše {@value #RATE_PER_SECOND} zahtjeva u sekundi po ključu (node i adresa). */
    boolean allow(String key) {
        long now = millis.getAsLong();
        if (rate.size() > RATE_KEYS_MAX) rate.clear();
        long[] w = rate.compute(key, (k, v) -> {
            if (v == null || now - v[0] >= 1000 || now < v[0]) return new long[] {now, 1};
            v[1]++;
            return v;
        });
        return w[1] <= RATE_PER_SECOND;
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
     * base64(gzip(uzorci)) u {@link MetricsCollector#ingest}; raspakirano tijelo veće od granice je {@link TooLarge}.
     */
    static void ingest(MetricsCollector collector, String node, byte[] body) throws IOException {
        Limited in = new Limited(new GZIPInputStream(base64(body)), MAX_SAMPLES_INFLATED);
        MetricsCollector.ReadResult r;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            r = collector.ingest(node, reader, MetricsCollector.SOURCE_AGENT);
        }
        if (in.over) throw new TooLarge();
        if (r.error() != null) throw new IOException(r.error());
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
