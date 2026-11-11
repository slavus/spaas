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
    static final String PULL = RegistryPull.bounded(Duration.ofMinutes(30), CMD + " pull app");
    static final String UP_APP = RegistryPull.bounded(Duration.ofMinutes(10), CMD + " up -d app");
    static final String UP = RegistryPull.bounded(Duration.ofMinutes(10), CMD + " up -d");
    static final String UP_OLD = RegistryPull.bounded(Duration.ofMinutes(10), CMD + " up -d --pull never");
    static final String OLD_ID = "sha256:" + "a".repeat(64);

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
    /** Odgovori provjere flocka backupa redom (prazno: FREE). */
    final java.util.concurrent.ConcurrentLinkedDeque<String> lockStates = new java.util.concurrent.ConcurrentLinkedDeque<>();
    volatile boolean newUnhealthy;
    volatile boolean oldUnhealthy;
    volatile boolean scriptThrows;
    volatile boolean baselineUnhealthy;
    volatile boolean oldImageGone;
    volatile boolean upAppThrows;
    volatile boolean pullFails;
    volatile boolean tagMoved;
    volatile boolean edgeConnectFails;
    volatile boolean upOldFails;
    volatile boolean dbOneShot;
    volatile boolean httpsThrows;
    volatile String httpsBefore = "200";
    volatile String httpsAfter = "200";
    final Set<String> drifted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    net.slavus.spaas.change.ApplyState applyState;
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
        cache.store("ghcr.io/owner/app", new TagList.Ok(List.of("0.9", "1.0", "1.1", "2.0")), Instant.now());
        cache.store("docker.io/library/postgres", new TagList.Ok(List.of("16-alpine", "16.4-alpine", "17-alpine")),
                Instant.now());
        node = new RecordingExecutor()
                .seed(COMPOSE_PATH, bytes(COMPOSE))
                .when(c -> c.contains("flock -n"), () -> new ExecResult(0, (lockStates.isEmpty() ? "FREE" : lockStates.poll()) + "\n", ""))
                .when(c -> c.contains("mkdir -m 700"), () -> new ExecResult(0, "/dev/shm/" + lastTempName() + "\n", ""))
                .when(c -> c.contains(" pull app"), () -> {
                    onPull.get().run();
                    return pullFails ? new ExecResult(1, "", "manifest unknown") : new ExecResult(0, "", "");
                })
                .when(c -> c.contains("ps --format json"), () -> new ExecResult(0, ps(), ""))
                .when(c -> c.contains("ps -a --format json"), () -> new ExecResult(0, dbOneShot
                        ? "{\"Service\":\"db\",\"State\":\"exited\",\"ExitCode\":0}\n" : "", ""))
                .when(c -> upOldFails && c.equals(UP_OLD), () -> new ExecResult(1, "", "docker ne odgovara"))
                .when(c -> c.contains("xargs -r docker inspect"), () -> new ExecResult(0, OLD_ID + "\n", ""))
                .when(c -> tagMoved && c.equals("docker image inspect -f '{{.Id}}' ghcr.io/owner/app:1.0"),
                        () -> new ExecResult(0, "sha256:" + "b".repeat(64) + "\n", ""))
                .when(c -> c.startsWith("docker image inspect"), () -> oldImageGone
                        ? new ExecResult(1, "", "No such image") : new ExecResult(0, OLD_ID + "\n", ""))
                .when(c -> upAppThrows && c.equals(UP_APP), () -> {
                    throw new IllegalStateException("SSH veza prekinuta");
                })
                .when(c -> c.equals(SCRIPT), () -> {
                    if (scriptThrows) throw new IllegalStateException("SSH veza prekinuta");
                    node.seed("/backups/app/last.json", bytes("{\"ts\":\"" + BACKUP_TS
                            + "\",\"status\":\"ok\",\"durationSec\":3,\"sizeBytes\":7}"));
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.startsWith("curl "), () -> {
                    if (httpsThrows && composeWritten()) throw new IllegalStateException("edge ne odgovara");
                    return new ExecResult(0, composeWritten() ? httpsAfter : httpsBefore, "");
                });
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
        applyState = new net.slavus.spaas.change.ApplyState(ds);
    }

    /** Je li posao već zapisao compose na node (nakon toga vrijedi stanje „nakon“). */
    private boolean composeWritten() {
        return node.writes().stream().anyMatch(e -> e.path().equals(COMPOSE_PATH));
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
        boolean appDown = upgraded ? newUnhealthy : composeWritten() ? oldUnhealthy : baselineUnhealthy;
        return "{\"Service\":\"app\",\"State\":\"" + (appDown ? "exited" : "running") + "\",\"Health\":\"\"}\n"
                + (dbOneShot ? "" : "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"\"}\n");
    }

    private UpgradeService service() {
        return service(backups);
    }

    private UpgradeService service(BackupStatusService b) {
        return service(b, repo.store);
    }

    private UpgradeService service(BackupStatusService b, net.slavus.spaas.repo.GitStore git) {
        UpgradeService s = new UpgradeService(git, n -> {
                    if (edgeConnectFails && composeWritten()) {
                        throw new IllegalStateException("SSH povezivanje na edge nije uspjelo");
                    }
                    return node;
                }, jobs, nodeOps, busy, new TagCache(ds), credentials, b,
                installer, restore, runs, applyState, drifted::contains,
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)), 2, Duration.ZERO,
                new PostgresMajorUpgrade(new KeptDirs(ds, git, n -> node, nodeOps, busy),
                        new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)),
                        java.time.Clock.systemUTC(), 2, Duration.ZERO));
        s.reconnectDelays = List.of(Duration.ZERO, Duration.ZERO, Duration.ZERO);
        return s;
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
        int pull = index(cmds, c -> c.equals(PULL), marker);
        int upApp = index(cmds, c -> c.equals(UP_APP), pull);
        int upAll = index(cmds, c -> c.equals(UP), upApp);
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
        assertTrue(cmds.contains(UP_OLD), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains(" pull ")), cmds.toString());
        assertTrue(node.writes().isEmpty());
        assertEquals(before, repo.remote().head());
        assertTrue(nodeOps.busy("edge").isEmpty());
        assertTrue(runs.attention("app").isEmpty(), "ništa nije promijenjeno: bez pažnje");
        // GUI razlikuje posao koji ništa nije promijenio od neuspjelog povratka
        assertEquals(new UpgradeRuns.Last(job.id(), UpgradeRuns.ABORTED), runs.last("app").orElseThrow());

        // backup ne uspije, a ni ponovno pokretanje (nova veza): servis možda stoji, to je neuspjeh s pažnjom
        upOldFails = true;
        job = run(true);
        assertEquals(Job.FAILED, job.status());
        assertFalse(runs.attention("app").isEmpty());
        assertTrue(runs.attention("app").getFirst().startsWith(UpgradeRuns.FAILED_ATTENTION));
        assertEquals(UpgradeRuns.FAILED_KIND, runs.issues("app").getFirst().kind());
        assertEquals("error", runs.issues("app").getFirst().severity());
        assertEquals(new UpgradeRuns.Last(job.id(), UpgradeRuns.FAILED), runs.last("app").orElseThrow());
    }

    @Test
    void oneShotInitContainerIsNotAwaited() {
        dbOneShot = true;

        Job job = run(true);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("Jednokratni kontejneri koji su uspješno završili ne čekaju se: db"),
                job.snapshot().log());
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
        assertTrue(after.contains(UP_OLD), cmds.toString());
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
        // aktivan čim start vrati id (GUI odmah prati posao)
        assertEquals(Optional.of(id), svc.activeJob("app"));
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
        // pregled samo čita veličinu baza (procjena zastoja); ovdje je ne zna, pa procjene nema
        assertTrue(node.commands().stream().allMatch(c -> c.contains("pg_database_size")), node.commands().toString());
        assertNull(pg.downtimeMinutes());
        assertTrue(pg.steps().stream().anyMatch(s -> s.contains("pg_dumpall")), pg.steps().toString());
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

    /**
     * Provjera drifta usred nadogradnje: na nodeu je već novi compose, a commita još nema. Servis je zauzet, pa se
     * drift ne prijavljuje; nakon commita ga nema ni po pravoj usporedbi.
     */
    @Test
    void driftCheckDuringUpgradeReportsNothing() throws Exception {
        node.seed("/services/app/app.yml", bytes(APP)).seed("/services/app/.env", new byte[0]);
        node.when(c -> c.startsWith("sha256sum "), () -> {
            StringBuilder out = new StringBuilder();
            for (String p : node.commands().getLast().substring("sha256sum ".length()).split(" ")) {
                node.read(p).ifPresent(b -> out.append(sha256(b)).append("  ").append(p).append('\n'));
            }
            return new ExecResult(0, out.toString(), "");
        });
        net.slavus.spaas.drift.DriftService drift = new net.slavus.spaas.drift.DriftService(repo.store, n -> node,
                new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                }, ds, new net.slavus.spaas.secrets.JaggedAgeCrypto(), repo.age::identity, new ServiceDeployer(),
                busy, nodeOps);
        assertEquals(List.of(), drift.check(), "prije nadogradnje nema drifta");
        AtomicReference<List<net.slavus.spaas.drift.Drift>> during = new AtomicReference<>();
        AtomicReference<String> composeDuring = new AtomicReference<>();
        onPull.set(() -> {
            composeDuring.set(new String(node.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8));
            // druga dretva, kao zakazana provjera
            Thread t = new Thread(() -> during.set(drift.check()));
            t.start();
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });

        Job job = run(false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(composeDuring.get().contains("app:1.1"), composeDuring.get());
        assertEquals(List.of(), during.get());
        assertEquals(List.of(), drift.list());
        assertEquals(List.of(), drift.check(), "nakon commita git i node se slažu");
    }

    private static String sha256(byte[] b) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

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
        assertEquals(UpgradeRuns.ATTENTION_KIND, runs.issues("app").getFirst().kind());
        assertTrue(runs.attention("other").isEmpty());

        // sljedeća nadogradnja servisa zamjenjuje pažnju
        Job job = run(false);
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(runs.attention("app").isEmpty());
    }

    // ---- fix round 1: povratak bez gubitka podataka ----

    /** Radna kopija s pushom koji se može odbiti ili puknuti nakon što ga je remote primio. */
    final java.util.concurrent.atomic.AtomicBoolean pushRejected = new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicBoolean pushLandsThenThrows =
            new java.util.concurrent.atomic.AtomicBoolean();

    private net.slavus.spaas.repo.GitStore flakyGit() {
        JGitStore store = repo.store;
        return new net.slavus.spaas.repo.GitStore() {
            public String head() { return store.head(); }
            public Optional<byte[]> read(String path) { return store.read(path); }
            public Optional<byte[]> readAt(String commit, String path) { return store.readAt(commit, path); }
            public List<String> list(String dir) { return store.list(dir); }
            public List<String> listTree() { return store.listTree(); }
            public String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
                return store.commit(writes, deletes, message, author);
            }
            public void push() throws net.slavus.spaas.repo.PushRejectedException {
                if (pushRejected.get()) throw new net.slavus.spaas.repo.PushRejectedException("remote odbio push");
                store.push();
                if (pushLandsThenThrows.get()) throw new IllegalStateException("veza prekinuta nakon pusha");
            }
            public net.slavus.spaas.repo.SyncResult fetchAndFastForward() { return store.fetchAndFastForward(); }
            public net.slavus.spaas.repo.SyncResult resetToRemote() { return store.resetToRemote(); }
            public List<String> drainRemoteChanges() { return store.drainRemoteChanges(); }
            public void resetHard(String commit) { store.resetHard(commit); }
            public List<CommitInfo> log(int limit, String pathPrefix) { return store.log(limit, pathPrefix); }
            public String diff(String commit) { return store.diff(commit); }
            public List<String> changedPaths(String commit) { return store.changedPaths(commit); }
        };
    }

    private Job run(UpgradeService svc, boolean backupBefore) {
        Job job = jobs.get(svc.start("app", "app", "1.1", backupBefore, repo.store.head(), "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job;
    }

    @Test
    void failedRollbackBecomesAttention() {
        newUnhealthy = true;
        oldUnhealthy = true;

        Job job = run(false);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        List<String> attention = runs.attention("app");
        assertEquals(1, attention.size());
        assertTrue(attention.getFirst().startsWith(UpgradeRuns.FAILED_ATTENTION), attention.getFirst());

        // kasniji pokušaj koji ništa ne promijeni (skripta backupa se ne instalira) ne skriva neuspjeh
        when(installer.errors()).thenReturn(Map.of("app", "disk pun"));
        assertEquals(Job.FAILED, run(true).status());
        assertEquals(attention, runs.attention("app"));

        runs.dismiss("app");
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void sshDropDuringUpThenNoRestore() {
        upAppThrows = true;
        oldUnhealthy = true;

        Job job = run(true);

        verify(restore, never()).run(any(), anyString(), any());
        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(node.commands().contains(UP_OLD), node.commands().toString());
        assertFalse(runs.attention("app").isEmpty());
    }

    @Test
    void pullFailureNeverRestores() {
        pullFails = true;
        oldUnhealthy = true;

        Job job = run(true);

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        verify(restore, never()).plan(anyString(), anyString(), anyString(), anyString(), any());
        List<String> cmds = node.commands();
        assertTrue(cmds.stream().noneMatch(c -> c.contains(" up -d")), cmds.toString());
        assertEquals(COMPOSE, new String(node.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void oldImageMissingNoRestore() {
        newUnhealthy = true;
        oldUnhealthy = true;
        oldImageGone = true;

        Job job = run(true);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        verify(restore, never()).run(any(), anyString(), any());
        assertFalse(node.commands().contains(UP_OLD), node.commands().toString());
        assertEquals(1, node.commands().stream().filter(c -> c.contains(" pull app")).count());
        assertTrue(job.snapshot().log().contains("više nije na nodeu"), job.snapshot().log());
    }

    @Test
    void retaggedOldImageIsVerifiedAndRestoreAllowed() {
        newUnhealthy = true;
        oldUnhealthy = true;
        // tag je u međuvremenu povučen ponovno (drugi sadržaj), ali stari image je još na nodeu po ID-u
        tagMoved = true;
        RestorePlan plan = new RestorePlan("app", "20261110T090000Z", "all", "inplace", "edge", "edge", "app", null,
                List.of(), List.of());
        when(restore.plan("app", BACKUP_TS, "all", "inplace", null)).thenReturn(plan);

        Job job = run(true);

        List<String> cmds = node.commands();
        int tag = cmds.indexOf("docker tag " + OLD_ID + " ghcr.io/owner/app:1.0");
        assertTrue(tag >= 0 && cmds.indexOf(UP_OLD) > tag, cmds.toString());
        verify(restore).run(eq(plan), eq("ana"), any(Job.class));
        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
    }

    @Test
    void baselineUnhealthyNeverRestores() {
        baselineUnhealthy = true;
        newUnhealthy = true;
        oldUnhealthy = true;

        Job job = run(true);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        verify(restore, never()).run(any(), anyString(), any());
        assertTrue(job.snapshot().log().contains("ni prije nadogradnje nije bio zdrav"), job.snapshot().log());
    }

    @Test
    void restoreFailureIsFailed() {
        newUnhealthy = true;
        oldUnhealthy = true;
        RestorePlan plan = new RestorePlan("app", "20261110T090000Z", "all", "inplace", "edge", "edge", "app", null,
                List.of(), List.of());
        when(restore.plan("app", BACKUP_TS, "all", "inplace", null)).thenReturn(plan);
        org.mockito.Mockito.doThrow(new IllegalStateException("sha256 se ne slaže")).when(restore)
                .run(any(), anyString(), any());

        Job job = run(true);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertFalse(runs.attention("app").isEmpty());
    }

    @Test
    void httpsFailureRollsBack() {
        String before = repo.store.head();
        httpsAfter = "502";

        Job job = run(true);

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertEquals(before, repo.remote().head());
        assertTrue(node.commands().contains(UP_OLD));
    }

    @Test
    void edgeUnreachableDoesNotRollBack() {
        // spajanje na edge ne uspije: provjera ne govori ništa o servisu
        edgeConnectFails = true;

        Job job = run(false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(remoteCompose().contains("app:1.1"));
        assertTrue(job.snapshot().log().contains("Upozorenje"), job.snapshot().log());
    }

    @Test
    void hungServiceRollsBack() {
        // novi image prihvati vezu i ne odgovori: naredba provjere pukne na edgeu, to je „ne odgovara“
        httpsThrows = true;

        Job job = run(true);

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertTrue(node.commands().contains(UP_OLD));
        assertTrue(node.commands().stream().filter(c -> c.startsWith("curl "))
                .allMatch(c -> c.endsWith(" --max-time 20")), node.commands().toString());
    }

    @Test
    void baselineFailingDoesNotRollBack() {
        httpsBefore = "502";
        httpsAfter = "502";

        Job job = run(false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(remoteCompose().contains("app:1.1"));
    }

    @Test
    void pushConflictRollsBackWithoutRestore() {
        String before = repo.store.head();
        pushRejected.set(true);
        oldUnhealthy = false;

        Job job = run(service(backups, flakyGit()), true);

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertEquals(before, repo.remote().head());
        assertEquals(COMPOSE, new String(node.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8));
        verify(restore, never()).run(any(), anyString(), any());
    }

    @Test
    void pushConflictWithUnhealthyOldNeverRestores() {
        pushRejected.set(true);
        oldUnhealthy = true;

        Job job = run(service(backups, flakyGit()), true);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        verify(restore, never()).run(any(), anyString(), any());
    }

    @Test
    void ambiguousPushThatLandedIsSuccess() {
        pushLandsThenThrows.set(true);

        Job job = run(service(backups, flakyGit()), false);

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(remoteCompose().contains("app:1.1"));
        assertFalse(node.commands().contains(UP_OLD), node.commands().toString());
    }

    @Test
    void runsStartFailureTouchesNothing() {
        runs = new UpgradeRuns(ds) {
            @Override
            public void start(String service, String job, String detail) {
                throw new IllegalStateException("baza zaključana");
            }
        };

        Job job = run(true);

        assertEquals(Job.FAILED, job.status());
        assertTrue(node.commands().isEmpty(), node.commands().toString());
        assertTrue(node.writes().isEmpty());
        assertTrue(nodeOps.busy("edge").isEmpty());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void outOfSyncServiceIsRefused() {
        UpgradeService svc = service();
        String head = repo.store.head();
        drifted.add("app");
        assertEquals("SERVICE_NOT_IN_SYNC", code(() -> svc.start("app", "app", "1.1", true, head, "ana")));
        assertTrue(svc.plan("app", "app", "1.1", true).warnings().stream()
                .anyMatch(v -> v.code().equals("SERVICE_NOT_IN_SYNC")));
        drifted.clear();
        applyState.markCommitOnly("app", "abc");
        assertEquals("SERVICE_NOT_IN_SYNC", code(() -> svc.start("app", "app", "1.1", true, head, "ana")));
        applyState.clearCommitOnly("app");
        applyState.addPending(List.of("app"), false);
        assertEquals("SERVICE_NOT_IN_SYNC", code(() -> svc.start("app", "app", "1.1", true, head, "ana")));
        applyState.removePending("app");
        assertTrue(node.commands().isEmpty());

        // node ima drugi compose nego git (drift još nije prijavljen): posao staje prije ičega
        node.seed(COMPOSE_PATH, bytes(COMPOSE.replace("restart", "x") + "# ručno\n"));
        Job job = run(true);
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("SERVICE_NOT_IN_SYNC"), job.snapshot().log());
        assertTrue(node.writes().isEmpty());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("/etc/spaas/backup/")));
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void downgradeIsWarnedInPlan() {
        UpgradePlan p = service().plan("app", "app", "0.9", true);
        assertTrue(p.warnings().stream().anyMatch(v -> v.code().equals("DOWNGRADE")), p.warnings().toString());
        assertTrue(service().plan("app", "app", "1.1", true).warnings().stream()
                .noneMatch(v -> v.code().equals("DOWNGRADE")));
    }

    // ---- završni review: backup koji upravo radi, vjerodajnice nakon pada ----

    @Test
    void backupRunningOnNodeAbortsBeforeAnything() {
        // predmemorija stanja backupa još ne zna za zakazani backup koji je upravo krenuo; flock na nodeu zna
        lockStates.add("LOCKED");

        Job job = run(true);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("BACKUP_RUNNING"), job.snapshot().log());
        assertTrue(node.commands().stream().noneMatch(c -> c.equals(SCRIPT) || c.equals(UP_OLD)
                || c.contains(" pull ") || c.contains(".restore-running")), node.commands().toString());
        assertTrue(node.writes().isEmpty());
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void lockedBackupBeforeDoesNotStartContainersOfOtherBackup() {
        // naš backup nije krenuo jer flock drži drugi backup: kontejnere koje je on zaustavio on i pokreće
        lockStates.addAll(List.of("FREE", "LOCKED"));
        scriptThrows = true;

        Job job = run(true);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertFalse(node.commands().contains(UP_OLD), node.commands().toString());
        assertTrue(node.writes().isEmpty());
        assertTrue(job.snapshot().log().contains("drugi backup radi"), job.snapshot().log());
    }

    @Test
    void backupStartedBeforeMarkerAbortsWithoutChange() {
        // zakazani backup krene između provjere i oznake: nadogradnja staje prije ikakve promjene
        lockStates.addAll(List.of("FREE", "LOCKED"));

        Job job = run(false);

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        assertTrue(cmds.stream().anyMatch(c -> c.contains("rm -f -- /backups/app/.restore-running")), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains(" pull ") || c.equals(UP_OLD)), cmds.toString());
        assertTrue(node.writes().isEmpty());
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void registryCredentialsSweptAfterControllerRestart() {
        runs.start("app", "job-prekinut", "app: 1.0 na 1.1");
        new UpgradeRuns(ds).markInterrupted();

        service().sweepAfterRestart();

        assertTrue(node.commands().contains("find /dev/shm /tmp -maxdepth 1 -type d -name 'spaas-registry.*' -exec rm"
                + " -rf -- {} +"), node.commands().toString());
    }
}
