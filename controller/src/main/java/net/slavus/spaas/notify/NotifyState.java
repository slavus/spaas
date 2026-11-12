package net.slavus.spaas.notify;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import net.slavus.spaas.change.Attention;

/**
 * Stanje obavijesti u glavnoj bazi ({@code V32__notify.sql}):
 * <ul>
 *   <li>{@code notify_state}: što je viđeno po ključu stavke pažnje (prvo viđenje, zadnja težina i poruka, od kad je
 *       nema);</li>
 *   <li>{@code notify_sent}: što je koji kanal primio (po kanalu: deduplikacija, podsjetnik, eskalacija, riješeno i
 *       oznaka zbirne poruke pri uključivanju); preživi restart kontrolera;</li>
 *   <li>{@code notify_channel}: kanal koji ne radi (broj neuspjeha zaredom, sljedeći pokušaj, razlog); iz njega nastaje
 *       pažnja klastera {@code notify-failed} i nakon restarta;</li>
 *   <li>{@code notify_log}: zapis slanja (najviše {@value #MAX_LOG} redovnih i {@value #MAX_TEST_LOG} probnih
 *       redaka); {@code error} je samo klasa greške i status, nikad URL, tijelo odgovora ni tajna.</li>
 * </ul>
 * Greške samog Notifiera (npr. {@code notify.age} se ne može dešifrirati) su u heapu i također daju
 * {@code notify-failed}.
 */
@ApplicationScoped
public class NotifyState {

    static final int MAX_LOG = 1000;
    static final int MAX_TEST_LOG = 100;
    public static final int LOG_PAGE = 100;
    /** Oznaka da je kanal dobio zbirnu poruku stanja pri uključivanju; nije stavka pažnje. */
    static final String SNAPSHOT_MARKER = "#snapshot";
    public static final String FAILED_KIND = "notify-failed";
    /** Ref pažnje kad se tajne obavijesti ne mogu pročitati. */
    public static final String SECRETS = "secrets";
    /** Ref pažnje kad procjena obavijesti ne uspije (npr. baza). */
    public static final String NOTIFIER = "notifier";

    /** Red {@code notify_state}; vremena su epoch sekunde. */
    public record Row(String key, String kind, String subject, String severity, String message, long firstSeen,
            Long resolvedAt) {}

    /** Što je kanal primio za stavku. */
    public record Sent(String severity, long lastSent) {}

    /** Kanal koji ne radi: {@code failures} neuspjeha zaredom, sljedeći pokušaj u {@code nextAt}. */
    public record ChannelFailure(int failures, long nextAt, String reason) {}

    /** Red {@code notify_log} za API. */
    public record LogRow(long id, long ts, String channel, String event, int items, boolean ok, String error) {}

    private final DataSource ds;
    /** Greške Notifiera (ne kanala): ref → razlog. */
    private final Map<String, String> internal = new ConcurrentHashMap<>();
    /** Nakon koliko neuspjeha zaredom kanal daje {@code notify-failed}. */
    private final int failedAfter;

    @Inject
    public NotifyState(DataSource ds) {
        this(ds, Notifier.RETRY.size() + 1);
    }

    NotifyState(DataSource ds, int failedAfter) {
        this.ds = ds;
        this.failedAfter = failedAfter;
    }

    /** Svi viđeni redovi, po ključu. */
    public Map<String, Row> rows() {
        Map<String, Row> out = new LinkedHashMap<>();
        query("SELECT key, kind, subject, severity, message, first_seen, resolved_at FROM notify_state ORDER BY key",
                ps -> {}, rs -> out.put(rs.getString(1), new Row(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getLong(6), longOrNull(rs, 7))));
        return out;
    }

    public void upsert(Row r) {
        update("INSERT INTO notify_state(key, kind, subject, severity, message, first_seen, resolved_at)"
                + " VALUES (?,?,?,?,?,?,?) ON CONFLICT(key) DO UPDATE SET kind = excluded.kind,"
                + " subject = excluded.subject, severity = excluded.severity, message = excluded.message,"
                + " first_seen = excluded.first_seen, resolved_at = excluded.resolved_at", ps -> {
                    ps.setString(1, r.key());
                    ps.setString(2, r.kind());
                    ps.setString(3, r.subject());
                    ps.setString(4, r.severity());
                    ps.setString(5, r.message());
                    ps.setLong(6, r.firstSeen());
                    setLong(ps, 7, r.resolvedAt());
                });
    }

    public void delete(String key) {
        update("DELETE FROM notify_state WHERE key = ?", ps -> ps.setString(1, key));
    }

    /** Stavka više nije za obavijest: zaboravlja se i ono što su kanali primili (bez „riješeno“). */
    public void forget(String key) {
        update("DELETE FROM notify_sent WHERE key = ?", ps -> ps.setString(1, key));
        delete(key);
    }

    private volatile byte[] lastValid;

    /** Pamti ispravne postavke (zapis u bazu samo kad se promijene). */
    public void rememberValidConfig(net.slavus.spaas.metrics.MonitoringConfig config) {
        byte[] yaml = net.slavus.spaas.metrics.MonitoringYaml.write(config);
        if (lastValid != null && java.util.Arrays.equals(lastValid, yaml)) return;
        update("INSERT INTO notify_config(id, yaml) VALUES (1, ?) ON CONFLICT(id) DO UPDATE SET yaml = excluded.yaml",
                ps -> ps.setBytes(1, yaml));
        lastValid = yaml;
    }

    /** Zadnje ispravne postavke ili null. */
    public net.slavus.spaas.metrics.MonitoringConfig lastValidConfig() {
        byte[][] out = {lastValid};
        if (out[0] == null) {
            query("SELECT yaml FROM notify_config WHERE id = 1", ps -> {}, rs -> out[0] = rs.getBytes(1));
        }
        if (out[0] == null) return null;
        try {
            return net.slavus.spaas.metrics.MonitoringYaml.parse(out[0]);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Što je kanal primio (uz oznaku zbirne poruke), po ključu. */
    public Map<String, Sent> sent(String channel) {
        Map<String, Sent> out = new LinkedHashMap<>();
        query("SELECT key, severity, last_sent FROM notify_sent WHERE channel = ? ORDER BY key",
                ps -> ps.setString(1, channel), rs -> out.put(rs.getString(1), new Sent(rs.getString(2),
                        rs.getLong(3))));
        return out;
    }

    /** Ključevi stavki koje je primio barem jedan kanal (bez oznake zbirne poruke). */
    public Set<String> sentKeys() {
        Set<String> out = new HashSet<>();
        query("SELECT DISTINCT key FROM notify_sent WHERE key <> ?", ps -> ps.setString(1, SNAPSHOT_MARKER),
                rs -> out.add(rs.getString(1)));
        return out;
    }

    public void markSent(String channel, String key, String severity, long ts) {
        update("INSERT INTO notify_sent(channel, key, severity, last_sent) VALUES (?,?,?,?) ON CONFLICT(channel, key)"
                + " DO UPDATE SET severity = excluded.severity, last_sent = excluded.last_sent", ps -> {
                    ps.setString(1, channel);
                    ps.setString(2, key);
                    ps.setString(3, severity);
                    ps.setLong(4, ts);
                });
    }

    public void unmarkSent(String channel, String key) {
        update("DELETE FROM notify_sent WHERE channel = ? AND key = ?", ps -> {
            ps.setString(1, channel);
            ps.setString(2, key);
        });
    }

    /**
     * Zadržava stanje samo za postavljene kanale: uklonjeni kanal zaboravlja što je primio (ponovno uključivanje opet
     * šalje zbirnu poruku stanja). Bez ijednog kanala briše se i viđeno stanje.
     */
    public void retainChannels(Collection<String> channels) {
        if (channels.isEmpty()) {
            update("DELETE FROM notify_sent", ps -> {});
            update("DELETE FROM notify_channel", ps -> {});
            update("DELETE FROM notify_state", ps -> {});
            return;
        }
        String in = String.join(",", java.util.Collections.nCopies(channels.size(), "?"));
        List<String> names = List.copyOf(channels);
        for (String table : List.of("notify_sent", "notify_channel")) {
            update("DELETE FROM " + table + " WHERE channel NOT IN (" + in + ")", ps -> {
                for (int i = 0; i < names.size(); i++) ps.setString(i + 1, names.get(i));
            });
        }
    }

    /** Odgoda i greška kanala ili null kad kanal radi. */
    public ChannelFailure channel(String channel) {
        ChannelFailure[] out = {null};
        query("SELECT failures, next_at, reason FROM notify_channel WHERE channel = ?", ps -> ps.setString(1, channel),
                rs -> out[0] = new ChannelFailure(rs.getInt(1), rs.getLong(2), rs.getString(3)));
        return out[0];
    }

    public void channelFailed(String channel, ChannelFailure f) {
        update("INSERT INTO notify_channel(channel, failures, next_at, reason) VALUES (?,?,?,?) ON CONFLICT(channel)"
                + " DO UPDATE SET failures = excluded.failures, next_at = excluded.next_at, reason = excluded.reason",
                ps -> {
                    ps.setString(1, channel);
                    ps.setInt(2, f.failures());
                    ps.setLong(3, f.nextAt());
                    ps.setString(4, f.reason());
                });
    }

    public void channelOk(String channel) {
        update("DELETE FROM notify_channel WHERE channel = ?", ps -> ps.setString(1, channel));
    }

    /** Postavke tih kanala su promijenjene: kreću bez odgode, njihove stare greške se zaboravljaju. */
    public void resetChannels(Collection<String> channels) {
        for (String c : channels) {
            channelOk(c);
        }
    }

    /** Zapis slanja; čuva se najviše {@value #MAX_LOG} redovnih i {@value #MAX_TEST_LOG} probnih redaka. */
    public void log(long ts, String channel, String event, int items, boolean ok, String error) {
        update("INSERT INTO notify_log(ts, channel, event, items, ok, error) VALUES (?,?,?,?,?,?)", ps -> {
            ps.setLong(1, ts);
            ps.setString(2, channel);
            ps.setString(3, event);
            ps.setInt(4, items);
            ps.setInt(5, ok ? 1 : 0);
            ps.setString(6, error);
        });
        boolean test = Message.TEST.equals(event);
        String same = test ? "event = ?" : "event <> ?";
        update("DELETE FROM notify_log WHERE " + same + " AND id <= (SELECT id FROM notify_log WHERE " + same
                + " ORDER BY id DESC LIMIT 1 OFFSET ?)", ps -> {
                    ps.setString(1, Message.TEST);
                    ps.setString(2, Message.TEST);
                    ps.setInt(3, test ? MAX_TEST_LOG : MAX_LOG);
                });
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

    /** Greška Notifiera ({@value #SECRETS}, {@value #NOTIFIER}): pažnja {@code notify-failed} dok traje. */
    public void internalFailed(String ref, String reason) {
        internal.put(ref, reason);
    }

    public void internalRecovered() {
        internal.clear();
    }

    /**
     * Pažnja klastera {@code notify-failed} (warn): kanal koji ni nakon ponavljanja ne radi (iz baze, pa i nakon
     * restarta) i greške samog Notifiera.
     */
    public List<Attention> attention() {
        Map<String, String> byRef = new TreeMap<>();
        try {
            query("SELECT channel, reason FROM notify_channel WHERE failures >= ? ORDER BY channel",
                    ps -> ps.setInt(1, failedAfter), rs -> byRef.put(rs.getString(1), "obavijesti kanalom "
                            + label(rs.getString(1)) + " se ne mogu poslati (" + rs.getString(2) + ")"));
        } catch (RuntimeException e) {
            byRef.put(NOTIFIER, "obavijesti se ne šalju: stanje obavijesti se ne može pročitati");
        }
        internal.forEach((ref, reason) -> byRef.putIfAbsent(ref, SECRETS.equals(ref)
                ? "obavijesti se ne šalju: " + reason
                : "obavijesti se ne šalju: procjena nije uspjela (" + reason + ")"));
        List<Attention> out = new ArrayList<>();
        byRef.forEach((ref, message) -> out.add(new Attention(FAILED_KIND, "warn", message, ref)));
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
