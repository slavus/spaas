package net.slavus.spaas.metrics;

import java.util.List;
import java.util.Map;

/**
 * Jedan uzorak kolektora {@code spaas-metrics} (format u {@link SampleParser}). {@code cpu} je null kad sekcija
 * {@code @stat} nije uspjela; {@code caddy} je null izvan edgea, a {@code du} kad uzorak nema mjerenje diska po
 * servisu (svakih 30 min). {@code caddy} je null i na edgeu kad čitanje Caddyja nije uspjelo ({@code @err caddy}), pa se
 * promet tada ne zna (ne znači nula). {@code memTotal} i {@code memAvailable} su -1 kad ih nema u {@code /proc/meminfo}.
 * {@code errors} su poruke {@code @err} po sekciji (npr. {@code caddy} → „nije spaas caddy …“).
 */
public record Sample(long ts, CpuTimes cpu, double load1, long memTotal, long memAvailable, List<Fs> fs,
        Map<String, NetDev> net, List<Ps> ps, Map<String, CtrStat> stats, CaddyCounters caddy, Du du,
        Map<String, String> errors) {

    /** Uzorak bez grešaka sekcija. */
    public Sample(long ts, CpuTimes cpu, double load1, long memTotal, long memAvailable, List<Fs> fs,
            Map<String, NetDev> net, List<Ps> ps, Map<String, CtrStat> stats, CaddyCounters caddy, Du du) {
        this(ts, cpu, load1, memTotal, memAvailable, fs, net, ps, stats, caddy, du, Map.of());
    }

    /** Zbroj jiffyja: {@code busy} bez idle i iowait, {@code total} sa svima. */
    public record CpuTimes(long busy, long total) {}

    /**
     * Datotečni sustav: mount u kontejneru kolektora ({@code /host...}), veličina, zauzeće i slobodno za korisnike u
     * bajtovima ({@code avail} je -1 kod starog kolektora bez tog stupca).
     */
    public record Fs(String mount, long total, long used, long avail) {

        public Fs(String mount, long total, long used) {
            this(mount, total, used, -1);
        }

        /**
         * Veličina na koju se odnosi postotak: kao df {@code used + avail} (bez rezerve roota, npr. 5 % na ext4), bez
         * {@code avail} ukupna veličina.
         */
        public long size() {
            return avail >= 0 ? used + avail : total;
        }

        /** Zauzeće u postocima kao df ({@code used/(used+avail)}); bez avail {@code used/total}; NaN za prazan. */
        public double pct() {
            long size = size();
            return size > 0 ? used * 100.0 / size : Double.NaN;
        }
    }

    /** Brojači sučelja iz {@code /proc/net/dev} u bajtovima. */
    public record NetDev(long rx, long tx) {}

    /** Kontejner iz {@code docker ps -a}; {@code project} i {@code service} su null izvan composea. */
    public record Ps(String id, String name, String state, String project, String service) {}

    /** Očitanje {@code docker stats}: CPU u % jedne jezgre, memorija u bajtovima. */
    public record CtrStat(double cpuPct, long memBytes) {}

    /** Zauzeće diska po servisu ({@code _data} i lokalne kopije) u bajtovima, izmjereno u {@code ts}. */
    public record Du(long ts, Map<String, Long> data, Map<String, Long> backups) {}
}
