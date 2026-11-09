package net.slavus.spaas.osupdate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.osupdate.OsUpdateStatus.PackageUpdate;
import net.slavus.spaas.provision.OsUpdateHints;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OsUpdateStatusServiceTest {

    @TempDir
    Path tmp;

    OsUpdateFixture f;
    OsUpdateStatusService svc;

    @BeforeEach
    void setUp() throws Exception {
        f = new OsUpdateFixture(tmp);
        svc = f.status();
    }

    private static String res(String name) {
        return OsUpdateFixture.resource(name);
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
        assertTrue(rocky.contains(new PackageUpdate("alternatives.x86_64", "1.24-1.el9", "1.24-2.el9", false)));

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

    /** Rezerva bez needs-restarting: samo izlaz koji izgleda kao inačice kernela, i samo za paket kernel. */
    @Test
    void kernelFallbackOnlyForKernelPackageVersions() {
        String running = "5.14.0-427.13.1.el9_4.x86_64";
        assertEquals(Boolean.TRUE, OsUpdateStatus.kernelReboot(0,
                "5.14.0-427.13.1.el9_4.x86_64\n5.14.0-503.11.1.el9_5.x86_64\n", running));
        assertEquals(Boolean.FALSE, OsUpdateStatus.kernelReboot(0, "5.14.0-427.13.1.el9_4.x86_64\n", running));
        // pipefail: rpm nije uspio (npr. "package kernel is not installed")
        assertNull(OsUpdateStatus.kernelReboot(1, "package kernel is not installed\n", running));
        assertNull(OsUpdateStatus.kernelReboot(0, "package kernel is not installed\n", running));
        assertNull(OsUpdateStatus.kernelReboot(0, "", running));
        // kernel-ml (elrepo) ili kernel-rt: pokrenuti kernel nije iz paketa kernel
        assertNull(OsUpdateStatus.kernelReboot(0, "5.14.0-427.13.1.el9_4.x86_64\n",
                "6.11.5-1.el9.elrepo.x86_64"));

        f.node("n2").needsRestartingMissing = true;
        f.node("n2").runningKernel = "6.11.5-1.el9.elrepo.x86_64";
        OsUpdateStatus s = svc.refresh("n2");
        assertFalse(s.rebootRequired());
        f.node("n2").runningKernel = "5.14.0-427.13.1.el9_4.x86_64";
        f.node("n2").kernels = new ExecResult(0, "5.14.0-427.13.1.el9_4.x86_64\n5.14.0-503.11.1.el9_5.x86_64\n", "");
        assertTrue(svc.refresh("n2").rebootRequired());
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
        assertTrue(f.node("n3").commands().contains(OsUpdateStatusService.APT_UPDATE));
        assertTrue(OsUpdateStatusService.APT_UPDATE.contains("DPkg::Lock::Timeout=30"));
        assertEquals(Optional.empty(), svc.hint("n1"));

        // neuspjela provjera čuva zadnje stanje uz grešku
        f.node("n3").ex.when(OsUpdateStatusService.APT_UPDATE::equals,
                () -> new ExecResult(100, "", "E: Could not get lock /var/lib/apt/lists/lock"));
        assertThrows(IllegalStateException.class, () -> svc.refresh("n3"));
        OsUpdateStatusService.View v = svc.status("n3");
        assertEquals(67, v.status().available());
        assertTrue(v.error().contains("Could not get lock"), v.error());
    }

    /** Provjera samo čita: ne uzima bravu noda, a node na kojem radi druga operacija preskače ili odbija. */
    @Test
    void statusCheckDoesNotHoldNodeLock() {
        Job.Snapshot s = f.await(svc.startCheck("n1", "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(f.ops.busy("n1").isEmpty());

        f.ops.claim("n1", "ažuriranje OS-a");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.startCheck("n1", "admin"));
        assertTrue(e.getMessage().contains("ažuriranje OS-a"));
        int before = f.node("n1").commands().size();
        svc.scheduled();
        assertEquals(before, f.node("n1").commands().size(), "zakazana provjera preskače zauzeti node");
        assertTrue(f.node("n2").commands().contains(OsUpdateStatusService.DNF_CHECK));
        assertEquals("ažuriranje OS-a", f.ops.busy("n1").orElseThrow(), "tuđa brava ostaje");
    }

    @Test
    void heldDockerPackagesShownInStatusAndAttention() {
        f.node("n3").heldFile = List.of("docker-ce");
        assertTrue(svc.refresh("n3").dockerHeld());
        OsUpdateHints.Hint h = svc.hint("n3").orElseThrow();
        assertTrue(h.notes().stream().anyMatch(n -> n.kind().equals("docker-held")), h.toString());
        f.node("n3").heldFile = null;
        assertFalse(svc.refresh("n3").dockerHeld());
        assertTrue(svc.hint("n3").orElseThrow().notes().isEmpty());
    }

    @Test
    void hintNeverThrowsOnBadJson() throws Exception {
        svc.refresh("n1");
        try (Connection c = f.ds.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE node_os_status SET status_json = '{nije json' WHERE node = 'n1'");
        }
        assertEquals(Optional.empty(), svc.hint("n1"));
    }
}
