package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SampleParserTest {

    static List<Sample> parseResource(String name) throws Exception {
        List<Sample> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                SampleParserTest.class.getResourceAsStream("/metrics/" + name), StandardCharsets.UTF_8))) {
            new SampleParser().parse(in, out::add);
        }
        return out;
    }

    static List<Sample> parse(SampleParser p, String text) throws Exception {
        List<Sample> out = new ArrayList<>();
        p.parse(new BufferedReader(new StringReader(text)), out::add);
        return out;
    }

    static final String MINIMAL = """
            @sample 1800000000 1
            @stat
            cpu  100 0 100 800 0 0 0 0
            @load
            0.10 0.20 0.30 1/2 3
            @mem
            MemTotal: 1000 kB
            MemAvailable: 400 kB
            @end
            """;

    @Test
    void parsesNodeSampleFixture() throws Exception {
        SampleParser p = new SampleParser();
        List<Sample> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/metrics/sample-node.smp"), StandardCharsets.UTF_8))) {
            p.parse(in, out::add);
        }
        assertEquals(0, p.skippedLines());
        assertEquals(2, out.size());
        Sample s = out.get(0);
        assertEquals(1_800_000_000L, s.ts());
        // user+nice+system+irq+softirq+steal; + idle + iowait
        assertEquals(new Sample.CpuTimes(6005, 22775), s.cpu());
        assertEquals(0.52, s.load1(), 1e-9);
        assertEquals(2_048_000L * 1024, s.memTotal());
        assertEquals(1_024_000L * 1024, s.memAvailable());
        assertEquals(List.of(new Sample.Fs("/host", 42_000_000_000L, 21_000_000_000L),
                new Sample.Fs("/host/opt/spaas", 42_000_000_000L, 21_000_000_000L),
                new Sample.Fs("/host/backups", 100_000_000_000L, 90_000_000_000L)), s.fs());
        assertEquals(new Sample.NetDev(5_000_000, 2_000_000), s.net().get("eth0"));
        assertEquals(new Sample.NetDev(1000, 1000), s.net().get("lo"));
        assertEquals(6, s.net().size());
        assertEquals(4, s.ps().size());
        assertEquals(new Sample.Ps("a1b2c3d4e5f6", "shop-web-1", "running", "shop", "web"), s.ps().get(0));
        assertEquals(new Sample.Ps("d4e5f6a1b2c3", "old-thing", "exited", null, null), s.ps().get(3));
        assertEquals(3, s.stats().size());
        assertEquals(1.25, s.stats().get("a1b2c3d4e5f6").cpuPct(), 1e-9);
        assertEquals(Math.round(12.5 * 1024 * 1024), s.stats().get("a1b2c3d4e5f6").memBytes());
        assertEquals(Math.round(1.2 * 1024 * 1024 * 1024), s.stats().get("b2c3d4e5f6a1").memBytes());
        assertNull(s.caddy());
        assertNull(s.du());
        assertEquals(1_800_000_015L, out.get(1).ts());
    }

    @Test
    void parsesEdgeSampleWithCaddyAndDu() throws Exception {
        List<Sample> out = parseResource("sample-edge.smp");
        assertEquals(1, out.size());
        Sample s = out.get(0);
        assertNotNull(s.caddy());
        assertEquals(1379, s.caddy().hosts().get("shop.example.com").total(), 1e-9);
        assertEquals(14, s.caddy().hosts().get("shop.example.com").e5(), 1e-9);
        assertEquals(1_000_000, s.caddy().hosts().get("_other").total(), 1e-9);
        assertEquals(new Sample.Du(1_799_999_000L, Map.of("shop", 1_048_576L, "blog", 2048L),
                Map.of("shop", 5_000_000L)), s.du());
        assertEquals(Map.of(), s.stats(), "sekcija s greškom ostaje prazna");
        assertEquals(Map.of("stats", "docker stats: context deadline exceeded"), s.errors());
    }

    @Test
    void errMessagesKeptPerSectionAndBounded() throws Exception {
        String text = MINIMAL.replace("@end\n", "@err caddy nije spaas caddy (image spaas/caddy), u njega se ne ulazi\n"
                + "@err df " + "x".repeat(500) + "\n@err\n@end\n");
        Sample s = parse(new SampleParser(), text).getFirst();
        assertEquals("nije spaas caddy (image spaas/caddy), u njega se ne ulazi", s.errors().get("caddy"));
        assertEquals(SampleParser.MAX_ERROR, s.errors().get("df").length());
        assertEquals(2, s.errors().size());
        assertEquals(Map.of(), parse(new SampleParser(), MINIMAL).getFirst().errors());
    }

    @Test
    void wildcardSubdomainsAreOneSeriesInController() throws Exception {
        // stari kolektor (ili agent) šalje svaku poddomenu: kontroler ih svodi na ključ wildcarda, bez preljeva
        StringBuilder caddy = new StringBuilder("@caddy\n");
        for (int i = 0; i < 3000; i++) {
            caddy.append("caddy_http_request_duration_seconds_count{host=\"x").append(i)
                    .append(".apps.example.com\",code=\"404\"} 1\n");
        }
        caddy.append("caddy_http_request_duration_seconds_count{host=\"shop.example.com\",code=\"200\"} 5\n");
        java.util.Set<String> known = java.util.Set.of("*.apps.example.com", "shop.example.com");
        List<Sample> out = parse(SampleParser.keyed(h -> ConfiguredHosts.key(known, h)),
                MINIMAL.replace("@end\n", caddy + "@end\n"));

        CaddyCounters c = out.getFirst().caddy();
        assertNotNull(c);
        assertEquals(java.util.Set.of("*.apps.example.com", "shop.example.com"), c.hosts().keySet());
        assertEquals(3000, c.hosts().get("*.apps.example.com").total(), 1e-9);
    }

    @Test
    void maxTsIncludesSkippedSamples() throws Exception {
        SampleParser p = new SampleParser();
        // drugi uzorak je oštećen (bez @end), ali kursor mora ići i preko njega
        List<Sample> out = parse(p, MINIMAL + MINIMAL.replace("1800000000", "1800000030").replace("@end\n", ""));
        assertEquals(1, out.size());
        assertEquals(1_800_000_030L, p.maxTs());
        assertEquals(-1, new SampleParser().maxTs());
    }

    @Test
    void incompleteSampleSkipped() throws Exception {
        String text = MINIMAL + MINIMAL.replace("1800000000", "1800000015").replace("@end\n", "");
        List<Sample> out = parse(new SampleParser(), text);
        assertEquals(1, out.size());
        assertEquals(1_800_000_000L, out.get(0).ts());
        // uzorak prekinut novim @sample također se preskače
        out = parse(new SampleParser(), MINIMAL.replace("@end\n", "") + MINIMAL);
        assertEquals(1, out.size());
    }

    @Test
    void unknownVersionSkipped() throws Exception {
        List<Sample> out = parse(new SampleParser(), MINIMAL.replace("1800000000 1", "1800000000 2") + MINIMAL);
        assertEquals(1, out.size());
    }

    @Test
    void unknownSectionIgnored() throws Exception {
        SampleParser p = new SampleParser();
        String text = MINIMAL.replace("@mem", "@gpu\nnvidia 42 %\nnešto drugo\n@mem");
        List<Sample> out = parse(p, text);
        assertEquals(1, out.size());
        assertEquals(1000L * 1024, out.get(0).memTotal());
        assertEquals(2, p.skippedLines());
    }

    @Test
    void overlongLineSkippedWithoutBreakingSample() throws Exception {
        SampleParser p = new SampleParser();
        String huge = "x".repeat(SampleParser.MAX_LINE + 10);
        List<Sample> out = parse(p, MINIMAL.replace("@mem", "@df\n" + huge + "\n@mem"));
        assertEquals(1, out.size());
        assertEquals(1, p.skippedLines());
        assertEquals(List.of(), out.get(0).fs());
    }

    @Test
    void tooManyContainersDropsSample() throws Exception {
        StringBuilder ps = new StringBuilder("@ps\n");
        for (int i = 0; i <= SampleParser.MAX_CONTAINERS; i++) {
            ps.append("id").append(i).append("\tc").append(i).append("\trunning\tp\ts\n");
        }
        SampleParser p = new SampleParser();
        List<Sample> out = parse(p, MINIMAL.replace("@end", ps + "@end") + MINIMAL.replace("1800000000",
                "1800000015"));
        assertEquals(1, out.size(), "uzorak preko granice se odbacuje, sljedeći prolazi");
        assertEquals(1_800_000_015L, out.get(0).ts());
        assertEquals(1, p.skippedLines());
    }

    @Test
    void unknownHostsFoldedByParser() throws Exception {
        List<Sample> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/metrics/sample-edge.smp"), StandardCharsets.UTF_8))) {
            new SampleParser(h -> false).parse(in, out::add);
        }
        CaddyCounters c = out.get(0).caddy();
        assertEquals(java.util.Set.of("_other"), c.hosts().keySet());
        assertEquals(1_001_379, c.hosts().get("_other").total(), 1e-9);
    }

    @Test
    void missingMemIsMinusOne() throws Exception {
        Sample s = parse(new SampleParser(), MINIMAL.replace("MemAvailable: 400 kB\n", "")).get(0);
        assertEquals(1000L * 1024, s.memTotal());
        assertEquals(-1, s.memAvailable());
    }

    @Test
    void damagedLinesCountedAndSkipped() throws Exception {
        SampleParser p = new SampleParser();
        String text = MINIMAL.replace("@end", """
                @df
                /host	nije-broj	5
                /host/backups	100	50
                @stats
                abc	--	--
                def	1.5%	10MiB / 1GiB
                @end""");
        List<Sample> out = parse(p, text);
        assertEquals(1, out.size());
        assertEquals(List.of(new Sample.Fs("/host/backups", 100, 50)), out.get(0).fs());
        assertEquals(1, out.get(0).stats().size());
        assertEquals(2, p.skippedLines());
    }

    /**
     * Novi kolektor piše i slobodno ({@code mount \t ukupno \t zauzeto \t slobodno}); stari tri stupca (slobodno
     * nepoznato, -1). Mount s razmakom i brojem na kraju se ne miješa sa stupcima kad su odvojeni tabom.
     */
    @Test
    void dfWithAvailableColumnAndOldFormat() throws Exception {
        SampleParser p = new SampleParser();
        List<Sample> out = parse(p, """
                @sample 1800000000 1
                @df
                /host\t100\t90\t5
                /host/backups\t100\t50
                /host/moj disk 2\t300\t30\t270
                @end""");
        assertEquals(List.of(new Sample.Fs("/host", 100, 90, 5), new Sample.Fs("/host/backups", 100, 50, -1),
                new Sample.Fs("/host/moj disk 2", 300, 30, 270)), out.get(0).fs());
        assertEquals(0, p.skippedLines());
    }
}
