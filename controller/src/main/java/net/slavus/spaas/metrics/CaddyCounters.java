package net.slavus.spaas.metrics;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Brojači Caddyja po domeni (labela {@code host} uz {@code metrics { per_host }}; nepoznate su {@code _other}) iz
 * histograma {@code caddy_http_request_duration_seconds}: {@code _count} zbrojen preko svih ostalih labela (ukupno i
 * 5xx po labeli {@code code}) te kumulativne kante {@code _bucket} po {@code le}. Sirov {@code /metrics} i tekst koji je
 * kolektor već zbrojio po (host, code) i (host, le) daju isti rezultat.
 */
public record CaddyCounters(Map<String, Host> hosts) {

    static final String COUNT = "caddy_http_request_duration_seconds_count";
    static final String BUCKET = "caddy_http_request_duration_seconds_bucket";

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

        /** Vraća false za oštećen redak. */
        public boolean line(String line) {
            if (!line.startsWith("caddy_http_request_duration_seconds_")) {
                return PromText.forEach(line, (m, v) -> {});
            }
            return PromText.forEach(line, (m, v) -> {
                String host = m.labels().get("host");
                if (host == null) {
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
                        hosts.computeIfAbsent(host, k -> new Acc()).buckets.merge(le, v, Double::sum);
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
