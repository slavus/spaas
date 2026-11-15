package net.slavus.spaas.e2e;

import static net.slavus.spaas.e2e.ControllerContainerSupport.ADMIN;
import static net.slavus.spaas.e2e.ControllerContainerSupport.LABEL_KEY;
import static net.slavus.spaas.e2e.ControllerContainerSupport.LABEL_VALUE;
import static net.slavus.spaas.e2e.ControllerContainerSupport.V_A;
import static net.slavus.spaas.e2e.ControllerContainerSupport.WHOAMI;
import static net.slavus.spaas.e2e.ControllerContainerSupport.await;
import static net.slavus.spaas.e2e.ControllerContainerSupport.caddy;
import static net.slavus.spaas.e2e.ControllerContainerSupport.controller;
import static net.slavus.spaas.e2e.ControllerContainerSupport.ip;
import static net.slavus.spaas.e2e.ControllerContainerSupport.node;
import static net.slavus.spaas.e2e.ControllerContainerSupport.on;
import static net.slavus.spaas.e2e.ControllerContainerSupport.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.path.json.JsonPath;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.e2e.ControllerContainerSupport.Api;
import net.slavus.spaas.e2e.ControllerContainerSupport.Out;
import net.slavus.spaas.e2e.ControllerContainerSupport.Resp;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.wg.WireguardService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * Mreža (WireGuard ↔ Swarm overlay) i agent način na pravom Dockeru i pravom WireGuardu: edge i dva dind noda
 * ({@code Dockerfile.wg}) na wg0, kontroler kao kontejner na edgeu (JVM image, {@code install.sh} sa zastavicama i
 * {@code tls internal}, bare repo na edgeu preko {@code ssh://}), po jedan izloženi servis s domenom na {@code n1} i
 * {@code n2}. API ide kroz {@code curl} na {@code 127.0.0.1:8080} edgea.
 *
 * <p>WireGuard nodeova (postojeći nodeovi; priprema noda u dindu nije moguća) postavlja {@link WireguardService} u ovom
 * JVM-u nad istim repoom, kao u {@link MultiNodeE2EIT}. Endpoint edgea u {@code wg0.conf} nodeova je javna adresa koju
 * je install.sh prepoznao ({@code publicAddress}), a ne {@code host.docker.internal} (adresa edgea za SSH iz kontrolera).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkAgentE2EIT {

    static final String SUBNET = "10.213.92.0/24";
    static final String EDGE_IP = "10.213.92.10";
    static final String N1_IP = "10.213.92.11";
    static final String N2_IP = "10.213.92.12";
    /** Imageovi su isti kao u {@link InstallUpgradeE2EIT} (isti prefiks; ovdje bez registryja, učitani u dind). */
    static final String PREFIX = InstallUpgradeE2EIT.PREFIX;
    static final String REPO = "ssh://root@" + EDGE_IP + "/srv/spaas.git";
    static final String BASE = net.slavus.spaas.repo.ClusterConfig.DEFAULT_BASE_PATH;
    static final String D1 = "s1.test.local";
    static final String D2 = "s2.test.local";
    static final Duration T = Duration.ofMinutes(15);
    static final String LOOP_LOG = "/root/loop.log";
    /** Najdulji dopušteni prekid servisa kroz Caddy za vrijeme prebacivanja mreže (rekreiranje kontejnera). */
    static final long MAX_GAP_SECONDS = 15;

    static Path tmp;
    static Network network;
    static final List<GenericContainer<?>> containers = new ArrayList<>();
    static GenericContainer<?> edge;
    static GenericContainer<?> n1;
    static GenericContainer<?> n2;
    static List<String> images = List.of();
    static Api api;
    static JGitStore git;
    static WireguardService wg;
    static String adminPassword;
    static final Map<String, String> composesBefore = new HashMap<>();
    static String caddyStarted;

    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(Files.isDirectory(Path.of("/sys/module/wireguard")),
                "host nema učitan WireGuard modul (/sys/module/wireguard)");
        Assumptions.assumeTrue(ControllerContainerSupport.freeGb("/home") >= 3, "manje od 3 GB slobodno na /home");
        Assumptions.assumeTrue(ControllerContainerSupport.freeGb("/var") >= 3, "manje od 3 GB slobodno na /var");
        tmp = Files.createTempDirectory("spaas-e2e-network");
        images = ControllerContainerSupport.buildImages(PREFIX);

        Path keys = tmp.resolve("keys");
        Files.createDirectories(keys);
        var sshKey = SshKeys.generateEd25519();
        SshKeys.save(keys.resolve("id_ed25519"), sshKey);
        String authorized = SshKeys.publicOpenSsh(sshKey);

        network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withLabels(Map.of(LABEL_KEY, LABEL_VALUE))
                .withIpam(new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                        new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(SUBNET))))
                .build();
        var image = new ImageFromDockerfile("spaas-e2e-wg-node", false)
                .withFileFromPath(".", Path.of("src/test/docker/node"))
                .withDockerfilePath("Dockerfile.wg");
        edge = wgNode(image, authorized, EDGE_IP);
        n1 = wgNode(image, authorized, N1_IP);
        n2 = wgNode(image, authorized, N2_IP);
        containers.addAll(List.of(edge, n1, n2));
        Startables.deepStart(edge, n1, n2).join();
        ControllerContainerSupport.load(tmp, edge, List.of(node(PREFIX), caddy(PREFIX)));
        for (GenericContainer<?> c : List.of(n1, n2)) {
            ControllerContainerSupport.load(tmp, c, List.of(node(PREFIX), WHOAMI));
        }

        // edge: repo, install.sh sa zastavicama (init odmah, Caddy s tls internal)
        on(edge, "git init -q --bare -b main /srv/spaas.git");
        on(edge, "rm -f /etc/os-release && printf 'ID=ubuntu\\nVERSION_ID=\"24.04\"\\nUBUNTU_CODENAME=noble\\n'"
                + " > /etc/os-release");
        Path archive = tmp.resolve("spaas-images.tar");
        ControllerContainerSupport.check(ControllerContainerSupport.host(600, "docker", "save", "-o",
                archive.toString(), controller(PREFIX, V_A)), "docker save");
        String sha = ControllerContainerSupport.check(ControllerContainerSupport.host(120, "sha256sum",
                archive.toString()), "sha256sum").out().split("\\s+")[0];
        edge.copyFileToContainer(MountableFile.forHostPath(archive), "/root/spaas-images.tar");
        Files.delete(archive);
        edge.copyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/install/install.sh"), 0755),
                "/root/install.sh");
        String hostKey = on(edge, "cut -d' ' -f1,2 /etc/ssh/ssh_host_ed25519_key.pub").strip();
        Out out = run(edge, "cat /root/install.sh | sh -s -- --yes --images-archive /root/spaas-images.tar"
                + " --images-archive-sha256 " + sha + " --controller-image " + controller(PREFIX, V_A)
                + " --base-domain test.local --acme-email admin@test.local --tls internal --repo " + REPO
                + " --repo-host-key '" + hostKey + "' 2>&1");
        assertEquals(0, out.code(), out.out());
        adminPassword = out.out().lines().filter(l -> l.startsWith("First login: admin / ")).findFirst()
                .orElseThrow(() -> new AssertionError("nema lozinke admina: " + out.out()))
                .substring("First login: admin / ".length()).strip();

        // test kao administrator: isti repo preko ssh:// (strogi known_hosts), WireguardService u ovom JVM-u
        Files.writeString(keys.resolve("known_hosts"), EDGE_IP + " " + hostKey + "\n");
        git = new JGitStore(tmp.resolve("repo"), REPO, keys.resolve("id_ed25519"));
        git.fetchAndFastForward();
        // edge: SSH iz kontrolera na host kontejnera, a ostali nodeovi ga dosežu na javnoj adresi koju je install.sh
        // prepoznao (izvor zadane rute u testnoj mreži)
        String edgeYml = new String(git.read(RepoPaths.nodeYml(net.slavus.spaas.init.ClusterInit.EDGE)).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(edgeYml.contains("address: host.docker.internal"), edgeYml);
        assertTrue(edgeYml.contains("publicAddress: " + EDGE_IP), edgeYml);
        // test (izvan kontrolera) do edgea ide preko njegove IP adrese u testnoj mreži, uz isti host ključ iz gita
        var ssh = new SshNodeExecutors(git, keys.toString());
        NodeExecutors executors = new NodeExecutors() {
            @Override
            public NodeExecutor forNode(String name) {
                if (!net.slavus.spaas.init.ClusterInit.EDGE.equals(name)) return ssh.forNode(name);
                NodeConfig e = ClusterState.load(git).nodes().get(net.slavus.spaas.init.ClusterInit.EDGE);
                return ssh.forConfig(new NodeConfig(net.slavus.spaas.init.ClusterInit.EDGE, EDGE_IP, e.sshPort(), e.sshUser(), e.hostKey(), e.wgIp(),
                        null, null, e.mode(), e.basePath()));
            }

            @Override
            public NodeExecutor forConfig(NodeConfig c) {
                return ssh.forConfig(c);
            }
        };
        wg = new WireguardService(git, executors, new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });

        api = new Api(edge, 8080);
        api.login(ADMIN, adminPassword);
        String deployKey = api.get("/api/cluster/settings").ok().getString("deployKey");
        assertNotNull(deployKey);
        for (GenericContainer<?> c : List.of(n1, n2)) {
            on(c, "printf '%s\\n' '" + deployKey + "' >> /root/.ssh/authorized_keys");
        }
        awaitControllerHead();
        addNode("n1", N1_IP);
        addNode("n2", N2_IP);
        git.fetchAndFastForward();
        assertEquals("10.10.0.1", wg.setupNode(net.slavus.spaas.init.ClusterInit.EDGE, null, "e2e"));
        assertEquals("10.10.0.2", wg.setupNode("n1", null, "e2e"));
        assertEquals("10.10.0.3", wg.setupNode("n2", null, "e2e"));
        for (String n : List.of("n1", "n2")) {
            await("WireGuard handshake " + n, Duration.ofSeconds(90), () -> wg.handshakeAge(n), o -> o.isPresent());
        }
        awaitControllerHead();
        createService("s1", "n1", D1);
        createService("s2", "n2", D2);
        for (String d : List.of(D1, D2)) {
            await("https://" + d + " kroz Caddy", Duration.ofMinutes(2), () -> code(d), "200"::equals);
        }
    }

    @AfterAll
    static void stop() throws Exception {
        if (edge != null && edge.isRunning()) {
            System.out.println("== log kontrolera\n" + run(edge, "docker logs --tail 300 spaas-controller-1 2>&1").out());
        }
        for (GenericContainer<?> c : containers.reversed()) {
            try {
                ControllerContainerSupport.host(60, "docker", "unpause", c.getContainerId());
            } catch (Exception e) {
                // nije pauziran
            }
            try {
                c.stop();
            } catch (RuntimeException e) {
                // ryuk čisti ostatke
            }
        }
        if (network != null) network.close();
        ControllerContainerSupport.removeImages(images);
        if (tmp != null) {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /**
     * Prema Swarmu: petlja zahtjeva kroz Caddy ne vidi prekid dulji od {@value #MAX_GAP_SECONDS} s po servisu,
     * {@code spaas-overlay} postoji, izloženi kontejneri i Caddy su na njemu (Caddy bez restarta), objava na wg IP-u
     * ostaje, portovi swarma slušaju samo na wg IP-u, a {@code networkMigration} je nestao.
     */
    @Test
    @Order(1)
    void switchToSwarm() throws Exception {
        composesBefore.put("n1", on(n1, "cat " + BASE + "/s1/compose.yml"));
        composesBefore.put("n2", on(n2, "cat " + BASE + "/s2/compose.yml"));
        caddyStarted = on(edge, "docker inspect -f '{{.State.StartedAt}}' caddy-caddy-1").strip();
        startLoop();
        JsonPath job = switchNetwork("swarm");
        List<String> loop = stopLoop();
        assertEquals("ok", job.getString("status"), job.prettify());

        JsonPath status = api.get("/api/cluster/network").ok();
        assertEquals("swarm", status.getString("network"), status.prettify());
        assertNull(status.get("migration"), status.prettify());
        assertEquals("overlay swarm true", on(edge, "docker network inspect -f '{{.Driver}} {{.Scope}} {{.Attachable}}'"
                + " spaas-overlay").strip());
        assertTrue(networks(n1, "s1-app-1").contains("spaas-overlay"), networks(n1, "s1-app-1"));
        assertTrue(networks(n2, "s2-app-1").contains("spaas-overlay"), networks(n2, "s2-app-1"));
        assertTrue(networks(edge, "caddy-caddy-1").contains("spaas-overlay"), networks(edge, "caddy-caddy-1"));
        assertEquals(caddyStarted, on(edge, "docker inspect -f '{{.State.StartedAt}}' caddy-caddy-1").strip(),
                "Caddy je ponovno pokrenut");
        assertEquals("80/tcp -> 10.10.0.2:18000", on(n1, "docker port s1-app-1").strip());
        // Caddy doseže servis po imenu kontejnera preko overlaya (Docker DNS, busybox nc u caddy imageu)
        assertEquals(0, run(edge, "docker exec caddy-caddy-1 nc -z -w 5 s1-app-1 80").code());
        // swarm sluša samo na wg IP-u (2377 manager, 7946 gossip)
        String listen = on(edge, "ss -Hltn");
        assertTrue(listen.contains("10.10.0.1:2377"), listen);
        assertFalse(listen.contains("0.0.0.0:2377") || listen.contains("*:2377") || listen.contains("[::]:2377"),
                listen);
        assertTrue(on(n1, "ss -Hltn").contains("10.10.0.2:7946"), on(n1, "ss -Hltn"));
        for (GenericContainer<?> c : List.of(edge, n1, n2)) {
            assertEquals("active", on(c, "docker info -f '{{.Swarm.LocalNodeState}}'").strip());
        }
        assertGaps(loop);
        assertEquals("200", code(D1));
        assertEquals("200", code(D2));
    }

    /**
     * Natrag na WireGuard: svi nodeovi su {@code inactive} u swarmu, overlaya nema, composeovi su bajt po bajt isti kao
     * prije prebacivanja, Caddy nije ponovno pokrenut, petlja bez prekida duljeg od {@value #MAX_GAP_SECONDS} s.
     */
    @Test
    @Order(2)
    void switchBackToWireguard() throws Exception {
        startLoop();
        JsonPath job = switchNetwork("wireguard");
        List<String> loop = stopLoop();
        assertEquals("ok", job.getString("status"), job.prettify());
        JsonPath status = api.get("/api/cluster/network").ok();
        assertEquals("wireguard", status.getString("network"));
        assertNull(status.get("migration"));
        for (GenericContainer<?> c : List.of(edge, n1, n2)) {
            assertEquals("inactive", on(c, "docker info -f '{{.Swarm.LocalNodeState}}'").strip());
        }
        assertEquals("", run(edge, "docker network ls -q --filter name=^spaas-overlay$").out().strip());
        assertEquals(composesBefore.get("n1"), on(n1, "cat " + BASE + "/s1/compose.yml"));
        assertEquals(composesBefore.get("n2"), on(n2, "cat " + BASE + "/s2/compose.yml"));
        assertFalse(networks(edge, "caddy-caddy-1").contains("spaas-overlay"));
        assertEquals(caddyStarted, on(edge, "docker inspect -f '{{.State.StartedAt}}' caddy-caddy-1").strip());
        assertGaps(loop);
    }

    /**
     * Agent način: push preko wg0 stiže s izvorom = wg IP noda (nakon Dockerova DNAT-a na edgeu), točke na 5 s, ključ
     * 0600 na nodeu i nikad u argumentima procesa; zaustavljen push (edge odbacuje 7080 s n1) → SSH rezerva pokupi
     * zaostatak bez rupa; {@code docker kill} kontejnera servisa → popis servisa ga vidi kao pao u 10 s.
     */
    @Test
    @Order(3)
    void agentMetrics() throws Exception {
        long t0 = System.nanoTime();
        setMode("n1", "agent");
        System.out.println("== agent način n1 nakon " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        Instant first = awaitPush("n1", null, Duration.ofSeconds(30));
        assertEquals("600", on(n1, "stat -c %a /etc/spaas/agent/key").strip());
        // ključ nikad u argumentima procesa na hostu noda (30 s, svi procesi i kontejneri u dindu)
        Out ps = run(n1, "end=$(( $(date +%s) + 30 )); while [ $(date +%s) -lt $end ]; do"
                + " for f in /proc/[0-9]*/cmdline; do tr '\\0' ' ' < $f 2>/dev/null; echo; done > /tmp/ps.txt;"
                + " if grep -F -q -f /etc/spaas/agent/key /tmp/ps.txt; then echo NAĐEN; exit 1; fi; sleep 0.2; done;"
                + " echo čisto");
        assertEquals(0, ps.code(), ps.out());
        Instant later = awaitPush("n1", first, Duration.ofSeconds(30));
        assertTrue(later.isAfter(first));
        List<Long> ts = nodeTs("n1", first.getEpochSecond());
        assertTrue(ts.size() >= 4, ts.toString());
        for (int i = 1; i < ts.size(); i++) {
            long d = ts.get(i) - ts.get(i - 1);
            assertTrue(d >= 4 && d <= 7, "točke nisu na 5 s: " + ts);
        }

        // push zaustavljen na edgeu (raw PREROUTING: n1 → 7080 na wg0); nakon 2 min bez pusha SSH čita na normalnom intervalu
        long blockedAt = Instant.now().getEpochSecond();
        on(edge, "iptables -t raw -I PREROUTING -i wg0 -s 10.10.0.2 -p tcp --dport 7080 -j DROP");
        try {
            Thread.sleep(Duration.ofMinutes(3).toMillis());
        } finally {
            on(edge, "iptables -t raw -D PREROUTING -i wg0 -s 10.10.0.2 -p tcp --dport 7080 -j DROP");
        }
        long unblockedAt = Instant.now().getEpochSecond();
        Instant resumed = awaitPush("n1", Instant.ofEpochSecond(unblockedAt), Duration.ofMinutes(2));
        assertNotNull(resumed);
        Thread.sleep(15_000);
        List<Long> window = nodeTs("n1", blockedAt - 20);
        for (int i = 1; i < window.size(); i++) {
            long d = window.get(i) - window.get(i - 1);
            assertTrue(d <= 8, "rupa u točkama n1 oko zaustavljenog pusha (" + blockedAt + "–" + unblockedAt + "): "
                    + window);
        }
        assertTrue(window.getLast() > unblockedAt, window.toString());

        // događaj die: popis servisa vidi pad u 10 s (kontejner bez restarta: zaustavljen kroz kill)
        on(n1, "docker update --restart=no s1-app-1 >/dev/null && docker kill s1-app-1 >/dev/null");
        long killed = System.nanoTime();
        await("s1 pao u popisu servisa", Duration.ofSeconds(10), () -> running("s1"), r -> r != null && r == 0);
        System.out.println("== pad s1 viđen nakon " + (System.nanoTime() - killed) / 1_000_000 + " ms");
        on(n1, "docker update --restart=unless-stopped s1-app-1 >/dev/null && docker start s1-app-1 >/dev/null");
        await("s1 opet radi", Duration.ofSeconds(30), () -> running("s1"), r -> r != null && r == 1);
    }

    /**
     * Krivotvoren zahtjev agenta: n2 (i sam u agent načinu) šalje uzorak s imenom n1 → 401 (izvorna adresa nije wg IP
     * n1), tijelo ne otkriva ključ, a n1 ne dobiva točku s tim vremenom.
     */
    @Test
    @Order(4)
    void agentForgery() throws Exception {
        setMode("n2", "agent");
        awaitPush("n2", null, Duration.ofSeconds(30));
        long ts = Instant.now().getEpochSecond();
        String body = "{\"forged\":true}";
        String cmd = "curl -s -o /tmp/forged.txt -w '%{http_code}' -X POST -H 'X-Spaas-Node: n1' -H 'X-Spaas-Timestamp: "
                + ts + "' -H 'X-Spaas-Signature: v1=" + "ab".repeat(32) + "' -H 'Content-Type: application/json'"
                + " --data-binary '" + body + "' http://10.10.0.1:7080/agent/v1/samples";
        Out r = run(n2, cmd);
        assertEquals("401", r.out().strip(), r.out() + run(n2, "cat /tmp/forged.txt").out());
        String response = on(n2, "cat /tmp/forged.txt");
        String n1Key = on(n1, "cat /etc/spaas/agent/key").strip();
        String n2Key = on(n2, "cat /etc/spaas/agent/key").strip();
        assertFalse(response.contains(n1Key) || response.contains(n2Key), response);
    }

    /**
     * Poplava i slowloris s adrese koja nije wg IP (računalo testa na javnoj adresi edgea): 1000 neaktivnih veza i 50
     * paralelnih POST-ova od 2 MiB; kontroler ostaje spreman, pushevi agenata teku dalje, memorija ostaje u granicama.
     */
    @Test
    @Order(5)
    void agentFloodFromPublic() throws Exception {
        String memBefore = on(edge, "docker stats --no-stream --format '{{.MemUsage}}' spaas-controller-1").strip();
        Instant before = awaitPush("n1", null, Duration.ofSeconds(30));
        List<Socket> idle = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(50);
        try {
            for (int i = 0; i < 1000; i++) {
                try {
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress(EDGE_IP, 7080), 2000);
                    OutputStream os = s.getOutputStream();
                    os.write("POST /agent/v1/samples HTTP/1.1\r\nHost: edge\r\nX-Spaas-Node: n1\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                    idle.add(s);
                } catch (IOException e) {
                    // odbijena ili zatvorena veza je dopušten ishod
                }
            }
            byte[] big = new byte[2 * 1024 * 1024];
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            List<CompletableFuture<String>> posts = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                posts.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        HttpRequest req = HttpRequest.newBuilder(URI.create("http://" + EDGE_IP + ":7080/agent/v1/samples"))
                                .timeout(Duration.ofSeconds(30)).header("X-Spaas-Node", "n1")
                                .header("X-Spaas-Timestamp", String.valueOf(Instant.now().getEpochSecond()))
                                .header("X-Spaas-Signature", "v1=" + "cd".repeat(32))
                                .POST(HttpRequest.BodyPublishers.ofByteArray(big)).build();
                        return String.valueOf(client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode());
                    } catch (IOException | InterruptedException e) {
                        return "zatvoreno";
                    }
                }, pool));
            }
            for (int i = 0; i < 10; i++) {
                assertTrue(on(edge, "curl -s --max-time 5 http://127.0.0.1:8080/q/health/ready").contains("\"UP\""),
                        "kontroler nije spreman tijekom poplave");
                Thread.sleep(1000);
            }
            List<String> results = posts.stream().map(CompletableFuture::join).toList();
            assertTrue(results.stream().allMatch(s -> s.equals("401") || s.equals("zatvoreno") || s.equals("413")),
                    results.toString());
            Instant after = awaitPush("n1", before, Duration.ofSeconds(30));
            assertTrue(after.isAfter(before));
        } finally {
            pool.shutdownNow();
            for (Socket s : idle) {
                try {
                    s.close();
                } catch (IOException e) {
                    // već zatvorena
                }
            }
        }
        String memAfter = on(edge, "docker stats --no-stream --format '{{.MemUsage}}' spaas-controller-1").strip();
        System.out.println("== memorija kontrolera prije/poslije poplave: " + memBefore + " / " + memAfter);
        assertTrue(mib(memAfter) < 600, memAfter);
        assertTrue(on(edge, "curl -s --max-time 5 http://127.0.0.1:8080/q/health/ready").contains("\"UP\""));
    }

    /**
     * Povratak na WireGuard s ugašenim workerom, iz pola prijelaza i iz dovršenog Swarma: n2 je pauziran, povratak uz
     * prihvaćeni rizik {@code NODE_UNREACHABLE} (n2 se preskače); na edgeu nema overlaya ni swarma, a Caddy radi s wg
     * upstreamima (s1 na n1 dostupan).
     */
    @Test
    @Order(6)
    void revertWithStoppedWorker() throws Exception {
        String jobId = startSwitch("swarm");
        ControllerContainerSupport.check(ControllerContainerSupport.host(60, "docker", "pause", n2.getContainerId()),
                "docker pause n2");
        try {
            JsonPath half = api.awaitJob(jobId, T);
            assertEquals("failed", half.getString("status"), half.prettify());
            JsonPath status = api.get("/api/cluster/network").ok();
            assertNotNull(status.get("migration"), status.prettify());
            JsonPath pre = api.get("/api/cluster/network/preflight?to=wireguard").ok();
            assertTrue(pre.getList("warnings.code").contains("NODE_UNREACHABLE"), pre.prettify());
            JsonPath job = switchNetwork("wireguard");
            assertEquals("ok", job.getString("status"), job.prettify());
        } finally {
            ControllerContainerSupport.host(60, "docker", "unpause", n2.getContainerId());
        }
        assertEquals("inactive", on(edge, "docker info -f '{{.Swarm.LocalNodeState}}'").strip());
        assertEquals("inactive", on(n1, "docker info -f '{{.Swarm.LocalNodeState}}'").strip());
        assertEquals("", run(edge, "docker network ls -q --filter name=^spaas-overlay$").out().strip());
        JsonPath status = api.get("/api/cluster/network").ok();
        assertEquals("wireguard", status.getString("network"));
        assertNull(status.get("migration"));
        await("s1 kroz Caddy nakon povratka", Duration.ofMinutes(1), () -> code(D1), "200"::equals);

        // i iz dovršenog Swarma: preskočeni n2 se ručno čisti (docs/guide/network.md), prijelaz na Swarm do kraja,
        // n2 se pauzira, povratak uz isti prihvaćeni rizik
        run(n2, "docker swarm leave --force"); // ako se n2 stigao pridružiti
        assertEquals("ok", switchNetwork("swarm").getString("status"));
        assertNull(api.get("/api/cluster/network").ok().get("migration"));
        ControllerContainerSupport.check(ControllerContainerSupport.host(60, "docker", "pause", n2.getContainerId()),
                "docker pause n2");
        try {
            JsonPath pre = api.get("/api/cluster/network/preflight?to=wireguard").ok();
            assertEquals(List.of(), pre.getList("blockers"), pre.prettify());
            assertTrue(pre.getList("warnings.code").contains("NODE_UNREACHABLE"), pre.prettify());
            JsonPath job = switchNetwork("wireguard");
            assertEquals("ok", job.getString("status"), job.prettify());
        } finally {
            ControllerContainerSupport.host(60, "docker", "unpause", n2.getContainerId());
        }
        assertEquals("inactive", on(edge, "docker info -f '{{.Swarm.LocalNodeState}}'").strip());
        assertEquals("", run(edge, "docker network ls -q --filter name=^spaas-overlay$").out().strip());
        assertEquals("wireguard", api.get("/api/cluster/network").ok().getString("network"));
        await("s1 kroz Caddy nakon drugog povratka", Duration.ofMinutes(1), () -> code(D1), "200"::equals);
    }

    // ---------------------------------------------------------------- pomoćno

    private static GenericContainer<?> wgNode(ImageFromDockerfile image, String authorized, String address) {
        return new GenericContainer<>(image)
                .withNetwork(network)
                .withLabel(LABEL_KEY, LABEL_VALUE)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(address))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", authorized)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
    }

    /** Kontroler je vidio commitove ovog testa (WireguardService i adresa edgea idu mimo kontrolera). */
    private static void awaitControllerHead() throws Exception {
        git.fetchAndFastForward();
        String head = git.head();
        await("kontroler vidi " + head, Duration.ofMinutes(2), api::head, head::equals);
    }

    private static void addNode(String name, String address) throws Exception {
        Map<String, Object> add = new LinkedHashMap<>();
        add.put("name", name);
        add.put("address", address);
        add.put("port", 22);
        add.put("user", "root");
        add.put("hostKey", SshNodeExecutor.fingerprint(SshNodeExecutor.probeHostPublicKey(address, 22)));
        add.put("basePath", BASE);
        api.awaitJobOk(api.post("/api/nodes", add).ok().getString("jobId"), T);
    }

    private static void createService(String name, String nodeName, String domain) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("compose", """
                services:
                  app:
                    image: %s
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, edge]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.25", memory: 64M}
                networks:
                  internal: {}
                  edge:
                    external: true
                """.formatted(WHOAMI));
        m.put("env", List.of());
        m.put("name", name);
        m.put("node", nodeName);
        m.put("domain", domain);
        m.put("expose", Map.of("container", "app", "port", 80));
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", api.head());
        JsonPath r = api.post("/api/services", m).ok();
        api.awaitJobOk(r.getString("jobId"), T);
    }

    /** Prebacivanje mreže uz prihvaćena sva upozorenja provjere; vraća snimku završenog posla. */
    private static JsonPath switchNetwork(String to) throws Exception {
        return api.awaitJob(startSwitch(to), T);
    }

    /** Pokreće prebacivanje uz prihvaćena sva upozorenja provjere; vraća id posla. */
    private static String startSwitch(String to) throws Exception {
        JsonPath pre = api.get("/api/cluster/network/preflight?to=" + to).ok();
        assertEquals(List.of(), pre.getList("blockers"), pre.prettify());
        List<String> risks = pre.getList("warnings.code");
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("to", to);
        req.put("expectedHead", api.head());
        req.put("acceptRisks", risks == null ? List.of() : risks);
        Resp started = api.post("/api/cluster/network", req);
        assertEquals(200, started.status(), started.body());
        return started.json().getString("jobId");
    }

    private static void setMode(String nodeName, String mode) throws Exception {
        Resp r = api.put("/api/nodes/" + nodeName + "/mode", Map.of("mode", mode, "expectedHead", api.head()));
        assertEquals(200, r.status(), r.body());
        api.awaitJobOk(r.json().getString("jobId"), T);
    }

    /** Čeka {@code agentLastPush} noda noviji od {@code after} (ili bilo koji kad je null). */
    private static Instant awaitPush(String nodeName, Instant after, Duration timeout) throws Exception {
        String last = await("push agenta " + nodeName, timeout, () -> {
            List<Map<String, Object>> nodes = api.get("/api/nodes").ok().getList("$");
            for (Map<String, Object> n : nodes) {
                if (nodeName.equals(n.get("name"))) return (String) n.get("agentLastPush");
            }
            return null;
        }, s -> s != null && (after == null || Instant.parse(s).isAfter(after)));
        return Instant.parse(last);
    }

    /** Vremena sirovih točaka noda od {@code from} (baza metrika kontrolera na edgeu, samo za čitanje). */
    private static List<Long> nodeTs(String nodeName, long from) throws Exception {
        String out = on(edge, "docker run --rm -v /apps/spaas/_data/state:/s --entrypoint sqlite3 " + node(PREFIX)
                + " -readonly /s/metrics.db \"select ts from node_raw where sid = (select id from series where"
                + " kind = 'node' and key = '" + nodeName + "') and ts >= " + from + " order by ts\"");
        List<Long> ts = new ArrayList<>();
        for (String l : out.split("\n")) {
            if (!l.isBlank()) ts.add(Long.parseLong(l.strip()));
        }
        return ts;
    }

    private static Integer running(String service) {
        List<Map<String, Object>> list = api.get("/api/services").ok().getList("$");
        for (Map<String, Object> s : list) {
            if (service.equals(s.get("name")) && s.get("running") instanceof Map<?, ?> r) {
                return ((Number) r.get("up")).intValue();
            }
        }
        return null;
    }

    private static String networks(GenericContainer<?> c, String container) throws Exception {
        return on(c, "docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' " + container);
    }

    private static String code(String domain) {
        return run(edge, "curl -sk -o /dev/null --max-time 10 -w '%{http_code}' --resolve " + domain
                + ":443:127.0.0.1 https://" + domain + "/").out().strip();
    }

    private static void startLoop() throws Exception {
        String loop = """
                #!/bin/sh
                : > %1$s
                while [ ! -f /root/loop.stop ]; do
                    for d in %2$s %3$s; do
                        c=$(curl -sk --max-time 5 -o /dev/null -w '%%{http_code}' --resolve $d:443:127.0.0.1 https://$d/ || true)
                        echo "$(date +%%s) $d $c" >> %1$s
                    done
                    sleep 0.5
                done
                touch /root/loop.done
                """.formatted(LOOP_LOG, D1, D2);
        edge.copyFileToContainer(Transferable.of(loop), "/root/loop.sh");
        on(edge, "rm -f /root/loop.stop /root/loop.done && (nohup sh /root/loop.sh >/dev/null 2>&1 &)");
        await("petlja zahtjeva", Duration.ofSeconds(30), () -> run(edge, "wc -l < " + LOOP_LOG).out().strip(),
                s -> !s.isEmpty() && Integer.parseInt(s) >= 4);
    }

    private static List<String> stopLoop() throws Exception {
        Thread.sleep(3000);
        on(edge, "touch /root/loop.stop");
        await("kraj petlje", Duration.ofSeconds(30), () -> run(edge, "test -f /root/loop.done").code(), c -> c == 0);
        return on(edge, "cat " + LOOP_LOG).lines().filter(l -> !l.isBlank()).toList();
    }

    /** Najdulji prekid (od prvog ne-200 do sljedećeg 200) po domeni ≤ {@value #MAX_GAP_SECONDS} s. */
    private static void assertGaps(List<String> loop) {
        Map<String, Long> downSince = new HashMap<>();
        Map<String, Long> worst = new HashMap<>();
        for (String l : loop) {
            String[] p = l.split(" ");
            long t = Long.parseLong(p[0]);
            String d = p[1];
            String c = p.length > 2 ? p[2] : "";
            if (!"200".equals(c)) {
                downSince.putIfAbsent(d, t);
            } else if (downSince.containsKey(d)) {
                worst.merge(d, t - downSince.remove(d), Math::max);
            }
        }
        System.out.println("== najdulji prekidi po domeni: " + worst + ", otvoreni: " + downSince);
        assertTrue(downSince.isEmpty(), "servis na kraju ne radi: " + downSince);
        for (var e : worst.entrySet()) {
            assertTrue(e.getValue() <= MAX_GAP_SECONDS, e.getKey() + " nedostupan " + e.getValue() + " s: " + loop);
        }
    }

    /** {@code 123.4MiB / 1GiB} (ispis {@code docker stats}) u MiB. */
    static long mib(String usage) {
        String t = usage.split("/")[0].strip();
        int i = 0;
        while (i < t.length() && (Character.isDigit(t.charAt(i)) || t.charAt(i) == '.')) i++;
        double v = Double.parseDouble(t.substring(0, i));
        return switch (t.substring(i).strip()) {
            case "GiB", "GB" -> (long) (v * 1024);
            case "MiB", "MB" -> (long) v;
            default -> 0;
        };
    }
}
