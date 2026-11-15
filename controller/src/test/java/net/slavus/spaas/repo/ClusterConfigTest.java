package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClusterConfigTest {

    private static final String BASE = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            edgeNode: edge
            """;

    private static ClusterConfig read(String yaml) {
        return RepoYaml.read(yaml.getBytes(StandardCharsets.UTF_8), ClusterConfig.class);
    }

    @Test
    void adminIpsReadAndOldClusterYmlStillReadable() {
        assertEquals(List.of(), read(BASE).adminIps());
        assertEquals(List.of("192.0.2.10", "2001:db8::/32"),
                read(BASE + "adminIps: [192.0.2.10, \"2001:db8::/32\"]\n").adminIps());
    }

    @Test
    void invalidAdminIpRejected() {
        var e = assertThrows(RuntimeException.class, () -> read(BASE + "adminIps: [example.com]\n"));
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        assertTrue(t.getMessage().contains("adminIps"), t.getMessage());
    }

    @Test
    void unknownDefaultLanguageFallsBackToHr() {
        assertEquals("hr", read(BASE).defaultLanguage());
        assertEquals("ar", read(BASE + "defaultLanguage: ar\n").defaultLanguage());
        // ručno upisana nepoznata vrijednost ne ruši učitavanje klastera
        assertEquals("hr", read(BASE + "defaultLanguage: klingon\n").defaultLanguage());
        assertEquals("hr", read(BASE + "defaultLanguage: EN\n").defaultLanguage());
    }

    @Test
    void gatewayNetworkLegacyDefaultAndNewInstalls() {
        // postojeći klaster bez zapisa ostaje na mreži edge i ništa se ne dopisuje u cluster.yml
        ClusterConfig legacy = read(BASE);
        assertEquals("edge", legacy.gatewayNetworkName());
        assertEquals("/services", legacy.basePath());
        String yaml = new String(RepoYaml.write(legacy), StandardCharsets.UTF_8);
        assertTrue(!yaml.contains("gatewayNetwork"), yaml);
        // novi klaster zapisuje spaas-network
        ClusterConfig fresh = read(BASE + "gatewayNetwork: spaas-network\n");
        assertEquals("spaas-network", fresh.gatewayNetworkName());
        assertEquals("spaas-network", ClusterConfig.DEFAULT_GATEWAY_NETWORK);
        assertEquals("/apps", ClusterConfig.DEFAULT_BASE_PATH);
        assertEquals("spaas-network", legacy.withGatewayNetwork("spaas-network").gatewayNetworkName());
        assertThrows(RuntimeException.class, () -> read(BASE + "gatewayNetwork: internal\n"));
        assertThrows(RuntimeException.class, () -> read(BASE + "gatewayNetwork: \"a b\"\n"));
        // samo poznate mreže gatewaya: host, bridge, none, default i ostale ne
        for (String n : java.util.List.of("host", "bridge", "none", "default", "moja-mreza")) {
            assertThrows(RuntimeException.class, () -> read(BASE + "gatewayNetwork: " + n + "\n"), n);
        }
        assertEquals("edge", read(BASE + "gatewayNetwork: edge\n").gatewayNetworkName());
        // overlay ne smije uzeti ime nijedne mreže gatewaya
        assertThrows(IllegalArgumentException.class,
                () -> new ClusterConfig.Swarm(null, null, null, "spaas-network"));
    }

    @Test
    void emptyAdminIpsNotWritten() {
        String yaml = new String(RepoYaml.write(read(BASE)), StandardCharsets.UTF_8);
        assertTrue(!yaml.contains("adminIps"), yaml);
    }
    @Test
    void swarmDefaultsMigrationAndFormatVersion() {
        ClusterConfig plain = read(BASE);
        assertEquals(null, plain.swarm());
        assertEquals(new ClusterConfig.Swarm("10.248.0.0/16", "10.249.0.0/24", 1370, "spaas-overlay"),
                plain.swarmSettings());
        assertEquals(null, plain.networkMigration());
        assertEquals(null, plain.formatVersion());
        // bez zapisa u cluster.yml nema ni ključeva pri pisanju
        String written = new String(RepoYaml.write(plain), StandardCharsets.UTF_8);
        assertTrue(!written.contains("swarm") && !written.contains("networkMigration"), written);

        ClusterConfig c = read(BASE + """
                network: swarm
                formatVersion: 2
                swarm:
                  mtu: 1400
                  clusterId: abc123
                networkMigration:
                  from: wireguard
                  to: swarm
                  pending: [n3]
                  done: [n2]
                  startedBy: ana
                  startedAt: "2026-11-16T10:00:00Z"
                """);
        assertEquals(new ClusterConfig.Swarm("10.248.0.0/16", "10.249.0.0/24", 1400, "spaas-overlay", "abc123"),
                c.swarm());
        assertEquals(2, c.formatVersion());
        assertTrue(c.networkMigration().toSwarm());
        assertTrue(c.networkMigration().isDone("n2"));
        assertEquals(List.of("n3"), c.networkMigration().pending());
        assertEquals(c, read(new String(RepoYaml.write(c), StandardCharsets.UTF_8)));

        // vrijednosti idu u naredbe na nodeu
        assertThrows(Exception.class, () -> read(BASE + "swarm:\n  overlay: \"x; rm -rf /\"\n"));
        assertThrows(Exception.class, () -> read(BASE + "swarm:\n  addrPool: 10.0.0.0\n"));
        assertThrows(Exception.class, () -> read(BASE + "swarm:\n  mtu: 100\n"));
    }
}
