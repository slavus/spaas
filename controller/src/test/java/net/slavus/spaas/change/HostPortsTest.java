package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

class HostPortsTest {

    static ClusterConfig cluster(int start) {
        return new ClusterConfig("c", "example.com", "a@example.com", null, null, ClusterConfig.Network.WIREGUARD,
                "edge", null, false, null, null, start);
    }

    static ServiceSpec svc(String name, String node, Integer hostPort) {
        return new ServiceSpec(name, node, null, name + ".example.com", new ServiceSpec.Expose("app", 80), hostPort,
                null, null);
    }

    @Test
    void firstPortIsHostPortStart() {
        assertEquals(18000, HostPorts.allocate(cluster(0), List.of(), "n2"));
        assertEquals(20000, HostPorts.allocate(cluster(20000), List.of(), "n2"));
    }

    @Test
    void hostPortsDoNotCollideOnSameNode() {
        List<ServiceSpec> services = List.of(svc("a", "n2", 18000), svc("b", "n2", 18002), svc("c", "n2", null));

        assertEquals(18001, HostPorts.allocate(cluster(0), services, "n2"));
        assertEquals(18003, HostPorts.allocate(cluster(0),
                List.of(svc("a", "n2", 18000), svc("b", "n2", 18001), svc("c", "n2", 18002)), "n2"));
    }

    @Test
    void hostPortReusedAcrossDifferentNodes() {
        List<ServiceSpec> services = List.of(svc("a", "n2", 18000), svc("b", "n3", 18001));

        assertEquals(18000, HostPorts.allocate(cluster(0), services, "n3"));
        assertEquals(18001, HostPorts.allocate(cluster(0), services, "n2"));
    }

    @Test
    void exhaustedRangeIsValidationError() {
        List<ServiceSpec> services = new ArrayList<>();
        for (int p = 32760; p <= HostPorts.MAX; p++) {
            services.add(svc("s" + p, "n2", p));
        }

        ValidationException e = assertThrows(ValidationException.class,
                () -> HostPorts.allocate(cluster(32760), services, "n2"));
        assertEquals(List.of("HOST_PORTS_EXHAUSTED"), e.violations().stream().map(Violation::code).toList());
        assertEquals(32760, HostPorts.allocate(cluster(32760), services, "n3"));
    }
}
