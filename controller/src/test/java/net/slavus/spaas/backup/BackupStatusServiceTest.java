package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class BackupStatusServiceTest {

    static final String COMPOSE = """
            services:
              alfa:
                image: nginx:1
                restart: unless-stopped
                networks: [internal]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
            """;
    static final String RUN = "docker exec -e SPAAS_REASON=manual spaas-node /etc/spaas/backup/alfa.sh";
    static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");

    @TempDir Path tmp;
    JGitStore store;
    SQLiteDataSource ds;
    RecordingExecutor edge;
    BackupInstallErrors installErrors;
    BackupStatusService status;
    JobService jobs;
    Instant now = NOW;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        write(dir, "cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                backup:
                  url: s3:https://s3.example/bucket/
                """);
        write(dir, "nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n");
        write(dir, "services/alfa/compose.yml", COMPOSE);
        write(dir, "services/alfa/app.yml", "name: alfa\nnode: edge\n");
        write(dir, "services/legacy/app.yml", """
                name: legacy
                node: edge
                adoption: {state: unmanaged, sourceDir: /opt/legacy, project: legacy, composeFiles: [docker-compose.yml]}
                """);
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("seed").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.fetchAndFastForward();
        ds = TestDb.create(tmp.resolve("t.db"));
        installErrors = new BackupInstallErrors(ds);
        edge = new RecordingExecutor();
        scriptNode();
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        status = new BackupStatusService(store, n -> edge, ds, installErrors, jobs, () -> now);
    }

    private static void write(Path dir, String file, String content) throws Exception {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    /** Izlaz čitanja noda: po servisu last.json i sažetak manifesta, na kraju crontab. */
    private static String nodeOutput(String last, String snapshots, String crontab) {
        String cron = crontab.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
        return "{\"service\":\"alfa\",\"last\":" + last + ",\"snapshots\":" + snapshots + "}\n"
                + "{\"crontab\":\"" + cron + "\"}\n";
    }

    private static final String CRONTAB =
            "3 */6 * * * /etc/spaas/backup/alfa.sh >> /backups/alfa/backup.log 2>&1\n";

    private static String snap(String ts, long size, String commit) {
        return "{\"ts\":\"" + ts + "\",\"sizeBytes\":" + size + ",\"commit\":\"" + commit + "\",\"complete\":1}";
    }

    /** Skriptirani odgovori noda; mijenjaju se između sinkronizacija. */
    String nodeOut = "";
    int nodeExit = 0;
    String resticOut = "[]";
    int resticExit = 0;
    java.util.function.Supplier<ExecResult> runBehavior = () -> new ExecResult(0, "", "");

    private void scriptNode() {
        edge.when(c -> c.contains("restic snapshots"), () -> new ExecResult(resticExit, resticOut, ""))
                .when(c -> c.equals(RUN), () -> runBehavior.get())
                .when(c -> c.startsWith("docker exec spaas-node sh -c"),
                        () -> new ExecResult(nodeExit, nodeOut, nodeExit == 0 ? "" : "No such container"));
    }

    private record Row(String ts, String status, Long size, Long duration, String commit, String location,
            int verified) {}

    private List<Row> rows(String svc) throws Exception {
        List<Row> out = new java.util.ArrayList<>();
        try (Connection c = ds.getConnection();
                var ps = c.prepareStatement("SELECT ts, status, size_bytes, duration_sec, \"commit\", location, "
                        + "verified FROM backup_snapshot WHERE service = ? ORDER BY ts")) {
            ps.setString(1, svc);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getString(1), rs.getString(2), nullableLong(rs, 3), nullableLong(rs, 4),
                            rs.getString(5), rs.getString(6), rs.getInt(7)));
                }
            }
        }
        return out;
    }

    private static Long nullableLong(ResultSet rs, int col) throws java.sql.SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private long restic() {
        return edge.commands().stream().filter(c -> c.contains("restic snapshots")).count();
    }

    private static final String T1 = "2026-11-09T03:03:00Z";
    private static final String T2 = "2026-11-10T03:03:00Z";
    private static final String OK_T2 = "{\"ts\":\"" + T2 + "\",\"status\":\"ok\",\"durationSec\":42,"
            + "\"sizeBytes\":2000}";

    @Test
    void syncsSnapshotsFromNode() throws Exception {
        nodeOut = nodeOutput(OK_T2, "[" + snap(T1, 1000, "c1") + "," + snap(T2, 2000, "c2") + "]", CRONTAB);
        // T1 je i offsite, uz jednu snimku koje lokalno više nema
        resticOut = """
                [{"time":"2026-11-09T03:04:00Z","paths":["/backups/alfa/20261109T030300Z"],"tags":["alfa"]},
                 {"time":"2026-11-01T03:04:00Z","paths":["/backups/alfa/20261101T030300Z"],"tags":["alfa"]}]
                """;

        status.sync();

        assertEquals(List.of(
                new Row("2026-11-01T03:03:00Z", "ok", null, null, null, "offsite", 0),
                new Row(T1, "ok", 1000L, null, "c1", "both", 0),
                new Row(T2, "ok", 2000L, 42L, "c2", "local", 0)), rows("alfa"));
        // jedan SSH exec čitanja po nodeu; servis bez usklađivanja (legacy) se ne čita
        List<String> reads = edge.commands().stream().filter(c -> !c.contains("restic snapshots")).toList();
        assertEquals(1, reads.size(), reads.toString());
        assertTrue(reads.get(0).contains("alfa") && !reads.get(0).contains("legacy"), reads.get(0));
        assertTrue(reads.get(0).startsWith("docker exec spaas-node sh -c"), reads.get(0));
        String restic = edge.commands().stream().filter(c -> c.contains("restic snapshots")).findFirst().orElseThrow();
        assertTrue(restic.startsWith("docker exec spaas-node sh -c"), restic);
        assertTrue(restic.contains("/etc/spaas/restic/node.env"), restic);
        assertTrue(restic.contains("RESTIC_REPOSITORY=s3:https://s3.example/bucket/spaas/alfa"), restic);
        assertTrue(restic.contains("RESTIC_PASSWORD_FILE=/etc/spaas/restic/alfa.pass"), restic);
        assertTrue(restic.contains("restic snapshots --json --tag alfa --retry-lock 1m"), restic);

        // oznaka provjere preživljava ponovnu sinkronizaciju; offsite se čita najviše jednom na sat
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            st.executeUpdate("UPDATE backup_snapshot SET verified = 1 WHERE ts = '" + T1 + "'");
        }
        resticOut = "[]";
        now = NOW.plus(Duration.ofMinutes(30));
        status.sync();
        assertEquals(1, restic());
        assertEquals(List.of("offsite", "both", "local"), rows("alfa").stream().map(Row::location).toList());
        assertEquals(1, rows("alfa").get(1).verified());

        // sat kasnije restic je prazan: ostaje samo lokalno, a snimka koje nema nigdje nestaje
        now = NOW.plus(Duration.ofMinutes(61));
        status.sync();
        assertEquals(2, restic());
        assertEquals(List.of("local", "local"), rows("alfa").stream().map(Row::location).toList());
        assertEquals(List.of(T1, T2), rows("alfa").stream().map(Row::ts).toList());
    }

    /** Povod i način snimke dolaze iz manifesta; stari manifesti ih nemaju. */
    @Test
    void snapshotsCarryReasonAndMode() throws Exception {
        String withReason = "{\"ts\":\"" + T2 + "\",\"sizeBytes\":2000,\"commit\":\"c2\",\"reason\":\"manual\","
                + "\"mode\":\"app-stop\",\"complete\":1}";
        nodeOut = nodeOutput(OK_T2, "[" + snap(T1, 1000, "c1") + "," + withReason + "]", CRONTAB);

        status.sync();

        List<BackupStatusService.Snapshot> s = status.snapshots("alfa");
        assertEquals("manual", s.get(0).reason());
        assertEquals("app-stop", s.get(0).mode());
        assertNull(s.get(1).reason());
        assertNull(s.get(1).mode());
        assertTrue(BackupStatusService.readCommand(List.of("alfa")).contains("reason"));
        // i nakon ponovne sinkronizacije bez offsitea (offsite se čita najviše jednom na sat) ostaje
        now = NOW.plus(Duration.ofMinutes(10));
        status.sync();
        assertEquals("manual", status.snapshots("alfa").get(0).reason());
    }

    /**
     * Zadnja 24 h: uspješne i neuspješne snimke. Neuspjeh ostaje u tablici i nakon sljedećeg uspješnog backupa
     * (inače bi ga sažetak izgubio), a starije od 24 h se ne broji.
     */
    @Test
    void last24hCounts() throws Exception {
        String failed = "{\"ts\":\"2026-11-10T08:03:00Z\",\"status\":\"failed\",\"durationSec\":5,\"sizeBytes\":0,"
                + "\"error\":\"disk pun\"}";
        nodeOut = nodeOutput(failed, "[" + snap(T1, 1000, "c1") + "," + snap(T2, 2000, "c2") + "]", CRONTAB);
        status.sync();
        assertEquals(new BackupStatusService.Last24h(1, 1), status.last24h());

        String okLater = "2026-11-10T11:03:00Z";
        nodeOut = nodeOutput("{\"ts\":\"" + okLater + "\",\"status\":\"ok\",\"durationSec\":5,\"sizeBytes\":9}",
                "[" + snap(T1, 1000, "c1") + "," + snap(T2, 2000, "c2") + "," + snap(okLater, 9, "c3") + "]",
                CRONTAB);
        status.sync();
        assertEquals(new BackupStatusService.Last24h(2, 1), status.last24h());

        // sutradan ujutro: T2 (03:03 prošlog dana) i neuspjeh (08:03) izlaze iz prozora
        now = Instant.parse("2026-11-11T09:00:00Z");
        assertEquals(new BackupStatusService.Last24h(1, 0), status.last24h());
        // neuspjesi stariji od tjedan dana se brišu pri sinkronizaciji
        now = Instant.parse("2026-11-20T09:00:00Z");
        status.sync();
        assertTrue(rows("alfa").stream().noneMatch(r -> r.status().equals("failed")));
    }

    /** Neuspjeli pokušaj u tablici snimki nosi povod i način iz {@code last.json}; nepoznat povod se ne prenosi. */
    @Test
    void failedAttemptCarriesReasonAndModeFromLastJson() throws Exception {
        String failed = "{\"ts\":\"2026-11-10T08:03:00Z\",\"status\":\"failed\",\"durationSec\":5,\"sizeBytes\":0,"
                + "\"error\":\"disk pun\",\"reason\":\"manual\",\"mode\":\"app-stop\"}";
        nodeOut = nodeOutput(failed, "[" + snap(T2, 2000, "c2") + "]", CRONTAB);
        status.sync();

        BackupStatusService.Snapshot f = status.snapshots("alfa").stream()
                .filter(s -> s.status().equals("failed")).findFirst().orElseThrow();
        assertEquals("manual", f.reason());
        assertEquals("app-stop", f.mode());

        String odd = failed.replace("2026-11-10T08:03:00Z", "2026-11-10T09:03:00Z").replace("manual", "<b>x</b>");
        nodeOut = nodeOutput(odd, "[" + snap(T2, 2000, "c2") + "]", CRONTAB);
        status.sync();
        assertNull(status.snapshots("alfa").stream().filter(s -> s.ts().equals("2026-11-10T09:03:00Z"))
                .findFirst().orElseThrow().reason());
    }

    /** Sažetak 24 h ne čita cijelu tablicu: upit je ograničen po {@code ts} i koristi indeks. */
    @Test
    void last24hQueryUsesTsIndex() throws Exception {
        try (var c = ds.getConnection(); var ps = c.prepareStatement("EXPLAIN QUERY PLAN " + BackupStatusService.LAST_24H_SQL)) {
            ps.setString(1, "2026-11-09T09:00:00Z");
            StringBuilder plan = new StringBuilder();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) plan.append(rs.getString(4)).append('\n');
            }
            assertTrue(plan.toString().contains("INDEX backup_snapshot_ts"), plan.toString());
        }
    }

    /** Backup pokrenut cronom (kontroler ga ne vodi) vidi se iz {@code progress.json} u sinkronizaciji. */
    @Test
    void cronStartedBackupShowsRunningWithPercent() throws Exception {
        String progress = ",\"progress\":{\"phase\":\"Kopiranje datoteka\",\"percent\":42}";
        nodeOut = nodeOutput(OK_T2, "[" + snap(T2, 2000, "c2") + "]", CRONTAB).replace("}\n{\"crontab",
                progress + "}\n{\"crontab");
        status.sync();
        assertEquals(new BackupStatusService.BackupState("running", 42), status.state("alfa"));
        assertEquals(new BackupStatusService.BackupState("running", 42),
                status.summaries().getFirst().state());

        // bez postotka (korak koji ga ne mjeri): samo u tijeku
        nodeOut = nodeOutput(OK_T2, "[" + snap(T2, 2000, "c2") + "]", CRONTAB).replace("}\n{\"crontab",
                ",\"progress\":{\"phase\":\"Pre hook\"}}\n{\"crontab");
        status.sync();
        assertEquals(new BackupStatusService.BackupState("running", null), status.state("alfa"));

        nodeOut = nodeOutput(OK_T2, "[" + snap(T2, 2000, "c2") + "]", CRONTAB);
        status.sync();
        assertEquals(new BackupStatusService.BackupState("ok", null), status.state("alfa"));
        String cmd = BackupStatusService.readCommand(List.of("alfa"));
        assertTrue(cmd.contains("progress.json"), cmd);
    }

    @Test
    void snapshotsRetiredByRetentionDisappear() throws Exception {
        nodeOut = nodeOutput("null", "[" + snap(T1, 1, "c1") + "," + snap(T2, 2, "c2") + "]", CRONTAB);
        status.sync();
        assertEquals(2, rows("alfa").size());

        nodeOut = nodeOutput("null", "[" + snap(T2, 2, "c2") + "]", CRONTAB);
        status.sync();
        assertEquals(List.of(T2), rows("alfa").stream().map(Row::ts).toList());
    }

    @Test
    void failedRunIsListedAndUnreadableNodeKeepsRows() throws Exception {
        nodeOut = nodeOutput("{\"ts\":\"2026-11-10T11:03:00Z\",\"status\":\"failed\",\"durationSec\":5,"
                + "\"sizeBytes\":0,\"error\":\"disk pun\"}", "[" + snap(T1, 1000, "c1") + "]", CRONTAB);
        resticExit = 1; // repozitorij još nije inicijaliziran: offsite se preskače
        status.sync();
        assertEquals(List.of("ok", "failed"), rows("alfa").stream().map(Row::status).toList());
        assertEquals(List.of("local", "local"), rows("alfa").stream().map(Row::location).toList());

        // čitanje noda ne uspije: stanje se ne briše
        nodeExit = 125;
        status.sync();
        assertEquals(2, rows("alfa").size());
    }

    @Test
    void failedAndLateRaiseAttention() throws Exception {
        assertEquals(List.of(), status.attention("alfa"));

        // zadnji backup nije uspio
        String ok = "2026-11-10T09:03:00Z";
        nodeOut = nodeOutput("{\"ts\":\"2026-11-10T11:03:00Z\",\"status\":\"failed\",\"durationSec\":5,"
                + "\"sizeBytes\":0,\"error\":\"disk pun\"}", "[" + snap(ok, 1000, "c1") + "]", CRONTAB);
        status.sync();
        List<String> att = status.attention("alfa");
        assertEquals(1, att.size(), att.toString());
        assertTrue(att.get(0).startsWith("backup nije uspio"), att.get(0));
        assertTrue(att.get(0).contains("disk pun"), att.get(0));
        assertEquals(List.of(new BackupStatusService.Issue("backup-failed", "error", att.get(0))),
                status.issues("alfa"));

        // uspješan, unutar 2 x 6 h: bez upozorenja
        nodeOut = nodeOutput("{\"ts\":\"" + ok + "\",\"status\":\"ok\",\"durationSec\":5,\"sizeBytes\":1000}",
                "[" + snap(ok, 1000, "c1") + "]", CRONTAB);
        status.sync();
        assertEquals(List.of(), status.attention("alfa"));
        now = Instant.parse("2026-11-10T20:00:00Z"); // 11 h nakon ok, prag je 2 x 6 h = 12 h
        assertEquals(List.of(), status.attention("alfa"));

        // starije od 2 x interval iz crontaba
        now = Instant.parse("2026-11-10T21:04:00Z");
        assertEquals(List.of("backup kasni"), status.attention("alfa"));
        assertEquals(List.of(new BackupStatusService.Issue("backup-late", "warn", "backup kasni")),
                status.issues("alfa"));

        // dnevni raspored: prag je 48 h
        now = NOW;
        nodeOut = nodeOutput("{\"ts\":\"" + ok + "\",\"status\":\"ok\",\"durationSec\":5,\"sizeBytes\":1000}",
                "[" + snap(ok, 1000, "c1") + "]",
                "3 3 * * * /etc/spaas/backup/alfa.sh >> /backups/alfa/backup.log 2>&1\n");
        status.sync();
        assertEquals(List.of(), status.attention("alfa"));
        now = Instant.parse("2026-11-12T09:04:00Z");
        assertEquals(List.of("backup kasni"), status.attention("alfa"));

        // greška instalacije
        installErrors.put("alfa", "nema mjesta na disku");
        assertTrue(status.attention("alfa").contains("instalacija backupa nije uspjela: nema mjesta na disku"),
                status.attention("alfa").toString());
        assertTrue(status.issues("alfa").stream().anyMatch(i -> i.kind().equals("install-failed")
                && i.severity().equals("error")), status.issues("alfa").toString());
        installErrors.remove("alfa");
        assertEquals(List.of("backup kasni"), status.attention("alfa"));
    }

    @Test
    void intervalFromCron() {
        assertEquals(Duration.ofHours(6), BackupStatusService.interval("3 */6 * * *"));
        assertEquals(Duration.ofHours(4), BackupStatusService.interval("0 */4 * * *"));
        assertEquals(Duration.ofHours(1), BackupStatusService.interval("5 * * * *"));
        assertEquals(Duration.ofHours(24), BackupStatusService.interval("13 3 * * *"));
        assertEquals(Duration.ofHours(24), BackupStatusService.interval("0 3,15 * * *"));
        assertEquals(Duration.ofHours(24), BackupStatusService.interval("0 3 * * 1"));
        assertEquals(Duration.ofHours(24), BackupStatusService.interval("neispravno"));
        assertEquals(Duration.ofHours(24), BackupStatusService.interval(null));
    }

    @Test
    void manualRunJobReadsLastJson() throws Exception {
        String last = "/backups/alfa/last.json";
        edge.seed(last, bytes("{\"ts\":\"2026-11-10T03:03:00Z\",\"status\":\"ok\",\"durationSec\":5,\"sizeBytes\":1}"));
        AtomicInteger runs = new AtomicInteger();
        runBehavior = () -> {
            runs.incrementAndGet();
            edge.seed(last, bytes("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\",\"durationSec\":9,"
                    + "\"sizeBytes\":5}"));
            return new ExecResult(0, "gotovo", "");
        };
        nodeOut = nodeOutput("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\",\"durationSec\":9,\"sizeBytes\":5}",
                "[" + snap("2026-11-10T11:59:00Z", 5, "c9") + "]", CRONTAB);

        String id = status.run("alfa", "ana");

        Job.Snapshot s = finished(id);
        assertEquals("ok", s.status(), s.log());
        assertEquals(1, runs.get());
        // nakon posla stanje je sinkronizirano
        assertEquals(1, rows("alfa").size());
        assertEquals(List.of(), status.attention("alfa"));
    }

    @Test
    void manualRunRefusedWhileServiceBusyOrGuarded() {
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        status.serviceBusy = busy;
        // nedovršena nova glavna verzija Postgresa (trajni čuvar): snimka bi uhvatila prazan _data
        busy.persistentGuard(s -> s.equals("alfa") ? "nova glavna verzija Postgresa nije dovršena" : null);

        net.slavus.spaas.change.ServiceBusyException e = assertThrows(
                net.slavus.spaas.change.ServiceBusyException.class, () -> status.run("alfa", "ana"));

        assertTrue(e.getMessage().contains("Postgresa"), e.getMessage());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("/etc/spaas/backup/alfa.sh")));
    }

    @Test
    void manualRunRefusedWhileNodeBusyAndHoldsNodeWhileRunning() throws Exception {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = Duration.ofMillis(100);
        BackupStatusService guarded = new BackupStatusService(store, n -> edge, ds, new BackupInstallErrors(ds), jobs,
                () -> now, ops);
        ops.claim("edge", "ojačavanje noda (profile)");
        net.slavus.spaas.node.NodeBusyException e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> guarded.run("alfa", "ana"));
        assertEquals("ojačavanje noda (profile)", e.holder());
        ops.release("edge");

        String last = "/backups/alfa/last.json";
        java.util.List<String> seen = new java.util.ArrayList<>();
        runBehavior = () -> {
            seen.add(ops.busy("edge").orElse("slobodan"));
            edge.seed(last, bytes("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\",\"durationSec\":9,"
                    + "\"sizeBytes\":5}"));
            return new ExecResult(0, "gotovo", "");
        };
        nodeOut = nodeOutput("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\",\"durationSec\":9,\"sizeBytes\":5}",
                "[" + snap("2026-11-10T11:59:00Z", 5, "c9") + "]", CRONTAB);

        Job.Snapshot s = finished(guarded.run("alfa", "ana"));

        assertEquals("ok", s.status(), s.log());
        assertEquals(List.of("ručni backup alfa"), seen);
        assertTrue(ops.busy("edge").isEmpty());
    }

    @Test
    void listStateIsNoneOkFailedAndRunningWhileManualBackupRuns() throws Exception {
        assertEquals(new BackupStatusService.BackupState("none", null), status.state("alfa"));
        String last = "/backups/alfa/last.json";
        java.util.List<BackupStatusService.BackupState> seen = new java.util.ArrayList<>();
        runBehavior = () -> {
            seen.add(status.state("alfa"));
            edge.seed(last, bytes("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\",\"durationSec\":9,"
                    + "\"sizeBytes\":5}"));
            return new ExecResult(0, "gotovo", "");
        };
        nodeOut = nodeOutput("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\",\"durationSec\":9,\"sizeBytes\":5}",
                "[" + snap("2026-11-10T11:59:00Z", 5, "c9") + "]", CRONTAB);

        assertEquals("ok", finished(status.run("alfa", "ana")).status());

        // dok skripta radi, napredak nije poznat (skripta ga ne zapisuje)
        assertEquals(List.of(new BackupStatusService.BackupState("running", null)), seen);
        assertEquals(new BackupStatusService.BackupState("ok", null), status.state("alfa"));
        assertEquals(new BackupStatusService.BackupState("none", null), status.state("nema"));
    }

    @Test
    void manualRunFailsWhenLastJsonNotNewerOrFailed() throws Exception {
        String last = "/backups/alfa/last.json";
        edge.seed(last, bytes("{\"ts\":\"2026-11-10T03:03:00Z\",\"status\":\"ok\",\"durationSec\":5,\"sizeBytes\":1}"));
        nodeOut = nodeOutput("null", "[]", CRONTAB);
        // skripta izađe, ali last.json se nije promijenio
        Job.Snapshot s = finished(status.run("alfa", "ana"));
        assertEquals("failed", s.status());
        assertTrue(s.log().contains("last.json"), s.log());

        // skripta zapiše neuspjeh
        runBehavior = () -> {
            edge.seed(last, bytes("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"failed\",\"durationSec\":2,"
                    + "\"sizeBytes\":0,\"error\":\"disk pun\"}"));
            return new ExecResult(1, "", "");
        };
        s = finished(status.run("alfa", "ana"));
        assertEquals("failed", s.status());
        assertTrue(s.log().contains("disk pun"), s.log());
    }

    /** Snimka prije nadogradnje: način servisa, povod upgrade; image po kontejneru iz manifesta ide u tablicu. */
    @Test
    void upgradeReasonStored() throws Exception {
        String last = "/backups/alfa/last.json";
        String ts = "2026-11-10T11:59:00Z";
        String upgradeRun = "docker exec -e SPAAS_REASON=upgrade spaas-node /etc/spaas/backup/alfa.sh";
        edge.when(c -> c.equals(upgradeRun), () -> {
            edge.seed(last, bytes("{\"ts\":\"" + ts + "\",\"status\":\"ok\",\"durationSec\":9,\"sizeBytes\":5,"
                    + "\"reason\":\"upgrade\"}"));
            return new ExecResult(0, "", "");
        });
        nodeOut = nodeOutput("{\"ts\":\"" + ts + "\",\"status\":\"ok\",\"durationSec\":9,\"sizeBytes\":5}",
                "[{\"ts\":\"" + ts + "\",\"sizeBytes\":5,\"commit\":\"c9\",\"reason\":\"upgrade\",\"mode\":\"app-stop\","
                        + "\"imageRefs\":{\"app\":\"ghcr.io/x/app:1.0\",\"db\":\"postgres:16\"},\"complete\":1}]",
                CRONTAB);
        java.util.concurrent.atomic.AtomicReference<String> got = new java.util.concurrent.atomic.AtomicReference<>();

        Job.Snapshot s = finished(jobs.start("nadogradnja alfa", "ana",
                job -> got.set(status.runForUpgrade(edge, job, "alfa"))));

        assertEquals("ok", s.status(), s.log());
        assertEquals(ts, got.get());
        assertTrue(edge.commands().contains(upgradeRun), edge.commands().toString());
        status.sync("alfa");
        BackupStatusService.Snapshot snap = status.snapshots("alfa").getFirst();
        assertEquals("upgrade", snap.reason());
        assertEquals(Map.of("app", "ghcr.io/x/app:1.0", "db", "postgres:16"), snap.images());
        assertTrue(BackupStatusService.readCommand(List.of("alfa")).contains("imageRefs"));
        // stari manifesti nemaju imageRefs: prazna mapa, ne null
        nodeOut = nodeOutput("{\"ts\":\"" + ts + "\",\"status\":\"ok\",\"durationSec\":9,\"sizeBytes\":5}",
                "[" + snap(ts, 5, "c9") + "]", CRONTAB);
        status.sync("alfa");
        assertEquals(Map.of(), status.snapshots("alfa").getFirst().images());
    }

    /** Snimka prije premještanja: full-stop, servis ostaje zaustavljen, mimo oznake vraćanja, povod move. */
    @Test
    void moveBackupLeavesServiceStopped() throws Exception {
        String last = "/backups/alfa/last.json";
        String moveRun = "docker exec -e SPAAS_MODE=full-stop -e SPAAS_IGNORE_RESTORE_MARKER=1 -e SPAAS_LEAVE_STOPPED=1"
                + " -e SPAAS_REASON=move spaas-node /etc/spaas/backup/alfa.sh";
        edge.when(c -> c.equals(moveRun), () -> {
            edge.seed(last, bytes("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"failed\",\"durationSec\":2,"
                    + "\"sizeBytes\":0,\"error\":\"disk pun\"}"));
            return new ExecResult(1, "", "");
        });
        Job.Snapshot s = finished(jobs.start("premještanje alfa", "ana",
                job -> status.runForMove(edge, job, "alfa")));
        assertEquals("failed", s.status());
        assertTrue(s.log().contains("disk pun"), s.log());
        assertTrue(edge.commands().contains(moveRun), edge.commands().toString());
    }

    @Test
    void manualRunRejectsUnknownOrUnmanagedService() {
        assertThrows(net.slavus.spaas.change.ServiceNotFoundException.class, () -> status.run("nema", "ana"));
        assertThrows(IllegalArgumentException.class, () -> status.run("legacy", "ana"));
    }

    private Job.Snapshot finished(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job.snapshot();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
