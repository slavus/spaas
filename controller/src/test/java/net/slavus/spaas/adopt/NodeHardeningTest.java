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
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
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
    static final String ADMIN_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHk1c2VyLWtleS1mb3ItdGVzdGluZy1vbmx5LWFhYWFhYWE admin@laptop";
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
    static final String CONTAINERS = "web\t0.0.0.0:8080->80/tcp, :::8080->80/tcp\n"
            + "db\t127.0.0.1:5432->5432/tcp\nworker\t9000/tcp\n";

    @TempDir Path tmp;
    JGitStore store;
    DataSource ds;
    JobService jobs;
    NodeHardening hardening;
    RecordingExecutor ex;
    volatile boolean fail2banInstalled;
    volatile String containersAll = "abc123\n";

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
                os: {id: ubuntu, version: "24.04", family: debian}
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
        ex = fakeNode();
        NodeExecutors executors = node -> ex;
        hardening = new NodeHardening(store, executors, jobs, audit, new HardeningStore(ds), () -> KEY);
    }

    RecordingExecutor fakeNode() {
        RecordingExecutor r = new RecordingExecutor();
        r.when(c -> c.equals("cat /etc/os-release"), () -> ok(UBUNTU));
        r.when(c -> c.equals("ss -H -lntup"), () -> ok(LISTENERS));
        r.when(c -> c.contains("docker ps --format"), () -> ok(CONTAINERS));
        r.when(c -> c.contains("docker ps -aq"), () -> ok(containersAll));
        r.when(c -> c.startsWith("sshd -T") && c.contains("awk"), () -> ok("22\n"));
        r.when(c -> c.equals("sshd -T"), () -> ok(HARDENED));
        r.when(c -> c.startsWith("stat -c %a"), () -> ok("644\n"));
        r.when(c -> c.equals("systemctl is-active firewalld"), () -> new ExecResult(3, "inactive\n", ""));
        r.when(c -> c.equals("systemctl is-active fail2ban"), () -> new ExecResult(3, "inactive\n", ""));
        r.when(c -> c.equals("systemctl is-enabled fail2ban"), () -> new ExecResult(1, "disabled\n", ""));
        r.when(c -> c.equals("systemctl is-enabled spaas-firewall.service"), () -> new ExecResult(1, "", ""));
        r.when(c -> c.equals("command -v fail2ban-client"), () -> fail2banInstalled ? ok("/usr/bin/fail2ban-client\n")
                : new ExecResult(1, "", ""));
        r.when(c -> c.contains("apt-get") && c.contains("fail2ban"), () -> {
            fail2banInstalled = true;
            return ok("");
        });
        r.when(c -> c.startsWith("nft list table inet spaas"), () -> new ExecResult(1, "", "No such table"));
        r.when(c -> c.startsWith("if [ -d '/etc/fail2ban/jail.d' ]"), () -> ok("defaults-debian.conf\n"));
        r.when(c -> c.equals("getenforce"), () -> new ExecResult(127, "", "not found"));
        r.seed("/etc/fail2ban/jail.d/defaults-debian.conf", bytes("[sshd]\nenabled = true\n"));
        r.seed(AK, bytes(FOREIGN_1 + "\n"));
        return r;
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
        assertEquals(List.of("22/tcp", "80/tcp", "443/tcp", "1194/udp", "8080/tcp"),
                audit.audit().stream().map(FirewallAudit.Port::key).toList());
        assertTrue(ports.get("443/tcp").sources().toString().contains("caddy"), ports.toString());
        assertTrue(ports.get("8080/tcp").sources().toString().contains("web"), ports.toString());
        assertTrue(ports.get("1194/udp").sources().toString().contains("openvpn"), ports.toString());
        assertTrue(ports.get("22/tcp").ssh());
        // loopback (baza, resolver) i neobjavljen port kontejnera nisu u popisu
        assertFalse(ports.containsKey("5432/tcp"));
        assertFalse(ports.containsKey("53/tcp"));
        assertFalse(ports.containsKey("9000/tcp"));

        // samo bilježenje: nftables tablica bez drop-a, vatrozid profila se ne primjenjuje
        String nft = new String(lastWrite("/etc/spaas/adopt-audit.nft"), StandardCharsets.UTF_8);
        assertTrue(nft.contains("policy accept"), nft);
        assertTrue(nft.contains("log prefix"), nft);
        assertFalse(nft.contains("drop"), nft);
        assertTrue(ex.commands().contains("nft -f /etc/spaas/adopt-audit.nft"), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("--step firewall")), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("bootstrap.sh")), ex.commands().toString());
        assertNull(nodeYml("old").firewallAllow(), "firewallAllow tek nakon potvrde");
        assertTrue(store.read("bootstrap/old.sh").isEmpty(), "skripta profila tek nakon revizije i potvrde");
    }

    @Test
    void denyKeepsConfirmedPortsOpen() {
        assertEquals(Job.OK, await(hardening.start("old", "firewall-audit", confirm(), "admin")).status());
        // bez potvrde, i s portom koji nije u reviziji: odbija se
        assertThrows(IllegalArgumentException.class, () -> hardening.start("old", "firewall-deny",
                new NodeHardening.StepRequest(null, List.of("443/tcp"), null), "admin"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> hardening.start("old", "firewall-deny", confirmPorts("443/tcp", "3306/tcp"), "admin"));
        assertTrue(e.getMessage().contains("3306/tcp"), e.getMessage());

        // korisnik je odznačio 80/tcp i 1194/udp, a port SSH-a (22) ostaje uvijek
        Job job = await(hardening.start("old", "firewall-deny", confirmPorts("443/tcp", "8080/tcp"), "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());

        assertEquals(List.of("22/tcp", "443/tcp", "8080/tcp"), nodeYml("old").firewallAllow());
        String script = store.read("bootstrap/old.sh").map(b -> new String(b, StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(script.contains("FW_TCP=('22' '443' '8080')"), script.lines().filter(l -> l.startsWith("FW_"))
                .toList().toString());
        assertTrue(script.contains("FIREWALL_POLICY='deny'"));
        assertArrayEquals(script.getBytes(StandardCharsets.UTF_8), lastWrite("/etc/spaas/bootstrap.sh"),
                "na node ide skripta iz gita");
        assertTrue(ex.commands().contains(SCRIPT + " --step firewall"), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.startsWith(SCRIPT) && !c.contains("--step firewall")),
                "samo korak vatrozida: " + ex.commands());
        assertEquals("done", step("old", "firewall-deny").state());
    }

    @Test
    void eachStepBacksUpChangedFiles() {
        fail2banInstalled = false;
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
        byte[] original = bytes(FOREIGN_1 + "\n");
        run("keys", confirm());
        assertFalse(java.util.Arrays.equals(original, ex.read(AK).orElseThrow()));
        // povratak traži potvrdu
        assertThrows(IllegalArgumentException.class,
                () -> hardening.revert("old", "keys", new NodeHardening.StepRequest(false, null, null), "admin"));
        Job back = await(hardening.revert("old", "keys", confirm(), "admin"));
        assertEquals(Job.OK, back.status(), back.snapshot().log());
        assertArrayEquals(original, ex.read(AK).orElseThrow());
        assertEquals("todo", step("old", "keys").state());

        // fail2ban: spaas.local nije postojao, fail2ban prije nije radio
        run("fail2ban", confirm());
        ex.write("/etc/fail2ban/jail.d/spaas.local", bytes("# spaas\n"), "644"); // što je skripta napisala
        assertEquals(Job.OK, await(hardening.revert("old", "fail2ban", confirm(), "admin")).status());
        assertTrue(ex.commands().contains("rm -f -- '/etc/fail2ban/jail.d/spaas.local'"), ex.commands().toString());
        assertTrue(ex.commands().contains("systemctl disable --now fail2ban"), ex.commands().toString());
        assertArrayEquals(bytes("[sshd]\nenabled = true\n"),
                ex.read("/etc/fail2ban/jail.d/defaults-debian.conf").orElseThrow());

        // vatrozid: revizija se ne može vratiti dok je deny napravljen; deny se vraća na stanje prije
        run("firewall-audit", confirm());
        run("firewall-deny", confirmPorts("443/tcp"));
        var e = assertThrows(IllegalArgumentException.class,
                () -> hardening.revert("old", "firewall-audit", confirm(), "admin"));
        assertTrue(e.getMessage().contains("firewall-deny"), e.getMessage());
        int before = ex.commands().size();
        assertEquals(Job.OK, await(hardening.revert("old", "firewall-deny", confirm(), "admin")).status());
        List<String> revert = ex.commands().subList(before, ex.commands().size());
        assertTrue(revert.contains("rm -f -- '/etc/nftables.d/spaas.nft'"), revert.toString());
        assertTrue(revert.stream().anyMatch(c -> c.contains("nft delete table inet spaas")), revert.toString());
        assertTrue(revert.contains("systemctl disable spaas-firewall.service"), revert.toString());
        assertEquals("todo", step("old", "firewall-deny").state());
        // revizija: privremena tablica se briše
        before = ex.commands().size();
        assertEquals(Job.OK, await(hardening.revert("old", "firewall-audit", confirm(), "admin")).status());
        revert = ex.commands().subList(before, ex.commands().size());
        assertTrue(revert.stream().anyMatch(c -> c.contains("nft delete table inet spaas_audit")), revert.toString());
        assertTrue(revert.contains("rm -f -- '/etc/spaas/adopt-audit.nft'"), revert.toString());
    }

    @Test
    void keysAddedNeverRemoved() {
        String old = FOREIGN_1 + "\n# >>> spaas\n# stari blok\n" + FOREIGN_2 + "\n# <<< spaas\nno-pty " + FOREIGN_1
                + " drugi\n";
        ex.seed(AK, bytes(old));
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
        // povratak vraća izvornu datoteku; neispravan (nezatvoren) blok: ništa se ne mijenja
        assertEquals(Job.OK, await(hardening.revert("old", "keys", confirm(), "admin")).status());
        assertEquals(old, new String(ex.read(AK).orElseThrow(), StandardCharsets.UTF_8));
        ex.seed(AK, bytes(FOREIGN_1 + "\n# >>> spaas\n" + KEY + "\n"));
        int writes = ex.writes().size();
        Job bad = await(hardening.start("old", "keys", confirm(), "admin"));
        assertEquals(Job.FAILED, bad.status());
        assertTrue(bad.snapshot().log().contains("neispravan spaas blok"), bad.snapshot().log());
        assertTrue(ex.writes().subList(writes, ex.writes().size()).stream().noneMatch(w -> w.path().equals(AK)));
    }

    @Test
    void profileStepSkipsUpgrade() {
        // profil traži prethodne korake (gotove ili preskočene)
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
        assertTrue(job.snapshot().log().contains("log-driver"), "revizija daemon.json prije primjene: "
                + job.snapshot().log());
        assertEquals("done", step("old", "profile").state());
        assertTrue(store.read("bootstrap/old.sh").isPresent());
    }

    // ---- dodatno ----

    @Test
    void profileWithSkippedStepsRunsOnlyTheRest() {
        run("keys", confirm());
        hardening.skip("old", "fail2ban", confirm(), "admin");
        hardening.skip("old", "firewall-deny", confirm(), "admin");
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
    }

    @Test
    void profileRefusesDangerousDockerChangeWithContainers() throws Exception {
        commitRepo("profiles/bigdisk.yml", "dockerDaemon:\n  data-root: /data/docker\n");
        commitRepo("nodes/old.yml", new String(store.read("nodes/old.yml").orElseThrow(), StandardCharsets.UTF_8)
                + "profiles: [bigdisk]\n");
        run("keys", confirm());
        hardening.skip("old", "fail2ban", confirm(), "admin");
        hardening.skip("old", "firewall-deny", confirm(), "admin");
        hardening.skip("old", "password-off", confirm(), "admin");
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
        assertThrows(IllegalArgumentException.class, () -> hardening.start("old", "keys", null, "admin"));
        assertThrows(IllegalArgumentException.class, () -> hardening.start("fresh", "keys", confirm(), "admin"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> hardening.steps("nema"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> hardening.start("old", "nepoznat", confirm(),
                "admin"));
        assertThrows(IllegalArgumentException.class, () -> hardening.skip("old", "firewall-audit", confirm(),
                "admin"));
    }

    @Test
    void denyRevertsWhenNewSessionFails() {
        run("firewall-audit", confirm());
        NodeExecutor[] calls = new NodeExecutor[1];
        // nakon koraka vatrozida nova sesija ne uspije
        NodeExecutors executors = node -> {
            boolean applied = ex.commands().contains(SCRIPT + " --step firewall");
            if (applied && calls[0] != null) throw new IllegalStateException("Connection timed out");
            calls[0] = ex;
            return ex;
        };
        hardening = new NodeHardening(store, executors, jobs, TestAudit.of(ds), new HardeningStore(ds), () -> KEY);
        Job job = await(hardening.start("old", "firewall-deny", confirmPorts("443/tcp"), "admin"));
        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("nft delete table inet spaas")), ex.commands()
                .toString());
        assertEquals("todo", step("old", "firewall-deny").state());
    }

    // ---- pomoćno ----

    static NodeHardening.StepRequest confirm() {
        return new NodeHardening.StepRequest(true, null, null);
    }

    static NodeHardening.StepRequest confirmPorts(String... ports) {
        return new NodeHardening.StepRequest(true, List.of(ports), null);
    }

    Job run(String step, NodeHardening.StepRequest req) {
        Job job = await(hardening.start("old", step, req, "admin"));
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

    byte[] lastWrite(String path) {
        var w = ex.writes().stream().filter(e -> e.path().equals(path)).toList();
        assertFalse(w.isEmpty(), "nema zapisa " + path);
        return w.get(w.size() - 1).content();
    }

    /** Direktorij kopije zadnjeg koraka {@code step} ({@code /etc/spaas/adopt-backup/<ts>-<step>}). */
    String backupDir(String step) {
        var dirs = ex.writes().stream().map(RecordingExecutor.Event::path)
                .filter(p -> p.startsWith(BACKUP_ROOT) && p.endsWith("-" + step + "/manifest")).toList();
        assertFalse(dirs.isEmpty(), "nema kopije za korak " + step);
        String m = dirs.get(dirs.size() - 1);
        return m.substring(0, m.length() - "/manifest".length());
    }

    String manifest(String step) {
        return new String(ex.read(backupDir(step) + "/manifest").orElseThrow(), StandardCharsets.UTF_8);
    }

    /** Sadržaj kopije datoteke {@code path} iz kopije koraka (redak manifesta {@code file <i> <mode> <path>}). */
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
        var ev = ex.events();
        for (int i = ev.size() - 1; i >= 0; i--) {
            if (p.test(ev.get(i))) return i;
        }
        return -1;
    }

    /** Manifest kopije koraka postoji, navodi {@code path} i zapisan je prije prve promjene (zadnja izvedba koraka). */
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
