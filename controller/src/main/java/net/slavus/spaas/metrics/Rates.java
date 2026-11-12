package net.slavus.spaas.metrics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Brzine iz razlika brojača dvaju uzastopnih uzoraka. Brojač manji od prethodnog (restart noda, reload Caddyja) ili
 * razmak 0 ili veći od {@value #MAX_DT} s znače da se interval preskače: brzina nikad nije negativna ni golema.
 */
public final class Rates {

    static final long MAX_DT = 120;
    static final double P95 = 0.95;

    private Rates() {}

    /**
     * Točka noda: CPU % = Δbusy/Δtotal·100; memorija = ukupno − dostupno; disk je datotečni sustav s najvećim
     * postotkom zauzeća; mreža zbraja sučelja osim {@code lo}, {@code docker*}, {@code br-*} i {@code veth*} (samo ona
     * koja su u oba uzorka).
     */
    public static Optional<NodePoint> node(String node, Sample prev, Sample cur) {
        if (prev == null || cur == null || prev.cpu() == null || cur.cpu() == null) {
            return Optional.empty();
        }
        long dt = cur.ts() - prev.ts();
        if (dt <= 0 || dt > MAX_DT) {
            return Optional.empty();
        }
        long busy = cur.cpu().busy() - prev.cpu().busy();
        long total = cur.cpu().total() - prev.cpu().total();
        if (busy < 0 || total <= 0 || busy > total) {
            return Optional.empty();
        }
        long rx = 0;
        long tx = 0;
        for (Map.Entry<String, Sample.NetDev> e : cur.net().entrySet()) {
            Sample.NetDev before = prev.net().get(e.getKey());
            if (before == null || !counted(e.getKey())) {
                continue;
            }
            long drx = e.getValue().rx() - before.rx();
            long dtx = e.getValue().tx() - before.tx();
            if (drx < 0 || dtx < 0) {
                return Optional.empty();
            }
            rx += drx;
            tx += dtx;
        }
        // najpuniji datotečni sustav po postotku kao df (used/(used+avail)); pohrana računa disk_used/disk_total, pa
        // je disk_total ovdje used+avail (bez rezerve roota), a bez avail ukupna veličina
        Sample.Fs disk = null;
        for (Sample.Fs f : cur.fs()) {
            if (f.size() > 0 && (disk == null || f.pct() > disk.pct())) {
                disk = f;
            }
        }
        // bez MemTotal ili MemAvailable memorija se ne zna: 0/0 (pohrana daje null, ne 100 %)
        boolean memKnown = cur.memTotal() > 0 && cur.memAvailable() >= 0 && cur.memAvailable() <= cur.memTotal();
        return Optional.of(new NodePoint(node, cur.ts(), busy * 100.0 / total,
                memKnown ? cur.memTotal() - cur.memAvailable() : 0, memKnown ? cur.memTotal() : 0,
                disk == null ? 0 : disk.used(), disk == null ? 0 : disk.size(), (double) rx / dt,
                (double) tx / dt, cur.load1()));
    }

    private static boolean counted(String iface) {
        return !iface.equals("lo") && !iface.startsWith("docker") && !iface.startsWith("br-")
                && !iface.startsWith("veth");
    }

    /**
     * Točke domena između dvaju uzastopnih uzoraka istog noda. Uzorak bez sekcije {@code @caddy} (greška čitanja,
     * {@code @err caddy}) prekida niz: s njim kao prethodnim ili trenutnim nema točaka, a sljedeći dobar uzorak je tek
     * nova osnova. Pozivatelj zato pamti prethodni uzorak, ne zadnje poznate brojače.
     */
    public static List<HostPoint> hosts(Sample prev, Sample cur) {
        if (prev == null || cur == null) {
            return new ArrayList<>();
        }
        return hosts(prev.caddy(), cur.caddy(), cur.ts() - prev.ts(), cur.ts());
    }

    /**
     * Točke domena za interval {@code dt} sekundi. Domena koje nema u prethodnim brojačima tek dobiva osnovu (bez
     * točke): njen brojač može biti od reloada ili od prije, pa bi razlika od nule dala lažni vrh. {@code prev == null}
     * (prvi uzorak nakon pokretanja ili nakon uzorka bez Caddyja) ne daje točke. p95 je linearna interpolacija unutar
     * kante (kao {@code histogram_quantile}), null kad u intervalu nije bilo zahtjeva. 5xx nikad nije više od ukupnog.
     */
    public static List<HostPoint> hosts(CaddyCounters prev, CaddyCounters cur, long dt, long ts) {
        List<HostPoint> out = new ArrayList<>();
        if (prev == null || cur == null || dt <= 0 || dt > MAX_DT) {
            return out;
        }
        cur.hosts().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            CaddyCounters.Host c = e.getValue();
            CaddyCounters.Host p = prev.hosts().get(e.getKey());
            if (p == null) {
                return;
            }
            double total = c.total() - p.total();
            double e5 = c.e5() - p.e5();
            if (total < 0 || e5 < 0) {
                return;
            }
            e5 = Math.min(e5, total);
            Double p95 = null;
            if (total > 0 && Arrays.equals(p.le(), c.le())) {
                double[] delta = c.buckets().clone();
                for (int i = 0; i < delta.length; i++) {
                    delta[i] -= p.buckets()[i];
                    if (delta[i] < 0) {
                        return;
                    }
                }
                p95 = quantileMs(P95, c.le(), delta, total);
            }
            out.add(new HostPoint(e.getKey(), ts, total / dt, e5 / dt, p95));
        });
        return out;
    }

    /** Kvantil iz kumulativnih kanti u ms; u kanti {@code +Inf} (ili iznad zadnje) je najveća konačna granica. */
    static Double quantileMs(double q, double[] le, double[] cum, double count) {
        if (le.length == 0) {
            return null;
        }
        double rank = q * count;
        double lowerBound = 0;
        double lowerCount = 0;
        for (int i = 0; i < le.length; i++) {
            if (cum[i] >= rank) {
                if (Double.isInfinite(le[i])) {
                    return i == 0 ? null : le[i - 1] * 1000;
                }
                double inBucket = cum[i] - lowerCount;
                double frac = inBucket <= 0 ? 1 : (rank - lowerCount) / inBucket;
                return (lowerBound + (le[i] - lowerBound) * frac) * 1000;
            }
            lowerBound = le[i];
            lowerCount = cum[i];
        }
        double highest = Double.isInfinite(le[le.length - 1])
                ? (le.length > 1 ? le[le.length - 2] : Double.NaN) : le[le.length - 1];
        return Double.isNaN(highest) ? null : highest * 1000;
    }

    /**
     * Točke kontejnera s očitanjem iz {@code docker stats} (zaustavljeni ga nemaju). {@code serviceOf} daje spaas
     * servis kontejnera ili null; {@code container} točke je compose servis.
     */
    public static List<CtrPoint> containers(String node, Sample cur, Function<Sample.Ps, String> serviceOf) {
        List<CtrPoint> out = new ArrayList<>();
        for (Sample.Ps ps : cur.ps()) {
            Sample.CtrStat st = cur.stats().get(ps.id());
            if (st == null) {
                continue;
            }
            out.add(new CtrPoint(node, serviceOf.apply(ps), ps.service(), ps.name(), cur.ts(), st.cpuPct(),
                    st.memBytes()));
        }
        return out;
    }
}
