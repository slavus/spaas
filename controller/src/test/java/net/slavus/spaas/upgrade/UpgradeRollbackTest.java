package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreRollback;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.CommitTrailers;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.sqlite.SQLiteDataSource;

/** „Vrati na stanje prije“ ({@link UpgradeRollback}): provjere, kasniji commitovi, načini kept-dir i restore. */
class UpgradeRollbackTest {

    static final String APP = """
            name: app
            node: edge
            """;
    static final String COMPOSE_15 = """
            services:
              app:
                image: ghcr.io/owner/app:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                depends_on: [db]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
              db:
                image: postgres:15-alpine
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                labels:
                  spaas.backup: postgres
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
            """;
    static final String COMPOSE_16 = COMPOSE_15.replace("postgres:15-alpine", "postgres:16-alpine");
    static final String CMD = "docker compose -f /services/app/compose.yml --project-name app";
    static final String COMPOSE_PATH = "/services/app/compose.yml";
    static final String BACKUP_TS = "2026-11-10T09:00:00Z";
    static final String SAFETY_TS = "2026-11-10T12:00:00Z";
    static final String CUR_INODE = "64769:100";
    static final String OLD_INODE = "64769:200";
    static final String STOP = RegistryPull.bounded(Duration.ofMinutes(10), CMD + " stop");
    static final String UP = RegistryPull.bounded(Duration.ofMinutes(10), CMD + " up -d");
    static final String UP_BACK = RegistryPull.bounded(Duration.ofMinutes(10), CMD + " up -d --pull never");

    @TempDir Path tmp;
    UpgradeTestRepo repo;
    SQLiteDataSource ds;
    RecordingExecutor node;
    JobService jobs;
    final NodeOps nodeOps = new NodeOps();
    final ServiceBusy busy = new ServiceBusy();
    BackupStatusService backups;
    RestoreService restore;
    KeptDirs kept;
    volatile boolean unhealthyAfterSwap;
    volatile String preflightOut = CUR_INODE + " " + OLD_INODE;
    String outOfSync;
    /** Veze s nodeom koje je povratak otvorio i što vraćaju (testovi prekida SSH-a). */
    final java.util.concurrent.atomic.AtomicInteger opened = new java.util.concurrent.atomic.AtomicInteger();
    java.util.function.Supplier<net.slavus.spaas.node.NodeExecutor> connect = () -> node;

    @BeforeEach
    void setUp() throws Exception {
        repo = new UpgradeTestRepo(tmp, Map.of(
                "services/app/app.yml", APP,
                "services/app/compose.yml", COMPOSE_15,
                "services/other/app.yml", "name: other\nnode: edge\n",
                "services/other/compose.yml", "services:\n  web:\n    image: nginx:1.25\n",
                "nodes/n2.yml", "name: n2\naddress: 127.0.0.2\nhostKey: SHA256:y\n"));
        ds = TestDb.create(tmp.resolve("t.db"));
        node = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> c.contains("echo \"$(stat -c %d:%i"), () -> new ExecResult(0, preflightOut + "\n", ""))
                .when(c -> c.contains("ps --format json"), () -> new ExecResult(0, ps(), ""));
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        backups = mock(BackupStatusService.class);
        when(backups.snapshots("app")).thenReturn(List.of(
                new BackupStatusService.Snapshot("2026-11-10T11:00:00Z", "ok", 7L, 3L, "x", "local", false, "manual",
                        "service"),
                new BackupStatusService.Snapshot(BACKUP_TS, "ok", 7L, 3L, "x", "local", false, "upgrade",
                        "service")));
        when(backups.runSafety(any(), any(), eq("app"), eq("full-stop"))).thenReturn(SAFETY_TS);
        restore = mock(RestoreService.class);
        when(restore.start(anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyString(),
                any(RestoreRollback.class))).thenReturn("restore-job");
        when(restore.plan(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(new RestorePlan(
                "app", "20261110T090000Z", "all", "inplace", "edge", "edge", "app", null,
                List.of("Priprema lokalne snimke"), List.of("Image baze db u snimci (postgres:15-alpine) razlikuje se")));
        kept = new KeptDirs(ds, repo.store, n -> node, nodeOps, busy);
    }

    /** Postgres na nodeu: nakon zamjene direktorija i s composeom roditelja može biti nezdrav. */
    private String ps() {
        String onNode = new String(node.read(COMPOSE_PATH).orElse(new byte[0]), StandardCharsets.UTF_8);
        boolean down = unhealthyAfterSwap && onNode.contains("postgres:15");
        return "{\"Service\":\"app\",\"State\":\"running\",\"Health\":\"\"}\n"
                + "{\"Service\":\"db\",\"State\":\"" + (down ? "exited" : "running") + "\",\"Health\":\"\"}\n";
    }

    /** Dešifriranje .env.age iz povijesti (trenutni i umirovljeni ključevi). */
    java.util.function.UnaryOperator<byte[]> envDecrypt =
            c -> new JaggedAgeCrypto().decryptAny(c, List.of(repo.age.identity()));

    private UpgradeRollback service() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        ChangeService changes = new ChangeService(repo.store, n -> node, new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        }, new JaggedAgeCrypto(), repo.age::identity, deployer, new CaddyApplier(), new ApplyState(ds), null, busy,
                nodeOps);
        UpgradeRollback s = new UpgradeRollback(repo.store, n -> {
                    opened.incrementAndGet();
                    return connect.get();
                }, jobs, nodeOps, busy, backups, restore, changes,
                kept, new PostgresMajorUpgrade(kept, deployer, java.time.Clock.systemUTC(), 2, Duration.ZERO),
                svc -> Optional.ofNullable(outOfSync), deployer, java.time.Clock.systemUTC(), envDecrypt);
        s.reconnectDelays = List.of(Duration.ZERO, Duration.ZERO);
        return s;
    }

    /** Commit na remote (i lokalno) s trailerima, kao posao nadogradnje. */
    private String commit(Map<String, String> files, String message, Map<String, String> trailers) {
        repo.store.fetchAndFastForward();
        Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
        files.forEach((k, v) -> writes.put(k, bytes(v)));
        return CommitPush.run(CommitSource.GUI, repo.store, repo.store.head(), writes, Set.of(), message, "ana",
                trailers);
    }

    /** Nadogradnja Postgresa 15 na 16 sa snimkom prije. */
    private String pgMajorCommit() {
        String id = commit(Map.of("services/app/compose.yml", COMPOSE_16), "app: db 15-alpine na 16-alpine",
                Map.of(CommitTrailers.BACKUP, BACKUP_TS, CommitTrailers.UPGRADE,
                        CommitTrailers.upgradeValue("db", "15-alpine", "16-alpine", true)));
        node.seed(COMPOSE_PATH, bytes(COMPOSE_16));
        return id;
    }

    /**
     * Trenutak čuvanog direktorija, jednom po testu (JUnit stvara novu instancu za svaki test). Oznaka ima sekunde:
     * računata pri svakom pozivu, pod opterećenjem bi se između upisa i usporedbe (npr. stub {@code eq(keptPath())})
     * prešla granica sekunde i putanje se ne bi poklopile.
     */
    private final Instant keptAt = Instant.now().minusSeconds(120);

    private String keptPath() {
        return "/services/app/_old/db.15-" + KeptDirs.ts(keptAt);
    }

    private Job await(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job;
    }

    private static String code(ValidationException e) {
        return e.violations().getFirst().code();
    }

    private static int index(List<String> cmds, java.util.function.Predicate<String> p, int from) {
        for (int i = Math.max(0, from); i < cmds.size(); i++) {
            if (p.test(cmds.get(i))) return i;
        }
        return -1;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    // ---- način restore ----

    @Test
    void restoreMethodUsesLinkedSnapshot() {
        String id = commit(Map.of("services/app/compose.yml", COMPOSE_15.replace("app:1.0", "app:1.1")),
                "app: app 1.0 na 1.1", Map.of(CommitTrailers.BACKUP, BACKUP_TS, CommitTrailers.UPGRADE,
                        CommitTrailers.upgradeValue("app", "1.0", "1.1", false)));

        RollbackPlan plan = service().plan(id.substring(0, 10));
        assertEquals(RollbackPlan.RESTORE, plan.method());
        assertEquals(BACKUP_TS, plan.snapshotTs());
        assertEquals(id, plan.commit());
        assertEquals("app", plan.service());
        // image baze se ne mijenja: upozorenje RestoreServicea ostaje
        assertTrue(plan.warnings().stream().anyMatch(w -> w.startsWith("Image baze ")), plan.warnings().toString());

        assertEquals("restore-job", service().start(id, "app", "ana"));
        ArgumentCaptor<RestoreRollback> rb = ArgumentCaptor.forClass(RestoreRollback.class);
        verify(restore).start(eq("app"), eq(BACKUP_TS), eq("all"), eq("inplace"), eq(null), eq("app"), eq("ana"),
                rb.capture());
        assertEquals("app: vraćeno na stanje prije " + id.substring(0, 7), rb.getValue().message());
        assertEquals("edge", rb.getValue().expectedNode());
        assertNull(rb.getValue().layout(), "ista glavna verzija Postgresa: bez zamjene direktorija");
        // posao ponovno provjerava compose nakon zauzimanja; commit nosi oznaku povratka
        assertEquals(COMPOSE_15.replace("app:1.0", "app:1.1"), text(rb.getValue().expectedCompose()));
        assertNotNull(CommitTrailers.rollbackTs(rb.getValue().trailers()));
    }

    @Test
    void keptDirExpiredFallsBackToRestore() {
        String id = pgMajorCommit();
        kept.keep("app", "edge", keptPath(), PostgresMajorUpgrade.REASON, kept.today().minusDays(1), OLD_INODE);

        RollbackPlan plan = service().plan(id);
        assertEquals(RollbackPlan.RESTORE, plan.method());
        assertTrue(plan.steps().getFirst().contains("_old/db.16-rollback-"), plan.steps().toString());
        // dump se ne vraća u trenutni image: upozorenje RestoreServicea o tome se ne prikazuje
        assertTrue(plan.warnings().stream().noneMatch(w -> w.startsWith("Image baze ")), plan.warnings().toString());

        service().start(id, "app", "ana");
        ArgumentCaptor<RestoreRollback> rb = ArgumentCaptor.forClass(RestoreRollback.class);
        verify(restore).start(eq("app"), eq(BACKUP_TS), eq("all"), eq("inplace"), eq(null), eq("app"), eq("ana"),
                rb.capture());
        assertNotNull(rb.getValue().layout(), "snimka je stara glavna verzija: zamjena direktorija");

        // bez upisa (obrisan) isto
        kept.forget("edge", keptPath());
        assertEquals(RollbackPlan.RESTORE, service().plan(id).method());
    }

    @Test
    void pgLayoutMovesCurrentDirAsideAndUndoesOnFailure() {
        String id = pgMajorCommit();
        service().start(id, "app", "ana");
        ArgumentCaptor<RestoreRollback> rb = ArgumentCaptor.forClass(RestoreRollback.class);
        verify(restore).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyString(),
                rb.capture());
        RestoreRollback.DataLayout layout = rb.getValue().layout();
        preflightOut = CUR_INODE;
        Job job = await(jobs.start("t", "ana", j -> layout.prepare(node, j, bytes(COMPOSE_15))));
        assertEquals(Job.OK, job.status(), job.snapshot().log());

        List<String> cmds = node.commands();
        int mv = index(cmds, c -> c.contains("rn /services/app/_data/db /services/app/_old/db.16-rollback-"), 0);
        assertTrue(mv >= 0, cmds.toString());
        assertTrue(cmds.get(mv).contains("mkdir -m 700 -- /services/app/_data/db"), cmds.get(mv));
        assertEquals(COMPOSE_15, text(node.read(COMPOSE_PATH).orElseThrow()), "compose snimke na nodeu");
        KeptDirs.Entry running = kept.list("app").stream().filter(e -> e.path().contains("-rollback-")).findFirst()
                .orElseThrow();
        assertEquals(KeptDirs.RUNNING, running.reason());
        assertEquals(CUR_INODE, running.inode());

        java.util.concurrent.atomic.AtomicBoolean undone = new java.util.concurrent.atomic.AtomicBoolean();
        job = await(jobs.start("t", "ana", j -> undone.set(layout.undo(node, j))));
        assertTrue(undone.get(), job.snapshot().log());
        cmds = node.commands();
        int stop = index(cmds, c -> c.equals(STOP), mv);
        int back = index(cmds, c -> c.contains("rn /services/app/_old/db.16-rollback-"), stop);
        int up = index(cmds, c -> c.equals(UP_BACK), back);
        assertTrue(stop > mv && back > stop && up > back, cmds.toString());
        assertEquals(COMPOSE_16, text(node.read(COMPOSE_PATH).orElseThrow()), "trenutni compose natrag");
        assertTrue(kept.list("app").isEmpty(), kept.list("app").toString());
    }

    @Test
    void pgLayoutRefusesSnapshotWithOtherMajor() {
        String id = pgMajorCommit();
        service().start(id, "app", "ana");
        ArgumentCaptor<RestoreRollback> rb = ArgumentCaptor.forClass(RestoreRollback.class);
        verify(restore).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyString(),
                rb.capture());
        Job job = await(jobs.start("t", "ana", j -> rb.getValue().layout().prepare(node, j, bytes(COMPOSE_16))));

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("Snimka nema očekivani Postgres") || job.snapshot().steps().stream()
                .anyMatch(st -> String.valueOf(st.detail()).contains("Snimka nema očekivani Postgres")),
                job.snapshot().toString());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("rn() {")), node.commands().toString());
        assertTrue(node.writes().isEmpty());
    }

    // ---- način kept-dir ----

    @Test
    void keptDirMethodForPgMajor() {
        String id = pgMajorCommit();
        String keptPath = keptPath();
        kept.keep("app", "edge", keptPath, PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);

        RollbackPlan plan = service().plan(id);
        assertEquals(RollbackPlan.KEPT_DIR, plan.method());
        assertTrue(plan.steps().stream().anyMatch(s -> s.contains(keptPath)), plan.steps().toString());

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        verify(restore, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                anyString(), any());
        verify(restore, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                anyString());
        verify(backups).runSafety(any(), any(), eq("app"), eq("full-stop"));
        List<RecordingExecutor.Event> events = node.events();
        int stop = -1;
        int mv1 = -1;
        int mv2 = -1;
        int write = -1;
        int up = -1;
        for (int i = 0; i < events.size(); i++) {
            RecordingExecutor.Event e = events.get(i);
            if (e.isWrite()) {
                if (write < 0 && mv2 > 0 && e.path().equals(COMPOSE_PATH)) write = i;
                continue;
            }
            String c = e.command();
            if (stop < 0 && c.equals(STOP)) stop = i;
            if (mv1 < 0 && c.contains("rn /services/app/_data/db /services/app/_old/db.16-rollback-")) mv1 = i;
            if (mv2 < 0 && c.contains("rn " + keptPath + " /services/app/_data/db")) mv2 = i;
            if (up < 0 && write > 0 && c.equals(UP_BACK)) up = i;
        }
        assertTrue(stop >= 0 && mv1 > stop && mv2 > mv1 && write > mv2 && up > write, node.commands().toString());
        assertEquals(COMPOSE_15, text(events.get(write).content()), "compose roditelja");

        CommitInfo head = repo.remote().log(1, null).getFirst();
        assertEquals("app: vraćeno na stanje prije " + id.substring(0, 7), head.message().lines().findFirst()
                .orElseThrow());
        assertEquals(SAFETY_TS, head.backupTs());
        assertEquals(COMPOSE_15, text(repo.remote().read("services/app/compose.yml").orElseThrow()));
        // stari direktorij je opet u _data; trenutni se čuva 7 dana
        assertTrue(kept.find("edge", keptPath).isEmpty());
        KeptDirs.Entry aside = kept.list("app").getFirst();
        assertTrue(aside.path().startsWith("/services/app/_old/db.16-rollback-"), aside.path());
        assertEquals(UpgradeRollback.REASON, aside.reason());
        assertEquals(kept.today().plusDays(7), aside.until());
        assertEquals(CUR_INODE, aside.inode());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void keptDirFailureMovesDirectoriesBack() {
        String id = pgMajorCommit();
        String keptPath = keptPath();
        kept.keep("app", "edge", keptPath, PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);
        unhealthyAfterSwap = true;
        String before = repo.remote().head();

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int mv2 = index(cmds, c -> c.contains("rn " + keptPath + " /services/app/_data/db"), 0);
        int undo = index(cmds, c -> c.contains("rn /services/app/_old/db.16-rollback-"), mv2);
        int up = index(cmds, c -> c.equals(UP_BACK), undo);
        assertTrue(mv2 >= 0 && undo > mv2 && up > undo, cmds.toString());
        assertTrue(cmds.get(undo).contains("rn /services/app/_data/db " + keptPath), cmds.get(undo));
        assertEquals(COMPOSE_16, text(node.read(COMPOSE_PATH).orElseThrow()), "trenutni compose natrag");
        assertEquals(before, repo.remote().head(), "nema commita");
        // upisi kao prije posla
        KeptDirs.Entry e = kept.find("edge", keptPath).orElseThrow();
        assertEquals(PostgresMajorUpgrade.REASON, e.reason());
        assertEquals(1, kept.list("app").size(), kept.list("app").toString());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void keptDirWithOtherInodeTouchesNothing() {
        String id = pgMajorCommit();
        kept.keep("app", "edge", keptPath(), PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);
        preflightOut = CUR_INODE + " 64769:999";

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertTrue(node.commands().stream().noneMatch(c -> c.equals(STOP) || c.contains("rn() {")),
                node.commands().toString());
        verify(backups, never()).runSafety(any(), any(), anyString(), anyString());
    }

    @Test
    void failedSwapLeavesRecordAndKeepsServiceBusy() {
        String id = pgMajorCommit();
        String keptPath = keptPath();
        kept.keep("app", "edge", keptPath, PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);
        node.when(c -> c.contains("rn " + keptPath + " /services/app/_data/db"),
                () -> new ExecResult(1, "", "rename: Device or resource busy"));
        node.when(c -> c.contains("trenutni direktorij nije u _old"), () -> new ExecResult(7, "", "nije u _old"));

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertEquals(KeptDirs.RUNNING, kept.find("edge", keptPath).orElseThrow().reason());
        assertTrue(busy.reason("app").isPresent(), "nedovršen povratak drži servis zauzetim");
        assertFalse(kept.attention("app").isEmpty());
    }

    // ---- provjere ----

    @Test
    void rollbackRefusedAfterMove() {
        String id = pgMajorCommit();
        commit(Map.of("services/app/app.yml", APP.replace("node: edge", "node: n2")), "app: premješten na n2",
                Map.of());

        ValidationException e = assertThrows(ValidationException.class, () -> service().plan(id));
        assertEquals("ROLLBACK_NODE_CHANGED", code(e));
        e = assertThrows(ValidationException.class, () -> service().start(id, "app", "ana"));
        assertEquals("ROLLBACK_NODE_CHANGED", code(e));
        verify(restore, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                anyString(), any());
    }

    @Test
    void rollbackKeepsCurrentLabelsAndAdmins() {
        // prije nadogradnje servis je imao tim i vlasnika koji su poslije uklonjeni: povratak ih ne vraća
        commit(Map.of("services/app/app.yml", APP + "labels:\n  tim: stari\nadmins:\n- mallory\n"), "app: tim",
                Map.of());
        String id = pgMajorCommit();
        commit(Map.of("services/app/app.yml", APP), "app: bez tima", Map.of());
        String keptPath = keptPath();
        kept.keep("app", "edge", keptPath, PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        String app = text(repo.remote().read("services/app/app.yml").orElseThrow());
        assertFalse(app.contains("tim") || app.contains("mallory"), app);
    }

    @Test
    void rollbackKeepsCurrentL4AndHostPort() {
        // prije nadogradnje servis je imao javni L4 port; poslije je uklonjen: povratak ga ne otvara ponovno
        commit(Map.of("services/app/app.yml", APP + "hostPort: 18080\nl4:\n- {port: 5433, protocol: tcp,"
                + " container: app, containerPort: 5432, tls: none}\n"), "app: l4", Map.of());
        String id = pgMajorCommit();
        commit(Map.of("services/app/app.yml", APP), "app: bez l4", Map.of());
        String keptPath = keptPath();
        kept.keep("app", "edge", keptPath, PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        String app = text(repo.remote().read("services/app/app.yml").orElseThrow());
        assertFalse(app.contains("l4") || app.contains("5433") || app.contains("hostPort"), app);
    }

    @Test
    void laterCommitsListedBeforeConfirm() {
        String id = pgMajorCommit();
        String later = commit(Map.of("services/app/compose.yml", COMPOSE_16.replace("app:1.0", "app:1.1")),
                "app: app 1.0 na 1.1", Map.of());
        commit(Map.of("services/other/compose.yml", "services:\n  web:\n    image: nginx:1.27\n"), "other: nginx",
                Map.of());

        RollbackPlan plan = service().plan(id);

        assertEquals(List.of(later), plan.laterCommits().stream().map(CommitInfo::id).toList());
        assertTrue(plan.warnings().stream().anyMatch(w -> w.contains("1 kasniji commit")), plan.warnings().toString());
    }

    @Test
    void noBackupTrailerRefused() {
        String id = commit(Map.of("services/app/compose.yml", COMPOSE_16), "app: ručna izmjena", Map.of());

        ValidationException e = assertThrows(ValidationException.class, () -> service().plan(id));
        assertEquals("ROLLBACK_NO_BACKUP", code(e));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> service().plan("0000000"));
        assertThrows(IllegalArgumentException.class, () -> service().plan("../x"));
    }

    @Test
    void missingSnapshotRefused() {
        String id = pgMajorCommit();
        when(backups.snapshots("app")).thenReturn(List.of(new BackupStatusService.Snapshot(BACKUP_TS, "failed", 0L,
                1L, "x", "local", false, "upgrade", "service")));

        ValidationException e = assertThrows(ValidationException.class, () -> service().plan(id));
        assertEquals("ROLLBACK_SNAPSHOT_MISSING", code(e));
    }

    @Test
    void confirmNameRequired() {
        String id = pgMajorCommit();

        ValidationException e = assertThrows(ValidationException.class, () -> service().start(id, "krivo", "ana"));
        assertEquals("CONFIRM_MISMATCH", code(e));
        e = assertThrows(ValidationException.class, () -> service().start(id, null, "ana"));
        assertEquals("CONFIRM_MISMATCH", code(e));
        verify(restore, never()).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                anyString(), any());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void outOfSyncServiceRefused() {
        String id = pgMajorCommit();
        outOfSync = "Servis app ima drift";

        ValidationException e = assertThrows(ValidationException.class, () -> service().start(id, "app", "ana"));
        assertEquals("SERVICE_NOT_IN_SYNC", code(e));
        assertTrue(service().plan(id).warnings().stream().anyMatch(w -> w.contains("drift")));
    }

    @Test
    void busyServiceRefused() {
        String id = pgMajorCommit();
        kept.keep("app", "edge", keptPath(), PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);
        busy.claim("app", "nadogradnja u tijeku");

        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> service().start(id, "app", "ana"));
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    // ---- fix round 1 ----

    private String keptSetup() {
        String id = pgMajorCommit();
        kept.keep("app", "edge", keptPath(), PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);
        return id;
    }

    @Test
    void recordsWrittenBeforeStop() {
        String id = keptSetup();
        java.util.concurrent.atomic.AtomicBoolean recordedAtStop = new java.util.concurrent.atomic.AtomicBoolean();
        node.when(c -> c.equals(STOP) && !recordedAtStop.get(), () -> {
            recordedAtStop.set(kept.list("app").stream().filter(e -> KeptDirs.RUNNING.equals(e.reason())).count() == 2);
            return new ExecResult(0, "", "");
        });

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(recordedAtStop.get(), "oba trajna upisa prije zaustavljanja");
    }

    @Test
    void secondRecordFailureRemovesFirstAndTouchesNothing() {
        String id = keptSetup();
        KeptDirs real = kept;
        kept = org.mockito.Mockito.spy(real);
        org.mockito.Mockito.doThrow(new IllegalStateException("baza zaključana")).when(kept).keep(eq("app"),
                eq("edge"), eq(keptPath()), eq(KeptDirs.RUNNING), any(), any(), eq(KeptDirs.ROLE_OLD), any());

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertTrue(real.list("app").stream().noneMatch(e -> KeptDirs.RUNNING.equals(e.reason())),
                real.list("app").toString());
        assertTrue(node.commands().stream().noneMatch(c -> c.equals(STOP) || c.contains("rn /services")),
                node.commands().toString());
        assertTrue(busy.reason("app").isEmpty(), "bez nedovršenih upisa servis se pušta");
    }

    @Test
    void missingOldImageTouchesNothing() {
        String id = keptSetup();
        node.when(c -> c.equals("docker image inspect -f '{{.Id}}' postgres:15-alpine"),
                () -> new ExecResult(1, "", "No such image"));

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().steps().stream().anyMatch(st -> String.valueOf(st.detail()).contains(
                "postgres:15-alpine")), job.snapshot().steps().toString());
        assertTrue(node.commands().stream().noneMatch(c -> c.equals(STOP) || c.contains("rn /services")));
        verify(backups, never()).runSafety(any(), any(), anyString(), anyString());
    }

    @Test
    void sshDropMidKeptDirUndoesOverFreshConnection() {
        String id = keptSetup();
        java.util.concurrent.atomic.AtomicBoolean dropped = new java.util.concurrent.atomic.AtomicBoolean();
        node.when(c -> c.equals(UP_BACK) && !dropped.getAndSet(true), () -> {
            throw new IllegalStateException("SSH veza prekinuta");
        });

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertTrue(opened.get() >= 2, "povratak otvara novu vezu: " + opened.get());
        List<String> cmds = node.commands();
        int undo = index(cmds, c -> c.contains("rn /services/app/_old/db.16-rollback-"), 0);
        assertTrue(undo >= 0 && index(cmds, c -> c.equals(UP_BACK), undo) > undo, cmds.toString());
        assertEquals(COMPOSE_16, text(node.read(COMPOSE_PATH).orElseThrow()));
        assertEquals(PostgresMajorUpgrade.REASON, kept.find("edge", keptPath()).orElseThrow().reason());
        assertEquals(1, kept.list("app").size(), kept.list("app").toString());
    }

    @Test
    void keptDirApplyFailureAfterCommitKeepsDataAndFinishesRecords() {
        String id = keptSetup();
        node.when(c -> c.contains(" up -d --remove-orphans"), () -> new ExecResult(1, "", "docker ne odgovara"));
        String before = repo.remote().head();

        Job job = await(service().start(id, "app", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertFalse(before.equals(repo.remote().head()), "commit postoji");
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("rn /services/app/_old/db.16-rollback-")),
                "podaci se nakon commita ne vraćaju");
        assertTrue(kept.find("edge", keptPath()).isEmpty());
        assertEquals(UpgradeRollback.REASON, kept.list("app").getFirst().reason());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void reconcileFinishesRollbackCommittedBeforeCrash() {
        String id = keptSetup();
        String ts = "20261110-120000";
        String aside = "/services/app/_old/db.16-rollback-" + ts;
        List<String> settled = List.of(CUR_INODE, OLD_INODE);
        kept.keep("app", "edge", aside, KeptDirs.RUNNING, KeptDirs.NEVER, CUR_INODE, KeptDirs.ROLE_CURRENT, settled);
        kept.keep("app", "edge", keptPath(), KeptDirs.RUNNING, KeptDirs.NEVER, OLD_INODE, KeptDirs.ROLE_OLD, settled);
        assertTrue(kept.guard("app"));
        UpgradeRollback s = service();
        // bez commita s oznakom ništa se ne dira
        assertEquals(0, s.reconcile());
        commit(Map.of("services/app/compose.yml", COMPOSE_15), "app: vraćeno na stanje prije " + id.substring(0, 7),
                Map.of(CommitTrailers.ROLLBACK, ts));

        assertEquals(1, s.reconcile());

        assertTrue(kept.find("edge", keptPath()).isEmpty());
        KeptDirs.Entry e = kept.find("edge", aside).orElseThrow();
        assertEquals(UpgradeRollback.REASON, e.reason());
        assertEquals(kept.today().plusDays(7), e.until());
        assertTrue(busy.reason("app").isEmpty(), "čuvar pušta servis");
    }

    @Test
    void pgLayoutUndoWithDeadFirstConnection() {
        String id = pgMajorCommit();
        service().start(id, "app", "ana");
        ArgumentCaptor<RestoreRollback> rb = ArgumentCaptor.forClass(RestoreRollback.class);
        verify(restore).start(anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyString(),
                rb.capture());
        RestoreRollback.DataLayout layout = rb.getValue().layout();
        preflightOut = CUR_INODE;
        assertEquals(Job.OK, await(jobs.start("t", "ana", j -> layout.prepare(node, j, bytes(COMPOSE_15)))).status());
        RecordingExecutor dead = new RecordingExecutor().when(c -> true, () -> {
            throw new IllegalStateException("SSH veza prekinuta");
        });
        int before = opened.get();

        java.util.concurrent.atomic.AtomicBoolean undone = new java.util.concurrent.atomic.AtomicBoolean();
        Job job = await(jobs.start("t", "ana", j -> undone.set(layout.undo(dead, j))));

        assertTrue(undone.get(), job.snapshot().log());
        assertTrue(opened.get() > before, "nova veza");
        assertEquals(COMPOSE_16, text(node.read(COMPOSE_PATH).orElseThrow()));
        assertTrue(kept.list("app").isEmpty(), kept.list("app").toString());
    }

    @Test
    void parentThatFailsTodaysRulesIsRefused() {
        // stanje prije pg-major commita nema ograničenja resursa: kept-dir bi ga commitao, pa se odbija prije promjena
        commit(Map.of("services/app/compose.yml", COMPOSE_15.replace("    deploy:\n      resources:\n"
                + "        limits: {cpus: \"1\", memory: 256M}\n", "")), "app: ručno", Map.of());
        String id = commit(Map.of("services/app/compose.yml", COMPOSE_16), "app: db 15-alpine na 16-alpine",
                Map.of(CommitTrailers.BACKUP, BACKUP_TS, CommitTrailers.UPGRADE,
                        CommitTrailers.upgradeValue("db", "15-alpine", "16-alpine", true)));
        node.seed(COMPOSE_PATH, bytes(COMPOSE_16));
        kept.keep("app", "edge", keptPath(), PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);

        ValidationException e = assertThrows(ValidationException.class, () -> service().plan(id));
        assertEquals("ROLLBACK_UNSUPPORTED", code(e));
        assertTrue(e.violations().getFirst().message().contains("limits") || e.violations().getFirst().message()
                .contains("resources"), e.violations().getFirst().message());
    }

    @Test
    void rollbackAfterRotationReencryptsEnv() {
        // .env prije nadogradnje šifriran starim ključem; rotacija ga ponovno šifrira (isti sadržaj, drugi šifrat)
        JaggedAgeCrypto crypto = new JaggedAgeCrypto();
        repo.store.fetchAndFastForward();
        CommitPush.run(CommitSource.GUI, repo.store, repo.store.head(), Map.of("services/app/.env.age",
                crypto.encrypt(bytes("A=1\n"), List.of(repo.age.recipient()))), Set.of(), "app: env", "ana");
        String id = pgMajorCommit();
        net.slavus.spaas.secrets.AgeKeys.KeyPair rotated = net.slavus.spaas.secrets.AgeKeys.generate();
        CommitPush.run(CommitSource.JOB, repo.store, repo.store.head(), Map.of(
                "cluster/recipients.txt", bytes(rotated.recipient() + "\n"),
                "services/app/.env.age", crypto.encrypt(bytes("A=1\n"), List.of(rotated.recipient()))), Set.of(),
                "tajne: rotacija ključa klastera", "ana");
        envDecrypt = c -> crypto.decryptAny(c, List.of(rotated.identity(), repo.age.identity()));
        kept.keep("app", "edge", keptPath(), PostgresMajorUpgrade.REASON, kept.today().plusDays(7), OLD_INODE);

        RollbackPlan plan = service().plan(id);
        assertEquals(RollbackPlan.KEPT_DIR, plan.method());
        assertTrue(plan.warnings().stream().noneMatch(w -> w.startsWith(".env se od tada promijenio")),
                "rotacija ne mijenja sadržaj .env-a: " + plan.warnings());

        // stvarna promjena sadržaja i dalje se vidi
        CommitPush.run(CommitSource.GUI, repo.store, repo.store.head(), Map.of("services/app/.env.age",
                crypto.encrypt(bytes("A=2\n"), List.of(rotated.recipient()))), Set.of(), "app: env", "ana");
        assertTrue(service().plan(id).warnings().stream().anyMatch(w -> w.startsWith(".env se od tada promijenio")));

        // vraćanje snimke (način restore): .env iz snimke dešifrira i umirovljeni ključ, a sprema se za trenutne
        // primatelje kroz ChangeService (RestoreServiceTest.snapshotEnvFromBeforeRotationIsReencrypted)
    }
}
