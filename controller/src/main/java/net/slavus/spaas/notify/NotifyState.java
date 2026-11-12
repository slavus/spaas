package net.slavus.spaas.notify;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import net.slavus.spaas.change.Attention;

/**
 * Stanje obavijesti u glavnoj bazi ({@code V32__notify.sql}):
 * <ul>
 *   <li>{@code notify_state}: po ključu stavke pažnje kad je prvi put viđena, kad je zadnji put poslana i od kad je
 *       nema (deduplikacija, podsjetnik, riješeno; preživi restart kontrolera);</li>
 *   <li>{@code notify_log}: zapis slanja (najviše {@value #MAX_LOG} redaka); {@code error} je samo klasa greške i
 *       status, nikad URL, tijelo odgovora ni tajna.</li>
 * </ul>
 * Kanali koji nakon ponavljanja i dalje ne rade su u heapu: iz njih nastaje pažnja klastera {@code notify-failed}.
 */
@ApplicationScoped
public class NotifyState {

    static final int MAX_LOG = 1000;
    public static final int LOG_PAGE = 100;
    /** Oznaka da je prvo stanje (zbirna poruka pri uključivanju) već obrađeno; nije stavka pažnje. */
    static final String SNAPSHOT_MARKER = "#snapshot";
    public static final String FAILED_KIND = "notify-failed";

    /** Red {@code notify_state}; vremena su epoch sekunde. */
    public record Row(String key, String kind, String subject, String severity, String message, long firstSeen,
            Long lastSent, Long resolvedAt) {}

    /** Red {@code notify_log} za API. */
    public record LogRow(long id, long ts, String channel, String event, int items, boolean ok, String error) {}

    private final DataSource ds;
    private final Map<String, String> failed = new ConcurrentHashMap<>();

    @Inject
    public NotifyState(DataSource ds) {
        this.ds = ds;
    }

    /** Svi redovi stanja (uz oznaku prvog stanja), po ključu. */
    public Map<String, Row> rows() {
        Map<String, Row> out = new LinkedHashMap<>();
        query("SELECT key, kind, subject, severity, message, first_seen, last_sent, resolved_at FROM notify_state"
                + " ORDER BY key", ps -> {}, rs -> out.put(rs.getString(1), new Row(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6), longOrNull(rs, 7),
                        longOrNull(rs, 8))));
        return out;
    }

    public void upsert(Row r) {
        update("INSERT INTO notify_state(key, kind, subject, severity, message, first_seen, last_sent, resolved_at)"
                + " VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(key) DO UPDATE SET kind = excluded.kind,"
                + " subject = excluded.subject, severity = excluded.severity, message = excluded.message,"
                + " first_seen = excluded.first_seen, last_sent = excluded.last_sent,"
                + " resolved_at = excluded.resolved_at", ps -> {
                    ps.setString(1, r.key());
                    ps.setString(2, r.kind());
                    ps.setString(3, r.subject());
                    ps.setString(4, r.severity());
                    ps.setString(5, r.message());
                    ps.setLong(6, r.firstSeen());
                    setLong(ps, 7, r.lastSent());
                    setLong(ps, 8, r.resolvedAt());
                });
    }

    public void delete(String key) {
        update("DELETE FROM notify_state WHERE key = ?", ps -> ps.setString(1, key));
    }

    /** Briše cijelo stanje (nijedan kanal nije postavljen): sljedeće uključivanje šalje zbirnu poruku stanja. */
    public void clear() {
        update("DELETE FROM notify_state", ps -> {});
        failed.clear();
    }

    /** Oznaka prvog stanja (zbirna poruka pri uključivanju je obrađena). */
    void markSnapshot(long ts) {
        upsert(new Row(SNAPSHOT_MARKER, null, null, null, null, ts, ts, null));
    }

    /** Zapis slanja; čuva se najviše {@value #MAX_LOG} zadnjih redaka. */
    public void log(long ts, String channel, String event, int items, boolean ok, String error) {
        update("INSERT INTO notify_log(ts, channel, event, items, ok, error) VALUES (?,?,?,?,?,?)", ps -> {
            ps.setLong(1, ts);
            ps.setString(2, channel);
            ps.setString(3, event);
            ps.setInt(4, items);
            ps.setInt(5, ok ? 1 : 0);
            ps.setString(6, error);
        });
        update("DELETE FROM notify_log WHERE id <= (SELECT id FROM notify_log ORDER BY id DESC LIMIT 1 OFFSET ?)",
                ps -> ps.setInt(1, MAX_LOG));
    }

    /** Zadnjih {@value #LOG_PAGE} redaka, najnoviji prvi. */
    public List<LogRow> log() {
        List<LogRow> out = new ArrayList<>();
        query("SELECT id, ts, channel, event, items, ok, error FROM notify_log ORDER BY id DESC LIMIT ?",
                ps -> ps.setInt(1, LOG_PAGE), rs -> out.add(new LogRow(rs.getLong(1), rs.getLong(2), rs.getString(3),
                        rs.getString(4), rs.getInt(5), rs.getInt(6) == 1, rs.getString(7))));
        return out;
    }

    /** Broj uspješno poslanih poruka kanala od {@code since} (bez probnih), za ograničenje po satu. */
    public int sentSince(String channel, long since) {
        int[] n = {0};
        query("SELECT COUNT(*) FROM notify_log WHERE channel = ? AND ts > ? AND ok = 1 AND event <> ?", ps -> {
            ps.setString(1, channel);
            ps.setLong(2, since);
            ps.setString(3, Message.TEST);
        }, rs -> n[0] = rs.getInt(1));
        return n[0];
    }

    /** Kanal ni nakon ponavljanja ne radi: pažnja {@code notify-failed} s kratkim razlogom (bez URL-a i tajni). */
    public void failed(String channel, String reason) {
        failed.put(channel, reason);
    }

    public void recovered(String channel) {
        failed.remove(channel);
    }

    public void clearFailures() {
        failed.clear();
    }

    /** Pažnja klastera {@code notify-failed} (warn) po kanalu. */
    public List<Attention> attention() {
        List<Attention> out = new ArrayList<>();
        new java.util.TreeMap<>(failed).forEach((channel, reason) -> out.add(new Attention(FAILED_KIND, "warn",
                "obavijesti kanalom " + label(channel) + " se ne mogu poslati (" + reason + ")", channel)));
        return out;
    }

    static String label(String channel) {
        return switch (channel) {
            case EmailChannel.NAME -> "e-pošte";
            case WebhookChannel.NAME -> "webhook";
            default -> channel;
        };
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    @FunctionalInterface
    private interface RowReader {
        void read(ResultSet rs) throws SQLException;
    }

    private void update(String sql, Binder binder) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Stanje obavijesti se ne može zapisati: " + e.getMessage(), e);
        }
    }

    private void query(String sql, Binder binder, RowReader reader) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) reader.read(rs);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Stanje obavijesti se ne može pročitati: " + e.getMessage(), e);
        }
    }

    private static Long longOrNull(ResultSet rs, int col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static void setLong(PreparedStatement ps, int col, Long v) throws SQLException {
        if (v == null) ps.setNull(col, Types.INTEGER);
        else ps.setLong(col, v);
    }
}
