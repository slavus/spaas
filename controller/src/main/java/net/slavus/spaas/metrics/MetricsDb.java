package net.slavus.spaas.metrics;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

/**
 * Baza metrika {@code metrics.db}: imenovani datasource {@code metricsdb} s vlastitim Flyway migracijama
 * ({@code db/metrics}). Odvojena je od {@code spaas.db}, pa česti upisi metrika ne drže zaključanu glavnu bazu (audit,
 * sesije), a datoteka se može obrisati bez gubitka stanja. Spoj otvara WAL i predmemoriju od 8 MB (izvan heapa); u
 * aplikaciji to rade svojstva {@code quarkus.datasource.metricsdb.jdbc.additional-jdbc-properties.*}, a {@link #file}
 * isto postavlja za testove i alate bez Quarkusa.
 */
@ApplicationScoped
public class MetricsDb {

    /** {@code cache_size} u KiB (negativno): 8 MB. */
    public static final int CACHE_KIB = -8000;
    public static final int BUSY_TIMEOUT_MS = 10_000;
    /** WAL se nakon checkpointa skraćuje na najviše 16 MB. */
    public static final long JOURNAL_SIZE_LIMIT = 16L * 1024 * 1024;

    private final javax.sql.DataSource ds;

    @Inject
    public MetricsDb(@DataSource("metricsdb") AgroalDataSource ds) {
        this.ds = ds;
    }

    public MetricsDb(javax.sql.DataSource ds) {
        this.ds = ds;
    }

    public Connection connection() throws SQLException {
        return ds.getConnection();
    }

    /**
     * Prije pokretanja (Flyway): baza metrika koja se ne može otvoriti ili čije zaglavlje i shema nisu ispravni
     * ({@code PRAGMA quick_check}) premješta se u {@code <ime>.pokvarena-<epoch>} (s {@code -wal} i {@code -shm}), pa
     * se stvara nova prazna. Gubi se samo povijest metrika; kontroler se uvijek pokreće. Nepostojeća datoteka se ne
     * dira.
     *
     * @return nova putanja premještene datoteke ili null
     */
    public static Path quarantineIfCorrupt(Path file) {
        if (!java.nio.file.Files.isRegularFile(file)) return null;
        String problem = null;
        try (Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
                java.sql.Statement st = c.createStatement();
                java.sql.ResultSet rs = st.executeQuery("PRAGMA quick_check(1)")) {
            String r = rs.next() ? rs.getString(1) : null;
            if (!"ok".equalsIgnoreCase(r)) problem = r;
        } catch (SQLException | RuntimeException e) {
            problem = e.getMessage();
        }
        if (problem == null) return null;
        Path moved = file.resolveSibling(file.getFileName() + ".pokvarena-" + System.currentTimeMillis() / 1000);
        try {
            java.nio.file.Files.move(file, moved);
            for (String suffix : java.util.List.of("-wal", "-shm")) {
                Path side = file.resolveSibling(file.getFileName() + suffix);
                if (java.nio.file.Files.exists(side)) {
                    java.nio.file.Files.move(side, moved.resolveSibling(moved.getFileName() + suffix));
                }
            }
        } catch (java.io.IOException e) {
            org.jboss.logging.Logger.getLogger(MetricsDb.class).errorf(
                    "Baza metrika %s nije ispravna (%s) i ne može se premjestiti: %s", file, problem, e.getMessage());
            return null;
        }
        org.jboss.logging.Logger.getLogger(MetricsDb.class).errorf(
                "Baza metrika %s nije ispravna (%s): premještena u %s, stvara se nova (povijest metrika je izgubljena)",
                file, problem, moved);
        return moved;
    }

    /** Datoteka baze s istim postavkama spoja kao u aplikaciji (bez migracija). */
    public static SQLiteDataSource file(Path file) {
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.setJournalMode(SQLiteConfig.JournalMode.WAL);
        cfg.setCacheSize(CACHE_KIB);
        cfg.setBusyTimeout(BUSY_TIMEOUT_MS);
        cfg.setPragma(SQLiteConfig.Pragma.JOURNAL_SIZE_LIMIT, String.valueOf(JOURNAL_SIZE_LIMIT));
        SQLiteDataSource ds = new SQLiteDataSource(cfg);
        ds.setUrl("jdbc:sqlite:" + file);
        return ds;
    }
}
