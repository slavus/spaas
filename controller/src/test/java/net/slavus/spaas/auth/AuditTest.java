package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.OptionalLong;
import javax.sql.DataSource;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditTest {

    @TempDir
    Path tmp;

    DataSource ds;
    Audit audit;

    @BeforeEach
    void setUp() {
        ds = TestDb.create(tmp.resolve("audit.db"));
        audit = TestAudit.of(ds);
    }

    private void sql(String statement) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(statement)) {
            ps.executeUpdate();
        }
    }

    private String one(String query) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(query);
                var rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    void recordWaitsWhileAnotherConnectionWrites() throws Exception {
        audit.record("ana", "prijava", null);
        // drugi spoj drži upis (npr. posao ključeva korisnika): BEGIN IMMEDIATE audita čeka bravu (busy_timeout), bez petlje ponavljanja
        try (Connection writer = ds.getConnection()) {
            writer.setAutoCommit(false);
            try (PreparedStatement ps = writer.prepareStatement("INSERT INTO user_key_state(username, fingerprint,"
                    + " deployed_at) VALUES ('x', 'SHA256:x', 'now')")) {
                ps.executeUpdate();
            }
            Thread t = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(300);
                    writer.commit();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            audit.record("ben", "prijava", null);
            t.join();
        }
        assertEquals("2", one("SELECT count(*) FROM audit"));
        assertTrue(audit.verifyChain().isEmpty());
    }

    @Test
    void updateAndDeleteRejected() throws SQLException {
        audit.record("ana", "prijava", null);
        var up = assertThrows(SQLException.class, () -> sql("UPDATE audit SET object = 'x'"));
        assertTrue(up.getMessage().contains("samo za dodavanje"), up.getMessage());
        var hashUp = assertThrows(SQLException.class, () -> sql("UPDATE audit SET hash = 'x'"));
        assertTrue(hashUp.getMessage().contains("samo za dodavanje"), hashUp.getMessage());
        var del = assertThrows(SQLException.class, () -> sql("DELETE FROM audit"));
        assertTrue(del.getMessage().contains("samo za dodavanje"), del.getMessage());
        assertEquals("1", one("SELECT count(*) FROM audit"));
    }

    @Test
    void chainDetectsTamper() throws SQLException {
        audit.record("ana", "prijava", null);
        audit.record("ana", "restart", "outline", "kontejner app", "10.0.0.1");
        audit.record("ivo", "odjava", null);
        assertEquals(OptionalLong.empty(), audit.verifyChain());
        long middle = Long.parseLong(one("SELECT id FROM audit WHERE action = 'restart'"));

        sql("DROP TRIGGER audit_no_update");
        sql("UPDATE audit SET object = 'gitea' WHERE id = " + middle);
        // inkrementalna provjera kreće od zadnjeg provjerenog reda (netaknut); cijela otkriva izmjenu
        assertEquals(OptionalLong.empty(), audit.verifyChain());
        assertEquals(OptionalLong.of(middle), audit.verifyChainFull());
    }

    @Test
    void incrementalVerifyRestartsWhenLastVerifiedRowChanges() throws SQLException {
        audit.record("ana", "a", null);
        audit.record("ana", "b", null);
        assertEquals(OptionalLong.empty(), audit.verifyChain());
        long last = Long.parseLong(one("SELECT max(id) FROM audit"));
        audit.record("ana", "c", null);
        assertEquals(OptionalLong.empty(), audit.verifyChain());

        sql("DROP TRIGGER audit_no_update");
        sql("UPDATE audit SET hash = 'x' WHERE id = " + (last + 1));
        assertEquals(OptionalLong.of(last + 1), audit.verifyChain());
        Audit.Anchor a = audit.anchor();
        assertEquals(last + 1, a.lastId());
        assertEquals(3, a.rows());
    }

    @Test
    void insertCannotReuseOrPrecedeIds() throws SQLException {
        audit.record("ana", "a", null);
        audit.record("ana", "b", null);
        long first = Long.parseLong(one("SELECT min(id) FROM audit"));
        // INSERT OR REPLACE bi inače obrisao red mimo okidača za DELETE
        var replace = assertThrows(SQLException.class, () -> sql("INSERT OR REPLACE INTO audit(id, ts, username,"
                + " action) VALUES (" + first + ", 'x', 'mallory', 'lažno')"));
        assertTrue(replace.getMessage().contains("samo za dodavanje"), replace.getMessage());
        assertThrows(SQLException.class, () -> sql("INSERT INTO audit(id, ts, username, action) VALUES (-5, 'x',"
                + " 'mallory', 'lažno')"));
        assertEquals("2", one("SELECT count(*) FROM audit"));
        assertEquals("a", one("SELECT action FROM audit WHERE id = " + first));
        // obično dodavanje i dalje radi
        audit.record("ana", "c", null);
        assertEquals(OptionalLong.empty(), audit.verifyChainFull());
    }

    @Test
    void longActionTruncated() throws SQLException {
        audit.record("ana", "posao pokrenut: " + "x".repeat(500), null);
        assertEquals("64", one("SELECT length(action) FROM audit"));
    }

    @Test
    void deletedRowBreaksChainAtNext() throws SQLException {
        audit.record("ana", "a", null);
        audit.record("ana", "b", null);
        audit.record("ana", "c", null);
        long last = Long.parseLong(one("SELECT max(id) FROM audit"));
        sql("DROP TRIGGER audit_no_delete");
        sql("DELETE FROM audit WHERE action = 'b'");
        assertEquals(OptionalLong.of(last), audit.verifyChain());
    }

    @Test
    void longUsernameTruncated() throws SQLException {
        audit.record("a".repeat(5000), "prijava odbijena", "o".repeat(5000), "d".repeat(5000), "1".repeat(500));
        assertEquals("64", one("SELECT length(username) FROM audit"));
        assertEquals("512", one("SELECT length(object) FROM audit"));
        assertEquals("512", one("SELECT length(detail) FROM audit"));
        assertEquals("64", one("SELECT length(ip) FROM audit"));
        assertEquals(OptionalLong.empty(), audit.verifyChain());
    }

    @Test
    void nullUserIsSystem() throws SQLException {
        audit.record(null, "sinkronizacija", null);
        assertEquals("sustav", one("SELECT username FROM audit"));
        assertEquals("sustav", audit.query(null, null, null, null, 10).entries().get(0).username());
    }

    @Test
    void queryFiltersAndPages() {
        audit.record("ana", "prijava", null, null, "10.0.0.5");
        audit.record("ivo", "prijava", null);
        audit.record("ana", "restart", "outline", "kontejner app", null);
        audit.record("ana", "prikazao tajne", "n8n/.env", "ključ DB_100%_PASS", null);

        List<AuditEntry> ana = audit.query("ana", null, null, null, 50).entries();
        assertEquals(List.of("prikazao tajne", "restart", "prijava"), ana.stream().map(AuditEntry::action).toList());
        assertEquals("10.0.0.5", ana.get(2).ip());
        assertEquals(2, audit.query(null, "prijava", null, null, 50).entries().size());
        assertEquals(List.of("restart"),
                audit.query(null, null, "OUTLINE", null, 50).entries().stream().map(AuditEntry::action).toList());
        assertEquals(1, audit.query(null, null, "100%_", null, 50).entries().size());
        assertEquals(0, audit.query(null, null, "100%x", null, 50).entries().size());

        Audit.Page<AuditEntry> first = audit.query(null, null, null, null, 2);
        assertEquals(2, first.entries().size());
        assertNotNull(first.next());
        Audit.Page<AuditEntry> second = audit.query(null, null, null, first.next(), 2);
        assertEquals(List.of("prijava", "prijava"), second.entries().stream().map(AuditEntry::action).toList());
        assertNull(second.next());
        assertTrue(first.entries().get(1).id() > second.entries().get(0).id());

        for (int i = 0; i < 230; i++) {
            audit.record("bot", "proba", "o" + i);
        }
        Audit.Page<AuditEntry> big = audit.query(null, null, null, null, 1000);
        assertEquals(200, big.entries().size());
        assertNotNull(big.next());
        assertEquals(List.of("prijava", "prikazao tajne", "proba", "restart"), audit.actions());
    }

    @Test
    void existingRowsBackfilled() throws SQLException {
        sql("INSERT INTO audit(ts, username, action, object) VALUES ('2026-11-01T10:00:00Z', 'admin', 'prijava', null)");
        sql("INSERT INTO audit(ts, username, action, object) VALUES ('2026-11-01T10:05:00Z', 'admin', 'restart', 'x')");
        assertFalse(audit.verifyChain().isEmpty(), "stari redovi bez lanca");
        audit.backfillChain();
        assertEquals("0", one("SELECT count(*) FROM audit WHERE hash IS NULL"));
        assertEquals(OptionalLong.empty(), audit.verifyChain());
        audit.backfillChain();
        audit.record("ana", "prijava", null);
        assertEquals(OptionalLong.empty(), audit.verifyChain());

        // red bez lanca umetnut nakon ulančanih se ne „ozakonjuje“ ponovnim pokretanjem
        sql("INSERT INTO audit(ts, username, action, object) VALUES ('2026-11-02T10:00:00Z', 'x', 'umetnut', null)");
        long forged = Long.parseLong(one("SELECT max(id) FROM audit"));
        audit.backfillChain();
        assertEquals(OptionalLong.of(forged), audit.verifyChain());
    }

    @Test
    void applicationWaitsForLockInsteadOfFailing() throws Exception {
        java.util.Properties p = new java.util.Properties();
        try (var in = Audit.class.getResourceAsStream("/application.properties")) {
            p.load(in);
        }
        assertEquals("10000", p.getProperty("quarkus.datasource.jdbc.additional-jdbc-properties.busy_timeout"));
    }
}
