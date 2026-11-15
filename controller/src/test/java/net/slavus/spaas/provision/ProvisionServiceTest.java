package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.stream.Stream;
import javax.sql.DataSource;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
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
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProvisionServiceTest {

    static final String PASSWORD = "Tajna-Lozinka-987!";
    static final String EDGE_PUB = "E".repeat(43) + "=";
    static final String N4_PUB = "D".repeat(43) + "=";
    /** Stalan ključ (SshKeys.publicOpenSsh generiranog ključa ne radi u istom JVM-u nakon Quarkus testa). */
    static final String KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBW5I581370J6j72P9Xbkt4E/wyCszJjPehbJYEye2hT spaas-control";
    static final String UBUNTU = "PRETTY_NAME=\"Ubuntu 24.04 LTS\"\nID=ubuntu\nVERSION_ID=\"24.04\"\n";
    static final String SCRIPT = "bash /etc/spaas/bootstrap.sh";
    static final String HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
            + "kbdinteractiveauthentication no\nmaxauthtries 3\n";

    @TempDir Path tmp;
    JGitStore store;
    DataSource ds;
    JobService jobs;
    WireguardService wg;
    ProvisionService svc;
    final Map<String, FakeNode> nodes = new ConcurrentHashMap<>();
    final List<String> passwordLogins = new CopyOnWriteArrayList<>();
    final List<LogRecord> logs = new CopyOnWriteArrayList<>();
    final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            logs.add(r);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    /** Uobičajeni slušatelji na praznom serveru: sshd, DHCP klijent, chrony i lokalni resolver. */
    static final String IDLE_LISTENERS = """
            tcp   LISTEN 0 128       0.0.0.0:22        0.0.0.0:*
            tcp   LISTEN 0 128          [::]:22           [::]:*
            tcp   LISTEN 0 4096 127.0.0.53%lo:53        0.0.0.0:*
            udp   UNCONN 0 0    127.0.0.53%lo:53        0.0.0.0:*
            udp   UNCONN 0 0    10.0.0.4%eth0:68        0.0.0.0:*
            udp   UNCONN 0 0       127.0.0.1:323       0.0.0.0:*
            udp   UNCONN 0 0         0.0.0.0:123       0.0.0.0:*
            tcp   LISTEN 0 128         [::1]:631          [::]:*
            """;

    /**
     * Novi node: stanje koje mijenjaju koraci skripte (Docker), WireGuard sučelje i image spaas/node. Izvršitelj je
     * strog: naredba bez pravila vraća 127 i bilježi se u {@code ex.unknown()}.
     */
    static final class FakeNode {
        final RecordingExecutor ex = new RecordingExecutor().strict();
        volatile String listeners = IDLE_LISTENERS;
        volatile String containers = "";
        volatile boolean wgTool = true;
        volatile String routes = "default via 172.31.1.1 dev eth0\n172.17.0.0/16 dev docker0 proto kernel\n";
        volatile String osRelease = UBUNTU;
        volatile String handshakePeer;
        volatile boolean newSessionWorks = true;
        volatile boolean docker;
        volatile boolean wgUp;
        volatile boolean image = true;
        volatile String failStep;
        volatile CountDownLatch buildGate;
        final CountDownLatch buildStarted = new CountDownLatch(1);
        private volatile String last = "";

        FakeNode(String pub) {
            ex.when(c -> c.equals("id -u"), () -> ok("0\n"));
            ex.when(c -> c.equals("cat /etc/os-release"), () -> ok(osRelease));
            ex.when(c -> c.equals("nproc"), () -> ok("2\n"));
            ex.when(c -> c.equals("cat /proc/meminfo"), () -> ok("MemTotal:  4038000 kB\n"));
            ex.when(c -> c.contains("df -Pk"), () -> ok(
                    "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/sda1 40960000 1 1 1% /\n"));
            ex.when(c -> c.contains("{{.Server.Version}}"), () -> docker ? ok("27.3.1\n") : fail("docker: not found"));
            ex.when(c -> {
                last = c;
                return c.startsWith(SCRIPT);
            }, () -> {
                if (failStep != null && last.endsWith("--step " + failStep)) return fail("korak " + failStep + " pao");
                if (last.endsWith("--step docker")) docker = true;
                return ok("");
            });
            ex.when(c -> c.equals("sshd -T"), () -> ok(HARDENED));
            ex.when(c -> c.contains("wg pubkey"), () -> ok(pub + "\n"));
            ex.when(c -> c.equals("ip link show dev wg0"), () -> wgUp ? ok("") : fail(""));
            ex.when(c -> c.equals("systemctl enable --now wg-quick@wg0"), () -> {
                wgUp = true;
                return ok("");
            });
            ex.when(c -> c.startsWith("docker image inspect"), () -> image ? ok("") : fail("No such image"));
            // registry nedostupan (izdanje još nije objavljeno): image se gradi iz ugrađenog konteksta
            ex.when(c -> c.contains("docker pull"), () -> fail("manifest unknown"));
            ex.when(c -> c.startsWith("ss -H -lntu"), () -> ok(listeners));
            ex.when(c -> c.contains("docker ps -q"), () -> ok(containers));
            ex.when(c -> c.startsWith("sshd -T") && c.contains("port"), () -> ok("22\n"));
            ex.when(c -> c.equals("command -v wg"), () -> wgTool ? ok("/usr/bin/wg\n") : fail(""));
            ex.when(c -> c.equals("ip -4 route show"), () -> ok(routes));
            // ostale naredbe koje koraci smiju izvesti (WireGuard, spaas-node, hostname, povratak sshd-a)
            for (String allowed : List.of("bash -s", "mkdir -p", "umask 077", "rm -f", "sshd -t", "systemctl ",
                    "rm -rf /etc/spaas/sshd-previous",
                    "if systemctl", "bash -c 'wg syncconf", "docker compose -f", "docker inspect -f", "docker inspect --type container",
                    "[ \"$(hostname)\"", "crontab ", "docker network inspect edge",
                    // rute na wg0 za podmreže vanjskih peerova (syncEdge)
                    "ip -4 route show table ")) {
                ex.when(c -> c.startsWith(allowed), () -> ok(""));
            }
            // nova SSH sesija nakon reloada sshd-a
            ex.when(c -> c.equals("true"), () -> newSessionWorks ? ok("") : new ExecResult(255, "", "Permission denied"));
            // edge: svjež handshake noda čiji je javni ključ u handshakePeer
            ex.when(c -> c.equals("wg show wg0 latest-handshakes"), () -> ok(handshakePeer == null ? ""
                    : handshakePeer + "\t" + Instant.now().minusSeconds(10).getEpochSecond() + "\n"));
            ex.when(c -> c.startsWith("docker build"), () -> {
                buildStarted.countDown();
                CountDownLatch g = buildGate;
                if (g != null) {
                    try {
                        g.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                image = true;
                return ok("");
            });
        }

        List<String> commands() {
            return ex.commands();
        }
    }

    static ExecResult ok(String out) {
        return new ExecResult(0, out, "");
    }

    static ExecResult fail(String err) {
        return new ExecResult(1, "", err);
    }

    void seed(boolean edgeInRepo) throws Exception {
        seed(edgeInRepo, true);
    }

    /** Dodatak cluster.yml pri {@link #seed} (npr. Swarm). */
    String clusterExtra = "";
    /** Dodatne datoteke repoa pri {@link #seed} (npr. primatelji tajni). */
    final Map<String, String> extraFiles = new java.util.LinkedHashMap<>();
    /** age za tajne (ključ agenta); null: instalacija backupa bez dešifriranja. */
    net.slavus.spaas.secrets.AgeCrypto crypto;
    java.util.function.Supplier<String> ageIdentity = () -> "";

    void seed(boolean edgeInRepo, boolean edgeWg) throws Exception {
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
                """ + clusterExtra);
        for (var e : extraFiles.entrySet()) write(dir, e.getKey(), e.getValue());
        if (edgeInRepo) {
            write(dir, "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n");
            if (edgeWg) write(dir, "wireguard/peers/edge.pub", EDGE_PUB + "\n");
        } else {
            write(dir, "README.md", "klaster\n");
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
        ds = TestDb.create(tmp.resolve("state.db"));
        var audit = TestAudit.of(ds);
        jobs = new JobService(audit);
        nodes.put("edge", new FakeNode(EDGE_PUB));
        nodes.put("n4", new FakeNode(N4_PUB));
        nodes.get("edge").handshakePeer = N4_PUB;
        NodeExecutors executors = new NodeExecutors() {
            @Override
            public NodeExecutor forNode(String node) {
                return nodes.get(node).ex;
            }

            @Override
            public NodeExecutor forConfig(NodeConfig node) {
                return nodes.get(node.name()).ex;
            }
        };
        wg = new WireguardService(store, executors, audit);
        BackupInstaller backup = new BackupInstaller(store, executors, crypto, ageIdentity, new BackupInstallErrors(ds));
        PasswordBootstrap passwords = new PasswordBootstrap((cfg, pw) -> {
            passwordLogins.add(cfg.sshUser() + ":" + new String(pw));
            return nodes.get(cfg.name()).ex;
        });
        svc = new ProvisionService(store, executors, jobs, auditFor(audit), wg, backup, passwords, () -> KEY);
        svc.steps.handshakePoll = Duration.ofMillis(1);
        svc.steps.handshakeTimeout = Duration.ofMillis(200);
        java.util.logging.Logger.getLogger("").addHandler(capture);
    }

    /** Audit koji jednom padne za zadanu radnju (npr. zapis kraja pripreme). */
    volatile String failAuditOnce;

    net.slavus.spaas.auth.Audit auditFor(net.slavus.spaas.auth.Audit real) {
        return new net.slavus.spaas.auth.Audit() {
            @Override
            public void record(String user, String action, String object) {
                if (action.equals(failAuditOnce)) {
                    failAuditOnce = null;
                    throw new IllegalStateException("Zapis u audit nije uspio");
                }
                real.record(user, action, object);
            }
        };
    }

    @AfterEach
    void removeHandler() {
        java.util.logging.Logger.getLogger("").removeHandler(capture);
        // strogi izvršitelji: nijedna naredba bez pravila
        nodes.forEach((n, f) -> assertEquals(List.of(), f.ex.unknown(), "naredbe bez pravila na " + n));
    }

    private static void write(Path dir, String file, String content) throws Exception {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    static AddNodeRequest request(String name, String user, char[] password) {
        return new AddNodeRequest(name, "203.0.113.4", 22, user, "SHA256:n4", "/srv/apps/",
                Map.of("zona", "fsn1", "disk", "ssd"), AddNodeRequest.MODE_PROVISION, password, List.of("tools"),
                List.of("htop"), null);
    }

    Job await(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job;
    }

    String repo(String path) {
        return store.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    NodeConfig nodeYml(String name) {
        return RepoYaml.read(store.read("nodes/" + name + ".yml").orElseThrow(), NodeConfig.class);
    }

    List<String> steps(Job job) {
        return job.snapshot().steps().stream().map(Job.StepView::name).toList();
    }

    String dumpDb() throws Exception {
        StringBuilder sb = new StringBuilder();
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            List<String> tables = new ArrayList<>();
            try (var rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
                while (rs.next()) tables.add(rs.getString(1));
            }
            for (String t : tables) {
                try (var rs = st.executeQuery("SELECT * FROM \"" + t + "\"")) {
                    int cols = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        for (int i = 1; i <= cols; i++) sb.append(rs.getString(i)).append('|');
                        sb.append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    String allRepoFiles() throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> files = Files.walk(tmp.resolve("work"))) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                sb.append(new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1));
            }
        }
        return sb.toString();
    }

    void assertNoPassword(String where, String text) {
        assertFalse(text.contains(PASSWORD), "lozinka je u: " + where);
    }

    @Test
    void passwordUsedOnceAndNeverLogged() throws Exception {
        seed(true);
        char[] password = PASSWORD.toCharArray();
        AddNodeRequest req = request("n4", null, password);
        assertNoPassword("toString zahtjeva", req.toString());

        Job job = await(svc.start(req, "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertEquals(List.of("root:" + PASSWORD), passwordLogins, "jedna prijava lozinkom, kao root");
        assertArrayEquals(new char[PASSWORD.length()], password, "lozinka se briše nakon prvog koraka");
        assertEquals(1, nodes.get("n4").commands().stream().filter("bash -s"::equals).count());

        // neuspjela prijava lozinkom (poruka greške) ni greška kasnijeg koraka ne nose lozinku
        nodes.put("n5", new FakeNode(N4_PUB));
        nodes.get("n5").failStep = "repos";
        Job failed = await(svc.start(request("n5", "root", PASSWORD.toCharArray()), "admin"));
        assertEquals(Job.FAILED, failed.status());
        PasswordBootstrap broken = new PasswordBootstrap((cfg, pw) -> {
            throw new IllegalStateException("SSH povezivanje na n6 nije uspjelo");
        });
        ProvisionService svc2 = new ProvisionService(store, (NodeExecutors) n -> nodes.get(n).ex, jobs,
                TestAudit.of(ds), wg, null, broken, () -> KEY);
        Job noLogin = await(svc2.start(request("n6", null, PASSWORD.toCharArray()), "admin"));
        assertEquals(Job.FAILED, noLogin.status());

        for (Job j : List.of(job, failed, noLogin)) {
            assertNoPassword("log posla", j.snapshot().log());
            for (Job.StepView s : j.snapshot().steps()) assertNoPassword("korak " + s.name(), s.detail());
        }
        String db = dumpDb();
        assertTrue(db.contains("posao pokrenut") && db.contains("Priprema noda n4"), "audit je u SQLiteu: " + db);
        assertNoPassword("SQLite", db);
        assertNoPassword("git", allRepoFiles());
        assertFalse(logs.isEmpty(), "log se hvata");
        for (LogRecord r : logs) {
            assertNoPassword("log kontrolera", String.valueOf(r.getMessage()) + " " + java.util.Arrays.toString(
                    r.getParameters()));
            for (Throwable t = r.getThrown(); t != null; t = t.getCause()) {
                assertNoPassword("iznimka u logu", String.valueOf(t.getMessage()));
            }
        }
    }

    @Test
    void nonRootUserRejected() throws Exception {
        seed(true);
        char[] password = PASSWORD.toCharArray();
        String before = store.head();
        var e = assertThrows(IllegalArgumentException.class,
                () -> svc.start(request("n4", "ubuntu", password), "admin"));
        assertTrue(e.getMessage().contains("root"), e.getMessage());
        assertTrue(passwordLogins.isEmpty(), "bez spajanja");
        assertTrue(nodes.get("n4").commands().isEmpty());
        assertArrayEquals(new char[PASSWORD.length()], password, "odbijen zahtjev briše lozinku");
        assertEquals(before, store.head());
    }

    @Test
    void unsupportedDistroRejectedBeforeChanges() throws Exception {
        seed(true);
        String before = store.head();
        FakeNode n4 = nodes.get("n4");
        n4.osRelease = "ID=centos\nVERSION_ID=\"7\"\n";

        // lozinkom: distribucija se provjerava u istoj sesiji, prije upisa ključa
        Job withPassword = await(svc.start(request("n4", null, PASSWORD.toCharArray()), "admin"));
        assertEquals(Job.FAILED, withPassword.status());
        assertEquals(List.of("Pristup"), steps(withPassword));
        assertTrue(withPassword.snapshot().steps().get(0).detail().contains("centos 7"));
        // ključem (već na nodeu): korak distribucije staje
        Job withKey = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, withKey.status());
        assertEquals(List.of("Pristup", "Host ključ i distribucija"), steps(withKey));

        for (String c : n4.commands()) {
            assertTrue(Stream.of("id -u", "cat /etc/os-release", "nproc", "cat /proc/meminfo", "df -Pk",
                    "docker version").anyMatch(c::contains), "samo čitanje, a bilo je: " + c);
        }
        assertTrue(n4.ex.writes().isEmpty());
        assertEquals(before, store.head(), "ništa u gitu");
    }

    @Test
    void stepsRunInSpecOrder() throws Exception {
        seed(true);
        Job job = await(svc.start(request("n4", "root", PASSWORD.toCharArray()), "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertEquals(List.of("Pristup", "Host ključ i distribucija", "Commit nodes/<n>.yml i bootstrap/<n>.sh",
                "Skripta pripreme na nodeu (/etc/spaas/bootstrap.sh)", "Ključevi (authorized_keys)", "Hostname",
                "Repozitoriji", "Prvo ažuriranje sustava", "Paketi iz profila", "Docker i daemon.json",
                "Ojačavanje sshd-a", "fail2ban", "Vatrozid", "WireGuard alati",
                "sysctl, journald, vrijeme i automatska ažuriranja", "SELinux", "Mape",
                "Cijela skripta (provjera i sažetak skripte)", "WireGuard", "spaas-node i backup",
                "WireGuard handshake s gatewayem", "Commit: node pripremljen"), steps(job));

        List<String> c = nodes.get("n4").commands();
        List<String> key = c.stream().filter(x -> x.startsWith(SCRIPT) || x.contains("hostnamectl")
                || x.equals(SshdHardening.RELOAD) || x.contains("wg pubkey") || x.startsWith("docker compose")
                || x.equals("bash -s")).toList();
        assertEquals(List.of("bash -s", SCRIPT + " --step keys",
                "[ \"$(hostname)\" = 'n4' ] || hostnamectl set-hostname 'n4'", SCRIPT + " --step repos",
                SCRIPT + " --step upgrade", SCRIPT + " --step packages", SCRIPT + " --step docker",
                SCRIPT + " --step sshd", SshdHardening.RELOAD, SCRIPT + " --step fail2ban",
                SCRIPT + " --step firewall", SCRIPT + " --step wireguard", SCRIPT + " --step system",
                SCRIPT + " --step selinux", SCRIPT + " --step spaas_dirs", SCRIPT), key.subList(0, 16));
        assertTrue(key.get(16).contains("wg pubkey"), key.toString());
        assertTrue(key.get(17).startsWith("docker compose -f /etc/spaas/node/compose.yml"), key.toString());

        // skripta se šalje u datoteku (0700) iz gita prije prvog koraka, pa se pokreće iz nje
        var upload = nodes.get("n4").ex.writes().stream().filter(w -> w.path().equals(ProvisionService.SCRIPT))
                .toList();
        assertEquals(1, upload.size());
        assertEquals("700", upload.get(0).mode());
        assertEquals(repo("bootstrap/n4.sh"), new String(upload.get(0).content(), StandardCharsets.UTF_8));
        assertTrue(repo("bootstrap/n4.sh").contains("NODE='n4'"));

        NodeConfig n = nodeYml("n4");
        assertEquals(NodeConfig.ORIGIN_SPAAS, n.origin());
        assertNull(n.provisioning());
        assertNull(n.provisioningStep());
        assertEquals("10.10.0.2", n.wgIp());
        assertEquals(N4_PUB, repo("wireguard/peers/n4.pub").strip());
        var log = store.log(10, null).stream().map(x -> x.message()).toList();
        assertEquals("nodeovi: n4 pripremljen", log.get(0));
        assertTrue(log.contains("nodeovi: priprema n4"), log.toString());
        // edge ne dobiva mrežu edge (nije edge) ni restart WireGuarda
        assertTrue(nodes.get("n4").commands().stream().noneMatch(x -> x.contains("docker network")));
    }

    static final String SWARM_TOKEN = "SWMTKN-1-0abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmn-0123456789abcdefghij";

    /** Swarm način: pridruživanje swarmu je zadnji korak pripreme; neuspjeh je neuspjela faza s nastavkom. */
    @Test
    void swarmClusterNodeJoinsAsLastStep() throws Exception {
        clusterExtra = "network: swarm\nswarm:\n  clusterId: clu1\n";
        seed(true);
        FakeNode edgeNode = nodes.get("edge");
        edgeNode.ex.when(c -> c.equals("docker info --format '{{json .Swarm}}'"), () -> ok("{\"NodeID\":\"e\","
                + "\"LocalNodeState\":\"active\",\"ControlAvailable\":true,\"Cluster\":{\"ID\":\"clu1\"}}"));
        edgeNode.ex.when(c -> c.equals("docker swarm join-token -q worker"), () -> ok(SWARM_TOKEN + "\n"));
        FakeNode n4 = nodes.get("n4");
        boolean[] joined = {false};
        boolean[] joinFails = {true};
        n4.ex.when(c -> c.equals("docker info --format '{{json .Swarm}}'"), () -> ok(joined[0]
                ? "{\"NodeID\":\"w\",\"LocalNodeState\":\"active\",\"ControlAvailable\":false,\"Cluster\":null}"
                : "{\"NodeID\":\"\",\"LocalNodeState\":\"inactive\",\"ControlAvailable\":false,\"Cluster\":null}"));
        n4.ex.when(c -> c.equals("docker info --format '{{json .Swarm.RemoteManagers}}'"),
                () -> ok("[{\"NodeID\":\"e\",\"Addr\":\"10.10.0.1:2377\"}]"));
        n4.ex.when(c -> c.startsWith("docker swarm join"), () -> {
            if (joinFails[0]) return fail("Timeout was reached before node joined");
            joined[0] = true;
            return ok("This node joined a swarm as a worker.");
        });

        Job first = await(svc.start(request("n4", null, null), "admin"));

        assertEquals(Job.FAILED, first.status());
        assertEquals("Swarm (član overlaya)", steps(first).get(steps(first).size() - 1));
        assertEquals("swarm", nodeYml("n4").provisioningStep());
        assertFalse(repo("cluster.yml").contains("members"));

        joinFails[0] = false;
        Job resumed = await(svc.resume("n4", "admin"));

        assertEquals(Job.OK, resumed.status(), resumed.snapshot().log());
        List<String> st = steps(resumed);
        assertEquals(List.of("Swarm (član overlaya)", "Commit: node pripremljen"), st.subList(st.size() - 2, st.size()));
        var c = RepoYaml.read(store.read("cluster.yml").orElseThrow(), net.slavus.spaas.repo.ClusterConfig.class);
        assertEquals(List.of("n4"), c.swarmSettings().members());
        assertTrue(n4.commands().stream().anyMatch(x -> x.startsWith("docker swarm join")
                && x.contains("--advertise-addr 10.10.0.2 --listen-addr 10.10.0.2:2377")), n4.commands().toString());
        assertTrue(n4.commands().stream().noneMatch(x -> x.contains(SWARM_TOKEN)));
        assertFalse(resumed.snapshot().log().contains(SWARM_TOKEN));
        assertNull(nodeYml("n4").provisioning());
    }

    /**
     * Čarobnjak u agent načinu: {@code nodes/<n>.yml mode: agent} i šifrirani ključ noda u istom commitu pripreme, a
     * korak spaas-node (nakon WireGuarda) stavlja ključ na node (0600) i {@code .env} s adresom edgea na wg0.
     */
    @Test
    void wizardAgentModeInstallsKey() throws Exception {
        var age = net.slavus.spaas.secrets.AgeKeys.generate();
        extraFiles.put("cluster/recipients.txt", "# cluster\n" + age.recipient() + "\n");
        crypto = new net.slavus.spaas.secrets.JaggedAgeCrypto();
        ageIdentity = age::identity;
        seed(true);
        // edge ne može u agent način (na njemu je kontroler)
        var refused = assertThrows(net.slavus.spaas.change.ValidationException.class,
                () -> svc.start(agentRequest("edge"), "admin"));
        assertEquals("AGENT_NOT_ON_EDGE", refused.violations().get(0).code());
        assertThrows(IllegalArgumentException.class, () -> svc.start(new AddNodeRequest("n5", "203.0.113.5", 22,
                null, "SHA256:n5", null, null, AddNodeRequest.MODE_PROVISION, null, null, null, null, "nesto"),
                "admin"));

        // edge bez potvrđenog vatrozida (preuzeti server, deferred): čarobnjak upozorava kao i PUT načina
        assertEquals(List.of("AGENT_PORT_PUBLIC"), svc.warnings(agentRequest("n4")).stream()
                .map(net.slavus.spaas.adopt.NodeModeService.Warning::code).toList());
        assertEquals(List.of(), svc.warnings(request("n4", null, null)));

        Job job = await(svc.start(agentRequest("n4"), "admin"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertEquals(NodeConfig.Mode.AGENT, nodeYml("n4").mode());
        var prep = store.log(10, null).stream().filter(c -> c.message().equals("nodeovi: priprema n4")).findFirst()
                .orElseThrow();
        assertTrue(prep.paths().contains("secrets/agent/n4.age"),
                prep.paths().toString());
        String key = new String(crypto.decrypt(store.read("secrets/agent/n4.age").orElseThrow(), age.identity()),
                StandardCharsets.UTF_8);
        var keyWrite = nodes.get("n4").ex.writes().stream().filter(w -> w.path().equals("/etc/spaas/agent/key"))
                .toList();
        assertEquals(1, keyWrite.size());
        assertEquals("600", keyWrite.get(0).mode());
        assertEquals(key, new String(keyWrite.get(0).content(), StandardCharsets.UTF_8));
        String env = nodes.get("n4").ex.writes().stream().filter(w -> w.path().equals("/etc/spaas/node/.env"))
                .map(w -> new String(w.content(), StandardCharsets.UTF_8)).reduce((a, b) -> b).orElseThrow();
        assertTrue(env.contains("SPAAS_AGENT_URL=http://10.10.0.1:7080\n"), env);
        assertTrue(env.contains("SPAAS_NODE=n4\n"), env);
        assertFalse(job.snapshot().log().contains(key));
        assertFalse(dumpDb().contains(key));
    }

    static AddNodeRequest agentRequest(String name) {
        return new AddNodeRequest(name, "203.0.113.4", 22, null, "SHA256:" + name, "/srv/apps/", null,
                AddNodeRequest.MODE_PROVISION, null, null, null, null, "agent");
    }

    @Test
    void wizardStoresLabelsHardwareAndDockerVersion() throws Exception {
        seed(true);
        Job job = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(passwordLogins.isEmpty(), "bez lozinke: ključ je već na nodeu");
        NodeConfig n = nodeYml("n4");
        assertEquals(Map.of("zona", "fsn1", "disk", "ssd"), n.labels());
        assertEquals(new NodeConfig.Hw(2, 3943L, 39L), n.hw());
        assertEquals("27.3.1", n.dockerVersion(), "Docker nakon pripreme");
        assertEquals(new NodeConfig.Os("ubuntu", "24.04", "debian"), n.os());
        assertEquals(List.of("tools"), n.profiles());
        assertEquals(List.of("htop"), n.extraPackages());
        assertEquals("/srv/apps", n.basePath());
        assertEquals("root", n.sshUser());
        assertEquals("SHA256:n4", n.hostKey());
    }

    @Test
    void failedProvisionCanResume() throws Exception {
        seed(true);
        FakeNode n4 = nodes.get("n4");
        n4.failStep = "firewall";
        Job first = await(svc.start(request("n4", null, PASSWORD.toCharArray()), "admin"));
        assertEquals(Job.FAILED, first.status());
        assertEquals("Vatrozid", steps(first).get(steps(first).size() - 1));
        assertTrue(first.snapshot().log().contains("/api/nodes/n4/provision"), first.snapshot().log());
        NodeConfig failed = nodeYml("n4");
        assertEquals(NodeConfig.PROVISIONING_FAILED, failed.provisioning());
        assertEquals("firewall", failed.provisioningStep());
        assertNull(failed.wgIp(), "WireGuard nije došao na red");

        n4.failStep = null;
        int before = n4.commands().size();
        Job resumed = await(svc.resume("n4", "admin"));
        assertEquals(Job.OK, resumed.status(), resumed.snapshot().log());
        assertEquals(List.of("Host ključ i distribucija", "Commit nodes/<n>.yml i bootstrap/<n>.sh",
                "Skripta pripreme na nodeu (/etc/spaas/bootstrap.sh)", "Vatrozid", "WireGuard alati",
                "sysctl, journald, vrijeme i automatska ažuriranja", "SELinux", "Mape",
                "Cijela skripta (provjera i sažetak skripte)", "WireGuard", "spaas-node i backup",
                "WireGuard handshake s gatewayem", "Commit: node pripremljen"), steps(resumed));
        List<String> after = n4.commands().subList(before, n4.commands().size());
        assertTrue(after.stream().noneMatch(x -> x.endsWith("--step sshd") || x.endsWith("--step keys")
                || x.equals("bash -s")), "nastavak od neuspjelog koraka, bez lozinke: " + after);
        assertEquals(1, passwordLogins.size());
        NodeConfig done = nodeYml("n4");
        assertNull(done.provisioning());
        assertNull(done.provisioningStep());
        assertEquals("10.10.0.2", done.wgIp());

        // pripremljen node (i preuzeti) se ne nastavlja
        assertThrows(IllegalArgumentException.class, () -> svc.resume("n4", "admin"));
        assertThrows(IllegalArgumentException.class, () -> svc.resume("edge", "admin"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> svc.resume("nema", "admin"));
    }

    @Test
    void sshdFailureRevertsAndCanResume() throws Exception {
        seed(true);
        FakeNode n4 = nodes.get("n4");
        // nova sesija nakon reloada ne prolazi: kontroler vraća drop-in kroz staru sesiju
        n4.newSessionWorks = false;
        Job job = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(n4.commands().contains("rm -f " + SshdHardening.DROPIN), n4.commands().toString());
        assertEquals("sshd", nodeYml("n4").provisioningStep());
        assertTrue(n4.ex.read("/etc/spaas/sshd-previous/captured").isPresent(),
                "izvorno stanje drop-ina ostaje zapamćeno za nastavak");

        n4.newSessionWorks = true;
        Job resumed = await(svc.resume("n4", "admin"));
        assertEquals(Job.OK, resumed.status(), resumed.snapshot().log());
        assertTrue(n4.commands().contains("rm -rf /etc/spaas/sshd-previous"), "nakon uspjeha se briše");
    }

    @Test
    void nodeImageBuildRunsAsJobStep() throws Exception {
        seed(true);
        FakeNode n4 = nodes.get("n4");
        n4.image = false;
        n4.buildGate = new CountDownLatch(1);
        long t0 = System.nanoTime();
        String id = svc.start(request("n4", null, null), "admin");
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "HTTP ulaz ne čeka posao");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(n4.buildStarted.await(20, TimeUnit.SECONDS), "build nije počeo");
        assertEquals(Job.RUNNING, job.status(), "build imagea je korak posla");
        assertEquals("spaas-node i backup", steps(job).get(steps(job).size() - 1));
        n4.buildGate.countDown();
        assertTrue(job.await(Duration.ofSeconds(30)));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
    }

    @Test
    void edgeNetworkOnlyOnEdge() throws Exception {
        seed(false);
        nodes.put("edge", new FakeNode(EDGE_PUB));
        Job edge = await(svc.start(request("edge", null, null), "admin"));
        assertEquals(Job.OK, edge.status(), edge.snapshot().log());
        assertTrue(nodes.get("edge").commands().contains(ProvisionService.EDGE_NETWORK));
        assertTrue(steps(edge).contains("Mreža gatewaya"));
        assertFalse(steps(edge).contains("WireGuard handshake s gatewayem"), "edge nema handshake sa sobom");
        assertEquals("10.10.0.1", nodeYml("edge").wgIp());
        assertTrue(repo("bootstrap/edge.sh").contains("443"), "edge profil");

        nodes.get("edge").handshakePeer = N4_PUB;
        Job n4 = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.OK, n4.status(), n4.snapshot().log());
        assertFalse(steps(n4).contains("Mreža gatewaya"));
        assertTrue(nodes.get("n4").commands().stream().noneMatch(c -> c.contains("docker network")));
    }

    @Test
    void handshakeTimeoutFailsWithHint() throws Exception {
        seed(true);
        nodes.put("edge", new FakeNode(EDGE_PUB)); // edge bez handshakea noda
        Job job = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, job.status());
        assertTrue(job.snapshot().log().contains("UDP 51820"), job.snapshot().log());
        assertEquals("handshake", nodeYml("n4").provisioningStep());
    }

    @Test
    void hostWithRunningServicesRejectedBeforeChanges() throws Exception {
        seed(true);
        String before = store.head();
        FakeNode n4 = nodes.get("n4");
        n4.containers = "3f2a1b\n9c8d7e\n";
        Job withContainers = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, withContainers.status());
        String detail = withContainers.snapshot().steps().get(1).detail();
        assertTrue(detail.contains("2 kontejnera"), detail);
        assertTrue(detail.contains("preuzim"), "uputa na preuzimanje: " + detail);

        n4.containers = "";
        n4.listeners = IDLE_LISTENERS + "tcp   LISTEN 0 511   0.0.0.0:80   0.0.0.0:*\n"
                + "udp   UNCONN 0 0     [::]:5353    [::]:*\n";
        Job withPorts = await(svc.start(request("n4", null, PASSWORD.toCharArray()), "admin"));
        assertEquals(Job.FAILED, withPorts.status());
        assertEquals(List.of("Pristup"), steps(withPorts), "lozinkom: provjera u istoj sesiji, prije upisa ključa");
        String d2 = withPorts.snapshot().steps().get(0).detail();
        // sshd, DHCP, chrony i slušatelji na loopbacku (resolver, cups) se ne broje
        assertTrue(d2.contains("(portovi 80/tcp, 5353/udp)"), d2);
        assertTrue(n4.commands().stream().noneMatch("bash -s"::equals), "ključ se ne upisuje");

        assertEquals(before, store.head(), "ništa u gitu");
        assertTrue(n4.commands().stream().noneMatch(c -> c.startsWith(SCRIPT)), "nijedan korak skripte");
        // prazan server s uobičajenim slušateljima prolazi
        n4.listeners = IDLE_LISTENERS;
        assertEquals(Job.OK, await(svc.start(request("n4", null, null), "admin")).status());
    }

    @Test
    void edgePreflightFailsEarlyWithHint() throws Exception {
        seed(true, false); // edge još nema WireGuard
        String before = store.head();
        FakeNode edge = nodes.get("edge");
        edge.wgTool = false;
        Job noWg = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, noWg.status());
        String d = noWg.snapshot().steps().get(1).detail();
        assertTrue(d.contains("wireguard-tools") && d.contains("edge"), d);
        assertEquals(before, store.head(), "provjera edgea je prije commita");

        edge.wgTool = true;
        edge.routes = "default via 172.31.1.1 dev eth0\n10.10.0.0/16 dev br-3a9f proto kernel scope link\n";
        Job taken = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, taken.status());
        String d2 = taken.snapshot().steps().get(1).detail();
        assertTrue(d2.contains("10.10.0.0/24") && d2.contains("10.10.0.0/16") && d2.contains("wgSubnet"), d2);
        assertEquals(before, store.head());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("wg genkey") || c.contains("wg-quick")),
                "edge se ne mijenja prije provjere");

        edge.routes = "default via 172.31.1.1 dev eth0\n";
        Job ok = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.OK, ok.status(), ok.snapshot().log());
        assertTrue(steps(ok).contains("WireGuard (mijenja se i gateway: prvo postavljanje WireGuarda na gatewayu)"),
                "naslov koraka kaže da se mijenja edge: " + steps(ok));
        assertEquals(EDGE_PUB, repo("wireguard/peers/edge.pub").strip());
    }

    @Test
    void finishCommitFailureCanResume() throws Exception {
        seed(true);
        failAuditOnce = "node pripremljen";
        Job job = await(svc.start(request("n4", null, null), "admin"));
        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        NodeConfig failed = nodeYml("n4");
        assertEquals(NodeConfig.PROVISIONING_FAILED, failed.provisioning());
        assertEquals("finish", failed.provisioningStep());

        int before = nodes.get("n4").commands().size();
        Job resumed = await(svc.resume("n4", "admin"));
        assertEquals(Job.OK, resumed.status(), resumed.snapshot().log());
        assertEquals(List.of("Commit: node pripremljen"), steps(resumed), "nastavak samo ponavlja commit");
        assertTrue(nodes.get("n4").commands().subList(before, nodes.get("n4").commands().size()).stream()
                .noneMatch(c -> c.startsWith(SCRIPT)));
        assertNull(nodeYml("n4").provisioning());
    }

    @Test
    void previewRendersScriptForFamily() throws Exception {
        seed(true);
        String deb = svc.preview(new ProvisionService.PreviewRequest("n9", List.of("tools"), List.of("htop"), null,
                null, 2222, null));
        assertTrue(deb.startsWith("#!/usr/bin/env bash"));
        assertTrue(deb.contains("FAMILY='debian'"), deb.substring(0, 400));
        assertTrue(deb.contains("2222"));
        String rhel = svc.preview(new ProvisionService.PreviewRequest("n9", null, null, null, "rhel", null, null));
        assertTrue(rhel.contains("FAMILY='rhel'"));
        assertThrows(IllegalArgumentException.class, () -> svc.preview(new ProvisionService.PreviewRequest("n9",
                List.of("nepostojeci"), null, null, null, null, null)));
        assertTrue(store.read("nodes/n9.yml").isEmpty(), "pregled ništa ne sprema");
    }
}
