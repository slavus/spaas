package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.DeletedServices;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Brisanje servisa sa završnim backupom i otpuštanje preuzetog ({@link ServiceRemoval}). */
class ServiceRemovalTest {

    static final String COMPOSE = """
            services:
              n8n:
                image: n8nio/n8n:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                volumes: ["./_data/n8n:/home/node/.n8n"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
              edge:
                external: true
            """;
    static final String PS = "{\"Service\":\"n8n\",\"State\":\"running\",\"Health\":\"\"}\n";
    static final Instant NOW = Instant.parse("2026-11-09T10:00:00Z");
    /** NOW + 30 dana */
    static final String KEEP_UNTIL = "20261209";
    static final String FINAL = "docker exec -e SPAAS_MODE=full-stop -e SPAAS_IGNORE_RESTORE_MARKER=1"
            + " -e SPAAS_KEEP_UNTIL=" + KEEP_UNTIL + " -e SPAAS_REASON=final spaas-node /etc/spaas/backup/n8n.sh";
    static final String SNAP_TS = "20261109T100500Z";
    static final String CMD = "docker compose -f /services/n8n/compose.yml --project-name n8n";
    static final String MARKER = "/backups/n8n/.restore-running";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    ApplyState applyState;
    DataSource ds;
    JobService jobs;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    final ServiceBusy busy = new ServiceBusy();
    final NodeOps nodeOps = new NodeOps();
    volatile boolean finalFails;
    volatile boolean finalUnmarked;
    volatile int sameFsExit;
    volatile boolean downFails;
    volatile boolean moveThrows;

    @BeforeEach
    void setUp() throws Exception {
        ds = TestDb.create(tmp.resolve("t.db"));
        applyState = new ApplyState(ds);
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        remoteCommit(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        """,
                "nodes/edge.yml", """
                        name: edge
                        address: 127.0.0.1
                        hostKey: SHA256:x
                        """,
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> downFails && c.equals(CMD + " down"), () -> new ExecResult(1, "", "down pukao"))
                .when(c -> moveThrows && c.contains("mv -T"), () -> {
                    throw new IllegalStateException("SSH veza prekinuta");
                })
                .when("ps --format json", new ExecResult(0, PS, ""))
                .when(c -> c.contains("stat -c %d"), () -> new ExecResult(sameFsExit,
                        sameFsExit == 0 ? "" : "DIFFERENT_FS", ""))
                // skripta backupa: last.json s novim ts; završna snimka nosi oznaku .keep-until
                .when(c -> c.equals(FINAL), () -> {
                    edge.seed("/backups/n8n/last.json", bytes("{\"ts\":\"2026-11-09T10:05:00Z\",\"status\":\""
                            + (finalFails ? "failed" : "ok") + "\",\"durationSec\":3,\"sizeBytes\":7"
                            + (finalFails ? ",\"error\":\"korak nije uspio: Hladna kopija (izlaz 23)\"" : "") + "}"));
                    if (!finalFails && !finalUnmarked) {
                        edge.seed("/backups/n8n/" + SNAP_TS + "/.keep-until", bytes(KEEP_UNTIL + "\n"));
                    }
                    return new ExecResult(finalFails ? 1 : 0, "", "");
                });
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    private ChangeService changes() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ChangeService(store, n -> edge, new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                },
                crypto, age::identity, deployer, new CaddyApplier(), applyState, null, busy, nodeOps);
    }

    private ServiceRemoval removal() {
        NodeExecutors executors = n -> edge;
        BackupStatusService status = new BackupStatusService(store, executors, ds, new BackupInstallErrors(ds), jobs);
        BackupInstaller installer = new BackupInstaller(store, executors, crypto, age::identity,
                new BackupInstallErrors(ds));
        return new ServiceRemoval(git(), executors, jobs, status, installer, applyState, busy, nodeOps,
                new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                }, new CaddyApplier(), new DeletedServices(ds), () -> NOW);
    }

    final AtomicBoolean pushFails = new AtomicBoolean();

    /** Radna kopija testa; push se po potrebi odbija (remote ga ne prima). */
    private GitStore git() {
        return new GitStore() {
            public String head() { return store.head(); }
            public Optional<byte[]> read(String path) { return store.read(path); }
            public Optional<byte[]> readAt(String commit, String path) { return store.readAt(commit, path); }
            public List<String> list(String dir) { return store.list(dir); }
            public List<String> listTree() { return store.listTree(); }
            public String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
                return store.commit(writes, deletes, message, author);
            }
            public void push() throws PushRejectedException {
                if (pushFails.get()) throw new PushRejectedException("remote odbio push");
                store.push();
            }
            public SyncResult fetchAndFastForward() { return store.fetchAndFastForward(); }
            public SyncResult resetToRemote() { return store.resetToRemote(); }
            public List<String> drainRemoteChanges() { return store.drainRemoteChanges(); }
            public void resetHard(String commit) { store.resetHard(commit); }
            public List<CommitInfo> log(int limit, String pathPrefix) { return store.log(limit, pathPrefix); }
            public String diff(String commit) { return store.diff(commit); }
            public List<String> changedPaths(String commit) { return store.changedPaths(commit); }
        };
    }

    /** Usklađeni servis s domenom (spremanje s primjenom: ruta, vlasnik domene i restic lozinka u gitu). */
    private void createN8n() {
        ServiceSpec spec = new ServiceSpec("n8n", "edge", null, "n8n.test.local", new ServiceSpec.Expose("n8n", 5678),
                null, null, null);
        ChangeResult r = changes().save(new ChangeRequest("n8n", bytes(COMPOSE), spec,
                List.of(new EnvEntry("A", "b", false)), "n8n: nov", true, store.head(), "ana", true));
        assertTrue(r.applied(), r.applyError());
        assertEquals(Map.of("n8n.test.local", "n8n"), applyState.domainOwners());
        // instalacija backupa i primjena nisu dio testa brisanja
        edge.events().clear();
    }

    private Job runDelete() {
        String id = removal().delete("n8n", "n8n", "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao brisanja nije završio");
        return job;
    }

    private static boolean has(List<String> commands, String part) {
        return commands.stream().anyMatch(c -> c.contains(part));
    }

    private static int indexOf(List<String> commands, String part) {
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains(part)) return i;
        }
        return -1;
    }

    @Test
    void deleteKeepsEverythingWhenFinalBackupFails() {
        createN8n();
        String head = store.head();
        String caddy = remoteText("caddy/Caddyfile");
        finalFails = true;

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        // GUI (stranica posla) kaže zašto
        Job.Snapshot snap = job.snapshot();
        assertTrue(snap.steps().stream().anyMatch(s -> "failed".equals(s.status())
                && s.detail().contains("Backup nije uspio: korak nije uspio: Hladna kopija")), snap.toString());
        assertTrue(snap.log().contains("ništa nije obrisano"), snap.log());
        List<String> commands = edge.commands();
        assertTrue(has(commands, FINAL), commands.toString());
        assertFalse(has(commands, " down"), commands.toString());
        assertFalse(has(commands, "mv "), commands.toString());
        assertFalse(has(commands, "rm -f -- /services/n8n"), commands.toString());
        assertFalse(has(commands, "/etc/spaas/restic/n8n.pass"), commands.toString());
        // git, ruta i vlasnik domene ostaju
        JGitStore remote = remote();
        assertEquals(head, remote.head());
        assertTrue(remote.read("services/n8n/app.yml").isPresent());
        assertEquals(caddy, remoteText("caddy/Caddyfile"));
        assertEquals(Map.of("n8n.test.local", "n8n"), applyState.domainOwners());
        // oznaka za raspored backupa se briše, brave su otpuštene
        int markerAt = indexOf(commands, "touch -- " + MARKER);
        assertTrue(markerAt >= 0 && markerAt < indexOf(commands, FINAL), commands.toString());
        assertTrue(has(commands, "rm -f -- " + MARKER), commands.toString());
        assertTrue(busy.reason("n8n").isEmpty());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void deleteStopsWhenFinalSnapshotIsNotMarked() {
        createN8n();
        String head = store.head();
        finalUnmarked = true; // npr. stara skripta na nodeu ne poznaje SPAAS_KEEP_UNTIL

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains(".keep-until"), job.snapshot().log());
        assertFalse(has(edge.commands(), " down"), edge.commands().toString());
        assertEquals(head, remote().head());
    }

    @Test
    void deleteRefusedWhenDataIsOnOtherFilesystem() {
        createN8n();
        String head = store.head();
        sameFsExit = 3;

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("datotečn"), job.snapshot().log());
        assertFalse(has(edge.commands(), FINAL), edge.commands().toString());
        assertFalse(has(edge.commands(), " down"), edge.commands().toString());
        assertEquals(head, remote().head());
    }

    /** Red rute koja čeka postInstall ne preživljava brisanje (novi servis istog imena ga ne nasljeđuje). */
    @Test
    void deleteClearsPostInstallPendingRow() {
        createN8n();
        PostInstallPending pending = new PostInstallPending(ds);
        pending.put("n8n", "demo", "stari.test.local", new ServiceSpec.Expose("app", 80));

        Job job = runDelete();

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertTrue(pending.get("n8n").isEmpty());
    }

    @Test
    void deleteRemovesRouteAndGitButKeepsData() {
        createN8n();
        String head = store.head();

        Job job = runDelete();

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        List<String> commands = edge.commands();
        int backup = indexOf(commands, FINAL);
        int down = indexOf(commands, CMD + " down");
        int reload = indexOf(commands, "caddy reload");
        int move = indexOf(commands, "mv -T -- /services/n8n/_data /backups/n8n/final-" + SNAP_TS + "-data");
        assertTrue(backup >= 0 && backup < down && down < reload && reload < move, commands.toString());
        // bez -v: imenovani volumeni ostaju
        assertFalse(commands.get(down).contains("-v"), commands.get(down));
        // _data se nikad ne briše
        assertFalse(commands.stream().anyMatch(c -> c.contains("rm ") && c.contains("_data")), commands.toString());

        // jedan commit: services/n8n/ i ruta nestaju, restic lozinka ostaje (završna snimka mora ostati čitljiva)
        JGitStore remote = remote();
        var log = remote.log(2, "");
        assertEquals(head, log.get(1).id());
        assertTrue(log.get(0).message().startsWith("n8n: obrisan"), log.get(0).message());
        assertTrue(remote.list("services").stream().noneMatch("n8n"::equals), remote.list("services").toString());
        assertTrue(remote.read("services/n8n/compose.yml").isEmpty());
        assertTrue(remote.read("services/n8n/.env.age").isEmpty());
        assertTrue(remote.read("secrets/restic/n8n.age").isPresent());
        assertFalse(remoteText("caddy/Caddyfile").contains("n8n.test.local"), remoteText("caddy/Caddyfile"));
        assertEquals(Map.of(), applyState.domainOwners());

        // na nodeu: skripta, redak crontaba i lozinka backupa servisa nestaju
        String crontab = new String(edge.read("/etc/spaas/backup/crontab").orElse(new byte[0]),
                StandardCharsets.UTF_8);
        assertFalse(crontab.contains("n8n.sh"), crontab);
        assertTrue(commands.stream().anyMatch(c -> c.startsWith("rm -rf -- /etc/spaas/backup/n8n.sh")
                && c.contains("/etc/spaas/backup/n8n ") && c.endsWith("/etc/spaas/restic/n8n.pass")),
                commands.toString());
        assertTrue(job.snapshot().log().contains("čuva se do 2026-12-09"), job.snapshot().log());
        assertTrue(busy.reason("n8n").isEmpty());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void deleteServiceWithL4ClosesItsEdgePortInTheSameCommit() throws Exception {
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
        remoteCommit(Map.of("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\norigin: spaas\n"
                        + "os: {id: debian, version: \"12\", family: debian}\nfirewallAllow: [8080/tcp]\n",
                "bootstrap/edge.sh", "#!/usr/bin/env bash\n# stara skripta\n"));
        store.fetchAndFastForward();
        edge.seed("/services/caddy/compose.yml", net.slavus.spaas.caddy.CaddyCompose.withL4Ports(
                "name: caddy\nservices:\n  caddy:\n    image: " + net.slavus.spaas.SpaasImages.caddy()
                        + "\n    ports:\n      - \"80:80\"\n", List.of()).getBytes(StandardCharsets.UTF_8))
                .seed("/services/caddy/conf/Caddyfile", bytes("{\n}\n"));
        ServiceSpec spec = new ServiceSpec("n8n", "edge", null, "n8n.test.local", new ServiceSpec.Expose("n8n", 5678),
                null, null, null).withL4(List.of(new ServiceSpec.L4(5433, "tcp", "n8n", 5678, "none", null, null)));
        ChangeResult r = changes().save(new ChangeRequest("n8n", bytes(COMPOSE), spec,
                List.of(new EnvEntry("A", "b", false)), "n8n: nov", true, store.head(), "ana", true));
        assertTrue(r.applied(), r.applyError());
        assertTrue(remoteText("nodes/edge.yml").contains("l4Allow:\n- 5433/tcp"), remoteText("nodes/edge.yml"));
        edge.events().clear();

        Job job = runDelete();

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        String node = remoteText("nodes/edge.yml");
        assertFalse(node.contains("l4Allow") || node.contains("5433"), node);
        assertTrue(node.contains("8080/tcp"), "port iz revizije ostaje: " + node);
        JGitStore remote = remote();
        assertTrue(remote.log(1, "").get(0).message().startsWith("n8n: obrisan"));
        assertTrue(remote.log(1, "nodes/edge.yml").get(0).message().startsWith("n8n: obrisan"),
                "isti commit kao brisanje");
        List<String> commands = edge.commands();
        int up = indexOf(commands, "up -d --pull never --wait");
        int fw = indexOf(commands, "--step firewall");
        assertTrue(up >= 0 && fw > up, commands.toString());
        assertFalse(applyState.edgeFirewallPending());
    }

    @Test
    void deleteRefusedWhenOtherServicesL4TerminateNeedsItsDomain() {
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
        edge.seed("/services/caddy/compose.yml", net.slavus.spaas.caddy.CaddyCompose.withL4Ports(
                "name: caddy\nservices:\n  caddy:\n    image: " + net.slavus.spaas.SpaasImages.caddy()
                        + "\n    ports:\n      - \"80:80\"\n", List.of()).getBytes(StandardCharsets.UTF_8))
                .seed("/services/caddy/conf/Caddyfile", bytes("{\n}\n"));
        // n8n ima vlastitu domenu (Caddy drži njezin certifikat), ldap terminira TLS s tim SNI-jem
        ServiceSpec n8n = new ServiceSpec("n8n", "edge", null, "n8n.drugi.hr", new ServiceSpec.Expose("n8n", 5678),
                null, null, null);
        assertTrue(changes().save(new ChangeRequest("n8n", bytes(COMPOSE), n8n, List.of(new EnvEntry("A", "b",
                false)), "n8n: nov", true, store.head(), "ana", true)).applied());
        ServiceSpec ldap = new ServiceSpec("ldap", "edge", null, null, null, null, null, null).withL4(List.of(
                new ServiceSpec.L4(636, "tcp", "n8n", 389, "terminate", "n8n.drugi.hr", null)));
        ChangeResult r = changes().save(new ChangeRequest("ldap", bytes(COMPOSE), ldap, List.of(new EnvEntry("A", "b",
                false)), "ldap: nov", true, store.head(), "ana", true));
        assertTrue(r.applied(), r.applyError());
        assertTrue(remoteText("caddy/Caddyfile").contains("tls sni n8n.drugi.hr"), remoteText("caddy/Caddyfile"));
        String head = store.head();
        edge.events().clear();

        ValidationException e = assertThrows(ValidationException.class, () -> removal().delete("n8n", "n8n", "ana"));

        assertEquals(List.of(net.slavus.spaas.caddy.L4ListenerGuard.CODE),
                e.violations().stream().map(Violation::code).toList());
        assertTrue(e.getMessage().contains("636/tcp") && e.getMessage().contains("ldap")
                && e.getMessage().contains("certifikat"), e.getMessage());
        assertEquals(head, store.head(), "ništa nije commitano");
        assertFalse(has(edge.commands(), " down"), "servis nije zaustavljen: " + edge.commands());
        assertTrue(jobs.running().isEmpty(), "posao brisanja nije ni pokrenut");
        assertTrue(busy.reason("n8n").isEmpty() && nodeOps.busy("edge").isEmpty(), "brave su otpuštene");
    }

    @Test
    void deleteRecordsDeletedServiceForRetention() {
        createN8n();

        assertEquals(Job.OK, runDelete().status());

        DeletedServices.Entry e = new DeletedServices(ds).get("n8n").orElseThrow();
        assertEquals("edge", e.node());
        assertEquals("2026-11-09T10:05:00Z", e.finalTs());
        assertEquals(LocalDate.of(2026, 12, 9), e.keepUntil());
        assertNull(e.repository(), "bez offsite cilja nema repozitorija");
    }

    @Test
    void downFailureRestartsServiceAndKeepsGit() {
        createN8n();
        String head = store.head();
        downFails = true;

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        List<String> commands = edge.commands();
        int down = indexOf(commands, CMD + " down");
        int up = indexOf(commands, CMD + " up -d");
        assertTrue(down >= 0 && up > down, commands.toString());
        assertEquals(head, remote().head());
        assertTrue(remote().read("services/n8n/app.yml").isPresent());
        assertFalse(has(commands, "mv -T"), commands.toString());
        assertTrue(new DeletedServices(ds).get("n8n").isEmpty());
    }

    @Test
    void pushFailureRestartsServiceAndKeepsHead() {
        createN8n();
        String head = store.head();
        pushFails.set(true);

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        List<String> commands = edge.commands();
        assertTrue(indexOf(commands, CMD + " up -d") > indexOf(commands, CMD + " down"), commands.toString());
        assertEquals(head, remote().head());
        assertEquals(head, store.head(), "lokalni commit je poništen");
        assertTrue(store.read("services/n8n/app.yml").isPresent());
        assertFalse(has(commands, "caddy reload"), commands.toString());
        assertFalse(has(commands, "mv -T"), commands.toString());
        assertEquals(Map.of("n8n.test.local", "n8n"), applyState.domainOwners());
    }

    @Test
    void dataSymlinkIsRefused() {
        createN8n();
        String head = store.head();
        sameFsExit = 5;

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("simbolička poveznica"), job.snapshot().log());
        assertFalse(has(edge.commands(), FINAL), edge.commands().toString());
        assertEquals(head, remote().head());
    }

    @Test
    void stepAfterCommitFailingDoesNotSkipTheRest() {
        createN8n();
        moveThrows = true; // npr. SSH veza pukne usred premještanja

        Job job = runDelete();

        assertEquals(Job.FAILED, job.status());
        List<String> commands = edge.commands();
        // uklanjanje backupa s noda se ipak izvodi
        assertTrue(commands.stream().anyMatch(c -> c.startsWith("rm -rf -- /etc/spaas/backup/n8n.sh")),
                commands.toString());
        // spaasove datoteke ostaju uz nepremješten _data
        assertFalse(has(commands, "rm -f -- /services/n8n/compose.yml"), commands.toString());
        assertTrue(remote().read("services/n8n/app.yml").isEmpty(), "commit je prošao");
        String log = job.snapshot().log();
        assertTrue(log.contains("Ostalo je:") && log.contains("/services/n8n/_data"), log);
        assertTrue(new DeletedServices(ds).get("n8n").isPresent());
    }

    @Test
    void confirmNameRequired() {
        createN8n();
        String head = store.head();
        for (String wrong : new String[] {null, "", " n8n", "N8N", "n8n "}) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> removal().delete("n8n", wrong, "ana"), String.valueOf(wrong));
            assertEquals(List.of("CONFIRM_MISMATCH"), e.violations().stream().map(Violation::code).toList());
        }
        assertTrue(edge.commands().isEmpty(), edge.commands().toString());
        assertEquals(head, remote().head());
        assertTrue(busy.reason("n8n").isEmpty());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void deleteOfBusyServiceIsRefused() {
        createN8n();
        busy.claim("n8n", "vraćanje backupa u tijeku");

        assertThrows(ServiceBusyException.class, () -> removal().delete("n8n", "n8n", "ana"));

        assertTrue(edge.commands().isEmpty(), edge.commands().toString());
        assertTrue(nodeOps.busy("edge").isEmpty());
    }

    @Test
    void unmanagedServiceIsReleasedNotDeleted() throws Exception {
        commitUnmanaged();
        ValidationException e = assertThrows(ValidationException.class,
                () -> removal().delete("preuzet", "preuzet", "ana"));
        assertEquals(List.of("SERVICE_UNMANAGED"), e.violations().stream().map(Violation::code).toList());
    }

    @Test
    void releaseLeavesOriginalProjectRunning() throws Exception {
        commitUnmanaged();
        String head = remote().head();

        String commit = removal().release("preuzet", "ana");

        JGitStore remote = remote();
        assertEquals(commit, remote.head());
        assertEquals(head, remote.log(2, "").get(1).id());
        assertTrue(remote.read("services/preuzet/app.yml").isEmpty());
        assertTrue(remote.read("services/preuzet/source/compose.yml").isEmpty());
        assertTrue(remote.read("services/preuzet/source/.env.age").isEmpty());
        assertTrue(remote.read("services/n8n/app.yml").isEmpty(), "nijedan drugi servis");
        // izvorni projekt na nodeu se ne dira: nijedna naredba ni zapis
        assertTrue(edge.events().isEmpty(), edge.commands().toString());
    }

    @Test
    void releaseOnlyForUnmanaged() throws Exception {
        createN8n();
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> removal().release("n8n", "ana"));

        assertEquals(List.of("SERVICE_MANAGED"), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, remote().head());
        assertThrows(ServiceNotFoundException.class, () -> removal().release("nema", "ana"));
    }

    private void commitUnmanaged() throws Exception {
        remoteCommit(Map.of(
                "services/preuzet/app.yml", """
                        name: preuzet
                        node: edge
                        adoption: {state: unmanaged, sourceDir: /apps/preuzet, project: preuzet, composeFiles: [compose.yml]}
                        """,
                "services/preuzet/source/compose.yml", "services:\n  web:\n    image: nginx\n",
                "services/preuzet/source/.env.age", "šifrirano"));
        store.fetchAndFastForward();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private String remoteText(String path) {
        return new String(remote().read(path).orElseThrow(), StandardCharsets.UTF_8);
    }

    /** Commits and pushes files through an independent clone. */
    private String remoteCommit(Map<String, String> files) throws Exception {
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
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            String id = g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call().name();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return id;
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }
}
