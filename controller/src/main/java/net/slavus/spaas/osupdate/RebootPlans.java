package net.slavus.spaas.osupdate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Zakazani restarti u prozoru ({@code os_reboot_plans}, V9): plan su serije nodeova, prozor, stanje i napredak.
 * Napredak (gotovi nodeovi i snimke kontejnera prije restarta) se zapisuje nakon svakog koraka, pa posao nakon
 * restarta kontrolera nastavlja gdje je stao.
 */
final class RebootPlans {

    static final String PENDING = "pending";
    static final String RUNNING = "running";
    static final String DONE = "done";
    static final String FAILED = "failed";
    static final String EXPIRED = "expired";
    /** Plan otkazan jer je node iz njega uklonjen; ne izvodi se i ne prikazuje uz node istog imena. */
    static final String CANCELLED = "cancelled";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Napredak plana: gotovi nodeovi i, po nodeu, kontejneri koji su radili prije restarta. */
    record Progress(List<String> done, Map<String, Map<String, List<String>>> baselines) {

        static Progress empty() {
            return new Progress(new ArrayList<>(), new LinkedHashMap<>());
        }
    }

    record Plan(long id, List<List<String>> batches, Instant windowStart, Instant windowEnd, String user,
            String originJob, String state, String jobId, Progress progress, String message, Instant createdAt) {

        boolean contains(String node) {
            return batches.stream().anyMatch(b -> b.contains(node));
        }

        /** Nodeovi koji još nisu gotovi, redom. */
        List<String> remaining() {
            return batches.stream().flatMap(List::stream).filter(n -> !progress.done().contains(n)).toList();
        }
    }

    private final DataSource ds;

    RebootPlans(DataSource ds) {
        this.ds = ds;
    }

    long create(List<List<String>> batches, RebootPolicy.Occurrence window, String user, String originJob,
            Instant now) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO os_reboot_plans(batches_json, window_start, "
                        + "window_end, user_name, origin_job, state, progress_json, created_at) "
                        + "VALUES (?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, JSON.writeValueAsString(batches));
            ps.setString(2, window.start().toString());
            ps.setString(3, window.end().toString());
            ps.setString(4, user);
            ps.setString(5, originJob);
            ps.setString(6, PENDING);
            ps.setString(7, JSON.writeValueAsString(Progress.empty()));
            ps.setString(8, now.toString());
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Zapis plana restarta nije uspio", e);
        }
    }

    /** Planovi koji još nisu završili ({@code pending} i {@code running}), od najstarijeg. */
    List<Plan> open() {
        return query("WHERE state IN ('" + PENDING + "','" + RUNNING + "') ORDER BY id", null);
    }

    /** Zadnji plan u kojem je node (bez otkazanih: node istog imena dodan nakon uklanjanja kreće čist). */
    Optional<Plan> latest(String node) {
        List<Plan> all = query("WHERE state <> '" + CANCELLED + "' ORDER BY id DESC LIMIT 50", null);
        return all.stream().filter(p -> p.contains(node)).findFirst();
    }

    /** Otkazuje planove koji još nisu završili, a sadrže {@code node}; vraća koliko ih je otkazano. */
    int cancelOpen(String node, String message) {
        int n = 0;
        for (Plan p : open()) {
            if (!p.contains(node)) continue;
            update(p.id(), CANCELLED, p.jobId(), p.progress(), message);
            n++;
        }
        return n;
    }

    Optional<Plan> get(long id) {
        return query("WHERE id = ?", id).stream().findFirst();
    }

    void update(long id, String state, String jobId, Progress progress, String message) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("UPDATE os_reboot_plans SET state = ?, job_id = ?, "
                        + "progress_json = ?, message = ? WHERE id = ?")) {
            ps.setString(1, state);
            ps.setString(2, jobId);
            ps.setString(3, JSON.writeValueAsString(progress));
            ps.setString(4, message);
            ps.setLong(5, id);
            ps.executeUpdate();
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Zapis plana restarta " + id + " nije uspio", e);
        }
    }

    private List<Plan> query(String where, Long id) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT id, batches_json, window_start, window_end, "
                        + "user_name, origin_job, state, job_id, progress_json, message, created_at FROM "
                        + "os_reboot_plans " + where)) {
            if (id != null) ps.setLong(1, id);
            List<Plan> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Plan(rs.getLong(1),
                            JSON.readValue(rs.getString(2), new TypeReference<List<List<String>>>() {}),
                            Instant.parse(rs.getString(3)), Instant.parse(rs.getString(4)), rs.getString(5),
                            rs.getString(6), rs.getString(7), rs.getString(8),
                            JSON.readValue(rs.getString(9), Progress.class), rs.getString(10),
                            Instant.parse(rs.getString(11))));
                }
            }
            return out;
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Čitanje planova restarta nije uspjelo", e);
        }
    }
}
