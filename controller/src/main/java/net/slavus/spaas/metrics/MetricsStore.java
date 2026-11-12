package net.slavus.spaas.metrics;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.HashMap;
import net.slavus.spaas.db.SqliteTx;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Pohrana metrika u {@code metrics.db}: sirove točke ({@code *_raw}, 15 s, 24 h) i petominutni prosjeci
 * ({@code *_5m}, 90 dana). Upit za raspon do 24 h čita sirove retke, dulji petominutne; korak je najmanji višekratnik
 * izvorne rezolucije uz koji serija ima najviše {@value #MAX_POINTS} točaka. Stanje (i granica još nesažetih upisa,
 * {@link #rollup}) je u bazi, ne u heapu.
 */
@ApplicationScoped
public class MetricsStore {

    static final int MAX_POINTS = 360;
    static final long RAW_STEP = 15;
    static final long STEP_5M = 300;
    static final long RAW_KEEP = 86_400;
    static final long KEEP_5M = 90 * 86_400L;
    static final long SPARK_STEP = 120;
    static final int SPARK_POINTS = 30;

    /** Serija se broji u granicu kardinalnosti dok je imala podatke u zadnja 24 h (starije ostaju za upite). */
    static final long ACTIVE_WINDOW = 86_400;
    static final long SUM_MIN_STEP = 30;

    private final MetricsDb db;
    private final int maxCtrSeries;
    private final int maxHostSeries;

    @Inject
    public MetricsStore(MetricsDb db,
            @ConfigProperty(name = "spaas.metrics.max-series", defaultValue = "5000") int maxCtrSeries,
            @ConfigProperty(name = "spaas.metrics.max-host-series", defaultValue = "2000") int maxHostSeries) {
        this.db = db;
        this.maxCtrSeries = maxCtrSeries;
        this.maxHostSeries = maxHostSeries;
    }

    // ---------------------------------------------------------------- upis

    /** Ključ serije i podaci za redak {@code series}; {@code lastTs} je najveći ts u paketu. */
    private record SeriesRef(String kind, String key, String node, String service, String container, long lastTs) {}

    /**
     * Upis paketa u jednoj transakciji ({@code INSERT OR IGNORE}, ponovljeni paket ne mijenja ništa). Nove serije
     * kontejnera ne nastaju preko {@code spaas.metrics.max-series}, a domena preko
     * {@code spaas.metrics.max-host-series} (odvojene granice: domene ne mogu istisnuti kontejnere); broje se serije s
     * podacima u zadnja 24 h. Vraća broj odbačenih novih serija. Kontejneri bez servisa se ne pohranjuju.
     */
    public int insert(List<NodePoint> n, List<CtrPoint> c, List<HostPoint> h) {
        Map<String, SeriesRef> refs = new LinkedHashMap<>();
        long minTs = Long.MAX_VALUE;
        for (NodePoint p : n) {
            ref(refs, "node", p.node(), p.node(), null, null, p.ts());
            minTs = Math.min(minTs, p.ts());
        }
        for (CtrPoint p : c) {
            if (p.service() == null) {
                continue;
            }
            ref(refs, "ctr", ctrKey(p), p.node(), p.service(), p.container(), p.ts());
            minTs = Math.min(minTs, p.ts());
        }
        for (HostPoint p : h) {
            ref(refs, "host", p.host(), null, null, null, p.ts());
            minTs = Math.min(minTs, p.ts());
        }
        if (refs.isEmpty()) {
            return 0;
        }
        long first = minTs;
        long last = refs.values().stream().mapToLong(SeriesRef::lastTs).max().orElse(first);
        try (Connection con = db.connection()) {
            int dropped = SqliteTx.immediate(con, tx -> {
                // u istoj transakciji kao upis: rollup (također BEGIN IMMEDIATE) vidi oboje ili ništa
                update(tx, "UPDATE meta SET value = min(value, ?) WHERE key = 'dirty_from'", first);
                Map<String, Long> ids = resolveSeries(tx, refs, last);
                try (PreparedStatement ps = tx.prepareStatement("INSERT OR IGNORE INTO node_raw(sid, ts, cpu, "
                        + "mem_used, mem_total, disk_used, disk_total, rx_bps, tx_bps, load1) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                    for (NodePoint p : n) {
                        Long sid = ids.get(refKey("node", p.node()));
                        ps.setLong(1, sid);
                        ps.setLong(2, p.ts());
                        ps.setDouble(3, p.cpu());
                        ps.setLong(4, p.memUsed());
                        ps.setLong(5, p.memTotal());
                        ps.setLong(6, p.diskUsed());
                        ps.setLong(7, p.diskTotal());
                        ps.setDouble(8, p.rxBps());
                        ps.setDouble(9, p.txBps());
                        ps.setDouble(10, p.load1());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                try (PreparedStatement ps = tx.prepareStatement(
                        "INSERT OR IGNORE INTO ctr_raw(sid, ts, cpu, mem) VALUES (?,?,?,?)")) {
                    for (CtrPoint p : c) {
                        Long sid = p.service() == null ? null : ids.get(refKey("ctr", ctrKey(p)));
                        if (sid == null) {
                            continue;
                        }
                        ps.setLong(1, sid);
                        ps.setLong(2, p.ts());
                        ps.setDouble(3, p.cpu());
                        ps.setLong(4, p.mem());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                try (PreparedStatement ps = tx.prepareStatement(
                        "INSERT OR IGNORE INTO host_raw(sid, ts, rps, e5, p95_ms) VALUES (?,?,?,?,?)")) {
                    for (HostPoint p : h) {
                        Long sid = ids.get(refKey("host", p.host()));
                        if (sid == null) {
                            continue;
                        }
                        ps.setLong(1, sid);
                        ps.setLong(2, p.ts());
                        ps.setDouble(3, p.rps());
                        ps.setDouble(4, p.e5());
                        if (p.p95Ms() == null) {
                            ps.setNull(5, Types.REAL);
                        } else {
                            ps.setDouble(5, p.p95Ms());
                        }
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                int refused = 0;
                for (SeriesRef r : refs.values()) {
                    if (!ids.containsKey(refKey(r.kind(), r.key()))) {
                        refused++;
                    }
                }
                return refused;
            });
            return dropped;
        } catch (SQLException e) {
            throw new IllegalStateException("Upis metrika nije uspio: " + e.getMessage(), e);
        }
    }

    private static String ctrKey(CtrPoint p) {
        return p.node() + "/" + p.name();
    }

    private static String refKey(String kind, String key) {
        return kind + "\u0000" + key;
    }

    private static void ref(Map<String, SeriesRef> refs, String kind, String key, String node, String service,
            String container, long ts) {
        refs.merge(refKey(kind, key), new SeriesRef(kind, key, node, service, container, ts),
                (a, b) -> b.lastTs() >= a.lastTs() ? b : a);
    }

    /**
     * Id serija iz paketa; nova serija kontejnera ili hosta preko granice svoje vrste nema id. Aktivne su serije s
     * podacima u {@value #ACTIVE_WINDOW} s prije najnovije točke paketa.
     */
    private Map<String, Long> resolveSeries(Connection tx, Map<String, SeriesRef> refs, long now) throws SQLException {
        Map<String, Long> ids = new LinkedHashMap<>();
        Map<String, Long> active = new HashMap<>();
        try (PreparedStatement find = tx.prepareStatement("SELECT id FROM series WHERE kind = ? AND key = ?");
                PreparedStatement touch = tx.prepareStatement("UPDATE series SET last_ts = max(last_ts, ?), "
                        + "node = ?, service = ?, container = ? WHERE id = ?");
                PreparedStatement add = tx.prepareStatement("INSERT INTO series(kind, key, node, service, container, "
                        + "last_ts) VALUES (?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            for (Map.Entry<String, SeriesRef> e : refs.entrySet()) {
                SeriesRef r = e.getValue();
                find.setString(1, r.kind());
                find.setString(2, r.key());
                Long id = null;
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        id = rs.getLong(1);
                    }
                }
                if (id != null) {
                    touch.setLong(1, r.lastTs());
                    touch.setString(2, r.node());
                    touch.setString(3, r.service());
                    touch.setString(4, r.container());
                    touch.setLong(5, id);
                    touch.executeUpdate();
                    ids.put(e.getKey(), id);
                    continue;
                }
                if (!r.kind().equals("node")) {
                    long count = active.containsKey(r.kind()) ? active.get(r.kind())
                            : countActive(tx, r.kind(), now - ACTIVE_WINDOW);
                    if (count >= (r.kind().equals("host") ? maxHostSeries : maxCtrSeries)) {
                        active.put(r.kind(), count);
                        continue;
                    }
                    active.put(r.kind(), count + 1);
                }
                add.setString(1, r.kind());
                add.setString(2, r.key());
                add.setString(3, r.node());
                add.setString(4, r.service());
                add.setString(5, r.container());
                add.setLong(6, r.lastTs());
                add.executeUpdate();
                try (ResultSet rs = add.getGeneratedKeys()) {
                    rs.next();
                    ids.put(e.getKey(), rs.getLong(1));
                }
            }
        }
        return ids;
    }

    private static long countActive(Connection tx, String kind, long since) throws SQLException {
        try (PreparedStatement ps = tx.prepareStatement(
                "SELECT count(*) FROM series WHERE kind = ? AND last_ts > ?")) {
            ps.setString(1, kind);
            ps.setLong(2, since);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    // ---------------------------------------------------------------- upiti

    /** Vremenska mreža upita: {@code n} koraka, zadnji je odsječak koji sadrži {@code now}. */
    private record Grid(String suffix, long from, long step, int n) {
        long until() {
            return from + n * step;
        }

        int index(long bucket) {
            long i = (bucket - from) / step;
            return i < 0 || i >= n ? -1 : (int) i;
        }
    }

    static Grid grid(Range r, long now) {
        return grid(r, now, 0);
    }

    /**
     * Mreža s korakom barem {@code minStep}: zbrojevi preko više serija ({@link #containers}, {@link #hostsTotal})
     * koriste {@value #SUM_MIN_STEP} s, da uzorci različitih nodeova pomaknuti za sekundu-dvije ne padnu u susjedne
     * korake i zbroj ne titra.
     */
    static Grid grid(Range r, long now, long minStep) {
        long length = r.length().toSeconds();
        boolean raw = length <= RAW_KEEP;
        long base = raw ? RAW_STEP : STEP_5M;
        long step = base;
        while (step < minStep || (length + step - 1) / step > MAX_POINTS) {
            step += base;
        }
        int n = (int) ((length + step - 1) / step);
        long end = Math.floorDiv(now, step) * step;
        return new Grid(raw ? "raw" : "5m", end - (n - 1) * step, step, n);
    }

    private static Double[] empty(int n) {
        return new Double[n];
    }

    private static Points points(Grid g, Double[] values) {
        return new Points(g.from(), g.step(), Collections.unmodifiableList(Arrays.asList(values)));
    }

    private static Double val(ResultSet rs, int col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }

    /** {@code cpu} (%), {@code mem} i {@code disk} (% zauzeća), {@code rx} i {@code tx} (B/s). */
    public Map<String, Points> node(String node, Range r, long now) {
        Grid g = grid(r, now);
        String[] keys = {"cpu", "mem", "disk", "rx", "tx"};
        Double[][] v = new Double[keys.length][];
        for (int i = 0; i < keys.length; i++) {
            v[i] = empty(g.n());
        }
        String sql = "SELECT (ts / ?) * ? AS b, avg(cpu), "
                + "avg(CASE WHEN mem_total > 0 THEN mem_used * 100.0 / mem_total END), "
                + "avg(CASE WHEN disk_total > 0 THEN disk_used * 100.0 / disk_total END), avg(rx_bps), avg(tx_bps) "
                + "FROM node_" + g.suffix() + " WHERE sid = (SELECT id FROM series WHERE kind = 'node' AND key = ?) "
                + "AND ts >= ? AND ts < ? GROUP BY b";
        query(sql, rs -> {
            int i = g.index(rs.getLong(1));
            if (i >= 0) {
                for (int k = 0; k < keys.length; k++) {
                    v[k][i] = val(rs, k + 2);
                }
            }
        }, g.step(), g.step(), node, g.from(), g.until());
        Map<String, Points> out = new LinkedHashMap<>();
        for (int k = 0; k < keys.length; k++) {
            out.put(keys[k], points(g, v[k]));
        }
        return out;
    }

    /**
     * {@code cpu} (% jedne jezgre) i {@code mem} (bajtovi) zbrojeni po servisu te {@code cpu:<kontejner>} i
     * {@code mem:<kontejner>} po compose servisu (zbroj replika i nodeova).
     */
    public Map<String, Points> containers(String service, Range r, long now) {
        Grid g = grid(r, now, SUM_MIN_STEP);
        Double[] cpu = empty(g.n());
        Double[] mem = empty(g.n());
        Map<String, Double[]> perCpu = new java.util.TreeMap<>();
        Map<String, Double[]> perMem = new java.util.TreeMap<>();
        String sql = "SELECT s.container, (x.ts / ?) * ? AS b, avg(x.cpu), avg(x.mem) FROM ctr_" + g.suffix()
                + " x JOIN series s ON s.id = x.sid WHERE s.kind = 'ctr' AND s.service = ? AND x.ts >= ? AND x.ts < ? "
                + "GROUP BY x.sid, b";
        query(sql, rs -> {
            int i = g.index(rs.getLong(2));
            if (i < 0) {
                return;
            }
            String container = String.valueOf(rs.getString(1));
            Double c = val(rs, 3);
            Double m = val(rs, 4);
            add(cpu, i, c);
            add(mem, i, m);
            add(perCpu.computeIfAbsent(container, k -> empty(g.n())), i, c);
            add(perMem.computeIfAbsent(container, k -> empty(g.n())), i, m);
        }, g.step(), g.step(), service, g.from(), g.until());
        Map<String, Points> out = new LinkedHashMap<>();
        out.put("cpu", points(g, cpu));
        out.put("mem", points(g, mem));
        perCpu.forEach((k, v) -> out.put("cpu:" + k, points(g, v)));
        perMem.forEach((k, v) -> out.put("mem:" + k, points(g, v)));
        return out;
    }

    private static void add(Double[] arr, int i, Double v) {
        if (v != null) {
            arr[i] = arr[i] == null ? v : arr[i] + v;
        }
    }

    /**
     * {@code rps} i {@code e5} (u sekundi) te {@code p95} (ms) domene. Za p95 se uzima najveća vrijednost u koraku,
     * kao u petominutnom sažetku (prosjek kvantila bi sakrio vrhove).
     */
    public Map<String, Points> host(String host, Range r, long now) {
        Grid g = grid(r, now);
        Double[] rps = empty(g.n());
        Double[] e5 = empty(g.n());
        Double[] p95 = empty(g.n());
        String sql = "SELECT (ts / ?) * ? AS b, avg(rps), avg(e5), max(p95_ms) FROM host_" + g.suffix()
                + " WHERE sid = (SELECT id FROM series WHERE kind = 'host' AND key = ?) AND ts >= ? AND ts < ? "
                + "GROUP BY b";
        query(sql, rs -> {
            int i = g.index(rs.getLong(1));
            if (i >= 0) {
                rps[i] = val(rs, 2);
                e5[i] = val(rs, 3);
                p95[i] = val(rs, 4);
            }
        }, g.step(), g.step(), host, g.from(), g.until());
        Map<String, Points> out = new LinkedHashMap<>();
        out.put("rps", points(g, rps));
        out.put("e5", points(g, e5));
        out.put("p95", points(g, p95));
        return out;
    }

    /** Ukupno preko svih domena: {@code rps} (zahtjeva u sekundi) i {@code e5pct} (udio 5xx u %). */
    public Map<String, Points> hostsTotal(Range r, long now) {
        return hostsTotal(r, now, null);
    }

    /** Kao {@link #hostsTotal(Range, long)}, samo preko domena {@code hosts} (null = sve). */
    public Map<String, Points> hostsTotal(Range r, long now, Collection<String> hosts) {
        Grid g = grid(r, now, SUM_MIN_STEP);
        if (hosts != null && hosts.isEmpty()) {
            Map<String, Points> out = new LinkedHashMap<>();
            out.put("rps", points(g, empty(g.n())));
            out.put("e5pct", points(g, empty(g.n())));
            return out;
        }
        // uvijek po serijama domena: upit ide kroz primarni ključ (sid, ts), i na petominutnim tablicama bez indeksa
        String only = hosts == null ? " AND sid IN (SELECT id FROM series WHERE kind = 'host')"
                : " AND sid IN (SELECT id FROM series WHERE kind = 'host' AND key IN ("
                        + String.join(",", Collections.nCopies(hosts.size(), "?")) + "))";
        List<Object> args = new ArrayList<>(List.of(g.step(), g.step(), g.from(), g.until()));
        if (hosts != null) args.addAll(hosts);
        Double[] rps = empty(g.n());
        Double[] e5pct = empty(g.n());
        String sql = "SELECT b, sum(r), sum(e) FROM (SELECT (ts / ?) * ? AS b, avg(rps) AS r, avg(e5) AS e FROM host_"
                + g.suffix() + " WHERE ts >= ? AND ts < ?" + only + " GROUP BY sid, b) GROUP BY b";
        query(sql, rs -> {
            int i = g.index(rs.getLong(1));
            if (i >= 0) {
                Double total = val(rs, 2);
                Double errors = val(rs, 3);
                rps[i] = total;
                e5pct[i] = total == null || errors == null || total <= 0 ? null : errors * 100.0 / total;
            }
        }, args.toArray());
        Map<String, Points> out = new LinkedHashMap<>();
        out.put("rps", points(g, rps));
        out.put("e5pct", points(g, e5pct));
        return out;
    }

    /**
     * Zadnjih 60 min u {@value #SPARK_POINTS} točaka za tablice, po ključu serije (svaki traženi ključ je u
     * rezultatu, bez podataka sa samim prazninama). {@code kind} je {@code node}, {@code ctr} ili {@code host}, uz
     * izborno {@code :<metrika>}: {@code node:cpu} (zadano), {@code node:mem}, {@code node:disk}, {@code ctr:cpu}
     * (zadano), {@code ctr:mem}, {@code host:rps} (zadano), {@code host:e5}.
     */
    public Map<String, List<Double>> sparks(String kind, Collection<String> keys, long now) {
        int colon = kind.indexOf(':');
        String k = colon < 0 ? kind : kind.substring(0, colon);
        String metric = colon < 0 ? "" : kind.substring(colon + 1);
        String expr = switch (k + ":" + metric) {
            case "node:", "node:cpu" -> "x.cpu";
            case "node:mem" -> "CASE WHEN x.mem_total > 0 THEN x.mem_used * 100.0 / x.mem_total END";
            case "node:disk" -> "CASE WHEN x.disk_total > 0 THEN x.disk_used * 100.0 / x.disk_total END";
            case "ctr:", "ctr:cpu" -> "x.cpu";
            case "ctr:mem" -> "x.mem";
            case "host:", "host:rps" -> "x.rps";
            case "host:e5" -> "x.e5";
            default -> throw new IllegalArgumentException("Nepoznata vrsta sparka: " + kind);
        };
        long end = Math.floorDiv(now, SPARK_STEP) * SPARK_STEP;
        long from = end - (SPARK_POINTS - 1) * SPARK_STEP;
        Map<String, Double[]> v = new LinkedHashMap<>();
        for (String key : keys) {
            v.put(key, empty(SPARK_POINTS));
        }
        if (!v.isEmpty()) {
            String in = String.join(",", Collections.nCopies(v.size(), "?"));
            String sql = "SELECT s.key, (x.ts / ?) * ? AS b, avg(" + expr + ") FROM " + k + "_raw x JOIN series s "
                    + "ON s.id = x.sid WHERE s.kind = ? AND s.key IN (" + in + ") AND x.ts >= ? AND x.ts < ? "
                    + "GROUP BY x.sid, b";
            List<Object> args = new ArrayList<>(List.of(SPARK_STEP, SPARK_STEP, k));
            args.addAll(v.keySet());
            args.add(from);
            args.add(end + SPARK_STEP);
            query(sql, rs -> {
                long i = (rs.getLong(2) - from) / SPARK_STEP;
                Double[] arr = v.get(rs.getString(1));
                if (arr != null && i >= 0 && i < SPARK_POINTS) {
                    arr[(int) i] = val(rs, 3);
                }
            }, args.toArray());
        }
        Map<String, List<Double>> out = new LinkedHashMap<>();
        v.forEach((key, arr) -> out.put(key, Collections.unmodifiableList(Arrays.asList(arr))));
        return out;
    }

    @FunctionalInterface
    private interface Row {
        void accept(ResultSet rs) throws SQLException;
    }

    private void query(String sql, Row row, Object... args) {
        try (Connection c = db.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    row.accept(rs);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje metrika nije uspjelo: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- disk po servisu, kursor

    /** Zamjenjuje sve retke noda i vrste ({@code data} ili {@code backups}). */
    public void putDu(String node, String kind, Map<String, Long> bytesByService, long ts) {
        try (Connection c = db.connection()) {
            SqliteTx.immediate(c, tx -> {
                try (PreparedStatement del = tx.prepareStatement("DELETE FROM du WHERE node = ? AND kind = ?")) {
                    del.setString(1, node);
                    del.setString(2, kind);
                    del.executeUpdate();
                }
                try (PreparedStatement ins = tx.prepareStatement(
                        "INSERT INTO du(node, kind, service, bytes, ts) VALUES (?,?,?,?,?)")) {
                    for (Map.Entry<String, Long> e : bytesByService.entrySet()) {
                        ins.setString(1, node);
                        ins.setString(2, kind);
                        ins.setString(3, e.getKey());
                        ins.setLong(4, e.getValue());
                        ins.setLong(5, ts);
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Upis zauzeća diska noda " + node + " nije uspio: " + e.getMessage(), e);
        }
    }

    public Map<String, Long> du(String node, String kind) {
        Map<String, Long> out = new LinkedHashMap<>();
        query("SELECT service, bytes FROM du WHERE node = ? AND kind = ? ORDER BY service",
                rs -> out.put(rs.getString(1), rs.getLong(2)), node, kind);
        return out;
    }

    /** Vrijeme zadnjeg mjerenja du po servisu (epoch s), za {@code kind} {@code data} ili {@code backups}. */
    public Map<String, Long> duTs(String node, String kind) {
        Map<String, Long> out = new LinkedHashMap<>();
        query("SELECT service, ts FROM du WHERE node = ? AND kind = ? ORDER BY service",
                rs -> out.put(rs.getString(1), rs.getLong(2)), node, kind);
        return out;
    }

    /** Prosjek CPU-a noda (%) iz sirovih točaka s {@code from <= ts < until}; NaN kad točaka nema. */
    public double cpuAvg(String node, long from, long until) {
        double[] v = {Double.NaN};
        query("SELECT avg(cpu) FROM node_raw WHERE sid = (SELECT id FROM series WHERE kind = 'node' AND key = ?) "
                + "AND ts >= ? AND ts < ?", rs -> {
                    double d = rs.getDouble(1);
                    if (!rs.wasNull()) v[0] = d;
                }, node, from, until);
        return v[0];
    }

    /** Zauzeće RAM-a noda (%) u zadnjih najviše {@code n} sirovih točaka s {@code ts >= from}, najnovija prva. */
    public List<Double> lastMemPct(String node, long from, int n) {
        List<Double> out = new ArrayList<>();
        query("SELECT mem_used * 100.0 / mem_total FROM node_raw WHERE sid = (SELECT id FROM series WHERE kind = "
                + "'node' AND key = ?) AND ts >= ? AND mem_total > 0 ORDER BY ts DESC LIMIT ?",
                rs -> out.add(rs.getDouble(1)), node, from, n);
        return out;
    }

    /** Uklonjeni node: brišu se njegov kursor i zauzeće diska (serije ostaju do brisanja nakon 90 dana). */
    public void forgetNode(String node) {
        try (Connection c = db.connection()) {
            SqliteTx.immediate(c, tx -> {
                for (String table : List.of("du", "cursor")) {
                    try (PreparedStatement ps = tx.prepareStatement("DELETE FROM " + table + " WHERE node = ?")) {
                        ps.setString(1, node);
                        ps.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje stanja noda " + node + " nije uspjelo: " + e.getMessage(), e);
        }
    }

    /** Kursori i zauzeće diska nodeova kojih više nema (npr. uklonjenih dok kontroler nije radio); vraća ta imena. */
    public java.util.Set<String> staleNodes(java.util.Set<String> nodes) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        query("SELECT node FROM cursor UNION SELECT node FROM du", rs -> {
            if (!nodes.contains(rs.getString(1))) out.add(rs.getString(1));
        });
        return out;
    }

    public OptionalLong cursor(String node) {
        long[] v = {Long.MIN_VALUE};
        query("SELECT last_ts FROM cursor WHERE node = ?", rs -> v[0] = rs.getLong(1), node);
        return v[0] == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(v[0]);
    }

    public void setCursor(String node, long ts) {
        try (Connection c = db.connection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO cursor(node, last_ts) VALUES (?, ?) ON CONFLICT(node) DO UPDATE SET last_ts = excluded.last_ts")) {
            ps.setString(1, node);
            ps.setLong(2, ts);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Upis kursora noda " + node + " nije uspio: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- rollup

    /**
     * Puni {@code *_5m} za završene petominutne odsječke od najranijeg upisa nakon prethodnog rollupa (prosjek, za
     * {@code p95_ms} maksimum odsječka). Granica {@code dirty_from} je u bazi i mijenja se u istoj transakciji kao upis
     * (oboje {@code BEGIN IMMEDIATE}), pa istodobni upis i rollup ne gube odsječak, a restart kontrolera ne znači
     * ponovno čitanje svih sirovih redaka.
     * <ul>
     *   <li>Odsječak čiji su sirovi retci još svi u bazi (nakon granice brisanja od 24 h) ponovno se računa iz njih kad
     *       u njega stignu zaostali uzorci, pa je ponovljeni rollup idempotentan.</li>
     *   <li>Odsječak stariji od te granice ima samo zaostale retke (ostali su obrisani), pa se ne prepisuje: upisuje se
     *       samo kad ga još nema. Ponovljeni stari paket tako ne kvari dobar prosjek.</li>
     * </ul>
     * Zatim briše sirove retke starije od 24 h (granica na početku odsječka, pa se nijedan odsječak ne sažme
     * djelomično), petominutne starije od 90 dana i serije bez podataka 90 dana.
     */
    public void rollup(long now) {
        long end = Math.floorDiv(now, STEP_5M) * STEP_5M;
        long rawCutoff = Math.floorDiv(now - RAW_KEEP, STEP_5M) * STEP_5M;
        long cutoff5m = now - KEEP_5M;
        try (Connection c = db.connection()) {
            SqliteTx.immediate(c, tx -> {
                long dirty;
                try (Statement st = tx.createStatement();
                        ResultSet rs = st.executeQuery("SELECT value FROM meta WHERE key = 'dirty_from'")) {
                    dirty = rs.next() ? rs.getLong(1) : 0;
                }
                long from = Math.floorDiv(Math.min(dirty, end), STEP_5M) * STEP_5M;
                long split = Math.max(from, Math.min(rawCutoff, end));
                if (from < split) {
                    summarize(tx, "INSERT OR IGNORE", from, split);
                }
                if (split < end) {
                    summarize(tx, "INSERT OR REPLACE", split, end);
                }
                update(tx, "UPDATE meta SET value = ? WHERE key = 'dirty_from'", end);
                for (String t : List.of("node", "ctr", "host")) {
                    update(tx, "DELETE FROM " + t + "_raw WHERE ts < ?", rawCutoff);
                    // po seriji kroz primarni ključ (sid, ts): petominutne tablice nemaju indeks po ts
                    try (PreparedStatement ps = tx.prepareStatement("DELETE FROM " + t + "_5m WHERE sid IN "
                            + "(SELECT id FROM series WHERE kind = ?) AND ts < ?")) {
                        ps.setString(1, t);
                        ps.setLong(2, cutoff5m);
                        ps.executeUpdate();
                    }
                }
                update(tx, "DELETE FROM series WHERE last_ts < ?", cutoff5m);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Sažimanje metrika nije uspjelo: " + e.getMessage(), e);
        }
    }

    private static void summarize(Connection tx, String verb, long from, long until) throws SQLException {
        update(tx, verb + " INTO node_5m(sid, ts, cpu, mem_used, mem_total, disk_used, disk_total, rx_bps, tx_bps, "
                + "load1) SELECT sid, (ts / 300) * 300 AS b, avg(cpu), CAST(avg(mem_used) AS INTEGER), "
                + "CAST(avg(mem_total) AS INTEGER), CAST(avg(disk_used) AS INTEGER), CAST(avg(disk_total) AS INTEGER), "
                + "avg(rx_bps), avg(tx_bps), avg(load1) FROM node_raw WHERE ts >= ? AND ts < ? GROUP BY sid, b",
                from, until);
        update(tx, verb + " INTO ctr_5m(sid, ts, cpu, mem) SELECT sid, (ts / 300) * 300 AS b, avg(cpu), "
                + "CAST(avg(mem) AS INTEGER) FROM ctr_raw WHERE ts >= ? AND ts < ? GROUP BY sid, b", from, until);
        update(tx, verb + " INTO host_5m(sid, ts, rps, e5, p95_ms) SELECT sid, (ts / 300) * 300 AS b, avg(rps), "
                + "avg(e5), max(p95_ms) FROM host_raw WHERE ts >= ? AND ts < ? GROUP BY sid, b", from, until);
    }

    private static void update(Connection tx, String sql, long... args) throws SQLException {
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setLong(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }
}
