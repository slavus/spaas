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
    final Map<String, AgentAuth.NodeInfo> nodes = new java.util.concurrent.ConcurrentHashMap<>(Map.of(
            "n1", new AgentAuth.NodeInfo(true, "127.0.0.1"),
            "n2", new AgentAuth.NodeInfo(false, "127.0.0.1"),
            "far", new AgentAuth.NodeInfo(true, "10.10.0.9")));
    final List<String> samples = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    /**
     * Nova veza po zahtjevu: odbijeni zahtjevi zatvaraju vezu, pa bi klijent s bazenom veza ponekad poslao sljedeći
     * zahtjev na vezu koju poslužitelj upravo zatvara (EOF). Agent (busybox wget) ionako otvara vezu po zahtjevu.
     */
    final java.util.function.Supplier<HttpClient> clients =
            () -> HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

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
        return clients.get().send(b.build(), HttpResponse.BodyHandlers.ofString());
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

    /** Status odgovora, ili -1 kad poslužitelj zatvori vezu prije nego što klijent pročita odgovor. */
    int statusOrClosed(HttpRequest r) throws InterruptedException {
        try {
            return clients.get().send(r, HttpResponse.BodyHandlers.ofString()).statusCode();
        } catch (java.io.IOException e) {
            return -1;
        }
    }

    HttpRequest request(String path, String node, byte[] body, boolean chunked) {
        long ts = millis.get() / 1000;
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("X-Spaas-Timestamp", Long.toString(ts))
                .header("X-Spaas-Signature", AgentAuth.sign(KEY, Long.toString(ts), body));
        if (node != null) b.header("X-Spaas-Node", node);
        return b.POST(chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body))
                : HttpRequest.BodyPublishers.ofByteArray(body)).build();
    }

    @Test
    void oversized413() throws Exception {
        // Content-Length preko granice: 413 odmah, tijelo se ne čita (klijent može vidjeti i zatvorenu vezu)
        byte[] big = new byte[AgentListener.MAX_SAMPLES + 1];
        assertTrue(List.of(413, -1).contains(statusOrClosed(request("/agent/v1/samples", "n1", big, false))));
        byte[] bigEvents = new byte[AgentListener.MAX_EVENTS + 1];
        assertTrue(List.of(413, -1).contains(statusOrClosed(request("/agent/v1/events", "n1", bigEvents, false))));
        assertEquals(0, listener.bodyBytesRead(), "tijelo uz preveliki Content-Length se ne čita");
        // bez Content-Length (chunked): čitanje staje čim tijelo prijeđe granicu
        byte[] hugeChunked = new byte[AgentListener.MAX_EVENTS * 8];
        assertTrue(List.of(413, -1).contains(statusOrClosed(request("/agent/v1/events", "n1", hugeChunked, true))));
        assertTrue(listener.bodyBytesRead() <= AgentListener.MAX_EVENTS + 65536, "pročitano "
                + listener.bodyBytesRead());
        assertEquals(0, listener.inFlight());
        // gzip bomba: raspakirano veće od granice je 413
        byte[] bomb = gzip("@".repeat(AgentListener.MAX_SAMPLES_INFLATED + 1));
        assertTrue(bomb.length < AgentListener.MAX_SAMPLES);
        assertEquals(413, signed("/agent/v1/samples", "n1", bomb).statusCode());
        assertTrue(samples.isEmpty());
        assertTrue(events.isEmpty());
    }

    /**
     * Izvor koji nije wg IP noda u agent načinu (ili zahtjev bez imena noda) se odbija prije čitanja tijela: 401 i
     * zatvaranje veze, bez ijednog pročitanog bajta tijela.
     */
    @Test
    void foreignSourceRejectedBeforeBody() throws Exception {
        byte[] big = new byte[AgentListener.MAX_SAMPLES];
        for (String node : new String[] {"far", "n2", "nema", null}) {
            int code = statusOrClosed(request("/agent/v1/samples", node, big, false));
            assertTrue(code == 401 || code == -1, node + ": " + code);
            code = statusOrClosed(request("/agent/v1/events", node, big, true));
            assertTrue(code == 401 || code == -1, node + ": " + code);
        }
        assertEquals(0, listener.bodyBytesRead());
        assertEquals(0, listener.inFlight());
        assertTrue(samples.isEmpty() && events.isEmpty());
    }

    /** Najviše {@code MAX_IN_FLIGHT} tijela se čita istodobno; ostali dobivaju 503 bez čitanja tijela. */
    @Test
    void concurrentBodiesCapped() throws Exception {
        List<java.net.Socket> slow = new ArrayList<>();
        List<byte[]> rest = new ArrayList<>();
        try {
            for (int i = 0; i < AgentListener.MAX_IN_FLIGHT; i++) {
                String node = "c" + i;
                nodes.put(node, new AgentAuth.NodeInfo(true, "127.0.0.1"));
                byte[] body = ("{\"i\":" + i + "}\n" + " ".repeat(1000) + "\n").getBytes(StandardCharsets.UTF_8);
                long ts = millis.get() / 1000;
                String head = "POST /agent/v1/events HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Spaas-Node: " + node
                        + "\r\nX-Spaas-Timestamp: " + ts + "\r\nX-Spaas-Signature: "
                        + AgentAuth.sign(KEY, Long.toString(ts), body) + "\r\nContent-Length: " + body.length
                        + "\r\n\r\n";
                java.net.Socket so = new java.net.Socket("127.0.0.1", port);
                so.setSoTimeout(20_000);
                // zaglavlja i pola tijela: zahtjev drži mjesto dok tijelo ne stigne do kraja
                so.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
                so.getOutputStream().write(body, 0, 10);
                so.getOutputStream().flush();
                slow.add(so);
                rest.add(java.util.Arrays.copyOfRange(body, 10, body.length));
            }
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (listener.inFlight() < AgentListener.MAX_IN_FLIGHT && System.nanoTime() < end) Thread.sleep(20);
            assertEquals(AgentListener.MAX_IN_FLIGHT, listener.inFlight());
            long before = listener.bodyBytesRead();
            nodes.put("extra", new AgentAuth.NodeInfo(true, "127.0.0.1"));
            int code = statusOrClosed(request("/agent/v1/events", "extra", "{}\n".getBytes(StandardCharsets.UTF_8),
                    false));
            assertTrue(code == 503 || code == -1, "dodatni zahtjev: " + code);
            assertEquals(before, listener.bodyBytesRead());
            for (int i = 0; i < slow.size(); i++) {
                slow.get(i).getOutputStream().write(rest.get(i));
                slow.get(i).getOutputStream().flush();
                String status = new java.io.BufferedReader(new java.io.InputStreamReader(
                        slow.get(i).getInputStream(), StandardCharsets.US_ASCII)).readLine();
                assertTrue(status.startsWith("HTTP/1.1 204"), status);
            }
            assertEquals(AgentListener.MAX_IN_FLIGHT, events.size());
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (listener.inFlight() > 0 && System.nanoTime() < end) Thread.sleep(20);
            assertEquals(0, listener.inFlight());
        } finally {
            for (java.net.Socket so : slow) so.close();
        }
    }

    /** Sirova veza: zaglavlja zahtjeva s {@code Content-Length} i prvih {@code sent} bajtova tijela. */
    java.net.Socket slowRequest(String node, byte[] body, int sent) throws Exception {
        long ts = millis.get() / 1000;
        String head = "POST /agent/v1/events HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Spaas-Node: " + node
                + "\r\nX-Spaas-Timestamp: " + ts + "\r\nX-Spaas-Signature: " + AgentAuth.sign(KEY, Long.toString(ts), body)
                + "\r\nContent-Length: " + body.length + "\r\n\r\n";
        java.net.Socket so = new java.net.Socket("127.0.0.1", port);
        so.setSoTimeout(20_000);
        so.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
        so.getOutputStream().write(body, 0, sent);
        so.getOutputStream().flush();
        return so;
    }

    void awaitInFlight(int n) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (listener.inFlight() != n && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(n, listener.inFlight());
    }

    /** Jedan node (lokalni korisnik na nodeu bez ključa) drži najviše 2 tijela; ostali nodeovi rade dalje. */
    @Test
    void perNodeInFlightCapped() throws Exception {
        byte[] body = "{}\n".repeat(100).getBytes(StandardCharsets.UTF_8);
        try (java.net.Socket a = slowRequest("n1", body, 10); java.net.Socket b = slowRequest("n1", body, 10)) {
            awaitInFlight(AgentListener.MAX_IN_FLIGHT_PER_NODE);
            int third = statusOrClosed(request("/agent/v1/events", "n1", "{}\n".getBytes(StandardCharsets.UTF_8),
                    false));
            assertTrue(third == 503 || third == -1, "treći od istog noda: " + third);
            nodes.put("c9", new AgentAuth.NodeInfo(true, "127.0.0.1"));
            assertEquals(204, statusOrClosed(request("/agent/v1/events", "c9", "{\"x\":1}\n"
                    .getBytes(StandardCharsets.UTF_8), false)));
        }
    }

    /** Zahtjev koji ne završi u roku (spori klijent) zatvara vezu i oslobađa mjesto. */
    @Test
    void slowRequestHitsDeadline() throws Exception {
        listener.requestDeadlineMs = 500;
        byte[] body = "{}\n".repeat(100).getBytes(StandardCharsets.UTF_8);
        try (java.net.Socket so = slowRequest("n1", body, 10)) {
            awaitInFlight(1);
            awaitInFlight(0);
            assertEquals(-1, so.getInputStream().read(), "veza zatvorena");
        }
    }

    /**
     * Veza s adrese koja nije wg IP nijednog noda u agent načinu zatvara se odmah pri prihvatu, pa spori klijenti
     * (slowloris) ne drže utičnice; odbijeni zahtjevi poznatih adresa dobivaju {@code Connection: close}.
     */
    @Test
    void foreignConnectionClosedAtAccept() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        vertx = Vertx.vertx();
        AgentAuth onlyFar = new AgentAuth(nodes::get, n -> KEY, ip -> ip.equals("10.10.0.9"));
        listener = new AgentListener(vertx, onlyFar, (n, b) -> samples.add(n), (n, b) -> events.add(n), millis::get);
        port = listener.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        try (java.net.Socket so = new java.net.Socket("127.0.0.1", port)) {
            so.setSoTimeout(5_000);
            so.getOutputStream().write("POST /agent/v1/events HTTP/1.1\r\nHost: x\r\n".getBytes(
                    StandardCharsets.US_ASCII));
            assertEquals(-1, so.getInputStream().read(), "veza zatvorena bez odgovora");
        } catch (java.net.SocketException e) {
            // reset je također zatvaranje
        }
        assertEquals(0, listener.bodyBytesRead());
    }

    @Test
    void rejectClosesConnection() throws Exception {
        HttpResponse<String> r = post("/agent/v1/samples", "far", NOW, "v1=00", gzip("x"));
        assertEquals(401, r.statusCode());
        assertEquals("close", r.headers().firstValue("connection").orElse(""));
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
        HttpResponse<String> get = clients.get().send(HttpRequest.newBuilder(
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
