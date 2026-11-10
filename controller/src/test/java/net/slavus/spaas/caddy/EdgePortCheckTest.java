package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.adopt.FirewallAudit;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.provision.BootstrapRenderer;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class EdgePortCheckTest {

    private static final String COMPOSE = "/srv/caddy/compose.yml";

    private static RecordingExecutor edge() {
        String ss = String.join("\n",
                "tcp   LISTEN 0 4096 0.0.0.0:5432 0.0.0.0:* users:((\"postgres\",pid=10,fd=3))",
                "tcp   LISTEN 0 4096 0.0.0.0:636 0.0.0.0:* users:((\"docker-proxy\",pid=11,fd=4))",
                "tcp   LISTEN 0 128 0.0.0.0:2222 0.0.0.0:* users:((\"sshd\",pid=1,fd=3))", "");
        String inspect = "/caddy-caddy-1\ttrue\t{\"636/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"636\"}]}\t{}\n";
        return new RecordingExecutor()
                .seed(COMPOSE, CaddyCompose.withL4Ports("services:\n  caddy:\n    image: spaas/caddy:0.5.0\n"
                        + "    ports:\n      - \"80:80\"\n      - \"8080:8080\"\n", List.of("636:636/tcp"))
                        .getBytes(StandardCharsets.UTF_8))
                .when(c -> c.equals(FirewallAudit.LISTENERS), () -> new ExecResult(0, ss, ""))
                .when(c -> c.equals(FirewallAudit.CONTAINERS), () -> new ExecResult(0, inspect, ""))
                .when(c -> c.equals(BootstrapRenderer.sshListenPortsCommand()), () -> new ExecResult(0, "2222\n", ""));
    }

    private static List<String> codes(List<Violation> v) {
        return v.stream().map(Violation::code).toList();
    }

    @Test
    void portsTakenByComposeHostDaemonOrSshdAreRejected() {
        var ex = edge();
        assertEquals(List.of("L4_PORT_IN_USE"), codes(EdgePortCheck.check(ex, 22, COMPOSE, "caddy-caddy-1",
                List.of("8080/tcp"))), "port starog Caddyja u composeu");
        assertEquals(List.of("L4_PORT_IN_USE"), codes(EdgePortCheck.check(ex, 22, COMPOSE, "caddy-caddy-1",
                List.of("5432/tcp"))), "postgres na hostu");
        assertEquals(List.of("L4_PORT_RESERVED"), codes(EdgePortCheck.check(ex, 22, COMPOSE, "caddy-caddy-1",
                List.of("2222/tcp"))), "stvarni port sshd-a iz revizije");
        // port koji već objavljuje spaas Caddy (L4 blok) i slobodan port prolaze; UDP s istim brojem nije sudar
        assertEquals(List.of(), EdgePortCheck.check(ex, 22, COMPOSE, "caddy-caddy-1",
                List.of("636/tcp", "7000/tcp", "5432/udp")));
    }
}
