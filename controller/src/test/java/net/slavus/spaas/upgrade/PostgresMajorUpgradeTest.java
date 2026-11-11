package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** Nova glavna verzija Postgresa ({@link PostgresMajorUpgrade}) kroz posao nadogradnje. */
class PostgresMajorUpgradeTest {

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
                image: ghcr.io/owner/app:1.0
                depends_on: [db]
              db:
                image: postgres:15-alpine  # baza
                labels:
                  spaas.owner: "999"
                volumes:
                  - ./_data/conf:/etc/postgresql/conf.d   # konfiguracija
                  - ./_data/pg:/var/lib/postgresql/data
            """;
    static final String CMD = "docker compose -f /services/app/compose.yml --project-name app";
    static final String COMPOSE_PATH = "/services/app/compose.yml";
    static final String SCRIPT = "docker exec -e SPAAS_REASON=upgrade spaas-node /etc/spaas/backup/app.sh";
    static final String BACKUP_TS = "2026-11-10T09:00:00Z";
    static final String TS = "20261110-093000";
    static final String DATA = "/services/app/_data/pg";
    static final String OLD = "/services/app/_old/pg.15-" + TS;
    static final String DUMP_DIR = "/backups/app/upgrade-" + TS;
    static final String FAILED = "/services/app/_old/pg.16-failed-" + TS;
    static final String STOP_ALL = RegistryPull.bounded(java.time.Duration.ofSeconds(600), CMD + " stop");
    static final String UP = RegistryPull.bounded(java.time.Duration.ofSeconds(600), CMD + " up -d");
    static final String UP_OLD = RegistryPull.bounded(java.time.Duration.ofSeconds(600), CMD + " up -d --pull never");
    static final String UP_DB = RegistryPull.bounded(java.time.Duration.ofSeconds(600), CMD + " up -d --no-deps db");
    static final String BEFORE = "app\t3\npostgres\t0\n";
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-10T09:30:00Z"), ZoneOffset.UTC);

    @TempDir Path tmp;
    UpgradeTestRepo repo;
    SQLiteDataSource ds;
    RecordingExecutor node;
    JobService jobs;
    KeptDirs kept;
    UpgradeRuns runs;
    final NodeOps nodeOps = new NodeOps();
    final ServiceBusy busy = new ServiceBusy();
    static final String INODE = "2049:77";
    static final String ALLOWED_ERRORS = "      1 42710\n      1 42P04\ntotal 2\n";
    volatile boolean restored;
    volatile boolean moved;
    volatile String after = BEFORE;
    volatile boolean emptyDump;
    /** KiB u /backups i _data, isti uređaj, dev:inode direktorija podataka. */
    volatile String free = "100000000 100000000 1 " + INODE;
    volatile String restoreErrors = ALLOWED_ERRORS;
    volatile int md5Roles;
    volatile String newDataDir = "/var/lib/postgresql/data";
    volatile String oldDataDir = "/var/lib/postgresql/data";
    volatile ExecResult swapResult = new ExecResult(0, "FAILED_KEPT\n", "");
    volatile boolean oldUnhealthyAfterSwap;
    volatile ExecResult moveResult = new ExecResult(0, "", "");
    /** Git posla (null: repo.store); npr. push koji pukne, a remote se ne može provjeriti. */
    net.slavus.spaas.repo.GitStore git;
    volatile String verdict = "UNSAFE";
    volatile boolean swapped;
    /** Koliko puta još puca veza (naredba baca) za naredbe koje odgovaraju {@link #dropOn}. */
    final java.util.concurrent.atomic.AtomicInteger drops = new java.util.concurrent.atomic.AtomicInteger();
    volatile Predicate<String> dropOn = c -> false;
    final java.util.concurrent.atomic.AtomicInteger opened = new java.util.concurrent.atomic.AtomicInteger();

    void init(String compose) throws Exception {
        repo = new UpgradeTestRepo(tmp, Map.of("services/app/app.yml", APP, "services/app/compose.yml", compose));
        ds = TestDb.create(tmp.resolve("t.db"));
        TagCache cache = new TagCache(ds);
        cache.store("docker.io/library/postgres", new TagList.Ok(List.of("15-alpine", "15.4-alpine", "16-alpine",
                "18-alpine")), Instant.now());
        node = new RecordingExecutor()
                .seed(COMPOSE_PATH, bytes(compose))
                .when(c -> c.contains("flock -n"), () -> new ExecResult(0, "FREE\n", ""))
                .when(c -> dropOn.test(c) && drops.getAndUpdate(n -> Math.max(0, n - 1)) > 0, () -> {
                    throw new IllegalStateException("SSH veza prekinuta");
                })
                .when(c -> c.contains("ps --format json"), () -> new ExecResult(0,
                        "{\"Service\":\"app\",\"State\":\"" + (swapped && oldUnhealthyAfterSwap ? "exited" : "running")
                                + "\",\"Health\":\"\"}\n"
                                + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"\"}\n", ""))
                .when(c -> c.contains("xargs -r docker inspect") || c.startsWith("docker image inspect"),
                        () -> new ExecResult(0, "sha256:" + "a".repeat(64) + "\n", ""))
                .when(c -> c.equals(SCRIPT), () -> {
                    node.seed("/backups/app/last.json", bytes("{\"ts\":\"" + BACKUP_TS
                            + "\",\"status\":\"ok\",\"durationSec\":3,\"sizeBytes\":7}"));
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.startsWith("curl "), () -> new ExecResult(0, "200", ""))
                .when(c -> c.contains("pg_database_size"), () -> new ExecResult(0, "4000000000\n", ""))
                .when(c -> c.contains("pg_authid"), () -> new ExecResult(0, md5Roles + "|0|"
                        + (moved ? newDataDir : oldDataDir) + "\n", ""))
                .when(c -> c.contains("df -Pk"), () -> new ExecResult(0, free + "\n", ""))
                .when(c -> c.contains("datistemplate"), () -> new ExecResult(0, restored ? after : BEFORE, ""))
                .when(c -> c.contains("cluster dump complete"), () -> emptyDump ? new ExecResult(1, "", "")
                        : new ExecResult(0, "123456\n", ""))
                .when(c -> c.contains("ON_ERROR_STOP=0"), () -> {
                    restored = true;
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.contains("uniq -c"), () -> new ExecResult(0, restoreErrors, ""))
                .when(c -> c.contains("FAILED_KEPT"), () -> {
                    swapped = swapResult.ok();
                    return swapResult;
                })
                .when(c -> c.contains("mkdir -m 700 -- " + DATA), () -> {
                    moved = moveResult.ok();
                    return moveResult;
                })
                .when(c -> c.contains("printf '\\''%s'\\'' \"${POSTGRES_DB"), () -> new ExecResult(0, "app", ""))
                .when(c -> c.contains("echo GONE"), () -> new ExecResult(0, verdict + "\n", ""));
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        kept = new KeptDirs(ds, repo.store, n -> node, nodeOps, busy, CLOCK);
        runs = new UpgradeRuns(ds);
    }

    private UpgradeService service() {
        BackupStatusService backups = new BackupStatusService(repo.store, n -> node, ds, new BackupInstallErrors(ds),
                jobs, Instant::now, nodeOps);
        BackupInstaller installer = mock(BackupInstaller.class);
        when(installer.errors()).thenReturn(Map.of());
        RegistryCredentials credentials = mock(RegistryCredentials.class);
        when(credentials.get(anyString())).thenReturn(Optional.empty());
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        UpgradeService s = new UpgradeService(git == null ? repo.store : git, n -> {
            opened.incrementAndGet();
            return node;
        }, jobs, nodeOps, busy, new TagCache(ds),
                credentials, backups, installer, mock(RestoreService.class), runs, new ApplyState(ds), svc -> false,
                deployer, 2, Duration.ZERO, new PostgresMajorUpgrade(kept, deployer, CLOCK, 3, Duration.ZERO));
        s.reconnectDelays = List.of(Duration.ZERO, Duration.ZERO);
        return s;
    }

    Job run(String tag) {
        // backup prije se ne može isključiti
        String id = service().start("app", "db", tag, false, repo.store.head(), "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job;
    }

    private static int index(List<String> cmds, Predicate<String> p, int from) {
        for (int i = from; i < cmds.size(); i++) {
            if (p.test(cmds.get(i))) return i;
        }
        return -1;
    }

    private String nodeCompose() {
        return new String(node.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8);
    }

    private String remoteCompose() {
        return new String(repo.remote().read("services/app/compose.yml").orElseThrow(), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ---- bez noda ----

    @Test
    void appliesOnlyForPostgresMajor() {
        ComposeFile pg = ComposeFile.parse(bytes(COMPOSE));
        assertTrue(PostgresMajorUpgrade.applies(pg, "db", "15-alpine", "16-alpine"));
        assertFalse(PostgresMajorUpgrade.applies(pg, "db", "15.3", "15.4"));
        ComposeFile redis = ComposeFile.parse(bytes("services:\n  cache:\n    image: redis:7\n"));
        assertFalse(PostgresMajorUpgrade.applies(redis, "cache", "7", "8"));
        // labela odlučuje i kad image ne zvuči kao postgres
        ComposeFile labeled = ComposeFile.parse(bytes("services:\n  db:\n    image: ghcr.io/x/pgvector:15\n"
                + "    labels: [spaas.backup=postgres]\n"));
        assertTrue(PostgresMajorUpgrade.applies(labeled, "db", "15", "16"));
    }

    @Test
    void estimateFromSize() {
        assertEquals(6, PostgresMajorUpgrade.estimateMinutes(4_000_000_000L));
        assertEquals(1, PostgresMajorUpgrade.estimateMinutes(100_000_000L));
        assertEquals(1, PostgresMajorUpgrade.estimateMinutes(0));
    }

    // ---- posao ----

    @Test
    void stepsDumpStopRenameStartRestore() throws Exception {
        init(COMPOSE);

        Job job = run("16-alpine");

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int script = index(cmds, c -> c.equals(SCRIPT), 0);
        int pull = index(cmds, c -> c.equals(RegistryPull.bounded(java.time.Duration.ofSeconds(1800), CMD + " pull db")), script);
        int size = index(cmds, c -> c.contains("pg_database_size"), pull);
        int preflight = index(cmds, c -> c.contains("df -Pk"), size);
        int stopApp = index(cmds, c -> c.equals(RegistryPull.bounded(java.time.Duration.ofSeconds(600), CMD + " stop app")), preflight);
        int listBefore = index(cmds, c -> c.contains("datistemplate"), stopApp);
        // 4 GB: dump i restore smiju trajati 75 min (15 min po GB + 15)
        int dump = index(cmds, c -> c.equals("umask 077 && " + RegistryPull.bounded(java.time.Duration.ofSeconds(4500), CMD
                + " exec -T db sh -c 'pg_dumpall -U \"${POSTGRES_USER:-postgres}\"'") + " > " + DUMP_DIR + "/dumpall.sql"), listBefore);
        int check = index(cmds, c -> c.contains("cluster dump complete"), dump);
        int stop = index(cmds, c -> c.equals(STOP_ALL), check);
        // preimenovanje uz provjeru inodea prije i poslije, pa novi prazni direktorij s vlasnikom iz labele
        // na nodeu pod rokom (sh -c pod timeout)
        int mv = index(cmds, c -> c.contains("!= " + INODE + " ]; then") && c.contains("rn " + DATA + " " + OLD
                + " || exit 11; ") && c.contains("mkdir -m 700 -- " + DATA + " && chown 999 -- " + DATA)
                && c.contains("timeout -k 30 300 sh -c "), stop);
        int up = index(cmds, c -> c.equals(UP_DB), mv);
        int ready = index(cmds, c -> c.contains("pg_isready"), up);
        int restore = index(cmds, c -> c.contains("psql -q -v ON_ERROR_STOP=0 -v VERBOSITY=sqlstate")
                && c.endsWith(" < " + DUMP_DIR + "/dumpall.sql > " + DUMP_DIR + "/restore.log"), ready);
        int errors = index(cmds, c -> c.contains("uniq -c") && c.contains(DUMP_DIR + "/restore.log"), restore);
        int listAfter = index(cmds, c -> c.contains("datistemplate"), errors);
        int upAll = index(cmds, c -> c.equals(UP), listAfter);
        int curl = index(cmds, c -> c.startsWith("curl "), upAll);
        assertTrue(script >= 0 && pull > 0 && size > 0 && preflight > 0 && stopApp > 0 && listBefore > 0 && dump > 0
                && check > 0 && stop > 0 && mv > 0 && up > 0 && ready > 0 && restore > 0 && errors > 0
                && listAfter > 0 && upAll > 0 && curl > 0, String.join("\n", cmds));
        // stari kontejner se zaustavlja tek nakon provjerenog dumpa; lozinka nikad nije u naredbi
        assertTrue(cmds.stream().noneMatch(c -> c.contains("POSTGRES_PASSWORD")));
        assertEquals(COMPOSE.replace("postgres:15-alpine", "postgres:16-alpine"), nodeCompose());

        CommitInfo head = repo.remote().log(1, null).getFirst();
        assertEquals("app: db 15-alpine na 16-alpine", head.message().lines().findFirst().orElseThrow());
        assertEquals(new CommitInfo.UpgradeInfo("db", "15-alpine", "16-alpine", true), head.upgrade());
        // oznaka posla: po njoj se commitan posao prepoznaje i nakon pada kontrolera
        assertEquals(TS, head.upgradeTs());
        // backup staje (oznaka bez roka) prije premještanja i opet radi kad je posao dovršen
        int hold = index(cmds, c -> c.equals("touch -- /backups/app/" + KeptDirs.HOLD_MARKER), 0);
        assertTrue(hold > 0 && hold < mv, String.join("\n", cmds));
        assertTrue(index(cmds, c -> c.equals("rm -f -- /backups/app/" + KeptDirs.HOLD_MARKER), curl) > curl,
                String.join("\n", cmds));
        assertEquals(BACKUP_TS, head.backupTs());
        assertEquals(COMPOSE.replace("postgres:15-alpine", "postgres:16-alpine"), remoteCompose());
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void pg18ChangesMountTarget() throws Exception {
        String compose = COMPOSE.replace("postgres:15-alpine", "postgres:16-alpine")
                .replace("    labels:\n      spaas.owner: \"999\"\n", "");
        init(compose);
        newDataDir = "/var/lib/postgresql/18/docker";
        UpgradeService svc = service();
        UpgradePlan plan = svc.plan("app", "db", "18-alpine", true);
        // pregled se otvara često: veličina i lozinke se čitaju s noda jednom u minuti
        svc.plan("app", "db", "18-alpine", true);
        assertEquals(1, node.commands().stream().filter(c -> c.contains("pg_database_size")).count());
        assertTrue(plan.composeDiff().contains("+      - ./_data/pg:/var/lib/postgresql\n"), plan.composeDiff());
        assertEquals(6, plan.downtimeMinutes());
        assertTrue(plan.steps().stream().anyMatch(s -> s.contains("/var/lib/postgresql (image 18+)")),
                plan.steps().toString());

        Job job = run("18-alpine");

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        String expected = compose.replace("postgres:16-alpine", "postgres:18-alpine")
                .replace("- ./_data/pg:/var/lib/postgresql/data\n", "- ./_data/pg:/var/lib/postgresql\n");
        assertEquals(expected, nodeCompose());
        assertEquals(expected, remoteCompose());
        // bez labele spaas.owner novi direktorij dobiva vlasnika starog
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("mkdir -m 700 -- " + DATA + " && chown \"$(stat"
                + " -c %u:%g -- /services/app/_old/pg.16-" + TS + ")\" -- " + DATA)), node.commands().toString());
    }

    @Test
    void restoreMissingDatabaseFails() throws Exception {
        init(COMPOSE);
        String before = repo.store.head();
        after = "postgres\t0\n";

        Job job = run("16-alpine");

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("nedostaje: app"), job.snapshot().log());
        List<String> cmds = node.commands();
        int restore = index(cmds, c -> c.contains("ON_ERROR_STOP=0"), 0);
        int stop = index(cmds, c -> c.equals(STOP_ALL), restore);
        int swap = index(cmds, c -> c.contains("rn " + DATA + " " + FAILED) && c.contains("rn " + OLD + " " + DATA)
                && c.contains(INODE), stop);
        int up = index(cmds, c -> c.equals(UP_OLD), swap);
        assertTrue(restore > 0 && stop > 0 && swap > 0 && up > 0, String.join("\n", cmds));
        // stari compose prije pokretanja, bez commita
        assertEquals(COMPOSE, nodeCompose());
        assertEquals(before, repo.remote().head());
        assertTrue(kept.list("app").stream().anyMatch(e -> e.path().equals(FAILED)
                && e.until().equals(LocalDate.of(2026, 11, 17))));
        assertTrue(kept.list("app").stream().noneMatch(e -> e.path().equals(OLD)));
        assertTrue(kept.list("app").stream().noneMatch(e -> e.reason().equals(KeptDirs.RUNNING)));
        assertTrue(runs.attention("app").isEmpty());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void unexpectedRestoreErrorRollsBack() throws Exception {
        init(COMPOSE);
        restoreErrors = "      1 42710\n      1 42P04\n      2 42P07\ntotal 5\n";

        Job job = run("16-alpine");

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        // u log posla idu samo kodovi i brojevi, nikad tekst greške (može sadržavati podatke)
        assertTrue(job.snapshot().log().contains("SQLSTATE 42P07: 2, 1 redaka s greškom bez SQLSTATE koda"),
                job.snapshot().log());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("rn " + OLD + " " + DATA)));
    }

    @Test
    void restoreErrorSummaryAllowsOnlyExpectedCodes() {
        assertNull(PostgresMajorUpgrade.unexpectedErrors(ALLOWED_ERRORS, 1));
        // POSTGRES_DB je postgres (ili ga stari klaster nije imao): 42P04 se ne očekuje
        assertNull(PostgresMajorUpgrade.unexpectedErrors("      1 42710\ntotal 1\n", 0));
        assertEquals("SQLSTATE 42P04: 1", PostgresMajorUpgrade.unexpectedErrors(ALLOWED_ERRORS, 0));
        // nema nijedne greške: restore možda nije ni izveden
        assertEquals("očekivani SQLSTATE 42710 nedostaje", PostgresMajorUpgrade.unexpectedErrors("total 0\n", 0));
        assertEquals("SQLSTATE 42710: 2", PostgresMajorUpgrade.unexpectedErrors("      2 42710\n      1 42P04\ntotal 3\n",
                1));
        assertEquals("sažetak grešaka nije pročitan", PostgresMajorUpgrade.unexpectedErrors("", 1));
    }

    @Test
    void emptyDumpStopsBeforeStop() throws Exception {
        init(COMPOSE);
        emptyDump = true;

        Job job = run("16-alpine");

        // ništa nije premješteno: ishod aborted, bez pažnje i bez zauzeća
        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        assertTrue(cmds.stream().noneMatch(c -> c.equals(STOP_ALL) || c.contains(" stop db")), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains("rn() {")), cmds.toString());
        // ostali kontejneri se ponovno pokreću sa starim composeom
        assertEquals(COMPOSE, nodeCompose());
        assertTrue(cmds.contains(UP_OLD), cmds.toString());
        assertTrue(kept.list("app").stream().noneMatch(e -> e.path().startsWith("/services/")));
        assertTrue(runs.attention("app").isEmpty());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void lowDiskSpaceTouchesNothing() throws Exception {
        init(COMPOSE);
        free = "5000000 5000000 1 " + INODE;

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("Premalo mjesta"), job.snapshot().log());
        List<String> cmds = node.commands();
        assertTrue(cmds.stream().noneMatch(c -> c.contains(" stop") || c.contains("pg_dumpall") || c.contains("rn() {")),
                cmds.toString());
    }

    @Test
    void md5PasswordsRefusedForScramTarget() throws Exception {
        init(COMPOSE);
        md5Roles = 2;
        UpgradePlan plan = service().plan("app", "db", "16-alpine", true);
        assertTrue(plan.warnings().stream().anyMatch(v -> v.code().equals("PG_MD5_PASSWORDS")), plan.warnings()
                .toString());
        assertTrue(plan.warnings().stream().anyMatch(v -> v.code().equals("PG_CONFIG")));

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("2 uloga ima lozinku md5"), job.snapshot().log());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains(" stop") || c.contains("pg_dumpall")));
        assertTrue(runs.attention("app").isEmpty());
    }

    @Test
    void pgdataOutsideMountRefused() throws Exception {
        init(COMPOSE);
        // PGDATA iz .env: podaci nisu u montiranom _data/pg
        oldDataDir = "/srv/pgdata";

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("data_directory /srv/pgdata nije ispod mounta"), job.snapshot().log());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains(" stop") || c.contains("pg_dumpall")));
    }

    @Test
    void failedSwapLeavesDataAndKeepsServiceBusy() throws Exception {
        init(COMPOSE);
        after = "postgres\t0\n";
        swapResult = new ExecResult(6, "", "u _old nije upisani direktorij (drugi inode)");

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int swap = index(cmds, c -> c.contains("FAILED_KEPT"), 0);
        assertTrue(swap > 0, cmds.toString());
        // bez vraćenog direktorija servis se ne pokreće
        assertEquals(-1, index(cmds, c -> c.equals(UP_OLD), swap), cmds.toString());
        // upis prije premještanja (s inodeom) ostaje: pažnja i zauzet servis
        KeptDirs.Entry old = kept.find("edge", OLD).orElseThrow();
        assertEquals(KeptDirs.RUNNING, old.reason());
        assertEquals(INODE, old.inode());
        assertEquals(KeptDirs.NEVER, old.until());
        assertTrue(kept.list("app").stream().noneMatch(e -> e.path().equals(FAILED)));
        assertTrue(kept.attention("app").stream().anyMatch(a -> a.contains(OLD) && a.contains(DUMP_DIR)),
                kept.attention("app").toString());
        assertTrue(busy.reason("app").orElse("").startsWith(KeptDirs.GUARD_REASON), busy.reason("app").toString());
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> busy.checkFree("app"));
        assertEquals(1, runs.attention("app").size());

        // potvrda bez vraćenog direktorija na nodeu: 409, servis ostaje zauzet
        assertThrows(PgMajorUnresolvedException.class, () -> kept.releasePgMajor("app", "app"));
        assertTrue(busy.reason("app").orElse("").startsWith(KeptDirs.GUARD_REASON));

        // korisnik je vratio direktorij: upis ostaje bez roka (informativna pažnja), servis je slobodan
        verdict = "BACK";
        kept.releasePgMajor("app", "app");
        assertTrue(busy.reason("app").isEmpty());
        assertEquals(KeptDirs.INTERRUPTED, kept.find("edge", OLD).orElseThrow().reason());
        assertTrue(kept.attention("app").stream().allMatch(a -> a.contains("ne briše se automatski")),
                kept.attention("app").toString());
    }

    @Test
    void halfFailedSwapRecordsFailedDirWithoutDeadline() throws Exception {
        init(COMPOSE);
        after = "postgres\t0\n";
        // novi direktorij je već u -failed-, a vraćanje starog nije uspjelo
        swapResult = new ExecResult(1, "FAILED_KEPT\n", "rename: Permission denied");

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertEquals(KeptDirs.NEVER, kept.find("edge", FAILED).orElseThrow().until());
        assertEquals(KeptDirs.RUNNING, kept.find("edge", OLD).orElseThrow().reason());
    }

    @Test
    void inodeChangedBeforeMoveRestartsServiceAndKeepsNothingRunning() throws Exception {
        init(COMPOSE);
        moveResult = new ExecResult(PostgresMajorUpgrade.NOT_MOVED_EXIT, "", "direktorij podataka nije onaj provjereni");

        Job job = run("16-alpine");

        // ništa nije premješteno: servis radi sa starim composeom, bez čuvara i bez pažnje
        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int mv = index(cmds, c -> c.contains("mkdir -m 700 -- " + DATA), 0);
        assertTrue(mv > 0 && index(cmds, c -> c.equals(UP_OLD), mv) > mv, cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains("FAILED_KEPT")), cmds.toString());
        assertTrue(kept.find("edge", OLD).isEmpty());
        assertTrue(busy.reason("app").isEmpty());
        assertTrue(runs.attention("app").isEmpty());
        assertEquals(COMPOSE, nodeCompose());
    }

    @Test
    void sshDropMidJobRollsBackOverFreshConnection() throws Exception {
        init(COMPOSE);
        // veza puca na up -d svih kontejnera, pa još jednom na stopu u prvom pokušaju povratka
        dropOn = c -> c.equals(UP) || c.equals(STOP_ALL) && restored;
        drops.set(2);

        Job job = run("16-alpine");

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        assertEquals(1, cmds.stream().filter(c -> c.contains("FAILED_KEPT")).count(), cmds.toString());
        assertTrue(cmds.contains(UP_OLD));
        assertTrue(opened.get() >= 3, "nova veza za povratak: " + opened.get());
        assertTrue(kept.list("app").stream().noneMatch(e -> e.reason().equals(KeptDirs.RUNNING)));
    }

    @Test
    void unhealthyOldImageAfterSwapIsFailedAndNothingScheduled() throws Exception {
        init(COMPOSE);
        after = "postgres\t0\n";
        oldUnhealthyAfterSwap = true;

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(node.commands().contains(UP_OLD));
        // podaci su vraćeni; novi direktorij i dump ostaju bez roka (ne brišu se automatski)
        assertTrue(kept.find("edge", OLD).isEmpty());
        assertEquals(KeptDirs.NEVER, kept.find("edge", FAILED).orElseThrow().until());
        assertEquals(KeptDirs.NEVER, kept.find("edge", DUMP_DIR).orElseThrow().until());
        assertTrue(busy.reason("app").isEmpty());
        assertEquals(1, runs.attention("app").size());
    }

    @Test
    void ambiguousPushKeepsNewVersionAndServiceGuardedUntilReconciled() throws Exception {
        init(COMPOSE);
        java.util.concurrent.atomic.AtomicBoolean pushed = new java.util.concurrent.atomic.AtomicBoolean();
        net.slavus.spaas.repo.JGitStore store = repo.store;
        // push javi grešku nakon što ga je remote primio, a provjera remotea više ne radi
        git = new net.slavus.spaas.repo.GitStore() {
            public String head() { return store.head(); }
            public Optional<byte[]> read(String path) { return store.read(path); }
            public Optional<byte[]> readAt(String commit, String path) { return store.readAt(commit, path); }
            public List<String> list(String dir) { return store.list(dir); }
            public List<String> listTree() { return store.listTree(); }
            public String commit(Map<String, byte[]> writes, java.util.Set<String> deletes, String message,
                    String author) {
                return store.commit(writes, deletes, message, author);
            }
            public void push() throws net.slavus.spaas.repo.PushRejectedException {
                store.push();
                pushed.set(true);
                throw new IllegalStateException("veza prekinuta nakon pusha");
            }
            public net.slavus.spaas.repo.SyncResult fetchAndFastForward() {
                if (pushed.get()) throw new IllegalStateException("remote nedostupan");
                return store.fetchAndFastForward();
            }
            public net.slavus.spaas.repo.SyncResult resetToRemote() { return store.resetToRemote(); }
            public List<String> drainRemoteChanges() { return store.drainRemoteChanges(); }
            public void resetHard(String commit) { store.resetHard(commit); }
            public List<CommitInfo> log(int limit, String pathPrefix) { return store.log(limit, pathPrefix); }
            public String diff(String commit) { return store.diff(commit); }
            public List<String> changedPaths(String commit) { return store.changedPaths(commit); }
        };

        Job job = run("16-alpine");

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        // nema povratka: stari direktorij se ne vraća dok se ishod ne razjasni
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("FAILED_KEPT")), node.commands().toString());
        assertTrue(job.snapshot().log().contains("Ishod pusha nije poznat"), job.snapshot().log());
        assertEquals(1, runs.attention("app").size());
        // upisi ostaju nedovršeni, a lokalni git ima commit s oznakom posla: usklađivanje pušta servis
        assertEquals(KeptDirs.RUNNING, kept.find("edge", OLD).orElseThrow().reason());
        assertTrue(busy.reason("app").orElse("").startsWith(KeptDirs.GUARD_REASON));
        // remote je opet dostupan: potvrda dohvaća commit s oznakom posla i pušta servis bez provjere na nodeu
        pushed.set(false);
        kept.releasePgMajor("app", "app");
        assertEquals(PostgresMajorUpgrade.REASON, kept.find("edge", OLD).orElseThrow().reason());
        assertEquals(LocalDate.of(2026, 11, 17), kept.find("edge", OLD).orElseThrow().until());
        assertTrue(busy.reason("app").isEmpty());
    }

    @Test
    void keptForSevenDays() throws Exception {
        init(COMPOSE);

        Job job = run("16-alpine");

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        List<KeptDirs.Entry> entries = kept.list("app");
        assertEquals(List.of(OLD, DUMP_DIR), entries.stream().map(KeptDirs.Entry::path).toList());
        for (KeptDirs.Entry e : entries) {
            assertEquals(LocalDate.of(2026, 11, 17), e.until());
            assertEquals("pg-major", e.reason());
            assertEquals("edge", e.node());
        }
    }

    @Test
    void dataDirOutsideDataIsRefused() throws Exception {
        init(COMPOSE.replace("- ./_data/pg:/var/lib/postgresql/data", "- pgdata:/var/lib/postgresql/data"));

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().start("app", "db", "16-alpine", true, repo.store.head(), "ana"));

        assertEquals("PG_DATA_UNSUPPORTED", e.violations().getFirst().code());
        assertTrue(node.commands().isEmpty());
        assertTrue(nodeOps.all().isEmpty());
    }
}
