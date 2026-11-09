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
import java.util.Optional;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.osupdate.OsUpdateService.UpdateRequest;
import net.slavus.spaas.osupdate.OsUpdateStatus.PackageUpdate;
import net.slavus.spaas.provision.OsUpdateHints;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OsUpdateServiceTest {

    @TempDir
    Path tmp;

    OsUpdateFixture f;
    OsUpdateService svc;

    @BeforeEach
    void setUp() throws Exception {
        f = new OsUpdateFixture(tmp);
        svc = f.service();
    }

    private static String res(String name) {
        return OsUpdateFixture.resource(name);
    }

    private static Job.StepView step(Job.Snapshot s, String prefix) {
        return s.steps().stream().filter(v -> v.name().startsWith(prefix)).findFirst()
                .orElseThrow(() -> new AssertionError("nema koraka " + prefix + ": " + s.steps()));
    }

    private static boolean hasStep(Job.Snapshot s, String prefix) {
        return s.steps().stream().anyMatch(v -> v.name().startsWith(prefix));
    }

    // ---- parsiranje (fiksture snimljene na Rocky 9.4, Ubuntu 24.04 i Debian 12) ----

    @Test
    void parsesDnfAndAptOutput() {
        OsUpdateStatus.Packages rocky = OsUpdateStatus.dnf(res("rocky9-check-update.txt"),
                res("rocky9-updateinfo-security.txt"), res("rocky9-rpm-qa.txt"));
        assertEquals(109, rocky.list().size());
        assertEquals(57, rocky.security());
        assertEquals(List.of("appstream", "baseos", "extras"), OsUpdateStatus.dnfRepos(res("rocky9-repolist.txt")));
        assertEquals(Boolean.TRUE, OsUpdateStatus.needsRestarting(1, res("rocky9-needs-restarting-yes.txt")));
        assertEquals(Boolean.FALSE, OsUpdateStatus.needsRestarting(0, res("rocky9-needs-restarting-no.txt")));
        // bez dodatka dnf-plugins-core: "No such command" (izlaz 1) nije "treba restart"
        assertNull(OsUpdateStatus.needsRestarting(1, "No such command: needs-restarting. Please use /usr/bin/dnf"));

        OsUpdateStatus.Packages ubuntu = OsUpdateStatus.apt(res("ubuntu2404-apt-list-upgradable.txt"));
        assertEquals(67, ubuntu.list().size());
        assertEquals(43, ubuntu.security());
        List<String> repos = OsUpdateStatus.aptRepos(res("ubuntu2404-apt-cache-policy.txt"));
        assertEquals(List.of("http://security.ubuntu.com/ubuntu noble-security",
                "http://archive.ubuntu.com/ubuntu noble-backports", "http://archive.ubuntu.com/ubuntu noble-updates",
                "http://archive.ubuntu.com/ubuntu noble"), repos);

        // Debian 12 je sada oldstable: apt ispisuje suite oldstable-security, ne bookworm-security
        OsUpdateStatus.Packages debian = OsUpdateStatus.apt(res("debian12-apt-list-upgradable.txt"));
        assertEquals(44, debian.list().size());
        assertEquals(9, debian.security());
        assertEquals(List.of("http://deb.debian.org/debian-security bookworm-security",
                "http://deb.debian.org/debian bookworm-updates", "http://deb.debian.org/debian bookworm"),
                OsUpdateStatus.aptRepos(res("debian12-apt-cache-policy.txt")));
    }

    @Test
    void packageListParsed() {
        List<PackageUpdate> rocky = OsUpdateStatus.dnf(res("rocky9-check-update.txt"),
                res("rocky9-updateinfo-security.txt"), res("rocky9-rpm-qa.txt")).list();
        assertTrue(rocky.contains(new PackageUpdate("glibc.x86_64", "2.34-100.el9", "2.34-284.el9_8.4", true)),
                rocky.toString());
        assertTrue(rocky.contains(new PackageUpdate("tar.x86_64", "2:1.34-6.el9_1", "2:1.34-13.el9_8", true)));
        assertTrue(rocky.contains(new PackageUpdate("alternatives.x86_64", "1.24-1.el9", "1.24-2.el9", false)),
                rocky.stream().filter(p -> p.name().startsWith("alternatives")).toList().toString());

        List<PackageUpdate> ubuntu = OsUpdateStatus.apt(res("ubuntu2404-apt-list-upgradable.txt")).list();
        assertTrue(ubuntu.contains(new PackageUpdate("apt", "2.7.14build2", "2.8.4ubuntu0.1", true)));
        assertTrue(ubuntu.contains(new PackageUpdate("base-files", "13ubuntu10", "13ubuntu10.5", false)));

        // dnf prelama predugo ime paketa u novi redak
        String wrapped = "\nvery-long-package-name-that-does-not-fit-the-column.noarch\n"
                + "                                       1.2-3.el9                          appstream\n"
                + "zlib.x86_64                            1.2.11-41.el9                      baseos\n"
                + "Obsoleting Packages\n"
                + "grub2-tools.x86_64                     1:2.06-80.el9                      baseos\n";
        List<PackageUpdate> w = OsUpdateStatus.dnf(wrapped, "", "zlib.x86_64 1.2.11-40.el9\n").list();
        assertEquals(List.of(
                new PackageUpdate("very-long-package-name-that-does-not-fit-the-column.noarch", null, "1.2-3.el9", false),
                new PackageUpdate("zlib.x86_64", "1.2.11-40.el9", "1.2.11-41.el9", false)), w);
    }

    // ---- stanje i pažnja ----

    @Test
    void statusCollectedCachedAndHinted() {
        OsUpdateStatus s = svc.refresh("n2");
        assertEquals(109, s.available());
        assertEquals(57, s.security());
        assertFalse(s.rebootRequired());
        assertEquals("5.14.0-427.13.1.el9_4.x86_64", s.kernel());
        assertEquals(Instant.ofEpochSecond(1792088048), s.lastBoot());
        assertEquals(List.of("appstream", "baseos", "extras"), s.repos());
        assertTrue(s.packages().get(0).security(), "sigurnosni paketi prvi");
        // samo čitanje: nikakva nadogradnja ni restart
        assertTrue(f.node("n2").commands().stream().noneMatch(c -> c.contains("upgrade") && !c.contains("check")
                || c.contains("reboot")), f.node("n2").commands().toString());

        f.node("n3").rebootRequired = true;
        svc.refresh("n3");
        assertEquals(Optional.of(new OsUpdateHints.Hint(43, true)), svc.hint("n3"));
        assertTrue(f.node("n3").commands().contains(OsUpdateService.APT_UPDATE));
        assertEquals(Optional.empty(), svc.hint("n1"));

        // neuspjela provjera čuva zadnje stanje uz grešku
        f.node("n3").ex.when(OsUpdateService.APT_UPDATE::equals,
                () -> new ExecResult(100, "", "E: Could not get lock /var/lib/apt/lists/lock"));
        assertThrows(IllegalStateException.class, () -> svc.refresh("n3"));
        OsUpdateService.View v = svc.status("n3");
        assertEquals(67, v.status().available());
        assertTrue(v.error().contains("Could not get lock"), v.error());
    }

    // ---- politika restarta ----

    @Test
    void rebootOnlyIfNeeded() {
        Job.Snapshot s = f.await(svc.startUpdate("n1", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertFalse(f.node("n1").commands().contains(OsUpdateService.REBOOT));
        assertTrue(step(s, "Restart (politika if-needed)").detail().contains("ne treba"));
        assertTrue(f.node("n1").commands().stream().anyMatch(c -> c.contains("full-upgrade")
                && c.contains("DEBIAN_FRONTEND=noninteractive") && c.contains("--force-confold")
                && c.contains("--force-confdef") && c.contains("NEEDRESTART_MODE=l")));

        f.node("n4").rebootRequiredAfterUpgrade = true;
        s = f.await(svc.startUpdate("n4", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(f.node("n4").commands().contains(OsUpdateService.REBOOT));
        // restart tek nakon nadogradnje
        List<String> c = f.node("n4").commands();
        assertTrue(c.indexOf(OsUpdateService.REBOOT) > c.stream().filter(x -> x.contains("full-upgrade"))
                .map(c::indexOf).findFirst().orElseThrow());
    }

    @Test
    void neverPolicySkipsReboot() {
        f.node("n1").rebootRequiredAfterUpgrade = true;
        Job.Snapshot s = f.await(svc.startUpdate("n1", new UpdateRequest(false, "never", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertFalse(f.node("n1").commands().contains(OsUpdateService.REBOOT));
        assertTrue(step(s, "Restart (politika never)").detail().contains("restart TREBA"));
        // stanje nakon ažuriranja i dalje kaže da restart treba
        assertTrue(svc.hint("n1").orElseThrow().rebootRequired());
    }

    @Test
    void adoptedDefaultsToBackupAndNeverReboot() {
        f.node("edge").rebootRequiredAfterUpgrade = true;
        Job.Snapshot s = f.await(svc.startUpdate("edge", null, "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(hasStep(s, "Restart (politika never)"), s.steps().toString());
        assertFalse(f.node("edge").commands().contains(OsUpdateService.REBOOT));
        // izričito odabrana politika vrijedi i za preuzeti server
        s = f.await(svc.startUpdate("edge", new UpdateRequest(null, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(f.node("edge").commands().contains(OsUpdateService.REBOOT));
        assertEquals("caddy radi", step(s, "Health check: Caddy").detail());
        assertTrue(hasStep(s, "WireGuard sučelje na edgeu"));
        assertFalse(hasStep(s, "WireGuard handshake"), "edge nema handshake sa samim sobom");
    }

    @Test
    void windowWaitsAndSkipsWhenExpired() {
        // nedjelja 01:00, prozor n3 je Sun 03:00-05:00: posao čeka početak prozora pa restarta
        f.node("n3").rebootRequiredAfterUpgrade = true;
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(false, "window", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(s.log().contains("restart čeka prozor 2026-11-08T03:00:00Z"), s.log());
        assertTrue(f.node("n3").commands().contains(OsUpdateService.REBOOT));
        assertTrue(f.sleeps.contains(Duration.ofMinutes(117)), f.sleeps.toString()); // 01:03 → 03:00

        // prozor istječe dok nadogradnja traje: restart se preskače i javlja
        OsUpdateFixture g;
        try {
            g = new OsUpdateFixture(tmp.resolve("g"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        g.now.set(Instant.parse("2026-11-08T04:50:00Z"));
        g.node("n3").rebootRequiredAfterUpgrade = true;
        g.node("n3").upgradeTakes = Duration.ofMinutes(20);
        s = g.await(g.service().startUpdate("n3", new UpdateRequest(false, "window", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertFalse(g.node("n3").commands().contains(OsUpdateService.REBOOT));
        assertTrue(step(s, "Restart (politika window)").detail().startsWith("PRESKOČEN: prozor"),
                step(s, "Restart").detail());
    }

    @Test
    void windowFormatValidated() {
        assertEquals(new RebootPolicy.Window(java.time.DayOfWeek.SUNDAY, java.time.LocalTime.of(3, 0),
                java.time.LocalTime.of(5, 0)), RebootPolicy.Window.parse("Sun 03:00-05:00"));
        for (String bad : List.of("Sunday 03:00-05:00", "Sun 3:00-05:00", "Sun 03:00-24:00", "Sun 03:00", "")) {
            assertThrows(IllegalArgumentException.class, () -> RebootPolicy.Window.parse(bad), bad);
        }
        // prozor preko ponoći
        RebootPolicy.Occurrence o = RebootPolicy.Window.parse("Sat 23:00-01:00")
                .next(Instant.parse("2026-11-08T00:30:00Z"));
        assertEquals(Instant.parse("2026-11-07T23:00:00Z"), o.start());
        assertEquals(Instant.parse("2026-11-08T01:00:00Z"), o.end());

        // node bez prozora ili s neispravnim prozorom: 422 prije posla, brava se ne uzima
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n1", new UpdateRequest(false, "window", null), "admin"));
        assertTrue(e.getMessage().contains("updates.window"), e.getMessage());
        f.commit(Map.of("nodes/n4.yml", "name: n4\naddress: 203.0.113.5\nhostKey: SHA256:d\norigin: spaas\n"
                + "updates: {window: \"nedjelja u 3\"}\nos: {id: ubuntu, version: \"24.04\", family: debian}\n"));
        assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n4", new UpdateRequest(false, "window", null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> svc.startUpdate("n1", new UpdateRequest(false, "sometimes", null), "admin"));
        assertTrue(f.ops.busy("n1").isEmpty());
        assertTrue(f.ops.busy("n4").isEmpty());
    }

    // ---- čekanje nakon restarta ----

    @Test
    void waitsForSshAndHandshakeAfterReboot() {
        f.node("n3").rebootRequiredAfterUpgrade = true;
        // dva pokušaja: node se još nije spustio (stari boot_id), pa dva neuspjela spajanja, pa novi boot_id
        f.node("n3").oldBootReads.set(2);
        f.node("n3").downAfterReboot.set(2);
        // handshake od prije restarta (mlađi od 3 min) se ne prihvaća
        f.node("n3").staleHandshakes.set(2);
        Job.Snapshot s = f.await(svc.startUpdate("n3", new UpdateRequest(false, "if-needed", null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertEquals("node je ponovno dostupan nakon 50 s", step(s, "Čekanje SSH-a").detail());
        assertEquals("zadnji handshake prije 5 s", step(s, "WireGuard handshake").detail());
        assertEquals("rade: shop", step(s, "Health check: shop").detail());
        // SSH: svakih 10 s, tri neuspjela spajanja; handshake: dvije stare provjere
        assertTrue(f.sleeps.stream().filter(d -> d.equals(Duration.ofSeconds(10))).count() >= 6, f.sleeps.toString());
        List<String> names = s.steps().stream().map(Job.StepView::name).toList();
        assertTrue(names.indexOf("Restart noda") < names.indexOf("Čekanje SSH-a (do 10 min)"));
        assertTrue(names.indexOf("Čekanje SSH-a (do 10 min)") < names.indexOf("WireGuard handshake s edgeom (do 3 min)"));
        assertTrue(names.indexOf("WireGuard handshake s edgeom (do 3 min)") < names.indexOf("Health check: shop"));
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
        assertTrue(c.contains(OsUpdateService.REBOOT));
        assertTrue(c.stream().noneMatch(x -> x.startsWith(OsUpdateService.DNF_UPGRADE)), "samo restart, bez nadogradnje");
        assertEquals("rade: web, db", step(s, "Health check: app").detail());
        assertTrue(hasStep(s, "WireGuard handshake"));
        assertTrue(f.backupsStarted.isEmpty());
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
        long upgrades = f.node("n2").commands().stream().filter(x -> x.startsWith(OsUpdateService.DNF_UPGRADE)).count();
        assertEquals(1, upgrades, "nakon neuspjelog backupa nema nadogradnje");
    }

    @Test
    void dockerPackagesHeldWithoutLiveRestore() {
        f.node("n2").liveRestore = false;
        Job.Snapshot s = f.await(svc.startUpdate("n2", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(step(s, "Docker bez live-restore").detail().startsWith("UPOZORENJE"));
        String upgrade = f.node("n2").commands().stream().filter(x -> x.startsWith(OsUpdateService.DNF_UPGRADE))
                .findFirst().orElseThrow();
        assertTrue(upgrade.contains("--exclude=docker-ce") && upgrade.contains("--exclude=containerd.io"), upgrade);

        // Debian: apt-mark hold samo za vrijeme posla
        f.node("n3").liveRestore = false;
        f.node("n3").ex.when(c -> c.contains("apt-mark hold"), () -> new ExecResult(0, "docker-ce\ncontainerd.io\n",
                ""));
        s = f.await(svc.startUpdate("n3", new UpdateRequest(false, null, null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        List<String> c = f.node("n3").commands();
        int hold = indexOf(c, "apt-mark hold");
        int upgradeIdx = indexOf(c, "full-upgrade");
        int unhold = c.indexOf("apt-mark unhold docker-ce containerd.io");
        assertTrue(hold >= 0 && hold < upgradeIdx && upgradeIdx < unhold, c.toString());

        // izričita potvrda: bez zadržavanja
        Job.Snapshot confirmed = f.await(svc.startUpdate("n2", new UpdateRequest(false, null, true), "admin"));
        assertEquals(Job.OK, confirmed.status());
        List<String> upgrades = f.node("n2").commands().stream().filter(x -> x.startsWith(OsUpdateService.DNF_UPGRADE))
                .toList();
        assertEquals(OsUpdateService.DNF_UPGRADE, upgrades.get(upgrades.size() - 1));
    }

    private static int indexOf(List<String> commands, String part) {
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains(part)) return i;
        }
        return -1;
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
        assertNotNull(svc.status("n1").status(), "stanje se osvježava nakon ažuriranja");
    }
}
