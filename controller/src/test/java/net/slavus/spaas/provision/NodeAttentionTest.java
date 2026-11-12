package net.slavus.spaas.provision;

import static net.slavus.spaas.provision.NodesFixture.exit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.wg.WireguardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NodeAttentionTest {

    @TempDir Path tmp;
    NodesFixture f;
    ProfileDriftService drift;
    NodeAttention attention;

    @BeforeEach
    void setUp() throws Exception {
        f = new NodesFixture(tmp);
        f.commitScripts("n1", "n2");
        drift = new ProfileDriftService(f.store, f.executors, f.jobs, f.audit, f.ds, f.ops, () -> NodesFixture.KEY);
        WireguardService wg = new WireguardService(f.store, f.executors, f.audit);
        long now = Instant.now().getEpochSecond();
        // n1: zadnji handshake prije 10 min; n2: prije 20 s
        f.node("edge").when("wg show wg0 latest-handshakes", NodesFixture.ok(NodesFixture.N1_PUB + "\t" + (now - 600)
                + "\n" + NodesFixture.N2_PUB + "\t" + (now - 20) + "\n"));
        // Task 9 daje stanje ažuriranja OS-a kroz OsUpdateHints
        OsUpdateHints hints = node -> node.equals("n2") ? Optional.of(new OsUpdateHints.Hint(3, true))
                : node.equals("n1") ? Optional.of(new OsUpdateHints.Hint(0, false)) : Optional.empty();
        attention = new NodeAttention(f.store, drift, wg, List.of(hints));
    }

    static List<String> kinds(List<NodeAttention.Issue> issues) {
        return issues.stream().map(NodeAttention.Issue::kind).toList();
    }

    @Test
    void attentionForStaleHandshakeUpdatesAndReboot() {
        Map<String, List<NodeAttention.Issue>> all = attention.all();

        assertEquals(List.of("wg-handshake"), kinds(all.get("n1")));
        assertTrue(all.get("n1").get(0).message().contains("10 min"), all.get("n1").get(0).message());
        assertEquals(List.of("security-updates", "reboot-required"), kinds(all.get("n2")));
        assertTrue(all.get("n2").get(0).message().contains("3"), all.get("n2").get(0).message());
        // edge nema handshake sam sa sobom
        assertEquals(List.of(), all.get("edge"));
        assertEquals(kinds(all.get("n2")), kinds(attention.issues("n2")));
    }

    @Test
    void edgeProblemsAreEdgeAttention() {
        net.slavus.spaas.wg.EdgeProblems problems = new net.slavus.spaas.wg.EdgeProblems();
        attention.setEdgeProblems(problems);
        problems.set("wg-route:192.168.5.0/24", "Podmreža 192.168.5.0/24 iza vanjskog peera nema rutu na edgeu");
        var all = attention.all();
        assertTrue(all.get("edge").contains(new NodeAttention.Issue("wg-route", "warn",
                "Podmreža 192.168.5.0/24 iza vanjskog peera nema rutu na edgeu", "192.168.5.0/24")),
                all.get("edge").toString());
        assertTrue(all.get("n1").stream().noneMatch(i -> i.kind().equals("wg-route")));
    }

    @Test
    void metricsAttentionIsNodeAttention() {
        attention.metrics = (n, edge) -> edge ? List.of(new NodeAttention.Issue("cert-expiring", "warn",
                "certifikat a.hr istječe za 5 dana", "a.hr")) : n.equals("n2")
                ? List.of(new NodeAttention.Issue("node-disk", "error", "disk / 95 % (prag 90 %)", "/")) : List.of();

        var all = attention.all();

        assertTrue(kinds(all.get("edge")).contains("cert-expiring"), all.get("edge").toString());
        assertTrue(kinds(all.get("n2")).contains("node-disk"), all.get("n2").toString());
        assertTrue(kinds(all.get("n1")).stream().noneMatch(k -> k.startsWith("node-") || k.startsWith("cert")));
        assertTrue(kinds(attention.issues("n2")).contains("node-disk"));
    }

    @Test
    void metricsAttentionFailureHasOwnKindAndFixedMessage() {
        attention.metrics = (n, edge) -> {
            throw new IllegalStateException("[SQLITE_BUSY] /data/state/metrics.db tajni detalj");
        };
        var issue = attention.issues("n1").stream().filter(i -> i.kind().equals("metrics-attention-failed"))
                .findFirst().orElseThrow();
        assertEquals("info", issue.severity());
        assertEquals("pažnja iz metrika nije dostupna (baza metrika)", issue.message());
        // ne sudara se s metrics-unavailable iz stanja kolektora
        assertTrue(kinds(attention.issues("n1")).stream().noneMatch("metrics-unavailable"::equals));
    }

    @Test
    void driftCheckErrorIsNodeAttention() {
        attention.driftCheckError = n -> n.equals("n1") ? "Provjera noda n1 nije uspjela: host ključ" : null;

        assertTrue(attention.issues("n1").contains(new NodeAttention.Issue("drift-check-failed", "warn",
                "Provjera noda n1 nije uspjela: host ključ")));
        assertTrue(kinds(attention.issues("n2")).stream().noneMatch("drift-check-failed"::equals));
    }

    @Test
    void profileDriftIsAttention() {
        f.node("n1").seed(ProfileDriftService.SHA_FILE, (NodesFixture.sha256(f.repo("bootstrap/n1.sh")) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        f.node("n1").when("--check", exit(3, "{\"step\":\"sysctl\",\"item\":\"vm.swappiness\",\"want\":\"10\","
                + "\"have\":\"60\"}\n"));
        drift.check("n1");

        List<String> n1 = kinds(attention.issues("n1"));

        assertTrue(n1.contains("profile-drift"), n1.toString());
    }

    @Test
    void staleScriptIsAttention() {
        // n2: označen nakon promjene ključeva; n1: skripta u gitu s opozvanim ključem (bez oznake)
        f.commit(Map.of("nodes/n2.yml", "name: n2\naddress: 203.0.113.3\nhostKey: SHA256:b\nwgIp: 10.10.0.3\n"
                + "origin: spaas\nprofiles: [db]\nos: {id: rocky, version: \"9.4\", family: rhel}\n"
                + "scriptStale: \"promjena ključeva klastera: nema hooka\"\n"));
        f.commit(Map.of("cluster/ssh-keys/alice.pub", ClusterKeysTest.ALICE + "\n"));
        f.commitScripts("n1");
        f.commit(Map.of(ClusterKeys.REVOKED, ClusterKeys.fingerprint(ClusterKeysTest.ALICE) + " alice\n"));

        Map<String, List<NodeAttention.Issue>> all = attention.all();

        for (String n : List.of("n1", "n2")) {
            NodeAttention.Issue i = all.get(n).stream().filter(x -> x.kind().equals("script-stale")).findFirst()
                    .orElseThrow(() -> new AssertionError(n + ": " + all.get(n)));
            assertEquals("error", i.severity());
            assertTrue(i.message().startsWith(StaleScript.MESSAGE), i.message());
        }
        assertTrue(all.get("n2").stream().anyMatch(i -> i.message().contains("nema hooka")));
        assertEquals(List.of(), all.get("edge"));
    }

    @Test
    void nodeWithWgIpButNoPeerKeyIsAttention() {
        f.commit(Map.of("nodes/n3.yml", "name: n3\naddress: 203.0.113.4\nhostKey: SHA256:c\nwgIp: 10.10.0.4\n"));

        Map<String, List<NodeAttention.Issue>> all = attention.all();

        NodeAttention.Issue i = all.get("n3").stream().filter(x -> x.kind().equals("wg-peer-missing")).findFirst()
                .orElseThrow(() -> new AssertionError(all.get("n3").toString()));
        assertEquals("error", i.severity());
        assertTrue(i.message().contains("wireguard/peers/n3.pub"), i.message());
        // nodeovi s ključem i edge nemaju tu stavku
        for (String n : List.of("edge", "n1", "n2")) {
            assertTrue(all.get(n).stream().noneMatch(x -> x.kind().equals("wg-peer-missing")), n);
        }
    }

    @Test
    void unreachableEdgeReportedNotThrown() {
        f.unreachable.add("edge");
        List<NodeAttention.Issue> n1 = attention.issues("n1");
        assertEquals(List.of("wg-handshake"), kinds(n1));
        assertTrue(n1.get(0).message().contains("nije provjeren"), n1.get(0).message());
    }

    @Test
    void hundredNodesOneEdgeCall() {
        Map<String, String> files = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 100; i++) {
            String n = "w" + i;
            files.put("nodes/" + n + ".yml", "name: " + n + "\naddress: 198.51.100." + (i + 1) + "\nhostKey: SHA256:w\n"
                    + "wgIp: 10.10.1." + (i + 1) + "\n");
            files.put("wireguard/peers/" + n + ".pub", String.format("W%042d=", i) + "\n");
            f.nodes.put(n, new net.slavus.spaas.testsupport.RecordingExecutor());
        }
        f.commit(files);

        Map<String, List<NodeAttention.Issue>> all = attention.all();
        attention.all();
        attention.issues("w5");

        assertEquals(103, all.size());
        assertEquals(1, f.node("edge").commands().stream().filter(c -> c.equals("wg show wg0 latest-handshakes"))
                .count(), "jedan wg show na edgeu (keš)");
        assertEquals(List.of("wg-handshake"), kinds(all.get("w5")));
    }

    @Test
    void edgeFailureCachedOnce() {
        f.unreachable.add("edge");
        attention.issues("n1");
        attention.issues("n2");
        f.unreachable.remove("edge");
        // greška edgea je u kešu: nema novog pokušaja do isteka
        assertTrue(attention.issues("n2").get(0).message().contains("nije provjeren"));
        assertTrue(f.node("edge").commands().isEmpty());
    }

    @Test
    void handshakeAgesForNodeList() {
        NodeAttention.HandshakeView v = attention.handshakes();

        assertEquals(null, v.error());
        long n1 = v.ages().get("n1");
        assertTrue(n1 >= 600 && n1 < 660, String.valueOf(n1));
        assertTrue(v.ages().get("n2") < 60, String.valueOf(v.ages().get("n2")));
        // edge nema handshake sam sa sobom
        assertTrue(!v.ages().containsKey("edge"), v.ages().toString());
        // isti keš kao pažnja: jedan wg show
        attention.all();
        assertEquals(1, f.node("edge").commands().stream().filter(c -> c.equals("wg show wg0 latest-handshakes"))
                .count());
    }

    @Test
    void handshakeAgesNullWithoutHandshakeAndErrorWhenEdgeUnreachable() throws Exception {
        NodesFixture g = new NodesFixture(java.nio.file.Files.createDirectories(tmp.resolve("g")));
        g.commitScripts("n1", "n2");
        // n1: handshake nikad (0), n2: nema ga u izlazu
        g.node("edge").when("wg show wg0 latest-handshakes", NodesFixture.ok(NodesFixture.N1_PUB + "\t0\n"));
        NodeAttention a = new NodeAttention(g.store, new ProfileDriftService(g.store, g.executors, g.jobs, g.audit,
                g.ds, g.ops, () -> NodesFixture.KEY), new WireguardService(g.store, g.executors, g.audit),
                List.<OsUpdateHints>of());
        NodeAttention.HandshakeView v = a.handshakes();
        assertTrue(v.ages().containsKey("n1") && v.ages().get("n1") == null, v.ages().toString());
        assertTrue(v.ages().containsKey("n2") && v.ages().get("n2") == null, v.ages().toString());

        NodeAttention other = new NodeAttention(f.store, drift, new WireguardService(f.store, f.executors, f.audit),
                List.<OsUpdateHints>of());
        f.unreachable.add("edge");
        NodeAttention.HandshakeView down = other.handshakes();
        assertTrue(down.error() != null && !down.error().isBlank());
        assertTrue(down.ages().isEmpty());
    }
}
