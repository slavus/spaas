package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.MemGit;
import org.junit.jupiter.api.Test;

class ChangeChecksTest {

    static ClusterState swarm(String n2) {
        return ClusterState.load(new MemGit()
                .put("cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nnetwork: swarm\n"
                        + "edgeNode: edge\nallowServicesOnEdge: true\n")
                .put("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n")
                .put("nodes/n2.yml", n2)
                .put("services/stari/app.yml", "name: stari\nnode: n2\ndomain: stari.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\nhostPort: 18000\n"));
    }

    static ServiceSpec spec(Integer hostPort) {
        return new ServiceSpec("app", "n2", Map.of(), "app.test.local", new ServiceSpec.Expose("web", 80), hostPort,
                null, List.of());
    }

    @Test
    void swarmAllowsRemoteNodes() {
        ClusterState s = swarm("name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n");
        NodeConfig n = ChangeChecks.preCheck("app", spec(18001), s);
        assertEquals("n2", n.name());

        // ista pravila za ne-edge node kao u WG načinu: wg IP i jedinstven host port
        ValidationException dup = assertThrows(ValidationException.class,
                () -> ChangeChecks.preCheck("app", spec(18000), s));
        assertEquals(List.of("HOST_PORT_DUPLICATE"), dup.violations().stream().map(Violation::code).toList());
        ClusterState noWg = swarm("name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\n");
        ValidationException e = assertThrows(ValidationException.class,
                () -> ChangeChecks.preCheck("app", spec(null), noWg));
        assertEquals(List.of("NODE_NO_WG"), e.violations().stream().map(Violation::code).toList());
    }
}
