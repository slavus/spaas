package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PromTextTest {

    private static List<Map.Entry<PromText.Metric, Double>> parse(String line) {
        List<Map.Entry<PromText.Metric, Double>> out = new ArrayList<>();
        PromText.forEach(line, (m, v) -> out.add(Map.entry(m, v)));
        return out;
    }

    @Test
    void promLabelEscapes() {
        var out = parse("demo_total{a=\"x\\\"y\",b=\"back\\\\slash\",c=\"two\\nlines\",d=\"}{,=\",} 42 1700000000000");
        assertEquals(1, out.size());
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("a", "x\"y");
        labels.put("b", "back\\slash");
        labels.put("c", "two\nlines");
        labels.put("d", "}{,=");
        assertEquals(new PromText.Metric("demo_total", labels), out.get(0).getKey());
        assertEquals(42.0, out.get(0).getValue());
    }

    @Test
    void plainAndScientificValues() {
        assertEquals(1_000_000.0, parse("x_count 1e+06").get(0).getValue());
        assertEquals(new PromText.Metric("x_count", Map.of()), parse("x_count 1e+06").get(0).getKey());
        assertEquals(-2.5, parse("y{l=\"v\"} -2.5").get(0).getValue());
    }

    @Test
    void commentsNanAndInfNotReported() {
        assertTrue(parse("# HELP x bla").isEmpty());
        assertTrue(parse("# TYPE x counter").isEmpty());
        assertTrue(parse("").isEmpty());
        assertTrue(parse("go_gc_duration_seconds{quantile=\"0\"} NaN").isEmpty());
        assertTrue(parse("process_max_fds +Inf").isEmpty());
        assertTrue(parse("process_min -Inf").isEmpty());
        // +Inf kao vrijednost labele je u redu
        assertEquals("+Inf", parse("h_bucket{le=\"+Inf\"} 3").get(0).getKey().labels().get("le"));
    }

    @Test
    void malformedLineIsRejected() {
        assertFalse(PromText.forEach("x{a=\"nezatvoreno} 1", (m, v) -> {}));
        assertFalse(PromText.forEach("x{a=\"b\"}", (m, v) -> {}));
        assertFalse(PromText.forEach("x nije-broj", (m, v) -> {}));
        assertTrue(PromText.forEach("# komentar", (m, v) -> {}));
        assertTrue(PromText.forEach("x NaN", (m, v) -> {}));
    }

    private static CaddyCounters counters(String resource) throws Exception {
        CaddyCounters.Builder b = new CaddyCounters.Builder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                getResource(resource), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                b.line(line);
            }
        }
        return b.build();
    }

    private static java.io.InputStream getResource(String name) {
        return PromTextTest.class.getResourceAsStream("/metrics/" + name);
    }

    private static CaddyCounters build(CaddyCounters.Builder b, String... lines) {
        for (String l : lines) {
            b.line(l);
        }
        return b.build();
    }

    @Test
    void unknownHostsFoldedIntoOther() {
        String c = "caddy_http_request_duration_seconds_count";
        CaddyCounters out = build(new CaddyCounters.Builder("shop.example.com"::equals, 10),
                c + "{code=\"200\",host=\"SHOP.example.com:443\"} 5",
                c + "{code=\"200\",host=\"scanner-1.evil\"} 3",
                c + "{code=\"502\",host=\"scanner-2.evil\"} 2",
                c + "{code=\"404\",host=\"_other\"} 1");
        assertEquals(java.util.Set.of("shop.example.com", "_other"), out.hosts().keySet());
        assertEquals(5, out.hosts().get("shop.example.com").total(), 1e-9);
        assertEquals(6, out.hosts().get("_other").total(), 1e-9);
        assertEquals(2, out.hosts().get("_other").e5(), 1e-9);
    }

    @Test
    void tooManyHostsIsOverflow() {
        CaddyCounters.Builder b = new CaddyCounters.Builder(h -> true, 3);
        for (int i = 0; i < 5; i++) {
            b.line("caddy_http_request_duration_seconds_count{code=\"200\",host=\"h" + i + ".example.com\"} 1");
        }
        assertTrue(b.overflow());
        CaddyCounters.Builder buckets = new CaddyCounters.Builder();
        for (int i = 0; i < 100; i++) {
            buckets.line("caddy_http_request_duration_seconds_bucket{host=\"a\",le=\"" + i + "\"} 1");
        }
        assertTrue(buckets.overflow(), "kante su također ograničene");
    }

    @Test
    void caddyRawAndAggregatedEqual() throws Exception {
        CaddyCounters raw = counters("caddy-2.11-raw.txt");
        CaddyCounters agg = counters("caddy-2.11-agg.txt");
        assertEquals(raw, agg);
        assertEquals(3, raw.hosts().size());
        CaddyCounters.Host shop = raw.hosts().get("shop.example.com");
        assertEquals(1379, shop.total(), 1e-9);
        assertEquals(14, shop.e5(), 1e-9, "502 i 503");
        assertEquals(12, shop.le().length);
        assertEquals(0.005, shop.le()[0], 1e-12);
        assertEquals(Double.POSITIVE_INFINITY, shop.le()[11]);
        assertArrayEquals(new double[] {127, 432, 882, 1192, 1312, 1354, 1367, 1373, 1377, 1378, 1378, 1379},
                shop.buckets(), 1e-9);
        assertEquals(1_000_000, raw.hosts().get("_other").total(), 1e-9, "_other je zaseban redak");
        assertEquals(0, raw.hosts().get("blog.example.com").e5(), 1e-9);
    }
}
