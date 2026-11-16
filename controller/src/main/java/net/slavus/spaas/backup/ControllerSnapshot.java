package net.slavus.spaas.backup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Privremena kopija stanja kontrolera za backup: SQLite online backup baze ({@value #DB}, u malim koracima s pauzama,
 * {@link #copyDatabase}; pisači čekaju najviše jedan korak, a ne cijelu kopiju) i kopija {@code keys/} ({@value #KEYS}, bez symlinkova) u privatnom direktoriju
 * {@code <state>/}{@value #PREFIX}{@code <nasumično>} (0700, datoteke 0600). {@link #close()} ga briše; ostatke
 * prekinutog izvođenja briše {@link #removeStale}.
 */
public final class ControllerSnapshot implements AutoCloseable {

    static final String PREFIX = "controller-backup.";
    static final String DB = "spaas.db";
    static final String KEYS = "keys";
    static final int PAGES_PER_STEP = 256;
    static final int PAUSE_MS = 5;
    /** Nakon toliko povrataka na početak (ili {@link #BUDGET}) ostatak kopije ide pod write lockom. */
    static final int MAX_RESTARTS = 3;
    static final java.time.Duration BUDGET = java.time.Duration.ofMinutes(2);
    /** Zauzeta baza (pisač drži lock): čekanje između pokušaja i broj pokušaja koraka (ukupno 10 s). */
    static final int BUSY_SLEEP_MS = 100;
    static final int BUSY_ATTEMPTS = 100;

    private static final Logger LOG = Logger.getLogger(ControllerSnapshot.class);

    private final Path dir;
    private boolean lockedCopy;

    private ControllerSnapshot(Path dir) {
        this.dir = dir;
    }

    public Path dir() {
        return dir;
    }

    /** Je li kopija baze dovršena pod write lockom (granica povrataka ili vremena, {@link #copyDatabase}). */
    public boolean lockedCopy() {
        return lockedCopy;
    }

    /**
     * @throws IllegalStateException kopija nije uspjela (direktorij je tada već obrisan)
     */
    public static ControllerSnapshot create(DataSource ds, Path stateDir, Path keysDir) {
        return create(ds, stateDir, keysDir, PAGES_PER_STEP, PAUSE_MS);
    }

    static ControllerSnapshot create(DataSource ds, Path stateDir, Path keysDir, int pagesPerStep, int pauseMs) {
        byte[] rnd = new byte[12];
        new SecureRandom().nextBytes(rnd);
        Path dir = stateDir.resolve(PREFIX + HexFormat.of().formatHex(rnd));
        try {
            Files.createDirectories(stateDir);
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
        } catch (IOException e) {
            throw new IllegalStateException("Privremeni direktorij backupa kontrolera nije stvoren: " + e.getMessage(),
                    e);
        }
        ControllerSnapshot snap = new ControllerSnapshot(dir);
        try {
            Path db = dir.resolve(DB);
            snap.lockedCopy = copyDatabase(ds, db, pagesPerStep, pauseMs, MAX_RESTARTS, BUDGET);
            Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rw-------"));
            Path keys = dir.resolve(KEYS);
            Files.createDirectory(keys, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            if (Files.isDirectory(keysDir)) {
                try (Stream<Path> s = Files.walk(keysDir)) {
                    for (Path p : s.toList()) {
                        if (p.equals(keysDir) || Files.isSymbolicLink(p)) {
                            continue;
                        }
                        Path t = keys.resolve(keysDir.relativize(p).toString());
                        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                            Files.createDirectories(t);
                            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx------"));
                        } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                            Files.copy(p, t, StandardCopyOption.COPY_ATTRIBUTES);
                            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rw-------"));
                        }
                    }
                }
            }
            return snap;
        } catch (IOException | SQLException | RuntimeException e) {
            snap.close();
            throw new IllegalStateException("Kopija stanja kontrolera nije uspjela: " + e.getMessage(), e);
        }
    }

    /**
     * SQLite online backup ({@code sqlite3_backup_step}) po {@code pagesPerStep} stranica: dijeljeni lock baze drži se
     * samo tijekom jednog koraka, a između koraka pauza od {@code pauseMs} ms pušta pisače (busy_timeout im ne
     * istječe). Kad drugi spoj upiše u bazu, SQLite kopiju počinje ispočetka, pa je rezultat uvijek konzistentna
     * snimka.
     *
     * <p>Granica: nakon {@code maxRestarts} povrataka na početak ili kad prođe {@code budget}, kopija se dovršava pod
     * write lockom ({@code BEGIN IMMEDIATE} na drugom spoju, bez pauza): pisači tada čekaju dok se ostatak ne kopira
     * (kratko, unutar busy_timeouta), a kopija sigurno završi. Nativna petlja sqlite-jdbc se iz povratnog
     * poziva ne može prekinuti, pa se ne prelazi na novi poziv s {@code nPage = -1}, nego se zaustave pisači; učinak je
     * isti (jedan neprekinuti ostatak kopije).
     *
     * @return true kad je kopija dovršena pod write lockom
     */
    static boolean copyDatabase(DataSource ds, Path dest, int pagesPerStep, int pauseMs, int maxRestarts,
            java.time.Duration budget) throws SQLException {
        long deadline = System.nanoTime() + budget.toNanos();
        Connection[] lock = new Connection[1];
        int[] prev = {Integer.MAX_VALUE};
        int[] restarts = {0};
        try (Connection c = ds.getConnection()) {
            org.sqlite.core.DB db = c.unwrap(org.sqlite.SQLiteConnection.class).getDatabase();
            int rc = db.backup("main", dest.toAbsolutePath().toString(), (remaining, total) -> {
                if (remaining > prev[0]) {
                    restarts[0]++;
                }
                prev[0] = remaining;
                if (remaining <= 0) {
                    return;
                }
                if (lock[0] == null && (restarts[0] >= maxRestarts || System.nanoTime() > deadline)) {
                    try {
                        Connection l = ds.getConnection();
                        try (java.sql.Statement st = l.createStatement()) {
                            st.execute("BEGIN IMMEDIATE");
                        }
                        lock[0] = l;
                        LOG.warnf("Kopija baze kontrolera se %d puta vratila na početak (stalna pisanja); ostatak se"
                                + " kopira pod write lockom", restarts[0]);
                    } catch (SQLException e) {
                        LOG.warnf("Write lock za kopiju baze nije dobiven: %s", e.getMessage());
                    }
                }
                if (lock[0] == null && pauseMs > 0) {
                    try {
                        Thread.sleep(pauseMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }, BUSY_SLEEP_MS, BUSY_ATTEMPTS, pagesPerStep);
            if (rc != org.sqlite.SQLiteErrorCode.SQLITE_OK.code) {
                throw new SQLException("SQLite backup baze nije uspio (kod " + rc + ")");
            }
            return lock[0] != null;
        } finally {
            if (lock[0] != null) {
                try (Connection l = lock[0]; java.sql.Statement st = l.createStatement()) {
                    st.execute("ROLLBACK");
                } catch (SQLException e) {
                    LOG.warnf("Otpuštanje write locka nakon kopije nije uspjelo: %s", e.getMessage());
                }
            }
        }
    }

    /** Briše ostatke prekinutih backupa ({@value #PREFIX}*) pod {@code stateDir}. */
    public static void removeStale(Path stateDir) {
        if (!Files.isDirectory(stateDir)) {
            return;
        }
        try (Stream<Path> s = Files.list(stateDir)) {
            s.filter(p -> p.getFileName().toString().startsWith(PREFIX) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .forEach(ControllerSnapshot::deleteTree);
        } catch (IOException e) {
            LOG.warnf("Pregled ostataka backupa kontrolera nije uspio: %s", e.getMessage());
        }
    }

    @Override
    public void close() {
        deleteTree(dir);
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            LOG.warnf("Privremena kopija backupa kontrolera nije obrisana: %s", root);
        }
    }
}
