package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

class UpstreamsTest {

    static final NodeConfig EDGE = node("edge", "10.10.0.1");
    static final NodeConfig N2 = node("n2", "10.10.0.2");
    static final NodeConfig N3 = node("n3", "10.10.0.3");

    static NodeConfig node(String name, String wgIp) {
        return new NodeConfig(name, "1.2.3.4", 22, "root", "SHA256:x", wgIp, Map.of(), List.of(),
                NodeConfig.Mode.SSH, null);
    }

    static ClusterConfig cluster(Network net, ClusterConfig.NetworkMigration m) {
        return new ClusterConfig("c", "test.local", "a@test.local", null, ClusterConfig.TlsMode.INTERNAL, net,
                "edge", null, true, null, null, 0, null, null, null, null, null, null, null, m, null);
    }

    static ServiceSpec svc(String node) {
        return new ServiceSpec("app", node, Map.of(), "app.test.local", new ServiceSpec.Expose("web", 80), 18000,
                null, List.of());
    }

    @Test
    void swarmUsesContainerName() {
        ClusterConfig swarm = cluster(Network.SWARM, null);
        assertEquals(List.of("app-web-1:80"), Upstreams.of(svc("n2"), swarm, N2));
        assertEquals(List.of("app-web-1:80"), Upstreams.of(svc("edge"), swarm, EDGE));
        ClusterConfig wg = cluster(Network.WIREGUARD, null);
        assertEquals(List.of("10.10.0.2:18000"), Upstreams.of(svc("n2"), wg, N2));
        assertEquals(List.of("app-web-1:80"), Upstreams.of(svc("edge"), wg, EDGE));
    }

    @Test
    void dualDuringMigrationUntilNodeDone() {
        ClusterConfig.NetworkMigration m = new ClusterConfig.NetworkMigration("wireguard", "swarm", List.of("n3"),
                List.of("n2"), null, null, "ana", "2026-11-16T10:00:00Z");
        ClusterConfig c = cluster(Network.SWARM, m);

        assertEquals(List.of("app-web-1:80"), Upstreams.of(svc("n2"), c, N2));
        assertEquals(List.of("app-web-1:80", "10.10.0.3:18000"), Upstreams.of(svc("n3"), c, N3));
        assertEquals(List.of("app-web-1:80"), Upstreams.of(svc("edge"), c, EDGE));
        // povratak na WireGuard: wg upstream radi odmah
        ClusterConfig.NetworkMigration back = new ClusterConfig.NetworkMigration("swarm", "wireguard", List.of("n3"),
                List.of("n2"), null, null, "ana", "2026-11-16T10:00:00Z");
        assertEquals(List.of("10.10.0.3:18000"), Upstreams.of(svc("n3"), cluster(Network.WIREGUARD, back), N3));
    }

    @Test
    void convertingServiceInSwarmStaysOnWg() {
        ServiceSpec conv = new ServiceSpec("app", "n2", Map.of(), "app.test.local", new ServiceSpec.Expose("web", 80),
                18000, null, List.of(), new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/opt/app",
                        "app-old", List.of("compose.yml"), List.of()));
        assertEquals(List.of("10.10.0.2:18000"), Upstreams.of(conv, cluster(Network.SWARM, null), N2));
    }
}
