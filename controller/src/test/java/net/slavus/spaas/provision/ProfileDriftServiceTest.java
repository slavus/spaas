package net.slavus.spaas.provision;

import static net.slavus.spaas.provision.NodesFixture.exit;
import static net.slavus.spaas.provision.NodesFixture.ok;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProfileDriftServiceTest {

    static final String CHECK = "bash /etc/spaas/bootstrap.sh --check";
    static final String DRIFT = """
            {"step":"packages","item":"htop","want":"installed","have":"missing"}
            {"step":"bootstrap","item":"/etc/spaas/bootstrap.sha256","want":"x","have":"y"}
            """;
    static final String HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
            + "kbdinteractiveauthentication no\nmaxauthtries 3\n";

    @TempDir Path tmp;
    NodesFixture f;
    ProfileDriftService svc;

    @BeforeEach
    void setUp() throws Exception {
        f = new NodesFixture(tmp);
        f.commitScripts("n1", "n2");
        svc = new ProfileDriftService(f.store, f.executors, f.jobs, f.audit, f.ds, f.ops, () -> NodesFixture.KEY);
    }

    /** Sažetak skripte iz gita zapisan na nodeu (skripta je primijenjena). */
    void applied(String node) {
        f.node(node).seed(ProfileDriftService.SHA_FILE,
                (NodesFixture.sha256(f.repo("bootstrap/" + node + ".sh")) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void driftRecordedAndRaisesAttention() {
        applied("n1");
        f.node("n1").when(CHECK, exit(3, DRIFT));

        ProfileDriftService.Status s = svc.check("n1");

        assertEquals(Boolean.FALSE, s.inSync());
        assertNotNull(s.checkedAt());
        assertEquals(2, s.items().size());
        assertEquals("packages", s.items().get(0).step());
        assertEquals("htop", s.items().get(0).item());
        // zapisano u SQLite
        ProfileDriftService.Status stored = svc.status("n1");
        assertEquals(Boolean.FALSE, stored.inSync());
        assertEquals(2, stored.items().size());
        List<NodeAttention.Issue> attention = svc.attention("n1");
        assertEquals(1, attention.size());
        assertEquals("profile-drift", attention.get(0).kind());
        assertTrue(attention.get(0).message().contains("odstupa od profila"), attention.get(0).message());
        // provjera nikad ne primjenjuje skriptu
        assertFalse(f.node("n1").commands().stream().anyMatch(c -> c.equals("bash /etc/spaas/bootstrap.sh")
                || c.contains("--step")), f.node("n1").commands().toString());
    }

    @Test
    void inSyncClearsAttention() {
        applied("n1");
        f.node("n1").when(c -> c.equals(CHECK), new java.util.function.Supplier<>() {
            int calls;

            @Override
            public net.slavus.spaas.node.ExecResult get() {
                return calls++ == 0 ? exit(3, DRIFT) : ok("");
            }
        });
        svc.check("n1");
        assertFalse(svc.attention("n1").isEmpty());

        ProfileDriftService.Status s = svc.check("n1");

        assertEquals(Boolean.TRUE, s.inSync());
        assertEquals(List.of(), s.items());
        assertEquals(List.of(), svc.attention("n1"));
        assertEquals(Boolean.TRUE, svc.status("n1").inSync());
    }

    @Test
    void onlyScriptSummaryDifferingIsInSync() {
        // ključevi primijenjeni zasebno: stanje noda je u skladu, samo cijela skripta još nije pokrenuta
        applied("n1");
        f.node("n1").when(CHECK, exit(3,
                "{\"step\":\"bootstrap\",\"item\":\"/etc/spaas/bootstrap.sha256\",\"want\":\"a\",\"have\":\"b\"}\n"));
        ProfileDriftService.Status s = svc.check("n1");
        assertEquals(Boolean.TRUE, s.inSync());
        assertEquals(1, s.items().size());
        assertEquals(List.of(), svc.attention("n1"));
    }

    @Test
    void outdatedScriptUploadedBeforeCheck() {
        RecordingExecutor n1 = f.node("n1");
        n1.seed(ProfileDriftService.SHA_FILE, "0000old\n".getBytes(StandardCharsets.UTF_8));
        n1.when(CHECK, ok(""));

        svc.check("n1");

        int write = -1;
        int check = -1;
        for (int i = 0; i < n1.events().size(); i++) {
            var e = n1.events().get(i);
            if (e.isWrite() && e.path().equals("/etc/spaas/bootstrap.sh")) {
                write = i;
                assertEquals(f.repo("bootstrap/n1.sh"), new String(e.content(), StandardCharsets.UTF_8));
                assertEquals("700", e.mode());
            }
            if (!e.isWrite() && e.command().equals(CHECK)) check = i;
        }
        assertTrue(write >= 0, "skripta nije uploadana: " + n1.events());
        assertTrue(check > write, "provjera prije uploada: " + n1.commands());
    }

    @Test
    void currentScriptNotUploadedAgain() {
        applied("n1");
        f.node("n1").when(CHECK, ok(""));
        svc.check("n1");
        assertEquals(List.of(), f.node("n1").writes());
        assertTrue(f.node("n1").commands().contains(CHECK));
    }

    @Test
    void unreachableNodeRecordedAsUnavailableNotInSync() {
        applied("n1");
        f.node("n1").when(CHECK, ok(""));
        svc.check("n1");
        f.unreachable.add("n1");

        ProfileDriftService.Status s = svc.check("n1");

        assertNull(s.inSync());
        assertTrue(s.error().contains("nedostupan"), s.error());
        assertNull(svc.status("n1").inSync());
        List<NodeAttention.Issue> attention = svc.attention("n1");
        assertEquals(1, attention.size());
        assertEquals("profile-check-failed", attention.get(0).kind());
    }

    @Test
    void failedCheckIsNotInSync() {
        applied("n1");
        f.node("n1").when(CHECK, new net.slavus.spaas.node.ExecResult(1, "", "spaas: greška: nije root"));
        ProfileDriftService.Status s = svc.check("n1");
        assertNull(s.inSync());
        assertTrue(s.error().contains("nije root"), s.error());
    }

    @Test
    void adoptedNodeWithoutScriptChecksRenderedScriptWithoutFirewall() {
        RecordingExecutor edge = f.node("edge");
        edge.when("cat /etc/os-release", ok("ID=debian\nVERSION_ID=\"12\"\n"));
        edge.when("--check", ok(""));

        ProfileDriftService.Status s = svc.check("edge");

        assertEquals(Boolean.TRUE, s.inSync());
        var write = edge.writes().stream().filter(w -> w.path().equals(ProfileDriftService.CHECK_SCRIPT)).findFirst()
                .orElseThrow(() -> new AssertionError("skripta nije uploadana: " + edge.events()));
        String script = new String(write.content(), StandardCharsets.UTF_8);
        String steps = script.lines().filter(l -> l.startsWith("STEPS=(")).findFirst().orElseThrow();
        assertFalse(steps.contains("firewall"), steps);
        // skripta preuzetog servera ne ide na mjesto skripte pripreme (ne može se slučajno pokrenuti cijela)
        assertTrue(edge.writes().stream().noneMatch(w -> w.path().equals("/etc/spaas/bootstrap.sh")));
        assertTrue(edge.commands().contains("bash " + ProfileDriftService.CHECK_SCRIPT + " --check"));
    }

    @Test
    void scheduledCheckSkipsBusyNode() {
        applied("n1");
        applied("n2");
        f.node("n1").when(CHECK, ok(""));
        f.node("n2").when(CHECK, ok(""));
        f.node("edge").when("cat /etc/os-release", ok("ID=debian\nVERSION_ID=\"12\"\n"));
        f.ops.claim("n1", "ažuriranje OS-a");

        svc.checkAll();

        assertTrue(f.node("n1").commands().isEmpty(), f.node("n1").commands().toString());
        assertNull(svc.status("n1").checkedAt());
        assertEquals(Boolean.TRUE, svc.status("n2").inSync());
        // brava ostaje vlasniku operacije
        assertEquals("ažuriranje OS-a", f.ops.busy("n1").orElseThrow());
        assertTrue(f.ops.busy("n2").isEmpty());
    }

    @Test
    void checkAllRunsOnEveryNode() {
        applied("n1");
        applied("n2");
        f.node("n1").when(CHECK, ok(""));
        f.node("n2").when(CHECK, exit(3, DRIFT));
        f.node("edge").when("cat /etc/os-release", ok("ID=debian\nVERSION_ID=\"12\"\n"));

        Job job = NodesFixture.await(f.jobs, svc.startCheckAll("admin"));

        assertEquals(3, job.snapshot().steps().size(), job.snapshot().toString());
        for (String n : List.of("edge", "n1", "n2")) {
            assertTrue(f.node(n).commands().stream().anyMatch(c -> c.endsWith(" --check")), n);
            assertNotNull(svc.status(n).checkedAt(), n);
        }
        assertEquals(Boolean.FALSE, svc.status("n2").inSync());
        assertTrue(f.ops.busy("n1").isEmpty());
    }

    @Test
    void checkJobRefusedWhileNodeBusy() {
        f.ops.claim("n1", "priprema noda");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.startCheck("n1", "admin"));
        assertTrue(e.getMessage().contains("priprema noda"), e.getMessage());
    }

    @Test
    void checkJobReleasesNode() {
        applied("n1");
        f.node("n1").when(CHECK, exit(3, DRIFT));
        Job job = NodesFixture.await(f.jobs, svc.startCheck("n1", "admin"));
        assertEquals(Job.OK, job.status());
        assertTrue(f.ops.busy("n1").isEmpty());
        assertEquals(Boolean.FALSE, svc.status("n1").inSync());
    }

    @Test
    void applyHardensSshdThenRunsFullScript() {
        RecordingExecutor n1 = f.node("n1");
        n1.when("sshd -T", ok(HARDENED));
        n1.when(CHECK, ok(""));

        Job job = NodesFixture.await(f.jobs, svc.startApply("n1", "admin"));

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        List<String> c = n1.commands();
        int sshd = c.indexOf("bash /etc/spaas/bootstrap.sh --step sshd");
        int reload = c.indexOf(SshdHardening.RELOAD);
        int fresh = c.indexOf("true");
        int full = c.indexOf("bash /etc/spaas/bootstrap.sh");
        int check = c.indexOf(CHECK);
        assertTrue(sshd >= 0 && reload > sshd && fresh > reload && full > fresh && check > full, c.toString());
        assertTrue(n1.writes().stream().anyMatch(w -> w.path().equals("/etc/spaas/bootstrap.sh")
                && new String(w.content(), StandardCharsets.UTF_8).equals(f.repo("bootstrap/n1.sh"))));
        assertEquals(Boolean.TRUE, svc.status("n1").inSync());
        assertTrue(f.ops.busy("n1").isEmpty());
    }

    @Test
    void applyStopsWhenSshdHardeningFails() {
        RecordingExecutor n1 = f.node("n1");
        n1.when(c -> c.equals("true"), () -> new net.slavus.spaas.node.ExecResult(255, "", "Permission denied"));

        Job job = NodesFixture.await(f.jobs, svc.startApply("n1", "admin"));

        assertEquals(Job.FAILED, job.status());
        assertFalse(n1.commands().contains("bash /etc/spaas/bootstrap.sh"), n1.commands().toString());
        assertTrue(n1.commands().contains("rm -f " + SshdHardening.DROPIN), n1.commands().toString());
    }

    @Test
    void applyRefusesAdoptedNode() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.startApply("edge", "admin"));
        assertTrue(e.getMessage().contains("ojačavanje"), e.getMessage());
        assertTrue(f.ops.busy("edge").isEmpty());
    }
}
