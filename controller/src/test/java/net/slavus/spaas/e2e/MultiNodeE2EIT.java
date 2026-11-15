package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupSecrets;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.BackupTargetService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * Više nodeova preko WireGuarda na pravom Dockeru i pravom WireGuardu (modul iz kernela hosta): tri privilegirana
 * dind noda sa sshd-om i {@code wireguard-tools} ({@code src/test/docker/node/Dockerfile.wg}) i
 * {@code restic/rest-server} kao offsite cilj, svi na jednoj docker mreži. Kontroler radi u ovom JVM-u i spaja se na
 * nodeove preko njihovih IP adresa na toj mreži (ista adresa je i WireGuard endpoint edgea).
 *
 * <p>Tok: WireGuard na edgeu i {@code n2} kroz {@link WireguardService#setupNode}, servis s domenom na {@code n2}
 * objavljen samo na wg IP-u, Caddy na edgeu (tls internal) do njega preko {@code wg0}; dodavanje {@code n3} dok petlja
 * zahtjeva ide prema servisu (nijedan ne smije pasti, Review Focus 2); backup servisa na {@code n2} i vraćanje kao
 * kopija na {@code n3}; uklanjanje {@code n3}. Javni ključ, port i sučelje {@code wg0} na edgeu ne mijenjaju se
 * nijednom.
 */
class MultiNodeE2EIT {

    private static final String BASE = "/apps";
    private static final String SVC = "whoami";
    private static final String COPY = SVC + "-restore";
    private static final String DOMAIN = "who.test.local";
    private static final Duration T = Duration.ofMinutes(5);
    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration HANDSHAKE = Duration.ofSeconds(60);
    private static final String REST_IMAGE = "restic/rest-server:0.13.0";
    private static final String ADMIN_REST_USER = "spaas-admin";
    private static final String ADMIN_REST_PASSWORD = "rest-admin-tajna-2e9b7c41";
    /** Vjerodajnice za čitanje: kopija na drugi node nikad ne dobiva administratorske. */
    private static final String READER_REST_USER = "spaas-reader";
    private static final String READER_REST_PASSWORD = "rest-reader-tajna-6a1f0d93";
    private static final String NOTE = "bilješka s n2\n";
    private static final String LOOP_LOG = "/root/loop.log";

    private static final String COMPOSE = """
            services:
              whoami:
                image: traefik/whoami
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, spaas-network]
                volumes:
                  - ./_data/web:/data
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "0.5", memory: 128M}
            networks:
              internal: {}
              spaas-network:
                external: true
            """;

    /** Petlja zahtjeva prema servisu kroz Caddy na edgeu: jedan redak HTTP koda po zahtjevu, do {@code loop.stop}. */
    private static final String LOOP = """
            #!/bin/sh
            : > %1$s
            while [ ! -f /root/loop.stop ]; do
                code=$(curl -sk --max-time 5 -o /dev/null -w '%%{http_code}' --resolve %2$s:443:127.0.0.1 \\
                    https://%2$s/ || true)
                echo "$code" >> %1$s
                sleep 0.2
            done
            touch /root/loop.done
            """.formatted(LOOP_LOG, DOMAIN);

    @TempDir static Path tmp;
    private static Network network;
    private static GenericContainer<?> rest;
    private static GenericContainer<?> edge;
    private static GenericContainer<?> n2;
    private static GenericContainer<?> n3;
    private static String restUrl;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static JobService jobs;
    private static ChangeService changes;
    private static WireguardService wg;
    private static NodeService nodes;
    private static BackupInstaller installer;
    private static BackupStatusService status;
    private static RestoreService restore;
    private static BackupTargetService targets;
    private static final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(Files.isDirectory(Path.of("/sys/module/wireguard")),
                "host nema učitan WireGuard modul (/sys/module/wireguard)");
        Path keys = tmp.resolve("keys");
        Path state = tmp.resolve("state");
        Files.createDirectories(keys);
        var sshKey = SshKeys.generateEd25519();
        SshKeys.save(keys.resolve("id_ed25519"), sshKey);

        network = Network.newNetwork();
        rest = new GenericContainer<>(REST_IMAGE)
                .withNetwork(network)
                .withExposedPorts(8000)
                .withCreateContainerCmdModifier(c -> c.withEntrypoint("sh", "-c",
                        "touch \"$PASSWORD_FILE\" && create_user " + restUser("gateway") + " " + restPassword("gateway")
                                + " && create_user " + restUser("n2") + " " + restPassword("n2")
                                + " && create_user " + restUser("n3") + " " + restPassword("n3")
                                + " && create_user " + ADMIN_REST_USER + " " + ADMIN_REST_PASSWORD
                                + " && create_user " + READER_REST_USER + " " + READER_REST_PASSWORD
                                + " && exec /entrypoint.sh"))
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));
        var image = new ImageFromDockerfile("spaas-e2e-wg-node", false)
                .withFileFromPath(".", Path.of("src/test/docker/node"))
                .withDockerfilePath("Dockerfile.wg");
        String authorized = SshKeys.publicOpenSsh(sshKey);
        edge = wgNode(image, authorized);
        n2 = wgNode(image, authorized);
        n3 = wgNode(image, authorized);
        Startables.deepStart(rest, edge, n2, n3).join();
        // kontejneri unutar dinda ne vide DNS vanjske docker mreže, pa cilj ide preko IP adrese
        restUrl = "rest:http://" + ip(rest) + ":8000/";
        loadNodeImage();

        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String repo = bare.toUri().toString();
        var out = new ByteArrayOutputStream();
        // adresa edgea je i WireGuard endpoint za ostale nodeove, pa je to IP na zajedničkoj mreži (ne mapirani port)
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
        BackupInstallErrors installErrors = new BackupInstallErrors(db);
        installer = new BackupInstaller(git, executors, crypto, identity, installErrors);
        ServiceBusy busy = new ServiceBusy();
        changes = new ChangeService(git, executors, audit, crypto, identity, new ServiceDeployer(),
                new CaddyApplier(), new ApplyState(db), installer, busy);
        status = new BackupStatusService(git, executors, db, installErrors, jobs);
        restore = new RestoreService(git, executors, jobs, changes, status, busy, new NodeOps(), crypto, identity,
                new ServiceDeployer());
        targets = new BackupTargetService(git, audit, new BackupSecrets(git, crypto), identity);
        wg = new WireguardService(git, executors, audit);
        nodes = nodeService(audit);
    }

    @AfterAll
    static void stop() {
        List<RuntimeException> errors = new ArrayList<>();
        for (GenericContainer<?> c : new GenericContainer<?>[] {n3, n2, edge, rest}) {
            try {
                if (c != null) c.stop();
            } catch (RuntimeException e) {
                errors.add(e);
            }
        }
        if (network != null) network.close();
        if (!errors.isEmpty()) throw errors.get(0);
    }

    @Test
    void serviceOnSecondNodeThroughWireguard() throws Exception {
        // 1. edge i n2: WireGuard kroz kontroler, handshake unutar 60 s
        addNode("n2", n2);
        targets.putTarget(new ClusterConfig.BackupTarget(null, restUrl, null, false), "e2e");
        targets.putAdminCredentials(Map.of("RESTIC_REST_USERNAME", ADMIN_REST_USER,
                "RESTIC_REST_PASSWORD", ADMIN_REST_PASSWORD), "e2e");
        targets.putReaderCredentials(Map.of("RESTIC_REST_USERNAME", READER_REST_USER,
                "RESTIC_REST_PASSWORD", READER_REST_PASSWORD), "e2e");
        putNodeCredentials("gateway");
        putNodeCredentials("n2");
        installer.installAll();
        assertEquals(Map.of(), installer.errors());

        assertEquals("10.10.0.1", wg.setupNode("gateway", null, "e2e"));
        assertEquals("10.10.0.2", wg.setupNode("n2", null, "e2e"));
        awaitHandshake("n2");
        EdgeWg initial = edgeWg();
        git.fetchAndFastForward();
        assertEquals(initial.publicKey(), readGit(RepoPaths.wgPeer("gateway")).strip());
        assertEquals(on(n2, "wg show wg0 public-key").strip(), readGit(RepoPaths.wgPeer("n2")).strip());
        assertEquals("51820", initial.listenPort());
        for (GenericContainer<?> c : List.of(edge, n2)) {
            assertEquals("600", on(c, "stat -c %a /etc/wireguard/wg0.key").strip());
            assertFalse(on(c, "cat /etc/wireguard/wg0.conf").contains("PrivateKey"), "privatni ključ u wg0.conf");
        }
        // ponovno postavljanje i sinkronizacija edgea su syncconf: ništa se ne mijenja
        assertEquals("10.10.0.2", wg.setupNode("n2", null, "e2e"));
        wg.syncEdge();
        assertEquals(initial, edgeWg());
        assertEquals(Set.of(peer("n2")), edgePeers());

        // 2. servis s domenom na n2; Caddy na edgeu ide do njega preko wg0
        startCaddy();
        ChangeResult saved = save();
        assertNull(saved.applyError(), saved.applyError());
        assertTrue(saved.applied());
        git.fetchAndFastForward();
        ServiceSpec spec = ClusterState.load(git).services().get(SVC);
        assertEquals(18000, spec.hostPort());
        String caddyfile = readGit(RepoPaths.caddyfile());
        assertTrue(caddyfile.contains("reverse_proxy 10.10.0.2:18000"), caddyfile);
        String body = httpsOnEdge();
        String hostname = on(n2, "docker inspect -f '{{.Config.Hostname}}' whoami-whoami-1").strip();
        assertTrue(body.contains("Hostname: " + hostname), "odgovor nije s n2 (" + hostname + "): " + body);

        // 3. izloženi kontejner na n2 objavljen je samo na wg IP-u
        assertEquals("80/tcp -> 10.10.0.2:18000", on(n2, "docker port whoami-whoami-1").strip());
        assertTrue(on(n2, "cat " + BASE + "/" + SVC + "/compose.yml").contains("10.10.0.2:18000:80"));
        assertNotEquals(0, edge.execInContainer("curl", "-s", "--max-time", "3", "http://" + ip(n2) + ":18000/")
                .getExitCode(), "servis na n2 je dostupan i mimo WireGuarda");

        // 4. dodavanje n3 dok petlja zahtjeva ide prema servisu na n2: nijedan zahtjev ne pada
        startLoop();
        addNode("n3", n3);
        assertEquals("10.10.0.3", wg.setupNode("n3", null, "e2e"));
        awaitHandshake("n3");
        List<String> codes = stopLoop();
        assertEquals(initial, edgeWg());
        assertEquals(Set.of(peer("n2"), peer("n3")), edgePeers());
        assertTrue(wg.handshakeAge("n2").isPresent());

        // 6. backup servisa na n2 i vraćanje kao kopija na n3 (restic na n3, objava na wg IP-u n3)
        putNodeCredentials("n3");
        installer.installAll();
        assertEquals(Map.of(), installer.errors());
        on(n2, "printf '" + NOTE + "' > " + BASE + "/" + SVC + "/_data/web/note.txt");
        Job.Snapshot backup = awaitJob(status.run(SVC, "e2e"));
        assertEquals(Job.OK, backup.status(), backup.log());
        String snap = on(n2, "cd /backups/" + SVC + " && ls -1d 2*T*Z").strip();
        assertTrue(snap.matches("\\d{8}T\\d{6}Z"), snap);
        Job.Snapshot copied = awaitJob(restore.start(SVC, snap, RestorePlan.ALL, RestorePlan.COPY, "n3", null,
                "e2e"));
        assertEquals(Job.OK, copied.status(), copied.log());
        assertFalse(copied.log().contains(ADMIN_REST_PASSWORD), "administratorska lozinka u logu posla");
        git.fetchAndFastForward();
        ServiceSpec copySpec = ClusterState.load(git).services().get(COPY);
        assertNotNull(copySpec);
        assertEquals("n3", copySpec.node());
        assertNull(copySpec.domain());
        assertEquals(18000, copySpec.hostPort());
        assertEquals("true", on(n3, "docker inspect -f '{{.State.Running}}' " + COPY + "-whoami-1").strip());
        assertEquals("80/tcp -> 10.10.0.3:18000", on(n3, "docker port " + COPY + "-whoami-1").strip());
        assertEquals(NOTE, on(n3, "cat " + BASE + "/" + COPY + "/_data/web/note.txt"));
        String copyHostname = on(n3, "docker inspect -f '{{.Config.Hostname}}' " + COPY + "-whoami-1").strip();
        assertTrue(on(edge, "curl -s --max-time 5 http://10.10.0.3:18000/").contains("Hostname: " + copyHostname));
        assertEquals("", on(n2, "docker ps -aq --filter label=com.docker.compose.project=" + COPY).strip(),
                "kopija je nastala na n2");
        assertEquals(initial, edgeWg());

        // 5. uklanjanje n3 (nakon brisanja kopije, jer node sa servisom se ne uklanja): peer nestaje, n2 radi
        deleteCopy();
        startLoop();
        NodeService.RemoveResult removed = nodes.remove("n3", "e2e");
        assertNull(removed.warning(), removed.warning());
        Thread.sleep(2000);
        codes.addAll(stopLoop());
        assertEquals(Set.of(peer("n2")), edgePeers());
        assertFalse(edgePeers().contains(on(n3, "wg show wg0 public-key").strip()));
        assertEquals(initial, edgeWg());
        assertTrue(httpsOnEdge().contains("Hostname: " + hostname));

        assertTrue(codes.stream().allMatch("200"::equals), "zahtjevi su pali: " + codes);
        // sučelje edgea podignuto je jednom (enable --now), poslije samo syncconf
        assertEquals("1", on(edge, "grep -c -- '--now' /var/log/systemctl-shim.log").strip(),
                on(edge, "cat /var/log/systemctl-shim.log"));
    }

    // ---- koraci ----

    private static GenericContainer<?> wgNode(ImageFromDockerfile image, String authorized) {
        return new GenericContainer<>(image)
                .withNetwork(network)
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", authorized)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
    }

    /** NodeService ima injekciju kroz polja (CDI); ovdje se polja postavljaju izravno. */
    private static NodeService nodeService(Audit audit) throws ReflectiveOperationException {
        NodeService s = new NodeService();
        Map<String, Object> fields = Map.of("git", git, "executors", executors, "audit", audit, "wireguard", wg,
                "nodeOps", new net.slavus.spaas.node.NodeOps(), "removedListeners", java.util.List.of());
        for (var e : fields.entrySet()) {
            var f = NodeService.class.getDeclaredField(e.getKey());
            f.setAccessible(true);
            f.set(s, e.getValue());
        }
        return s;
    }

    /** Dodavanje već pripremljenog noda (mode existing) kroz NodeService, s otiskom host ključa s mreže. */
    private static void addNode(String name, GenericContainer<?> c) {
        String address = ip(c);
        String hostKey = SshNodeExecutor.fingerprint(SshNodeExecutor.probeHostPublicKey(address, 22));
        nodes.add(new AddNodeRequest(name, address, 22, "root", hostKey, BASE, null), "e2e");
    }

    private static void putNodeCredentials(String node) {
        targets.putNodeCredentials(node, Map.of("RESTIC_REST_USERNAME", restUser(node),
                "RESTIC_REST_PASSWORD", restPassword(node)), "e2e");
    }

    private static String restUser(String node) {
        return "node-" + node;
    }

    private static String restPassword(String node) {
        return "rest-" + node + "-tajna-7d3a";
    }

    /** {@code spaas/node} u svaki dind node kroz docker save/load (kao {@link BackupE2EIT}). */
    private static void loadNodeImage() throws Exception {
        if (host(60, "docker", "image", "inspect", SpaasImages.node()) != 0) {
            assertEquals(0, host(600, "docker", "build", "--network", "host", "-t", SpaasImages.node(),
                    Path.of("../images/node").toString()), "build " + SpaasImages.node());
        }
        Path tar = tmp.resolve("spaas-node.tar");
        assertEquals(0, host(300, "docker", "save", "-o", tar.toString(), SpaasImages.node()));
        for (GenericContainer<?> c : List.of(edge, n2, n3)) {
            c.copyFileToContainer(MountableFile.forHostPath(tar), "/root/spaas-node.tar");
            on(c, "docker load -q -i /root/spaas-node.tar && rm -f /root/spaas-node.tar");
        }
        Files.delete(tar);
    }

    private static int host(int timeoutSec, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }

    /** Caddy na edge nodeu kao u {@link SingleNodeE2EIT} (ChangeService ga reloada nakon svake primjene). */
    private static void startCaddy() throws Exception {
        String compose = Files.readString(Path.of("../deploy/gateway/caddy/compose.yml"));
        String dir = BASE + "/caddy";
        try (NodeExecutor ex = executors.forNode("gateway")) {
            exec(ex, "docker pull -q caddy:2.10 && docker tag caddy:2.10 " + net.slavus.spaas.SpaasImages.caddy());
            exec(ex, "mkdir -p " + dir + "/conf " + dir + "/_data/data " + dir + "/_data/config");
            ex.write(dir + "/compose.yml", compose.getBytes(StandardCharsets.UTF_8), "0644");
            ex.write(dir + "/.env", new byte[0], "0600");
            ex.write(dir + "/conf/Caddyfile", git.read(RepoPaths.caddyfile()).orElseThrow(), "0644");
            exec(ex, "docker network create spaas-network");
            exec(ex, "docker compose -f " + dir + "/compose.yml up -d --wait");
        }
    }

    private static ChangeResult save() {
        git.fetchAndFastForward();
        ServiceSpec spec = new ServiceSpec(SVC, "n2", null, DOMAIN, new ServiceSpec.Expose(SVC, 80), null,
                new ServiceSpec.Backup("online", null, null, null, null, null), null);
        return changes.save(new ChangeRequest(SVC, COMPOSE.getBytes(StandardCharsets.UTF_8), spec,
                List.of(new EnvEntry("WHOAMI_NAME", "n2", false)), SVC + ": prvi deploy", true, git.head(), "e2e",
                true));
    }

    /**
     * Brisanje kopije: spaas još nema brisanje servisa, pa ga test radi kao admin ručno (commit koji briše
     * {@code services/<kopija>/} i restic lozinku, pa {@code docker compose down} na nodeu).
     */
    private static void deleteCopy() throws Exception {
        git.fetchAndFastForward();
        Set<String> deletes = new LinkedHashSet<>();
        for (String f : git.list(RepoPaths.serviceDir(COPY))) {
            deletes.add(RepoPaths.serviceDir(COPY) + "/" + f);
        }
        if (git.read(RepoPaths.resticPassword(COPY)).isPresent()) {
            deletes.add(RepoPaths.resticPassword(COPY));
        }
        git.commit(Map.of(), deletes, COPY + ": obrisan", "e2e");
        git.push();
        on(n3, "cd " + BASE + "/" + COPY + " && docker compose down");
        assertFalse(ClusterState.load(git).services().containsKey(COPY));
    }

    /** Čeka handshake noda s edgeom (starost iz {@code wg show} na edgeu kroz WireguardService). */
    private static void awaitHandshake(String node) throws Exception {
        long deadline = System.nanoTime() + HANDSHAKE.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<Duration> age = wg.handshakeAge(node);
            if (age.isPresent() && age.get().compareTo(HANDSHAKE) < 0) {
                return;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("nema handshakea " + node + " s edgeom unutar 60 s: " + on(edge, "wg show wg0"));
    }

    /** Javni ključ, port i indeks sučelja wg0 na edgeu; indeks se mijenja kad se sučelje ponovno stvori. */
    private record EdgeWg(String publicKey, String listenPort, String ifindex) {}

    private static EdgeWg edgeWg() throws Exception {
        return new EdgeWg(on(edge, "wg show wg0 public-key").strip(), on(edge, "wg show wg0 listen-port").strip(),
                on(edge, "cat /sys/class/net/wg0/ifindex").strip());
    }

    private static Set<String> edgePeers() throws Exception {
        Set<String> out = new LinkedHashSet<>();
        for (String l : on(edge, "wg show wg0 peers").split("\n")) {
            if (!l.isBlank()) out.add(l.strip());
        }
        return out;
    }

    private static String peer(String node) {
        return readGit(RepoPaths.wgPeer(node)).strip();
    }

    private static void startLoop() throws Exception {
        edge.copyFileToContainer(Transferable.of(LOOP), "/root/loop.sh");
        on(edge, "rm -f /root/loop.stop /root/loop.done && (nohup sh /root/loop.sh >/dev/null 2>&1 &)");
        awaitLoopCount(5);
    }

    /** Pušta još nekoliko zahtjeva, zaustavlja petlju i vraća HTTP kodove svih zahtjeva. */
    private static List<String> stopLoop() throws Exception {
        awaitLoopCount(loopCodes().size() + 5);
        on(edge, "touch /root/loop.stop");
        for (int i = 0; i < 60 && edge.execInContainer("test", "-f", "/root/loop.done").getExitCode() != 0; i++) {
            Thread.sleep(500);
        }
        List<String> codes = loopCodes();
        assertTrue(codes.size() >= 10, "premalo zahtjeva u petlji: " + codes);
        return codes;
    }

    private static void awaitLoopCount(int n) throws Exception {
        for (int i = 0; i < 120 && loopCodes().size() < n; i++) {
            Thread.sleep(500);
        }
        assertTrue(loopCodes().size() >= n, "petlja zahtjeva ne napreduje: " + loopCodes());
    }

    private static List<String> loopCodes() throws Exception {
        List<String> out = new ArrayList<>();
        for (String l : on(edge, "cat " + LOOP_LOG + " 2>/dev/null; true").split("\n")) {
            if (!l.isBlank()) out.add(l.strip());
        }
        return out;
    }

    /** Tijelo HTTPS odgovora servisa kroz Caddy na edgeu (127.0.0.1:443); čeka dok odgovor nije 200. */
    private static String httpsOnEdge() throws Exception {
        String cmd = "curl -sk --max-time 10 -w '\\n%{http_code}' --resolve " + DOMAIN + ":443:127.0.0.1 https://"
                + DOMAIN + "/";
        String last = "";
        for (int i = 0; i < 30; i++) {
            Container.ExecResult r = edge.execInContainer("sh", "-c", cmd);
            last = r.getStdout() + r.getStderr();
            int nl = r.getStdout().lastIndexOf('\n');
            if (nl >= 0 && r.getStdout().substring(nl + 1).equals("200")) {
                return r.getStdout().substring(0, nl);
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("https://" + DOMAIN + "/ nije vratio 200: " + last);
    }

    private static Job.Snapshot awaitJob(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(JOB_TIMEOUT), "posao nije završio: " + job.snapshot().log());
        return job.snapshot();
    }

    private static String readGit(String path) {
        return new String(git.read(path).orElseThrow(() -> new AssertionError("nema u gitu: " + path)),
                StandardCharsets.UTF_8);
    }

    private static String ip(GenericContainer<?> c) {
        return c.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    }

    private static String on(GenericContainer<?> c, String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = c.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    private static void exec(NodeExecutor ex, String cmd) {
        ExecResult r = ex.exec(cmd, T);
        assertTrue(r.ok(), cmd + ": " + r.stdout() + r.stderr());
    }
}
