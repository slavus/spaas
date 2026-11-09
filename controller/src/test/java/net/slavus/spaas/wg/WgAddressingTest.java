package net.slavus.spaas.wg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class WgAddressingTest {

    @Test
    void edgeIsFirstAddress() {
        assertEquals("10.10.0.1", WgAddressing.edgeIp("10.10.0.0/24"));
    }

    @Test
    void allocatesFirstFreeSkippingEdgeAndUsed() {
        assertEquals("10.10.0.2", WgAddressing.allocate("10.10.0.0/24", List.of()));
        assertEquals("10.10.0.4", WgAddressing.allocate("10.10.0.0/24", List.of("10.10.0.2", "10.10.0.3")));
        assertEquals("10.10.0.2", WgAddressing.allocate("10.10.0.0/24", List.of("10.10.0.4")));
    }

    @Test
    void rejectsFullSubnet() {
        // /30: .1 edge, .2 i .3 su hostovi? .3 je broadcast, pa su slobodni samo .1 i .2
        var ex = assertThrows(IllegalStateException.class,
                () -> WgAddressing.allocate("10.10.0.0/30", List.of("10.10.0.1", "10.10.0.2")));
        assertEquals(true, ex.getMessage().startsWith("WireGuard podmreža je puna"));
    }

    @Test
    void supportsLargerSubnets() {
        assertEquals("10.10.1.0", WgAddressing.allocate("10.10.0.0/22",
                java.util.stream.IntStream.rangeClosed(1, 255).mapToObj(i -> "10.10.0." + i).toList()));
        assertEquals("10.10.3.254", WgAddressing.allocate("10.10.0.0/22",
                java.util.stream.IntStream.range(1, 1022)
                        .mapToObj(i -> WgAddressing.toString(WgAddressing.parse("10.10.0.0") + i)).toList()));
    }

    @Test
    void rejectsInvalidSubnetAndIps() {
        assertThrows(IllegalArgumentException.class, () -> WgAddressing.edgeIp("10.10.0.0"));
        assertThrows(IllegalArgumentException.class, () -> WgAddressing.edgeIp("10.10.0.1/24"));
        assertThrows(IllegalArgumentException.class, () -> WgAddressing.edgeIp("10.10.0.0/31"));
        assertThrows(IllegalArgumentException.class, () -> WgAddressing.edgeIp("10.10.0.0/7"));
        assertThrows(IllegalArgumentException.class, () -> WgAddressing.edgeIp("10.10.0.256/24"));
        assertThrows(IllegalArgumentException.class, () -> WgAddressing.edgeIp("10.10.0.0/24\nX"));
        assertThrows(IllegalArgumentException.class,
                () -> WgAddressing.allocate("10.10.0.0/24", List.of("junk")));
    }
}
