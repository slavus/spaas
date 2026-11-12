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
    void newHostIsBaselineOnlyAndOtherKept() throws Exception {
        CaddyCounters cur = SampleParserTest.parseResource("sample-edge.smp").get(0).caddy();
        // domena koja se tek pojavila (ili se vratila nakon reloada) s velikim brojačem ne daje lažni vrh
        assertEquals(List.of(), Rates.hosts(new CaddyCounters(Map.of()), cur, 10, T));
        assertEquals(List.of(), Rates.hosts(null, cur, 10, T), "prvi uzorak nakon pokretanja je samo baza");
        CaddyCounters next = new CaddyCounters(Map.of(
                "_other", grow(cur.hosts().get("_other"), 1000),
                "shop.example.com", grow(cur.hosts().get("shop.example.com"), 10)));
        List<HostPoint> out = Rates.hosts(cur, next, 10, T + 10);
        assertEquals(2, out.size());
        assertTrue(out.stream().anyMatch(h -> h.host().equals("_other") && h.rps() == 100.0), out.toString());
    }

    private static CaddyCounters.Host grow(CaddyCounters.Host h, double n) {
        double[] b = h.buckets().clone();
        for (int i = 0; i < b.length; i++) {
            b[i] += n;
        }
        return new CaddyCounters.Host(h.total() + n, h.e5(), h.le(), b);
    }

    @Test
    void sampleWithoutCaddyBreaksChain() {
        double[] le = {0.05, 0.1};
        Sample a = withCaddy(sample(T, 1000, 4000), caddy(100, 0, le, new double[] {90, 100}));
        Sample gap = withCaddy(sample(T + 15, 1100, 4400), null);
        Sample b = withCaddy(sample(T + 30, 1200, 4800), caddy(400, 0, le, new double[] {390, 400}));
        Sample c = withCaddy(sample(T + 45, 1300, 5200), caddy(430, 0, le, new double[] {420, 430}));
        assertEquals(List.of(), Rates.hosts(a, gap), "@err caddy: promet se ne zna");
        assertEquals(List.of(), Rates.hosts(gap, b), "nakon praznine je b tek nova osnova (ne razlika prema a)");
        assertEquals(2.0, Rates.hosts(b, c).get(0).rps(), 1e-9);
    }

    private static Sample withCaddy(Sample s, CaddyCounters c) {
        return new Sample(s.ts(), s.cpu(), s.load1(), s.memTotal(), s.memAvailable(), s.fs(), s.net(), s.ps(),
                s.stats(), c, s.du());
    }

    @Test
    void e5NeverExceedsTotal() {
        double[] le = {0.05, 0.1};
        CaddyCounters prev = caddy(100, 10, le, new double[] {90, 100});
        CaddyCounters cur = caddy(110, 30, le, new double[] {100, 110});
        HostPoint h = Rates.hosts(prev, cur, 10, T).get(0);
        assertEquals(1.0, h.rps(), 1e-9);
        assertEquals(1.0, h.e5(), 1e-9);
    }

    @Test
    void missingMemAvailableSkipsMem() {
        Sample a = sample(T, 1000, 4000);
        Sample b = sample(T + 15, 1150, 4500);
        Sample noAvail = new Sample(b.ts(), b.cpu(), b.load1(), 1000, -1, b.fs(), b.net(), b.ps(), b.stats(), null,
                null);
        NodePoint p = Rates.node("n1", a, noAvail).orElseThrow();
        assertEquals(0, p.memTotal(), "nepoznata memorija nije 100 %");
        assertEquals(0, p.memUsed());
        assertEquals(30.0, p.cpu(), 1e-9);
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

    /**
     * Postotak diska kao df: used/(used+avail), jer root rezervira blokove (ext4 5 %): disk 100 GB, zauzeto 90,
     * slobodno 5 je 95 %, ne 90 %. Bez stupca avail (stari kolektor) vrijedi used/total.
     */
    @Test
    void diskPercentIsDfLike() {
        Sample.Fs reserved = new Sample.Fs("/host", 100, 90, 5);
        assertEquals(94.736842, reserved.pct(), 1e-5);
        assertEquals(95, reserved.size());
        assertEquals(40.0, new Sample.Fs("/host", 100, 40).pct(), 1e-9, "bez avail: used/total");
        assertTrue(Double.isNaN(new Sample.Fs("/host", 0, 0, 0).pct()));

        // drugi disk ima veći used/total (91 %), ali manji df postotak (91/(91+9) = 91 % < 94,7 %)
        List<Sample.Fs> fs = List.of(reserved, new Sample.Fs("/host/backups", 100, 91, 9));
        NodePoint p = Rates.node("n1", sample(T, 1000, 4000, Map.of(), fs), sample(T + 15, 1100, 4400, Map.of(), fs))
                .orElseThrow();
        assertEquals(90, p.diskUsed());
        assertEquals(95, p.diskTotal(), "pohrana računa used/total, pa je total ovdje used+avail");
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
