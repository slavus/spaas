package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.vertx.core.Vertx;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
import javax.sql.DataSource;
import net.slavus.spaas.agent.AgentAuth;
import net.slavus.spaas.agent.AgentListener;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Slušatelj agenta spojen na pravi upis ({@link AgentListener#samplesHandler} → {@link MetricsCollector#ingest}):
 * preveliko ili neispravno tijelo ne upisuje ništa i ne daje pažnju „metrike nedostupne“ za zdrav node.
 */
class AgentIngestTest {

    static final long NOW = MetricsCollectorTest.NOW;
    static final byte[] KEY = "a2V5LW5vZGEtbjEtMzItYmFqdGEtbmFzdW1pY25vLXh4eA==".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path tmp;

    DataSource ds;
    MetricsCollector collector;
    Vertx vertx;
    int port;
    final AtomicLong millis = new AtomicLong(NOW * 1000);
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws Exception {
        ds = MetricsDb.file(tmp.resolve("metrics.db"));
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();
        MetricsStore store = new MetricsStore(new MetricsDb(ds), 5000, 2000);
        LatestMetrics latest = new LatestMetrics(store);
        Map<String, byte[]> files = new HashMap<>();
        files.put("cluster.yml", ("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n")
                .getBytes(StandardCharsets.UTF_8));
        files.put("nodes/edge.yml", "name: edge\naddress: 10.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n"
                .getBytes(StandardCharsets.UTF_8));
        files.put("nodes/n1.yml", "name: n1\naddress: 10.0.0.2\nhostKey: SHA256:x\nwgIp: 127.0.0.1\nmode: agent\n"
                .getBytes(StandardCharsets.UTF_8));
        GitStore git = mock(GitStore.class);
        when(git.head()).thenReturn("h1");
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        NodeOps ops = new NodeOps();
        ContainerStatusCache cache = new ContainerStatusCache(git, n -> {
            throw new IllegalStateException("bez SSH-a");
        }, ops);
        collector = new MetricsCollector(store, latest, cache, n -> {
            throw new IllegalStateException("bez SSH-a");
        }, git, ops, Set::of, true, Duration.ofSeconds(60), Runnable::run);
        collector.clock = java.time.Clock.fixed(java.time.Instant.ofEpochSecond(NOW), java.time.ZoneOffset.UTC);
        vertx = Vertx.vertx();
        AgentAuth auth = new AgentAuth(n -> n.equals("n1") ? new AgentAuth.NodeInfo(true, "127.0.0.1") : null,
                n -> KEY);
        AgentListener listener = new AgentListener(vertx, auth, AgentListener.samplesHandler(collector),
                (n, b) -> {}, millis::get);
        port = listener.start("127.0.0.1", 0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    static byte[] gzip(byte[] b) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(b);
        }
        return out.toByteArray();
    }

    static byte[] b64(byte[] b) {
        return Base64.getEncoder().encode(b);
    }

    int post(byte[] body) throws Exception {
        millis.addAndGet(500); // ispod granice zahtjeva u sekundi
        long ts = millis.get() / 1000;
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/agent/v1/samples"))
                .header("X-Spaas-Node", "n1").header("X-Spaas-Timestamp", Long.toString(ts))
                .header("X-Spaas-Signature", AgentAuth.sign(KEY, Long.toString(ts), body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    long rows() throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM node_raw")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void badBodiesWriteNothing() throws Exception {
        String valid = MetricsCollectorTest.sample(NOW - 30) + MetricsCollectorTest.sample(NOW - 15);
        assertEquals(204, post(b64(gzip(valid.getBytes(StandardCharsets.UTF_8)))));
        assertEquals(1, rows());

        // ispravan početak pa gzip bomba: 413 i ništa novo (raspakira se u ograničen međuspremnik prije upisa)
        byte[] prefix = (MetricsCollectorTest.sample(NOW - 5) + MetricsCollectorTest.sample(NOW))
                .getBytes(StandardCharsets.UTF_8);
        byte[] bomb = Arrays.copyOf(prefix, prefix.length + AgentListener.MAX_SAMPLES_INFLATED);
        Arrays.fill(bomb, prefix.length, bomb.length, (byte) '#');
        byte[] bombBody = b64(gzip(bomb));
        assertTrue(bombBody.length < 2 * 1024 * 1024);
        assertEquals(413, post(bombBody));
        assertEquals(1, rows());

        // nije base64, nije gzip, prekinut gzip: 400 i ništa
        assertEquals(400, post("nije base64!".getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, post(b64("nije gzip".getBytes(StandardCharsets.UTF_8))));
        byte[] gz = gzip(prefix);
        assertEquals(400, post(b64(Arrays.copyOf(gz, gz.length / 2))));
        assertEquals(1, rows());

        // loši pushevi ne znače da kolektor ne radi
        assertNull(collector.collectorError("n1"));
        assertEquals("ok", collector.health().get("n1").state());
        assertEquals(204, post(b64(gzip(prefix))));
        assertEquals(3, rows());
    }
}
