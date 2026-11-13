package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** {@code publicAddress} u {@code nodes/<n>.yml}: javna adresa (WireGuard endpoint edgea), bez nje vrijedi address. */
class NodeConfigPublicAddressTest {

    private static NodeConfig read(String yml) {
        return RepoYaml.read(yml.getBytes(StandardCharsets.UTF_8), NodeConfig.class);
    }

    @Test
    void publicEndpointFallsBackToAddress() {
        NodeConfig old = read("name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\n");
        assertEquals("203.0.113.1", old.publicEndpoint());
        NodeConfig installed = read("name: edge\naddress: host.docker.internal\npublicAddress: edge.example.hr\n"
                + "hostKey: SHA256:x\n");
        assertEquals("edge.example.hr", installed.publicEndpoint());
        assertTrue(new String(RepoYaml.write(installed), StandardCharsets.UTF_8)
                .contains("publicAddress: edge.example.hr"));
        assertFalse(new String(RepoYaml.write(old), StandardCharsets.UTF_8).contains("publicAddress"));
    }

    @Test
    void onlyReachableAddressesAreValid() {
        for (String ok : java.util.List.of("203.0.113.1", "10.213.92.10", "edge.example.hr", "e1")) {
            assertTrue(NodeConfig.isValidPublicAddress(ok), ok);
        }
        for (String bad : java.util.List.of("host.docker.internal", "localhost", "127.0.0.1", "0.0.0.0", "300.1.1.1",
                "a b", "edge:51820", "-edge", "a..b", "")) {
            assertFalse(NodeConfig.isValidPublicAddress(bad), bad);
        }
        assertThrows(RuntimeException.class, () -> read("name: e\naddress: x\npublicAddress: localhost\n"));
    }
}
