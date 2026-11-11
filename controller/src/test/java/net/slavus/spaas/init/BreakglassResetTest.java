package net.slavus.spaas.init;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.auth.PasswordHasher;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BreakglassResetTest {

    @TempDir
    Path tmp;

    private static String one(DataSource ds, String sql) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void exec(DataSource ds, String sql) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.executeUpdate();
        }
    }

    @Test
    void breakglassResetCli() throws Exception {
        Path state = tmp.resolve("state");
        Path keys = tmp.resolve("keys");
        Files.createDirectories(state);
        Files.createDirectories(keys);
        DataSource ds = TestDb.create(state.resolve("spaas.db"));
        exec(ds, "INSERT INTO users(username, password_hash, created_at, totp_secret, totp_enabled, totp_last_step)"
                + " VALUES ('breakglass', '" + PasswordHasher.hash("stara-lozinka-12".toCharArray())
                + "', '2026-01-01T00:00:00Z', x'0102', 1, 7)");
        exec(ds, "INSERT INTO sessions(token, username, expires_at, created_at, last_seen, source)"
                + " VALUES ('t1', 'breakglass', '2999-01-01T00:00:00Z', '2026-01-01T00:00:00Z',"
                + " '2026-01-01T00:00:00Z', 'local')");
        exec(ds, "INSERT INTO sessions(token, username, expires_at, created_at, last_seen, source)"
                + " VALUES ('t2', 'ana', '2999-01-01T00:00:00Z', '2026-01-01T00:00:00Z',"
                + " '2026-01-01T00:00:00Z', 'local')");
        Files.writeString(keys.resolve("breakglass-initial.txt"), "stara\n");

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int code = InitCommand.breakglassReset(state, keys, new PrintStream(buf, true, StandardCharsets.UTF_8));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, out);

        Matcher m = Pattern.compile("Nova lozinka računa breakglass: (\\S+)").matcher(out);
        assertTrue(m.find(), out);
        String password = m.group(1);
        assertEquals(24, password.length());
        assertTrue(PasswordHasher.verify(password.toCharArray(),
                one(ds, "SELECT password_hash FROM users WHERE username = 'breakglass'")));
        assertEquals("0", one(ds, "SELECT totp_enabled FROM users WHERE username = 'breakglass'"));
        assertEquals(null, one(ds, "SELECT totp_secret FROM users WHERE username = 'breakglass'"));
        assertEquals("0", one(ds, "SELECT count(*) FROM sessions WHERE username = 'breakglass'"));
        assertEquals("1", one(ds, "SELECT count(*) FROM sessions WHERE username = 'ana'"));
        assertEquals("breakglass resetiran", one(ds, "SELECT action FROM audit ORDER BY id DESC LIMIT 1"));
        assertFalse(Files.exists(keys.resolve("breakglass-initial.txt")));
        // lozinka se ne zapisuje nigdje osim na stdout
        assertFalse(one(ds, "SELECT coalesce(group_concat(coalesce(detail, '') || object), '') FROM audit")
                .contains(password));
    }

    @Test
    void createsBreakglassWhenMissing() throws Exception {
        Path state = tmp.resolve("state");
        Files.createDirectories(state);
        DataSource ds = TestDb.create(state.resolve("spaas.db"));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertEquals(0, InitCommand.breakglassReset(state, tmp.resolve("keys"),
                new PrintStream(buf, true, StandardCharsets.UTF_8)));
        assertEquals("1", one(ds, "SELECT count(*) FROM users WHERE username = 'breakglass'"));
    }

    @Test
    void missingDatabaseFails() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertEquals(1, InitCommand.breakglassReset(tmp.resolve("nema"), tmp.resolve("keys"),
                new PrintStream(buf, true, StandardCharsets.UTF_8)));
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("ne postoji"));
        assertFalse(Files.exists(tmp.resolve("nema").resolve("spaas.db")));
    }
}
