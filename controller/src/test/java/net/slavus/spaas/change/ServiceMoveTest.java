package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeBusyException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.upgrade.KeptDirs;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.sqlite.SQLiteDataSource;

/**
 * Premještanje servisa na drugi node ({@link ServiceMove}): pravi ChangeService, RestoreService, BackupStatusService i
 * KeptDirs nad testnim repoom; nodeovi {@code a}, {@code b} i {@code edge} su {@link RecordingExecutor} s jednim
 * zajedničkim zapisom redoslijeda naredbi.
 */
class ServiceMoveTest {

    static final String CLUSTER = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            allowServicesOnEdge: false
            backup:
              url: s3:https://s3.example/bucket/
            """;
    static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                ports: ["10.10.0.2:18000:80"]
                volumes: ["./_data/web:/usr/share/nginx/html"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
              db:
                image: postgres:16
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
    static final String PS = """
            {"Service":"web","State":"running","Health":""}
            {"Service":"db","State":"running","Health":"healthy"}
            """;
    static final String BACKUP_TS = "2026-11-10T09:00:00Z";
    static final String DIR_TS = "20261110T090000Z";
    static final String WORK = "/backups/app/.restore-" + DIR_TS;
    static final String SRC_CMD = "docker compose -f /srv/app/compose.yml --project-name app";
    static final String TGT_CMD = "docker compose -f /opt/app/compose.yml --project-name app";
    static final String SCRIPT = "docker exec -e SPAAS_MODE=full-stop -e SPAAS_IGNORE_RESTORE_MARKER=1"
            + " -e SPAAS_LEAVE_STOPPED=1 -e SPAAS_REASON=move spaas-node /etc/spaas/backup/app.sh";
    static final String TMP_NAME = "spaas-restore.0123456789abcdef0123456789abcdef";
    static final String TMP = "/dev/shm/" + TMP_NAME;
    static final String ADMIN_KEY = "ADMIN-KLJUC-777";
    static final String ADMIN_SECRET = "admin-tajna-brisanje-777";
    static final String NODE_KEY = "NODE-A-KLJUC-555";
    static final String NODE_SECRET = "node-a-tajna-555";
    static final String READER_KEY = "READER-KLJUC-333";
    static final String READER_SECRET = "reader-samo-citanje-333";
    static final String RESTIC_PASSWORD = "app-restic-lozinka-777";
    static final String INODE = "2049:77";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    SQLiteDataSource ds;
    final AgeKeys.KeyPair age = AgeKeys.generate();
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final List<String> timeline = Collections.synchronizedList(new ArrayList<>());
    final List<String> claims = Collections.synchronizedList(new ArrayList<>());
    final NodeOps nodeOps = new NodeOps() {
        @Override
        public void claim(String node, String what, Duration wait) {
            super.claim(node, what, wait);
            claims.add(node);
        }
    };
    final ServiceBusy busy = new ServiceBusy();
    RecordingExecutor a;
    RecordingExecutor b;
    RecordingExecutor edge;
    JobService jobs;
    ApplyState applyState;
    BackupStatusService backups;
    BackupInstaller installer;
    KeptDirs kept;
    MoveRuns runs;
    volatile int resticExit;
    volatile boolean targetExists;
    volatile String httpsAfter = "200";
    volatile int probeExit;
    volatile boolean revertDeployFails;
    volatile boolean reloadFails;
    volatile boolean sourceDownFails;
    /** ChangeService.save: broj sukoba s remoteom prije pravog spremanja. */
    volatile int conflicts;
    /** ChangeService.save baca grešku pusha jednom, a dohvat remotea nakon nje ne uspijeva. */
    volatile boolean pushLost;
    volatile boolean gitFails;
    /** Commit premještanja stigne na remote (bez primjene), a push ipak javi grešku. */
    volatile boolean pushLandedLost;
    /** Uz {@link #pushLandedLost}: remote se nakon toga ne može pročitati. */
    volatile boolean gitFailsAfterLanding;
    volatile boolean targetDownFails;
    volatile boolean imagesMissingOnTarget;
    volatile boolean pullFailsOnTarget;
    volatile CountDownLatch scriptGate;
    volatile CountDownLatch inScript;
    int clones;

    @org.junit.jupiter.api.AfterEach
    void unpinAll() {
        net.slavus.spaas.caddy.MovePins.clear();
    }

    @BeforeEach
    void setUp() throws Exception {
        net.slavus.spaas.caddy.MovePins.clear();
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        remoteCommit(Map.ofEntries(
                Map.entry("cluster.yml", bytes(CLUSTER)),
                Map.entry("cluster/recipients.txt", bytes(age.recipient() + "\n")),
                Map.entry("nodes/edge.yml", bytes("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n")),
                Map.entry("nodes/alfa.yml", bytes("name: alfa\naddress: 10.0.0.1\nhostKey: SHA256:a\nwgIp: 10.10.0.1\n"
                        + "basePath: /opt\n")),
                Map.entry("nodes/beta.yml", bytes("name: beta\naddress: 10.0.0.2\nhostKey: SHA256:b\nwgIp: 10.10.0.2\n"
                        + "basePath: /srv\n")),
                Map.entry("services/app/compose.yml", bytes(COMPOSE)),
                Map.entry("services/app/app.yml", RepoYaml.write(spec())),
                Map.entry("services/app/.env.age", encrypt("POSTGRES_USER=app\nPOSTGRES_PASSWORD=lozinka123\n")),
                Map.entry("services/legacy/app.yml", bytes("name: legacy\nnode: beta\nadoption:\n  state: unmanaged\n"
                        + "  sourceDir: /opt/legacy\n  project: legacy\n")),
                Map.entry("services/legacy/compose.yml", bytes("services:\n  web:\n    image: nginx:1.25\n")),
                Map.entry(RepoPaths.resticPassword("app"), encrypt(RESTIC_PASSWORD)),
                Map.entry(RepoPaths.nodeBackupCreds("alfa"), encrypt("AWS_ACCESS_KEY_ID=" + NODE_KEY
                        + "\nAWS_SECRET_ACCESS_KEY=" + NODE_SECRET + "\n")),
                Map.entry(RepoPaths.backupReader(), encrypt("AWS_ACCESS_KEY_ID=" + READER_KEY
                        + "\nAWS_SECRET_ACCESS_KEY=" + READER_SECRET + "\n")),
                Map.entry(RepoPaths.backupAdmin(), encrypt("AWS_ACCESS_KEY_ID=" + ADMIN_KEY
                        + "\nAWS_SECRET_ACCESS_KEY=" + ADMIN_SECRET + "\n"))));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        ds = TestDb.create(tmp.resolve("t.db"));
        applyState = new ApplyState(ds);
        b = new RecordingExecutor()
                .seed("/srv/app/compose.yml", bytes(COMPOSE))
                .when(c -> c.equals(SCRIPT), () -> {
                    if (inScript != null) inScript.countDown();
                    if (scriptGate != null) {
                        try {
                            scriptGate.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    b.seed("/backups/app/last.json", bytes("{\"ts\":\"" + BACKUP_TS
                            + "\",\"status\":\"ok\",\"durationSec\":10,\"sizeBytes\":1000000000}"));
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.contains(".spaas-moved") && !c.contains("rn() {"), () -> new ExecResult(0, INODE + "\n",
                        ""))
                .when(c -> c.startsWith("du -sb"), () -> new ExecResult(0, "4000000000\n", ""))
                .when(c -> revertDeployFails && c.equals(SRC_CMD + " up -d --remove-orphans"),
                        () -> new ExecResult(1, "", "pull nije uspio"))
                .when(c -> sourceDownFails && c.contains(SRC_CMD + " down"), () -> new ExecResult(1, "",
                        "docker ne odgovara"))
                .when("ps --format json", new ExecResult(0, PS, ""));
        a = new RecordingExecutor()
                .when(c -> c.contains("[ -e /opt/app ]") && c.contains("exit 0; else exit 1"),
                        () -> new ExecResult(targetExists ? 0 : 1, "", ""))
                .when(c -> c.contains("mkdir -m 700"), () -> new ExecResult(0, TMP + "\n", ""))
                .when(c -> c.contains("restic") && c.contains(" restore "), () -> new ExecResult(resticExit, "",
                        resticExit == 0 ? "" : "Fatal: unable to open repository"))
                .when(c -> c.contains("jq -e"), () -> new ExecResult(0, "ok 7", ""))
                .when(c -> c.contains("cat config"), () -> new ExecResult(probeExit, "",
                        probeExit == 0 ? "" : "Fatal: unable to open config file: Access Denied"))
                .when(c -> c.contains(".spaas-moved") && !c.contains("rn() {"), () -> new ExecResult(0, INODE + "\n",
                        ""))
                .when(c -> targetDownFails && c.contains(TGT_CMD + " down"), () -> new ExecResult(1, "",
                        "docker ne odgovara"))
                .when(c -> c.startsWith("docker image inspect "), () -> new ExecResult(imagesMissingOnTarget ? 1 : 0,
                        "", ""))
                .when(c -> pullFailsOnTarget && c.contains("docker pull "), () -> new ExecResult(1, "",
                        "manifest unknown"))
                .when("ps --format json", new ExecResult(0, PS, ""));
        seedSnapshot();
        edge = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> reloadFails && c.contains("reload --config"), () -> new ExecResult(1, "", "caddy ne odgovara"))
                .when(c -> c.startsWith("curl "), () -> {
                    String code = deployedOnA() ? httpsAfter : "200";
                    if (code.equals("502")) reloadFailsAfterHttps();
                    return new ExecResult(0, code, "");
                });
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        backups = new BackupStatusService(store, executors(), ds, new BackupInstallErrors(ds), jobs, Instant::now,
                nodeOps);
        installer = mock(BackupInstaller.class);
        when(installer.errors()).thenReturn(Map.of());
        kept = new KeptDirs(ds, store, executors(), nodeOps, busy,
                Clock.fixed(Instant.parse("2026-11-10T04:30:00Z"), ZoneOffset.UTC));
        runs = new MoveRuns(ds);
        nodeOps.requestWait = Duration.ofMillis(50);
    }

    static ServiceSpec spec() {
        return new ServiceSpec("app", "beta", null, "app.test.local", new ServiceSpec.Expose("web", 80), 18000, null,
                null);
    }

    private void seedSnapshot() {
        String manifest = """
                {"service":"app","ts":"%s","commit":"abc","mode":"full-stop",
                 "images":{},"strategies":{"web":"files","db":"postgres"},
                 "files":{"config/compose.yml":"%s","config/app.yml":"%s","config/env.age":"%s",
                   "db/db-app.dump":"%s","db/db-globals.sql":"%s","data/web/index.html":"%s"},
                 "sizeBytes":100}
                """.formatted(BACKUP_TS, h('1'), h('2'), h('3'), h('4'), h('5'), h('6'));
        a.seed(WORK + "/manifest.json", bytes(manifest))
                .seed(WORK + "/config/compose.yml", bytes(COMPOSE))
                .seed(WORK + "/config/app.yml", RepoYaml.write(spec()))
                .seed(WORK + "/config/env.age", encrypt("POSTGRES_USER=app\nPOSTGRES_PASSWORD=lozinka123\n"));
    }

    /** Je li primjena commita (deploy) već pokrenula sve kontejnere na nodeu a. */
    private boolean deployedOnA() {
        return a.commands().stream().anyMatch(c -> c.contains(TGT_CMD + " up -d --remove-orphans"));
    }

    /** Svaki node bilježi u zajednički {@link #timeline} ({@code <node>: <naredba>} ili {@code <node>: write <put>}). */
    private NodeExecutors executors() {
        return n -> new Tagged(n, switch (n) {
            case "alfa" -> a;
            case "beta" -> b;
            default -> edge;
        });
    }

    private final class Tagged implements NodeExecutor {
        final String name;
        final RecordingExecutor inner;

        Tagged(String name, RecordingExecutor inner) {
            this.name = name;
            this.inner = inner;
        }

        @Override
        public ExecResult exec(String command, Duration timeout) {
            timeline.add(name + ": " + command);
            return inner.exec(command, timeout);
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, Duration timeout) {
            timeline.add(name + ": " + command);
            return inner.exec(command, stdin, timeout);
        }

        @Override
        public void write(String path, byte[] content, String mode) {
            timeline.add(name + ": write " + path);
            inner.write(path, content, mode);
        }

        @Override
        public Optional<byte[]> read(String path) {
            return inner.read(path);
        }

        @Override
        public void close() {}
    }

    volatile boolean reloadFailsOnRevert;

    private void reloadFailsAfterHttps() {
        if (reloadFailsOnRevert) reloadFails = true;
        if (revertDeployFailsOnRevert) revertDeployFails = true;
    }

    volatile boolean revertDeployFailsOnRevert;

    private ServiceMove service() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        ChangeService changes = new ChangeService(store, executors(), audit, crypto, age::identity, deployer,
                new CaddyApplier(nodeOps), applyState, installer, busy, nodeOps) {
            @Override
            public ChangeResult save(ChangeRequest r) {
                if (conflicts > 0) {
                    conflicts--;
                    throw new ConflictException("drugi-commit");
                }
                if (pushLandedLost) {
                    pushLandedLost = false;
                    super.save(new ChangeRequest(r.service(), r.compose(), r.spec(), r.env(), r.message(), false,
                            r.expectedHead(), r.author(), r.create(), r.publishWithoutDomain(), r.envFooter(),
                            r.trailers()));
                    if (gitFailsAfterLanding) gitFails = true;
                    throw new IllegalStateException("push: odgovor izgubljen");
                }
                if (pushLost) {
                    pushLost = false;
                    gitFails = true;
                    throw new IllegalStateException("push: veza prekinuta");
                }
                return super.save(r);
            }
        };
        RestoreService restore = new RestoreService(store, executors(), jobs, changes, backups, busy, nodeOps, crypto,
                age::identity, deployer);
        restore.tempNames = () -> TMP_NAME;
        net.slavus.spaas.repo.GitStore git = org.mockito.Mockito.spy(store);
        org.mockito.Mockito.doAnswer(inv -> {
            if (gitFails) throw new IllegalStateException("remote nedostupan");
            return inv.callRealMethod();
        }).when(git).fetchAndFastForward();
        ServiceMove m = new ServiceMove(git, executors(), jobs, nodeOps, busy, changes, restore, backups, installer,
                kept, runs, applyState, svc -> false,
                n -> n.equals("alfa") ? new ServiceCreation.NodeMemory(4096L, 3000L) : n.equals("edge")
                        ? new ServiceCreation.NodeMemory(2048L, 500L) : new ServiceCreation.NodeMemory(null, null),
                deployer, new CaddyApplier(nodeOps), 2, Duration.ZERO);
        m.reconnectDelays = List.of(Duration.ZERO, Duration.ZERO);
        m.unknownDelays = List.of(Duration.ZERO);
        return m;
    }

    private Job move() {
        String id = service().start("app", "alfa", "app", "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job;
    }

    private int at(Predicate<String> p) {
        synchronized (timeline) {
            for (int i = 0; i < timeline.size(); i++) {
                if (p.test(timeline.get(i))) return i;
            }
        }
        return -1;
    }

    private int lastAt(Predicate<String> p) {
        synchronized (timeline) {
            for (int i = timeline.size() - 1; i >= 0; i--) {
                if (p.test(timeline.get(i))) return i;
            }
        }
        return -1;
    }

    private ServiceSpec remoteSpec() {
        return RepoYaml.read(remote().read("services/app/app.yml").orElseThrow(), ServiceSpec.class);
    }

    // ---- koraci ----

    @Test
    void stepsInOrderAcrossTwoNodes() {
        String head = remote().head();

        Job job = move();

        Job.Snapshot snap = job.snapshot();
        assertEquals(Job.OK, snap.status(), snap.log());
        // izvor: skripta s povodom move, servis ostaje zaustavljen
        int script = at(c -> c.equals("beta: " + SCRIPT));
        // cilj: restic (privremene vjerodajnice), manifest, podaci, baza samo za restore
        int fetch = at(c -> c.startsWith("alfa: ") && c.contains("restic") && c.contains(" restore "));
        int verify = at(c -> c.startsWith("alfa: ") && c.contains("jq -e"));
        int rsync = at(c -> c.startsWith("alfa: ") && c.contains("rsync -a --delete"));
        int dbUp = at(c -> c.equals("alfa: " + TGT_CMD + " up -d db"));
        int dbStop = at(c -> c.equals("alfa: " + TGT_CMD + " stop"));
        // primjena commita na cilju, Caddy na edgeu, HTTPS
        int deploy = at(c -> c.equals("alfa: " + TGT_CMD + " up -d --remove-orphans"));
        int caddy = at(c -> c.startsWith("edge: write /services/caddy/"));
        int https = lastAt(c -> c.startsWith("edge: curl "));
        // izvor: down i premještanje direktorija
        int down = at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " down"));
        int mv = at(c -> c.startsWith("beta: ") && c.contains("rn() {") && c.contains("/srv/.spaas-moved/app-"));
        List<Integer> order = List.of(script, fetch, verify, rsync, dbUp, dbStop, deploy, caddy, https, down, mv);
        assertTrue(order.stream().allMatch(i -> i >= 0), order + "\n" + timeline);
        assertEquals(order.stream().sorted().toList(), order, timeline.toString());
        assertTrue(at(c -> c.startsWith("beta: ") && c.contains(" down -v")) < 0, "bez -v");

        // commit app.yml s novim nodeom i hostPortom, compose za wg IP cilja, veza na snimku
        List<CommitInfo> log = remote().log(5, "services/app/");
        assertEquals(head, log.get(1).id(), "točno jedan novi commit");
        assertTrue(log.getFirst().message().contains("premješten s beta na alfa"), log.getFirst().message());
        assertEquals(BACKUP_TS, log.getFirst().backupTs());
        ServiceSpec moved = remoteSpec();
        assertEquals("alfa", moved.node());
        assertNotNull(moved.hostPort());
        ComposeFile cf = ComposeFile.parse(remote().read("services/app/compose.yml").orElseThrow());
        assertEquals(List.of("10.10.0.1:" + moved.hostPort() + ":80"), cf.ports("web"));
        String caddyfile = new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddyfile.contains("10.10.0.1:" + moved.hostPort()), caddyfile);

        // skripta se instalira prije snimke (starija ne zna povod move), pa backup prelazi na cilj
        InOrder io = inOrder(installer);
        io.verify(installer).installService("app");
        io.verify(installer).uninstallService("beta", "app");
        io.verify(installer).installService("app");

        // izvor čuva 7 dana, /backups/app 30 dana; inode upisan prije preimenovanja
        LocalDate today = LocalDate.of(2026, 11, 10);
        KeptDirs.Entry dir = kept.list("app").stream().filter(e -> e.path().startsWith("/srv/.spaas-moved/app-"))
                .findFirst().orElseThrow();
        assertEquals("beta", dir.node());
        assertEquals(today.plusDays(7), dir.until());
        assertEquals(INODE, dir.inode());
        assertTrue(KeptDirs.allowed("/srv", "app", dir.path()), dir.path());
        KeptDirs.Entry snaps = kept.find("beta", "/backups/app").orElseThrow();
        assertEquals(today.plusDays(30), snaps.until());

        assertTrue(nodeOps.all().isEmpty(), "nodeovi otpušteni");
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(runs.attention("app").isEmpty());
    }

    /** Spec s backup hookovima kao predložak s načinom održavanja (npr. Nextcloud). */
    static ServiceSpec specWithHooks() {
        ServiceSpec s = spec();
        return new ServiceSpec(s.name(), s.node(), null, s.domain(), s.expose(), s.hostPort(),
                new ServiceSpec.Backup("app-stop", null, null, null,
                        List.of("docker compose exec -T web maintenance-on"),
                        List.of("docker compose exec -T web maintenance-off")), null);
    }

    @Test
    void postHooksRunOnTargetAfterStartBeforeHttps() throws Exception {
        // snimka za premještanje nastaje nakon pre hookova (održavanje uključeno); cilj ga isključuje post hookom
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(specWithHooks())));
        store.fetchAndFastForward();

        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        int deploy = at(c -> c.equals("alfa: " + TGT_CMD + " up -d --remove-orphans"));
        int hook = at(c -> c.startsWith("alfa: ") && c.contains("maintenance-off"));
        int https = lastAt(c -> c.startsWith("edge: curl "));
        assertTrue(deploy >= 0 && hook > deploy && https > hook, timeline.toString());
        String cmd = timeline.get(hook);
        assertTrue(cmd.startsWith("alfa: docker exec spaas-node bash -c "), cmd);
        assertTrue(cmd.contains("cd /opt/app && docker compose exec -T web maintenance-off"), cmd);
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains("maintenance-on")) < 0, "pre hook na cilju ne");
    }

    @Test
    void failedPostHookOnTargetIsWarningNotRevert() throws Exception {
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(specWithHooks())));
        store.fetchAndFastForward();
        a.when(c -> c.contains("maintenance-off"), () -> new ExecResult(1, "", "occ: greška"));

        Job job = move();

        // podaci su na cilju i commit postoji; HTTPS odlučuje o povratku, hook samo upozorava
        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("Post hook"), job.snapshot().log());
        assertEquals("alfa", remoteSpec().node());
    }

    @Test
    void appNeverStartedOnEmptyData() {
        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        int rsync = at(c -> c.startsWith("alfa: ") && c.contains("rsync -a --delete"));
        int restoreDump = at(c -> c.startsWith("alfa: ") && c.contains("pg_restore"));
        int firstOtherUp = at(c -> c.startsWith("alfa: ") && c.contains(" up -d") && !c.equals("alfa: " + TGT_CMD
                + " up -d db"));
        int dbUp = at(c -> c.equals("alfa: " + TGT_CMD + " up -d db"));
        assertTrue(rsync >= 0 && restoreDump >= 0 && dbUp >= 0, timeline.toString());
        assertTrue(firstOtherUp > rsync && firstOtherUp > restoreDump, "aplikacija tek nakon vraćenih podataka: "
                + timeline);
        // prije commita na cilju samo baza (za restore), i to s izoliranim composeom
        String isolated = new String(a.writes().stream().filter(w -> w.path().equals("/opt/app/compose.yml"))
                .findFirst().orElseThrow().content(), StandardCharsets.UTF_8);
        assertTrue(ComposeFile.parse(bytes(isolated)).ports("web").isEmpty(), isolated);
    }

    @Test
    void bothNodesClaimedInNameOrder() throws Exception {
        scriptGate = new CountDownLatch(1);
        inScript = new CountDownLatch(1);
        String id = service().start("app", "alfa", "app", "ana");
        assertTrue(inScript.await(10, TimeUnit.SECONDS));

        assertEquals(List.of("alfa", "beta"), claims, "b na a: najprije a pa b");
        assertThrows(NodeBusyException.class, () -> nodeOps.claimWaiting("alfa", "drugi posao"));
        assertThrows(NodeBusyException.class, () -> nodeOps.claimWaiting("beta", "drugi posao"));
        assertThrows(RuntimeException.class, () -> service().start("app", "alfa", "app", "ana"));
        assertEquals(ServiceMove.BUSY_REASON, busy.reason("app").orElse(""));

        scriptGate.countDown();
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));
        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        assertTrue(nodeOps.all().isEmpty());
    }

    @Test
    void failedRestoreRestartsSource() {
        resticExit = 1;
        String head = remote().head();

        Job job = move();

        assertEquals(Job.ROLLED_BACK, job.snapshot().status(), job.snapshot().log());
        int script = at(c -> c.equals("beta: " + SCRIPT));
        int fetch = at(c -> c.startsWith("alfa: ") && c.contains(" restore "));
        int clean = at(c -> c.startsWith("alfa: ") && c.contains("rm -rf -- /opt/app"));
        int up = at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " up -d --pull never"));
        assertTrue(script >= 0 && script < fetch && fetch < up && up < clean, timeline.toString());
        assertEquals(head, remote().head(), "bez commita");
        assertEquals("beta", remoteSpec().node());
        assertTrue(at(c -> c.startsWith("beta: ") && c.contains(" down")) < 0, "izvor se ne gasi");
        assertTrue(kept.list("app").isEmpty());
        assertTrue(runs.attention("app").isEmpty(), "povratak uspio: bez pažnje");
        assertTrue(nodeOps.all().isEmpty());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void failedHttpsRevertsCommit() {
        httpsAfter = "502";
        String head = remote().head();

        Job job = move();

        assertEquals(Job.ROLLED_BACK, job.snapshot().status(), job.snapshot().log());
        List<CommitInfo> log = remote().log(5, "services/app/");
        assertTrue(log.get(1).message().contains("premješten s beta na alfa"), log.get(1).message());
        assertTrue(log.getFirst().message().contains("vraćeno"), log.getFirst().message());
        assertEquals(head, log.get(2).id(), "dva commita: premještanje i povratak");
        assertEquals("beta", remoteSpec().node());
        // izvor radi (primjena povratka), cilj ide u down; izvor se ne premješta
        int deployB = at(c -> c.equals("beta: " + SRC_CMD + " up -d --remove-orphans"));
        int downA = at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down"));
        assertTrue(deployB >= 0 && downA > deployB, timeline.toString());
        assertTrue(at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " down")) < 0, "izvor ostaje");
        org.mockito.Mockito.verify(installer).uninstallService("alfa", "app");
        assertTrue(kept.list("app").stream().allMatch(e -> e.node().equals("alfa")
                && e.path().startsWith("/opt/.spaas-moved/app-")), kept.list("app").toString());
        assertTrue(nodeOps.all().isEmpty());
    }

    // ---- provjere prije posla ----

    @Test
    void targetDirExistsRejected() {
        targetExists = true;

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().start("app", "alfa", "app", "ana"));

        assertEquals("DATA_DIR_NOT_EMPTY", e.violations().getFirst().code());
        assertTrue(b.commands().isEmpty(), "izvor nije diran: " + b.commands());
        assertTrue(nodeOps.all().isEmpty());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void noOffsiteRejected() throws Exception {
        remoteCommit(Map.of("cluster.yml", bytes(CLUSTER.replace("backup:\n  url: s3:https://s3.example/bucket/\n",
                ""))));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().start("app", "alfa", "app", "ana"));

        assertEquals("MOVE_NEEDS_OFFSITE", e.violations().getFirst().code());
        assertTrue(timeline.isEmpty(), timeline.toString());
    }

    @Test
    void edgeWithoutAllowRejected() {
        ValidationException e = assertThrows(ValidationException.class,
                () -> service().start("app", "edge", "app", "ana"));

        assertTrue(e.violations().stream().anyMatch(v -> v.code().equals("EDGE_SERVICES_DISABLED")),
                e.violations().toString());
        assertTrue(timeline.isEmpty(), timeline.toString());
    }

    @Test
    void refusedBeforeAnyChange() {
        ServiceMove m = service();
        assertEquals("SERVICE_UNMANAGED", assertThrows(ValidationException.class,
                () -> m.start("legacy", "alfa", "legacy", "ana")).violations().getFirst().code());
        assertEquals("MOVE_SAME_NODE", assertThrows(ValidationException.class,
                () -> m.start("app", "beta", "app", "ana")).violations().getFirst().code());
        assertEquals("CONFIRM_MISMATCH", assertThrows(ValidationException.class,
                () -> m.start("app", "alfa", "App", "ana")).violations().getFirst().code());
        assertThrows(ServiceNotFoundException.class, () -> m.start("nema", "alfa", "nema", "ana"));
        busy.claim("app", "vraćanje backupa u tijeku");
        assertThrows(ServiceBusyException.class, () -> m.start("app", "alfa", "app", "ana"));
        busy.release("app");
        assertTrue(b.commands().isEmpty());
        assertTrue(nodeOps.all().isEmpty());
    }

    /** Na cilju samo vjerodajnice za čitanje noda a, u privremenoj datoteci 0600; nikad administratorske. */
    @Test
    void adminCredentialsNeverOnTarget() {
        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        for (String c : a.commands()) {
            for (String secret : List.of(ADMIN_KEY, ADMIN_SECRET, RESTIC_PASSWORD, NODE_KEY, NODE_SECRET, READER_KEY,
                    READER_SECRET)) {
                assertFalse(c.contains(secret), "tajna u naredbi: " + c);
            }
        }
        for (RecordingExecutor.Event w : a.writes()) {
            String content = new String(w.content(), StandardCharsets.UTF_8);
            assertFalse(content.contains(ADMIN_KEY) || content.contains(ADMIN_SECRET), "admin ključ u " + w.path());
        }
        RecordingExecutor.Event env = a.writes().stream().filter(w -> w.path().equals(TMP + "/env")).findFirst()
                .orElseThrow();
        assertEquals("600", env.mode());
        assertEquals("AWS_ACCESS_KEY_ID=" + READER_KEY + "\nAWS_SECRET_ACCESS_KEY=" + READER_SECRET + "\n",
                new String(env.content(), StandardCharsets.UTF_8));
        assertTrue(a.commands().stream().anyMatch(c -> c.contains("rm -rf -- " + TMP)), "privremeni direktorij obrisan");
    }

    // ---- pregled ----

    @Test
    void estimateUsesMeasuredRate() {
        assertEquals(60 + 120, ServiceMove.estimateSeconds(4_000_000_000L, 100_000_000d));
        assertEquals(60 + 300, ServiceMove.estimateSeconds(4_000_000_000L, null), "bez mjerenja 40 MB/s");
        assertEquals(60, ServiceMove.estimateSeconds(0, 5d));
    }

    @Test
    void optionsShowCandidatesWithFreeRamAndFit() {
        ServiceMove.MoveOptions o = service().options("app");

        assertEquals(Long.valueOf(4_000_000_000L), o.dataBytes());
        assertEquals(Integer.valueOf(360), o.downtimeSeconds(), "nema snimke u bazi: 40 MB/s");
        assertEquals(List.of("alfa", "edge"), o.candidates().stream().map(ServiceMove.Candidate::node).toList());
        ServiceMove.Candidate ca = o.candidates().getFirst();
        assertEquals(Long.valueOf(3000), ca.availableMb());
        assertEquals(0, ca.reservedMb());
        assertTrue(ca.fits(), "768 MB limita, 3000 slobodno");
        assertTrue(ca.warnings().isEmpty(), ca.warnings().toString());
        ServiceMove.Candidate ce = o.candidates().get(1);
        assertFalse(ce.fits(), "500 MB slobodno");
        assertTrue(ce.warnings().stream().anyMatch(v -> v.code().equals("LOW_RAM")), ce.warnings().toString());
        assertTrue(ce.warnings().stream().anyMatch(v -> v.code().equals("EDGE_SERVICES_DISABLED")),
                ce.warnings().toString());
    }

    /** Compose za cilj: bez objave na wg IP-u izvora; na edge nodeu izloženi kontejner ide na mrežu edge. */
    @Test
    void movedComposeDropsSourcePublishAndJoinsEdgeOnEdge() {
        ClusterState state = ClusterState.load(store);
        ComposeFile onEdge = ComposeFile.parse(ServiceMove.movedCompose(state, spec(), bytes(COMPOSE),
                state.nodes().get("edge")));
        assertTrue(onEdge.ports("web").isEmpty(), onEdge.ports("web").toString());
        assertTrue(onEdge.networks("web").contains("edge"));
        ComposeFile onAlfa = ComposeFile.parse(ServiceMove.movedCompose(state, spec(), bytes(COMPOSE),
                state.nodes().get("alfa")));
        assertTrue(onAlfa.ports("web").isEmpty(), "ChangeService objavljuje na wg IP-u cilja");
        assertFalse(onAlfa.networks("web").contains("edge"));
    }

    /**
     * Swarm: compose za cilj nema overlay izvora (ni objavu na wg IP-u izvora); na edge cilju ide na mrežu edge, a
     * na ne-edge cilju overlay i objavu dodaje ChangeService.
     */
    @Test
    void movedComposeSwarm() {
        String onBeta = COMPOSE.replace("networks: [internal]\n    ports:", "networks: [internal, spaas-overlay]\n"
                + "    ports:") + "  spaas-overlay:\n    external: true\n";
        ClusterState swarm = ClusterState.load(new net.slavus.spaas.testsupport.MemGit()
                .put("cluster.yml", CLUSTER.replace("edgeNode: edge\n", "edgeNode: edge\nnetwork: swarm\n"))
                .put("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.9\n")
                .put("nodes/alfa.yml", "name: alfa\naddress: 10.0.0.1\nhostKey: SHA256:a\nwgIp: 10.10.0.1\n")
                .put("nodes/beta.yml", "name: beta\naddress: 10.0.0.2\nhostKey: SHA256:b\nwgIp: 10.10.0.2\n")
                .put("services/app/app.yml", RepoYaml.write(spec()))
                .put("services/app/compose.yml", onBeta));
        assertTrue(ComposeFile.parse(bytes(onBeta)).networks("web").contains("spaas-overlay"));

        ComposeFile onEdge = ComposeFile.parse(ServiceMove.movedCompose(swarm, spec(), bytes(onBeta),
                swarm.nodes().get("edge")));
        assertTrue(onEdge.ports("web").isEmpty(), onEdge.ports("web").toString());
        assertEquals(List.of("internal", "edge"), onEdge.networks("web"));
        assertFalse(onEdge.definitions("networks").containsKey("spaas-overlay"));

        byte[] toAlfa = ServiceMove.movedCompose(swarm, spec(), bytes(onBeta), swarm.nodes().get("alfa"));
        ComposeFile moved = ComposeFile.parse(toAlfa);
        assertTrue(moved.ports("web").isEmpty());
        assertEquals(List.of("internal"), moved.networks("web"));
        ChangeService.Placed placed = ChangeService.placeOnNode(ServiceMove.movedSpec(spec(), "alfa"), toAlfa, spec(),
                swarm, swarm.nodes().get("alfa"), false);
        ComposeFile onAlfa = ComposeFile.parse(placed.compose());
        assertEquals(List.of("internal", "spaas-overlay"), onAlfa.networks("web"));
        assertEquals(List.of("10.10.0.1:" + placed.spec().hostPort() + ":80"), onAlfa.ports("web"));
        assertNotNull(placed.spec().hostPort());
        assertEquals(java.util.Map.of("external", true), onAlfa.definitions("networks").get("spaas-overlay"));
    }

    // ---- pad kontrolera ----

    @Test
    void interruptedMoveRestartsSourceWhenCommitMissing() {
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.TARGET);

        service().reconcile();

        assertTrue(b.commands().stream().anyMatch(c -> c.contains(SRC_CMD + " up -d --pull never")), b.commands()
                .toString());
        List<String> attention = runs.attention("app");
        assertEquals(1, attention.size());
        assertTrue(attention.getFirst().contains("prekinuto") && attention.getFirst().contains("ponovno pokrenut")
                && attention.getFirst().contains("/opt/app"), attention.getFirst());
        assertEquals(MoveRuns.INTERRUPTED_KIND, runs.issues("app").getFirst().kind());
        assertTrue(nodeOps.all().isEmpty());
        runs.dismiss("app");
        assertTrue(runs.attention("app").isEmpty());
    }

    // ---- fix round 1 ----

    /** I4: cilj ne može čitati repozitorij: otkriva se prije zaustavljanja izvora, ništa se ne mijenja. */
    @Test
    void targetThatCannotReadRepositoryRefusedBeforeSourceStops() {
        probeExit = 1;

        Job job = move();

        assertEquals(Job.FAILED, job.snapshot().status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("MOVE_TARGET_CANNOT_READ"), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("Ništa nije promijenjeno"), job.snapshot().log());
        assertTrue(at(c -> c.equals("beta: " + SCRIPT)) < 0, "izvor nije zaustavljen: " + timeline);
        int probe = at(c -> c.startsWith("alfa: ") && c.contains("cat config"));
        assertTrue(probe >= 0, timeline.toString());
        assertTrue(a.commands().stream().anyMatch(c -> c.contains("rm -rf -- " + TMP)), "privremeni direktorij obrisan");
        assertTrue(runs.attention("app").isEmpty(), "ništa nije promijenjeno: bez pažnje");
        assertTrue(nodeOps.all().isEmpty());
    }

    /** I5: bez vjerodajnica za čitanje premještanje se odbija prije posla (nikad administratorske). */
    @Test
    void moveWithoutReaderKeyRejected() throws Exception {
        deleteRemote(RepoPaths.backupReader());
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().start("app", "alfa", "app", "ana"));

        assertEquals("BACKUP_READER_MISSING", e.violations().getFirst().code());
        assertTrue(timeline.isEmpty(), timeline.toString());
        ServiceMove.MoveOptions o = service().options("app");
        assertEquals("BACKUP_READER_MISSING", o.problems().getFirst().code());
    }

    /** I2: primjena povratka padne prije Caddyja: izvor se pokreće izravno, Caddy iz gita, pa tek onda gašenje cilja. */
    @Test
    void revertApplyFailureStartsSourceRoutesCaddyThenStopsTarget() {
        httpsAfter = "502";
        revertDeployFailsOnRevert = true;

        Job job = move();

        assertEquals(Job.ROLLED_BACK, job.snapshot().status(), job.snapshot().log());
        assertEquals("beta", remoteSpec().node());
        int up = lastAt(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " up -d --pull never"));
        int caddy = lastAt(c -> c.startsWith("edge: write /services/caddy/"));
        int down = at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down"));
        assertTrue(up >= 0 && caddy > up && down > caddy, timeline.toString());
        assertFalse(applyState.caddyPending());
    }

    /** I2: ni Caddy ne uspije: cilj ostaje upaljen (promet ide na njega), ishod failed s pažnjom. */
    @Test
    void revertCaddyFailureKeepsTargetUpWithAttention() {
        httpsAfter = "502";
        revertDeployFailsOnRevert = true;
        reloadFailsOnRevert = true;

        Job job = move();

        assertEquals(Job.FAILED, job.snapshot().status(), job.snapshot().log());
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down")) < 0, timeline.toString());
        assertTrue(applyState.caddyPending());
        // I4: Caddy se pokušava više puta, a zatim trajni nastavak gasi cilj čim primjena Caddyja uspije
        assertTrue(timeline.stream().filter(c -> c.startsWith("edge: ") && c.contains("reload --config")).count() >= 2,
                timeline.toString());
        List<Attention> issues = runs.issues("app");
        assertEquals(MoveRuns.TARGET_DOWN_KIND, issues.getFirst().kind(), issues.toString());
        assertTrue(issues.getFirst().message().contains("oba noda"), issues.getFirst().message());

        // watcher je primijenio Caddy (ruta na izvor): nastavak gasi cilj, ostaje samo izvor
        reloadFails = false;
        applyState.setCaddyPending(false);
        List<String> ids = service().resolvePending();
        assertEquals(1, ids.size());
        Job down = jobs.get(ids.getFirst()).orElseThrow();
        assertTrue(down.await(Duration.ofSeconds(30)));
        assertEquals(Job.OK, down.snapshot().status(), down.snapshot().log());
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down")) >= 0, timeline.toString());
        assertTrue(runs.issues("app").isEmpty(), runs.issues("app").toString());
        assertTrue(nodeOps.all().isEmpty());
    }

    /**
     * I1/N1: push javi grešku, a remote se ne može pročitati: cilj se ne briše, izvor se pokreće, servis ostaje čuvan
     * (trajno, pažnja se ne može odbaciti); kad remote proradi i commit nije stigao, cilj se čisti.
     */
    @Test
    void unknownCommitStateGuardsServiceUntilResolved() throws Exception {
        pushLost = true;
        ServiceMove m = service();

        String id = m.start("app", "alfa", "app", "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));

        assertEquals(Job.FAILED, job.snapshot().status(), job.snapshot().log());
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains("rm -rf -- /opt/app")) < 0, timeline.toString());
        int targetDown = at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down"));
        int sourceUp = at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " up -d --pull never"));
        assertTrue(targetDown >= 0 && sourceUp > targetDown, "minor 1: cilj u down prije izvora: " + timeline);
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""), "čuvar ostaje nakon posla");
        List<Attention> issues = runs.issues("app");
        assertEquals(MoveRuns.UNKNOWN_KIND, issues.getFirst().kind());
        assertEquals("error", issues.getFirst().severity());
        runs.dismiss("app");
        assertEquals(MoveRuns.UNKNOWN_KIND, runs.issues("app").getFirst().kind(), "ne može se odbaciti");
        assertTrue(nodeOps.all().isEmpty());

        // restart kontrolera: čuvar se vraća prije watchera
        busy.release("app");
        new MoveReconciler(m).guardUnknown();
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""));

        // remote opet radi, commit nije stigao: izvor ostaje, djelomični cilj se briše, čuvar nestaje
        gitFails = false;
        List<String> resolved = m.resolvePending();
        assertEquals(1, resolved.size());
        Job r = jobs.get(resolved.getFirst()).orElseThrow();
        assertTrue(r.await(Duration.ofSeconds(30)));
        assertEquals(Job.ROLLED_BACK, r.snapshot().status(), r.snapshot().log());
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains("rm -rf -- /opt/app")) >= 0, timeline.toString());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(runs.issues("app").isEmpty(), runs.issues("app").toString());
        assertEquals("beta", remoteSpec().node());
    }

    /**
     * N1: commit premještanja je ipak stigao na remote, a dohvat ne radi: watcher dok je servis čuvan ne primjenjuje ni
     * servis na cilju ni Caddy; kad remote proradi, razrješenje vraća servis na izvor (commit povratka).
     */
    @Test
    void landedCommitWithUnknownStateNeverAppliedOnTargetAndReverted() throws Exception {
        pushLandedLost = true;
        gitFailsAfterLanding = true;
        ServiceMove m = service();

        Job job = jobs.get(m.start("app", "alfa", "app", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""), job.snapshot().log());
        assertEquals("alfa", remoteSpec().node(), "commit premještanja je na remoteu");

        // watcher vidi promjenu servisa i Caddyja: primjena čeka razrješenje
        gitFails = false;
        int before = timeline.size();
        applyState.addPending(java.util.Set.of("app"), true);
        net.slavus.spaas.sync.RepoWatcher watcher = new net.slavus.spaas.sync.RepoWatcher(store, executors(),
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)), new CaddyApplier(nodeOps),
                crypto, age::identity, applyState, installer, busy, nodeOps);
        watcher.sync();
        List<String> after = new ArrayList<>(timeline.subList(before, timeline.size()));
        assertTrue(after.stream().noneMatch(c -> c.startsWith("alfa: ") && c.contains(" up -d")), after.toString());
        assertTrue(applyState.pendingServices().contains("app"));
        // Caddy se smije primijeniti, ali ruta servisa ostaje na izvoru (prikvačena)
        assertNoCaddyRouteToTarget(before);
        // doslovni Caddyfile iz gita (commit premještanja, ruta na cilj) se odbija na samom ulazu primjene
        byte[] gitCaddyfile = store.read("caddy/Caddyfile").orElseThrow();
        net.slavus.spaas.deploy.DeployResult verbatim = new CaddyApplier(nodeOps).apply(executors().forNode("edge"),
                "edge", "/services", net.slavus.spaas.caddy.CaddyTarget.managed("caddy"), gitCaddyfile, Map.of(), true);
        assertFalse(verbatim.ok(), "Caddyfile s rutom na cilj odbijen");
        assertTrue(verbatim.error().contains("čeka razrješenje premještanja"), verbatim.error());
        assertNoCaddyRouteToTarget(before);

        // razrješenje: commit povratka na izvor, cilj ugašen
        Job r = jobs.get(m.resolvePending().getFirst()).orElseThrow();
        assertTrue(r.await(Duration.ofSeconds(30)));
        assertEquals(Job.ROLLED_BACK, r.snapshot().status(), r.snapshot().log());
        assertEquals("beta", remoteSpec().node());
        assertTrue(remote().log(1, "services/app/").getFirst().message().contains("vraćeno"));
        assertTrue(lastAt(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down")) > before, timeline.toString());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(runs.issues("app").isEmpty(), runs.issues("app").toString());
    }

    /**
     * Nepovezana promjena (novi servis) dok je premješteni servis čuvan: Caddy drugih servisa se primjenjuje, a ruta
     * čuvanog servisa ostaje na izvoru, i u primjeni i u commitanom Caddyfileu.
     */
    @Test
    void unrelatedSaveDuringGuardKeepsGuardedRouteOnSource() throws Exception {
        pushLandedLost = true;
        gitFailsAfterLanding = true;
        ServiceMove m = service();
        Job job = jobs.get(m.start("app", "alfa", "app", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""), job.snapshot().log());
        gitFails = false;
        store.fetchAndFastForward();
        assertEquals("alfa", remoteSpec().node(), "commit premještanja je na remoteu");
        int before = timeline.size();

        ChangeService changes = new ChangeService(store, executors(), new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        }, crypto, age::identity, new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)),
                new CaddyApplier(nodeOps), applyState, installer, busy, nodeOps);
        String other = COMPOSE.replace("10.10.0.2:18000:80", "10.10.0.2:18010:80");
        ChangeResult r = changes.save(new ChangeRequest("drugi", bytes(other), new ServiceSpec("drugi", "beta", null,
                "drugi.test.local", new ServiceSpec.Expose("web", 80), null, null, null), List.of(), "drugi: novi",
                true, store.head(), "ana", true));

        assertTrue(r.applied(), String.valueOf(r.applyError()));
        String caddy = lastCaddyfileWrite(before);
        assertNotNull(caddy, "Caddy drugog servisa je primijenjen");
        assertNoCaddyRouteToTarget(before);
        assertTrue(caddy.contains("handle @drugi"), caddy);
        assertEquals("10.10.0.2:18000", net.slavus.spaas.caddy.MovePinsTestAccess.upstream(caddy, "app"));
        String committed = new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertEquals("10.10.0.2:18000", net.slavus.spaas.caddy.MovePinsTestAccess.upstream(committed, "app"));
    }

    /** Zadnji Caddyfile zapisan na edge, ili null. */
    private String lastCaddyfileWrite(int unused) {
        String found = null;
        for (RecordingExecutor.Event e : edge.writes()) {
            if (e.path().startsWith("/services/caddy/") && e.path().contains("Caddyfile")) found = new String(e.content(), StandardCharsets.UTF_8);
        }
        return found;
    }

    /** Nijedan Caddyfile zapisan na edge ne šalje promet servisa app na cilj (alfa, 10.10.0.1). */
    private void assertNoCaddyRouteToTarget(int unused) {
        for (RecordingExecutor.Event e : edge.writes()) {
            if (e.path().startsWith("/services/caddy/") && e.path().contains("Caddyfile")) {
                String up = net.slavus.spaas.caddy.MovePinsTestAccess.upstream(new String(e.content(),
                        StandardCharsets.UTF_8), "app");
                assertTrue(up == null || !up.startsWith("10.10.0.1:"), "ruta na cilj: " + up);
            }
        }
    }

    /** Push javi grešku, a remote ima commit (izgubljen odgovor): povratak (Landed.YES), ne čišćenje cilja. */
    @Test
    void lostPushResponseWithLandedCommitReverts() {
        pushLandedLost = true;

        Job job = move();

        assertEquals(Job.ROLLED_BACK, job.snapshot().status(), job.snapshot().log());
        assertEquals("beta", remoteSpec().node());
        List<CommitInfo> log = remote().log(3, "services/app/");
        assertTrue(log.getFirst().message().contains("vraćeno") && log.get(1).message().contains("premješten"),
                log.toString());
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains("rm -rf -- /opt/app")) < 0, "cilj se ne briše");
        assertTrue(at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down")) >= 0, timeline.toString());
        assertTrue(busy.reason("app").isEmpty());
    }

    /** I2b: povratak uspije, a cilj se ne može ugasiti: failed s pažnjom (servis radi na oba noda). */
    @Test
    void targetDownFailureAfterRevertIsFailedWithAttention() {
        httpsAfter = "502";
        targetDownFails = true;

        Job job = move();

        assertEquals(Job.FAILED, job.snapshot().status(), job.snapshot().log());
        assertEquals("beta", remoteSpec().node());
        Attention a = runs.issues("app").getFirst();
        assertEquals(MoveRuns.FAILED_KIND, a.kind());
        assertTrue(a.message().contains("oba noda"), a.message());
    }

    /** N5: cilj bez vlastitih vjerodajnica backupa (S3) se odbija prije posla. */
    @Test
    void targetWithoutOwnBackupCredsRejected() throws Exception {
        deleteRemote(RepoPaths.nodeBackupCreds("alfa"));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().start("app", "alfa", "app", "ana"));

        assertEquals("MOVE_TARGET_NO_BACKUP_CREDS", e.violations().getFirst().code());
        assertTrue(timeline.isEmpty(), timeline.toString());
    }

    /** Pad nakon commita (git na cilju): kontejneri izvora se uklanjaju bez -v (restart: always). */
    @Test
    void interruptedWithGitOnTargetRemovesSourceContainers() throws Exception {
        ServiceSpec moved = new ServiceSpec("app", "alfa", null, "app.test.local", new ServiceSpec.Expose("web", 80),
                18000, null, null);
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(moved)));
        b.seed("/srv/app/compose.yml", bytes(COMPOSE));
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.CLEANUP);

        service().reconcile();

        assertTrue(b.commands().stream().anyMatch(c -> c.contains(SRC_CMD + " down") && !c.contains("-v")),
                b.commands().toString());
        assertTrue(b.commands().stream().noneMatch(c -> c.contains(" up -d")), b.commands().toString());
        assertTrue(runs.attention("app").getFirst().contains("ugašen"), runs.attention("app").toString());
    }

    /** N6: faza TARGET zaostala, a commit premještanja postoji: cilj koji se ne gasi priječi pokretanje izvora. */
    @Test
    void staleTargetPhaseWithMoveCommitDoesNotStartSourceWhenTargetStaysUp() throws Exception {
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.TARGET);
        // commit premještanja pa commit povratka nakon početka posla (zapis faze COMMITTED nije uspio)
        ServiceSpec moved = new ServiceSpec("app", "alfa", null, "app.test.local", new ServiceSpec.Expose("web", 80),
                18000, null, null);
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(moved)), "app: premješten s beta na alfa");
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(spec())), "app: premještanje na alfa vraćeno");
        targetDownFails = true;

        service().reconcile();

        assertTrue(b.commands().stream().noneMatch(c -> c.contains(" up -d")), b.commands().toString());
        assertTrue(runs.attention("app").getFirst().contains("ne pokreće"), runs.attention("app").toString());
    }

    /** I6: nepovezan commit na remoteu prije spremanja: ponovni pokušaj, a ne povratak. */
    @Test
    void conflictBeforeCommitIsRetried() {
        conflicts = 1;
        String head = remote().head();

        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        assertEquals(head, remote().log(5, "services/app/").get(1).id(), "jedan commit premještanja");
        assertEquals("alfa", remoteSpec().node());
    }

    /** Izvor se ne može počistiti: premještanje uspije, a izvor ostaje upisan kao pažnja (kontejneri, restart). */
    @Test
    void sourceCleanupFailureIsHeldAsAttention() {
        sourceDownFails = true;

        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        assertEquals("alfa", remoteSpec().node());
        KeptDirs.Entry held = kept.find("beta", "/srv/app").orElseThrow();
        assertNotNull(held.problem());
        assertTrue(held.problem().contains("restart: always"), held.problem());
        assertTrue(kept.attention("app").stream().anyMatch(t -> t.contains("/srv/app")), kept.attention("app")
                .toString());
    }

    /** I3a: pad nakon pusha commita, usred primjene: izvor ostaje zaustavljen, commit se nudi za primjenu. */
    @Test
    void interruptedAfterCommitMarksCommitForApply() throws Exception {
        ServiceSpec moved = new ServiceSpec("app", "alfa", null, "app.test.local", new ServiceSpec.Expose("web", 80),
                18000, null, null);
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(moved)));
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.TARGET);

        service().reconcile();

        assertTrue(b.commands().stream().noneMatch(c -> c.contains(" up -d")), b.commands().toString());
        assertTrue(applyState.commitOnly("app").isPresent(), "commit čeka primjenu");
        assertTrue(runs.attention("app").getFirst().contains("primijeni"), runs.attention("app").toString());
    }

    /** I3b: pad nakon commita povratka: cilj ide u down (bez -v) prije pokretanja izvora. */
    @Test
    void interruptedAfterRevertStopsTargetBeforeStartingSource() {
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.COMMITTED);

        service().reconcile();

        int down = at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down"));
        int up = at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " up -d --pull never"));
        assertTrue(down >= 0 && up > down, timeline.toString());
        assertTrue(at(c -> c.contains(" down -v")) < 0);
        assertTrue(nodeOps.all().isEmpty());
        assertTrue(applyState.caddyPending(), "minor 3: Caddy se iscrtava iz gita (ruta na izvor)");
    }

    // ---- završni pregled ----

    /** I1: nerazriješiv čuvar: administrator potvrđuje „riješeno ručno“ upisom imena; pažnja se tada može odbaciti. */
    @Test
    void manualResolutionReleasesGuardAndPin() {
        pushLost = true;
        ServiceMove m = service();
        Job job = jobs.get(m.start("app", "alfa", "app", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""));
        assertTrue(net.slavus.spaas.caddy.MovePins.pinned("app"));

        assertEquals("CONFIRM_MISMATCH", assertThrows(ValidationException.class,
                () -> m.resolveManually("app", "App", "ana")).violations().getFirst().code());
        nodeOps.claim("alfa", "drugi posao");
        assertThrows(NodeBusyException.class, () -> m.resolveManually("app", "app", "ana"));
        nodeOps.release("alfa");
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""), "ništa nije pušteno");

        m.resolveManually("app", "app", "ana");

        assertTrue(busy.reason("app").isEmpty());
        assertFalse(net.slavus.spaas.caddy.MovePins.pinned("app"));
        assertTrue(applyState.caddyPending());
        Attention a = runs.issues("app").getFirst();
        assertEquals(MoveRuns.FAILED_KIND, a.kind());
        assertTrue(a.message().contains("riješeno ručno (ana)"), a.message());
        runs.dismiss("app");
        assertTrue(runs.issues("app").isEmpty());
        assertTrue(nodeOps.all().isEmpty());
        assertEquals("MOVE_NOTHING_TO_RESOLVE", assertThrows(ValidationException.class,
                () -> m.resolveManually("app", "app", "ana")).violations().getFirst().code());
    }

    /** I2: pin bez speca (git nije bio čitljiv) se osvježava pri sljedećem pokušaju, i kad nodeovi još nisu slobodni. */
    @Test
    void unknownPinIsRefreshed() {
        runs.start("j1", "app", "beta", "alfa");
        runs.done("j1", MoveRuns.COMMIT_UNKNOWN, "test");
        net.slavus.spaas.caddy.MovePins.pin(new net.slavus.spaas.caddy.MovePins.Pin("app", null, null, null));
        nodeOps.claim("alfa", "drugi posao");

        assertTrue(service().resolvePending().isEmpty());

        var pin = net.slavus.spaas.caddy.MovePins.get("app").orElseThrow();
        assertTrue(pin.known(), "spec iz gita");
        assertEquals("10.10.0.2:18000", pin.upstream());
        nodeOps.release("alfa");
    }

    /** I3: pad usred premještanja, remote nedostupan pri pokretanju: odluka po fazi, bez trajnog zastoja. */
    @Test
    void interruptedWithoutRemoteDecidesByPhase() {
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.STOPPED);
        gitFails = true;

        service().reconcile();

        // prije faze target commita nema: izvor se pokreće i bez gita
        assertTrue(b.commands().stream().anyMatch(c -> c.contains(SRC_CMD + " up -d --pull never")),
                b.commands().toString());
        assertEquals(MoveRuns.INTERRUPTED_KIND, runs.issues("app").getFirst().kind());
    }

    @Test
    void interruptedInTargetPhaseWithoutRemoteBecomesGuardedUnknown() {
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.TARGET);
        gitFails = true;
        ServiceMove m = service();

        m.reconcile();

        assertEquals(MoveRuns.UNKNOWN_KIND, runs.issues("app").getFirst().kind());
        assertEquals(MoveRuns.GUARD_REASON, busy.reason("app").orElse(""));
        assertEquals("10.10.0.2:18000", net.slavus.spaas.caddy.MovePins.get("app").orElseThrow().upstream());
        int down = at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down"));
        int up = at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " up -d --pull never"));
        assertTrue(down >= 0 && up > down, timeline.toString());

        // remote opet radi, commit nije pushan: cilj se čisti, čuvar nestaje
        gitFails = false;
        Job r = jobs.get(m.resolvePending().getFirst()).orElseThrow();
        assertTrue(r.await(Duration.ofSeconds(30)));
        assertEquals(Job.ROLLED_BACK, r.snapshot().status(), r.snapshot().log());
        assertTrue(busy.reason("app").isEmpty());
        assertFalse(net.slavus.spaas.caddy.MovePins.pinned("app"));
    }

    @Test
    void interruptedAfterCommitWithoutRemoteRetriesLater() {
        runs.start("j1", "app", "beta", "alfa");
        runs.phase("j1", MoveRuns.COMMITTED);
        gitFails = true;
        ServiceMove m = service();

        m.reconcile();

        assertEquals(MoveRuns.RECONCILE_KIND, runs.issues("app").getFirst().kind());
        assertTrue(b.commands().stream().noneMatch(c -> c.contains(" up -d")), b.commands().toString());

        gitFails = false;
        m.resolvePending();
        assertEquals(MoveRuns.INTERRUPTED_KIND, runs.issues("app").getFirst().kind());
        int down = at(c -> c.startsWith("alfa: ") && c.contains(TGT_CMD + " down"));
        int up = at(c -> c.startsWith("beta: ") && c.contains(SRC_CMD + " up -d --pull never"));
        assertTrue(down >= 0 && up > down, timeline.toString());
    }

    /** Minor 5: imagei kojih nema na cilju se dohvaćaju prije zaustavljanja izvora; neuspjeh ništa ne mijenja. */
    @Test
    void imagesPulledOnTargetBeforeSourceStops() {
        imagesMissingOnTarget = true;

        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        int pull = at(c -> c.startsWith("alfa: ") && c.contains("docker pull nginx:1.27"));
        int script = at(c -> c.equals("beta: " + SCRIPT));
        assertTrue(pull >= 0 && pull < script, timeline.toString());
    }

    @Test
    void failedPullOnTargetChangesNothing() {
        imagesMissingOnTarget = true;
        pullFailsOnTarget = true;

        Job job = move();

        assertEquals(Job.FAILED, job.snapshot().status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("ništa nije promijenjeno"), job.snapshot().log());
        assertTrue(at(c -> c.equals("beta: " + SCRIPT)) < 0, timeline.toString());
        assertTrue(runs.issues("app").isEmpty());
    }

    /** Minor 6: zaostali privremeni direktoriji s vjerodajnicama se brišu prije novog dohvata. */
    @Test
    void staleReaderTempDirsSweptBeforeFetch() {
        Job job = move();

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        int sweep = at(c -> c.startsWith("alfa: find /dev/shm /tmp") && c.contains("'spaas-restore.*'"));
        int mkdir = at(c -> c.startsWith("alfa: ") && c.contains("mkdir -m 700"));
        assertTrue(sweep >= 0 && sweep < mkdir, timeline.toString());
    }

    /** Pregled: zahtjevi cilja, problemi klastera, veličina podataka zapamćena (jedan du za dva otvaranja). */
    @Test
    void optionsShowRequirementsAndCacheDataSize() {
        ServiceMove m = service();
        ServiceMove.MoveOptions o = m.options("app");
        m.options("app");

        assertTrue(o.problems().isEmpty(), o.problems().toString());
        assertTrue(o.requirements().stream().anyMatch(r -> r.contains(RepoPaths.backupReader())), o.requirements()
                .toString());
        assertEquals(1, b.commands().stream().filter(c -> c.startsWith("du -sb")).count());
    }

    /** Premještanje s edge noda: mreža edge nestaje i s L4 kontejnera (na wg nodeu ih objavljuje host port). */
    @Test
    void movedComposeOffEdgeDropsEdgeNetwork() {
        ClusterState state = ClusterState.load(store);
        ServiceSpec onEdge = new ServiceSpec("app", "edge", null, "app.test.local", new ServiceSpec.Expose("web", 80),
                null, null, null);
        String compose = COMPOSE.replace("    ports: [\"10.10.0.2:18000:80\"]\n", "").replace("networks: [internal]\n"
                + "    volumes: [\"./_data/db", "networks: [internal, edge]\n    volumes: [\"./_data/db")
                .replace("networks: [internal]\n", "networks: [internal, edge]\n")
                + "  edge:\n    external: true\n";
        ComposeFile out = ComposeFile.parse(ServiceMove.movedCompose(state, onEdge, bytes(compose),
                state.nodes().get("alfa")));
        assertFalse(out.networks("web").contains("edge"));
        assertFalse(out.networks("db").contains("edge"));
    }

    private void deleteRemote(String path) throws Exception {
        Path dir = tmp.resolve("other-" + clones++);
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            g.rm().addFilepattern(path).call();
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("brisanje").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    // ---- pomoćno ----

    private byte[] encrypt(String plain) {
        return crypto.encrypt(bytes(plain), List.of(age.recipient()));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String h(char c) {
        return String.valueOf(c).repeat(64);
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones++), remoteUrl, null);
    }

    private void remoteCommit(Map<String, byte[]> files) throws Exception {
        remoteCommit(files, "remote");
    }

    private void remoteCommit(Map<String, byte[]> files, String message) throws Exception {
        Path dir = tmp.resolve("other-" + clones++);
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.write(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage(message).setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }
}
