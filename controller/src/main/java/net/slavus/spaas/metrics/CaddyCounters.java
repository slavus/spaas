package net.slavus.spaas.metrics;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Brojači Caddyja po domeni (labela {@code host} uz {@code metrics { per_host }}; nepoznate su {@code _other}) iz
 * histograma {@code caddy_http_request_duration_seconds}: {@code _count} zbrojen preko svih ostalih labela (ukupno i
 * 5xx po labeli {@code code}) te kumulativne kante {@code _bucket} po {@code le}. Sirov {@code /metrics} i tekst koji je
 * kolektor već zbrojio po (host, code) i (host, le) daju isti rezultat.
 */
public record CaddyCounters(Map<String, Host> hosts) {

    static final String COUNT = "caddy_http_request_duration_seconds_count";
    static final String BUCKET = "caddy_http_request_duration_seconds_bucket";
    /** Caddy pod ovim imenom skuplja nekonfigurirane domene; kontroler i kolektor tu svode i nepoznate. */
    public static final String OTHER = "_other";
    public static final int MAX_HOSTS = 2000;
    static final int MAX_BUCKETS = 64;

    /** Domena malim slovima, bez porta ({@code shop.example.com:443} → {@code shop.example.com}). */
    public static String normalize(String host) {
        String h = host.strip().toLowerCase(java.util.Locale.ROOT);
        int colon = h.lastIndexOf(':');
        if (colon > 0 && colon == h.indexOf(':') && h.substring(colon + 1).chars().allMatch(Character::isDigit)) {
            h = h.substring(0, colon);
        }
        return h;
    }

    public CaddyCounters {
        hosts = Map.copyOf(hosts);
    }

    /** {@code le} su granice kanti uzlazno (zadnja može biti {@code +Inf}), {@code buckets} kumulativni brojači. */
    public record Host(double total, double e5, double[] le, double[] buckets) {

        @Override
        public boolean equals(Object o) {
            return o instanceof Host h && Double.compare(total, h.total) == 0 && Double.compare(e5, h.e5) == 0
                    && Arrays.equals(le, h.le) && Arrays.equals(buckets, h.buckets);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * Double.hashCode(total) + Double.hashCode(e5)) + 31 * Arrays.hashCode(le)
                    + Arrays.hashCode(buckets);
        }

        @Override
        public String toString() {
            return "Host[total=" + total + ", e5=" + e5 + ", le=" + Arrays.toString(le) + ", buckets="
                    + Arrays.toString(buckets) + "]";
        }
    }

    /** Gradi brojače redak po redak; ostale metrike preskače. */
    public static final class Builder {

        private static final class Acc {
            double total;
            double e5;
            final TreeMap<Double, Double> buckets = new TreeMap<>();
        }

        private final Map<String, Acc> hosts = new HashMap<>();
        private final java.util.function.Function<String, String> known;
        private final int maxHosts;
        private boolean overflow;

        /** Sve domene se zadržavaju (testovi, alati); granica je {@value #MAX_HOSTS} domena. */
        public Builder() {
            this(h -> true, MAX_HOSTS);
        }

        /**
         * {@code known} prima domenu malim slovima bez porta; domena koju ne prepoznaje broji se pod {@value #OTHER}.
         * Caddy bilježi i domene koje klijenti s interneta pošalju u SNI-ju ili zaglavlju Host, pa bez toga svaki
         * skener stvara novu seriju. Više od {@code maxHosts} različitih domena nakon toga je preljev
         * ({@link #overflow()}): uzorak tada nema prometa umjesto da raste bez granice.
         */
        public Builder(Predicate<String> known, int maxHosts) {
            this(maxHosts, h -> known.test(h) ? h : null);
        }

        private Builder(int maxHosts, java.util.function.Function<String, String> canonical) {
            this.known = canonical;
            this.maxHosts = maxHosts;
        }

        /**
         * {@code canonical} daje ključ serije za domenu (malim slovima, bez porta): samu domenu, wildcard stranice
         * ({@code *.example.com}) kojoj pripada ili null (tada {@value #OTHER}). Tako nasumične poddomene wildcard
         * stranice ne stvaraju po seriju.
         */
        public static Builder keyed(java.util.function.Function<String, String> canonical, int maxHosts) {
            return new Builder(maxHosts, canonical);
        }

        /** Previše različitih domena ili kanti; {@link #build()} tada nema smisla. */
        public boolean overflow() {
            return overflow;
        }

        /** Vraća false za oštećen redak. */
        public boolean line(String line) {
            if (!line.startsWith("caddy_http_request_duration_seconds_")) {
                return PromText.forEach(line, (m, v) -> {});
            }
            return PromText.forEach(line, (m, v) -> {
                String raw = m.labels().get("host");
                if (raw == null || overflow) {
                    return;
                }
                String host = normalize(raw);
                if (!host.equals(OTHER)) {
                    String key = known.apply(host);
                    host = key == null ? OTHER : key;
                }
                if (!hosts.containsKey(host) && hosts.size() >= maxHosts) {
                    overflow = true;
                    hosts.clear();
                    return;
                }
                if (m.name().equals(COUNT)) {
                    Acc a = hosts.computeIfAbsent(host, k -> new Acc());
                    a.total += v;
                    String code = m.labels().get("code");
                    if (code != null && code.startsWith("5")) {
                        a.e5 += v;
                    }
                } else if (m.name().equals(BUCKET)) {
                    Double le = le(m.labels().get("le"));
                    if (le != null) {
                        TreeMap<Double, Double> b = hosts.computeIfAbsent(host, k -> new Acc()).buckets;
                        if (!b.containsKey(le) && b.size() >= MAX_BUCKETS) {
                            overflow = true;
                            hosts.clear();
                            return;
                        }
                        b.merge(le, v, Double::sum);
                    }
                }
            });
        }

        public CaddyCounters build() {
            Map<String, Host> out = new HashMap<>();
            hosts.forEach((host, a) -> {
                double[] le = new double[a.buckets.size()];
                double[] cum = new double[a.buckets.size()];
                int i = 0;
                for (Map.Entry<Double, Double> e : a.buckets.entrySet()) {
                    le[i] = e.getKey();
                    cum[i++] = e.getValue();
                }
                out.put(host, new Host(a.total, a.e5, le, cum));
            });
            return new CaddyCounters(out);
        }

        private static Double le(String s) {
            if (s == null) {
                return null;
            }
            if (s.equals("+Inf") || s.equals("Inf")) {
                return Double.POSITIVE_INFINITY;
            }
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
