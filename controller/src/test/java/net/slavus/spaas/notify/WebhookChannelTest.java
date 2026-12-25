package net.slavus.spaas.notify;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.metrics.MonitoringConfig;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Webhook prema lokalnom Vert.x poslužitelju (host u {@code allowHosts}, adresa iz lažnog DNS-a). */
class WebhookChannelTest {

    static final String HOST = "hooks.test";
    static final String SECRET = "tajna-za-potpis";
    static final ObjectMapper JSON = Mappers.json();
    static final Instant NOW = Instant.parse("2026-11-12T10:00:00Z");

    @TempDir
    Path tmp;

    Vertx vertx;
    HttpServer server;
    int port;
    final List<Received> received = new CopyOnWriteArrayList<>();
    volatile Handler<HttpServerRequest> reply = r -> r.response().setStatusCode(204).end();

    record Received(String path, Map<String, String> headers, byte[] body) {}

    @BeforeEach
    void start() throws Exception {
        vertx = Vertx.vertx();
        server = vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(b -> {
            Map<String, String> h = new ConcurrentHashMap<>();
            req.headers().forEach(e -> h.put(e.getKey().toLowerCase(), e.getValue()));
            received.add(new Received(req.uri(), h, b.getBytes()));
            reply.handle(req);
        }));
        port = server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS)
                .actualPort();
    }

    @AfterEach
    void stop() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** Ime {@value #HOST} uvijek daje 127.0.0.1 (veza ide na provjerenu adresu, ne na ponovno razrješavanje). */
    static InetAddress[] loopback(String host) throws java.net.UnknownHostException {
        if (!host.equals(HOST)) throw new java.net.UnknownHostException(host);
        return new InetAddress[] {InetAddress.getByAddress(HOST, new byte[] {127, 0, 0, 1})};
    }

    WebhookChannel channel(String path, String secret, String format, int totalMs) {
        return new WebhookChannel("http://" + HOST + ":" + port + path, secret, format, "prod",
                "https://spaas.example.com/", List.of(HOST), "10.100.0.0/24", vertx, WebhookChannelTest::loopback,
                true, 1000, totalMs);
    }

    static Message message() {
        AttentionItem i = new AttentionItem("node:node-disk:web1:/", AttentionItem.NODE, "node-disk", "warn", "web1",
                "web1", null, "/", "disk / 80 % (prag 75 %)", Instant.parse("2026-11-12T09:58:00Z"));
        return new Message("prod", Message.OPEN, List.of(i), NOW);
    }

    @Test
    void signatureIsHmacOfBody() throws Exception {
        channel("/hook?x=1", SECRET, "generic", 10_000).send(message());
        assertEquals(1, received.size());
        Received r = received.get(0);
        assertEquals("/hook?x=1", r.path());
        // Host je ime (ne adresa na koju je veza otvorena)
        assertEquals(HOST + ":" + port, r.headers().get("host"));
        assertEquals("open", r.headers().get("x-spaas-event"));
        assertEquals("application/json", r.headers().get("content-type"));
        // potpis: HMAC-SHA256(tajna, timestamp + "." + tijelo), timestamp u zaglavlju
        String ts = r.headers().get("x-spaas-timestamp");
        assertEquals(String.valueOf(NOW.getEpochSecond()), ts);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
        assertEquals("sha256=" + java.util.HexFormat.of().formatHex(mac.doFinal(r.body())),
                r.headers().get("x-spaas-signature"));

        JsonNode body = JSON.readTree(r.body());
        assertEquals("prod", body.get("cluster").asText());
        assertEquals("open", body.get("event").asText());
        assertEquals(NOW.toString(), body.get("sentAt").asText(), "potpis pokriva i vrijeme slanja");
        JsonNode item = body.get("items").get(0);
        assertEquals("node:node-disk:web1:/", item.get("key").asText());
        assertEquals("node-disk", item.get("kind").asText());
        assertEquals("warn", item.get("severity").asText());
        assertEquals("web1", item.get("subject").asText());
        assertEquals("disk / 80 % (prag 75 %)", item.get("message").asText());
        assertEquals("2026-11-12T09:58:00Z", item.get("since").asText());

        // bez tajne nema potpisa
        received.clear();
        channel("/hook", null, "generic", 10_000).send(message());
        assertFalse(received.get(0).headers().containsKey("x-spaas-signature"));
    }

    /** PKCS12 s ključem i certifikatom za {@code dns}. */
    Path keystore(String dns) throws Exception {
        Path ks = tmp.resolve(dns + ".p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-dname", "CN=" + dns, "-ext", "san=dns:" + dns, "-keystore", ks.toString(), "-storetype", "PKCS12",
                "-storepass", "changeit").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        return ks;
    }

    @Test
    void tlsVerifiesCertificateAndNameOnPinnedAddress() throws Exception {
        Path good = keystore(HOST);
        Path other = keystore("drugi.test");
        List<String> sni = new CopyOnWriteArrayList<>();
        for (Path ks : List.of(good, other)) {
            HttpServer tls = vertx.createHttpServer(new io.vertx.core.http.HttpServerOptions().setSsl(true)
                    .setSni(true).setKeyCertOptions(new io.vertx.core.net.PfxOptions().setPath(ks.toString())
                            .setPassword("changeit")))
                    .requestHandler(r -> {
                        sni.add(String.valueOf(r.connection().indicatedServerName()));
                        r.response().setStatusCode(204).end();
                    });
            int tlsPort = tls.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS).actualPort();
            WebhookChannel ch = new WebhookChannel("https://" + HOST + ":" + tlsPort + "/hook", null, "generic",
                    "prod", null, List.of(HOST), null, vertx, WebhookChannelTest::loopback, true, 2000,
                    5000);
            // bez povjerenja u CA: certifikat se ne prihvaća (nema trustAll)
            Notifier.SendFailed untrusted = assertThrows(Notifier.SendFailed.class, () -> ch.send(message()));
            assertFalse(untrusted.reason().startsWith("HTTP"), untrusted.reason());
            ch.trust = new io.vertx.core.net.PfxOptions().setPath(ks.toString()).setPassword("changeit");
            if (ks == good) {
                ch.send(message()); // ime iz URL-a odgovara certifikatu, iako je veza na 127.0.0.1
                assertEquals(List.of(HOST), sni, "SNI je ime, ne adresa");
            } else {
                // certifikat vjerodostojan, ali za drugo ime: provjera imena ga odbija
                Notifier.SendFailed wrongName = assertThrows(Notifier.SendFailed.class, () -> ch.send(message()));
                assertFalse(wrongName.reason().startsWith("HTTP"), wrongName.reason());
                assertEquals(1, sni.size(), sni.toString());
            }
            tls.close();
        }
    }

    @Test
    void textFormat() throws Exception {
        channel("/slack", null, "text", 10_000).send(message());
        JsonNode body = JSON.readTree(received.get(0).body());
        assertEquals(1, body.size(), body.toString());
        assertEquals("[spaas prod] 1 stavka treba pažnju\nwarn web1: disk / 80 % (prag 75 %)\n\n"
                + "https://spaas.example.com/\n", body.get("text").asText());

        // oznake Slacka/Mattermosta iz poruke stavke ne vrijede: & < > su zamijenjeni
        received.clear();
        AttentionItem evil = new AttentionItem("service:x:a", "service", "x", "error", "a & <b>", null, null, null,
                "<!channel> <https://zlo.example|klikni>", NOW);
        channel("/slack", SECRET, "text", 10_000).send(new Message("prod", Message.OPEN, List.of(evil), NOW));
        String text = JSON.readTree(received.get(0).body()).get("text").asText();
        assertTrue(text.contains("error a &amp; &lt;b&gt;: &lt;!channel&gt; &lt;https://zlo.example|klikni&gt;"), text);
        assertFalse(text.contains("<!channel>"), text);
        // potpis i za text format pokriva vrijeme
        assertEquals(String.valueOf(NOW.getEpochSecond()), received.get(0).headers().get("x-spaas-timestamp"));
        assertEquals("sha256=" + WebhookChannel.signature(SECRET, String.valueOf(NOW.getEpochSecond()),
                received.get(0).body()), received.get(0).headers().get("x-spaas-signature"));
    }

    @Test
    void redirectNotFollowed() {
        reply = r -> {
            if (r.path().equals("/hook")) {
                r.response().setStatusCode(303).putHeader("Location", "http://" + HOST + ":" + port + "/drugdje").end();
            } else {
                r.response().setStatusCode(204).end();
            }
        };
        Notifier.SendFailed e = assertThrows(Notifier.SendFailed.class,
                () -> channel("/hook", null, "generic", 10_000).send(message()));
        assertEquals("HTTP 303", e.reason());
        assertEquals(List.of("/hook"), received.stream().map(Received::path).toList());
    }

    @Test
    void timeoutAfter10s() {
        assertEquals(10_000, WebhookChannel.TOTAL_MS);
        assertEquals(5_000, WebhookChannel.CONNECT_MS);
        reply = r -> {}; // nikad ne odgovori
        long start = System.nanoTime();
        Notifier.SendFailed e = assertThrows(Notifier.SendFailed.class,
                () -> channel("/hook", null, "generic", 700).send(message()));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(e.reason().contains("Timeout"), e.reason());
        assertTrue(ms < 5_000, "ukupno ograničenje vrijedi i kad poslužitelj šuti: " + ms + " ms");
    }

    @Test
    void errorNeverContainsWebhookUrl() {
        String token = "T0K3N-abcdef1234567890";
        String path = "/bot" + token + "/sendMessage?chat_id=42";
        // primatelj vraća grešku s URL-om i tokenom u tijelu i zaglavlju
        reply = r -> r.response().setStatusCode(500).putHeader("X-Echo", r.uri())
                .end("{\"error\":\"bad token " + token + " at " + r.uri() + "\"}");
        List<String> logged = new CopyOnWriteArrayList<>();
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override
            public void publish(LogRecord rec) {
                Object[] params = rec.getParameters();
                logged.add(rec.getMessage() + (params == null ? "" : List.of(params).toString())
                        + (rec.getThrown() == null ? "" : rec.getThrown().toString()));
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        Logger root = Logger.getLogger("");
        root.addHandler(capture);
        try {
            NotifyState state = new NotifyState(TestDb.create(tmp.resolve("t.db")));
            WebhookChannel ch = channel(path, SECRET, "generic", 10_000);
            Notifier n = new Notifier(() -> List.of(message().items().get(0)),
                    () -> new Notifier.Settings(MonitoringConfig.defaults(), null, "prod", null, null),
                    () -> NotifySecrets.Values.NONE, (s, v) -> List.of(ch), state, Clock.fixed(NOW, ZoneOffset.UTC));
            n.evaluate(); // prvo uključivanje: zbirna poruka odmah

            List<String> errors = new ArrayList<>();
            state.log().forEach(l -> errors.add(String.valueOf(l.error())));
            assertEquals(List.of("HTTP 500"), errors);
            Notifier.SendFailed e = assertThrows(Notifier.SendFailed.class, () -> ch.send(message()));
            errors.add(e.reason());
            errors.add(String.valueOf(e.getMessage()));
            // veza odbijena (nitko ne sluša)
            WebhookChannel refused = new WebhookChannel("http://" + HOST + ":1" + path, SECRET, "generic", "prod",
                    null, List.of(HOST), null, vertx, WebhookChannelTest::loopback, true, 1000, 2000);
            Notifier.SendFailed e2 = assertThrows(Notifier.SendFailed.class, () -> refused.send(message()));
            errors.add(e2.reason());
            // neispravan URL i host koji se ne razrješava
            for (String bad : List.of("http://" + HOST + ":" + port + "/a b" + token, "https://nema" + token
                    + ".invalid/x")) {
                WebhookChannel c = new WebhookChannel(bad, SECRET, "generic", "prod", null, List.of(), null, vertx,
                        WebhookChannelTest::loopback, true, 1000, 2000);
                errors.add(assertThrows(Notifier.SendFailed.class, () -> c.send(message())).reason());
            }
            assertTrue(state.attention().isEmpty());
            for (String s : errors) {
                assertFalse(s.contains(token) || s.contains("sendMessage") || s.contains(SECRET), s);
            }
            assertTrue(logged.stream().anyMatch(s -> s.contains("HTTP 500")), "log je uhvaćen: " + logged);
            for (String s : logged) {
                assertFalse(s.contains(token) || s.contains("sendMessage") || s.contains(SECRET), s);
            }
            assertTrue(ch.toString().indexOf(token) < 0);
        } finally {
            root.removeHandler(capture);
        }
    }
}
