package net.slavus.spaas.auth;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Audit log samo za dodavanje (SQLite okidači odbijaju UPDATE i DELETE). Redovi su povezani lancem sažetaka:
 * {@code hash = sha256hex(prev_hash \n ts \n username \n action \n object \n detail)}, a prvi red ima prazan
 * {@code prev_hash}. Lanac otkriva izmjenu ili brisanje reda (uz isključene okidače), ali ne i odrezan kraj.
 */
@ApplicationScoped
public class Audit {

    private static final Logger LOG = Logger.getLogger(Audit.class);

    public static final String SYSTEM_USER = "sustav";
    static final int MAX_USER = 64;
    static final int MAX_ACTION = 64;
    static final int MAX_TEXT = 512;
    static final int MAX_IP = 64;
    static final int MAX_LIMIT = 200;
    static final int DEFAULT_LIMIT = 50;

    /** Lanac se piše pod jednim zaključavanjem za sve instance u JVM-u (testovi grade više instanci nad istom bazom). */
    private static final Object LOCK = new Object();

    @Inject
    DataSource ds;

    /** Stranica rezultata; {@code next} je vrijednost {@code before} za sljedeću stranicu ili null. */
    public record Page<T>(List<T> entries, Long next) {}

    void onStart(@Observes StartupEvent ev) {
        int n = backfillChain();
        if (n > 0) {
            LOG.infof("Audit: lanac sažetaka upisan u %d starih redova.", n);
        }
        verifyChainFull().ifPresent(id -> LOG.warnf("Audit: lanac sažetaka je prekinut kod reda %d.", id));
        scheduledAnchor();
    }

    public void record(String user, String action, String object) {
        record(user, action, object, null, null);
    }

    public void record(String user, String action, String object, String detail, String ip) {
        String u = cut(user == null ? SYSTEM_USER : user, MAX_USER);
        action = cut(action, MAX_ACTION);
        String o = cut(object, MAX_TEXT);
        String d = cut(detail, MAX_TEXT);
        String addr = cut(ip, MAX_IP);
        String ts = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        // čitanje zadnjeg sažetka pa upis u istoj transakciji: dok drugi spoj piše (npr. posao), SQLite odmah vraća
        // SQLITE_BUSY umjesto čekanja, pa se upis ponavlja (najviše ~4 s)
        for (int attempt = 1; ; attempt++) {
            try {
                insert(ts, u, action, o, d, addr);
                return;
            } catch (IllegalStateException e) {
                if (attempt >= BUSY_ATTEMPTS || !busy(e.getCause())) throw e;
                try {
                    Thread.sleep(20L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static final int BUSY_ATTEMPTS = 20;

    private static boolean busy(Throwable t) {
        return t instanceof SQLException s && (s.getErrorCode() == 5 || String.valueOf(s.getMessage())
                .contains("SQLITE_BUSY"));
    }

    private void insert(String ts, String u, String action, String o, String d, String addr) {
        synchronized (LOCK) {
            try (Connection c = ds.getConnection()) {
                boolean auto = c.getAutoCommit();
                c.setAutoCommit(false);
                try {
                    String prev = lastHash(c);
                    if (prev == null) {
                        // stari redovi bez lanca, a nijedan ulančan (upis prije backfillChain pri pokretanju)
                        backfill(c);
                        prev = lastHash(c);
                    }
                    prev = nz(prev);
                    try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit(ts, username, action, object,"
                            + " detail, ip, prev_hash, hash) VALUES (?,?,?,?,?,?,?,?)")) {
                        ps.setString(1, ts);
                        ps.setString(2, u);
                        ps.setString(3, action);
                        ps.setString(4, o);
                        ps.setString(5, d);
                        ps.setString(6, addr);
                        ps.setString(7, prev);
                        ps.setString(8, hash(prev, ts, u, action, o, d));
                        ps.executeUpdate();
                    }
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(auto);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Zapis u audit nije uspio", e);
            }
        }
    }

    /**
     * Upisuje lanac u stare redove bez njega (svi prije prvog ulančanog reda), jednom. Red bez lanca umetnut nakon
     * ulančanih se ne dira, pa ga {@link #verifyChain()} prijavljuje. Vraća broj upisanih redova.
     */
    public int backfillChain() {
        synchronized (LOCK) {
            try (Connection c = ds.getConnection()) {
                boolean auto = c.getAutoCommit();
                c.setAutoCommit(false);
                try {
                    int n = backfill(c);
                    c.commit();
                    return n;
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(auto);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Upis lanca audita nije uspio", e);
            }
        }
    }

    private static int backfill(Connection c) throws SQLException {
        // prvo pročitati sve, pa pisati: upis lanca mijenja uvjet upita koji bi se inače čitao usput
        List<String[]> rows = new ArrayList<>();
        try (PreparedStatement sel = c.prepareStatement("SELECT id, ts, username, action, object, detail FROM audit"
                + " WHERE hash IS NULL AND NOT EXISTS (SELECT 1 FROM audit h WHERE h.hash IS NOT NULL AND h.id <"
                + " audit.id) ORDER BY id");
                ResultSet rs = sel.executeQuery()) {
            while (rs.next()) {
                rows.add(new String[] {rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getString(5), rs.getString(6)});
            }
        }
        String prev = "";
        try (PreparedStatement up = c.prepareStatement("UPDATE audit SET prev_hash = ?, hash = ? WHERE id = ?")) {
            for (String[] r : rows) {
                String h = hash(prev, r[1], r[2], r[3], r[4], r[5]);
                up.setString(1, prev);
                up.setString(2, h);
                up.setLong(3, Long.parseLong(r[0]));
                up.executeUpdate();
                prev = h;
            }
        }
        return rows.size();
    }

    /** Zadnji red za koji je lanac provjeren ({@link #verifyChain()} dalje provjerava samo novije redove). */
    private long verifiedId;
    private String verifiedHash = "";

    /**
     * Id prvog reda kojem lanac ne odgovara (izmijenjen, obrisan prethodnik ili bez lanca); prazno kad je lanac cijel.
     * Inkrementalno: provjeravaju se redovi nakon zadnjeg provjerenog, uz uvjet da taj red još ima isti sažetak (inače
     * ispočetka). Izmjenu starijeg reda koja ne dira zadnji provjereni otkriva {@link #verifyChainFull()} (pri
     * pokretanju) i sidro u logu ({@link #anchor()}).
     */
    public OptionalLong verifyChain() {
        synchronized (LOCK) {
            if (verifiedId > 0 && !verifiedHash.equals(hashOf(verifiedId))) {
                verifiedId = 0;
                verifiedHash = "";
            }
            return verifyFrom(verifiedId, verifiedHash);
        }
    }

    /** Cijeli lanac od prvog reda. */
    public OptionalLong verifyChainFull() {
        synchronized (LOCK) {
            verifiedId = 0;
            verifiedHash = "";
            return verifyFrom(0, "");
        }
    }

    private OptionalLong verifyFrom(long afterId, String prevHash) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT id, ts, username, action, object, detail,"
                        + " prev_hash, hash FROM audit WHERE id > ? ORDER BY id")) {
            ps.setLong(1, afterId);
            try (ResultSet rs = ps.executeQuery()) {
                String prev = prevHash;
                long last = afterId;
                while (rs.next()) {
                    String stored = rs.getString(8);
                    String h = hash(prev, rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                            rs.getString(6));
                    if (!prev.equals(rs.getString(7)) || !h.equals(stored)) {
                        return OptionalLong.of(rs.getLong(1));
                    }
                    prev = nz(stored);
                    last = rs.getLong(1);
                }
                verifiedId = last;
                verifiedHash = prev;
                return OptionalLong.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Provjera lanca audita nije uspjela", e);
        }
    }

    private String hashOf(long id) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT hash FROM audit WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? nz(rs.getString(1)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Provjera lanca audita nije uspjela", e);
        }
    }

    /** Sidro lanca: zadnji id, njegov sažetak i broj redova. */
    public record Anchor(long lastId, String lastHash, long rows) {}

    /**
     * Sidro lanca izvan SQLitea: redak u logu kontrolera (npr. journald ili log kontejnera) svaki sat. Netko tko
     * prepiše cijeli lanac ili odreže kraj ne može promijeniti već zapisana sidra.
     */
    @io.quarkus.scheduler.Scheduled(every = "1h", delayed = "5m",
            concurrentExecution = io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP)
    void scheduledAnchor() {
        try {
            Anchor a = anchor();
            LOG.infof("Audit sidro: zadnji id %d, sažetak %s, redova %d", a.lastId(), a.lastHash(), a.rows());
        } catch (RuntimeException e) {
            LOG.warnf("Audit sidro nije zapisano: %s", e.getMessage());
        }
    }

    public Anchor anchor() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT (SELECT id FROM audit ORDER BY id DESC LIMIT 1),"
                        + " (SELECT hash FROM audit ORDER BY id DESC LIMIT 1), (SELECT count(*) FROM audit)");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new Anchor(rs.getLong(1), nz(rs.getString(2)), rs.getLong(3));
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje audita nije uspjelo", e);
        }
    }

    /**
     * Pregled: silazno po id-u, filtri po korisniku i radnji (točno), {@code text} u korisniku, objektu ili detalju
     * (bez obzira na velika i mala slova), {@code beforeId} za sljedeću stranicu, {@code limit} najviše 200.
     */
    public Page<AuditEntry> query(String user, String action, String text, Long beforeId, int limit) {
        int lim = limit < 1 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        StringBuilder sql = new StringBuilder(
                "SELECT id, ts, username, action, object, detail, ip FROM audit WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (user != null && !user.isEmpty()) {
            sql.append(" AND username = ?");
            args.add(user);
        }
        if (action != null && !action.isEmpty()) {
            sql.append(" AND action = ?");
            args.add(action);
        }
        if (text != null && !text.isBlank()) {
            sql.append(" AND (username LIKE ? ESCAPE '\\' OR object LIKE ? ESCAPE '\\' OR detail LIKE ? ESCAPE '\\')");
            String like = "%" + text.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        if (beforeId != null) {
            sql.append(" AND id < ?");
            args.add(beforeId);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(lim + 1);
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) {
                ps.setObject(i + 1, args.get(i));
            }
            List<AuditEntry> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new AuditEntry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7)));
                }
            }
            if (out.size() > lim) {
                out = out.subList(0, lim);
                return new Page<>(List.copyOf(out), out.get(lim - 1).id());
            }
            return new Page<>(List.copyOf(out), null);
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje audita nije uspjelo", e);
        }
    }

    /** Sve radnje koje se pojavljuju u logu (za filter), abecedno. */
    public List<String> actions() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT DISTINCT action FROM audit WHERE action IS NOT NULL ORDER BY action");
                ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje audita nije uspjelo", e);
        }
    }

    static String hash(String prev, String ts, String user, String action, String object, String detail) {
        String in = String.join("\n", nz(prev), nz(ts), nz(user), nz(action), nz(object), nz(detail));
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(in.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Sažetak zadnjeg reda; prazno za praznu tablicu, null kad zadnji red nema lanca. */
    private static String lastHash(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT hash FROM audit ORDER BY id DESC LIMIT 1");
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : "";
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** Reže na {@code max} znakova, bez prepolovljenog para surogata. */
    static String cut(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        int end = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, end);
    }
}
