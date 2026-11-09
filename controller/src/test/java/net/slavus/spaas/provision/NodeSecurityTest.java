package net.slavus.spaas.provision;

import static net.slavus.spaas.provision.NodesFixture.ok;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeSecurityTest {

    static final String HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
            + "kbdinteractiveauthentication no\nmaxauthtries 3\n";
    static final String F2B_STATUS = "Status\n|- Number of jail:\t2\n`- Jail list:\trecidive, sshd\n";
    static final String SSHD_JAIL = """
            Status for the jail: sshd
            |- Filter
            |  |- Currently failed:	0
            |  `- Journal matches:	_SYSTEMD_UNIT=sshd.service + _COMM=sshd
            `- Actions
               |- Currently banned:	2
               |- Total banned:	2
               `- Banned IP list:	198.51.100.7 2001:db8::5
            """;
    static final String RECIDIVE_JAIL = "Status for the jail: recidive\n`- Actions\n   `- Banned IP list:\t\n";

    @TempDir Path tmp;
    NodesFixture f;
    NodeSecurity svc;

    @BeforeEach
    void setUp() throws Exception {
        f = new NodesFixture(tmp);
        svc = new NodeSecurity(f.store, f.executors, f.audit);
    }

    /** Ojačan Debian node: sve provjere prolaze. */
    static void healthyDebian(RecordingExecutor ex) {
        ex.when(NodeSecurity.SSHD, ok(HARDENED));
        ex.when(NodeSecurity.FIREWALL_DEBIAN, ok("table inet spaas {\n}\n"));
        ex.when(NodeSecurity.FAIL2BAN, ok("active\n"));
        ex.when(NodeSecurity.AUTO_DEBIAN, ok("APT::Periodic::Unattended-Upgrade \"1\";\n"));
        ex.when(NodeSecurity.DOCKER_PORTS, ok("app|10.10.0.2:18000->8080/tcp\ndb|5432/tcp\nlocal|127.0.0.1:9000->9000/tcp\n"));
        ex.when(NodeSecurity.KERNEL, ok("6.8.0-47-generic\n6.8.0-47-generic\n"));
        ex.when(NodeSecurity.APPARMOR, ok("Y\n"));
        ex.when(NodeSecurity.CHRONY, ok("A29FC87B,162.159.200.123,3,1731150000.1,-0.000312,0.0001,0.0002,"
                + "-1.2,0.001,0.02,0.01,0.001,64.0,Normal\n"));
    }

    Map<String, NodeSecurity.Check> checks(String node) {
        return svc.status(node).checks().stream().collect(Collectors.toMap(NodeSecurity.Check::id, c -> c));
    }

    @Test
    void healthyDebianNodePassesEveryCheck() {
        healthyDebian(f.node("n1"));
        Map<String, NodeSecurity.Check> c = checks("n1");
        assertEquals(List.of(), c.values().stream().filter(x -> !x.ok()).toList());
        for (String id : List.of("sshd.passwordauthentication", "sshd.kbdinteractiveauthentication",
                "sshd.permitrootlogin", "sshd.maxauthtries", "firewall", "fail2ban", "auto-updates", "docker-ports",
                "kernel", "apparmor", "time-sync")) {
            assertTrue(c.containsKey(id), "nema provjere " + id + ": " + c.keySet());
        }
        // SELinux samo na RHEL obitelji
        assertFalse(c.containsKey("selinux"));
    }

    @Test
    void weakNodeFailsChecksWithDetail() {
        RecordingExecutor ex = f.node("n2"); // Rocky
        ex.when(NodeSecurity.SSHD, ok("passwordauthentication yes\nkbdinteractiveauthentication no\n"
                + "permitrootlogin yes\nmaxauthtries 6\n"));
        ex.when(NodeSecurity.FIREWALL_RHEL, new ExecResult(252, "not running\n", ""));
        ex.when(NodeSecurity.FAIL2BAN, new ExecResult(3, "inactive\n", ""));
        ex.when(NodeSecurity.SELINUX, ok("Permissive\n"));
        ex.when(NodeSecurity.AUTO_RHEL, new ExecResult(1, "disabled\n", ""));
        ex.when(NodeSecurity.KERNEL, ok("5.14.0-427.el9.x86_64\n5.14.0-503.el9.x86_64\n"));
        ex.when(NodeSecurity.CHRONY, ok("A29FC87B,x,3,1.0,0.250000,0,0,0,0,0,0,0,64,Normal\n"));

        Map<String, NodeSecurity.Check> c = checks("n2");

        assertFalse(c.get("sshd.passwordauthentication").ok());
        assertTrue(c.get("sshd.kbdinteractiveauthentication").ok());
        assertFalse(c.get("sshd.permitrootlogin").ok());
        assertFalse(c.get("sshd.maxauthtries").ok());
        assertFalse(c.get("firewall").ok());
        assertFalse(c.get("fail2ban").ok());
        assertFalse(c.get("selinux").ok());
        assertTrue(c.get("selinux").detail().contains("Permissive"));
        assertFalse(c.get("auto-updates").ok());
        assertFalse(c.get("kernel").ok());
        assertTrue(c.get("kernel").detail().contains("5.14.0-503.el9.x86_64"), c.get("kernel").detail());
        assertFalse(c.get("time-sync").ok());
        assertTrue(c.get("time-sync").detail().contains("250"), c.get("time-sync").detail());
        assertFalse(c.containsKey("apparmor"));
    }

    @Test
    void dockerPortsOnlyOnWgCheck() {
        RecordingExecutor n1 = f.node("n1");
        // pravila prije healthyDebian: prvo pravilo koje odgovara pobjeđuje
        n1.when(NodeSecurity.DOCKER_PORTS, ok("app|10.10.0.2:18000->8080/tcp\n"
                + "leak|0.0.0.0:8080->80/tcp, :::8080->80/tcp\nweb|0.0.0.0:443->443/tcp\n"));
        healthyDebian(n1);

        NodeSecurity.Check c = checks("n1").get("docker-ports");

        assertFalse(c.ok());
        assertTrue(c.detail().contains("leak 0.0.0.0:8080"), c.detail());
        assertTrue(c.detail().contains("web 0.0.0.0:443"), c.detail());
        assertFalse(c.detail().contains("app"), c.detail());

        // edge smije objaviti 80 i 443 na svim adresama (Caddy), ali ništa drugo
        RecordingExecutor edge = f.node("edge");
        String[] edgePorts = {"caddy|0.0.0.0:80->80/tcp, [::]:80->80/tcp, 0.0.0.0:443->443/tcp, "
                + "0.0.0.0:443->443/udp\n"};
        edge.when(c2 -> c2.equals(NodeSecurity.DOCKER_PORTS), () -> ok(edgePorts[0]));
        edge.when("cat /etc/os-release", ok("ID=debian\nVERSION_ID=\"12\"\n"));
        healthyDebian(edge);
        assertTrue(checks("edge").get("docker-ports").ok(), checks("edge").get("docker-ports").detail());
        edgePorts[0] = "caddy|0.0.0.0:80->80/tcp\nadminer|0.0.0.0:8081->8080/tcp\n";
        NodeSecurity.Check e = checks("edge").get("docker-ports");
        assertFalse(e.ok());
        assertTrue(e.detail().contains("adminer 0.0.0.0:8081"), e.detail());
    }

    @Test
    void oldKernelAndNoAppArmorReported() {
        RecordingExecutor n1 = f.node("n1");
        n1.when(c -> c.equals(NodeSecurity.KERNEL), () -> ok("6.8.0-45-generic\n6.8.0-47-generic\n"));
        n1.when(c -> c.equals(NodeSecurity.APPARMOR), () -> new ExecResult(1, "", "No such file"));
        healthyDebian(n1);
        Map<String, NodeSecurity.Check> c = checks("n1");
        assertFalse(c.get("kernel").ok());
        assertFalse(c.get("apparmor").ok());
    }

    @Test
    void unreachableNodeFails() {
        f.unreachable.add("n1");
        assertThrows(IllegalStateException.class, () -> svc.status("n1"));
    }

    @Test
    void fail2banListsJailsAndBans() {
        RecordingExecutor n1 = f.node("n1");
        n1.when(c -> c.equals(NodeSecurity.F2B_JAILS), () -> ok(F2B_STATUS));
        n1.when(c -> c.equals("fail2ban-client status 'sshd'"), () -> ok(SSHD_JAIL));
        n1.when(c -> c.equals("fail2ban-client status 'recidive'"), () -> ok(RECIDIVE_JAIL));

        List<NodeSecurity.Jail> jails = svc.fail2ban("n1");

        assertEquals(List.of(new NodeSecurity.Jail("recidive", List.of()),
                new NodeSecurity.Jail("sshd", List.of("198.51.100.7", "2001:db8::5"))), jails);
    }

    @Test
    void unbanValidatesIpAndJail() {
        RecordingExecutor n1 = f.node("n1");
        n1.when(c -> c.equals(NodeSecurity.F2B_JAILS), () -> ok(F2B_STATUS));

        for (String bad : List.of("1.2.3.4; rm -rf /", "1.2.3.4/24", "", "1.2.3", "$(id)", "1.2.3.4 ", "::1'")) {
            assertThrows(IllegalArgumentException.class, () -> svc.unban("n1", "sshd", bad, "admin"), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> svc.unban("n1", "sshd'; reboot; '", "1.2.3.4", "admin"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.unban("n1", "nginx", "1.2.3.4", "admin"));
        assertTrue(e.getMessage().contains("nginx"), e.getMessage());
        assertTrue(n1.commands().stream().noneMatch(c -> c.contains("unbanip")), n1.commands().toString());

        svc.unban("n1", "sshd", "198.51.100.7", "admin");
        svc.unban("n1", "recidive", "2001:db8::5", "admin");

        assertTrue(n1.commands().contains("fail2ban-client set 'sshd' unbanip '198.51.100.7'"), n1.commands().toString());
        assertTrue(n1.commands().contains("fail2ban-client set 'recidive' unbanip '2001:db8::5'"));
    }

    @Test
    void unbanFailureReported() {
        RecordingExecutor n1 = f.node("n1");
        n1.when(c -> c.equals(NodeSecurity.F2B_JAILS), () -> ok(F2B_STATUS));
        n1.when("unbanip", new ExecResult(255, "", "IP 198.51.100.7 is not banned"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> svc.unban("n1", "sshd", "198.51.100.7", "admin"));
        assertTrue(e.getMessage().contains("not banned"), e.getMessage());
    }

    @Test
    void fail2banConfigIsReadOnlyFileContent() {
        f.node("n1").seed("/etc/fail2ban/jail.d/spaas.local", "[sshd]\nenabled = true\n".getBytes(StandardCharsets.UTF_8));
        NodeSecurity.Fail2banConfig cfg = svc.fail2banConfig("n1");
        assertEquals("/etc/fail2ban/jail.d/spaas.local", cfg.path());
        assertEquals("[sshd]\nenabled = true\n", cfg.content());
        assertTrue(cfg.exists());
        assertTrue(f.node("n1").writes().isEmpty());
        assertFalse(svc.fail2banConfig("n2").exists());
    }

    @Test
    void chronyNotSynchronisedFails() {
        RecordingExecutor n1 = f.node("n1");
        n1.when(c -> c.equals(NodeSecurity.CHRONY), () -> ok("00000000,,0,0.0,0.000001,0,0,0,0,0,0,0,0,Not synchronised\n"));
        healthyDebian(n1);
        NodeSecurity.Check c = checks("n1").get("time-sync");
        assertFalse(c.ok());
        assertTrue(c.detail().contains("nije sinkroniziran"), c.detail());
    }
}
