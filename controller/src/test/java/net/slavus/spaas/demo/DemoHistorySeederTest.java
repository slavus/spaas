package net.slavus.spaas.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import javax.sql.DataSource;
import net.slavus.spaas.metrics.MetricsDb;
import net.slavus.spaas.testsupport.TestDb;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Povijest demo klastera Northwind (samo testni/dev kod): 30 dana metrika u razmacima pravog kolektora, 30 dnevnih
 * backupa, obavijesti; deterministično za isti seed; nikad u stanje koje nije demo klaster.
 */
class DemoHistorySeederTest {

    /** 2026-11-14T10:00:00Z */
    static final long NOW = 1_794_650_400L;
    static final long DAY = 86_400;

    @TempDir Path tmp;

    /** Stanje kontrolera kao nakon prvog pokretanja: obje baze sa shemom, radna kopija repoa s cluster.yml. */
    private Path state(String name, String baseDomain) throws Exception {
        Path s = tmp.resolve(name);
        Files.createDirectories(s.resolve("repo"));
        Files.writeString(s.resolve("repo/cluster.yml"), "name: northwind\nbaseDomain: " + baseDomain + "\n");
        TestDb.create(s.resolve("spaas.db"));
        Flyway.configure().dataSource(MetricsDb.file(s.resolve("metrics.db"))).locations("classpath:db/metrics")
                .load().migrate();
        return s;
    }

    private static DataSource plain(Path file) {
        org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + file);
        return ds;
    }

    private static List<Long> longs(DataSource ds, String sql, Object... args) throws Exception {
        List<Long> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getLong(1));
            }
        }
        return out;
    }

    @Test
    void seeds30DaysPerSeries() throws Exception {
        Path s = state("a", "northwind.example");
        DemoHistorySeeder.seed(s, s.resolve("backups"), NOW, 42);
        DataSource m = MetricsDb.file(s.resolve("metrics.db"));

        List<String> keys = new ArrayList<>(DemoHistorySeeder.NODES);
        DemoHistorySeeder.CONTAINERS.forEach(c -> keys.add(c.key()));
        keys.addAll(DemoHistorySeeder.HOSTS);
        for (String key : keys) {
            List<Long> sid = longs(m, "SELECT id FROM series WHERE key = ?", key);
            assertEquals(1, sid.size(), "serija " + key);
            String kind = DemoHistorySeeder.NODES.contains(key) ? "node" : key.contains("/") ? "ctr" : "host";
            List<Long> fiveMin = longs(m, "SELECT ts FROM " + kind + "_5m WHERE sid = ? ORDER BY ts", sid.get(0));
            List<Long> raw = longs(m, "SELECT ts FROM " + kind + "_raw WHERE sid = ? ORDER BY ts", sid.get(0));
            // petominutni retci od prije 30 dana (prvi odsječak), bez rupa, kao nakon rollupa pravog kolektora
            assertTrue(fiveMin.get(0) <= NOW - 30 * DAY + 300, key + ": prvi 5m " + fiveMin.get(0));
            boolean stopped = DemoHistorySeeder.stoppedSeries(key);
            for (int i = 1; i < fiveMin.size(); i++) {
                assertEquals(300, fiveMin.get(i) - fiveMin.get(i - 1), key + " 5m rupa na " + fiveMin.get(i));
            }
            if (stopped) continue;
            // sirovi retci na 15 s za zadnja 24 h (stariji su sažeti i obrisani)
            assertTrue(raw.get(0) >= NOW - DAY - 300, key + ": sirovi stariji od 24 h");
            assertTrue(raw.get(0) <= NOW - DAY + 300, key + ": sirovi ne pokrivaju 24 h");
            assertTrue(raw.get(raw.size() - 1) > NOW - 60, key + ": nema svježih točaka");
            for (int i = 1; i < raw.size(); i++) {
                assertEquals(15, raw.get(i) - raw.get(i - 1), key + " raw rupa na " + raw.get(i));
            }
        }

        DataSource db = plain(s.resolve("spaas.db"));
        assertEquals(List.of(30L), longs(db, "SELECT count(*) FROM backup_snapshot WHERE service = ?",
                DemoHistorySeeder.BACKUP_SERVICE));
        assertEquals(List.of(1L), longs(db, "SELECT count(*) FROM backup_snapshot WHERE status = 'failed'"));
        assertEquals(List.of(1L), longs(db, "SELECT count(*) FROM backup_snapshot WHERE verified = 1"));
        assertEquals(List.of(2L), longs(db, "SELECT count(*) FROM notify_log"));
        // uspješne snimke imaju manifest za node (sinkronizacija stanja backupa ih čita s noda)
        try (Stream<Path> w = Files.list(s.resolve("backups").resolve(DemoHistorySeeder.BACKUP_SERVICE))) {
            assertEquals(29, w.filter(p -> Files.isRegularFile(p.resolve("manifest.json"))).count());
        }
        assertTrue(Files.isRegularFile(s.resolve("backups").resolve(DemoHistorySeeder.BACKUP_SERVICE)
                .resolve("last.json")));
    }

    @Test
    void deterministicWithSeed() throws Exception {
        Path a = state("a", "northwind.example");
        Path b = state("b", "northwind.example");
        Path c = state("c", "northwind.example");
        DemoHistorySeeder.seed(a, a.resolve("backups"), NOW, 7);
        DemoHistorySeeder.seed(b, b.resolve("backups"), NOW, 7);
        DemoHistorySeeder.seed(c, c.resolve("backups"), NOW, 8);
        assertEquals(digest(a), digest(b));
        assertNotEquals(digest(a), digest(c));
    }

    @Test
    void refusesNonDemoState() throws Exception {
        Path real = state("real", "acme.com");
        assertThrows(IllegalStateException.class,
                () -> DemoHistorySeeder.seed(real, real.resolve("backups"), NOW, 1));
        DataSource m = MetricsDb.file(real.resolve("metrics.db"));
        assertEquals(List.of(0L), longs(m, "SELECT count(*) FROM series"));
        assertEquals(List.of(0L), longs(m, "SELECT count(*) FROM node_5m"));
        DataSource db = plain(real.resolve("spaas.db"));
        assertEquals(List.of(0L), longs(db, "SELECT count(*) FROM notify_log"));
        assertEquals(List.of(0L), longs(db, "SELECT count(*) FROM backup_snapshot"));
        assertFalse(Files.exists(real.resolve("backups")), "datoteke backupa za stanje koje nije demo");

        // bez radne kopije repoa (nepoznato stanje) također ne
        Path empty = tmp.resolve("empty");
        Files.createDirectories(empty);
        assertThrows(IllegalStateException.class,
                () -> DemoHistorySeeder.seed(empty, empty.resolve("backups"), NOW, 1));
        assertFalse(Files.exists(empty.resolve("metrics.db")));
    }

    /** Jedan demo korisnik ima uključen TOTP (zaslon korisnika pokazuje MFA); tajna je zapečaćena ključem kontrolera. */
    @Test
    void enablesTotpForOneDemoUser() throws Exception {
        Path s = state("t", "northwind.example");
        net.slavus.spaas.auth.UserStore users = new net.slavus.spaas.auth.UserStore(plain(s.resolve("spaas.db")));
        users.create("ana", "Ana Kovač", "lozinka-12345".toCharArray());
        users.create("marko", "Marko Horvat", "lozinka-12345".toCharArray());
        Path keys = tmp.resolve("keys");

        DemoHistorySeeder.enableTotp(s, keys, DemoHistorySeeder.TOTP_USER);

        assertEquals("ana", DemoHistorySeeder.TOTP_USER);
        assertTrue(users.find("ana").orElseThrow().totpEnabled());
        assertFalse(users.find("marko").orElseThrow().totpEnabled());
        assertTrue(Files.isRegularFile(keys.resolve("totp.key")));
        // ponovno pokretanje ne mijenja već upisan TOTP
        byte[] sealed = users.find("ana").orElseThrow().totpSecret();
        DemoHistorySeeder.enableTotp(s, keys, "ana");
        assertTrue(java.util.Arrays.equals(sealed, users.find("ana").orElseThrow().totpSecret()));

        Path real = state("real-t", "acme.com");
        assertThrows(IllegalStateException.class, () -> DemoHistorySeeder.enableTotp(real, keys, "ana"));
    }

    /** Sažetak svih upisanih podataka (metrike, retci backupa i obavijesti, datoteke backupa). */
    private static String digest(Path s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        DataSource m = MetricsDb.file(s.resolve("metrics.db"));
        for (String t : List.of("series", "node_raw", "node_5m", "ctr_raw", "ctr_5m", "host_raw", "host_5m", "du")) {
            dump(m, "SELECT * FROM " + t + " ORDER BY 1, 2", md);
        }
        DataSource db = plain(s.resolve("spaas.db"));
        for (String t : List.of("backup_snapshot", "backup_verify", "notify_log", "registry_tags")) {
            dump(db, "SELECT * FROM " + t + " ORDER BY 1, 2", md);
        }
        try (Stream<Path> w = Files.walk(s.resolve("backups"))) {
            for (Path p : w.filter(Files::isRegularFile).sorted().toList()) {
                md.update(s.relativize(p).toString().getBytes(StandardCharsets.UTF_8));
                md.update(Files.readAllBytes(p));
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static void dump(DataSource ds, String sql, MessageDigest md) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            ResultSetMetaData meta = rs.getMetaData();
            while (rs.next()) {
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    md.update(String.valueOf(rs.getObject(i)).getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                }
            }
        }
    }
}
