package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.stream.Stream;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class ControllerSnapshotTest {

    @TempDir Path tmp;

    private Path state() throws Exception {
        return Files.createDirectories(tmp.resolve("state"));
    }

    private Path keys() throws Exception {
        Path keys = Files.createDirectories(tmp.resolve("keys"));
        Files.writeString(keys.resolve("age.key"), "AGE-SECRET-KEY-1TEST\n");
        Files.writeString(keys.resolve("id_ed25519"), "ssh-kljuc\n");
        Files.createDirectories(keys.resolve("retired"));
        Files.writeString(keys.resolve("retired/age.key.1"), "stari\n");
        Files.createSymbolicLink(keys.resolve("link"), Path.of("/etc/passwd"));
        return keys;
    }

    @Test
    void copiesConsistentDatabaseAndKeysIntoPrivateDirectory() throws Exception {
        Path state = state();
        SQLiteDataSource ds = TestDb.create(state.resolve("spaas.db"));
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO users(username, password_hash, created_at) VALUES ('ana', 'h1', 'x')");
        }
        Path dir;
        try (ControllerSnapshot snap = ControllerSnapshot.create(ds, state, keys())) {
            dir = snap.dir();
            assertTrue(dir.startsWith(state));
            assertTrue(dir.getFileName().toString().startsWith(ControllerSnapshot.PREFIX));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
            Path db = dir.resolve(ControllerSnapshot.DB);
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(db)));
            SQLiteDataSource copy = new SQLiteDataSource();
            copy.setUrl("jdbc:sqlite:" + db);
            try (Connection c = copy.getConnection(); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT username FROM users")) {
                assertTrue(rs.next());
                assertEquals("ana", rs.getString(1));
            }
            try (Connection c = copy.getConnection(); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
                assertTrue(rs.next());
                assertEquals("ok", rs.getString(1));
            }
            Path k = dir.resolve(ControllerSnapshot.KEYS);
            assertEquals("AGE-SECRET-KEY-1TEST\n", Files.readString(k.resolve("age.key"), StandardCharsets.UTF_8));
            assertEquals("stari\n", Files.readString(k.resolve("retired/age.key.1")));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(k.resolve("age.key"))));
            assertFalse(Files.exists(k.resolve("link"), java.nio.file.LinkOption.NOFOLLOW_LINKS), "symlink se ne kopira");
        }
        assertFalse(Files.exists(dir), "privremena kopija se briše");
    }

    /** Kopija ide u malim koracima (online backup API): pisanje drugog spoja tijekom kopije ne čeka kraj kopije. */
    @Test
    void writeDuringSnapshotIsNotBlocked() throws Exception {
        Path state = state();
        SQLiteDataSource ds = TestDb.create(state.resolve("spaas.db"));
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("CREATE TABLE ballast (b BLOB)");
            for (int i = 0; i < 4000; i++) {
                st.execute("INSERT INTO ballast VALUES (randomblob(4000))");
            }
            c.commit();
        }
        Path keys = keys();
        java.util.concurrent.atomic.AtomicReference<Throwable> failed = new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = Thread.ofVirtual().start(() -> {
            try (ControllerSnapshot snap = ControllerSnapshot.create(ds, state, keys, 16, 8)) {
                SQLiteDataSource copy = new SQLiteDataSource();
                copy.setUrl("jdbc:sqlite:" + snap.dir().resolve(ControllerSnapshot.DB));
                try (Connection c = copy.getConnection(); Statement st = c.createStatement();
                        ResultSet rs = st.executeQuery("SELECT count(*) FROM users WHERE username = 'za-vrijeme'")) {
                    rs.next();
                    assertEquals(1, rs.getInt(1), "kopija je konzistentna i uključuje upis");
                }
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        Thread.sleep(300);
        SQLiteDataSource writer = new SQLiteDataSource();
        writer.setUrl("jdbc:sqlite:" + state.resolve("spaas.db"));
        writer.setBusyTimeout(1000);
        long start = System.nanoTime();
        try (Connection c = writer.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO users(username, password_hash, created_at) VALUES ('za-vrijeme', 'h', 'x')");
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(t.isAlive(), "kopija još traje dok pisanje uspije");
        assertTrue(ms < 1000, "pisanje je čekalo " + ms + " ms");
        t.join(60_000);
        assertNull(failed.get(), String.valueOf(failed.get()));
    }

    /**
     * Pisač koji commita stalno bi koračnu kopiju vraćao na početak zauvijek: nakon {@code maxRestarts} povrataka
     * kopija završi pod kratkim write lockom (pisači kratko čekaju), konzistentno i unutar budžeta.
     */
    @Test
    void continuousWriterCannotStarveTheCopy() throws Exception {
        Path state = state();
        SQLiteDataSource ds = TestDb.create(state.resolve("spaas.db"));
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("CREATE TABLE ballast (b BLOB)");
            st.execute("CREATE TABLE ticks (n INTEGER)");
            for (int i = 0; i < 4000; i++) {
                st.execute("INSERT INTO ballast VALUES (randomblob(4000))");
            }
            c.commit();
        }
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Throwable> writerFailed = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger written = new java.util.concurrent.atomic.AtomicInteger();
        SQLiteDataSource writer = new SQLiteDataSource();
        writer.setUrl("jdbc:sqlite:" + state.resolve("spaas.db"));
        writer.setBusyTimeout(10_000);
        Thread w = Thread.ofPlatform().start(() -> {
            try (Connection c = writer.getConnection(); Statement st = c.createStatement()) {
                while (!stop.get()) {
                    st.execute("INSERT INTO ticks VALUES (" + written.incrementAndGet() + ")");
                    Thread.sleep(5);
                }
            } catch (Throwable e) {
                writerFailed.set(e);
            }
        });
        Thread.sleep(100);
        long start = System.nanoTime();
        boolean locked;
        Path copy = state.resolve("kopija.db");
        try {
            locked = ControllerSnapshot.copyDatabase(ds, copy, 16, 8, 3, java.time.Duration.ofSeconds(30));
        } finally {
            stop.set(true);
            w.join(20_000);
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(locked, "kopija je završila pod write lockom");
        assertTrue(ms < 20_000, "kopija je trajala " + ms + " ms");
        assertNull(writerFailed.get(), String.valueOf(writerFailed.get()));
        SQLiteDataSource c2 = new SQLiteDataSource();
        c2.setUrl("jdbc:sqlite:" + copy);
        try (Connection c = c2.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
                rs.next();
                assertEquals("ok", rs.getString(1));
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*), coalesce(max(n), 0) FROM ticks")) {
                rs.next();
                assertEquals(rs.getInt(2), rs.getInt(1), "snimka bez rupa u redoslijedu upisa");
                assertTrue(rs.getInt(1) > 0);
            }
        }
    }

    @Test
    void removesLeftoversOfInterruptedRuns() throws Exception {
        Path state = state();
        Path old = Files.createDirectories(state.resolve(ControllerSnapshot.PREFIX + "abc/keys"));
        Files.writeString(old.resolve("age.key"), "x");
        Path other = Files.createDirectories(state.resolve("repo"));
        ControllerSnapshot.removeStale(state);
        try (Stream<Path> s = Files.list(state)) {
            assertEquals(java.util.List.of(other), s.toList());
        }
    }
}
