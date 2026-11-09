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

    static ServiceSpec adopted(String name, String node, ServiceSpec.Adoption.State state, List<String> ports) {
        return new ServiceSpec(name, node, null, null, null, null, null, null,
                new ServiceSpec.Adoption(state, "/opt/" + name, name, List.of("compose.yml"), ports));
    }

    @Test
    void portsOfAdoptedServicesNotYetManagedAreExcluded() {
        List<ServiceSpec> services = List.of(
                adopted("a", "n2", ServiceSpec.Adoption.State.UNMANAGED,
                        List.of("18000:80", "127.0.0.1:18001-18002:81/tcp", "${P:-18003}:80", "${Q}:80", "80")),
                adopted("b", "n2", ServiceSpec.Adoption.State.CONVERTING, List.of("[::1]:18004:80")),
                // usklađen servis više ne objavljuje izvorne portove
                adopted("c", "n2", ServiceSpec.Adoption.State.MANAGED, List.of("18005:80")),
                adopted("d", "n3", ServiceSpec.Adoption.State.UNMANAGED, List.of("18005:80")));

        assertEquals(18005, HostPorts.allocate(cluster(0), services, "n2", java.util.Set.of()));
        assertEquals(18006, HostPorts.allocate(cluster(0), services, "n2", java.util.Set.of(18005)));
    }

    @Test
    void hostPortsOfPublishEntries() {
        assertEquals(java.util.Set.of(8080), HostPorts.hostPorts("8080:80"));
        assertEquals(java.util.Set.of(8080), HostPorts.hostPorts("0.0.0.0:8080:80/udp"));
        assertEquals(java.util.Set.of(8000, 8001, 8002), HostPorts.hostPorts("8000-8002:80-82"));
        assertEquals(java.util.Set.of(5432), HostPorts.hostPorts("${DB_PORT:-5432}:5432"));
        assertEquals(java.util.Set.of(), HostPorts.hostPorts("${DB_PORT}:5432"));
        assertEquals(java.util.Set.of(), HostPorts.hostPorts("5432"));
        assertEquals(java.util.Set.of(9000), HostPorts.hostPorts(java.util.Map.of("target", 80, "published", "9000")));
        assertEquals(java.util.Set.of(), HostPorts.hostPorts(java.util.Map.of("target", 80)));
    }
}
