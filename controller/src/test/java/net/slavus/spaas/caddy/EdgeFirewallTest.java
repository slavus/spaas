package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.NodeConfig;
import org.junit.jupiter.api.Test;

class EdgeFirewallTest {

    private static NodeConfig edge(List<String> firewallAllow, List<String> l4Allow) {
        return new NodeConfig("edge", "203.0.113.1", 22, "root", "SHA256:x", null, Map.of(), List.of(),
                NodeConfig.Mode.SSH, "/srv", null, null, null, NodeConfig.ORIGIN_SPAAS, firewallAllow, null, null, null,
                null, "deny", null, null, null, null, l4Allow);
    }

    private static byte[] caddyfile(String... servers) {
        StringBuilder sb = new StringBuilder("{\n\tlayer4 {\n");
        for (String s : servers) sb.append("\t\t").append(s).append(" {\n\t\t}\n");
        sb.append("\t}\n}\n").append(CaddyfileRenderer.MARKER).append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void watcherDriftReportsMissingAndExtraL4Keys() {
        // 636 je L4 i u l4Allow; 2222 je pushan bez l4Allow; 5000 je ostao u l4Allow bez rute; 8080 iz revizije
        var d = EdgeFirewall.drift(edge(List.of("8080/tcp", "2223/tcp"), List.of("636/tcp", "5000/tcp")),
                caddyfile("tcp/:636", "tcp/:2222", "tcp/:2223"));
        assertEquals(List.of("2222/tcp"), d.missing());
        assertEquals(List.of("5000/tcp"), d.extra());
        var clean = EdgeFirewall.drift(edge(null, List.of("636/tcp")), caddyfile("tcp/:636"));
        assertEquals(List.of(), clean.missing());
        assertEquals(List.of(), clean.extra());
    }
}
