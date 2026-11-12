package net.slavus.spaas.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Transakcija {@code BEGIN IMMEDIATE} za čitanje-pa-upis u SQLiteu: brava za pisanje uzima se na početku i čeka se do
 * {@code busy_timeout} spoja (application.properties). Odgođena transakcija ({@code BEGIN}) bi pri prvom upisu, dok
 * drugi spoj piše, odmah dobila {@code SQLITE_BUSY} (nadogradnja brave se ne čeka).
 */
public final class SqliteTx {

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private SqliteTx() {}

    /** Spoj mora biti u autocommit načinu; poslije je opet u njemu. */
    public static <T> T immediate(Connection c, Work<T> work) throws SQLException {
        if (!c.getAutoCommit()) {
            throw new IllegalStateException("SqliteTx.immediate traži spoj u autocommit načinu");
        }
        exec(c, "BEGIN IMMEDIATE");
        try {
            T result = work.run(c);
            exec(c, "COMMIT");
            return result;
        } catch (Throwable e) {
            // i neuspjeli COMMIT: spoj se nikad ne vraća u pool s otvorenim BEGIN IMMEDIATE
            try {
                exec(c, "ROLLBACK");
            } catch (Throwable r) {
                e.addSuppressed(r);
            }
            throw e;
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
