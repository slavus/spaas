package net.slavus.spaas.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.Vertx;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Slušatelj agenta na slučajnom portu (127.0.0.1), s pravim HTTP klijentom; uzorci i događaji idu u popise. */
class AgentListenerTest {

    static final byte[] KEY = "a2V5LW5vZGEtbjEtMzItYmFqdGEtbmFzdW1pY25vLXh4eA==".getBytes(StandardCharsets.UTF_8);
    static final String KEY_TEXT = new String(KEY, StandardCharsets.UTF_8);
    static final long NOW = 1_800_000_000L;

    Vertx vertx;
    AgentListener listener;
    int port;
    final AtomicLong millis = new AtomicLong(NOW * 1000);
    final Map<String, AgentAuth.NodeInfo> nodes = new HashMap<>(Map.of(
            "n1", new AgentAuth.NodeInfo(true, "127.0.0.1"),
            "n2", new AgentAuth.NodeInfo(false, "127.0.0.1"),
            "far", new AgentAuth.NodeInfo(true, "10.10.0.9")));
    final List<String> samples = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void start() throws Exception {
        vertx = Vertx.vertx();
        AgentAuth auth = new AgentAuth(nodes::get, n -> KEY);
        listener = new AgentListener(vertx, auth,
                (node, body) -> samples.add(node + ":" + new String(AgentListener.samples(body,
                        AgentListener.MAX_SAMPLES_INFLATED), StandardCharsets.UTF_8)),
                (node, body) -> events.add(node + ":" + new String(body, StandardCharsets.UTF_8)),
                millis::get);
        port = listener.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void stop() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** Tijelo uzoraka kao ga šalje kolektor: base64(gzip). */
    static byte[] gzip(String s) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(s.getBytes(StandardCharsets.UTF_8));
        }
        return java.util.Base64.getEncoder().encode(out.toByteArray());
    }

    HttpResponse<String> post(String path, String node, long ts, String sig, byte[] body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (node != null) b.header("X-Spaas-Node", node);
        b.header("X-Spaas-Timestamp", Long.toString(ts));
        if (sig != null) b.header("X-Spaas-Signature", sig);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> signed(String path, String node, byte[] body) throws Exception {
        long ts = millis.get() / 1000;
        return post(path, node, ts, AgentAuth.sign(KEY, Long.toString(ts), body), body);
    }

    @Test
    void validSampleIngested() throws Exception {
        byte[] body = gzip("@sample 1800000000 1\n@end\n");
        HttpResponse<String> r = signed("/agent/v1/samples", "n1", body);
        assertEquals(204, r.statusCode(), r.body());
        assertEquals(List.of("n1:@sample 1800000000 1\n@end\n"), samples);
        byte[] ev = "{\"Action\":\"die\"}\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(204, signed("/agent/v1/events", "n1", ev).statusCode());
        assertEquals(List.of("n1:{\"Action\":\"die\"}\n"), events);
        // neispravno tijelo (nije base64 ni gzip) je 400 i ništa se ne upisuje
        HttpResponse<String> bad = signed("/agent/v1/samples", "n1", "nije gzip".getBytes(StandardCharsets.UTF_8));
        assertEquals(400, bad.statusCode());
        bad = signed("/agent/v1/samples", "n1", "bmlqZSBnemlw\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(400, bad.statusCode());
        assertEquals(1, samples.size());
    }

    @Test
    void wrongSignature401() throws Exception {
        byte[] body = gzip("x");
        long ts = NOW;
        String other = AgentAuth.sign("drugi-kljuc".getBytes(StandardCharsets.UTF_8), Long.toString(ts), body);
        HttpResponse<String> r = post("/agent/v1/samples", "n1", ts, other, body);
        assertEquals(401, r.statusCode());
        assertEquals("{\"error\":\"unauthorized\"}", r.body());
        assertEquals(401, post("/agent/v1/samples", "n1", ts, null, body).statusCode());
        assertEquals(401, post("/agent/v1/samples", null, ts, AgentAuth.sign(KEY, Long.toString(ts), body), body)
                .statusCode());
        // zastarjeli timestamp
        String old = AgentAuth.sign(KEY, Long.toString(ts - 1000), body);
        assertEquals(401, post("/agent/v1/samples", "n1", ts - 1000, old, body).statusCode());
        assertTrue(samples.isEmpty());
    }

    @Test
    void ipMismatch401() throws Exception {
        HttpResponse<String> r = signed("/agent/v1/samples", "far", gzip("x"));
        assertEquals(401, r.statusCode());
        assertEquals("{\"error\":\"unauthorized\"}", r.body());
        assertTrue(samples.isEmpty());
    }

    @Test
    void sshModeNode401() throws Exception {
        HttpResponse<String> r = signed("/agent/v1/events", "n2", "{}\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(401, r.statusCode());
        assertEquals("{\"error\":\"unauthorized\"}", r.body());
        assertEquals(401, signed("/agent/v1/events", "nema", "{}\n".getBytes(StandardCharsets.UTF_8)).statusCode());
        assertTrue(events.isEmpty());
    }

    @Test
    void replay409() throws Exception {
        byte[] body = gzip("@sample 1800000000 1\n@end\n");
        long ts = NOW;
        String sig = AgentAuth.sign(KEY, Long.toString(ts), body);
        assertEquals(204, post("/agent/v1/samples", "n1", ts, sig, body).statusCode());
        millis.addAndGet(2000);
        HttpResponse<String> again = post("/agent/v1/samples", "n1", ts, sig, body);
        assertEquals(409, again.statusCode());
        assertFalse(again.body().contains(KEY_TEXT));
        assertEquals(1, samples.size());
    }

    @Test
    void oversized413() throws Exception {
        byte[] big = new byte[AgentListener.MAX_SAMPLES + 1];
        assertEquals(413, signed("/agent/v1/samples", "n1", big).statusCode());
        byte[] bigEvents = new byte[AgentListener.MAX_EVENTS + 1];
        assertEquals(413, signed("/agent/v1/events", "n1", bigEvents).statusCode());
        // bez Content-Length (chunked): granica se provjerava i dok tijelo stiže
        HttpRequest chunked = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/agent/v1/events"))
                .header("X-Spaas-Node", "n1").header("X-Spaas-Timestamp", Long.toString(NOW))
                .header("X-Spaas-Signature", "v1=00")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bigEvents))).build();
        assertEquals(413, http.send(chunked, HttpResponse.BodyHandlers.ofString()).statusCode());
        // gzip bomba: raspakirano veće od granice je 413
        byte[] bomb = gzip("@".repeat(AgentListener.MAX_SAMPLES_INFLATED + 1));
        assertTrue(bomb.length < AgentListener.MAX_SAMPLES);
        assertEquals(413, signed("/agent/v1/samples", "n1", bomb).statusCode());
        assertTrue(samples.isEmpty());
        assertTrue(events.isEmpty());
    }

    @Test
    void rateLimited429() throws Exception {
        List<Integer> codes = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            byte[] ev = ("{\"i\":" + i + "}\n").getBytes(StandardCharsets.UTF_8);
            codes.add(signed("/agent/v1/events", "n1", ev).statusCode());
        }
        assertEquals(List.of(204, 204, 204, 204, 429, 429), codes);
        assertEquals(4, events.size());
        // sljedeća sekunda: opet prolazi
        millis.addAndGet(1000);
        assertEquals(204, signed("/agent/v1/events", "n1", "{\"i\":9}\n".getBytes(StandardCharsets.UTF_8))
                .statusCode());
    }

    @Test
    void unknownPath404() throws Exception {
        for (String path : List.of("/", "/api/nodes", "/agent/v1/other", "/agent/v1/samples/", "/q/health")) {
            assertEquals(404, signed(path, "n1", gzip("x")).statusCode(), path);
        }
        HttpResponse<String> get = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/agent/v1/samples")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, get.statusCode());
        assertTrue(samples.isEmpty());
    }

    @Test
    void errorBodyNeverEchoesKey() throws Exception {
        byte[] body = gzip("x");
        List<HttpResponse<String>> rs = new ArrayList<>();
        rs.add(post("/agent/v1/samples", "n1", NOW, "v1=" + KEY_TEXT, body));
        rs.add(post("/agent/v1/samples", KEY_TEXT, NOW, AgentAuth.sign(KEY, Long.toString(NOW), body), body));
        rs.add(signed("/agent/v1/samples", "far", body));
        rs.add(signed("/agent/v1/samples", "n2", body));
        for (HttpResponse<String> r : rs) {
            assertEquals(401, r.statusCode());
            assertEquals("{\"error\":\"unauthorized\"}", r.body());
            assertFalse(r.body().contains(KEY_TEXT));
            r.headers().map().forEach((k, v) -> assertFalse(v.toString().contains(KEY_TEXT), k));
        }
    }
}
