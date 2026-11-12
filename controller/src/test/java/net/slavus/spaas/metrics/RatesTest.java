package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RatesTest {

    static final long T = 1_800_000_000L;

    static Sample sample(long ts, long busy, long total, Map<String, Sample.NetDev> net, List<Sample.Fs> fs) {
        return new Sample(ts, new Sample.CpuTimes(busy, total), 0.5, 1000, 250, fs, net, List.of(), Map.of(), null,
                null);
    }

    static Sample sample(long ts, long busy, long total) {
        return sample(ts, busy, total, Map.of("eth0", new Sample.NetDev(1000, 500)),
                List.of(new Sample.Fs("/host", 100, 40)));
    }

    static CaddyCounters caddy(double total, double e5, double[] le, double[] buckets) {
        return new CaddyCounters(Map.of("a.example.com", new CaddyCounters.Host(total, e5, le, buckets)));
    }

    @Test
    void cpuPercentFromDeltas() {
        NodePoint p = Rates.node("n1", sample(T, 1000, 4000), sample(T + 15, 1150, 4500)).orElseThrow();
        assertEquals(30.0, p.cpu(), 1e-9);
        assertEquals(T + 15, p.ts());
        assertEquals("n1", p.node());
        assertEquals(750, p.memUsed());
        assertEquals(1000, p.memTotal());
        assertEquals(0.5, p.load1(), 1e-9);
    }

    @Test
    void nodeFixtureRates() throws Exception {
        List<Sample> s = SampleParserTest.parseResource("sample-node.smp");
        NodePoint p = Rates.node("n1", s.get(0), s.get(1)).orElseThrow();
        assertEquals(30.0, p.cpu(), 1e-9);
        // eth0 + wg0; lo, docker0, br-* i veth* se ne broje
        assertEquals(150_150.0 / 15, p.rxBps(), 1e-9);
        assertEquals(30_150.0 / 15, p.txBps(), 1e-9);
        assertEquals((2_048_000L - 998_000L) * 1024, p.memUsed());
    }

    @Test
    void counterResetSkipsInterval() {
        // /proc/stat nakon restarta noda
        assertEquals(Optional.empty(), Rates.node("n1", sample(T, 5000, 9000), sample(T + 15, 100, 400)));
        // mrežni brojač ide unatrag
        Sample a = sample(T, 1000, 4000, Map.of("eth0", new Sample.NetDev(9000, 500)), List.of());
        Sample b = sample(T + 15, 1100, 4400, Map.of("eth0", new Sample.NetDev(100, 600)), List.of());
        assertEquals(Optional.empty(), Rates.node("n1", a, b));
        // dt 0 ili veći od 120 s
        assertEquals(Optional.empty(), Rates.node("n1", sample(T, 1000, 4000), sample(T, 1100, 4400)));
        assertEquals(Optional.empty(), Rates.node("n1", sample(T, 1000, 4000), sample(T + 121, 1100, 4400)));
        // Caddy reload: brojač domene manji od prethodnog
        double[] le = {0.05, 0.1};
        CaddyCounters prev = caddy(500, 10, le, new double[] {400, 500});
        CaddyCounters cur = caddy(20, 0, le, new double[] {15, 20});
        assertEquals(List.of(), Rates.hosts(prev, cur, 15, T));
        assertEquals(List.of(), Rates.hosts(prev, prev, 0, T));
        assertEquals(List.of(), Rates.hosts(prev, prev, 121, T));
    }

    @Test
    void p95Interpolated() {
        double[] le = {0.05, 0.1};
        CaddyCounters prev = caddy(0, 0, le, new double[] {0, 0});
        CaddyCounters cur = caddy(100, 5, le, new double[] {90, 100});
        List<HostPoint> out = Rates.hosts(prev, cur, 10, T);
        assertEquals(1, out.size());
        HostPoint h = out.get(0);
        assertEquals("a.example.com", h.host());
        assertEquals(T, h.ts());
        assertEquals(10.0, h.rps(), 1e-9);
        assertEquals(0.5, h.e5(), 1e-9);
        assertEquals(75.0, h.p95Ms(), 1e-9);
    }

    @Test
    void p95InInfBucketIsHighestFiniteBound() {
        double[] le = {0.05, 0.1, Double.POSITIVE_INFINITY};
        CaddyCounters prev = caddy(0, 0, le, new double[] {0, 0, 0});
        CaddyCounters cur = caddy(100, 0, le, new double[] {10, 20, 100});
        assertEquals(100.0, Rates.hosts(prev, cur, 10, T).get(0).p95Ms(), 1e-9);
    }

    @Test
    void newHostCountsFromZeroAndOtherKept() throws Exception {
        CaddyCounters cur = SampleParserTest.parseResource("sample-edge.smp").get(0).caddy();
        CaddyCounters prev = new CaddyCounters(Map.of());
        List<HostPoint> out = Rates.hosts(prev, cur, 10, T);
        assertEquals(2, out.size());
        assertTrue(out.stream().anyMatch(h -> h.host().equals("_other") && h.rps() == 100_000.0));
        assertEquals(List.of(), Rates.hosts(null, cur, 10, T), "prvi uzorak nakon pokretanja je samo baza");
    }

    @Test
    void noRequestsP95Null() {
        double[] le = {0.05, 0.1};
        CaddyCounters c = caddy(100, 5, le, new double[] {90, 100});
        HostPoint h = Rates.hosts(c, c, 15, T).get(0);
        assertEquals(0.0, h.rps());
        assertEquals(0.0, h.e5());
        assertNull(h.p95Ms());
    }

    @Test
    void diskIsFullestFilesystem() {
        List<Sample.Fs> fs = List.of(new Sample.Fs("/host", 1000, 500), new Sample.Fs("/host/opt/spaas", 200, 180),
                new Sample.Fs("/host/backups", 10_000, 7000), new Sample.Fs("/host/prazno", 0, 0));
        NodePoint p = Rates.node("n1", sample(T, 1000, 4000, Map.of(), fs), sample(T + 15, 1100, 4400, Map.of(), fs))
                .orElseThrow();
        assertEquals(180, p.diskUsed());
        assertEquals(200, p.diskTotal());
        assertEquals(0.0, p.rxBps());
    }

    @Test
    void containersMappedToServices() throws Exception {
        Sample s = SampleParserTest.parseResource("sample-node.smp").get(0);
        List<CtrPoint> out = Rates.containers("n1", s, ps -> "shop".equals(ps.project()) ? "shop" : null);
        // samo kontejneri s očitanjem iz docker stats (zaustavljeni ga nemaju)
        assertEquals(3, out.size());
        assertEquals(new CtrPoint("n1", "shop", "web", "shop-web-1", T, 1.25, Math.round(12.5 * 1024 * 1024)),
                out.get(0));
        assertNull(out.get(2).service());
    }

    @Test
    void dockerUnits() {
        assertEquals(Math.round(12.5 * 1024 * 1024), DockerUnits.bytes("12.5MiB"));
        assertEquals(1024L * 1024 * 1024, DockerUnits.bytes("1GiB"));
        assertEquals(980_000L, DockerUnits.bytes("980kB"));
        assertEquals(0L, DockerUnits.bytes("0B"));
        assertEquals(512L, DockerUnits.bytes("512B"));
        assertEquals(2048L, DockerUnits.bytes("2KiB"));
        assertEquals(3_000_000L, DockerUnits.bytes("3MB"));
        assertEquals(Math.round(1.5 * 1024L * 1024 * 1024 * 1024), DockerUnits.bytes("1.5TiB"));
        assertThrows(IllegalArgumentException.class, () -> DockerUnits.bytes("--"));
        assertThrows(IllegalArgumentException.class, () -> DockerUnits.bytes("12XB"));
    }
}
