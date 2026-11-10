package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class VerifyServiceTest {

    static final String COMPOSE = RestoreServiceTest.COMPOSE;
    static final String FILES_ONLY = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/web:/usr/share/nginx/html"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
            """;
    static final String PS = RestoreServiceTest.PS;
    static final String TS = "20261109T010203Z";
    static final String OLDER_TS = "20261108T010203Z";
    static final String ISO = "2026-11-09T01:02:03Z";
    static final String WORK = "/backups/alfa/.verify-" + TS;
    static final String DIR = "/services/.verify/alfa";
    static final String VCMD = "docker compose -f /services/.verify/alfa/compose.yml --project-name alfa-verify";
    /** Subota 7. 11. 2026. */
    static final Instant SATURDAY_0300 = Instant.parse("2026-11-07T03:00:00Z");

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    JobService jobs;
    SQLiteDataSource ds;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    final ServiceBusy busy = new ServiceBusy();
    String verifyOut = "ok 7";
    int verifyExit = 0;
    String listing = OLDER_TS + "\n" + TS + "\nnije-snimka\n";
    String markerOut = "";
    String composeLs = "[]";
    String diskFree = "999999999999";
    String ps = PS;
    Instant now = Instant.parse("2026-11-07T06:00:00Z");

    @BeforeEach
    void setUp() throws Exception {
        ds = TestDb.create(tmp.resolve("t.db"));
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        remoteCommit(Map.of(
                "cluster.yml", bytes("""
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        """),
                "nodes/edge.yml", bytes("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"),
                "cluster/recipients.txt", bytes("# primatelji\n\n" + age.recipient() + "\n"),
                "services/alfa/compose.yml", bytes(COMPOSE),
                "services/alfa/app.yml", RepoYaml.write(RestoreServiceTest.spec()),
                "services/alfa/.env.age", encrypt("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=nova123\n")));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        edge = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> c.contains(BackupScript.RESTORE_MARKER), () -> new ExecResult(0, markerOut, ""))
                .when(c -> c.contains("/backups/alfa/*/"), () -> new ExecResult(0, listing, ""))
                .when(c -> c.contains("jq -e"), () -> new ExecResult(verifyExit, verifyOut, ""))
                .when(c -> c.contains("ps --format json"), () -> new ExecResult(0, ps, ""))
                .when(c -> c.equals(VerifyService.COMPOSE_LS), () -> new ExecResult(0, composeLs, ""))
                .when(c -> c.contains("df -PB1"), () -> new ExecResult(0, diskFree + "\n", ""));
        seedSnapshot(COMPOSE);
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    private void seedSnapshot(String compose) {
        String manifest = """
                {"service":"alfa","ts":"%s","commit":"abc","mode":"online",
                 "images":{},"strategies":{"web":"files","db":"postgres"},
                 "files":{"config/compose.yml":"%s","config/app.yml":"%s","config/env.age":"%s",
                   "db/db-alfa.dump":"%s","db/db-globals.sql":"%s","data/web/index.html":"%s"},
                 "sizeBytes":100}
                """.formatted(ISO, h('1'), h('2'), h('3'), h('4'), h('5'), h('6'));
        edge.seed(WORK + "/manifest.json", bytes(manifest))
                .seed(WORK + "/config/compose.yml", bytes(compose))
                .seed(WORK + "/config/app.yml", RepoYaml.write(RestoreServiceTest.spec()))
                .seed(WORK + "/config/env.age", encrypt("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=stara123\n"));
    }

    private VerifyService service() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        BackupStatusService status = new BackupStatusService(store, n -> edge, ds, new BackupInstallErrors(ds), jobs,
                () -> now);
        return new VerifyService(store, n -> edge, jobs, status, busy, ds, crypto, age::identity, deployer,
                () -> now);
    }

    private Job.Snapshot verify() {
        String id = service().start("alfa", "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job.snapshot();
    }

    // ---- brief ----

    @Test
    void verifyDeploysOutsideGitAndAlwaysCleansUp() throws Exception {
        String head = store.head();

        Job.Snapshot job = verify();

        assertEquals(Job.OK, job.status(), job.log());
        assertEquals(head, remote().head(), "nema commita");
        assertFalse(remote().read("services/alfa-verify/app.yml").isPresent());
        // datoteke kopije samo u <base>/.verify/alfa
        List<String> written = edge.writes().stream().map(RecordingExecutor.Event::path).toList();
        assertTrue(written.containsAll(List.of(DIR + "/compose.yml", DIR + "/app.yml", DIR + "/.env")),
                written.toString());
        assertTrue(written.stream().allMatch(p -> p.startsWith(DIR + "/")), written.toString());
        String env = new String(edge.read(DIR + "/.env").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(env.contains("stara123"), "produkcijski .env iz snimke");
        // nijedna naredba nad originalom (projekt alfa, direktorij /services/alfa) ni Caddyjem
        for (String c : commands()) {
            assertFalse(c.matches("(?s).*--project-name alfa( .*)?$"), c);
            assertFalse(c.matches("(?s).*-p alfa( .*)?$"), c);
            assertFalse(c.contains("/services/alfa/"), c);
            assertFalse(c.contains("caddy"), c);
        }
        // vraćanje kao u Tasku 7, u kopiju: tvrda kopija, sha256, datoteke, baze, up i zdravlje
        int cp = indexOf(c -> c.contains("cp -al -- /backups/alfa/" + TS + " " + WORK));
        int sha = indexOf(c -> c.contains("jq -e"));
        int rsync = indexOf(c -> c.contains("rsync -a --delete") && c.contains(DIR + "/_data/web/"));
        int upDb = indexOf(c -> c.equals(VCMD + " up -d db"));
        int restore = indexOf(c -> c.contains("pg_restore --clean --if-exists") && c.contains(VCMD + " exec -T db"));
        int up = indexOf(c -> c.equals(VCMD + " up -d"));
        assertTrue(cp >= 0 && cp < sha && sha < rsync && rsync < upDb && upDb < restore && restore < up,
                commands().toString());
        assertTrue(written.indexOf(DIR + "/compose.yml") >= 0);
        // čišćenje na kraju, uvijek: down -v pa rm -rf kopije i radnog direktorija
        int down = lastIndexOf(c -> c.contains(VCMD + " down -v"));
        int rmDir = lastIndexOf(c -> c.contains("rm -rf -- " + DIR));
        int rmWork = lastIndexOf(c -> c.contains("rm -rf -- " + WORK));
        assertTrue(up < down && down < rmDir && down < rmWork, commands().toString());
        assertTrue(busy.reason("alfa").isEmpty(), "original nije zauzet");
        assertTrue(job.log().contains("produkcijskim .env"), "upozorenje o vanjskim integracijama: " + job.log());
    }

    @Test
    void successMarksVerified() throws Exception {
        insertSnapshotRow(ISO);
        insertSnapshotRow("2026-11-08T01:02:03Z");

        Job.Snapshot job = verify();

        assertEquals(Job.OK, job.status(), job.log());
        assertTrue(verified(ISO), "zadnja lokalna snimka je provjerena");
        assertFalse(verified("2026-11-08T01:02:03Z"));
        assertTrue(service().attention("alfa").isEmpty());
        assertTrue(job.log().contains(ISO), job.log());
    }

    /** Bez lokalne snimke provjera prvo napravi snimku s povodom {@code verify}, pa provjeri nju. */
    @Test
    void withoutLocalSnapshotVerifyTakesOneWithReasonVerify() throws Exception {
        listing = "";
        edge.when(c -> c.contains("SPAAS_REASON=verify"), () -> {
            listing = TS + "\n";
            edge.seed("/backups/alfa/last.json", bytes("{\"ts\":\"" + ISO + "\",\"status\":\"ok\"}"));
            return new ExecResult(0, "", "");
        });

        Job.Snapshot job = verify();

        assertEquals(Job.OK, job.status(), job.log());
        assertTrue(edge.commands().stream().anyMatch(c -> c.startsWith("docker exec ") && c.contains("SPAAS_REASON=verify")
                && c.endsWith("/alfa.sh")), edge.commands().toString());
        assertTrue(job.log().contains(ISO), job.log());
    }

    /**
     * Zakazana provjera (korisnik spaas) bez lokalne snimke ne pokreće backup (app-stop bi zaustavio servis u
     * subotu ujutro): preskače se, a servis dobiva upozorenje dok ručna provjera ne uspije.
     */
    @Test
    void scheduledVerifyWithoutLocalSnapshotSkipsWithAttentionInsteadOfBackup() throws Exception {
        listing = "";
        String id = service().start("alfa", VerifyService.SCHEDULER_USER);
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("SPAAS_REASON=verify")),
                edge.commands().toString());
        assertTrue(job.snapshot().log().contains("Preskočeno"), job.snapshot().log());
        BackupStatusService status = new BackupStatusService(store, n -> edge, ds, new BackupInstallErrors(ds), jobs,
                () -> now);
        assertTrue(status.attention("alfa").stream().anyMatch(a -> a.contains("nema lokalne snimke")),
                status.attention("alfa").toString());

        // ručna provjera i dalje radi snimku s povodom verify; uspjeh briše upozorenje
        edge.when(c -> c.contains("SPAAS_REASON=verify"), () -> {
            listing = TS + "\n";
            edge.seed("/backups/alfa/last.json", bytes("{\"ts\":\"" + ISO + "\",\"status\":\"ok\"}"));
            return new ExecResult(0, "", "");
        });
        now = now.plusSeconds(60);
        assertEquals(Job.OK, verify().status());
        assertTrue(status.attention("alfa").stream().noneMatch(a -> a.contains("nema lokalne snimke")),
                status.attention("alfa").toString());
    }

    @Test
    void failureRaisesAttentionAndStillCleansUp() throws Exception {
        insertSnapshotRow(ISO);
        ps = """
                {"Service":"web","State":"running","Health":""}
                {"Service":"db","State":"running","Health":"unhealthy"}
                """;

        Job.Snapshot job = verify();

        assertEquals(Job.FAILED, job.status());
        assertFalse(verified(ISO));
        List<String> attention = service().attention("alfa");
        assertEquals(1, attention.size(), attention.toString());
        assertTrue(attention.get(0).startsWith("provjera vraćanja nije uspjela"), attention.toString());
        BackupStatusService status = new BackupStatusService(store, n -> edge, ds, new BackupInstallErrors(ds), jobs,
                () -> now);
        assertTrue(status.attention("alfa").stream().anyMatch(a -> a.startsWith("provjera vraćanja")),
                "pažnja u sažetku backupa");
        int down = lastIndexOf(c -> c.contains(VCMD + " down -v"));
        int rmDir = lastIndexOf(c -> c.contains("rm -rf -- " + DIR));
        assertTrue(down > indexOf(c -> c.contains("ps --format json")) && rmDir > down, commands().toString());
    }

    @Test
    void noPublishedPortsInVerifyCopy() {
        String withPorts = COMPOSE.replace("networks: [internal, edge]",
                "networks: [internal, edge]\n    ports: [\"8080:80\", \"10.0.0.1:5432:5432\"]\n"
                        + "    container_name: alfa-web");
        seedSnapshot(withPorts);

        Job.Snapshot job = verify();

        assertEquals(Job.OK, job.status(), job.log());
        ComposeFile cf = ComposeFile.parse(edge.read(DIR + "/compose.yml").orElseThrow());
        String yaml = new String(cf.toYaml(), StandardCharsets.UTF_8);
        for (String c : cf.containers()) {
            assertTrue(cf.ports(c).isEmpty(), c);
            assertFalse(cf.networks(c).contains("edge"), c);
        }
        assertFalse(yaml.contains("container_name"), yaml);
        assertFalse(yaml.contains("edge"), yaml);
        ServiceSpec spec = RepoYaml.read(edge.read(DIR + "/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals("alfa-verify", spec.name());
        assertNull(spec.domain());
        assertNull(spec.hostPort());
        assertNull(spec.expose());
        assertFalse(commands().stream().anyMatch(c -> c.contains("docker network create edge")));
        for (String c : cf.containers()) {
            assertEquals("no", cf.restart(c), "kopija se ne pokreće sama nakon restarta noda: " + c);
        }
    }

    // ---- dodatno ----

    @Test
    void leftoversOfCrashedVerifyAreRemovedFirst() {
        Job.Snapshot job = verify();

        assertEquals(Job.OK, job.status(), job.log());
        int down = indexOf(c -> c.contains("down -v") && c.contains("alfa-verify"));
        int rmDir = indexOf(c -> c.contains("rm -rf -- " + DIR));
        int rmWork = indexOf(c -> c.contains("rm -rf -- /backups/alfa/.verify-*"));
        int list = indexOf(c -> c.contains("/backups/alfa/*/"));
        assertTrue(down >= 0 && down < rmDir && rmDir < list && rmWork >= 0 && rmWork < list, commands().toString());
        // prethodni pad mogao je ostaviti i kontejnere bez compose.yml: down i samo po imenu projekta
        assertTrue(commands().get(down).contains("docker compose --project-name alfa-verify down -v"),
                commands().get(down));
    }

    @Test
    void verifyDirIsValidatedBeforeRemoval() {
        assertEquals(DIR, VerifyService.verifyDir("/services", "alfa"));
        assertEquals(DIR, VerifyService.verifyDir("/services/", "alfa"));
        assertEquals("/srv/apps/.verify/beta-2", VerifyService.verifyDir("/srv/apps", "beta-2"));
        for (String base : new String[] {null, "", "/", "//", "services", "./services", "/srv/../etc", "/srv/./x",
                "/srv//x", "/srv/x y", "/srv/$(id)", "/srv/x\n"}) {
            assertThrows(IllegalArgumentException.class, () -> VerifyService.verifyDir(base, "alfa"), base);
        }
        for (String svc : new String[] {null, "", "..", ".", "../alfa", "alfa/..", "a/b", "Alfa", "-x"}) {
            assertThrows(IllegalArgumentException.class, () -> VerifyService.verifyDir("/services", svc), svc);
        }
    }

    @Test
    void unsafeBasePathRefusedBeforeAnyRemoval() throws Exception {
        remoteCommit(Map.of("nodes/edge.yml", bytes("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"
                + "basePath: /\n")));
        store.fetchAndFastForward();

        Job.Snapshot job = verify();

        assertEquals(Job.FAILED, job.status());
        assertFalse(commands().stream().anyMatch(c -> c.contains("rm -rf") || c.contains("docker compose")),
                commands().toString());
    }

    @Test
    void skippedWhileRestoreOfServiceRuns() throws Exception {
        // vraćanje u ovom kontroleru: servis je zauzet
        assertTrue(busy.claim("alfa", "vraćanje backupa u tijeku"));
        VerifyService s = service();
        assertThrows(ServiceBusyException.class, () -> s.start("alfa", "ana"));
        assertTrue(commands().isEmpty(), commands().toString());
        now = SATURDAY_0300.plus(Duration.ofHours(4));
        assertTrue(s.runDue().isEmpty(), "raspored preskače zauzeti servis");
        assertTrue(work().isEmpty(), commands().toString());
        busy.release("alfa");

        // oznaka vraćanja na nodeu (vraćanje iz drugog procesa ili prije pada kontrolera, mlađa od 12 h)
        markerOut = "RESTORE_RUNNING";
        Job.Snapshot job = verify();

        assertEquals(Job.OK, job.status(), "preskočena provjera nije neuspjeli posao");
        assertTrue(job.log().contains("vraćanje"), job.log());
        assertFalse(work().stream().anyMatch(c -> c.contains("docker compose") || c.contains("rm -rf")
                || c.contains("cp -al")), commands().toString());
        assertTrue(service().attention("alfa").isEmpty(), "preskakanje nije neuspjeh");
        assertEquals(0, verifyRows(), "nije zapisan pokušaj, raspored ponavlja kasnije");
    }

    @Test
    void manifestMismatchFailsBeforeDeployAndCleansUp() {
        verifyExit = 3;
        verifyOut = "MANIFEST_MISMATCH: kontrolni zbroj se ne slaže: db/db-alfa.dump\n";

        Job.Snapshot job = verify();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("MANIFEST_MISMATCH"), job.log());
        assertTrue(edge.writes().isEmpty(), "ništa se ne podiže");
        assertFalse(commands().stream().anyMatch(c -> c.contains(" up -d")));
        assertTrue(commands().get(commands().size() - 1).contains("rm -rf -- " + WORK)
                || commands().get(commands().size() - 1).contains("rm -rf -- " + DIR), commands().toString());
        assertTrue(lastIndexOf(c -> c.contains("down -v")) > indexOf(c -> c.contains("jq -e")));
        assertFalse(service().attention("alfa").isEmpty());
    }

    @Test
    void snapshotComposeThatCannotBeIsolatedIsRefused() {
        // pravila izolacije: VerifyIsolationTest; ovdje da odbijanje dolazi prije podizanja kopije
        seedSnapshot(COMPOSE.replace("./_data/web:", "/srv/shared:"));
        Job.Snapshot job = verify();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("/srv/shared"), job.log());
        assertTrue(edge.writes().isEmpty(), "kopija se ne podiže");
        assertTrue(lastIndexOf(c -> c.contains("rm -rf -- " + DIR)) > indexOf(c -> c.contains("jq -e")));
    }

    @Test
    void existingServiceNamedLikeVerifyProjectIsRefused() throws Exception {
        remoteCommit(Map.of("services/alfa-verify/compose.yml", bytes(FILES_ONLY),
                "services/alfa-verify/app.yml", RepoYaml.write(new ServiceSpec("alfa-verify", "edge", null, null,
                        null, null, null, null))));
        store.fetchAndFastForward();

        Job.Snapshot job = verify();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("alfa-verify"), job.log());
        assertFalse(commands().stream().anyMatch(c -> c.contains("docker compose")), commands().toString());
    }

    // ---- fix round 1 ----

    @Test
    void sweepRemovesLeftoverVerifyCopiesOfRepoServicesOnly() throws Exception {
        remoteCommit(Map.of(
                "services/gama-verify/compose.yml", bytes(FILES_ONLY),
                "services/gama-verify/app.yml", RepoYaml.write(new ServiceSpec("gama-verify", "edge", null, null,
                        null, null, null, null)),
                "services/gama/compose.yml", bytes(FILES_ONLY),
                "services/gama/app.yml", RepoYaml.write(new ServiceSpec("gama", "edge", null, null, null, null, null,
                        null))));
        store.fetchAndFastForward();
        composeLs = "[{\"Name\":\"alfa-verify\",\"Status\":\"running(2)\"},{\"Name\":\"alfa\"},"
                + "{\"Name\":\"nema-verify\"},{\"Name\":\"gama-verify\"},{\"Name\":\"caddy\"}]";

        assertEquals(List.of("alfa-verify"), service().sweepLeftovers());

        int down = indexOf(c -> c.contains("down -v --remove-orphans") && c.contains("alfa-verify"));
        int rm = indexOf(c -> c.contains("rm -rf -- " + DIR) && c.contains("rm -rf -- /backups/alfa/.verify-*"));
        assertTrue(down >= 0 && rm > down, commands().toString());
        // ni servis iz repoa koji se zove <x>-verify, ni projekt bez servisa u repou, ni original
        assertFalse(commands().stream().anyMatch(c -> c.contains("gama-verify") || c.contains("nema-verify")
                || c.contains("--project-name alfa ") || c.contains("/services/gama")), commands().toString());
    }

    @Test
    void sweepSkipsVerifyThatIsRunning() throws Exception {
        java.util.concurrent.CountDownLatch up = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        edge.when(c -> c.equals(VCMD + " up -d"), () -> {
            up.countDown();
            try {
                go.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "", "");
        });
        composeLs = "[{\"Name\":\"alfa-verify\"}]";
        VerifyService s = service();
        String id = s.start("alfa", "ana");
        assertTrue(up.await(20, java.util.concurrent.TimeUnit.SECONDS));
        try {
            assertEquals(List.of(), s.sweepLeftovers(), "kopija koja se upravo provjerava se ne dira");
        } finally {
            go.countDown();
        }
        assertTrue(jobs.get(id).orElseThrow().await(Duration.ofSeconds(30)));
        assertEquals(Job.OK, jobs.get(id).orElseThrow().status());
    }

    @Test
    void sweepToleratesUnreachableNode() throws Exception {
        VerifyService s = new VerifyService(store, n -> {
            throw new IllegalStateException("node nedostupan");
        }, jobs, null, busy, ds, crypto, age::identity, null, () -> now);
        assertEquals(List.of(), s.sweepLeftovers());
    }

    @Test
    void notEnoughDiskSpaceRefusesBeforeCopy() {
        diskFree = "1000";

        Job.Snapshot job = verify();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("slobodnog prostora"), job.log());
        assertTrue(edge.writes().isEmpty(), "kopija se ne podiže");
        assertTrue(any("df -PB1"), commands().toString());
        assertTrue(lastIndexOf(c -> c.contains("rm -rf -- " + DIR)) > indexOf(c -> c.contains("df -PB1")));
    }

    @Test
    void attentionIgnoresSkippedRunsAndDisabledVerify() throws Exception {
        insertVerifyRow("alfa", "2026-11-07T03:40:00Z", "failed");
        insertVerifyRow("alfa", "2026-11-07T04:00:00Z", "skipped");
        BackupStatusService status = new BackupStatusService(store, n -> edge, ds, new BackupInstallErrors(ds), jobs,
                () -> now);
        assertTrue(status.attention("alfa").stream().anyMatch(a -> a.startsWith("provjera vraćanja")),
                "preskakanje ne skriva neuspjeh");

        remoteCommit(Map.of("services/alfa/app.yml", RepoYaml.write(new ServiceSpec("alfa", "edge", null,
                "alfa.test.local", new ServiceSpec.Expose("web", 80), null, backup("off"), null))));
        store.fetchAndFastForward();
        assertFalse(status.attention("alfa").stream().anyMatch(a -> a.startsWith("provjera vraćanja")),
                "isključena provjera nije pažnja");
    }

    @Test
    void failedOutcomeRecordDoesNotRepeatVerifyAllSaturday() throws Exception {
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            st.execute("DROP TABLE backup_verify");
        }
        VerifyService s = service();
        now = VerifyService.dueAt("alfa", SATURDAY_0300).plusSeconds(60);

        assertEquals(List.of("alfa"), s.runDue());
        int after = work().size();
        now = now.plus(Duration.ofMinutes(5));
        assertEquals(List.of(), s.runDue(), "pokušaj zapamćen u memoriji");
        assertEquals(after, work().size());
    }

    // ---- raspored ----

    @Test
    void verifyDefaultsToWeeklyForServicesWithDatabase() {
        ComposeFile withDb = ComposeFile.parse(bytes(COMPOSE));
        ComposeFile filesOnly = ComposeFile.parse(bytes(FILES_ONLY));
        assertTrue(VerifyService.enabled(spec(null), withDb));
        assertFalse(VerifyService.enabled(spec(null), filesOnly));
        assertTrue(VerifyService.enabled(spec("weekly"), filesOnly));
        assertFalse(VerifyService.enabled(spec("off"), withDb));
        // YAML 1.1: neizravno off može doći i kao false
        ServiceSpec fromYaml = RepoYaml.read(bytes("name: alfa\nnode: edge\nbackup:\n  verify: off\n"),
                ServiceSpec.class);
        assertFalse(VerifyService.enabled(fromYaml, withDb), String.valueOf(fromYaml.backup()));
        assertThrows(IllegalArgumentException.class, () -> VerifyService.verifySetting(backup("monthly")));
        // nepoznata vrijednost se vidi kao greška instalacije backupa (BackupPlanner)
        assertThrows(IllegalArgumentException.class, () -> BackupPlanner.plan(spec("dnevno"), withDb,
                BackupPlannerTest.CLUSTER, BackupPlannerTest.node(null), "abc"));
        assertDoesNotThrow(() -> BackupPlanner.plan(spec("off"), withDb, BackupPlannerTest.CLUSTER,
                BackupPlannerTest.node(null), "abc"));
    }

    @Test
    void scheduleIsSaturdayMorningWithDeterministicOffset() {
        for (String svc : List.of("alfa", "beta", "nextcloud", "a-very-long-service-name-30")) {
            Instant due = VerifyService.dueAt(svc, Instant.parse("2026-11-07T10:00:00Z"));
            assertEquals(due, VerifyService.dueAt(svc, Instant.parse("2026-11-07T23:59:00Z")), "deterministički");
            assertFalse(due.isBefore(Instant.parse("2026-11-07T03:30:00Z")), svc + " " + due);
            assertTrue(due.isBefore(Instant.parse("2026-11-07T03:30:00Z").plus(
                    Duration.ofMinutes(VerifyService.MAX_OFFSET_MINUTES))), svc + " " + due);
        }
        List<Integer> offsets = new ArrayList<>();
        for (String svc : List.of("alfa", "beta", "gama", "delta", "epsilon")) {
            offsets.add(VerifyService.minuteOffset(svc));
        }
        assertTrue(offsets.stream().distinct().count() > 1, "pomak ovisi o imenu: " + offsets);
    }

    @Test
    void scheduledRunVerifiesEnabledServicesOncePerSaturday() throws Exception {
        remoteCommit(Map.of(
                "services/beta/compose.yml", bytes(FILES_ONLY),
                "services/beta/app.yml", RepoYaml.write(new ServiceSpec("beta", "edge", null, null, null, null, null,
                        null)),
                "services/gama/compose.yml", bytes(COMPOSE),
                "services/gama/app.yml", RepoYaml.write(new ServiceSpec("gama", "edge", null, null, null, null,
                        backup("off"), null))));
        store.fetchAndFastForward();
        VerifyService s = service();

        now = SATURDAY_0300; // prije 03:30
        assertEquals(List.of(), s.runDue());
        assertTrue(work().isEmpty(), commands().toString());
        assertTrue(any("docker compose ls --all --format json"), "svaki tick čisti zaostale kopije");

        now = VerifyService.dueAt("alfa", SATURDAY_0300).plusSeconds(60);
        assertEquals(List.of("alfa"), s.runDue(), "samo servis s bazom; beta nema bazu, gama je isključen");
        assertTrue(any(VCMD + " up -d"));
        int after = work().size();
        now = now.plus(Duration.ofMinutes(5));
        assertEquals(List.of(), s.runDue(), "jednom po suboti");
        assertEquals(after, work().size());
    }

    // ---- pomoćno ----

    static ServiceSpec spec(String verify) {
        return new ServiceSpec("alfa", "edge", null, null, null, null, verify == null ? null : backup(verify), null);
    }

    static ServiceSpec.Backup backup(String verify) {
        return new ServiceSpec.Backup(null, null, null, verify, null, null);
    }

    private void insertSnapshotRow(String ts) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO backup_snapshot(service, ts, status,"
                        + " location, verified) VALUES ('alfa', ?, 'ok', 'local', 0)")) {
            ps.setString(1, ts);
            ps.executeUpdate();
        }
    }

    private void insertVerifyRow(String svc, String ts, String status) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT INTO backup_verify(service, ts, status, output)"
                        + " VALUES (?, ?, ?, 'zdravlje nije prošlo')")) {
            ps.setString(1, svc);
            ps.setString(2, ts);
            ps.setString(3, status);
            ps.executeUpdate();
        }
    }

    private boolean verified(String ts) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT verified FROM backup_snapshot WHERE service ="
                        + " 'alfa' AND ts = ?")) {
            ps.setString(1, ts);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    private int verifyRows() throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM backup_verify");
                ResultSet rs = ps.executeQuery()) {
            return rs.getInt(1);
        }
    }

    private List<String> commands() {
        return edge.commands();
    }

    /** Naredbe bez popisa compose projekata (čišćenje zaostalih kopija na svakom ticku rasporeda). */
    private List<String> work() {
        return commands().stream().filter(c -> !c.equals(VerifyService.COMPOSE_LS)).toList();
    }

    private int indexOf(Predicate<String> p) {
        List<String> c = commands();
        for (int i = 0; i < c.size(); i++) {
            if (p.test(c.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private int lastIndexOf(Predicate<String> p) {
        List<String> c = commands();
        for (int i = c.size() - 1; i >= 0; i--) {
            if (p.test(c.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private boolean any(String substring) {
        return commands().stream().anyMatch(c -> c.contains(substring));
    }

    private static String h(char c) {
        return String.valueOf(c).repeat(64);
    }

    private byte[] encrypt(String plain) {
        return crypto.encrypt(bytes(plain), List.of(age.recipient()));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private void remoteCommit(Map<String, byte[]> files) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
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
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }
}
