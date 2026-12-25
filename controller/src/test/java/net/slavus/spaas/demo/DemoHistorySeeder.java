package net.slavus.spaas.demo;

import net.slavus.spaas.Mappers;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.metrics.CtrPoint;
import net.slavus.spaas.metrics.HostPoint;
import net.slavus.spaas.metrics.MetricsDb;
import net.slavus.spaas.metrics.MetricsStore;
import net.slavus.spaas.metrics.NodePoint;
import net.slavus.spaas.notify.Message;
import net.slavus.spaas.notify.NotifyState;
import net.slavus.spaas.upgrade.ImageRef;
import net.slavus.spaas.upgrade.RegistryClient;
import net.slavus.spaas.upgrade.TagCache;
import org.sqlite.SQLiteDataSource;

/**
 * Povijest demo klastera Northwind za screenshotove (samo testni/dev kod, nikad u produkcijskom kodu). Piše u stanje
 * zaustavljenog kontrolera ({@code <state-dir>}):
 * <ul>
 *   <li>{@code metrics.db}: 30 dana metrika nodeova, kontejnera i domena kroz {@link MetricsStore} kao pravi
 *       kolektor (točke na 15 s, rollup na kraju svakog dana), dnevni ritam, vikend, jedan vršak (api, prije 9 dana),
 *       servis {@code docs} zaustavljen prije 2 dana;</li>
 *   <li>{@code spaas.db}: 30 dnevnih backupa servisa {@value #BACKUP_SERVICE} (jedan neuspio, jedan provjeren
 *       vraćanjem), zapis provjere, dvije poslane obavijesti, tagovi registryja (dostupna nadogradnja postgresa);</li>
 *   <li>{@code <backupsOut>/postgres/<ts>/manifest.json} i {@code last.json} za node (sinkronizacija stanja backupa
 *       ih čita s noda i čuva oznaku provjere i neuspjeli pokušaj iz baze).</li>
 * </ul>
 * Odbija svako stanje čija radna kopija repoa nema {@code baseDomain: northwind.example} (zaštita od pisanja u pravi
 * kontroler). Isti seed i isto vrijeme daju iste podatke.
 *
 * <pre>java -cp … net.slavus.spaas.demo.DemoHistorySeeder &lt;state-dir&gt; &lt;backups-out&gt; [seed]</pre>
 */
public final class DemoHistorySeeder {

    public static final String DEMO_DOMAIN = "northwind.example";
    public static final String BACKUP_SERVICE = "postgres";
    public static final String POSTGRES_IMAGE = "postgres:16.4-alpine";
    public static final List<String> NODES = List.of("gateway", "node-1", "node-2");

    /** Kontejner spaas servisa: compose projekt je ime servisa, kontejner {@code <servis>-<compose servis>-1}. */
    public record Ctr(String node, String service, String container) {
        public String name() {
            return service + "-" + container + "-1";
        }

        public String key() {
            return node + "/" + name();
        }
    }

    public static final List<Ctr> CONTAINERS = List.of(
            new Ctr("node-1", "web", "web"),
            new Ctr("node-1", "api", "api"),
            new Ctr("node-1", "postgres", "db"),
            new Ctr("node-1", "docs", "web"),
            new Ctr("node-2", "garage", "garage"),
            new Ctr("node-2", "mail", "mailpit"));

    public static final List<String> HOSTS = List.of("www." + DEMO_DOMAIN, "api." + DEMO_DOMAIN,
            "docs." + DEMO_DOMAIN, "s3." + DEMO_DOMAIN, "mail." + DEMO_DOMAIN);

    /** Zaustavljeni servis (docs): nema točaka zadnja 2 dana. */
    static final String STOPPED_SERVICE = "docs";
    static final long DAY = 86_400;
    static final long STEP = 15;
    static final int DAYS = 30;
    static final long GIB = 1024L * 1024 * 1024;
    private static final Pattern DEMO = Pattern.compile("(?m)^baseDomain:\\s*" + Pattern.quote(DEMO_DOMAIN) + "\\s*$");
    private static final ObjectMapper JSON = Mappers.json();
    private static final DateTimeFormatter DIR = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private DemoHistorySeeder() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("upotreba: DemoHistorySeeder <state-dir> <backups-out> [seed] [keys-dir]");
            System.exit(2);
        }
        long seed = args.length > 2 ? Long.parseLong(args[2]) : 2026;
        long t0 = System.nanoTime();
        seed(Path.of(args[0]), Path.of(args[1]), Instant.now().getEpochSecond(), seed);
        if (args.length > 3) enableTotp(Path.of(args[0]), Path.of(args[3]), TOTP_USER);
        System.out.printf("povijest demo klastera upisana za %d s%n", (System.nanoTime() - t0) / 1_000_000_000);
    }

    public static boolean stoppedSeries(String key) {
        return key.contains("/" + STOPPED_SERVICE + "-") || key.startsWith(STOPPED_SERVICE + ".");
    }

    /** Odbija stanje koje nije demo klaster Northwind (prije ikakvog upisa). */
    static void requireDemo(Path stateDir) {
        Path cluster = stateDir.resolve("repo/cluster.yml");
        String yml;
        try {
            yml = Files.isRegularFile(cluster) ? Files.readString(cluster) : "";
        } catch (IOException e) {
            yml = "";
        }
        if (!DEMO.matcher(yml).find()) {
            throw new IllegalStateException("odbijeno: " + stateDir + " nije stanje demo klastera (" + cluster
                    + " nema baseDomain: " + DEMO_DOMAIN + ")");
        }
        for (String db : List.of("metrics.db", "spaas.db")) {
            if (!Files.isRegularFile(stateDir.resolve(db))) {
                throw new IllegalStateException("odbijeno: nema " + stateDir.resolve(db)
                        + " (kontroler demo klastera se još nije pokrenuo)");
            }
        }
    }

    public static void seed(Path stateDir, Path backupsOut, long now, long seed) {
        requireDemo(stateDir);
        Random rnd = new Random(seed);
        seedMetrics(MetricsDb.file(stateDir.resolve("metrics.db")), now, rnd);
        SQLiteDataSource db = new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:" + stateDir.resolve("spaas.db"));
        db.setBusyTimeout(10_000);
        try {
            seedBackups(db, backupsOut, now, rnd);
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("upis backupa demo klastera nije uspio: " + e.getMessage(), e);
        }
        seedNotifications(db, now);
        new TagCache(db).store(ImageRef.parse(POSTGRES_IMAGE).cacheKey(), new RegistryClient.TagList.Ok(List.of(
                "16.2-alpine", "16.3-alpine", "16.4-alpine", "16.5-alpine", "16.6-alpine", "17.1-alpine",
                "17.2-alpine", "latest", "alpine"), null), Instant.ofEpochSecond(now));
    }

    /** Demo korisnik s uključenim TOTP-om (zaslon korisnika i prava pokazuje MFA). */
    public static final String TOTP_USER = "ana";

    /**
     * Uključuje TOTP korisniku {@code user} u {@code spaas.db} demo klastera (kontroler zaustavljen): nova tajna,
     * zapečaćena ključem {@code <keysDir>/totp.key} (stvara ga ako ga nema). Već uključen TOTP ostaje kakav jest.
     */
    public static void enableTotp(Path stateDir, Path keysDir, String user) {
        requireDemo(stateDir);
        SQLiteDataSource db = new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:" + stateDir.resolve("spaas.db"));
        db.setBusyTimeout(10_000);
        net.slavus.spaas.auth.UserStore users = new net.slavus.spaas.auth.UserStore(db);
        var local = users.find(user).orElseThrow(() -> new IllegalStateException("nema korisnika " + user));
        if (local.totpEnabled()) return;
        byte[] sealed = net.slavus.spaas.auth.DemoTotpKey.seal(keysDir,
                net.slavus.spaas.auth.Totp.newSecret().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        users.enableTotp(user, sealed, 0);
    }

    // ---------------------------------------------------------------- metrike

    /** Dnevni ritam (0..1): najniže oko 4 h, najviše oko 14 h po lokalnom vremenu (UTC+1); vikend slabiji. */
    static double rhythm(long t) {
        long local = t + 3600;
        double hour = (local % DAY) / 3600.0;
        double f = 0.5 + 0.5 * Math.sin((hour - 8) / 24 * 2 * Math.PI);
        long dow = Math.floorDiv(local, DAY) % 7; // 0 = četvrtak (1970-01-01)
        boolean weekend = dow == 2 || dow == 3;
        return weekend ? f * 0.55 : f;
    }

    /** Vršak: 40 min opterećenja api servisa prije 9 dana (14:20 lokalno), 0..1. */
    static double spike(long t, long now) {
        long day = Math.floorDiv(now - 9 * DAY, DAY) * DAY;
        long start = day + 13 * 3600 + 20 * 60;
        if (t < start || t >= start + 40 * 60) return 0;
        double x = (t - start) / 2400.0;
        return Math.sin(x * Math.PI);
    }

    private static void seedMetrics(DataSource ds, long now, Random rnd) {
        MetricsStore store = new MetricsStore(new MetricsDb(ds), 5000, 2000);
        long start = Math.floorDiv(now - DAYS * DAY, 300) * 300;
        long stoppedAt = Math.floorDiv(now - 2 * DAY, 300) * 300;
        Map<String, Double> drift = new TreeMap<>();
        for (long dayStart = start; dayStart <= now; dayStart += DAY) {
            long dayEnd = Math.min(dayStart + DAY, now + 1);
            List<NodePoint> n = new ArrayList<>();
            List<CtrPoint> c = new ArrayList<>();
            List<HostPoint> h = new ArrayList<>();
            for (long t = dayStart; t < dayEnd; t += STEP) {
                double f = rhythm(t);
                double s = spike(t, now);
                double age = (double) (t - start) / (DAYS * DAY);
                for (int i = 0; i < NODES.size(); i++) {
                    String node = NODES.get(i);
                    double base = new double[] {6, 14, 9}[i];
                    double amp = new double[] {10, 30, 14}[i];
                    double cpu = clamp(base + amp * f + noise(drift, node, rnd, 2.5) + (i == 1 ? 55 * s : 0), 1, 99);
                    long memTotal = new long[] {4, 8, 4}[i] * GIB;
                    double memPct = new double[] {0.38, 0.52, 0.46}[i] + 0.08 * f + 0.04 * age + (i == 1 ? 0.1 * s : 0);
                    long diskTotal = new long[] {80, 160, 320}[i] * GIB;
                    double diskPct = new double[] {0.22, 0.41, 0.33}[i] + new double[] {0.02, 0.06, 0.12}[i] * age;
                    double net = new double[] {900_000, 1_400_000, 400_000}[i] * (0.15 + f) * (1 + 2 * s);
                    n.add(new NodePoint(node, t, round(cpu), (long) (memTotal * clamp(memPct, 0, 0.97)), memTotal,
                            (long) (diskTotal * diskPct), diskTotal, round(net * (1 + 0.1 * rnd.nextDouble())),
                            round(net * 0.6 * (1 + 0.1 * rnd.nextDouble())),
                            round(cpu / 100 * new int[] {2, 4, 2}[i] * 1.2)));
                }
                for (Ctr k : CONTAINERS) {
                    if (k.service().equals(STOPPED_SERVICE) && t >= stoppedAt) continue;
                    double[] p = ctrProfile(k.service());
                    double load = k.service().equals("api") ? f + 3 * s : f;
                    double cpu = clamp(p[0] + p[1] * load + noise(drift, k.key(), rnd, p[0] / 2), 0.1, 390);
                    long mem = (long) ((p[2] + p[3] * f + (k.service().equals("api") ? 120 * s : 0)) * 1024 * 1024);
                    c.add(new CtrPoint(k.node(), k.service(), k.container(), k.name(), t, round(cpu), mem));
                }
                for (String host : HOSTS) {
                    if (stoppedSeries(host) && t >= stoppedAt) continue;
                    double peak = hostPeak(host);
                    double rps = Math.max(0, peak * (0.04 + f) * (1 + 0.15 * rnd.nextGaussian())
                            + (host.startsWith("api.") ? 40 * s : 0));
                    double e5 = host.startsWith("api.") ? rps * (0.0005 + 0.08 * s) : rps * 0.0003;
                    Double p95 = rps < 0.01 ? null
                            : round(hostLatency(host) * (1 + 0.25 * rnd.nextDouble() + (host.startsWith("api.") ? 6 * s : 0)));
                    h.add(new HostPoint(host, t, round(rps), round(e5), p95));
                }
            }
            store.insert(n, c, h);
            store.rollup(dayEnd - 1);
        }
        store.rollup(now);
        Map<String, Map<String, Long>> data = new LinkedHashMap<>();
        data.put("node-1", Map.of("web", 48L << 20, "api", 12L << 20, "postgres", 3_400L << 20, "docs", 9L << 20));
        data.put("node-2", Map.of("garage", 41L * GIB, "mail", 220L << 20));
        data.forEach((node, m) -> store.putDu(node, "data", m, now));
        store.putDu("node-1", "backups", Map.of("postgres", 6_100L << 20, "web", 64L << 20), now);
    }

    /** cpu osnovica, cpu amplituda (% jedne jezgre), memorija osnovica i amplituda (MiB). */
    private static double[] ctrProfile(String svc) {
        return switch (svc) {
            case "web" -> new double[] {0.8, 6, 18, 6};
            case "api" -> new double[] {2.5, 22, 210, 70};
            case "postgres" -> new double[] {1.5, 14, 380, 90};
            case "docs" -> new double[] {0.3, 1.5, 12, 2};
            case "garage" -> new double[] {1.2, 5, 140, 40};
            default -> new double[] {0.4, 1, 28, 4};
        };
    }

    private static double hostPeak(String host) {
        return switch (host.substring(0, host.indexOf('.'))) {
            case "www" -> 18;
            case "api" -> 32;
            case "s3" -> 4;
            case "docs" -> 1.5;
            default -> 0.6;
        };
    }

    private static double hostLatency(String host) {
        return switch (host.substring(0, host.indexOf('.'))) {
            case "www" -> 38;
            case "api" -> 95;
            case "s3" -> 60;
            default -> 25;
        };
    }

    /** Glatki šum (AR(1)) po seriji. */
    private static double noise(Map<String, Double> state, String key, Random rnd, double scale) {
        double v = state.getOrDefault(key, 0.0) * 0.9 + rnd.nextGaussian() * 0.3;
        state.put(key, v);
        return v * scale;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    // ---------------------------------------------------------------- backupi, obavijesti

    private static void seedBackups(DataSource ds, Path out, long now, Random rnd) throws IOException, SQLException {
        // dnevni backup u 02:30 UTC; zadnji je najmanje sat star
        long latest = Math.floorDiv(now - 3600 - 9000, DAY) * DAY + 9000;
        long failedTs = latest - 3 * DAY;
        long verifiedTs = latest - 6 * DAY;
        String verifiedSnapshot = null;
        Path dir = out.resolve(BACKUP_SERVICE);
        Files.createDirectories(dir);
        try (Connection c = ds.getConnection();
                PreparedStatement ins = c.prepareStatement("INSERT OR REPLACE INTO backup_snapshot(service, ts, status,"
                        + " size_bytes, duration_sec, \"commit\", location, verified, reason, mode, images)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            for (int d = DAYS - 1; d >= 0; d--) {
                long t = latest - d * DAY + rnd.nextInt(40);
                long day = latest - d * DAY;
                boolean failed = day == failedTs;
                long size = (long) ((182 + (DAYS - d) * 0.9 + rnd.nextDouble() * 3) * 1024 * 1024);
                long duration = 24 + rnd.nextInt(30);
                String ts = Instant.ofEpochSecond(t).toString();
                ins.setString(1, BACKUP_SERVICE);
                ins.setString(2, ts);
                ins.setString(3, failed ? "failed" : "ok");
                ins.setObject(4, failed ? null : size);
                ins.setLong(5, failed ? 7 : duration);
                ins.setString(6, null);
                ins.setString(7, "local");
                ins.setInt(8, day == verifiedTs ? 1 : 0);
                ins.setString(9, "schedule");
                ins.setString(10, "online");
                ins.setString(11, failed ? null : JSON.writeValueAsString(Map.of("db", POSTGRES_IMAGE)));
                ins.executeUpdate();
                if (day == verifiedTs) verifiedSnapshot = ts;
                if (failed) continue;
                Map<String, Object> manifest = new LinkedHashMap<>();
                manifest.put("ts", ts);
                manifest.put("sizeBytes", size);
                manifest.put("reason", "schedule");
                manifest.put("mode", "online");
                manifest.put("imageRefs", Map.of("db", POSTGRES_IMAGE));
                Path snap = dir.resolve(DIR.format(Instant.ofEpochSecond(t)));
                Files.createDirectories(snap);
                Files.writeString(snap.resolve("manifest.json"), JSON.writeValueAsString(manifest) + "\n");
                if (d == 0) {
                    Map<String, Object> last = new LinkedHashMap<>(manifest);
                    last.remove("imageRefs");
                    last.put("status", "ok");
                    last.put("durationSec", duration);
                    Files.writeString(dir.resolve("last.json"), JSON.writeValueAsString(last) + "\n");
                }
            }
            try (PreparedStatement v = c.prepareStatement("INSERT OR REPLACE INTO backup_verify(service, ts,"
                    + " snapshot_ts, status, output) VALUES (?,?,?,?,?)")) {
                v.setString(1, BACKUP_SERVICE);
                v.setString(2, Instant.ofEpochSecond(verifiedTs + 4 * 3600).toString());
                v.setString(3, verifiedSnapshot);
                v.setString(4, "ok");
                v.setString(5, "pg_restore: 14 tables, 182 304 rows; SELECT count(*) FROM orders = 48 211");
                v.executeUpdate();
            }
        }
    }

    private static void seedNotifications(DataSource ds, long now) {
        NotifyState state = new NotifyState(ds);
        state.log(now - 3 * DAY + 2 * 3600 + 1900, "email", Message.OPEN, 1, true, null);
        state.log(now - 3 * DAY + 2 * 3600 + 6100, "email", Message.RESOLVED, 1, true, null);
    }
}
