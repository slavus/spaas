package net.slavus.spaas.net;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class SwarmOpsTest {

    static final String TOKEN = "SWMTKN-1-3pu6hszjas19xyp7ghgosyx9k8atbfcr8p2is99znpy26u2lkl-1awxwuwd3z9j1z3puu7rcgdbx";

    @Test
    void commandsExact() {
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker swarm join-token -q worker", new ExecResult(0, TOKEN + "\n", ""))
                .when("docker info --format '{{json .Swarm}}'", new ExecResult(0, "{\"NodeID\":\"abc\","
                        + "\"LocalNodeState\":\"active\",\"ControlAvailable\":true,\"Cluster\":{\"ID\":\"clu1\"}}\n",
                        ""));

        assertEquals(new SwarmOps.SwarmInfo("active", "clu1", "abc", true), SwarmOps.info(ex));
        assertEquals(TOKEN, SwarmOps.init(ex, "10.10.0.1", "10.248.0.0/16"));
        SwarmOps.join(ex, TOKEN, "10.10.0.1", "10.10.0.2");
        SwarmOps.leave(ex, false);
        SwarmOps.leave(ex, true);
        SwarmOps.ensureOverlay(ex, ClusterConfig.Swarm.DEFAULTS);
        SwarmOps.removeOverlay(ex, "spaas-overlay");
        SwarmOps.rotateJoinToken(ex);

        assertEquals(List.of(
                "docker info --format '{{json .Swarm}}'",
                "docker swarm init --advertise-addr 10.10.0.1 --listen-addr 10.10.0.1:2377 --data-path-addr 10.10.0.1"
                        + " --default-addr-pool 10.248.0.0/16 >/dev/null",
                "docker swarm join-token -q worker",
                "docker swarm join --token \"$(cat)\" --advertise-addr 10.10.0.2 --listen-addr 10.10.0.2:2377"
                        + " --data-path-addr 10.10.0.2 10.10.0.1:2377",
                "docker swarm leave",
                "docker swarm leave --force",
                "docker network inspect --format '{{.Driver}} {{.Scope}} {{.Attachable}}' spaas-overlay 2>/dev/null",
                "docker network create -d overlay --attachable --subnet 10.249.0.0/24"
                        + " --opt com.docker.network.driver.mtu=1370 spaas-overlay",
                "! docker network inspect spaas-overlay >/dev/null 2>&1 || docker network rm spaas-overlay",
                "docker swarm join-token --rotate -q worker >/dev/null"),
                ex.commands());
        // token samo kroz stdin, nikad u naredbi
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(TOKEN)));
        assertEquals(TOKEN, new String(ex.stdins().get(0).getValue(), StandardCharsets.UTF_8));

        // greška ne nosi token
        RecordingExecutor bad = new RecordingExecutor().when("docker swarm join", new ExecResult(1, "",
                "Error response from daemon: invalid join token " + TOKEN));
        SwarmOps.SwarmException e = assertThrows(SwarmOps.SwarmException.class,
                () -> SwarmOps.join(bad, TOKEN, "10.10.0.1", "10.10.0.2"));
        assertFalse(e.getMessage().contains(TOKEN), e.getMessage());
        assertTrue(e.getMessage().contains("SWMTKN-***"), e.getMessage());

        // postojeća mreža istog imena koja nije attachable overlay swarma se odbija; ispravna se ne stvara ponovno
        RecordingExecutor bridge = new RecordingExecutor().when("docker network inspect --format",
                new ExecResult(0, "bridge local false\n", ""));
        assertThrows(SwarmOps.SwarmException.class, () -> SwarmOps.ensureOverlay(bridge, ClusterConfig.Swarm.DEFAULTS));
        RecordingExecutor ok = new RecordingExecutor().when("docker network inspect --format",
                new ExecResult(0, "overlay swarm true\n", ""));
        SwarmOps.ensureOverlay(ok, ClusterConfig.Swarm.DEFAULTS);
        assertTrue(ok.commands().stream().noneMatch(c -> c.contains("network create")));

        // neaktivan node
        RecordingExecutor idle = new RecordingExecutor().when("docker info", new ExecResult(0,
                "{\"NodeID\":\"\",\"LocalNodeState\":\"inactive\",\"ControlAvailable\":false,\"Cluster\":null}", ""));
        assertTrue(SwarmOps.info(idle).inactive());
        // adresa koja nije IPv4 ne ulazi u naredbu
        assertThrows(SwarmOps.SwarmException.class, () -> SwarmOps.init(idle, "10.10.0.1; rm -rf /", "10.248.0.0/16"));
    }
}
