package net.slavus.spaas.wg;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WireguardServiceTest {

    static final String EDGE_PUB = "E".repeat(43) + "=";
    static final String N2_PUB = "B".repeat(43) + "=";
    static final String N3_PUB = "C".repeat(43) + "=";
    /** Privatni ključ koji je "na nodeu"; nikad ne smije stići do kontrolera ni u git. */
    static final String PRIVATE = "P".repeat(43) + "=";
    static final String KEY = "/etc/wireguard/wg0.key";
    static final String CONF = "/etc/wireguard/wg0.conf";
    static final String SYNC = WireguardService.SYNC;
    static final String ENABLE = "systemctl enable --now wg-quick@wg0";
    static final String ENABLE_BOOT = "systemctl enable wg-quick@wg0";
    static final Instant NOW = Instant.parse("2026-11-15T04:00:00Z");

    @TempDir Path tmp;
    JGitStore store;
    final Map<String, Node> nodes = new HashMap<>();
    final List<String> audits = new ArrayList<>();
    WireguardService wg;

    /** Node s izvršiteljem i stanjem sučelja wg0 (podiže ga samo {@code systemctl enable --now}). */
    static final class Node {
        final RecordingExecutor ex = new RecordingExecutor();
        boolean up;

        Node(String pub) {
            ex.seed(KEY, PRIVATE.getBytes(StandardCharsets.UTF_8));
            ex.when(c -> c.contains("wg pubkey"), () -> new ExecResult(0, pub + "\n", ""));
            ex.when(c -> c.equals("ip link show dev wg0"), () -> new ExecResult(up ? 0 : 1, "", ""));
            ex.when(c -> c.equals(ENABLE), () -> {
                up = true;
                return new ExecResult(0, "", "");
            });
        }

        String conf() {
            List<RecordingExecutor.Event> w = ex.writes().stream().filter(e -> e.path().equals(CONF)).toList();
            assertFalse(w.isEmpty(), "wg0.conf nije zapisan");
            RecordingExecutor.Event last = w.get(w.size() - 1);
            assertEquals("600", last.mode());
            return new String(last.content(), StandardCharsets.UTF_8);
        }
    }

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
        write(dir, "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\n");
        write(dir, "nodes/n2.yml", "name: n2\naddress: 203.0.113.2\nhostKey: SHA256:y\nbasePath: /apps\n");
        write(dir, "nodes/n3.yml", "name: n3\naddress: 203.0.113.3\nhostKey: SHA256:z\n");
        write(dir, "services/alfa/app.yml", "name: alfa\nnode: n2\n");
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
        nodes.put("edge", new Node(EDGE_PUB));
        nodes.put("n2", new Node(N2_PUB));
        nodes.put("n3", new Node(N3_PUB));
        wg = new WireguardService(store, n -> nodes.get(n).ex, new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        });
        wg.now = () -> NOW;
    }

    private static void write(Path dir, String file, String content) throws Exception {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private String repo(String path) {
        return store.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    private RecordingExecutor ex(String node) {
        return nodes.get(node).ex;
    }

    private void setupEdgeAndN2() {
        assertEquals("10.10.0.1", wg.setupNode("edge", null, "admin"));
        assertEquals("10.10.0.2", wg.setupNode("n2", null, "admin"));
    }

    @Test
    void ensureKeyGeneratesOnlyWhenMissingAndReturnsPublicKey() {
        RecordingExecutor ex = ex("n2");
        assertEquals(N2_PUB, wg.ensureKey(ex));
        assertEquals(1, ex.commands().size());
        String c = ex.commands().get(0);
        assertTrue(c.startsWith("umask 077"), c);
        assertTrue(c.contains("mkdir -p -m 700 /etc/wireguard"), c);
        assertTrue(c.contains("[ -s " + KEY + " ] || wg genkey > " + KEY), c);
        assertTrue(c.endsWith("wg pubkey < " + KEY), c);
    }

    @Test
    void ensureKeyRejectsGarbageAndFailure() {
        RecordingExecutor bad = new RecordingExecutor().when("wg pubkey", new ExecResult(0, "nije-kljuc\n", ""));
        assertThrows(IllegalStateException.class, () -> wg.ensureKey(bad));
        RecordingExecutor missing = new RecordingExecutor()
                .when("wg pubkey", new ExecResult(127, "", "wg: command not found"));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> wg.ensureKey(missing));
        assertTrue(e.getMessage().contains("wg: command not found"), e.getMessage());
    }

    @Test
    void privateKeyNeverLeavesNode() {
        setupEdgeAndN2();
        for (String n : List.of("edge", "n2")) {
            RecordingExecutor ex = ex(n);
            // ništa se ne čita s noda (ni wg0.key ni wg0.conf)
            assertTrue(ex.reads().isEmpty(), ex.reads().toString());
            for (String c : ex.commands()) {
                assertFalse(c.contains("showconf") || c.contains("private-key") || c.contains("cat "), c);
                assertFalse(c.contains(PRIVATE), c);
                if (c.contains("wg0.key")) {
                    // ključ čitaju samo: naredba koja vraća izlaz "wg pubkey" i syncconf (ključ ide cjevovodom
                    // ravno u wg na nodeu; izlaz syncconfa se ne koristi)
                    assertTrue(c.endsWith("wg pubkey < " + KEY) || c.equals(SYNC), c);
                }
            }
            String conf = nodes.get(n).conf();
            assertFalse(conf.contains("PrivateKey"), conf);
            assertFalse(conf.contains(PRIVATE), conf);
        }
        for (String path : List.of(RepoPaths.wgPeer("edge"), RepoPaths.wgPeer("n2"), RepoPaths.nodeYml("n2"))) {
            assertFalse(repo(path).contains(PRIVATE), path);
        }
    }

    @Test
    void setupNodeCommitsIpAndPublicKey() {
        assertEquals("10.10.0.1", wg.setupNode("edge", null, "admin"));
        assertEquals(EDGE_PUB + "\n", repo(RepoPaths.wgPeer("edge")));
        assertTrue(repo(RepoPaths.nodeYml("edge")).contains("wgIp: 10.10.0.1"));
        // edge prvi put: zapis konfiguracije pa podizanje sučelja
        assertTrue(ex("edge").commands().contains(ENABLE), ex("edge").commands().toString());
        assertTrue(nodes.get("edge").conf().contains("ListenPort = 51820"));

        String before = store.head();
        assertEquals("10.10.0.2", wg.setupNode("n2", null, "admin"));
        String yml = repo(RepoPaths.nodeYml("n2"));
        assertTrue(yml.contains("wgIp: 10.10.0.2"), yml);
        // ostala polja noda ostaju
        assertTrue(yml.contains("basePath: /apps"), yml);
        assertTrue(yml.contains("address: 203.0.113.2"), yml);
        assertEquals(N2_PUB + "\n", repo(RepoPaths.wgPeer("n2")));
        // jedan commit za IP i ključ
        List<net.slavus.spaas.repo.CommitInfo> log = store.log(5, null);
        assertEquals("nodeovi: n2 WireGuard 10.10.0.2", log.get(0).message().strip());
        assertEquals(before, log.get(1).id());
        assertTrue(audits.contains("admin|WireGuard postavljen|n2 10.10.0.2"), audits.toString());

        String nodeConf = nodes.get("n2").conf();
        assertTrue(nodeConf.contains("Address = 10.10.0.2/24"), nodeConf);
        assertTrue(nodeConf.contains("PublicKey = " + EDGE_PUB), nodeConf);
        assertTrue(nodeConf.contains("Endpoint = 203.0.113.1:51820"), nodeConf);
        List<String> n2 = ex("n2").commands();
        assertTrue(n2.get(n2.size() - 1).equals(ENABLE), n2.toString());

        String edgeConf = nodes.get("edge").conf();
        assertTrue(edgeConf.contains("PublicKey = " + N2_PUB), edgeConf);
        assertTrue(edgeConf.contains("AllowedIPs = 10.10.0.2/32"), edgeConf);
    }

    @Test
    void setupNodeRequiresEdgeFirst() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> wg.setupNode("n2", null, "admin"));
        assertTrue(e.getMessage().contains("edge"), e.getMessage());
        assertNull(store.read(RepoPaths.wgPeer("n2")).orElse(null));
    }

    @Test
    void edgePeerSyncNeverRestartsInterface() {
        setupEdgeAndN2();
        assertEquals("10.10.0.3", wg.setupNode("n3", null, "admin"));
        wg.syncEdge();
        List<String> edge = ex("edge").commands();
        // sučelje se podiže točno jednom (prvo postavljanje edgea), sve ostalo je syncconf
        assertEquals(1, edge.stream().filter(ENABLE::equals).count(), edge.toString());
        assertTrue(edge.stream().filter(SYNC::equals).count() >= 3, edge.toString());
        for (String n : List.of("edge", "n2", "n3")) {
            for (String c : ex(n).commands()) {
                assertFalse(c.contains("wg-quick down") || c.contains("wg-quick up") || c.contains("restart")
                        || c.contains("stop") || c.contains("ip link del") || c.contains("ip link set"), c);
            }
        }
    }

    @Test
    void addingSecondNodeKeepsFirstPeer() {
        setupEdgeAndN2();
        assertEquals("10.10.0.3", wg.setupNode("n3", null, "admin"));
        String edgeConf = nodes.get("edge").conf();
        assertTrue(edgeConf.contains("# n2\n[Peer]\nPublicKey = " + N2_PUB + "\nAllowedIPs = 10.10.0.2/32"), edgeConf);
        assertTrue(edgeConf.contains("# n3\n[Peer]\nPublicKey = " + N3_PUB + "\nAllowedIPs = 10.10.0.3/32"), edgeConf);
        // n2 se ne dira kad se dodaje n3
        long n2Before = ex("n2").events().size();
        wg.syncEdge();
        assertEquals(n2Before, ex("n2").events().size());
    }

    @Test
    void existingKeyIsReused() {
        setupEdgeAndN2();
        // novi ključ samo ako datoteka ključa ne postoji ili je prazna
        for (String c : ex("n2").commands()) {
            if (c.contains("wg genkey")) {
                assertTrue(c.contains("[ -s " + KEY + " ] || wg genkey > " + KEY), c);
            }
        }
        // ponovno pokretanje s IP-jem u gitu: isti IP, isti ključ, nema novog commita
        String head = store.head();
        assertEquals("10.10.0.2", wg.setupNode("n2", null, "admin"));
        assertEquals(head, store.head());
        assertEquals(N2_PUB + "\n", repo(RepoPaths.wgPeer("n2")));
    }

    @Test
    void setupNodeIsIdempotent() {
        setupEdgeAndN2();
        String head = store.head();
        String n2Conf = nodes.get("n2").conf();
        String edgeConf = nodes.get("edge").conf();
        int n2Commands = ex("n2").commands().size();
        int auditCount = audits.size();

        assertEquals("10.10.0.2", wg.setupNode("n2", null, "admin"));

        assertEquals(head, store.head());
        assertEquals(auditCount, audits.size());
        assertEquals(n2Conf, nodes.get("n2").conf());
        assertEquals(edgeConf, nodes.get("edge").conf());
        // drugi put je sučelje već podignuto: syncconf, bez ponovnog enable --now
        List<String> second = ex("n2").commands().subList(n2Commands, ex("n2").commands().size());
        assertFalse(second.contains(ENABLE), second.toString());
        assertTrue(second.contains(SYNC), second.toString());
    }

    /**
     * Edge instaliran s install.sh: {@code address} je {@code host.docker.internal} (SSH iz kontrolera), a ostali nodeovi
     * ga dosežu na {@code publicAddress} (E2E: endpoint host.docker.internal se na nodeu ne razrješava).
     */
    @Test
    void nodeEndpointIsEdgePublicAddress() {
        RepoLock.run(() -> CommitPush.run(store, store.head(), Map.of(RepoPaths.nodeYml("edge"),
                "name: edge\naddress: host.docker.internal\npublicAddress: 198.51.100.7\nhostKey: SHA256:x\n"
                        .getBytes(StandardCharsets.UTF_8)), Set.of(), "test", "test"));
        wg.setupNode("edge", null, "admin");
        wg.setupNode("n2", null, "admin");
        String nodeConf = nodes.get("n2").conf();
        assertTrue(nodeConf.contains("Endpoint = 198.51.100.7:51820"), nodeConf);
        // polje ostaje u gitu i nakon commita wg IP-a edgea
        assertTrue(repo(RepoPaths.nodeYml("edge")).contains("publicAddress: 198.51.100.7"));
    }

    @Test
    void existingWgIpInGitIsReused() {
        wg.setupNode("edge", null, "admin");
        RepoLock.run(() -> CommitPush.run(store, store.head(), Map.of(RepoPaths.nodeYml("n3"),
                "name: n3\naddress: 203.0.113.3\nhostKey: SHA256:z\nwgIp: 10.10.0.7\n".getBytes(StandardCharsets.UTF_8)),
                Set.of(), "test", "test"));
        assertEquals("10.10.0.7", wg.setupNode("n3", null, "admin"));
        // sljedeći slobodni je .2
        assertEquals("10.10.0.2", wg.setupNode("n2", null, "admin"));
    }

    @Test
    void removeNodeDropsPeerFromEdge() {
        setupEdgeAndN2();
        wg.setupNode("n3", null, "admin");
        RepoLock.run(() -> CommitPush.run(store, store.head(), Map.of(),
                Set.of(RepoPaths.nodeYml("n2"), RepoPaths.wgPeer("n2")), "test: uklonjen n2", "test"));
        int before = ex("edge").commands().size();
        wg.removeNode("n2");
        String edgeConf = nodes.get("edge").conf();
        assertFalse(edgeConf.contains(N2_PUB), edgeConf);
        assertTrue(edgeConf.contains(N3_PUB), edgeConf);
        List<String> after = ex("edge").commands().subList(before, ex("edge").commands().size());
        assertTrue(after.contains(SYNC), after.toString());
        assertFalse(after.contains(ENABLE), after.toString());
    }

    @Test
    void syncEdgeSkippedWhenEdgeHasNoWireguard() {
        wg.syncEdge();
        assertTrue(ex("edge").events().isEmpty(), ex("edge").events().toString());
    }

    @Test
    void handshakeAgeFromLatestHandshakes() {
        setupEdgeAndN2();
        wg.setupNode("n3", null, "admin");
        ex("edge").when("wg show wg0 latest-handshakes", new ExecResult(0,
                N2_PUB + "\t" + (NOW.getEpochSecond() - 42) + "\n" + N3_PUB + "\t0\n", ""));
        assertEquals(Optional.of(Duration.ofSeconds(42)), wg.handshakeAge("n2"));
        // 0 = još nikad
        assertEquals(Optional.empty(), wg.handshakeAge("n3"));
    }

    @Test
    void handshakeAgeEmptyWithoutPeer() {
        wg.setupNode("edge", null, "admin");
        assertEquals(Optional.empty(), wg.handshakeAge("n2"));
    }
    @Test
    void syncCommandFeedsPrivateKeyFromFileOnNode() {
        // ključ se ubacuje u ulaz syncconfa na nodeu (iz datoteke, ne kroz argv); ListenPort ostaje iz strip izlaza
        assertTrue(SYNC.startsWith("bash -c 'wg syncconf wg0 <("), SYNC);
        assertTrue(SYNC.contains("strip /etc/wireguard/wg0.conf"), SYNC);
        assertTrue(SYNC.contains(KEY), SYNC);
        assertTrue(SYNC.contains("PrivateKey = "), SYNC);
    }

    @Test
    void wireguardDirIsPrivateAndUnitEnabledForBoot() {
        setupEdgeAndN2();
        wg.syncEdge();
        for (String n : List.of("edge", "n2")) {
            List<String> c = ex(n).commands();
            assertTrue(c.stream().anyMatch(x -> x.contains("mkdir -p -m 700 /etc/wireguard && chmod 700 /etc/wireguard")),
                    c.toString());
        }
        // nakon svakog syncconfa (sučelje već postoji) jedinica je omogućena za boot, bez --now
        List<String> edge = ex("edge").commands();
        for (int i = 0; i < edge.size(); i++) {
            if (edge.get(i).equals(SYNC)) {
                assertEquals(ENABLE_BOOT, edge.get(i + 1), edge.toString());
            }
        }
        assertTrue(edge.contains(SYNC), edge.toString());
    }

    @Test
    void interleavedSetupsNeverLeaveStaleEdgeConfig() throws Exception {
        wg.setupNode("edge", null, "admin");
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        // prva sinkronizacija edgea (od n2) zastane nakon izračuna konfiguracije, prije zapisa
        ex("edge").when(c -> c.startsWith("mkdir -p -m 700") && first.getAndSet(false), () -> {
            entered.countDown();
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "", "");
        });
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread a = Thread.ofVirtual().start(() -> {
            try {
                wg.setupNode("n2", null, "admin");
            } catch (Throwable t) {
                errors.add(t);
            }
        });
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
        Thread b = Thread.ofVirtual().start(() -> {
            try {
                wg.setupNode("n3", null, "admin");
            } catch (Throwable t) {
                errors.add(t);
            }
        });
        // bez brave edgea b bi ovdje završio, a a bi zatim zapisao zastarjelu konfiguraciju (bez n3)
        b.join(Duration.ofSeconds(1));
        release.countDown();
        a.join(Duration.ofSeconds(10));
        b.join(Duration.ofSeconds(10));
        assertTrue(errors.isEmpty(), errors.toString());
        String edgeConf = nodes.get("edge").conf();
        assertTrue(edgeConf.contains(N2_PUB) && edgeConf.contains(N3_PUB), edgeConf);
    }

    @Test
    void handshakeAgeRejectsUnparsableTimestamp() {
        setupEdgeAndN2();
        ex("edge").when("wg show wg0 latest-handshakes", new ExecResult(0, N2_PUB + "\tnije-broj\n", ""));
        assertThrows(IllegalStateException.class, () -> wg.handshakeAge("n2"));
    }

    static final String EXT_PUB = "X".repeat(43) + "=";

    private void commitExternal(String name, String yml) {
        RepoLock.run(() -> CommitPush.run(store, store.head(),
                Map.of(RepoPaths.wgExternal(name), yml.getBytes(StandardCharsets.UTF_8)), Set.of(),
                "test: vanjski peer " + name, "test"));
    }

    @Test
    void externalPeerAddedWithoutRestartingInterface() {
        setupEdgeAndN2();
        int before = ex("edge").commands().size();
        commitExternal("nas", """
                name: nas
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 192.168.5.0/24]
                keepalive: 25
                """.formatted(EXT_PUB));
        wg.syncEdge();

        String edgeConf = nodes.get("edge").conf();
        assertTrue(edgeConf.contains("# vanjski: nas\n[Peer]\nPublicKey = " + EXT_PUB
                + "\nAllowedIPs = 10.10.0.50/32, 192.168.5.0/24\nPersistentKeepalive = 25\n"), edgeConf);
        // peer noda ostaje
        assertTrue(edgeConf.contains("AllowedIPs = 10.10.0.2/32"), edgeConf);
        List<String> after = ex("edge").commands().subList(before, ex("edge").commands().size());
        assertTrue(after.contains(SYNC), after.toString());
        assertFalse(after.contains(ENABLE), after.toString());
        for (String c : after) {
            assertFalse(c.contains("wg-quick down") || c.contains("wg-quick up") || c.contains("restart")
                    || c.contains("stop") || c.contains("ip link set") || c.contains("ip link del"), c);
        }
        // syncconf ne dodaje rute: nova podmreža iza peera dobiva rutu na wg0 (add, oznaka proto spaasa)
        assertTrue(after.contains("ip -4 route add 192.168.5.0/24 dev wg0 proto " + WireguardService.ROUTE_PROTO),
                after.toString());
        assertFalse(after.stream().anyMatch(c -> c.startsWith("ip -4 route replace")), after.toString());
        // boot = runtime: wg-quick ne dira tablicu ruta, rute dolaze iz PostUp
        assertTrue(edgeConf.contains("Table = off\n"), edgeConf);
        // boot: add (ne replace), da ni pri podizanju ne preuzme tuđu rutu
        assertTrue(edgeConf.contains("PostUp = ip -4 route add 192.168.5.0/24 dev %i proto "
                + WireguardService.ROUTE_PROTO + " || true\n"), edgeConf);
        assertFalse(edgeConf.contains("PostUp = ip -4 route replace"), edgeConf);
        // ostali nodeovi se ne diraju
        assertFalse(ex("n2").commands().stream().anyMatch(c -> c.contains("192.168.5.0")));
        assertTrue(wg.edgeProblems().all().isEmpty(), wg.edgeProblems().all().toString());
    }

    private static final String MAIN = "ip -4 route show table main";
    private static final String LOCAL = "ip -4 route show table local";

    @Test
    void removedExternalSubnetLosesOnlyItsOwnRoute() {
        setupEdgeAndN2();
        ex("edge").when(c -> c.equals(MAIN), () -> new ExecResult(0,
                "default via 203.0.113.254 dev eth0\n"
                        + "192.168.5.0/24 dev wg0 proto 177 scope link\n"
                        + "192.168.9.0/24 dev wg0 proto 177 scope link\n"
                        + "192.168.10.0/24 dev wg0 scope link\n", ""));
        commitExternal("nas", """
                name: nas
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 192.168.5.0/24]
                """.formatted(EXT_PUB));
        int before = ex("edge").commands().size();
        wg.syncEdge();
        List<String> after = ex("edge").commands().subList(before, ex("edge").commands().size());
        // vlastita ruta: replace; vlastita koje više nema: del; tuđa (bez proto 177) se ne dira
        assertTrue(after.contains("ip -4 route replace 192.168.5.0/24 dev wg0 proto " + WireguardService.ROUTE_PROTO),
                after.toString());
        assertTrue(after.contains("ip -4 route del 192.168.9.0/24 dev wg0 proto " + WireguardService.ROUTE_PROTO),
                after.toString());
        assertFalse(after.stream().anyMatch(c -> c.contains("192.168.10.0")), after.toString());
        assertFalse(after.stream().anyMatch(c -> c.startsWith("ip -4 route del 192.168.5.0/24")), after.toString());
    }

    @Test
    void wg0RouteWithSameDestinationIsAdoptedAfterReboot() {
        // edge podignut sa starom konfiguracijom: wg-quick je dodao rutu (proto boot) za AllowedIPs
        setupEdgeAndN2();
        ex("edge").when(c -> c.equals(MAIN), () -> new ExecResult(0,
                "192.168.5.0/24 dev wg0 proto boot scope link\n", ""));
        commitExternal("nas", """
                name: nas
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 192.168.5.0/24]
                """.formatted(EXT_PUB));
        int before = ex("edge").commands().size();
        wg.syncEdge();
        List<String> after = ex("edge").commands().subList(before, ex("edge").commands().size());
        assertTrue(after.contains("ip -4 route replace 192.168.5.0/24 dev wg0 proto " + WireguardService.ROUTE_PROTO),
                after.toString());
        assertTrue(wg.edgeProblems().all().isEmpty(), wg.edgeProblems().all().toString());
    }

    @Test
    void subnetsContainingResolversEndpointsOrNodeHostnamesAreSkipped() {
        setupEdgeAndN2();
        WireguardService.rememberEdgeResolvers(List.of("192.168.50.53"));
        wg.resolver = host -> host.equals("n9.example.org") ? List.of("192.168.90.7") : List.of();
        RepoLock.run(() -> CommitPush.run(store, store.head(), Map.of(RepoPaths.nodeYml("n9"),
                "name: n9\naddress: n9.example.org\nhostKey: SHA256:q\n".getBytes(StandardCharsets.UTF_8)), Set.of(),
                "test: n9", "test"));
        try {
            commitExternal("dns", """
                    name: dns
                    publicKey: %s
                    ip: 10.10.0.50
                    allowedIps: [10.10.0.50/32, 192.168.50.0/24]
                    """.formatted(EXT_PUB));
            commitExternal("cvor", """
                    name: cvor
                    publicKey: %s
                    ip: 10.10.0.51
                    allowedIps: [10.10.0.51/32, 192.168.90.0/24]
                    """.formatted("Y".repeat(43) + "="));
            // vlastiti endpoint u vlastitoj podmreži: tunel bi išao sam u sebe
            commitExternal("petlja", """
                    name: petlja
                    publicKey: %s
                    ip: 10.10.0.52
                    allowedIps: [10.10.0.52/32, 192.168.70.0/24]
                    endpoint: 192.168.70.9:51820
                    """.formatted("Z".repeat(43) + "="));
            // tuđi endpoint (peer petlja) u podmreži
            commitExternal("tudji", """
                    name: tudji
                    publicKey: %s
                    ip: 10.10.0.53
                    allowedIps: [10.10.0.53/32, 192.168.70.0/25]
                    """.formatted("W".repeat(43) + "="));
            wg.syncEdge();
            String edgeConf = nodes.get("edge").conf();
            for (String p : List.of("dns", "cvor", "petlja", "tudji")) {
                assertFalse(edgeConf.contains("# vanjski: " + p), p + "\n" + edgeConf);
                assertTrue(wg.edgeProblems().all().containsKey("wg-peer:" + p), wg.edgeProblems().all().toString());
            }
        } finally {
            WireguardService.rememberEdgeResolvers(List.of());
        }
    }

    @Test
    void wantedSubnetOverlappingForeignRouteOrDockerIsSkippedWithAttention() {
        setupEdgeAndN2();
        ex("edge").when(c -> c.equals(MAIN), () -> new ExecResult(0,
                "192.168.5.0/24 dev eth1 proto kernel scope link src 192.168.5.2\n", ""));
        ex("edge").when(c -> c.equals(LOCAL), () -> new ExecResult(0,
                "local 192.168.6.1 dev eth2 proto kernel scope host src 192.168.6.1\n", ""));
        ex("edge").when(c -> c.contains("docker network inspect"),
                () -> new ExecResult(0, "172.18.0.0/16 fd00::/64 \n192.168.7.0/24 \n", ""));
        commitExternal("nas", """
                name: nas
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 192.168.5.0/24, 192.168.6.0/24, 192.168.7.0/25, 192.168.8.0/24]
                """.formatted(EXT_PUB));
        int before = ex("edge").commands().size();
        wg.syncEdge();
        List<String> after = ex("edge").commands().subList(before, ex("edge").commands().size());
        for (String skipped : List.of("192.168.5.0/24", "192.168.6.0/24", "192.168.7.0/25")) {
            assertFalse(after.stream().anyMatch(c -> c.startsWith("ip -4 route") && c.contains(skipped)),
                    after.toString());
            assertTrue(wg.edgeProblems().all().containsKey("wg-route:" + skipped),
                    wg.edgeProblems().all().toString());
        }
        assertTrue(after.contains("ip -4 route add 192.168.8.0/24 dev wg0 proto " + WireguardService.ROUTE_PROTO),
                after.toString());
        // boot ne smije postaviti rutu koju runtime preskače
        String edgeConf = nodes.get("edge").conf();
        assertFalse(edgeConf.contains("PostUp = ip -4 route add 192.168.5.0/24"), edgeConf);
        assertTrue(edgeConf.contains("PostUp = ip -4 route add 192.168.8.0/24"), edgeConf);
    }

    @Test
    void addFileExistsIsSkippedNotFatal() {
        setupEdgeAndN2();
        ex("edge").when(c -> c.startsWith("ip -4 route add 192.168.5.0/24"),
                () -> new ExecResult(2, "", "RTNETLINK answers: File exists\n"));
        commitExternal("nas", """
                name: nas
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 192.168.5.0/24]
                """.formatted(EXT_PUB));
        wg.syncEdge();
        assertTrue(wg.edgeProblems().all().containsKey("wg-route:192.168.5.0/24"),
                wg.edgeProblems().all().toString());
        // preskočena ruta nema ni PostUp: konfiguracija se ponovno zapisuje sa stvarno primijenjenim rutama
        String edgeConf = nodes.get("edge").conf();
        assertFalse(edgeConf.contains("192.168.5.0/24 dev %i"), edgeConf);
        assertTrue(edgeConf.contains("AllowedIPs = 10.10.0.50/32, 192.168.5.0/24"), edgeConf);
    }

    @Test
    void publicOrUnsafeSubnetPushedViaGitIsSkipped() {
        setupEdgeAndN2();
        commitExternal("javni", """
                name: javni
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 8.8.8.0/24]
                """.formatted(EXT_PUB));
        commitExternal("siroki", """
                name: siroki
                publicKey: %s
                ip: 10.10.0.51
                allowedIps: [10.10.0.51/32, 10.0.0.0/8]
                """.formatted("Y".repeat(43) + "="));
        commitExternal("loop", """
                name: loop
                publicKey: %s
                ip: 10.10.0.52
                allowedIps: [10.10.0.52/32, 127.0.0.0/24]
                allowPublic: true
                """.formatted("Z".repeat(43) + "="));
        commitExternal("ok-javni", """
                name: ok-javni
                publicKey: %s
                ip: 10.10.0.53
                allowedIps: [10.10.0.53/32, 198.51.100.0/24]
                allowPublic: true
                """.formatted("W".repeat(43) + "="));
        wg.syncEdge();
        String edgeConf = nodes.get("edge").conf();
        assertFalse(edgeConf.contains("# vanjski: javni"), edgeConf);
        assertFalse(edgeConf.contains("# vanjski: siroki"), edgeConf);
        assertFalse(edgeConf.contains("# vanjski: loop"), edgeConf);
        assertTrue(edgeConf.contains("# vanjski: ok-javni"), edgeConf);
        assertTrue(wg.edgeProblems().all().containsKey("wg-peer:javni"), wg.edgeProblems().all().toString());
    }

    @Test
    void subnetContainingNodeAddressIsSkipped() {
        // n2 ima adresu 203.0.113.2: javna podmreža koja je sadrži bi otela promet prema nodeu
        setupEdgeAndN2();
        commitExternal("otmica", """
                name: otmica
                publicKey: %s
                ip: 10.10.0.50
                allowedIps: [10.10.0.50/32, 203.0.113.0/24]
                allowPublic: true
                """.formatted(EXT_PUB));
        wg.syncEdge();
        assertFalse(nodes.get("edge").conf().contains("# vanjski: otmica"));
    }

    @Test
    void invalidExternalPeerIsSkippedNotFatal() {
        setupEdgeAndN2();
        // adresa noda n2 i ključ edgea: takav peer bi pokvario wg0.conf
        commitExternal("los", """
                name: los
                publicKey: %s
                ip: 10.10.0.2
                allowedIps: [10.10.0.2/32]
                """.formatted(EXT_PUB));
        commitExternal("dupli", """
                name: dupli
                publicKey: %s
                ip: 10.10.0.60
                allowedIps: [10.10.0.60/32]
                """.formatted(EDGE_PUB));
        wg.syncEdge();
        String edgeConf = nodes.get("edge").conf();
        assertFalse(edgeConf.contains("vanjski"), edgeConf);
        assertTrue(edgeConf.contains("AllowedIPs = 10.10.0.2/32"), edgeConf);
    }

    @Test
    void missingEdgeNodeIsExplicitError() {
        RepoLock.run(() -> CommitPush.run(store, store.head(), Map.of(RepoPaths.clusterYml(), """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                """.getBytes(StandardCharsets.UTF_8)), Set.of(), "test", "test"));
        for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                () -> wg.syncEdge(), () -> wg.setupNode("n2", null, "admin"), () -> wg.handshakeAge("n2"))) {
            IllegalStateException e = assertThrows(IllegalStateException.class, call);
            assertTrue(e.getMessage().contains("edgeNode"), e.getMessage());
        }
    }
}
