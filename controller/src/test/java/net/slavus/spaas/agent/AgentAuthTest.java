package net.slavus.spaas.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentAuthTest {

    static final long NOW = 1_800_000_000L;
    static final byte[] KEY = "a2V5LW5vZGEtbjEtMzItYmFqdGEtbmFzdW1pY25vLXh4eA==".getBytes(StandardCharsets.UTF_8);
    static final byte[] BODY = "tijelo".getBytes(StandardCharsets.UTF_8);

    final Map<String, AgentAuth.NodeInfo> nodes = new HashMap<>(Map.of(
            "n1", new AgentAuth.NodeInfo(true, "10.10.0.2"),
            "n2", new AgentAuth.NodeInfo(false, "10.10.0.3")));
    final Map<String, byte[]> keys = new HashMap<>(Map.of("n1", KEY, "n2", KEY));
    final AgentAuth auth = new AgentAuth(nodes::get, keys::get);

    static String sig(long ts, byte[] body) {
        return AgentAuth.sign(KEY, Long.toString(ts), body);
    }

    @Test
    void validSignature() {
        String s = sig(NOW, BODY);
        assertTrue(s.matches("v1=[0-9a-f]{64}"), s);
        assertEquals(AgentAuth.Result.OK, auth.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW));
        // tijelo, ts i ključ ulaze u potpis
        assertEquals(AgentAuth.Result.BAD_SIGNATURE, auth.verify("n1", Long.toString(NOW),
                sig(NOW, "drugo".getBytes(StandardCharsets.UTF_8)), BODY, "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.BAD_SIGNATURE, auth.verify("n1", Long.toString(NOW + 1), s, BODY,
                "10.10.0.2", NOW));
        // IPv4 preko IPv6 utičnice
        assertEquals(AgentAuth.Result.OK, auth.verify("n1", Long.toString(NOW + 2), sig(NOW + 2, BODY), BODY,
                "::ffff:10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.UNKNOWN_NODE, auth.verify("n9", Long.toString(NOW), s, BODY, "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.UNKNOWN_NODE, auth.verify("../n1", Long.toString(NOW), s, BODY, "10.10.0.2",
                NOW));
        assertEquals(AgentAuth.Result.NOT_AGENT, auth.verify("n2", Long.toString(NOW), s, BODY, "10.10.0.3", NOW));
        assertEquals(AgentAuth.Result.IP_MISMATCH, auth.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.3", NOW));
        // agent bez ključa u repou
        keys.remove("n1");
        assertEquals(AgentAuth.Result.BAD_SIGNATURE, auth.verify("n1", Long.toString(NOW + 3), sig(NOW + 3, BODY),
                BODY, "10.10.0.2", NOW));
    }

    /** Potpis se uspoređuje kao bajtovi u konstantnom vremenu; neispravan oblik je samo krivi potpis, bez iznimke. */
    @Test
    void constantTimeCompare() {
        String good = sig(NOW, BODY);
        char last = good.charAt(good.length() - 1);
        String lastWrong = good.substring(0, good.length() - 1) + (last == '0' ? '1' : '0');
        String firstWrong = "v1=" + (good.charAt(3) == '0' ? '1' : '0') + good.substring(4);
        for (String s : new String[] {lastWrong, firstWrong, good.substring(0, 40), good + "00", "v1=xyz",
                good.substring(3), "v2=" + good.substring(3), "", "v1="}) {
            assertEquals(AgentAuth.Result.BAD_SIGNATURE,
                    auth.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW), s);
        }
        assertTrue(AgentAuth.equal(new byte[] {1, 2, 3}, new byte[] {1, 2, 3}));
        assertTrue(!AgentAuth.equal(new byte[] {1, 2, 3}, new byte[] {1, 2}));
        // velika slova hex-a su isti potpis
        assertEquals(AgentAuth.Result.OK, auth.verify("n1", Long.toString(NOW), "v1=" + good.substring(3)
                .toUpperCase(java.util.Locale.ROOT), BODY, "10.10.0.2", NOW));
    }

    /**
     * Zadnji prihvaćeni timestamp po nodeu preživljava restart: snimljen zahtjev ne prolazi u novom procesu ni unutar
     * ±300 s (u istom procesu ga hvata predmemorija potpisa, pa više zahtjeva u istoj sekundi i dalje prolazi).
     */
    @Test
    void replayAfterRestartRefused(@org.junit.jupiter.api.io.TempDir java.nio.file.Path state) {
        AgentAuth before = new AgentAuth(nodes::get, keys::get, ip -> true, state);
        byte[] other = "drugo".getBytes(StandardCharsets.UTF_8);
        String s = sig(NOW, BODY);
        assertEquals(AgentAuth.Result.OK, before.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.OK, before.verify("n1", Long.toString(NOW), sig(NOW, other), other,
                "10.10.0.2", NOW));

        AgentAuth after = new AgentAuth(nodes::get, keys::get, ip -> true, state);
        assertEquals(AgentAuth.Result.REPLAY, after.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW + 5));
        assertEquals(AgentAuth.Result.REPLAY, after.verify("n1", Long.toString(NOW - 1), sig(NOW - 1, BODY), BODY,
                "10.10.0.2", NOW + 5));
        assertEquals(AgentAuth.Result.OK, after.verify("n1", Long.toString(NOW + 1), sig(NOW + 1, BODY), BODY,
                "10.10.0.2", NOW + 5));
    }

    @Test
    void replayDetected() {
        String s = sig(NOW, BODY);
        assertEquals(AgentAuth.Result.OK, auth.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.REPLAY, auth.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW + 10));
        // krivotvoreni zahtjev ne puni predmemoriju ponavljanja
        String forged = "v1=" + "0".repeat(64);
        assertEquals(AgentAuth.Result.BAD_SIGNATURE,
                auth.verify("n1", Long.toString(NOW), forged, BODY, "10.10.0.2", NOW));
        assertEquals(1, auth.replaySize());
        // nakon 10 min potpis ispada iz predmemorije, ali je tada ionako zastario
        assertEquals(AgentAuth.Result.STALE, auth.verify("n1", Long.toString(NOW), s, BODY, "10.10.0.2", NOW + 601));
        assertEquals(0, auth.replaySize());
        // najviše 10 000 zapisa
        for (int i = 0; i < AgentAuth.REPLAY_MAX + 50; i++) {
            byte[] b = ("b" + i).getBytes(StandardCharsets.UTF_8);
            assertEquals(AgentAuth.Result.OK,
                    auth.verify("n1", Long.toString(NOW), sig(NOW, b), b, "10.10.0.2", NOW));
        }
        assertEquals(AgentAuth.REPLAY_MAX, auth.replaySize());
    }

    @Test
    void staleTimestamp() {
        assertEquals(AgentAuth.Result.OK, auth.verify("n1", Long.toString(NOW - 300), sig(NOW - 300, BODY), BODY,
                "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.OK, auth.verify("n1", Long.toString(NOW + 300), sig(NOW + 300, BODY), BODY,
                "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.STALE, auth.verify("n1", Long.toString(NOW - 301), sig(NOW - 301, BODY), BODY,
                "10.10.0.2", NOW));
        assertEquals(AgentAuth.Result.STALE, auth.verify("n1", Long.toString(NOW + 301), sig(NOW + 301, BODY), BODY,
                "10.10.0.2", NOW));
        for (String ts : new String[] {"", "abc", "1e9", "-5", "99999999999999999999", " 1800000000"}) {
            assertEquals(AgentAuth.Result.STALE, auth.verify("n1", ts, sig(NOW, BODY), BODY, "10.10.0.2", NOW), ts);
        }
    }
}
