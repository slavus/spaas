package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.RecordingRestic;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** Trajno brisanje backupa obrisanog servisa nakon isteka čuvanja ({@link DeletedServicePurge}). */
class DeletedServicePurgeTest {

    static final String TMP_NAME = "spaas-restic.ab12cd34ef56ab12cd34ef56ab12cd34";
    static final String REPO = "s3:https://s3.example/bucket/spaas/stari";
    static final LocalDate KEEP_UNTIL = LocalDate.of(2026, 11, 15);
    static final Instant AFTER = Instant.parse("2026-11-20T10:00:00Z");

    @TempDir Path tmp;
    Path seed;
    JGitStore store;
    SQLiteDataSource ds;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    RecordingExecutor edge;
    RecordingExecutor n2;
    RecordingRestic restic;
    JobService jobs;
    DeletedServices deleted;
    final NodeOps nodeOps = new NodeOps();

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        seed = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(seed.toFile()).call().close();
        age = AgeKeys.generate();
        List<String> rcpt = List.of(age.recipient());
        write("cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                backup:
                  url: s3:https://s3.example/bucket/
                """.getBytes(StandardCharsets.UTF_8));
        write(Recipients.PATH, (age.recipient() + "\n").getBytes(StandardCharsets.UTF_8));
        write("nodes/edge.yml", "name: edge\naddress: 10.0.0.1\nhostKey: SHA256:x\n".getBytes(StandardCharsets.UTF_8));
        write("nodes/n2.yml", "name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\n".getBytes(StandardCharsets.UTF_8));
        write(RepoPaths.resticPassword("stari"), crypto.encrypt("stari-lozinka".getBytes(StandardCharsets.UTF_8), rcpt));
        write(RepoPaths.backupAdmin(), crypto.encrypt(new EnvFile(List.of()).with("AWS_ACCESS_KEY_ID", "AK")
                .with("AWS_SECRET_ACCESS_KEY", "admin-tajna").serialize(), rcpt));
        try (Git g = Git.open(seed.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
        }
        push("seed");
        store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.fetchAndFastForward();
        ds = TestDb.create(tmp.resolve("t.db"));
        deleted = new DeletedServices(ds);
        deleted.record(new DeletedServices.Entry("stari", "n2", REPO, "2026-10-16T10:00:00Z", KEEP_UNTIL,
                "2026-10-16T10:05:00Z"));
        edge = new RecordingExecutor();
        restic = new RecordingRestic().when(c -> c.repository().equals(REPO) && c.line().endsWith(" snapshots --json"),
                () -> new ExecResult(0, "[{\"id\":\"aaa111\",\"tags\":[\"stari\"]}]", ""));
        n2 = new RecordingExecutor();
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    private void write(String file, byte[] content) throws Exception {
        Path f = seed.resolve(file);
        Files.createDirectories(f.getParent());
        Files.write(f, content);
    }

    private void push(String message) throws Exception {
        try (Git g = Git.open(seed.toFile())) {
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage(message).setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    private DeletedServicePurge purge(Instant now) {
        return purge(now, new net.slavus.spaas.change.ServiceBusy());
    }

    private DeletedServicePurge purge(Instant now, net.slavus.spaas.change.ServiceBusy busy) {
        net.slavus.spaas.change.NodeExecutors executors = n -> n.equals("edge") ? edge : n2;
        ResticMaintenance maintenance = new ResticMaintenance(store, executors, ds, jobs, crypto, age::identity,
                () -> now, restic);
        maintenance.tempNames = () -> TMP_NAME;
        return new DeletedServicePurge(store, executors, jobs, maintenance, deleted, nodeOps, new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        }, () -> now, busy);
    }

    private Job await(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));
        return job;
    }

    private static List<String> codes(ValidationException e) {
        return e.violations().stream().map(Violation::code).toList();
    }

    @Test
    void listShowsReadinessForPurge() {
        assertEquals(List.of(new DeletedServicePurge.View("stari", "n2", REPO, "2026-10-16T10:00:00Z", KEEP_UNTIL,
                false)), purge(Instant.parse("2026-11-15T23:00:00Z")).list());
        assertTrue(purge(AFTER).list().get(0).purgeable());
    }

    @Test
    void purgeOnlyAfterKeepUntilAndWithConfirmation() {
        ValidationException early = assertThrows(ValidationException.class,
                () -> purge(Instant.parse("2026-11-15T23:00:00Z")).purge("stari", "stari", false, null, "ana"));
        assertEquals(List.of("PURGE_TOO_EARLY"), codes(early));
        assertEquals(List.of("CONFIRM_MISMATCH"), codes(assertThrows(ValidationException.class,
                () -> purge(AFTER).purge("stari", "Stari", false, null, "ana"))));
        assertEquals(List.of("CONFIRM_DATA_MISMATCH"), codes(assertThrows(ValidationException.class,
                () -> purge(AFTER).purge("stari", "stari", true, null, "ana"))));
        assertThrows(ServiceNotFoundException.class, () -> purge(AFTER).purge("nema", "nema", false, null, "ana"));
        assertTrue(edge.events().isEmpty() && n2.events().isEmpty());
        assertTrue(nodeOps.busy("n2").isEmpty());
    }

    @Test
    void purgeRemovesSnapshotsAndPasswordButKeepsData() {
        Job job = await(purge(AFTER).purge("stari", "stari", false, null, "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertTrue(restic.calls().stream().anyMatch(c -> c.repository().equals(REPO)
                && c.line().endsWith(" forget --prune aaa111")), restic.calls().toString());
        // administratorske vjerodajnice samo u procesu kontrolera, edge se ne dira
        assertTrue(edge.events().isEmpty(), edge.events().toString());
        String local = n2.commands().stream().filter(c -> c.contains("/backups/stari")).findFirst().orElseThrow();
        assertTrue(local.contains("[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]T"), local);
        assertFalse(local.contains("final-"), local);
        JGitStore remote = new JGitStore(tmp.resolve("check"), tmp.resolve("remote.git").toUri().toString(), null);
        assertTrue(remote.read(RepoPaths.resticPassword("stari")).isEmpty());
        assertTrue(deleted.get("stari").isEmpty());
        assertTrue(nodeOps.busy("n2").isEmpty());
    }

    @Test
    void purgeWithDataNeedsItsOwnConfirmation() {
        Job job = await(purge(AFTER).purge("stari", "stari", true, "stari", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        String local = n2.commands().stream().filter(c -> c.contains("/backups/stari")).findFirst().orElseThrow();
        assertTrue(local.contains("final-*-data"), local);
    }

    @Test
    void resticFailureKeepsPasswordAndRow() {
        restic = new RecordingRestic().when(c -> c.repository().equals(REPO),
                () -> new ExecResult(1, "", "Fatal: Access Denied\n"));

        Job job = await(purge(AFTER).purge("stari", "stari", false, null, "ana"));

        assertEquals(Job.FAILED, job.status());
        assertTrue(store.read(RepoPaths.resticPassword("stari")).isPresent());
        assertTrue(deleted.get("stari").isPresent());
    }

    @Test
    void recreatedServiceDropsRow() throws Exception {
        write("services/stari/app.yml", "name: stari\nnode: n2\n".getBytes(StandardCharsets.UTF_8));
        push("ponovno stari");
        store.fetchAndFastForward();

        assertEquals(List.of(), purge(AFTER).list());
        assertTrue(deleted.get("stari").isEmpty());
        assertThrows(ServiceNotFoundException.class, () -> purge(AFTER).purge("stari", "stari", false, null, "ana"));
    }

    /**
     * Ime je zauzeto dok trajno brisanje radi: novi servis istog imena dijelio bi restic repozitorij čije se snimke
     * upravo brišu ({@code ChangeService.save} zove {@code busy.checkFree} i odbija ga s 409).
     */
    @Test
    void purgeReservesServiceNameWhileRunning() throws Exception {
        java.util.concurrent.CountDownLatch inRestic = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        restic = new RecordingRestic().when(c -> c.repository().equals(REPO) && c.line().endsWith(" snapshots --json"),
                () -> {
            inRestic.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "[]", "");
        });
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        DeletedServicePurge p = purge(AFTER, busy);

        String id = p.purge("stari", "stari", false, null, "ana");
        assertTrue(inRestic.await(30, java.util.concurrent.TimeUnit.SECONDS));
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> busy.checkFree("stari"));
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class,
                () -> p.purge("stari", "stari", false, null, "ana"));
        go.countDown();
        Job job = await(id);

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertTrue(busy.reason("stari").isEmpty());
    }

    /** Odbijeno trajno brisanje (npr. prerano) ne ostavlja ime zauzetim. */
    @Test
    void refusedPurgeReleasesName() {
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        assertThrows(ValidationException.class,
                () -> purge(Instant.parse("2026-11-15T23:00:00Z"), busy).purge("stari", "stari", false, null, "ana"));
        assertTrue(busy.reason("stari").isEmpty());
    }

    /**
     * Prvi pokušaj obriše offsite snimke i lozinku, a lokalni korak ne uspije; node zatim napusti klaster. Ponovni
     * pokušaj ne traži lozinku (offsite je već obrisan, commit trajnog brisanja postoji) i preskače lokalni korak.
     */
    @Test
    void purgeFinishesAfterPasswordIsGoneAndNodeLeftCluster() throws Exception {
        n2.when(c -> c.contains("/backups/stari"), () -> new ExecResult(1, "", "ssh: no route to host\n"));
        Job first = await(purge(AFTER).purge("stari", "stari", false, null, "ana"));
        assertEquals(Job.FAILED, first.status());
        store.fetchAndFastForward();
        assertTrue(store.read(RepoPaths.resticPassword("stari")).isEmpty());
        assertTrue(deleted.get("stari").isPresent());

        try (Git g = Git.open(seed.toFile())) {
            g.pull().setRemote("origin").setRemoteBranchName("main").call();
            g.rm().addFilepattern("nodes/n2.yml").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("n2 napustio klaster").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store.fetchAndFastForward();
        int resticBefore = restic.calls().size();
        int n2Before = n2.commands().size();

        Job second = await(purge(AFTER).purge("stari", "stari", false, null, "ana"));

        assertEquals(Job.OK, second.status(), second.snapshot().toString());
        assertEquals(resticBefore, restic.calls().size(), "restic se ne zove bez lozinke");
        assertEquals(n2Before, n2.commands().size(), "node izvan klastera se ne dira");
        assertTrue(deleted.get("stari").isEmpty());
    }
}
