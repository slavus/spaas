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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.ShellCommands;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.sqlite.SQLiteDataSource;

/** Posao nadogradnje kontejnera ({@link UpgradeService}): koraci, povratak, brave, provjere. */
class UpgradeServiceTest {

    static final String APP = """
            name: app
            node: edge
            domain: app.test.local
            expose:
              container: app
              port: 8080
            """;
    static final String COMPOSE = """
            services:
              app:
                image: ghcr.io/owner/app:1.0  # aplikacija
                depends_on: [db]
              db:
                # baza
                image: postgres:16-alpine
                volumes: ["./_data/db:/var/lib/postgresql/data"]
            """;
    static final String LEGACY = """
            name: legacy
            node: edge
            adoption:
              state: unmanaged
              sourceDir: /opt/legacy
              project: legacy
            """;
    static final String CMD = "docker compose -f /services/app/compose.yml --project-name app";
    static final String COMPOSE_PATH = "/services/app/compose.yml";
    static final String SCRIPT = "docker exec -e SPAAS_REASON=upgrade spaas-node /etc/spaas/backup/app.sh";
    static final String BACKUP_TS = "2026-11-10T09:00:00Z";
    static final String PASSWORD = "Registry-Tajna-77";

    @TempDir Path tmp;
    UpgradeTestRepo repo;
    SQLiteDataSource ds;
    RecordingExecutor node;
    JobService jobs;
    final NodeOps nodeOps = new NodeOps();
    final ServiceBusy busy = new ServiceBusy();
    BackupStatusService backups;
    BackupInstaller installer;
    RestoreService restore;
    RegistryCredentials credentials;
    UpgradeRuns runs;
    volatile boolean newUnhealthy;
    volatile boolean oldUnhealthy;
    volatile boolean scriptThrows;
    final AtomicReference<Runnable> onPull = new AtomicReference<>(() -> {});

    @BeforeEach
    void setUp() throws Exception {
        repo = new UpgradeTestRepo(tmp, Map.of(
                "services/app/app.yml", APP,
                "services/app/compose.yml", COMPOSE,
                "services/legacy/app.yml", LEGACY,
                "services/legacy/compose.yml", "services:\n  web:\n    image: nginx:1.25\n"));
        ds = TestDb.create(tmp.resolve("t.db"));
        TagCache cache = new TagCache(ds);
        cache.store("ghcr.io/owner/app", new TagList.Ok(List.of("1.0", "1.1", "2.0")), Instant.now());
        cache.store("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine", "16.4-alpine", "17-alpine")),
                Instant.now());
        node = new RecordingExecutor()
                .seed(COMPOSE_PATH, bytes(COMPOSE))
                .when(c -> c.contains("mkdir -m 700"), () -> new ExecResult(0, "/dev/shm/" + lastTempName() + "\n", ""))
                .when(c -> c.contains(" pull app"), () -> {
                    onPull.get().run();
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.contains("ps --format json"), () -> new ExecResult(0, ps(), ""))
                .when(c -> c.equals(SCRIPT), () -> {
                    if (scriptThrows) throw new IllegalStateException("SSH veza prekinuta");
                    node.seed("/backups/app/last.json", bytes("{\"ts\":\"" + BACKUP_TS
                            + "\",\"status\":\"ok\",\"durationSec\":3,\"sizeBytes\":7}"));
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.startsWith("curl "), () -> new ExecResult(0, "200", ""));
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        backups = new BackupStatusService(repo.store, n -> node, ds, new BackupInstallErrors(ds), jobs,
                Instant::now, nodeOps);
        installer = mock(BackupInstaller.class);
        when(installer.errors()).thenReturn(Map.of());
        restore = mock(RestoreService.class);
        credentials = mock(RegistryCredentials.class);
        when(credentials.get(anyString())).thenReturn(Optional.empty());
        runs = new UpgradeRuns(ds);
    }

    /** Ime privremenog direktorija iz zadnje naredbe {@code mkdir -m 700 "$b"/<ime>}. */
    private String lastTempName() {
        String c = node.commands().getLast();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("mkdir -m 700 \"\\$b\"/(spaas-[a-z]+\\.[a-z0-9]+)")
                .matcher(c);
        return m.find() ? m.group(1) : "?";
    }

    /** Stanje kontejnera prema composeu koji je trenutno na nodeu. */
    private String ps() {
        String onNode = new String(node.read(COMPOSE_PATH).orElse(new byte[0]), StandardCharsets.UTF_8);
        boolean upgraded = onNode.contains("app:1.1");
        boolean appDown = upgraded ? newUnhealthy : oldUnhealthy;
        return "{\"Service\":\"app\",\"State\":\"" + (appDown ? "exited" : "running") + "\",\"Health\":\"\"}\n"
                + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"\"}\n";
    }

    private UpgradeService service() {
        return service(backups);
    }

    private UpgradeService service(BackupStatusService b) {
        return new UpgradeService(repo.store, n -> node, jobs, nodeOps, busy, new TagCache(ds), credentials, b,
                installer, restore, runs, new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)),
                1, Duration.ZERO);
    }

    private Job run(boolean backupBefore) {
        String id = service().start("app", "app", "1.1", backupBefore, repo.store.head(), "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job;
    }

    private CommitInfo remoteHead() {
        JGitStore r = repo.remote();
        return r.log(1, null).getFirst();
    }

    private String remoteCompose() {
        return new String(repo.remote().read("services/app/compose.yml").orElseThrow(), StandardCharsets.UTF_8);
    }

    private static int index(List<String> cmds, java.util.function.Predicate<String> p, int from) {
        for (int i = from; i < cmds.size(); i++) {
            if (p.test(cmds.get(i))) return i;
        }
        return -1;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ---- koraci ----

    @Test
    void stepsInOrderWithBackupBefore() {
        Job job = run(true);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        List<String> cmds = node.commands().stream().map(ShellCommands::unwrap).toList();
        int script = index(cmds, c -> c.equals(SCRIPT), 0);
        int marker = index(cmds, c -> c.contains("touch -- /backups/app/.restore-running"), script);
        int pull = index(cmds, c -> c.equals(CMD + " pull app"), marker);
        int upApp = index(cmds, c -> c.equals(CMD + " up -d app"), pull);
        int upAll = index(cmds, c -> c.equals(CMD + " up -d"), upApp);
        int curl = index(cmds, c -> c.startsWith("curl ") && c.contains("app.test.local"), upAll);
        int rmMarker = index(cmds, c -> c.contains("rm -f -- /backups/app/.restore-running"), curl);
        assertTrue(script >= 0 && marker > 0 && pull > 0 && upApp > 0 && upAll > 0 && curl > 0 && rmMarker > 0,
                cmds.toString());

        InOrder order = inOrder(installer);
        order.verify(installer).installService("app");
        order.verify(installer).installAfterApply("app");

        // novi compose na nodeu prije pulla, s komentarima
        RecordingExecutor.Event write = node.writes().stream().filter(e -> e.path().equals(COMPOSE_PATH))
                .findFirst().orElseThrow();
        assertEquals(COMPOSE.replace("app:1.0", "app:1.1"), new String(write.content(), StandardCharsets.UTF_8));

        CommitInfo head = remoteHead();
        assertEquals("app: app 1.0 na 1.1", head.message().lines().findFirst().orElseThrow());
        assertEquals(BACKUP_TS, head.backupTs());
        assertEquals(new CommitInfo.UpgradeInfo("app", "1.0", "1.1", false), head.upgrade());
        assertEquals("ana", head.author());
        assertEquals(net.slavus.spaas.repo.CommitSource.GUI, head.source());
        assertEquals(COMPOSE.replace("app:1.0", "app:1.1"), remoteCompose());
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void noBackupWhenUnchecked() {
        Job job = run(false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("/etc/spaas/backup/app.sh")));
        verify(installer, never()).installService(anyString());
        CommitInfo head = remoteHead();
        assertNull(head.backupTs());
        assertFalse(head.message().contains("Spaas-Backup"), head.message());
        assertNotNull(head.upgrade());
    }

    @Test
    void failedBackupOrScriptInstallChangesNothing() {
        // skripta backupa se ne da instalirati: backup se ni ne pokreće
        when(installer.errors()).thenReturn(Map.of("app", "disk pun"));
        Job job = run(true);
        assertEquals(Job.FAILED, job.status());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("/etc/spaas/backup/app.sh")));
        assertTrue(node.writes().isEmpty());

        // backup ne uspije: servis se pokreće sa starim composeom, ništa se ne mijenja
        when(installer.errors()).thenReturn(Map.of());
        scriptThrows = true;
        node.events().clear();
        String before = repo.store.head();
        job = run(true);
        assertEquals(Job.FAILED, job.status());
        List<String> cmds = node.commands();
        assertTrue(cmds.contains(CMD + " up -d"), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains(" pull ")), cmds.toString());
        assertTrue(node.writes().isEmpty());
        assertEquals(before, repo.remote().head());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    // ---- povratak ----

    @Test
    void failedHealthRollsBackWithoutCommit() {
        String before = repo.store.head();
        newUnhealthy = true;

        Job job = run(true);

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        List<RecordingExecutor.Event> writes = node.writes().stream().filter(e -> e.path().equals(COMPOSE_PATH))
                .toList();
        assertEquals(COMPOSE, new String(writes.getLast().content(), StandardCharsets.UTF_8));
        List<String> cmds = node.commands();
        int lastWrite = node.events().lastIndexOf(writes.getLast());
        List<String> after = node.events().subList(lastWrite, node.events().size()).stream()
                .filter(e -> !e.isWrite()).map(RecordingExecutor.Event::command).toList();
        assertEquals(CMD + " up -d", after.getFirst(), cmds.toString());
        assertEquals(before, repo.remote().head());
        verify(restore, never()).run(any(), anyString(), any());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("rm -f -- /backups/app/.restore-running")));
    }

    @Test
    void oldTagUnhealthyRestoresSnapshot() {
        newUnhealthy = true;
        oldUnhealthy = true;
        RestorePlan plan = new RestorePlan("app", "20261110T090000Z", "all", "inplace", "edge", "edge", "app", null,
                List.of(), List.of());
        when(restore.plan("app", BACKUP_TS, "all", "inplace", null)).thenReturn(plan);

        Job job = run(true);

        verify(restore).plan("app", BACKUP_TS, "all", "inplace", null);
        verify(restore).run(eq(plan), eq("ana"), any(Job.class));
        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
    }

    @Test
    void remoteImageChangeIsConflict() throws Exception {
        onPull.set(() -> {
            JGitStore other = repo.remote();
            other.commit(Map.of("services/app/compose.yml", bytes(COMPOSE.replace("app:1.0", "app:1.0.5"))),
                    Set.of(), "ručno", "marko");
            try {
                other.push();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        Job job = run(true);

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("UPGRADE_CONFLICT"), job.snapshot().log());
        assertEquals(COMPOSE, new String(node.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(remoteCompose().contains("app:1.0.5"));
        assertEquals("ručno", remoteHead().message().lines().findFirst().orElseThrow());
    }

    // ---- brave ----

    @Test
    void holdsNodeOpsAndBusyWholeJob() throws Exception {
        CountDownLatch inPull = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> seen = new ArrayList<>();
        onPull.set(() -> {
            seen.add(nodeOps.busy("edge").orElse(null));
            seen.add(busy.reason("app").orElse(null));
            inPull.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        UpgradeService svc = service();
        String id = svc.start("app", "app", "1.1", false, repo.store.head(), "ana");
        assertTrue(inPull.await(10, TimeUnit.SECONDS));
        assertEquals(Optional.of(id), svc.activeJob("app"));
        assertNotNull(seen.get(0));
        assertEquals(UpgradeService.BUSY_REASON, seen.get(1));
        release.countDown();
        assertTrue(jobs.get(id).orElseThrow().await(Duration.ofSeconds(10)));
        assertTrue(nodeOps.busy("edge").isEmpty());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(svc.activeJob("app").isEmpty());

        // i nakon iznimke (SSH veza prekinuta usred posla)
        onPull.set(() -> {
            throw new IllegalStateException("SSH veza prekinuta");
        });
        Job failed = jobs.get(svc.start("app", "app", "2.0", false, repo.store.head(), "ana")).orElseThrow();
        assertTrue(failed.await(Duration.ofSeconds(10)));
        assertTrue(nodeOps.busy("edge").isEmpty());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void busyServiceAndNodeAreRefused() {
        busy.claim("app", "vraćanje backupa u tijeku");
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class,
                () -> service().start("app", "app", "1.1", true, repo.store.head(), "ana"));
        assertTrue(nodeOps.busy("edge").isEmpty());
        busy.release("app");

        nodeOps.requestWait = Duration.ofMillis(10);
        nodeOps.claim("edge", "restart noda");
        assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> service().start("app", "app", "1.1", true, repo.store.head(), "ana"));
        assertTrue(busy.reason("app").isEmpty());
    }

    // ---- provjere ----

    @Test
    void refusedWhileBackupRunning() {
        BackupStatusService running = spy(backups);
        doReturn(new BackupStatusService.BackupState("running", 40)).when(running).state("app");

        ValidationException e = assertThrows(ValidationException.class,
                () -> service(running).start("app", "app", "1.1", true, repo.store.head(), "ana"));

        assertEquals("BACKUP_RUNNING", e.violations().getFirst().code());
        assertTrue(nodeOps.busy("edge").isEmpty());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(service(running).plan("app", "app", "1.1", true).warnings().stream()
                .anyMatch(v -> v.code().equals("BACKUP_RUNNING")));
    }

    @Test
    void refusedBeforeJob() {
        UpgradeService svc = service();
        String head = repo.store.head();
        assertEquals("SERVICE_UNMANAGED", code(() -> svc.start("legacy", "web", "1.27", true, head, "ana")));
        assertEquals("CONTAINER_UNKNOWN", code(() -> svc.start("app", "nema", "1.1", true, head, "ana")));
        assertEquals("TAG_NOT_OFFERED", code(() -> svc.start("app", "app", "1.11", true, head, "ana")));
        assertEquals("TAG_NOT_OFFERED", code(() -> svc.start("app", "app", "1.0", true, head, "ana")));
        assertEquals("PG_MAJOR_UNSUPPORTED", code(() -> svc.start("app", "db", "17-alpine", true, head, "ana")));
        assertThrows(ConflictException.class, () -> svc.start("app", "app", "1.1", true, "stari", "ana"));
        assertTrue(nodeOps.all().isEmpty());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(node.commands().isEmpty(), node.commands().toString());
    }

    private static String code(Runnable r) {
        return assertThrows(ValidationException.class, r::run).violations().getFirst().code();
    }

    @Test
    void planShowsDiffStepsAndPgMajor() {
        UpgradePlan p = service().plan("app", "app", "1.1", false);
        assertEquals("ghcr.io/owner/app:1.0", p.fromImage());
        assertEquals("ghcr.io/owner/app:1.1", p.toImage());
        assertFalse(p.backupBefore());
        assertTrue(p.composeDiff().contains("+    image: ghcr.io/owner/app:1.1  # aplikacija"), p.composeDiff());
        assertTrue(p.warnings().stream().anyMatch(v -> v.code().equals("NO_BACKUP")));
        assertTrue(p.steps().stream().anyMatch(s -> s.contains("https://app.test.local")));

        UpgradePlan pg = service().plan("app", "db", "17-alpine", false);
        assertTrue(pg.pgMajor());
        assertTrue(pg.backupForced());
        assertTrue(pg.backupBefore());
        assertTrue(node.commands().isEmpty());
    }

    // ---- vjerodajnice ----

    @Test
    void privatePullUsesTempDockerConfigRemovedAfter() {
        when(credentials.get("ghcr.io")).thenReturn(Optional.of(new Creds("ana", PASSWORD)));

        Job job = run(false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        RecordingExecutor.Event cfg = node.writes().stream().filter(e -> e.path().endsWith("/config.json"))
                .findFirst().orElseThrow();
        assertTrue(cfg.path().startsWith("/dev/shm/spaas-registry."), cfg.path());
        assertEquals("600", cfg.mode());
        String dir = cfg.path().substring(0, cfg.path().length() - "/config.json".length());
        String name = dir.substring("/dev/shm/".length());
        assertTrue(node.commands().stream().anyMatch(c -> c.equals("rm -rf -- /dev/shm/" + name + " /tmp/" + name)),
                node.commands().toString());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains(PASSWORD)));
        assertFalse(job.snapshot().log().contains(PASSWORD));
    }

    /** Insecure (HTTP) registry: vjerodajnice ne idu ni u {@code docker pull} (bez config.json). */
    @Test
    void insecureRegistryPullsWithoutCredentials() {
        when(credentials.get("ghcr.io")).thenReturn(Optional.of(new Creds("ana", PASSWORD)));
        when(credentials.insecure("ghcr.io")).thenReturn(true);

        Job job = run(false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(node.writes().stream().noneMatch(e -> e.path().endsWith("/config.json")), node.writes().toString());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("DOCKER_CONFIG")), node.commands().toString());
    }

    // ---- drift i pad kontrolera ----

    @Test
    @Disabled("DriftService preskače zauzete servise tek od Taska 10 (busyServiceSkippedByDriftCheck); test se"
            + " aktivira ondje")
    void driftCheckDuringUpgradeReportsNothing() {}

    @Test
    void interruptedUpgradeBecomesAttention() {
        runs.start("app", "job-1", "app: 1.0 na 1.1");
        assertTrue(runs.attention("app").isEmpty());

        // kontroler pada usred posla; novo pokretanje vidi nedovršen red
        assertEquals(1, new UpgradeRuns(ds).markInterrupted());
        List<String> attention = runs.attention("app");
        assertEquals(1, attention.size());
        assertTrue(attention.getFirst().startsWith("Nadogradnja prekinuta usred posla; provjeri drift i stanje"
                + " kontejnera"), attention.getFirst());
        assertTrue(runs.attention("other").isEmpty());

        // sljedeća nadogradnja servisa zamjenjuje pažnju
        Job job = run(false);
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(runs.attention("app").isEmpty());
    }
}
