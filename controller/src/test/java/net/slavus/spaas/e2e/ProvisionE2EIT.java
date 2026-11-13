package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.provision.ClusterKeys;
import net.slavus.spaas.provision.PasswordBootstrap;
import net.slavus.spaas.provision.ProfileDriftService;
import net.slavus.spaas.provision.ProvisionService;
import net.slavus.spaas.provision.SshdHardening;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.MountableFile;

/**
 * Priprema noda kroz čarobnjak na stvarnim distribucijama (Ubuntu 24.04 i Rocky 9). Pokreće se samo s
 * {@code -Dspaas.it.provision=true}, jer skripta pripreme instalira pakete s interneta (apt/dnf, Docker CE, EPEL) i
 * gradi {@code spaas/node} na nodeu.
 *
 * <p>Node je privilegirani kontejner sa systemd-om kao PID 1 ({@code cgroupns=host}, tmpfs na {@code /run} i
 * {@code /tmp}), sshd-om, lozinkom za root i bez Dockera ({@code src/test/resources/provision/<distro>/Dockerfile}).
 * Edge je dind node s WireGuardom kao u {@link MultiNodeE2EIT}. Kontroler radi u ovom JVM-u: {@link ProvisionService}
 * s lozinkom ({@code mode: provision}) prolazi sve faze, od upisa ključa do WireGuard handshakea s edgeom.
 *
 * <p>U kontejneru se ne može (i zato ne provjerava): zram, {@code timedatectl} i SELinux (skripta ih uz
 * {@code SPAAS_IN_CONTAINER=1}, koji sshd noda postavlja kroz {@code SetEnv}, preskače i u {@code --check} bilježi kao
 * preskočene), hostname (Docker drži {@code /etc/hostname}, pa kontejner već nosi ime noda), sysctl izvan
 * {@code net.*} (vrijede za cijeli kernel računala, pa je {@code /proc/sys} u kontejneru samo za čitanje) i ponovno
 * pokretanje. Image {@code spaas/node} učitava se s računala umjesto da se gradi na nodeu ({@link #loadNodeImage}).
 */
class ProvisionE2EIT {

    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(45);
    private static final Duration T = Duration.ofMinutes(10);
    private static final Duration FULL_RUN = Duration.ofMinutes(30);
    private static final String DROPIN = SshdHardening.DROPIN;
    private static final String CLOUD_INIT = "/etc/ssh/sshd_config.d/50-cloud-init.conf";
    private static final String WEB = "spaas-e2e-web";
    private static final int WEB_PORT = 18080;
    /** Jedinice čiji se glavni proces ne smije promijeniti u drugom pokretanju skripte (Review Focus 4). */
    private static final List<String> UNITS = List.of("docker", "containerd", "ssh", "sshd", "fail2ban", "chrony",
            "chronyd", "firewalld", "spaas-firewall", "wg-quick@wg0", "systemd-journald");

    @TempDir static Path tmp;
    private static Path keys;
    private static Network network;
    private static GenericContainer<?> edge;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static JobService jobs;
    private static WireguardService wg;
    private static ProvisionService provision;
    private static ProfileDriftService drift;
    private static Path nodeImageTar;
    /** Kontejner noda po imenu noda (za učitavanje imagea spaas/node). */
    private static final Map<String, GenericContainer<?>> NODES = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("spaas.it.provision"),
                "priprema noda na stvarnim distribucijama treba internet; pokreni s -Dspaas.it.provision=true");
        Assumptions.assumeTrue(Files.isDirectory(Path.of("/sys/module/wireguard")),
                "host nema učitan WireGuard modul (/sys/module/wireguard)");
        keys = tmp.resolve("keys");
        Path state = tmp.resolve("state");
        Files.createDirectories(keys);
        var sshKey = SshKeys.generateEd25519();
        SshKeys.save(keys.resolve("id_ed25519"), sshKey);

        network = Network.newNetwork();
        var edgeImage = new ImageFromDockerfile("spaas-e2e-wg-node", false)
                .withFileFromPath(".", Path.of("src/test/docker/node"))
                .withDockerfilePath("Dockerfile.wg");
        edge = new GenericContainer<>(edgeImage)
                .withNetwork(network)
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", SshKeys.publicOpenSsh(sshKey))
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        edge.start();

        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String repo = bare.toUri().toString();
        var out = new ByteArrayOutputStream();
        int code = InitCommand.init(List.of("init",
                        "--base-domain", "test.local",
                        "--acme-email", "admin@test.local",
                        "--repo", repo,
                        "--tls", "internal",
                        "--edge-address", ip(edge),
                        "--edge-port", "22",
                        // bez TOFU-a: otisak testnog noda (kontejner ovog testa)
                        "--edge-host-keys", SshNodeExecutor.probeHostKey(ip(edge), 22)),
                keys, state, SshNodeExecutor::probeHostPublicKey, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        git = new JGitStore(state.resolve("repo"), repo, keys.resolve("id_ed25519"));
        executors = new SshNodeExecutors(git, keys.toString());
        Supplier<String> identity = () -> AgeKeys.load(keys.resolve("age.key"));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        var db = TestDb.create(tmp.resolve("spaas.db"));
        jobs = new JobService(audit);
        BackupInstaller installer = new BackupInstaller(git, executors, new JaggedAgeCrypto(), identity,
                new BackupInstallErrors(db)) {
            @Override
            public boolean installNode(String node, JobStep step) {
                loadNodeImage(node);
                return super.installNode(node, step);
            }
        };
        wg = new WireguardService(git, executors, audit);
        NodeOps ops = new NodeOps();
        Supplier<String> controlKey = () -> SshKeys.publicOpenSsh(keys.resolve("id_ed25519")) + " "
                + ClusterKeys.CONTROL;
        provision = new ProvisionService(git, executors, jobs, audit, wg, installer, new PasswordBootstrap(), ops,
                controlKey);
        drift = new ProfileDriftService(git, executors, jobs, audit, db, ops, controlKey);
    }

    /**
     * {@code spaas/node} s računala na node (docker save/load, kao {@link MultiNodeE2EIT}) prije faze spaas-node i
     * backup, pa instalacija backupa ne gradi image na nodeu. Build na nodeu ovdje ne može proći: AppArmor profil
     * računala za {@code /usr/bin/curl} (apparmor-profiles 5) veže se po putanji i za curl u build kontejneru unutar
     * privilegiranog noda i ne da mu pisati u {@code /usr/local/bin}. Build imagea na nodeu pokriva NodeImageIT.
     */
    private static void loadNodeImage(String node) {
        try {
            GenericContainer<?> c = NODES.get(node);
            if (nodeImageTar == null) {
                if (host(60, "docker", "image", "inspect", SpaasImages.node()) != 0) {
                    assertEquals(0, host(600, "docker", "build", "--network", "host", "-t", SpaasImages.node(),
                            Path.of("../images/node").toString()), "build " + SpaasImages.node());
                }
                nodeImageTar = tmp.resolve("spaas-node.tar");
                assertEquals(0, host(300, "docker", "save", "-o", nodeImageTar.toString(), SpaasImages.node()));
            }
            c.copyFileToContainer(MountableFile.forHostPath(nodeImageTar), "/root/spaas-node.tar");
            on(c, "docker load -q -i /root/spaas-node.tar && rm -f /root/spaas-node.tar");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static int host(int timeoutSec, String... cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }

    @AfterAll
    static void stop() {
        try {
            if (edge != null) edge.stop();
        } finally {
            if (network != null) network.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"ubuntu-24.04", "rocky-9"})
    void provisionsNewNode(String distro) throws Exception {
        String name = "n-" + distro.substring(0, distro.indexOf('-'));
        boolean rhel = distro.startsWith("rocky");
        long started = System.nanoTime();
        try (GenericContainer<?> node = systemdNode(distro, name)) {
            node.start();
            NODES.put(name, node);
            String password = HexFormat.of().formatHex(new SecureRandom().generateSeed(16));
            on(node, "printf 'root:%s\\n' '" + password + "' | chpasswd");
            String address = ip(node);
            String hostKey = SshNodeExecutor.fingerprint(SshNodeExecutor.probeHostPublicKey(address, 22));
            NodeConfig byPassword = new NodeConfig(name, address, 22, "root", hostKey, null, null, null,
                    NodeConfig.Mode.SSH, null);
            try (NodeExecutor ex = SshNodeExecutor.withPassword(byPassword, password.toCharArray())) {
                assertTrue(ex.exec("true", T).ok(), "prijava lozinkom prije pripreme");
            }
            assertEquals("", on(node, "command -v docker dockerd || true").strip(), "Docker je već na nodeu");

            // 1. čarobnjak s lozinkom: sve faze, od upisa ključa do handshakea s edgeom
            String jobId = provision.start(new AddNodeRequest(name, address, 22, "root", hostKey, null, null,
                    AddNodeRequest.MODE_PROVISION, password.toCharArray(), null, null, null), "e2e");
            Job job = jobs.get(jobId).orElseThrow();
            assertTrue(job.await(JOB_TIMEOUT), "priprema nije završila: " + job.snapshot().log());
            Job.Snapshot snap = job.snapshot();
            report(distro, "posao pripreme: " + snap.status() + " za " + minutes(started));
            snap.steps().forEach(s -> report(distro, "  " + s.status() + "  " + s.name() + ": " + s.detail()));
            if (!Job.OK.equals(snap.status())) {
                report(distro, "stanje noda nakon neuspjele pripreme:\n" + diagnostics(node));
            }
            assertEquals(Job.OK, snap.status(), snap.log());
            assertTrue(snap.steps().stream().allMatch(s -> Job.OK.equals(s.status())), snap.steps().toString());
            assertFalse(snap.log().contains(password), "lozinka u logu posla");
            git.fetchAndFastForward();
            NodeConfig committed = ClusterState.load(git).nodes().get(name);
            assertNotNull(committed);
            assertEquals(NodeConfig.ORIGIN_SPAAS, committed.origin());
            assertEquals(null, committed.provisioning());
            assertNotNull(committed.wgIp());
            assertEquals(name, on(node, "hostname").strip());
            assertTrue(on(node, "cat /etc/spaas/first-upgrade.done").contains("napravljeno"), "prvo ažuriranje");

            // 2. ključ radi, lozinka više ne (00-spaas.conf pobjeđuje 50-cloud-init.conf)
            assertTrue(on(node, "cat /root/.ssh/authorized_keys").contains("# >>> spaas"));
            assertTrue(exec(name, "true").ok(), "prijava ključem spaas-control");
            assertTrue(on(node, "cat " + CLOUD_INIT).contains("PasswordAuthentication yes"));
            String effective = on(node, "sshd -T");
            assertTrue(effective.contains("\npasswordauthentication no\n"), effective);
            assertTrue(effective.contains("\nkbdinteractiveauthentication no\n"), effective);
            assertTrue(effective.contains("\npermitrootlogin without-password\n")
                    || effective.contains("\npermitrootlogin prohibit-password\n"), effective);
            assertTrue(effective.contains("\nmaxauthtries 3\n"), effective);
            // jedan pokušaj (fail2ban: maxretry 5, a kontroler nije u ignoreip)
            assertThrows(RuntimeException.class, () -> {
                try (NodeExecutor ex = SshNodeExecutor.withPassword(byPassword, password.toCharArray())) {
                    ex.exec("true", T);
                }
            }, "prijava lozinkom nakon koraka SSHD");

            // 3. Docker iz profila, spaas-node, fail2ban s backendom systemd, WireGuard
            assertEquals("local true", on(node,
                    "docker info --format '{{.LoggingDriver}} {{.LiveRestoreEnabled}}'").strip());
            String daemon = on(node, "cat /etc/docker/daemon.json");
            for (String k : List.of("\"log-driver\": \"local\"", "\"max-size\": \"20m\"", "\"max-file\": \"3\"",
                    "\"live-restore\": true", "\"userland-proxy\": false")) {
                assertTrue(daemon.contains(k), k + " u " + daemon);
            }
            assertTrue(on(node, "docker ps --format '{{.Names}} {{.Image}}'").contains(SpaasImages.node()),
                    on(node, "docker ps -a"));
            on(node, "python3 -c 'import systemd.journal'");
            assertTrue(on(node, "fail2ban-client status").contains("sshd"));
            assertTrue(on(node, "fail2ban-client status recidive").contains("Currently banned"));
            assertTrue(on(node, "fail2ban-client get sshd journalmatch").contains("_SYSTEMD_UNIT"),
                    "fail2ban sshd nema backend systemd");
            assertTrue(on(node, "wg show wg0 latest-handshakes").strip().matches(".+\\s+[1-9][0-9]*"));
            assertTrue(on(node, "nft list table inet spaas").contains("chain published"));
            if (rhel) {
                assertEquals("spaas", on(node, "firewall-cmd --get-default-zone").strip());
                assertTrue(on(node, "firewall-cmd --zone=trusted --list-interfaces").contains("wg0"));
            } else {
                securityOriginsOnly(distro, node);
            }

            // 4. --check: 0, uz preskočene stavke kontejnera
            List<String> skipped = check(node, name);
            skipped.forEach(l -> report(distro, "preskočeno u kontejneru (SPAAS_IN_CONTAINER=1): " + l));
            assertTrue(skipped.stream().anyMatch(s -> s.contains("\"item\":\"timezone\"")), skipped.toString());
            if (rhel) {
                assertTrue(skipped.stream().anyMatch(s -> s.contains("\"step\":\"selinux\"")), skipped.toString());
            }

            // 5. objavljeni port kontejnera: preko wg0 radi, izvana je zatvoren (Docker mimo ulaznog lanca)
            on(node, "docker run -d --name " + WEB + " -p " + WEB_PORT + ":80 traefik/whoami");
            publishedPortOnlyThroughWireguard(node, committed.wgIp());
            if (rhel) {
                // firewalld: runtime = permanent i nakon pripreme s Dockerom; reload ne briše inet spaas ni Docker
                assertEquals(List.of(), firewalldDifferences(name));
                on(node, "firewall-cmd --reload");
                assertEquals(List.of(), firewalldDifferences(name));
                assertTrue(on(node, "nft list table inet spaas").contains("chain published"));
                assertEquals(List.of(), notSkipped(check(node, name)));
                publishedPortOnlyThroughWireguard(node, committed.wgIp());
                on(node, "firewall-cmd --zone=spaas --add-port=9999/tcp");
                assertFalse(firewalldDifferences(name).isEmpty(), "runtime pravilo bez --permanent nije razlika");
                on(node, "firewall-cmd --reload");
                assertEquals(List.of(), firewalldDifferences(name));
            }

            // 6. drugo pokretanje cijele skripte ne mijenja ništa i ne restartira ni ne reloada usluge
            String webStarted = on(node, "docker inspect -f '{{.State.StartedAt}}' " + WEB).strip();
            String pids = mainPids(node);
            String since = on(node, "date +%s").strip();
            ExecResult second = exec(name, "bash " + ProvisionService.SCRIPT);
            String secondOut = second.stdout() + second.stderr();
            assertTrue(second.ok(), secondOut);
            List<String> changes = secondOut.lines()
                    .filter(l -> l.startsWith("spaas: + ") || l.contains(" -> ") || l.contains("UPOZORENJE"))
                    .toList();
            assertEquals(List.of(), changes, secondOut);
            assertEquals(pids, mainPids(node));
            assertEquals(List.of(), unitEvents(node, since));
            assertEquals(webStarted, on(node, "docker inspect -f '{{.State.StartedAt}}' " + WEB).strip());
            assertEquals(List.of(), notSkipped(check(node, name)));

            // 7. odstupanje: ručna izmjena 00-spaas.conf
            ProfileDriftService.Status inSync = awaitCheck(name);
            assertEquals(ProfileDriftService.IN_SYNC, inSync.state(), inSync.toString());
            on(node, "sed -i 's/^MaxAuthTries 3$/MaxAuthTries 6/' " + DROPIN);
            ProfileDriftService.Status drifted = awaitCheck(name);
            assertEquals(ProfileDriftService.DRIFT, drifted.state(), drifted.toString());
            assertTrue(drifted.items().stream().anyMatch(i -> "sshd".equals(i.step()) && DROPIN.equals(i.item())
                    && !i.skipped()), drifted.items().toString());
            report(distro, "ukupno " + minutes(started));
        }
    }

    // ---- node ----

    private static GenericContainer<?> systemdNode(String distro, String name) {
        Path dir = Path.of("src/test/resources/provision");
        var image = new ImageFromDockerfile("spaas-e2e-provision-" + distro, true)
                .withFileFromPath("Dockerfile", dir.resolve(distro).resolve("Dockerfile"))
                .withFileFromPath("spaas-e2e-init.sh", dir.resolve("spaas-e2e-init.sh"));
        return new GenericContainer<>(image)
                .withNetwork(network)
                .withPrivilegedMode(true)
                .withTmpFs(Map.of("/run", "rw,exec", "/tmp", "rw,exec"))
                .withCreateContainerCmdModifier(c -> {
                    c.withHostName(name);
                    c.getHostConfig().withCgroupnsMode("host");
                })
                .waitingFor(Wait.forSuccessfulCommand("ss -Hltn | grep -q ':22 '")
                        .withStartupTimeout(Duration.ofMinutes(2)));
    }

    /** {@code --check}: izlaz 0; vraća JSON retke (samo preskočene stavke smiju ostati). */
    private static List<String> check(GenericContainer<?> node, String name) {
        ExecResult r = exec(name, "bash " + ProvisionService.SCRIPT + " --check");
        assertEquals(0, r.exitCode(), r.stdout() + r.stderr());
        List<String> lines = r.stdout().lines().filter(l -> l.startsWith("{")).toList();
        assertEquals(List.of(), notSkipped(lines), "razlike u --check");
        return lines;
    }

    /** Retci --check koji nisu preskočene stavke kontejnera. */
    private static List<String> notSkipped(List<String> lines) {
        return lines.stream().filter(l -> !l.contains("\"skipped\":true")).toList();
    }

    private static void publishedPortOnlyThroughWireguard(GenericContainer<?> node, String wgIp) throws Exception {
        String direct = "curl -s -o /dev/null -w '%{http_code}' --max-time 5 http://" + ip(node) + ":" + WEB_PORT + "/";
        String viaWg = "curl -s --max-time 5 http://" + wgIp + ":" + WEB_PORT + "/";
        String body = "";
        for (int i = 0; i < 30 && !body.contains("Hostname:"); i++) {
            body = edge.execInContainer("sh", "-c", viaWg).getStdout();
            if (!body.contains("Hostname:")) Thread.sleep(1000);
        }
        assertTrue(body.contains("Hostname:"), "objavljeni port nije dostupan preko wg0: " + body);
        Container.ExecResult r = edge.execInContainer("sh", "-c", direct);
        assertNotEquals("200", r.getStdout().strip(), "objavljeni port je dostupan mimo WireGuarda");
    }

    @SuppressWarnings("unchecked")
    private static List<String> firewalldDifferences(String name) throws Exception {
        Class<?> c = Class.forName("net.slavus.spaas.adopt.FirewalldConsistency");
        Method m = c.getDeclaredMethod("differences", NodeExecutor.class);
        m.setAccessible(true);
        try (NodeExecutor ex = executors.forNode(name)) {
            return (List<String>) m.invoke(null, ex);
        }
    }

    /** unattended-upgrades: dopušteni su samo sigurnosni izvori, i oni odgovaraju stvarnom izvoru noble-security. */
    private static void securityOriginsOnly(String distro, GenericContainer<?> node) throws Exception {
        String policy = on(node, "apt-cache policy");
        String security = policy.lines().filter(l -> l.contains("a=noble-security")).findFirst().orElse("");
        report(distro, "apt-cache policy: " + security.strip());
        assertTrue(security.contains("o=Ubuntu,a=noble-security") && security.contains("l=Ubuntu"), policy);
        String dry = on(node, "unattended-upgrade --dry-run --debug 2>&1");
        String allowed = dry.lines().filter(l -> l.contains("Allowed origins are:")).findFirst().orElse("");
        for (String o : allowed.strip().split(",? (?=origin=)|: ")) report(distro, "unattended-upgrade: " + o);
        assertTrue(allowed.contains("origin=Ubuntu,archive=noble-security,label=Ubuntu"), dry);
        assertFalse(allowed.contains("archive=noble,") || allowed.contains("noble-updates"), allowed);
    }

    /** Glavni proces i broj restarta jedinica koje postoje na nodeu. */
    private static String mainPids(GenericContainer<?> node) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String u : UNITS) {
            String s = on(node, "systemctl show -p LoadState,MainPID,NRestarts,ActiveEnterTimestampMonotonic --value "
                    + u + " | tr '\\n' ' '").strip();
            if (!s.contains("not-found")) sb.append(u).append(' ').append(s).append('\n');
        }
        return sb.toString();
    }

    /** Pokretanja, zaustavljanja i reloadi jedinica (PID 1) od {@code since}; bez sesija i korisničkih jedinica. */
    private static List<String> unitEvents(GenericContainer<?> node, String since) throws Exception {
        return on(node, "journalctl _PID=1 --since @" + since + " -o cat --no-pager").lines()
                .filter(l -> l.matches("(Starting|Started|Stopping|Stopped|Reloading|Reloaded|Restarting) .*"))
                .filter(l -> !l.matches(".*([Ss]ession|user@|User Runtime|user-runtime-dir|User Manager|"
                        + "Slice /user|user-0\\.slice|docker-[0-9a-f]+\\.scope|libcontainer).*"))
                .toList();
    }

    private static ProfileDriftService.Status awaitCheck(String name) {
        Job job = jobs.get(drift.startCheck(name, "e2e")).orElseThrow();
        assertTrue(job.await(T), job.snapshot().log());
        return drift.status(name);
    }

    // ---- pomoćno ----

    private static ExecResult exec(String name, String cmd) {
        try (NodeExecutor ex = executors.forNode(name)) {
            return ex.exec(cmd, FULL_RUN);
        }
    }

    private static String ip(GenericContainer<?> c) {
        return c.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    }

    private static String on(GenericContainer<?> c, String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = c.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    /**
     * Stanje Dockera i vatrozida na nodeu (za ispis kad priprema ne uspije): poruka koraka nosi samo zadnje retke
     * skripte, a razlog zbog kojeg jedinica ne krene je u njezinom journalu.
     */
    private static String diagnostics(GenericContainer<?> node) {
        StringBuilder sb = new StringBuilder();
        for (String cmd : List.of("systemctl status docker containerd firewalld --no-pager -l",
                "journalctl -u docker -n 80 --no-pager -o short-monotonic",
                "journalctl -u firewalld -n 40 --no-pager -o short-monotonic",
                "journalctl _PID=1 -n 60 --no-pager -o short-monotonic")) {
            sb.append("$ ").append(cmd).append('\n');
            try {
                Container.ExecResult r = node.execInContainer("sh", "-c", cmd + " 2>&1");
                sb.append(r.getStdout()).append(r.getStderr());
            } catch (IOException | RuntimeException e) {
                sb.append(e).append('\n');
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sb.append(e).append('\n');
            }
        }
        return sb.toString();
    }

    private static String minutes(long startedNanos) {
        long s = Duration.ofNanos(System.nanoTime() - startedNanos).toSeconds();
        return s / 60 + " min " + s % 60 + " s";
    }

    /** Redak za izvještaj (stdout testa): koraci posla, preskočene stavke, trajanje. */
    private static void report(String distro, String line) {
        System.out.println("[" + distro + "] " + line);
    }
}
