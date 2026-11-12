package net.slavus.spaas.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

class SqliteTxTest {

    @TempDir
    Path tmp;

    private SQLiteDataSource ds(int busyMs) {
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.enforceForeignKeys(true);
        cfg.setBusyTimeout(busyMs);
        SQLiteDataSource ds = new SQLiteDataSource(cfg);
        ds.setUrl("jdbc:sqlite:" + tmp.resolve("t.db"));
        return ds;
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    @Test
    void failedCommitRollsBackAndReleasesLock() throws Exception {
        SQLiteDataSource ds = ds(0);
        try (Connection c = ds.getConnection()) {
            exec(c, "CREATE TABLE parent(id INTEGER PRIMARY KEY)");
            exec(c, "CREATE TABLE child(pid INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)");
            // odgođeni strani ključ: kršenje se otkriva tek pri COMMIT-u
            assertThrows(SQLException.class, () -> SqliteTx.immediate(c, tx -> {
                exec(tx, "INSERT INTO child(pid) VALUES (42)");
                return null;
            }));
            assertTrue(c.getAutoCommit());
            // spoj nema otvorenu transakciju: drugi spoj odmah dobiva bravu za pisanje (busy_timeout 0)
            try (Connection other = ds.getConnection()) {
                SqliteTx.immediate(other, tx -> {
                    exec(tx, "INSERT INTO parent(id) VALUES (1)");
                    return null;
                });
            }
            // isti spoj se može ponovno koristiti
            SqliteTx.immediate(c, tx -> {
                exec(tx, "INSERT INTO child(pid) VALUES (1)");
                return null;
            });
            try (Statement st = c.createStatement(); var rs = st.executeQuery("SELECT count(*) FROM child")) {
                rs.next();
                assertEquals(1, rs.getInt(1), "neuspjeli upis je poništen");
            }
        }
    }
}
