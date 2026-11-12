package net.slavus.spaas.metrics;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zadnje očitanje po nodeu, kontejneru i domeni, samo u heapu (puni ga {@link MetricsCollector}). Po nodeu je jedno
 * očitanje i jedan popis kontejnera, a po domeni točke zadnje minute, pa veličina ne raste s vremenom. Restart
 * kontrolera ga prazni; prvo čitanje uzoraka ga ponovno puni.
 */
@ApplicationScoped
public class LatestMetrics {

    /** Domena se prikazuje dok joj je zadnja točka mlađa od ovoga (inače edge ne šalje promet). */
    static final Duration HOST_STALE = Duration.ofMinutes(3);
    static final long HOST_WINDOW = 60;

    /**
     * Node: CPU (% svih jezgri; NaN dok nema dvaju uzastopnih uzoraka), RAM i najpuniji disk u %, datotečni sustavi i
     * RAM u bajtovima ({@code -1} kad nije poznat). {@code ts} je ts uzorka (sat noda), a {@code receivedAt} trenutak
     * prijema po satu kontrolera (za uzorak iz zaostatka koji se još čita: ts uzorka, najviše sada); svježina se
     * procjenjuje po {@code receivedAt}, pa pomaknut sat noda ne čini podatke svježima ni zastarjelima.
     */
    public record NodeNow(long ts, double cpu, double memPct, double diskPct, List<Sample.Fs> fs, long memTotal,
            long memAvailable, long receivedAt) {}

    /**
     * Kontejner: compose servis, CPU (% jedne jezgre), memorija u bajtovima (null kad nisu poznati: {@code @err stats}
     * ili kontejner koji radi nema očitanje), stanje iz {@code docker ps} i trenutak prijema (sat kontrolera).
     */
    public record CtrNow(String container, Double cpu, Long mem, String state, long receivedAt) {}

    /** Kontejneri bez uzorka mlađeg od ovoga ne ulaze u {@link #containers(String)}. */
    static final Duration CTR_STALE = Duration.ofMinutes(3);

    /** Domena u zadnjoj minuti: zahtjevi i 5xx u sekundi (prosjek), p95 u ms (najveći; null bez zahtjeva). */
    public record HostNow(double rps, double e5, Double p95Ms) {}

    private final MetricsStore store;
    Clock clock = Clock.systemUTC();
    private final Map<String, NodeNow> nodes = new ConcurrentHashMap<>();
    /** node → servis → ime kontejnera → očitanje */
    private final Map<String, Map<String, Map<String, CtrNow>>> containers = new ConcurrentHashMap<>();
    /** node → ts uzorka zadnjeg popisa kontejnera */
    private final Map<String, Long> containersTs = new ConcurrentHashMap<>();
    /** domena → točke zadnje minute (uzlazno po ts) */
    private final Map<String, Deque<HostPoint>> hosts = new ConcurrentHashMap<>();

    @Inject
    public LatestMetrics(MetricsStore store) {
        this.store = store;
    }

    public Optional<NodeNow> node(String node) {
        return Optional.ofNullable(nodes.get(node));
    }

    /** Kontejneri servisa sa svih nodeova, po imenu Docker kontejnera; bez očitanja starijih od 3 min. */
    public Map<String, CtrNow> containers(String service) {
        long cutoff = clock.instant().getEpochSecond() - CTR_STALE.toSeconds();
        Map<String, CtrNow> out = new TreeMap<>();
        for (Map<String, Map<String, CtrNow>> byService : containers.values()) {
            Map<String, CtrNow> c = byService.get(service);
            if (c == null) continue;
            c.forEach((name, v) -> {
                if (v.receivedAt() >= cutoff) out.put(name, v);
            });
        }
        return out;
    }

    /** Domene po zadnjoj minuti prometa; bez domena kojima zadnja točka nije svježa. */
    public Map<String, HostNow> hosts() {
        long now = clock.instant().getEpochSecond();
        Map<String, HostNow> out = new TreeMap<>();
        hosts.forEach((host, deque) -> {
            synchronized (deque) {
                if (deque.isEmpty() || deque.peekLast().ts() < now - HOST_STALE.toSeconds()) return;
                double rps = 0;
                double e5 = 0;
                Double p95 = null;
                for (HostPoint p : deque) {
                    rps += p.rps();
                    e5 += p.e5();
                    if (p.p95Ms() != null) p95 = p95 == null ? p.p95Ms() : Math.max(p95, p.p95Ms());
                }
                out.put(host, new HostNow(rps / deque.size(), e5 / deque.size(), p95));
            }
        });
        return out;
    }

    /** Prosječni CPU noda (%) u zadnjem {@code window} iz pohrane (za pragove); NaN kad točaka nema. */
    public double cpuAvg(String node, Duration window) {
        long now = clock.instant().getEpochSecond();
        return store.cpuAvg(node, now - window.toSeconds(), now + 1);
    }

    // ---------------------------------------------------------------- upis (MetricsCollector)

    /** Uzorak noda primljen u trenutku uzorka (najviše sada). */
    void node(String node, Sample s, NodePoint point) {
        node(node, s, point, Math.min(s.ts(), clock.instant().getEpochSecond()));
    }

    /**
     * Uzorak noda; {@code point} je null kad brzina nije izračunata (prvi uzorak, reset brojača). {@code receivedAt}
     * je trenutak prijema po satu kontrolera.
     */
    void node(String node, Sample s, NodePoint point, long receivedAt) {
        NodeNow before = nodes.get(node);
        if (before != null && before.ts() > s.ts()) return;
        double cpu = point != null ? point.cpu() : before != null ? before.cpu() : Double.NaN;
        boolean memKnown = s.memTotal() > 0 && s.memAvailable() >= 0 && s.memAvailable() <= s.memTotal();
        double memPct = memKnown ? (s.memTotal() - s.memAvailable()) * 100.0 / s.memTotal() : Double.NaN;
        double diskPct = Double.NaN;
        for (Sample.Fs f : s.fs()) {
            // kao df: used/(used+avail), bez stupca slobodno used/total
            double pct = f.pct();
            if (!Double.isNaN(pct) && (Double.isNaN(diskPct) || pct > diskPct)) diskPct = pct;
        }
        nodes.put(node, new NodeNow(s.ts(), cpu, memPct, diskPct, s.fs(), memKnown ? s.memTotal() : -1,
                memKnown ? s.memAvailable() : -1, receivedAt));
    }

    /**
     * Kontejneri noda iz uzorka (zamjenjuju prethodne); {@code serviceOf} daje spaas servis ili null. Uzorak s
     * {@code @err ps} ne mijenja ništa (popis kontejnera se ne zna, ne znači da ih nema). Uz {@code @err stats} CPU i
     * memorija su nepoznati (null); zaustavljeni kontejner bez očitanja ima 0, a pokrenuti bez očitanja null.
     */
    void containers(String node, Sample s, java.util.function.Function<Sample.Ps, String> serviceOf,
            long receivedAt) {
        if (s.errors().containsKey("ps")) return;
        // stariji uzorak (ponovno čitanje nakon vraćanja sata) ne zamjenjuje noviji popis
        Long before = containersTs.get(node);
        if (before != null && before > s.ts()) return;
        containersTs.put(node, s.ts());
        boolean statsKnown = !s.errors().containsKey("stats");
        Map<String, Map<String, CtrNow>> byService = new LinkedHashMap<>();
        for (Sample.Ps ps : s.ps()) {
            String svc = serviceOf.apply(ps);
            if (svc == null) continue;
            Sample.CtrStat st = s.stats().get(ps.id());
            Double cpu = null;
            Long mem = null;
            if (st != null) {
                cpu = st.cpuPct();
                mem = st.memBytes();
            } else if (statsKnown && !"running".equals(ps.state())) {
                cpu = 0.0;
                mem = 0L;
            }
            byService.computeIfAbsent(svc, k -> new TreeMap<>()).put(ps.name(),
                    new CtrNow(ps.service(), cpu, mem, ps.state(), receivedAt));
        }
        containers.put(node, byService);
    }

    /** Točke domena; starije od minute prije najnovije se izbacuju. */
    void hosts(List<HostPoint> points) {
        for (HostPoint p : points) {
            Deque<HostPoint> d = hosts.computeIfAbsent(p.host(), k -> new ArrayDeque<>());
            synchronized (d) {
                if (!d.isEmpty() && d.peekLast().ts() >= p.ts()) continue;
                d.addLast(p);
                while (d.peekFirst().ts() <= p.ts() - HOST_WINDOW) d.removeFirst();
            }
        }
        // domene koje Caddy više ne javlja (uklonjena ruta): izbacuju se kad zastare
        long cutoff = clock.instant().getEpochSecond() - HOST_STALE.toSeconds();
        List<String> gone = new ArrayList<>();
        hosts.forEach((h, d) -> {
            synchronized (d) {
                if (d.isEmpty() || d.peekLast().ts() < cutoff) gone.add(h);
            }
        });
        gone.forEach(hosts::remove);
    }

    /** Uklonjeni node. */
    void forget(String node) {
        nodes.remove(node);
        containers.remove(node);
        containersTs.remove(node);
    }
}
