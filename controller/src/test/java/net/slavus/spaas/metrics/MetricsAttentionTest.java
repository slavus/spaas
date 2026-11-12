package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.repo.GitStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetricsAttentionTest {

    static final long NOW = 1_800_000_000L;

    @TempDir
    Path tmp;

    final Map<String, byte[]> files = new HashMap<>();
    final Map<String, MetricsCollector.NodeHealth> health = new HashMap<>();
    final Map<String, Long> certDays = new HashMap<>();
    final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    final NodeOps ops = new NodeOps();
    MetricsStore store;
    LatestMetrics latest;
    MetricsAttention attention;
    MetricsCollector collector;
    String head = "h1";

    @BeforeEach
    void setUp() {
        DataSource ds = MetricsDb.file(tmp.resolve("metrics.db"));
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();
        store = new MetricsStore(new MetricsDb(ds), 5000, 2000);
        latest = new LatestMetrics(store);
        latest.clock = clock;
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"));
        GitStore git = mock(GitStore.class);
        when(git.head()).thenAnswer(i -> head);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        collector = mock(MetricsCollector.class);
        when(collector.health()).thenAnswer(i -> Map.copyOf(health));
        when(collector.collectorError(anyString())).thenAnswer(i -> i.getArgument(0).equals("n2")
                ? "No such container: spaas-metrics" : null);
        CertExpiry certs = mock(CertExpiry.class);
        when(certs.daysLeft(anyString())).thenAnswer(i -> {
            Long d = certDays.get(i.<String>getArgument(0));
            return d == null ? OptionalLong.empty() : OptionalLong.of(d);
        });
        attention = new MetricsAttention(git, latest, store, collector, certs, ops,
                () -> Set.of("shop.example.com", "old.example.com"));
        attention.clock = clock;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Točka noda u {@code ts} s CPU-om, RAM-om i diskom {@code /host} u postocima (i u pohrani i kao zadnja). */
    private void point(String node, long ts, double cpu, double memPct, double diskPct) {
        long memUsed = Math.round(memPct * 10);
        long diskUsed = Math.round(diskPct * 10);
        NodePoint p = new NodePoint(node, ts, cpu, memUsed, 1000, diskUsed, 1000, 0, 0, 0);
        store.insert(List.of(p), List.of(), List.of());
        // dulji mount prvi: stavka (i ref) je ipak za najkraći mount istog datotečnog sustava
        latest.node(node, new Sample(ts, null, 0, 1000, 1000 - memUsed, List.of(new Sample.Fs("/host/opt/spaas",
                1000, diskUsed), new Sample.Fs("/host", 1000, diskUsed)), Map.of(), List.of(), Map.of(), null,
                null), p);
    }

    private static List<String> kinds(List<NodeAttention.Issue> issues) {
        return issues.stream().map(NodeAttention.Issue::kind).toList();
    }

    private static NodeAttention.Issue find(List<NodeAttention.Issue> issues, String kind) {
        return issues.stream().filter(i -> i.kind().equals(kind)).findFirst()
                .orElseThrow(() -> new AssertionError(kind + " nije u " + issues));
    }

    @Test
    void cpuUsesWindowAverage() {
        // 5 min po 15 s: jedan skok od 100 %, ostalo 20 %
        for (int i = 0; i < 20; i++) {
            point("n1", NOW - 285 + i * 15, i == 10 ? 100 : 20, 10, 10);
        }
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("node-cpu"::equals));

        for (int i = 0; i < 20; i++) {
            point("n3", NOW - 285 + i * 15, 82, 10, 10);
        }
        NodeAttention.Issue cpu = find(attention.issues("n3"), "node-cpu");
        assertEquals("warn", cpu.severity());
        assertEquals("CPU 82 % (prosjek 5 min, prag 75 %)", cpu.message());
    }

    @Test
    void memNeedsTwoSamples() {
        point("n1", NOW - 30, 5, 50, 10);
        point("n1", NOW - 15, 5, 90, 10);
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("node-mem"::equals));

        point("n1", NOW, 5, 85, 10);
        NodeAttention.Issue mem = find(attention.issues("n1"), "node-mem");
        assertEquals("warn", mem.severity());
        assertEquals("RAM 85 % (prag 75 %)", mem.message());
    }

    @Test
    void diskWarnThenError() {
        point("n1", NOW, 5, 10, 80);
        NodeAttention.Issue warn = find(attention.issues("n1"), "node-disk");
        assertEquals("warn", warn.severity());
        assertEquals("disk / 80 % (prag 75 %)", warn.message());
        assertEquals("/", warn.ref());
        // isti datotečni sustav pod dva mounta daje jednu stavku
        assertEquals(1, kinds(attention.issues("n1")).stream().filter("node-disk"::equals).count());

        point("n1", NOW + 1, 5, 10, 93);
        NodeAttention.Issue error = find(attention.issues("n1"), "node-disk");
        assertEquals("error", error.severity());
        assertEquals("disk / 93 % (prag 90 %)", error.message());
    }

    /** Disk kao df (used/(used+avail)): 1000 B, zauzeto 720, slobodno 230 (rezerva roota 50) je 76 %, ne 72 %. */
    @Test
    void diskPercentIsDfLike() {
        long ts = NOW;
        Sample.Fs fs = new Sample.Fs("/host", 1000, 720, 230);
        NodePoint p = new NodePoint("n1", ts, 5, 100, 1000, 720, 950, 0, 0, 0);
        store.insert(List.of(p), List.of(), List.of());
        latest.node("n1", new Sample(ts, null, 0, 1000, 900, List.of(fs), Map.of(), List.of(), Map.of(), null, null),
                p);
        assertEquals(75.789, latest.node("n1").orElseThrow().diskPct(), 1e-3);
        NodeAttention.Issue warn = find(attention.issues("n1"), "node-disk");
        assertEquals("disk / 76 % (prag 75 %)", warn.message());
    }

    @Test
    void hysteresisClearsBelowThresholdMinus5() {
        point("n1", NOW - 2, 5, 10, 76);
        assertTrue(kinds(attention.issues("n1")).contains("node-disk"));
        point("n1", NOW - 1, 5, 10, 73);
        assertEquals("disk / 73 % (prag 75 %)", find(attention.issues("n1"), "node-disk").message());
        point("n1", NOW, 5, 10, 69);
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("node-disk"::equals));
        // 73 bez prethodne stavke ne daje ništa
        point("n1", NOW + 1, 5, 10, 73);
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("node-disk"::equals));
    }

    @Test
    void nodeOverrideFromMonitoringYml() {
        files.put("cluster/monitoring.yml", utf8("nodes: { n1: { disk: 85 } }\n"));
        head = "h2";
        point("n1", NOW, 5, 10, 80);
        point("n3", NOW, 5, 10, 80);
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("node-disk"::equals));
        assertTrue(kinds(attention.issues("n3")).contains("node-disk"));
    }

    @Test
    void staleSampleGivesNoThresholdItems() {
        point("n1", NOW - 600, 99, 99, 99);
        point("n1", NOW - 585, 99, 99, 99);
        assertEquals(List.of(), attention.issues("n1"));
    }

    @Test
    void certExpiringOnEdgeOnly() {
        certDays.put("shop.example.com", 10L);
        certDays.put("old.example.com", 2L);
        List<NodeAttention.Issue> edge = attention.issues("edge");
        List<NodeAttention.Issue> certs = edge.stream().filter(i -> i.kind().equals("cert-expiring")).toList();
        assertEquals(2, certs.size(), edge.toString());
        assertTrue(certs.contains(new NodeAttention.Issue("cert-expiring", "warn",
                "certifikat shop.example.com istječe za 10 dana", "shop.example.com")), certs.toString());
        assertTrue(certs.contains(new NodeAttention.Issue("cert-expiring", "error",
                "certifikat old.example.com istječe za 2 dana", "old.example.com")), certs.toString());
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("cert-expiring"::equals));
        certDays.put("shop.example.com", 30L);
        assertEquals(1, kinds(attention.issues("edge")).stream().filter("cert-expiring"::equals).count());
    }

    @Test
    void unreachableIsError() {
        health.put("n1", new MetricsCollector.NodeHealth(Instant.parse("2027-01-15T10:30:00Z"), 3, "unreachable",
                null, null));
        NodeAttention.Issue i = find(attention.issues("n1"), "node-unreachable");
        assertEquals("error", i.severity());
        assertTrue(i.message().startsWith("node ne odgovara na SSH od "), i.message());
        assertTrue(i.message().contains("2027"), i.message());
    }

    @Test
    void busyNodeIsNotUnreachable() {
        health.put("n1", new MetricsCollector.NodeHealth(Instant.ofEpochSecond(NOW - 600), 5, "unreachable", null,
                null));
        ops.claim("n1", "restart noda");
        try {
            assertTrue(kinds(attention.issues("n1")).stream().noneMatch("node-unreachable"::equals));
        } finally {
            ops.release("n1");
        }
        assertTrue(kinds(attention.issues("n1")).contains("node-unreachable"));
    }

    @Test
    void caddyNotTakenOverIsNotAFault() {
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"
                + "caddy: { takenOver: false, oldProject: web, oldContainer: caddy }\n"));
        head = "h4";
        health.put("edge", new MetricsCollector.NodeHealth(Instant.ofEpochSecond(NOW), 0, "ok", null,
                "kolektor nema putanju spaas Caddyja (SPAAS_CADDY_COMPOSE)"));
        assertTrue(kinds(attention.issues("edge")).stream().noneMatch("metrics-caddy"::equals));
    }

    @Test
    void collectorProblemsAreInfoAndWarn() {
        health.put("n2", new MetricsCollector.NodeHealth(Instant.ofEpochSecond(NOW), 0, "no-collector", null, null));
        health.put("n4", new MetricsCollector.NodeHealth(Instant.ofEpochSecond(NOW), 0, "stale", 130L, null));
        health.put("edge", new MetricsCollector.NodeHealth(Instant.ofEpochSecond(NOW), 0, "ok", null,
                "Caddy: nije spaas caddy"));
        NodeAttention.Issue none = find(attention.issues("n2"), "metrics-unavailable");
        assertEquals("info", none.severity());
        assertEquals("metrike nisu dostupne (spaas-metrics ne radi): No such container: spaas-metrics",
                none.message());
        assertTrue(kinds(attention.issues("n2")).stream().noneMatch("node-unreachable"::equals));
        List<NodeAttention.Issue> n4 = attention.issues("n4");
        assertEquals("metrike nisu dostupne (spaas-metrics ne radi)", find(n4, "metrics-unavailable").message());
        NodeAttention.Issue skew = find(n4, "clock-skew");
        assertEquals("warn", skew.severity());
        assertEquals("sat noda odstupa 130 s", skew.message());
        NodeAttention.Issue caddy = find(attention.issues("edge"), "metrics-caddy");
        assertEquals("warn", caddy.severity());
        assertTrue(caddy.message().contains("nije spaas caddy"), caddy.message());
    }

    @Test
    void invalidMonitoringIsClusterIssue() {
        assertEquals(List.of(), attention.clusterIssues());
        files.put("cluster/monitoring.yml", utf8("thresholds: { disk: 80, diskCritical: 70 }\n"));
        head = "h3";
        List<Attention> cluster = attention.clusterIssues();
        assertEquals(1, cluster.size(), cluster.toString());
        assertEquals("monitoring-invalid", cluster.get(0).kind());
        assertEquals("warn", cluster.get(0).severity());
        assertTrue(cluster.get(0).message().contains("diskCritical"), cluster.get(0).message());
        // zadani pragovi i dalje vrijede
        point("n1", NOW, 5, 10, 80);
        assertTrue(kinds(attention.issues("n1")).contains("node-disk"));
    }

    @Test
    void collectorProblemsUseInstallReasonRolloutAndDiskLow() {
        health.put("n2", new MetricsCollector.NodeHealth(Instant.ofEpochSecond(NOW), 0, "no-collector", null, null));
        // razlog iz instalacije ima prednost pred „No such container“
        attention.installError = n -> Optional.of("Kolektor metrika spaas-metrics na nodeu n2 se nije pokrenuo: "
                + "not a shared mount");
        attention.rolloutProblem = n -> n.equals("n2") ? "kolektor metrika se ne može uvesti (3 pokušaja zaredom)"
                : null;

        List<NodeAttention.Issue> issues = attention.issues("n2");

        assertTrue(find(issues, "metrics-unavailable").message().contains("not a shared mount"),
                find(issues, "metrics-unavailable").message());
        assertEquals("warn", find(issues, "metrics-rollout-failed").severity());

        when(collector.diskLow()).thenReturn("na disku baze metrika ostalo je 100 MB");
        assertTrue(attention.clusterIssues().stream().anyMatch(a -> a.kind().equals("metrics-disk-low")
                && a.severity().equals("warn")), attention.clusterIssues().toString());
    }
}
