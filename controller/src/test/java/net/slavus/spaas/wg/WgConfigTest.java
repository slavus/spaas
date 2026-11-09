package net.slavus.spaas.wg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class WgConfigTest {

    static final String KEY_A = "A".repeat(43) + "=";
    static final String KEY_B = "B".repeat(43) + "=";
    static final String SUBNET = "10.10.0.0/24";

    private static long count(String s, String sub) {
        return s.split(java.util.regex.Pattern.quote(sub), -1).length - 1;
    }

    @Test
    void edgeConfigHasPeerPerNodeWithSlash32() {
        String c = WgConfig.edge("10.10.0.1", SUBNET, List.of(
                new WgConfig.Peer("node-a", KEY_A, "10.10.0.2"),
                new WgConfig.Peer("node-b", KEY_B, "10.10.0.3")));
        assertTrue(c.contains("Address = 10.10.0.1/24"));
        assertTrue(c.contains("ListenPort = 51820"));
        assertTrue(c.contains("PostUp = wg set %i private-key /etc/wireguard/wg0.key"));
        assertEquals(2, count(c, "[Peer]"));
        assertTrue(c.contains("# node-a"));
        assertTrue(c.contains("PublicKey = " + KEY_A));
        assertTrue(c.contains("AllowedIPs = 10.10.0.2/32"));
        assertTrue(c.contains("AllowedIPs = 10.10.0.3/32"));
    }

    @Test
    void nodeConfigOnlyEdgePeerWithKeepalive() {
        String c = WgConfig.node("10.10.0.2", SUBNET, KEY_A, "edge.example.com");
        assertTrue(c.contains("Address = 10.10.0.2/24"));
        assertEquals(1, count(c, "[Peer]"));
        assertTrue(c.contains("PublicKey = " + KEY_A));
        assertTrue(c.contains("AllowedIPs = 10.10.0.1/32"));
        assertTrue(c.contains("Endpoint = edge.example.com:51820"));
        assertTrue(c.contains("PersistentKeepalive = 25"));
        // stalan port i na nodeu (syncconf ga inače ne bi zadržao)
        assertTrue(c.contains("ListenPort = 51820"));
    }

    @Test
    void noPrivateKeyInRenderedConfig() {
        String e = WgConfig.edge("10.10.0.1", SUBNET, List.of(new WgConfig.Peer("node-a", KEY_A, "10.10.0.2")));
        String n = WgConfig.node("10.10.0.2", SUBNET, KEY_A, "203.0.113.5");
        for (String c : List.of(e, n)) {
            assertFalse(c.matches("(?s).*PrivateKey\\s*=.*"));
            assertTrue(c.contains("/etc/wireguard/wg0.key"));
        }
    }

    @Test
    void rejectsInvalidPublicKey() {
        for (String bad : new String[] {"", "short=", "A".repeat(44), "A".repeat(42) + "==", "A".repeat(43) + "=\n",
                "A".repeat(42) + "!=", null}) {
            assertThrows(IllegalArgumentException.class,
                    () -> WgConfig.node("10.10.0.2", SUBNET, bad, "edge.example.com"), "key: " + bad);
            assertThrows(IllegalArgumentException.class,
                    () -> WgConfig.edge("10.10.0.1", SUBNET, List.of(new WgConfig.Peer("node-a", bad, "10.10.0.2"))));
        }
    }

    @Test
    void rejectsInvalidInputs() {
        var ok = new WgConfig.Peer("node-a", KEY_A, "10.10.0.2");
        // ime noda s novim redom ili neispravno
        assertThrows(IllegalArgumentException.class, () -> WgConfig.edge("10.10.0.1", SUBNET,
                List.of(new WgConfig.Peer("a\n[Peer]", KEY_A, "10.10.0.2"))));
        // IP izvan podmreže, mrežna, broadcast, edge
        for (String ip : new String[] {"10.11.0.2", "10.10.0.0", "10.10.0.255", "10.10.0.1", "x"}) {
            assertThrows(IllegalArgumentException.class, () -> WgConfig.edge("10.10.0.1", SUBNET,
                    List.of(new WgConfig.Peer("node-a", KEY_A, ip))), ip);
        }
        // dupli IP / ime
        assertThrows(IllegalArgumentException.class, () -> WgConfig.edge("10.10.0.1", SUBNET,
                List.of(ok, new WgConfig.Peer("node-b", KEY_B, "10.10.0.2"))));
        assertThrows(IllegalArgumentException.class, () -> WgConfig.edge("10.10.0.1", SUBNET,
                List.of(ok, new WgConfig.Peer("node-a", KEY_B, "10.10.0.3"))));
        // edge IP mora biti prva adresa
        assertThrows(IllegalArgumentException.class, () -> WgConfig.edge("10.10.0.5", SUBNET, List.of(ok)));
        // endpoint
        for (String ep : new String[] {"", "a b", "edge\nPostUp=x", "a:51820", "-bad.com", null}) {
            assertThrows(IllegalArgumentException.class,
                    () -> WgConfig.node("10.10.0.2", SUBNET, KEY_A, ep), "ep: " + ep);
        }
        // node IP
        assertThrows(IllegalArgumentException.class, () -> WgConfig.node("10.10.0.1", SUBNET, KEY_A, "e.com"));
        assertThrows(IllegalArgumentException.class, () -> WgConfig.node("10.99.0.2", SUBNET, KEY_A, "e.com"));
    }
}
