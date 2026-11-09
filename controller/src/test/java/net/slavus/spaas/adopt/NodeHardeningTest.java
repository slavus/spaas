package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Postupno ojačavanje preuzetog servera (spec 13, Task 7): svaki korak traži potvrdu, prije promjene sprema datoteke
 * u {@code /etc/spaas/adopt-backup/<ts>/} i ima povratak; vatrozid najprije ide u reviziju, a deny tek nakon
 * potvrde popisa portova (Review Focus 3).
 */
class NodeHardeningTest {

    static final String KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBW5I581370J6j72P9Xbkt4E/wyCszJjPehbJYEye2hT spaas-control";
    /** Ispravan ed25519 ključ (ClusterKeys preskače ključ koji nije ispravan). */
    static final String ADMIN_KEY = net.slavus.spaas.testsupport.TestKeys.PUBLIC + " admin@laptop";
    static final String FOREIGN_1 = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQDstari1 hrvoje@stari";
    static final String FOREIGN_2 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGRlcGxveS1rZXktZm9yLWNpLXN5c3RlbQ deploy@ci";
    static final String UBUNTU = "PRETTY_NAME=\"Ubuntu 24.04 LTS\"\nID=ubuntu\nVERSION_ID=\"24.04\"\n";
    static final String AK = "/root/.ssh/authorized_keys";
    static final String BACKUP_ROOT = "/etc/spaas/adopt-backup/";
    static final String SCRIPT = "bash /etc/spaas/bootstrap.sh";
    static final String STEP_SCRIPT = "bash /etc/spaas/adopt-step.sh";
    static final String HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
            + "kbdinteractiveauthentication no\nmaxauthtries 3\n";

    /** Postojeći servisi: Caddy na 80/443, sshd, web kontejner na 8080, baza samo na loopbacku, resolver. */
    static final String LISTENERS = """
            tcp   LISTEN 0 4096       0.0.0.0:443     0.0.0.0:*    users:(("caddy",pid=812,fd=7))
            tcp   LISTEN 0 4096       0.0.0.0:80      0.0.0.0:*    users:(("caddy",pid=812,fd=6))
            tcp   LISTEN 0 128        0.0.0.0:22      0.0.0.0:*    users:(("sshd",pid=600,fd=3))
            tcp   LISTEN 0 128           [::]:22         [::]:*    users:(("sshd",pid=600,fd=4))
            tcp   LISTEN 0 4096   127.0.0.1:5432      0.0.0.0:*    users:(("docker-proxy",pid=901,fd=4))
            tcp   LISTEN 0 4096 127.0.0.53%lo:53      0.0.0.0:*    users:(("systemd-resolve",pid=500,fd=14))
            udp   UNCONN 0 0    127.0.0.53%lo:53      0.0.0.0:*    users:(("systemd-resolve",pid=500,fd=13))
            udp   UNCONN 0 0          0.0.0.0:1194    0.0.0.0:*    users:(("openvpn",pid=700,fd=6))
            """;
    /** {@code docker inspect} svih kontejnera: ime, radi li, NetworkSettings.Ports, HostConfig.PortBindings. */
    static final String INSPECT = String.join("\n",
            "/web\ttrue\t{\"80/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"8080\"}]}\t{}",
            "/db\ttrue\t{\"5432/tcp\":[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"5432\"}]}\t{}",
            "/worker\ttrue\t{\"9000/tcp\":null}\t{}",
            "/stari\tfalse\t{}\t{\"3000/tcp\":[{\"HostIp\":\"\",\"HostPort\":\"3000\"}]}",
            "");

    /** Stanje lažnog noda koje testovi mijenjaju. */
    static final class Fake {
        final RecordingExecutor ex = new RecordingExecutor();
        volatile String osRelease = UBUNTU;
        volatile String listeners = LISTENERS;
        volatile String inspect = INSPECT;
        volatile boolean fail2banInstalled;
        volatile String containersAll = "abc123\n";
        volatile String containersRunning = "abc123\n";
        volatile boolean firewalldActive;
        volatile boolean dockerActive = true;
        volatile String liveRestore = "false";
        volatile String runtimeDump = "zone public\n  target: default\n  services: ssh\n";
        volatile String permanentDump = "zone public\n  target: default\n  services: ssh\n";
        volatile String getenforce;
        volatile boolean newSessionWorks = true;
    }

    @TempDir Path tmp;
    JGitStore store;
    DataSource ds;
    JobService jobs;
    NodeOps ops;
    HardeningStore hstore;
    NodeHardening hardening;
    Fake old;
    Fake rh;
    RecordingExecutor ex;
    final List<String> stateDuringScript = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        write(dir, "cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                """);
        write(dir, "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n");
        write(dir, "nodes/old.yml", """
                name: old
                address: 203.0.113.9
                hostKey: SHA256:old
                basePath: /apps
                """);
        write(dir, "nodes/rh.yml", """
                name: rh
                address: 203.0.113.11
                hostKey: SHA256:rh
                basePath: /apps
                os: {id: rocky, version: "9.4", family: rhel}
                """);
        write(dir, "nodes/fresh.yml", "name: fresh\naddress: 203.0.113.10\nhostKey: SHA256:f\norigin: spaas\n"
                + "os: {id: ubuntu, version: \"24.04\", family: debian}\n");
        write(dir, "cluster/ssh-keys/admin.pub", ADMIN_KEY + "\n");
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
        ds = TestDb.create(tmp.resolve("state.db"));
        var audit = TestAudit.of(ds);
        jobs = new JobService(audit);
        ops = new NodeOps();
        hstore = new HardeningStore(ds);
        old = fake();
        rh = fake();
        rh.osRelease = "NAME=\"Rocky Linux\"\nID=\"rocky\"\nVERSION_ID=\"9.4\"\n";
        ex = old.ex;
        hardening = service(node -> node.equals("rh") ? rh.ex : old.ex);
    }

    NodeHardening service(NodeExecutors executors) {
        return new NodeHardening(store, executors, jobs, TestAudit.of(ds), hstore, ops, () -> KEY);
    }

    Fake fake() {
        Fake f = new Fake();
        RecordingExecutor r = f.ex;
        r.when(c -> c.equals("cat /etc/os-release"), () -> ok(f.osRelease));
        r.when(c -> c.equals("ss -H -lntup"), () -> ok(f.listeners));
        r.when(c -> c.contains("docker inspect"), () -> ok(f.inspect));
        r.when(c -> c.contains("docker ps -aq"), () -> ok(f.containersAll));
        r.when(c -> c.contains("docker ps -q"), () -> ok(f.containersRunning));
        r.when(c -> c.contains("LiveRestoreEnabled"), () -> ok(f.liveRestore + "\n"));
        r.when(c -> c.contains("ssh_listen_ports"), () -> ok("22\n"));
        r.when(c -> c.equals("sshd -T"), () -> ok(HARDENED));
        r.when(c -> c.startsWith("stat -c %a"), () -> ok("644\n"));
        r.when(c -> c.equals("systemctl is-active firewalld"), () -> f.firewalldActive ? ok("active\n")
                : new ExecResult(3, "inactive\n", ""));
        r.when(c -> c.equals("systemctl is-enabled firewalld"), () -> new ExecResult(1, "disabled\n", ""));
        r.when(c -> c.equals("systemctl is-active docker"), () -> f.dockerActive ? ok("active\n")
                : new ExecResult(3, "inactive\n", ""));
        r.when(c -> c.equals("systemctl is-active fail2ban"), () -> new ExecResult(3, "inactive\n", ""));
        r.when(c -> c.equals("systemctl is-enabled fail2ban"), () -> new ExecResult(1, "disabled\n", ""));
        r.when(c -> c.equals("systemctl is-enabled spaas-firewall.service"), () -> new ExecResult(1, "", ""));
        r.when(c -> c.equals("command -v fail2ban-client"), () -> f.fail2banInstalled
                ? ok("/usr/bin/fail2ban-client\n") : new ExecResult(1, "", ""));
        r.when(c -> c.contains("apt-get") && c.contains("fail2ban"), () -> {
            f.fail2banInstalled = true;
            return ok("");
        });
        r.when(c -> c.startsWith("nft list table inet spaas"), () -> new ExecResult(1, "", "No such table"));
        r.when(c -> c.startsWith("if [ -d '/etc/fail2ban/jail.d' ]"), () -> ok("defaults-debian.conf\n"));
        r.when(c -> c.startsWith("P='--permanent'"), () -> ok(f.permanentDump));
        r.when(c -> c.startsWith("P=''"), () -> ok(f.runtimeDump));
        r.when(c -> c.equals("firewall-cmd --get-log-denied"), () -> ok("off\n"));
        r.when(c -> c.equals("firewall-cmd --get-default-zone"), () -> ok("public\n"));
        r.when(c -> c.equals("firewall-cmd --runtime-to-permanent"), () -> {
            f.permanentDump = f.runtimeDump;
            return ok("");
        });
        r.when(c -> c.equals("getenforce"), () -> f.getenforce == null ? new ExecResult(127, "", "not found")
                : ok(f.getenforce + "\n"));
        r.when(c -> c.equals("true"), () -> f.newSessionWorks ? ok("") : new ExecResult(255, "", "denied"));
        r.when(c -> c.startsWith(SCRIPT), () -> {
            hstore.all("old").forEach((k, v) -> stateDuringScript.add(k + "=" + v.state() + ":" + v.backup()));
            return ok("");
        });
        r.seed("/etc/fail2ban/jail.d/defaults-debian.conf", bytes("[sshd]\nenabled = true\n"));
        r.seed(AK, bytes(FOREIGN_1 + "\n"));
        return f;
    }

    // ---- testovi iz plana ----

    @Test
    void firewallAuditListsPortsInUseBeforeDeny() {
        // deny bez revizije se odbija i ne dira node
        var e = assertThrows(IllegalArgumentException.class,
                () -> hardening.start("old", "firewall-deny", confirmPorts("443/tcp"), "admin"));
        assertTrue(e.getMessage().contains("firewall-audit"), e.getMessage());
        assertTrue(ex.commands().isEmpty(), "node se ne dira prije revizije: " + ex.commands());

        Job job = await(hardening.start("old", "firewall-audit", confirm(), "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());

        NodeHardening.StepView audit = step("old", "firewall-audit");
        assertEquals("done", audit.state());
        Map<String, FirewallAudit.Port> ports = audit.audit().stream()
                .collect(Collectors.toMap(FirewallAudit.Port::key, p -> p));
        assertEquals(List.of("22/tcp", "80/tcp", "443/tcp", "1194/udp", "3000/tcp", "8080/tcp"),
                audit.audit().stream().map(FirewallAudit.Port::key).toList());
        assertTrue(ports.get("443/tcp").sources().toString().contains("caddy"), ports.toString());
        assertTrue(ports.get("8080/tcp").sources().toString().contains("web"), ports.toString());
        assertTrue(ports.get("1194/udp").sources().toString().contains("openvpn"), ports.toString());
        assertTrue(ports.get("3000/tcp").stopped(), "zaustavljeni kontejner je u reviziji i označen");
        assertTrue(ports.get("22/tcp").ssh());
        assertFalse(ports.containsKey("5432/tcp"));
        assertFalse(ports.containsKey("53/tcp"));
        assertFalse(ports.containsKey("9000/tcp"));

        // samo bilježenje: nftables tablica bez drop-a, vatrozid profila se ne primjenjuje
        String nft = new String(lastWrite("/etc/spaas/adopt-audit.nft"), StandardCharsets.UTF_8);
        assertTrue(nft.contains("policy accept"), nft);
        assertTrue(nft.contains("log prefix"), nft);
        assertFalse(nft.contains("drop"), nft);
        assertTrue(ex.commands().contains("nft -f /etc/spaas/adopt-audit.nft"), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("bootstrap.sh")), ex.commands().toString());
        assertNull(nodeYml("old").firewallAllow(), "firewallAllow tek nakon potvrde");
        assertTrue(store.read("bootstrap/old.sh").isEmpty(), "skripta profila tek nakon revizije i potvrde");
    }

    @Test
    void denyKeepsConfirmedPortsOpen() {
        assertEquals(Job.OK, await(hardening.start("old", "firewall-audit", confirm(), "admin")).status());
        assertThrows(IllegalArgumentException.class, () -> hardening.start("old", "firewall-deny",
                new NodeHardening.StepRequest(null, List.of("443/tcp"), null, null, null), "admin"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> hardening.start("old", "firewall-deny", confirmPorts("443/tcp", "3306/tcp"), "admin"));
        assertTrue(e.getMessage().contains("3306/tcp"), e.getMessage());

        // korisnik je odznačio 80/tcp, 1194/udp i 3000/tcp, a port SSH-a (22) ostaje uvijek
        Job job = await(hardening.start("old", "firewall-deny", confirmPorts("443/tcp", "8080/tcp"), "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());

        NodeConfig n = nodeYml("old");
        assertEquals(List.of("22/tcp", "443/tcp", "8080/tcp"), n.firewallAllow());
        assertEquals("deny", n.firewallPolicy());
        assertEquals("debian", n.os().family(), "distribucija pročitana s noda ide u repo");
        String script = repoScript("old");
        assertTrue(script.contains("FW_TCP=('22' '443' '8080')"), script.lines().filter(l -> l.startsWith("FW_"))
                .toList().toString());
        assertTrue(script.contains("FIREWALL_POLICY='deny'"));
        assertTrue(steps(script).contains("firewall"), "korak vatrozida je u skripti");
        assertArrayEquals(script.getBytes(StandardCharsets.UTF_8), lastWrite("/etc/spaas/bootstrap.sh"),
                "na node ide skripta koja je poslije commitana");
        assertTrue(ex.commands().contains(SCRIPT + " --step firewall"), ex.commands().toString());
        assertEquals("done", step("old", "firewall-deny").state());
        // tijekom promjene: redak u stanju running s kopijom (povratak je moguć i nakon pada kontrolera)
        assertTrue(stateDuringScript.stream().anyMatch(s -> s.startsWith("firewall-deny=running:" + BACKUP_ROOT)),
                stateDuringScript.toString());
    }

    @Test
    void eachStepBacksUpChangedFiles() {
        ex.seed("/etc/ssh/sshd_config.d/00-spaas.conf", bytes("# stari\n"));
        ex.seed("/etc/docker/daemon.json", bytes("{\"log-driver\": \"json-file\"}\n"));

        run("keys", confirm());
        assertBackedUpBefore("keys", AK, e -> e.isWrite() && e.path().equals(AK));
        assertArrayEquals(bytes(FOREIGN_1 + "\n"), backupCopy("keys", AK), "kopija je izvorni sadržaj");

        run("fail2ban", confirm());
        assertBackedUpBefore("fail2ban", "/etc/fail2ban/jail.d/defaults-debian.conf",
                e -> !e.isWrite() && e.command().contains("apt-get"));
        assertTrue(manifest("fail2ban").contains("absent /etc/fail2ban/jail.d/spaas.local"), manifest("fail2ban"));
        assertTrue(indexOf(e -> !e.isWrite() && e.command().equals(STEP_SCRIPT + " --step fail2ban")) > 0);

        run("firewall-audit", confirm());
        assertBackedUpBefore("firewall-audit", "/etc/spaas/adopt-audit.nft",
                e -> e.isWrite() && e.path().equals("/etc/spaas/adopt-audit.nft"));

        run("firewall-deny", confirmPorts("443/tcp"));
        assertBackedUpBefore("firewall-deny", "/etc/nftables.d/spaas.nft",
                e -> !e.isWrite() && e.command().equals(SCRIPT + " --step firewall"));

        run("password-off", confirm());
        assertBackedUpBefore("password-off", "/etc/ssh/sshd_config.d/00-spaas.conf",
                e -> !e.isWrite() && e.command().equals(STEP_SCRIPT + " --step sshd"));
        assertArrayEquals(bytes("# stari\n"), backupCopy("password-off", "/etc/ssh/sshd_config.d/00-spaas.conf"));

        run("profile", confirm());
        assertBackedUpBefore("profile", "/etc/docker/daemon.json",
                e -> !e.isWrite() && e.command().startsWith(SCRIPT + " --skip-upgrade"));
    }

    @Test
    void revertRestoresFiles() {
        // fail2ban: spaas.local nije postojao, fail2ban prije nije radio
        run("fail2ban", confirm());
        ex.write("/etc/fail2ban/jail.d/spaas.local", bytes("# spaas\n"), "644"); // što je skripta napisala
        assertThrows(IllegalArgumentException.class, () -> hardening.revert("old", "fail2ban",
                new NodeHardening.StepRequest(false, null, null, null, null), "admin"));
        assertEquals(Job.OK, await(hardening.revert("old", "fail2ban", confirm(), "admin")).status());
        assertTrue(ex.commands().contains("rm -f -- '/etc/fail2ban/jail.d/spaas.local'"), ex.commands().toString());
        assertTrue(ex.commands().contains("systemctl disable --now fail2ban"), ex.commands().toString());
        assertArrayEquals(bytes("[sshd]\nenabled = true\n"),
                ex.read("/etc/fail2ban/jail.d/defaults-debian.conf").orElseThrow());
        assertEquals("todo", step("old", "fail2ban").state());

        // vatrozid: revizija se ne može vratiti dok je deny napravljen; deny se vraća na stanje prije
        run("firewall-audit", confirm());
        run("firewall-deny", confirmPorts("443/tcp"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> hardening.revert("old", "firewall-audit", confirm(), "admin"));
        assertTrue(e.getMessage().contains("firewall-deny"), e.getMessage());
        int before = ex.commands().size();
        assertEquals(Job.OK, await(hardening.revert("old", "firewall-deny", confirm(), "admin")).status());
        List<String> revert = ex.commands().subList(before, ex.commands().size());
        int disable = revert.indexOf("systemctl disable spaas-firewall.service");
        int restore = revert.indexOf("rm -f -- '/etc/systemd/system/spaas-firewall.service'");
        assertTrue(disable >= 0 && restore > disable, "jedinica se isključuje prije vraćanja datoteka: " + revert);
        assertTrue(revert.contains("rm -f -- '/etc/nftables.d/spaas.nft'"), revert.toString());
        assertTrue(revert.stream().anyMatch(c -> c.contains("nft delete table inet spaas")), revert.toString());
        assertEquals("todo", step("old", "firewall-deny").state());
        // repo: nema deny skripte ni dopuštenih portova, politika je odgođena
        NodeConfig n = nodeYml("old");
        assertNull(n.firewallAllow());
        assertEquals("deferred", n.firewallPolicy());
        assertFalse(steps(repoScript("old")).contains("firewall"), "skripta u gitu nema korak vatrozida");

        // revizija: privremena tablica se briše
        before = ex.commands().size();
        assertEquals(Job.OK, await(hardening.revert("old", "firewall-audit", confirm(), "admin")).status());
        revert = ex.commands().subList(before, ex.commands().size());
        assertTrue(revert.stream().anyMatch(c -> c.contains("nft delete table inet spaas_audit")), revert.toString());
        assertTrue(revert.contains("rm -f -- '/etc/spaas/adopt-audit.nft'"), revert.toString());
    }

    @Test
    void keysAddedNeverRemoved() {
        String original = FOREIGN_1 + "\n# >>> spaas\n# stari blok\n" + FOREIGN_2 + "\n# <<< spaas\nno-pty "
                + FOREIGN_1 + " drugi\n";
        ex.seed(AK, bytes(original));
        Job job = await(hardening.start("old", "keys", confirm(), "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        String now = new String(ex.read(AK).orElseThrow(), StandardCharsets.UTF_8);
        List<String> lines = now.lines().toList();
        assertTrue(lines.contains(FOREIGN_1), now);
        assertTrue(lines.contains("no-pty " + FOREIGN_1 + " drugi"), now);
        assertTrue(lines.contains(FOREIGN_2), "ključ iz starog bloka ostaje (izvan bloka): " + now);
        int begin = lines.indexOf("# >>> spaas");
        int end = lines.indexOf("# <<< spaas");
        assertTrue(begin >= 0 && end > begin, now);
        assertEquals(List.of(KEY, ADMIN_KEY), lines.subList(begin + 1, end).stream()
                .filter(l -> !l.startsWith("#")).toList());
        assertTrue(lines.indexOf(FOREIGN_2) < begin, now);
        assertEquals("600", ex.writes().get(ex.writes().size() - 1).mode());

        // povratak vraća samo blok: izvorni blok s premještenim ključem; redak dodan poslije ostaje
        String later = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEtasnije later@x";
        ex.write(AK, bytes(now + later + "\n"), "600");
        int cmds = ex.commands().size();
        assertEquals(Job.OK, await(hardening.revert("old", "keys", confirm(), "admin")).status());
        assertEquals(original + later + "\n", new String(ex.read(AK).orElseThrow(), StandardCharsets.UTF_8));
        assertTrue(ex.commands().subList(cmds, ex.commands().size()).contains("true"), "nova sesija nakon povratka");

        // neispravan (nezatvoren) blok: ništa se ne mijenja
        ex.seed(AK, bytes(FOREIGN_1 + "\n# >>> spaas\n" + KEY + "\n"));
        int writes = ex.writes().size();
        Job bad = await(hardening.start("old", "keys", confirm(), "admin"));
        assertEquals(Job.FAILED, bad.status());
        assertTrue(bad.snapshot().log().contains("neispravan spaas blok"), bad.snapshot().log());
        assertTrue(ex.writes().subList(writes, ex.writes().size()).stream().noneMatch(w -> w.path().equals(AK)));
    }

    @Test
    void profileStepSkipsUpgrade() {
        var e = assertThrows(IllegalArgumentException.class, () -> hardening.start("old", "profile", confirm(),
                "admin"));
        assertTrue(e.getMessage().contains("keys"), e.getMessage());

        run("keys", confirm());
        run("fail2ban", confirm());
        run("firewall-audit", confirm());
        run("firewall-deny", confirmPorts("443/tcp", "80/tcp"));
        run("password-off", confirm());
        int before = ex.commands().size();
        Job job = run("profile", confirm());
        List<String> cmds = ex.commands().subList(before, ex.commands().size());
        List<String> script = cmds.stream().filter(c -> c.contains("bootstrap.sh")).toList();
        assertEquals(List.of(SCRIPT + " --skip-upgrade"), script, "cijela skripta jednom, bez ažuriranja OS-a");
        assertTrue(cmds.stream().noneMatch(c -> c.contains("full-upgrade") || c.contains("dnf -y upgrade")), cmds
                .toString());
        String log = job.snapshot().log();
        assertTrue(log.contains("log-driver"), "revizija daemon.json prije primjene: " + log);
        assertTrue(log.contains("userland-proxy"), "upozorenje za userland-proxy: " + log);
        assertEquals("done", step("old", "profile").state());
        assertTrue(steps(repoScript("old")).contains("firewall"), "deny je napravljen: skripta ima vatrozid");
    }

    // ---- dodatno ----

    @Test
    void profileWithSkippedStepsRunsOnlyTheRest() {
        run("keys", confirm());
        hardening.skip("old", "fail2ban", confirm(), "admin");
        hardening.skip("old", "firewall-deny", confirm(), "admin");
        assertEquals("deferred", nodeYml("old").firewallPolicy(), "preskočen deny: politika odgođena");
        run("password-off", confirm());
        int before = ex.commands().size();
        run("profile", confirm());
        List<String> script = ex.commands().subList(before, ex.commands().size()).stream()
                .filter(c -> c.contains("bootstrap.sh")).toList();
        assertFalse(script.isEmpty());
        assertTrue(script.stream().allMatch(c -> c.startsWith(SCRIPT + " --skip-upgrade --step ")), script.toString());
        assertTrue(script.stream().noneMatch(c -> c.endsWith(" fail2ban") || c.endsWith(" firewall")),
                "preskočeni koraci se ne izvode: " + script);
        assertTrue(script.contains(SCRIPT + " --skip-upgrade --step docker"), script.toString());
        assertFalse(steps(repoScript("old")).contains("firewall"), "skripta u gitu nema deny");
    }

    @Test
    void profileRefusesDangerousDockerChangeWithContainers() throws Exception {
        commitRepo("profiles/bigdisk.yml", "dockerDaemon:\n  data-root: /data/docker\n");
        commitRepo("nodes/old.yml", new String(store.read("nodes/old.yml").orElseThrow(), StandardCharsets.UTF_8)
                + "profiles: [bigdisk]\n");
        skipAllBeforeProfile("old");
        int before = ex.commands().size();
        Job job = await(hardening.start("old", "profile", confirm(), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("data-root"), job.snapshot().log());
        assertTrue(ex.commands().subList(before, ex.commands().size()).stream()
                .noneMatch(c -> c.contains("bootstrap.sh")), "ništa se ne pokreće");
        assertEquals("todo", step("old", "profile").state());
    }

    @Test
    void stepsViewListsRisksAndRefusesSpaasNode() {
        NodeHardening.HardeningView v = hardening.steps("old");
        assertEquals(List.of("keys", "fail2ban", "firewall-audit", "firewall-deny", "password-off", "profile"),
                v.steps().stream().map(NodeHardening.StepView::id).toList());
        for (NodeHardening.StepView s : v.steps()) {
            assertEquals("todo", s.state());
            assertFalse(s.risks().isEmpty(), s.id());
            assertNotNull(s.title());
        }
        assertTrue(String.join(" ", v.steps().get(5).risks()).contains("hook"), "rizik: hookovi bez kopije");
        assertThrows(IllegalArgumentException.class, () -> hardening.start("old", "keys", null, "admin"));
        assertThrows(IllegalArgumentException.class, () -> hardening.start("fresh", "keys", confirm(), "admin"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> hardening.steps("nema"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> hardening.start("old", "nepoznat", confirm(),
                "admin"));
        assertThrows(IllegalArgumentException.class, () -> hardening.skip("old", "firewall-audit", confirm(),
                "admin"));
        // zajednička brava noda (priprema, ojačavanje, ažuriranja)
        ops.claim("old", "priprema noda");
        var busy = assertThrows(IllegalArgumentException.class, () -> hardening.start("old", "keys", confirm(),
                "admin"));
        assertTrue(busy.getMessage().contains("priprema noda"), busy.getMessage());
        ops.release("old");
        assertEquals(Job.OK, await(hardening.start("old", "keys", confirm(), "admin")).status());
        assertTrue(ops.busy("old").isEmpty(), "posao otpušta bravu");
    }

    @Test
    void denyRevertsWhenNewSessionFails() {
        run("firewall-audit", confirm());
        NodeExecutor[] calls = new NodeExecutor[1];
        // nakon koraka vatrozida nova sesija ne uspije
        hardening = service(node -> {
            boolean applied = ex.commands().contains(SCRIPT + " --step firewall");
            if (applied && calls[0] != null) throw new IllegalStateException("Connection timed out");
            calls[0] = ex;
            return ex;
        });
        Job job = await(hardening.start("old", "firewall-deny", confirmPorts("443/tcp"), "admin"));
        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("nft delete table inet spaas")), ex.commands()
                .toString());
        assertEquals("todo", step("old", "firewall-deny").state());
        // repo se mijenja tek nakon uspjele promjene na nodeu
        assertNull(nodeYml("old").firewallAllow());
        assertTrue(store.read("bootstrap/old.sh").isEmpty(), "deny skripta nije u gitu");
    }

    @Test
    void denyAbortsWhenPortsChangedSinceAudit() {
        run("firewall-audit", confirm());
        old.listeners = LISTENERS + "tcp LISTEN 0 4096 0.0.0.0:9443 0.0.0.0:* users:((\"novi\",pid=999,fd=3))\n";
        int writes = ex.writes().size();
        Job job = await(hardening.start("old", "firewall-deny", confirmPorts("443/tcp", "8080/tcp"), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("ponovi reviziju"), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("9443/tcp"), job.snapshot().log());
        assertTrue(ex.writes().subList(writes, ex.writes().size()).isEmpty(), "ništa nije promijenjeno");
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("--step firewall")));
    }

    @Test
    void firewalldAuditRefusesReloadWhenRuntimeDiffersFromPermanent() {
        rh.firewalldActive = true;
        rh.runtimeDump = rh.permanentDump + "  rich rules: rule family=\"ipv4\" source address=\"10.1.1.1\" accept\n";
        Job job = await(hardening.start("rh", "firewall-audit", confirm(), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("runtime"), job.snapshot().log());
        assertTrue(job.snapshot().log().contains("10.1.1.1"), "razlika se pokazuje: " + job.snapshot().log());
        assertTrue(rh.ex.commands().stream().noneMatch(c -> c.startsWith("firewall-cmd --set-log-denied")),
                "nema reloada koji bi obrisao runtime pravila");

        // zasebno potvrđeno: runtime u permanent, pa tek onda bilježenje
        Job ok = await(hardening.start("rh", "firewall-audit",
                new NodeHardening.StepRequest(true, null, null, null, true), "admin"));
        assertEquals(Job.OK, ok.status(), ok.snapshot().log());
        List<String> c = rh.ex.commands();
        int r2p = c.indexOf("firewall-cmd --runtime-to-permanent");
        int log = c.indexOf("firewall-cmd --set-log-denied=all");
        assertTrue(r2p >= 0 && log > r2p, c.toString());

        // povratak (opet reload) se odbija ako se runtime u međuvremenu promijenio
        rh.runtimeDump = rh.permanentDump + "  ports: 7000/tcp\n";
        Job back = await(hardening.revert("rh", "firewall-audit", confirm(), "admin"));
        assertEquals(Job.FAILED, back.status());
        assertTrue(rh.ex.commands().stream().noneMatch(x -> x.equals("firewall-cmd --set-log-denied=off")));
        rh.runtimeDump = rh.permanentDump;
        assertEquals(Job.OK, await(hardening.revert("rh", "firewall-audit", confirm(), "admin")).status());
        assertTrue(rh.ex.commands().contains("firewall-cmd --set-log-denied=off"));
    }

    @Test
    void rhelDenyRefusesFirewalldStartWithoutLiveRestore() {
        run("rh", "firewall-audit", confirm());
        rh.liveRestore = "false";
        Job job = await(hardening.start("rh", "firewall-deny", confirmPorts("443/tcp"), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("live-restore"), job.snapshot().log());
        assertTrue(rh.ex.commands().stream().noneMatch(c -> c.contains("--step firewall")));
    }

    @Test
    void rhelDenyNeedsConfirmDockerRestart() {
        run("rh", "firewall-audit", confirm());
        rh.liveRestore = "true";
        Job job = await(hardening.start("rh", "firewall-deny", confirmPorts("443/tcp"), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("confirmDockerRestart"), job.snapshot().log());
        assertTrue(rh.ex.commands().stream().noneMatch(c -> c.contains("--step firewall")));

        Job ok = await(hardening.start("rh", "firewall-deny",
                new NodeHardening.StepRequest(true, List.of("443/tcp"), null, true, null), "admin"));
        assertEquals(Job.OK, ok.status(), ok.snapshot().log());
        assertTrue(rh.ex.commands().contains(SCRIPT + " --step firewall"));
        String manifest = new String(rh.ex.read(backupDir(rh.ex, "firewall-deny") + "/manifest").orElseThrow(),
                StandardCharsets.UTF_8);
        assertTrue(manifest.contains("/etc/firewalld/zones/spaas.xml"), manifest);
    }

    @Test
    void rhelProfileNeedsSelinuxConfirmWhenGetenforceFails() {
        skipAllBeforeProfile("rh");
        Job job = await(hardening.start("rh", "profile", confirm(), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("confirmSelinux"), job.snapshot().log());
        Job ok = await(hardening.start("rh", "profile", new NodeHardening.StepRequest(true, null, true, null, null),
                "admin"));
        assertEquals(Job.OK, ok.status(), ok.snapshot().log());
    }

    // ---- pomoćno ----

    void skipAllBeforeProfile(String node) {
        for (String s : List.of("keys", "fail2ban", "firewall-deny", "password-off")) {
            hardening.skip(node, s, confirm(), "admin");
        }
    }

    static NodeHardening.StepRequest confirm() {
        return new NodeHardening.StepRequest(true, null, null, null, null);
    }

    static NodeHardening.StepRequest confirmPorts(String... ports) {
        return new NodeHardening.StepRequest(true, List.of(ports), null, null, null);
    }

    Job run(String step, NodeHardening.StepRequest req) {
        return run("old", step, req);
    }

    Job run(String node, String step, NodeHardening.StepRequest req) {
        Job job = await(hardening.start(node, step, req, "admin"));
        assertEquals(Job.OK, job.status(), step + ": " + job.snapshot().log());
        return job;
    }

    Job await(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job;
    }

    NodeHardening.StepView step(String node, String id) {
        return hardening.steps(node).steps().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    NodeConfig nodeYml(String name) {
        return RepoYaml.read(store.read("nodes/" + name + ".yml").orElseThrow(), NodeConfig.class);
    }

    String repoScript(String name) {
        return store.read("bootstrap/" + name + ".sh").map(b -> new String(b, StandardCharsets.UTF_8)).orElseThrow();
    }

    /** Koraci skripte iz retka {@code STEPS=(...)}. */
    static List<String> steps(String script) {
        String line = script.lines().filter(l -> l.startsWith("STEPS=(")).findFirst().orElseThrow();
        return List.of(line.substring(7, line.length() - 1).split(" "));
    }

    byte[] lastWrite(String path) {
        var w = ex.writes().stream().filter(e -> e.path().equals(path)).toList();
        assertFalse(w.isEmpty(), "nema zapisa " + path);
        return w.get(w.size() - 1).content();
    }

    String backupDir(String step) {
        return backupDir(ex, step);
    }

    /** Direktorij kopije zadnjeg koraka {@code step} ({@code /etc/spaas/adopt-backup/<ts>-<step>}). */
    static String backupDir(RecordingExecutor ex, String step) {
        var dirs = ex.writes().stream().map(RecordingExecutor.Event::path)
                .filter(p -> p.startsWith(BACKUP_ROOT) && p.endsWith("-" + step + "/manifest")).toList();
        assertFalse(dirs.isEmpty(), "nema kopije za korak " + step);
        String m = dirs.get(dirs.size() - 1);
        return m.substring(0, m.length() - "/manifest".length());
    }

    String manifest(String step) {
        return new String(ex.read(backupDir(step) + "/manifest").orElseThrow(), StandardCharsets.UTF_8);
    }

    byte[] backupCopy(String step, String path) {
        for (String line : manifest(step).lines().toList()) {
            String[] t = line.split(" ", 4);
            if (t[0].equals("file") && t[3].equals(path)) {
                return ex.read(backupDir(step) + "/" + t[1]).orElseThrow();
            }
        }
        throw new AssertionError("nema kopije " + path + " u " + manifest(step));
    }

    int indexOf(java.util.function.Predicate<RecordingExecutor.Event> p) {
        var ev = ex.events();
        for (int i = 0; i < ev.size(); i++) {
            if (p.test(ev.get(i))) return i;
        }
        return -1;
    }

    int lastIndexOf(java.util.function.Predicate<RecordingExecutor.Event> p) {
        var ev = new ArrayList<>(ex.events());
        for (int i = ev.size() - 1; i >= 0; i--) {
            if (p.test(ev.get(i))) return i;
        }
        return -1;
    }

    void assertBackedUpBefore(String step, String path, java.util.function.Predicate<RecordingExecutor.Event> change) {
        String dir = backupDir(step);
        assertTrue(manifest(step).lines().anyMatch(l -> l.endsWith(" " + path)), manifest(step));
        int backup = lastIndexOf(e -> e.isWrite() && e.path().equals(dir + "/manifest"));
        int changed = lastIndexOf(change);
        assertTrue(changed > 0, "promjena koraka " + step + " nije izvedena");
        assertTrue(backup < changed, "kopija (" + backup + ") prije promjene (" + changed + ") za " + step);
    }

    void commitRepo(String path, String content) throws Exception {
        store.commit(Map.of(path, bytes(content)), java.util.Set.of(), "test", "test");
        store.push();
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static ExecResult ok(String out) {
        return new ExecResult(0, out, "");
    }

    private static void write(Path dir, String file, String content) throws Exception {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }
}
