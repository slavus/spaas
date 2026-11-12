package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetricsStoreTest {

    /** Djeljivo s 300 i s 240: granice odsječaka padaju na okrugle trenutke. */
    static final long NOW = 1_800_000_000L;
    static final long DAY = 86_400L;

    @TempDir
    Path tmp;

    DataSource ds;
    MetricsStore store;

    @BeforeEach
    void setUp() {
        ds = MetricsDb.file(tmp.resolve("metrics.db"));
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();
        store = new MetricsStore(new MetricsDb(ds), 5000);
    }

    static NodePoint node(long ts, double cpu) {
        return new NodePoint("n1", ts, cpu, 512, 1024, 10, 100, 1000, 2000, 0.5);
    }

    private long count(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void exec(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static long nonNull(Points p) {
        return p.values().stream().filter(Objects::nonNull).count();
    }

    @Test
    void insertIsIdempotent() throws Exception {
        store.insert(List.of(node(NOW, 10)), List.of(), List.of());
        store.insert(List.of(node(NOW, 10)), List.of(), List.of());
        assertEquals(1, count("SELECT count(*) FROM node_raw"));
        assertEquals(1, count("SELECT count(*) FROM series"));
    }

    @Test
    void rangeUpTo24hUsesRaw() {
        List<NodePoint> pts = new ArrayList<>();
        for (long ts = NOW - 600; ts <= NOW; ts += 15) {
            pts.add(node(ts, 40));
        }
        store.insert(pts, List.of(), List.of());
        Points h1 = store.node("n1", Range.H1, NOW).get("cpu");
        assertEquals(15, h1.step());
        assertTrue(nonNull(h1) >= 40, "sirovi podaci u rasponu 1 h");
        assertTrue(nonNull(store.node("n1", Range.H24, NOW).get("cpu")) > 0, "24 h čita sirove retke");
        // bez rollupa petominutna tablica je prazna, pa raspon iznad 24 h nema točaka
        assertEquals(0, nonNull(store.node("n1", Range.D7, NOW).get("cpu")));
        Points mem = store.node("n1", Range.H1, NOW).get("mem");
        assertEquals(50.0, mem.values().get(mem.values().size() - 1), 1e-9, "mem u %");
        assertEquals(10.0, store.node("n1", Range.H1, NOW).get("disk").values().get(mem.values().size() - 1), 1e-9);
    }

    @Test
    void rangeOver24hUses5m() throws Exception {
        List<NodePoint> pts = new ArrayList<>();
        for (long ts = NOW - 3 * 3600; ts < NOW - 2 * 3600; ts += 15) {
            pts.add(node(ts, 20));
        }
        store.insert(pts, List.of(), List.of());
        store.rollup(NOW);
        exec("DELETE FROM node_raw");
        assertEquals(0, nonNull(store.node("n1", Range.H24, NOW).get("cpu")), "24 h ne čita *_5m");
        Points d7 = store.node("n1", Range.D7, NOW).get("cpu");
        assertEquals(1800, d7.step());
        assertTrue(nonNull(d7) > 0, "7 d čita *_5m");
        assertEquals(20.0, d7.values().stream().filter(Objects::nonNull).findFirst().orElseThrow(), 1e-9);
    }

    @Test
    void atMost360Points() {
        List<NodePoint> pts = new ArrayList<>();
        for (long ts = NOW - DAY + 15; ts <= NOW; ts += 15) {
            pts.add(node(ts, 30));
        }
        assertEquals(5760, pts.size());
        store.insert(pts, List.of(), List.of());
        Points p = store.node("n1", Range.H24, NOW).get("cpu");
        assertTrue(p.values().size() <= 360, "najviše 360 točaka, ima " + p.values().size());
        assertEquals(240, p.step());
        assertTrue(nonNull(p) >= 359);
        for (Range r : Range.values()) {
            assertTrue(store.node("n1", r, NOW).get("cpu").values().size() <= 360, r.name());
        }
    }

    @Test
    void gapsAreNull() {
        List<NodePoint> pts = new ArrayList<>();
        long gapFrom = NOW - 1800;
        long gapTo = gapFrom + 600;
        for (long ts = NOW - 3600 + 15; ts <= NOW; ts += 15) {
            if (ts < gapFrom || ts >= gapTo) {
                pts.add(node(ts, 50));
            }
        }
        store.insert(pts, List.of(), List.of());
        Points p = store.node("n1", Range.H1, NOW).get("cpu");
        assertEquals(15, p.step());
        for (int i = 0; i < p.values().size(); i++) {
            long ts = p.from() + i * p.step();
            Double v = p.values().get(i);
            if (ts >= gapFrom && ts < gapTo) {
                assertNull(v, "praznina u " + ts);
            } else if (ts > NOW - 3600) {
                assertEquals(50.0, v, 1e-9, "točka u " + ts);
            }
        }
    }

    @Test
    void rollupAveragesAndKeepsMaxP95() throws Exception {
        long b = NOW - 3600;
        double[] rps = {1, 2, 3, 4};
        double[] p95 = {10, 20, 30, 400};
        List<HostPoint> pts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            pts.add(new HostPoint("a.example.com", b + i * 15, rps[i], 0, p95[i]));
        }
        store.insert(List.of(), List.of(), pts);
        store.rollup(NOW);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT ts, rps, p95_ms FROM host_5m")) {
            assertTrue(rs.next());
            assertEquals(b, rs.getLong(1));
            assertEquals(2.5, rs.getDouble(2), 1e-9);
            assertEquals(400.0, rs.getDouble(3), 1e-9);
        }
        Map<String, Points> d7 = store.host("a.example.com", Range.D7, NOW);
        assertEquals(2.5, d7.get("rps").values().stream().filter(Objects::nonNull).findFirst().orElseThrow(), 1e-9);
        assertEquals(400.0, d7.get("p95").values().stream().filter(Objects::nonNull).findFirst().orElseThrow(), 1e-9);
    }

    @Test
    void rollupIsIdempotent() throws Exception {
        List<NodePoint> pts = new ArrayList<>();
        for (long ts = NOW - 7200; ts < NOW; ts += 15) {
            pts.add(node(ts, ts % 100));
        }
        store.insert(pts, List.of(), List.of());
        store.rollup(NOW);
        long rows = count("SELECT count(*) FROM node_5m");
        double sum = count("SELECT CAST(sum(cpu) * 1000 AS INTEGER) FROM node_5m");
        assertEquals(24, rows, "dva sata u petominutnim odsječcima");
        store.rollup(NOW);
        store.rollup(NOW + 10);
        assertEquals(rows, count("SELECT count(*) FROM node_5m"));
        assertEquals(sum, count("SELECT CAST(sum(cpu) * 1000 AS INTEGER) FROM node_5m"));
    }

    @Test
    void rollupSkipsUnfinishedBucket() throws Exception {
        store.insert(List.of(node(NOW + 10, 10)), List.of(), List.of());
        store.rollup(NOW + 200);
        assertEquals(0, count("SELECT count(*) FROM node_5m"), "odsječak [NOW, NOW+300) nije završen");
        store.insert(List.of(node(NOW + 20, 30)), List.of(), List.of());
        store.rollup(NOW + 300);
        assertEquals(1, count("SELECT count(*) FROM node_5m"));
        assertEquals(20, count("SELECT CAST(cpu AS INTEGER) FROM node_5m"));
    }

    @Test
    void lateRowsAreRolledUpAgain() throws Exception {
        long b = NOW - 3600;
        store.insert(List.of(node(b, 10)), List.of(), List.of());
        store.rollup(NOW);
        // zaostali uzorci istog odsječka (node je kasnio) ulaze u prosjek pri sljedećem rollupu
        store.insert(List.of(node(b + 15, 30)), List.of(), List.of());
        store.rollup(NOW + 5);
        assertEquals(20, count("SELECT CAST(cpu AS INTEGER) FROM node_5m WHERE ts = " + b));
    }

    @Test
    void pruneRawAfter24hAnd5mAfter90d() throws Exception {
        long old = NOW - 91 * DAY;
        store.insert(List.of(node(old, 10), node(old + 15, 10)), List.of(), List.of());
        store.insert(List.of(), List.of(new CtrPoint("n1", "stari", "web", "stari-web-1", old, 5, 100)), List.of());
        store.rollup(old + 600);
        assertEquals(1, count("SELECT count(*) FROM node_5m"));
        store.insert(List.of(node(NOW - 25 * 3600, 10), node(NOW - 3600, 10)), List.of(), List.of());
        store.rollup(NOW);
        assertEquals(1, count("SELECT count(*) FROM node_raw"), "sirovi stariji od 24 h su obrisani");
        assertEquals(0, count("SELECT count(*) FROM node_raw WHERE ts < " + (NOW - DAY)));
        assertEquals(0, count("SELECT count(*) FROM node_5m WHERE ts < " + (NOW - 90 * DAY)), "5m stariji od 90 d");
        assertEquals(2, count("SELECT count(*) FROM node_5m"), "odsječci od prije 25 h i 1 h ostaju");
        assertEquals(0, count("SELECT count(*) FROM series WHERE kind = 'ctr'"), "serija bez podataka 90 d");
        assertEquals(1, count("SELECT count(*) FROM series WHERE kind = 'node'"));
    }

    @Test
    void cardinalityLimitDropsNewSeries() throws Exception {
        store = new MetricsStore(new MetricsDb(ds), 2);
        List<CtrPoint> c = List.of(
                new CtrPoint("n1", "shop", "web", "shop-web-1", NOW, 10, 100),
                new CtrPoint("n1", "shop", "db", "shop-db-1", NOW, 20, 200),
                new CtrPoint("n1", "shop", "cache", "shop-cache-1", NOW, 30, 300),
                new CtrPoint("n1", "shop", "cache", "shop-cache-1", NOW + 15, 30, 300),
                new CtrPoint("n1", null, null, "portainer", NOW, 1, 1));
        assertEquals(1, store.insert(List.of(node(NOW, 1)), c, List.of()));
        assertEquals(2, count("SELECT count(*) FROM series WHERE kind = 'ctr'"));
        assertEquals(2, count("SELECT count(*) FROM ctr_raw"));
        assertEquals(1, count("SELECT count(*) FROM series WHERE kind = 'node'"), "nodeovi nisu pod granicom");
        // postojeće serije se i dalje pune; nova serija hosta je također pod granicom
        assertEquals(1, store.insert(List.of(), List.of(new CtrPoint("n1", "shop", "web", "shop-web-1", NOW + 15, 11,
                110)), List.of(new HostPoint("a.example.com", NOW, 1, 0, null))));
        assertEquals(3, count("SELECT count(*) FROM ctr_raw"));
        assertEquals(0, count("SELECT count(*) FROM host_raw"));
    }

    @Test
    void containersSumPerServiceAndPerContainer() {
        store.insert(List.of(), List.of(
                new CtrPoint("n1", "shop", "web", "shop-web-1", NOW, 10, 100),
                new CtrPoint("n2", "shop", "web", "shop-web-2", NOW, 15, 150),
                new CtrPoint("n1", "shop", "db", "shop-db-1", NOW, 20, 200),
                new CtrPoint("n1", "blog", "web", "blog-web-1", NOW, 99, 999)), List.of());
        Map<String, Points> m = store.containers("shop", Range.H1, NOW);
        assertEquals(45.0, last(m.get("cpu")), 1e-9);
        assertEquals(450.0, last(m.get("mem")), 1e-9);
        assertEquals(25.0, last(m.get("cpu:web")), 1e-9);
        assertEquals(200.0, last(m.get("mem:db")), 1e-9);
        assertEquals(6, m.size(), "cpu, mem i po kontejneru");
    }

    @Test
    void hostsTotalAndSparks() {
        store.insert(List.of(node(NOW, 10), node(NOW + 15, 30)), List.of(), List.of(
                new HostPoint("a.example.com", NOW, 8, 1, 20.0),
                new HostPoint("b.example.com", NOW, 2, 0, null),
                new HostPoint("_other", NOW, 0, 0, null)));
        Map<String, Points> t = store.hostsTotal(Range.H1, NOW);
        assertEquals(10.0, last(t.get("rps")), 1e-9);
        assertEquals(10.0, last(t.get("e5pct")), 1e-9);
        assertNull(last(store.host("b.example.com", Range.H1, NOW).get("p95")));

        Map<String, List<Double>> s = store.sparks("node", List.of("n1", "nema"), NOW + 60);
        assertEquals(30, s.get("n1").size());
        assertEquals(20.0, s.get("n1").get(29), 1e-9, "prosjek zadnje dvije minute");
        assertTrue(s.get("nema").stream().allMatch(Objects::isNull));
        assertEquals(8.0, store.sparks("host", List.of("a.example.com"), NOW + 60).get("a.example.com").get(29), 1e-9);
    }

    @Test
    void duReplacesNodeRows() {
        store.putDu("n1", "data", Map.of("a", 10L, "b", 20L), NOW);
        store.putDu("n1", "backups", Map.of("a", 5L), NOW);
        store.putDu("n2", "data", Map.of("a", 7L), NOW);
        store.putDu("n1", "data", Map.of("b", 30L), NOW + 1800);
        assertEquals(Map.of("b", 30L), store.du("n1", "data"));
        assertEquals(Map.of("a", 5L), store.du("n1", "backups"));
        assertEquals(Map.of("a", 7L), store.du("n2", "data"));
    }

    @Test
    void cursorRoundTrip() {
        assertEquals(OptionalLong.empty(), store.cursor("n1"));
        store.setCursor("n1", NOW);
        store.setCursor("n1", NOW + 15);
        assertEquals(OptionalLong.of(NOW + 15), store.cursor("n1"));
    }

    @Test
    void rangeParse() {
        assertEquals(Range.H1, Range.parse("1h"));
        assertEquals(Range.D90, Range.parse("90d"));
        assertEquals(java.time.Duration.ofDays(7), Range.D7.length());
        var e = org.junit.jupiter.api.Assertions.assertThrows(jakarta.ws.rs.WebApplicationException.class,
                () -> Range.parse("2h"));
        assertEquals(400, e.getResponse().getStatus());
        assertNotNull(e.getResponse().getEntity());
        assertTrue(e.getResponse().getEntity().toString().contains("RANGE_INVALID"));
    }

    private static Double last(Points p) {
        return p.values().get(p.values().size() - 1);
    }
}
