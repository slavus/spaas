package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.ControllerBackupService.Result;
import net.slavus.spaas.backup.ControllerBackupService.Trigger;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class ControllerBackupServiceTest {

    static final String ADMIN_USER = "spaas-admin";
    static final String ADMIN_PASSWORD = "rest-admin-tajna-91c3f6a8";
    static final String REST = "rest:http://rest:8000/";
    static final String REPO = "rest:http://rest:8000/spaas-controller";
    static final Instant NOW = Instant.parse("2026-11-16T10:00:00Z");
    static final String SNAPSHOT_JSON = "{\"message_type\":\"status\",\"percent_done\":1}\n"
            + "{\"message_type\":\"summary\",\"files_new\":3,\"snapshot_id\":\"abc123def4567890\"}\n";

    /** Lažni restic: bilježi pozive i radni direktorij, odgovara po {@link #answer}. */
    @jakarta.enterprise.inject.Vetoed
    static final class FakeRestic extends ResticProcess {
        record Call(List<String> args, Map<String, String> env, Path workDir, List<String> files) {}

        final List<Call> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile Function<Call, ExecResult> answer = c -> new ExecResult(0, "", "");
        volatile boolean available = true;
        volatile CountDownLatch block;
        final CountDownLatch entered = new CountDownLatch(1);

        FakeRestic() {
            super(Path.of("/nema/restica"), Path.of("/nema/stanja"));
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public ExecResult run(List<String> args, Map<String, String> env, Duration timeout, Path workDir) {
            ResticProcess.checkArgs(args, env);
            ResticProcess.checkRepository(env);
            List<String> files = new ArrayList<>();
            if (workDir != null) {
                try (var s = Files.walk(workDir)) {
                    s.filter(Files::isRegularFile).forEach(f -> files.add(workDir.relativize(f).toString()));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            Call c = new Call(List.copyOf(args), Map.copyOf(env), workDir, files.stream().sorted().toList());
            calls.add(c);
            entered.countDown();
            if (block != null) {
                try {
                    block.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return answer.apply(c);
        }

        @Override
        public ExecResult run(List<String> args, Map<String, String> env, Duration timeout) {
            return run(args, env, timeout, null);
        }
    }

    record AuditRow(String user, String action, String object) {}

    @TempDir Path tmp;
    JGitStore store;
    SQLiteDataSource ds;
    AgeKeys.KeyPair cluster;
    AgeKeys.KeyPair recovery;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    FakeRestic restic;
    List<AuditRow> audits;
    Path state;
    Path keys;
    AtomicReference<Instant> now;
    Path bare;

    @BeforeEach
    void setUp() throws Exception {
        cluster = AgeKeys.generate();
        recovery = AgeKeys.generate();
        seed(REST, true, true);
        state = Files.createDirectories(tmp.resolve("state"));
        keys = Files.createDirectories(tmp.resolve("keys"));
        Files.writeString(keys.resolve("age.key"), cluster.identity() + "\n");
        ds = TestDb.create(state.resolve("spaas.db"));
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO users(username, password_hash, created_at) VALUES ('ana', 'hash-1', 'x')");
        }
        restic = new FakeRestic();
        audits = new java.util.concurrent.CopyOnWriteArrayList<>();
        now = new AtomicReference<>(NOW);
    }

    private void seed(String target, boolean admin, boolean withRecovery) throws Exception {
        bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        List<String> rcpt = withRecovery ? List.of(cluster.recipient(), recovery.recipient())
                : List.of(cluster.recipient());
        write(dir, "cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\ntlsMode: internal\n"
                + "edgeNode: edge\n" + (target == null ? "" : "backup:\n  url: " + target + "\n"));
        write(dir, Recipients.PATH, "# cluster\n" + cluster.recipient() + "\n"
                + (withRecovery ? "# recovery: sef\n" + recovery.recipient() + "\n" : ""));
        write(dir, "nodes/edge.yml", "name: edge\naddress: 10.0.0.1\nhostKey: SHA256:x\n");
        if (admin) {
            writeBytes(dir, RepoPaths.backupAdmin(), crypto.encrypt(new EnvFile(List.of())
                    .with("RESTIC_REST_USERNAME", ADMIN_USER).with("RESTIC_REST_PASSWORD", ADMIN_PASSWORD)
                    .with("LD_PRELOAD", "/tmp/zlo.so").serialize(), rcpt));
        }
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
    }

    private JobService jobs;

    private ControllerBackupService service() {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(new AuditRow(user, action, object));
            }
        };
        jobs = new JobService(audit);
        ControllerBackupService s = new ControllerBackupService(store, ds, crypto, cluster::identity, restic, audit,
                jobs, state, keys, now::get, ZoneOffset.UTC);
        s.jitter = Duration.ofMinutes(7);
        return s;
    }

    private static void write(Path dir, String file, String content) throws Exception {
        writeBytes(dir, file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytes(Path dir, String file, byte[] content) throws Exception {
        Path p = dir.resolve(file);
        Files.createDirectories(p.getParent());
        Files.write(p, content);
    }

    private static boolean has(FakeRestic.Call c, String arg) {
        return c.args().contains(arg);
    }

    @Test
    void backupInitsRepositoryWithSecretsOnlyInEnvironment() {
        restic.answer = c -> has(c, "cat") ? new ExecResult(10, "", "Fatal: repository does not exist")
                : has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();

        Result r = s.run(Trigger.MANUAL, null, "ana");

        assertTrue(r.ok(), r.toString());
        assertEquals("abc123def4567890", r.snapshotId());
        List<FakeRestic.Call> calls = restic.calls;
        assertEquals(List.of("cat", "init", "backup", "forget"), calls.stream()
                .map(c -> c.args().stream().filter(a -> List.of("cat", "init", "backup", "forget").contains(a))
                        .findFirst().orElse("?")).toList());
        // lozinka iz gita (generirana sad), šifrirana za cluster i recovery ključ
        byte[] cipher = store.read(RepoPaths.controllerResticPassword()).orElseThrow();
        String password = new String(crypto.decrypt(cipher, recovery.identity()), StandardCharsets.UTF_8).strip();
        assertEquals(password, new String(crypto.decrypt(cipher, cluster.identity()), StandardCharsets.UTF_8).strip());
        for (FakeRestic.Call c : calls) {
            assertEquals(REPO, c.env().get("RESTIC_REPOSITORY"));
            assertEquals(password, c.env().get("RESTIC_PASSWORD"));
            assertEquals(ADMIN_PASSWORD, c.env().get("RESTIC_REST_PASSWORD"));
            assertFalse(c.env().containsKey("LD_PRELOAD"), "samo ključevi cilja");
            for (String a : c.args()) {
                assertFalse(a.contains(password) || a.contains(ADMIN_PASSWORD), a);
            }
        }
        FakeRestic.Call backup = calls.get(2);
        assertTrue(backup.args().containsAll(List.of("--tag", "controller", "--host", "spaas-controller",
                ControllerSnapshot.DB, ControllerSnapshot.KEYS)), backup.args().toString());
        assertEquals(List.of("keys/age.key", "spaas.db"), backup.files());
        assertTrue(backup.workDir().startsWith(state));
        assertFalse(Files.exists(backup.workDir()), "privremena kopija obrisana");
        assertTrue(calls.get(3).args().containsAll(List.of("--keep-daily", "7", "--keep-weekly", "4",
                "--keep-monthly", "6")), calls.get(3).args().toString());
        assertFalse(calls.get(3).args().contains("--prune"), "prune ide u mjesečno održavanje");

        ControllerBackupService.Status st = s.status();
        assertEquals(NOW.toString(), st.lastSuccess());
        assertEquals("abc123def4567890", st.snapshotId());
        assertNull(st.errorCode());
        assertEquals("manual", st.trigger());
        assertEquals(1, st.recoveryKeys());
        assertTrue(s.attention().isEmpty(), s.attention().toString());
    }

    @Test
    void existingRepositoryAndPasswordAreReused() {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        assertTrue(s.run(Trigger.SCHEDULE, null, null).ok());
        byte[] first = store.read(RepoPaths.controllerResticPassword()).orElseThrow();
        restic.calls.clear();

        assertTrue(s.run(Trigger.SCHEDULE, null, null).ok());

        assertArrayEquals(first, store.read(RepoPaths.controllerResticPassword()).orElseThrow());
        assertTrue(restic.calls.stream().noneMatch(c -> has(c, "init")));
    }

    @Test
    void failureIsRecordedRedactedAndAudited() {
        restic.answer = c -> has(c, "backup")
                ? new ExecResult(1, "", "Fatal: unable to save snapshot: server said " + ADMIN_PASSWORD + "\n")
                : new ExecResult(0, "", "");
        ControllerBackupService s = service();

        Result r = s.run(Trigger.SCHEDULE, null, null);

        assertFalse(r.ok());
        assertEquals(ControllerBackupService.FAILED, r.code());
        ControllerBackupService.Status st = s.status();
        assertEquals(ControllerBackupService.FAILED, st.errorCode());
        assertNull(st.lastSuccess());
        assertEquals(NOW.toString(), st.lastAttempt());
        assertFalse(st.errorDetail().contains(ADMIN_PASSWORD), st.errorDetail());
        assertTrue(st.errorDetail().contains("unable to save snapshot"), st.errorDetail());
        assertEquals(1, audits.stream().filter(a -> a.action().equals(ControllerBackupService.AUDIT_FAILED)).count());
        audits.forEach(a -> assertFalse(a.object().contains(ADMIN_PASSWORD), a.toString()));
        List<Attention> att = s.attention();
        assertEquals(List.of(ControllerBackupService.KIND_FAILED), att.stream().map(Attention::kind).toList());
        assertFalse(att.get(0).message().contains(ADMIN_PASSWORD));
    }

    @Test
    void staleAfterTwoDaysWithoutSuccess() {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        assertTrue(s.run(Trigger.SCHEDULE, null, null).ok());

        now.set(NOW.plus(Duration.ofHours(47)));
        assertTrue(s.attention().isEmpty());
        now.set(NOW.plus(Duration.ofHours(49)));
        assertEquals(List.of(ControllerBackupService.KIND_STALE), s.attention().stream().map(Attention::kind).toList());
    }

    @Test
    void noRecoveryKeyStillBacksUpButWarns() throws Exception {
        deleteTree(tmp.resolve("remote.git"));
        deleteTree(tmp.resolve("seed"));
        deleteTree(tmp.resolve("work"));
        seed(REST, true, false);
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();

        assertTrue(s.run(Trigger.SCHEDULE, null, null).ok());

        assertEquals(0, s.status().recoveryKeys());
        assertEquals(List.of(ControllerBackupService.KIND_NO_RECOVERY),
                s.attention().stream().map(Attention::kind).toList());
    }

    @Test
    void withoutUsableTargetNothingRuns() throws Exception {
        for (String target : new String[] {null, "sftp:u1@box.example:/spaas"}) {
            deleteTree(tmp.resolve("remote.git"));
            deleteTree(tmp.resolve("seed"));
            deleteTree(tmp.resolve("work"));
            seed(target, true, true);
            ControllerBackupService s = service();
            Result r = s.run(Trigger.SCHEDULE, null, null);
            assertFalse(r.ok());
            assertEquals(target == null ? ControllerBackupService.NO_TARGET
                    : ControllerBackupService.UNSUPPORTED_TARGET, r.code());
            assertEquals(r.code(), s.status().unavailableCode());
            // bez cilja šuti; SFTP cilj upozorava da kontroler nema backup
            assertEquals(target == null ? List.of() : List.of(ControllerBackupService.KIND_UNSUPPORTED),
                    s.attention().stream().map(Attention::kind).toList());
            if (target != null) {
                assertEquals("warn", s.attention().get(0).severity());
            }
            assertNull(s.status().lastAttempt());
            assertTrue(store.read(RepoPaths.controllerResticPassword()).isEmpty());
        }
        assertTrue(restic.calls.isEmpty());
    }

    @Test
    void missingAdminCredentialsIsAFailure() throws Exception {
        deleteTree(tmp.resolve("remote.git"));
        deleteTree(tmp.resolve("seed"));
        deleteTree(tmp.resolve("work"));
        seed(REST, false, true);
        ControllerBackupService s = service();

        Result r = s.run(Trigger.SCHEDULE, null, null);

        assertEquals(ControllerBackupService.NO_ADMIN, r.code());
        assertEquals(ControllerBackupService.NO_ADMIN, s.status().errorCode());
        assertTrue(restic.calls.isEmpty());
        assertEquals(List.of(ControllerBackupService.KIND_FAILED), s.attention().stream().map(Attention::kind).toList());
    }

    @Test
    void jvmImageWithoutResticIsUnavailable() {
        restic.available = false;
        ControllerBackupService s = service();

        assertEquals(ControllerBackupService.UNAVAILABLE, s.run(Trigger.MANUAL, null, "ana").code());
        assertFalse(s.status().available());
        assertEquals(ControllerBackupService.UNAVAILABLE, s.status().unavailableCode());
        assertTrue(s.attention().isEmpty());
        assertTrue(restic.calls.isEmpty());
    }

    @Test
    void onlyOneBackupAtATime() throws Exception {
        restic.block = new CountDownLatch(1);
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        Thread t = Thread.ofVirtual().start(() -> s.run(Trigger.SCHEDULE, null, null));
        assertTrue(restic.entered.await(10, TimeUnit.SECONDS));

        assertTrue(s.status().running());
        assertEquals(ControllerBackupService.RUNNING, s.run(Trigger.MANUAL, null, "ana").code());
        assertThrows(ControllerBackupService.BusyException.class, () -> s.start("ana"));

        restic.block.countDown();
        t.join(10_000);
        assertFalse(s.status().running());
    }

    @Test
    void changeOfUsersOrKeysSchedulesDebouncedBackup() throws Exception {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        // prvo otkucavanje: nadoknada (nikad nije bilo backupa)
        s.tick();
        assertEquals(1, count("backup"));

        now.set(NOW.plus(Duration.ofMinutes(1)));
        s.tick();
        assertEquals(1, count("backup"), "bez promjene nema backupa");

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE users SET password_hash = 'hash-2' WHERE username = 'ana'");
        }
        now.set(NOW.plus(Duration.ofMinutes(2)));
        s.tick();
        now.set(NOW.plus(Duration.ofMinutes(5)));
        // nova promjena (ključ) pomiče rok
        Files.writeString(keys.resolve("age.key.next"), "AGE-SECRET-KEY-1NEXT\n");
        s.tick();
        now.set(NOW.plus(Duration.ofMinutes(9)));
        s.tick();
        assertEquals(1, count("backup"), "rok je pomaknut na 10. minutu");
        now.set(NOW.plus(Duration.ofMinutes(10)));
        s.tick();
        assertEquals(2, count("backup"));
        assertEquals("change", s.status().trigger());

        // zadnji pokušaj (TOTP korak) se ne broji kao promjena
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE users SET totp_last_step = 99, last_login = 'y' WHERE username = 'ana'");
        }
        now.set(NOW.plus(Duration.ofMinutes(20)));
        s.tick();
        now.set(NOW.plus(Duration.ofMinutes(30)));
        s.tick();
        assertEquals(2, count("backup"));
    }

    @Test
    void dailyScheduleAtHalfPastThreeWithJitter() {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        s.tick();
        assertEquals(1, count("backup"));

        now.set(Instant.parse("2026-11-17T03:36:00Z"));
        s.tick();
        assertEquals(1, count("backup"), "jitter 7 min");
        now.set(Instant.parse("2026-11-17T03:37:00Z"));
        s.tick();
        assertEquals(2, count("backup"));
        now.set(Instant.parse("2026-11-17T04:37:00Z"));
        s.tick();
        assertEquals(2, count("backup"));
    }

    @Test
    void scheduleHelpers() {
        Duration j = Duration.ofMinutes(5);
        assertEquals(Instant.parse("2026-11-17T03:35:00Z"),
                ControllerBackupService.nextDaily(Instant.parse("2026-11-16T10:00:00Z"), ZoneOffset.UTC, j));
        assertEquals(Instant.parse("2026-11-16T03:35:00Z"),
                ControllerBackupService.nextDaily(Instant.parse("2026-11-16T01:00:00Z"), ZoneOffset.UTC, j));
        assertEquals(Instant.parse("2026-11-16T02:35:00Z"), ControllerBackupService.nextDaily(
                Instant.parse("2026-11-16T01:00:00Z"), java.time.ZoneId.of("Europe/Zagreb"), j));
    }

    @Test
    void failedMaintenanceOfControllerRepositoryRaisesAttention() throws Exception {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        assertTrue(s.run(Trigger.SCHEDULE, null, null).ok());
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO restic_maintenance VALUES ('_controller', 'check', '2026-11-15T04:00:00Z', 0,"
                    + " 'Fatal: pack abc is damaged')");
            st.execute("INSERT INTO restic_maintenance VALUES ('_controller', 'prune', '2026-11-01T05:00:00Z', 0, 'x')");
            st.execute("INSERT INTO restic_maintenance VALUES ('_controller', 'prune', '2026-11-02T05:00:00Z', 1, '')");
            st.execute("INSERT INTO restic_maintenance VALUES ('alfa', 'check', '2026-11-15T04:00:00Z', 0, 'y')");
        }

        List<Attention> att = s.attention();

        assertEquals(List.of(ControllerBackupService.KIND_MAINTENANCE_FAILED),
                att.stream().map(Attention::kind).toList());
        assertEquals("check", att.get(0).ref());
        assertTrue(att.get(0).message().contains("pack abc is damaged"), att.get(0).message());
    }

    @Test
    void changeMadeWhileControllerWasDownIsBackedUpAfterRestart() throws Exception {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        service().tick();
        assertEquals(1, count("backup"));
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE users SET password_hash = 'hash-novi' WHERE username = 'ana'");
        }
        // novi proces (restart): otisak zadnjeg uspješnog backupa je u bazi
        ControllerBackupService restarted = service();
        now.set(NOW.plus(Duration.ofMinutes(1)));
        restarted.tick();
        assertEquals(1, count("backup"));
        now.set(NOW.plus(Duration.ofMinutes(6)));
        restarted.tick();
        assertEquals(2, count("backup"));
        assertEquals("change", restarted.status().trigger());
        now.set(NOW.plus(Duration.ofMinutes(20)));
        service().tick();
        assertEquals(2, count("backup"), "nakon uspjeha nema promjene");
    }

    @Test
    void failedChangeBackupIsRetriedOnce() throws Exception {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();
        s.tick();
        restic.answer = c -> has(c, "backup") ? new ExecResult(1, "", "Fatal: no") : new ExecResult(0, "", "");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE users SET password_hash = 'hash-3' WHERE username = 'ana'");
        }
        now.set(NOW.plus(Duration.ofMinutes(1)));
        s.tick();
        now.set(NOW.plus(Duration.ofMinutes(6)));
        s.tick();
        assertEquals(2, count("backup"));
        now.set(NOW.plus(Duration.ofMinutes(10)));
        s.tick();
        assertEquals(2, count("backup"), "ponovni pokušaj tek nakon debouncea");
        now.set(NOW.plus(Duration.ofMinutes(11)));
        s.tick();
        assertEquals(3, count("backup"), "jedan ponovni pokušaj");
        for (int m = 16; m <= 60; m += 5) {
            now.set(NOW.plus(Duration.ofMinutes(m)));
            s.tick();
        }
        assertEquals(3, count("backup"), "samo jedan ponovni pokušaj");
    }

    @Test
    void manualRunWithoutSessionUserIsAuditedAsSystem() throws Exception {
        restic.answer = c -> has(c, "backup") ? new ExecResult(0, SNAPSHOT_JSON, "") : new ExecResult(0, "", "");
        ControllerBackupService s = service();

        String id = s.start(null);
        // the job runs on its own thread: wait for it, or @TempDir is deleted while it still writes there
        assertTrue(jobs.get(id).orElseThrow().await(Duration.ofSeconds(30)), "backup job did not finish");

        assertTrue(audits.stream().anyMatch(a -> a.user().equals(Audit.SYSTEM_USER)), audits.toString());
        assertTrue(audits.stream().noneMatch(a -> "null".equals(a.user()) || a.user() == null), audits.toString());
    }

    private long count(String arg) {
        return restic.calls.stream().filter(c -> has(c, arg)).count();
    }

    private static void deleteTree(Path p) throws Exception {
        if (!Files.exists(p)) {
            return;
        }
        try (var s = Files.walk(p)) {
            for (Path f : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(f);
            }
        }
    }
}
