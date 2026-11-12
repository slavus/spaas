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
 * Baza metrika {@code metrics.db}: imenovani datasource {@code metrics} s vlastitim Flyway migracijama
 * ({@code db/metrics}). Odvojena je od {@code spaas.db}, pa česti upisi metrika ne drže zaključanu glavnu bazu (audit,
 * sesije), a datoteka se može obrisati bez gubitka stanja. Spoj otvara WAL i predmemoriju od 8 MB (izvan heapa); u
 * aplikaciji to rade svojstva {@code quarkus.datasource.metrics.jdbc.additional-jdbc-properties.*}, a {@link #file}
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
    public MetricsDb(@DataSource("metrics") AgroalDataSource ds) {
        this.ds = ds;
    }

    public MetricsDb(javax.sql.DataSource ds) {
        this.ds = ds;
    }

    public Connection connection() throws SQLException {
        return ds.getConnection();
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
