package net.slavus.spaas.osupdate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.osupdate.NodeUpdateJob.UpdateRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeUpdateJobTest {

    @TempDir
    Path tmp;

    OsUpdateFixture f;
    OsUpdateStatusService status;
    NodeUpdateJob svc;

    @BeforeEach
    void setUp() throws Exception {
        f = new OsUpdateFixture(tmp);
        status = f.status();
        svc = f.job(status);
    }

    static Job.StepView step(Job.Snapshot s, String prefix) {
        return s.steps().stream().filter(v -> v.name().startsWith(prefix)).findFirst()
                .orElseThrow(() -> new AssertionError("nema koraka " + prefix + ": " + s.steps()));
    }

    static boolean hasStep(Job.Snapshot s, String prefix) {
        return s.steps().stream().anyMatch(v -> v.name().startsWith(prefix));
    }

    private static boolean isUpgrade(String c) {
        return c.contains("dnf -y upgrade") || c.contains("full-upgrade");
    }

    private static int indexOf(List<String> commands, String part) {
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains(part)) return i;
        }
        return -1;
    }

    /** Pokreće zakazivač i čeka posao restarta u prozoru koji je pokrenuo (ako ga je pokrenuo). */
    private Job.Snapshot tickAndAwait() {
        int before = jobsCount();
        svc.tick();
        List<Job> started = f.startedJobs(before);
        if (started.isEmpty()) return null;
        return f.await(started.get(started.size() - 1).id());
    }

    private int jobsCount() {
        return f.jobIds.size();
    }

    // ---- politika restarta ----

    @Test
    void rebootOnlyIfNeeded() {
        Job.Snapshot s = f.await(svc.startUpdate("n1", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertFalse(f.node("n1").commands().contains(NodeUpdateJob.REBOOT));
        assertTrue(step(s, "Restart (politika if-needed)").detail().contains("ne treba"));
        String upgrade = f.node("n1").commands().stream().filter(NodeUpdateJobTest::isUpgrade).findFirst()
                .orElseThrow();
        // nadogradnja kao jedinica systemd-a: prekid SSH-a ne prekida dpkg
        assertTrue(upgrade.startsWith("systemd-run --unit=spaas-os-upgrade --wait --pipe --collect"), upgrade);
        for (String part : List.of("--setenv=DEBIAN_FRONTEND=noninteractive", "--setenv=NEEDRESTART_MODE=l",
                "--force-confold", "--force-confdef", "DPkg::Lock::Timeout=600")) {
            assertTrue(upgrade.contains(part), part + " u " + upgrade);
        }

        f.node("n4").rebootRequiredAfterUpgrade = true;
        s = f.await(svc.startUpdate("n4", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        List<String> c = f.node("n4").commands();
        assertTrue(c.indexOf(NodeUpdateJob.REBOOT) > indexOf(c, "full-upgrade"));
    }

    @Test
    void neverPolicySkipsReboot() {
        f.node("n1").rebootRequiredAfterUpgrade = true;
        Job.Snapshot s = f.await(svc.startUpdate("n1", new UpdateRequest(false, "never", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertFalse(f.node("n1").commands().contains(NodeUpdateJob.REBOOT));
        assertTrue(step(s, "Restart (politika never)").detail().contains("restart TREBA"));
        assertTrue(status.hint("n1").orElseThrow().rebootRequired());
    }

    @Test
    void unknownRebootNeedMeansNoReboot() {
        // RHEL bez needs-restarting, pokrenut kernel-ml: ne zna se, pa restarta nema
        f.node("n2").needsRestartingMissing = true;
        f.node("n2").runningKernel = "6.11.5-1.el9.elrepo.x86_64";
        Job.Snapshot s = f.await(svc.startUpdate("n2", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(step(s, "Restart (politika if-needed)").detail().startsWith("treba li restart: nepoznato, bez "
                + "restarta"), step(s, "Restart").detail());
        assertFalse(f.node("n2").commands().contains(NodeUpdateJob.REBOOT));
    }

    @Test
    void adoptedDefaultsToBackupAndNeverReboot() {
        f.node("edge").rebootRequiredAfterUpgrade = true;
        Job.Snapshot s = f.await(svc.startUpdate("edge", null, "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(hasStep(s, "Restart (politika never)"), s.steps().toString());
        assertFalse(f.node("edge").commands().contains(NodeUpdateJob.REBOOT));
        // izričito odabrana politika vrijedi i za preuzeti server
        f.node("edge").staleHandshakes.set(2);
        s = f.await(svc.startUpdate("edge", new UpdateRequest(null, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(f.node("edge").commands().contains(NodeUpdateJob.REBOOT));
        assertEquals("caddy radi", step(s, "Health check: Caddy").detail());
        // edge: handshakeovi peerova noviji od restarta (stari, mlađi od 3 min, se ne računaju)
        assertEquals("4 od 4 peerova ima handshake nakon restarta",
                step(s, "WireGuard handshakeovi peerova na gatewayu").detail());
        assertTrue(f.sleeps.stream().filter(d -> d.equals(Duration.ofSeconds(10))).count() >= 4);
    }

    @Test
    void windowFormatValidated() {
        assertEquals(new RebootPolicy.Window(java.time.DayOfWeek.SUNDAY, java.time.LocalTime.of(3, 0),
                java.time.LocalTime.of(5, 0)), RebootPolicy.Window.parse("Sun 03:00-05:00"));
        for (String bad : List.of("Sunday 03:00-05:00", "Sun 3:00-05:00", "Sun 03:00-24:00", "Sun 03:00", "")) {
            assertThrows(IllegalArgumentException.class, () -> RebootPolicy.Window.parse(bad), bad);
        }
        RebootPolicy.Occurrence o = RebootPolicy.Window.parse("Sat 23:00-01:00")
                .next(Instant.parse("2026-11-08T00:30:00Z"));
        assertEquals(Instant.parse("2026-11-07T23:00:00Z"), o.start());
        assertEquals(Instant.parse("2026-11-08T01:00:00Z"), o.end());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n2", new UpdateRequest(false, "window", null), "admin"));
        assertTrue(e.getMessage().contains("updates.window"), e.getMessage());
        f.commit(Map.of("nodes/n4.yml", "name: n4\naddress: 203.0.113.5\nhostKey: SHA256:d\norigin: spaas\n"
                + "updates: {window: \"nedjelja u 3\"}\nos: {id: ubuntu, version: \"24.04\", family: debian}\n"));
        assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n4", new UpdateRequest(false, "window", null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n1", new UpdateRequest(false, "sometimes", null), "admin"));
        assertTrue(f.ops.busy("n2").isEmpty());
        assertTrue(f.ops.busy("n4").isEmpty());
    }

    // ---- restart u prozoru ----

    /** Nadogradnja odmah, brava se pušta, a restart pokreće zakazivač na početku prozora. */
    @Test
    void windowUpgradesNowAndRebootsAtWindowStart() {
        f.node("n3").rebootRequiredAfterUpgrade = true;
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(false, "window", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(f.node("n3").commands().stream().anyMatch(NodeUpdateJobTest::isUpgrade));
        assertFalse(f.node("n3").commands().contains(NodeUpdateJob.REBOOT));
        assertTrue(step(s, "Restart u prozoru").detail().startsWith("zakazan za 2026-11-08T03:00:00Z"));
        assertTrue(f.ops.busy("n3").isEmpty(), "brava se ne drži dok se čeka prozor");
        assertEquals("pending", status.status("n3").plannedReboot().state());
        assertTrue(status.hint("n3").orElseThrow().notes().stream().anyMatch(n -> n.kind().equals("reboot-scheduled")));

        f.now.set(Instant.parse("2026-11-08T02:59:00Z"));
        assertNull(tickAndAwait(), "prije prozora se ništa ne pokreće");
        f.now.set(Instant.parse("2026-11-08T03:00:30Z"));
        Job.Snapshot r = tickAndAwait();
        assertNotNull(r);
        assertEquals(Job.OK, r.status(), r.log());
        assertTrue(f.node("n3").commands().contains(NodeUpdateJob.REBOOT));
        assertEquals("rade: shop", step(r, "n3: Health check: shop").detail());
        assertEquals("done", status.status("n3").plannedReboot().state());
        assertNull(tickAndAwait(), "gotov plan se ne ponavlja");
    }

    /** Repo u novijem formatu (kontroler samo čita): restart u prozoru čeka, ne dira node. */
    @Test
    void windowRebootSkippedWhileRepoFormatNewer() {
        f.node("n3").rebootRequiredAfterUpgrade = true;
        f.await(svc.startUpdate("n3", new UpdateRequest(false, "window", null), "admin"));
        String cluster = new String(f.store.read("cluster.yml").orElseThrow(),
                java.nio.charset.StandardCharsets.UTF_8) + "formatVersion: 3\n";
        net.slavus.spaas.change.CommitPush.runFormatChange(f.store, f.store.head(),
                Map.of("cluster.yml", cluster.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.util.Set.of(),
                "noviji kontroler", "test", Map.of());
        f.now.set(Instant.parse("2026-11-08T03:00:30Z"));
        assertNull(tickAndAwait(), "noviji format: ništa se ne pokreće");
        assertFalse(f.node("n3").commands().contains(NodeUpdateJob.REBOOT));
        assertEquals("pending", status.status("n3").plannedReboot().state());
    }

    @Test
    void windowExpiredSkipsAndReports() {
        f.node("n3").rebootRequiredAfterUpgrade = true;
        f.await(svc.startUpdate("n3", new UpdateRequest(false, "window", null), "admin"));
        // kontroler nije radio za vrijeme prozora
        f.now.set(Instant.parse("2026-11-08T05:30:00Z"));
        assertNull(tickAndAwait());
        assertFalse(f.node("n3").commands().contains(NodeUpdateJob.REBOOT));
        OsUpdateStatusService.PlannedReboot p = status.status("n3").plannedReboot();
        assertEquals("expired", p.state());
        assertTrue(p.message().contains("prozor je istekao"), p.message());
        assertTrue(status.hint("n3").orElseThrow().notes().stream().anyMatch(n -> n.kind().equals("reboot-window")));
    }

    /** Plan je u SQLiteu: novi proces kontrolera (nova instanca, isti DB) ga pokreće u prozoru. */
    @Test
    void windowPlanSurvivesControllerRestart() {
        f.node("n3").rebootRequiredAfterUpgrade = true;
        f.await(svc.startUpdate("n3", new UpdateRequest(false, "window", null), "admin"));
        svc = f.job();
        f.now.set(Instant.parse("2026-11-08T03:10:00Z"));
        Job.Snapshot r = tickAndAwait();
        assertNotNull(r);
        assertEquals(Job.OK, r.status(), r.log());
        assertTrue(f.node("n3").commands().contains(NodeUpdateJob.REBOOT));
    }

    // ---- čekanje nakon restarta ----

    @Test
    void waitsForSshAndHandshakeAfterReboot() {
        f.node("n3").rebootRequiredAfterUpgrade = true;
        f.node("n3").oldBootReads.set(2);
        f.node("n3").downAfterReboot.set(2);
        f.node("n3").staleHandshakes.set(2);
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertEquals("node je ponovno dostupan nakon 50 s", step(s, "Čekanje SSH-a").detail());
        assertEquals("zadnji handshake prije 5 s", step(s, "WireGuard handshake").detail());
        assertEquals("rade: shop", step(s, "Health check: shop").detail());
        List<String> names = s.steps().stream().map(Job.StepView::name).toList();
        assertTrue(names.indexOf("Restart noda") < names.indexOf("Čekanje SSH-a (do 10 min)"));
        assertTrue(names.indexOf("Čekanje SSH-a (do 10 min)") < names.indexOf("WireGuard handshake s gatewayem (do 3 min)"));
        assertTrue(names.indexOf("WireGuard handshake s gatewayem (do 3 min)") < names.indexOf("Health check: shop"));
    }

    @Test
    void sshTimeoutFailsTheNode() {
        f.node("n1").rebootRequiredAfterUpgrade = true;
        f.node("n1").downAfterReboot.set(Integer.MAX_VALUE);
        Job.Snapshot s = f.await(svc.startUpdate("n1", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.FAILED, s.status());
        assertTrue(step(s, "Čekanje SSH-a").detail().contains("10 min"), step(s, "Čekanje SSH-a").detail());
        assertFalse(hasStep(s, "WireGuard"));
        assertTrue(f.ops.busy("n1").isEmpty(), "brava se otpušta i nakon neuspjeha");
    }

    @Test
    void rebootOnlyJob() {
        Job.Snapshot s = f.await(svc.startReboot("n2", "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        List<String> c = f.node("n2").commands();
        assertTrue(c.contains(NodeUpdateJob.REBOOT));
        assertTrue(c.stream().noneMatch(NodeUpdateJobTest::isUpgrade), "samo restart, bez nadogradnje");
        assertEquals("rade: web, db", step(s, "Health check: app").detail());
        assertTrue(hasStep(s, "WireGuard handshake"));
        assertTrue(f.backupsStarted.isEmpty());
    }

    @Test
    void rebootRefusedWhileServiceHasUnfinishedPgMajor() {
        // nedovršena nova glavna verzija Postgresa: restart: always bi pokrenuo bazu na praznom _data
        svc.guardedServices = n -> n.equals("n2") ? List.of("app") : List.of();

        Job.Snapshot s = f.await(svc.startReboot("n2", "admin"));

        assertEquals(Job.FAILED, s.status(), s.log());
        assertFalse(f.node("n2").commands().contains(NodeUpdateJob.REBOOT));
        assertTrue(step(s, "Restart noda").detail().contains("app"), step(s, "Restart noda").detail());
        assertTrue(f.ops.busy("n2").isEmpty());
    }

    // ---- nadogradnja ----

    @Test
    void upgradeFallsBackToNohupWithoutSystemdRunWait() {
        f.node("n3").systemdVersion = "systemd 219\n+PAM";
        f.node("n3").ex.seed(NodeUpdateJob.UPGRADE_EXIT, "0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        String start = f.node("n3").commands().stream().filter(NodeUpdateJobTest::isUpgrade).findFirst().orElseThrow();
        assertTrue(start.startsWith("mkdir -p /var/lib/spaas && rm -f " + NodeUpdateJob.UPGRADE_EXIT + " && nohup env"),
                start);
        assertTrue(f.node("n3").ex.reads().contains(NodeUpdateJob.UPGRADE_EXIT));
    }

    // ---- backup, Docker i brava ----

    @Test
    void backupBeforeUpgradeAndFailedBackupStopsNode() {
        Job.Snapshot s = f.await(svc.startUpdate("n2", new UpdateRequest(true, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertEquals(List.of("app"), f.backupsStarted);

        f.failingBackups.add("app");
        s = f.await(svc.startUpdate("n2", new UpdateRequest(true, null, null), "admin"));
        assertEquals(Job.FAILED, s.status());
        assertTrue(step(s, "Backup: app").detail().contains("backup nije uspio"), step(s, "Backup: app").detail());
        assertEquals(1, f.node("n2").commands().stream().filter(NodeUpdateJobTest::isUpgrade).count(),
                "nakon neuspjelog backupa nema nadogradnje");
    }

    @Test
    void servicesWithoutBackupWarnButDoNotBlock() {
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(true, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(step(s, "Backup: shop").detail().startsWith("UPOZORENJE"));
        assertEquals("UPOZORENJE: 1 servisa bez backupa (shop); ažuriranje se nastavlja",
                s.steps().stream().filter(v -> v.name().equals("Backup")).findFirst().orElseThrow().detail());
        assertTrue(f.node("n3").commands().stream().anyMatch(NodeUpdateJobTest::isUpgrade));
    }

    @Test
    void dockerPackagesHeldWithoutLiveRestore() {
        f.node("n2").liveRestore = false;
        Job.Snapshot s = f.await(svc.startUpdate("n2", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(step(s, "Paketi Dockera").detail().startsWith("UPOZORENJE: live-restore nije uključen"));
        String upgrade = f.node("n2").commands().stream().filter(NodeUpdateJobTest::isUpgrade).findFirst()
                .orElseThrow();
        assertTrue(upgrade.contains("--exclude=docker-ce") && upgrade.contains("--exclude=containerd.io"), upgrade);

        // izričita potvrda: bez zadržavanja
        Job.Snapshot confirmed = f.await(svc.startUpdate("n2", new UpdateRequest(false, null, true), "admin"));
        assertEquals(Job.OK, confirmed.status());
        List<String> upgrades = f.node("n2").commands().stream().filter(NodeUpdateJobTest::isUpgrade).toList();
        assertFalse(upgrades.get(upgrades.size() - 1).contains("--exclude"));
    }

    /** Debian: zadržani paketi su u oznaci na nodeu i otpuštaju se kroz novu vezu i kad nadogradnja padne. */
    @Test
    void debianHoldRecordedAndAlwaysReleased() {
        f.node("n3").liveRestore = false;
        f.node("n3").upgradeExit = 100;
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.FAILED, s.status());
        List<String> c = f.node("n3").commands();
        int hold = c.indexOf(NodeUpdateJob.HOLD);
        int upgrade = indexOf(c, "full-upgrade");
        int release = c.lastIndexOf(NodeUpdateJob.RELEASE_HELD);
        assertTrue(hold >= 0 && hold < upgrade && upgrade < release, c.toString());
        assertNull(f.node("n3").heldFile, "oznaka je obrisana");
        assertTrue(NodeUpdateJob.HOLD.contains(">> " + OsUpdateStatusService.HELD_FILE));
        assertTrue(step(s, "Zadržani paketi Dockera").detail().contains("docker-ce, containerd.io"));

        // oznaka ostala od prekinutog ažuriranja: otpušta se na početku sljedećeg
        f.node("n3").heldFile = List.of("docker-ce");
        f.node("n3").liveRestore = true;
        f.node("n3").upgradeExit = 0;
        int from = f.node("n3").commands().size();
        s = f.await(svc.startUpdate("n3", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        List<String> after = f.node("n3").commands().subList(from, f.node("n3").commands().size());
        assertTrue(after.indexOf(NodeUpdateJob.RELEASE_HELD) < indexOf(after, "full-upgrade"), after.toString());
        assertNull(f.node("n3").heldFile);
    }

    @Test
    void dockerHeldWhenInfoHangsOrMajorUpgrade() {
        // docker info visi (timeout 20 → 124), a Docker je instaliran: live-restore se ne zna
        f.node("n2").dockerInfo = new ExecResult(124, "", "");
        Job.Snapshot s = f.await(svc.startUpdate("n2", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(step(s, "Paketi Dockera").detail().contains("docker info ne odgovara (istek od 20 s)"));
        assertTrue(NodeUpdateJob.LIVE_RESTORE.startsWith("timeout 20 "));
        // bez Dockera: ništa se ne zadržava
        f.node("n1").dockerInfo = new ExecResult(127, "", "docker: command not found");
        f.node("n1").dockerInstalled = false;
        s = f.await(svc.startUpdate("n1", new UpdateRequest(false, null, null), "admin"));
        assertFalse(hasStep(s, "Paketi Dockera"));

        // live-restore uključen, ali nova glavna inačica Dockera (iz zadnjeg stanja): zadržava se
        f.commitStatus("n3", "docker-ce", "5:27.3.1-1~ubuntu.24.04~noble", "5:28.0.1-1~ubuntu.24.04~noble");
        s = f.await(svc.startUpdate("n3", new UpdateRequest(false, null, null), "admin"));
        assertTrue(step(s, "Paketi Dockera").detail().contains("novu glavnu inačicu (27 → 28)"),
                step(s, "Paketi Dockera").detail());
    }

    @Test
    void updateHoldsNodeLock() {
        f.ops.claim("n1", "provjera profila");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n1", null, "admin"));
        assertTrue(e.getMessage().contains("provjera profila"));
        assertThrows(IllegalArgumentException.class, () -> svc.startReboot("n1", "admin"));
        f.ops.release("n1");
        Job.Snapshot s = f.await(svc.startUpdate("n1", null, "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(f.ops.busy("n1").isEmpty());
        assertNotNull(status.status("n1").status(), "stanje se osvježava nakon ažuriranja");
    }

    /** Korisnikov Caddy: nakon restarta se čeka njegov kontejner, a compose spaas Caddyja se ne gleda. */
    @Test
    void osUpdateWaitsForUserContainer() {
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(f.store, f.store.head(),
                java.util.Map.of("cluster.yml", (new String(f.store.read("cluster.yml").orElseThrow(),
                        java.nio.charset.StandardCharsets.UTF_8) + "caddy:\n  takenOver: false\n  mode: external\n  container: moj-caddy\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.util.Set.of(), "test", "test"));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        f.node("edge").rebootRequiredAfterUpgrade = true;
        f.node("edge").ex.when(c -> c.startsWith("docker inspect --type container") && c.contains("moj-caddy"),
                () -> new net.slavus.spaas.node.ExecResult(0, checks.incrementAndGet() > 2 ? "true\n" : "false\n", ""));
        Job.Snapshot s = f.await(svc.startUpdate("edge", new UpdateRequest(null, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertEquals("kontejner moj-caddy radi", step(s, "Health check: Caddy").detail());
        assertEquals(3, checks.get());
        assertTrue(f.node("edge").commands().stream().noneMatch(c -> c.contains("/caddy/compose.yml")));
    }
}
