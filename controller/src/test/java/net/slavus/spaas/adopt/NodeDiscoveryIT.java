package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.NodeConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * Otkrivanje na pravom nodeu (docker:dind + sshd, isti image kao SingleNodeE2EIT). Scenarij se priprema kroz SSH:
 * compose projekt {@code /apps/demo} s dvije datoteke i samostalni kontejner {@code solo}.
 */
class NodeDiscoveryIT {

    private static final Duration T = Duration.ofMinutes(5);

    private static final String COMPOSE = """
            services:
              web:
                image: traefik/whoami
                ports: ["8080:80"]
                volumes: ["data:/data"]
            """;

    private static final String OVERRIDE = """
            services:
              web:
                environment:
                  WHOAMI_NAME: demo
            volumes:
              data: {}
            """;

    private static GenericContainer<?> node;
    private static KeyPair key;

    @BeforeAll
    static void start() throws Exception {
        key = SshKeys.generateEd25519();
        node = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node")))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", SshKeys.publicOpenSsh(key))
                .withExposedPorts(22)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        node.start();

        try (var ex = executor()) {
            run(ex, "mkdir -p /apps/demo");
            ex.write("/apps/demo/compose.yml", COMPOSE.getBytes(), "644");
            ex.write("/apps/demo/compose.override.yml", OVERRIDE.getBytes(), "644");
            run(ex, "cd /apps/demo && docker compose -f compose.yml -f compose.override.yml up -d");
            run(ex, "docker run -d --name solo alpine sleep 1d");
        }
    }

    @AfterAll
    static void stop() {
        if (node != null) {
            // kontejneri žive unutar dind noda pa nestaju s njim; prije toga uredno spuštanje
            try (var ex = executor()) {
                ex.exec("cd /apps/demo && docker compose down -v; docker rm -f solo", T);
            } catch (RuntimeException ignored) {
                // node se svejedno zaustavlja
            }
            node.stop();
        }
    }

    private static SshNodeExecutor executor() {
        String host = node.getHost();
        int port = node.getMappedPort(22);
        String fingerprint = SshNodeExecutor.probeHostKey(host, port);
        return new SshNodeExecutor(new NodeConfig("n1", host, port, "root", fingerprint, null,
                Map.of(), List.of(), NodeConfig.Mode.SSH, "/apps"), key);
    }

    private static void run(SshNodeExecutor ex, String cmd) {
        ExecResult r = ex.exec(cmd, T);
        assertTrue(r.ok(), cmd + " -> " + r.stdout() + r.stderr());
    }

    @Test
    void discoversComposeProjectStandaloneContainerAndPublishedPort() {
        DiscoveryReport r;
        try (var ex = executor()) {
            r = NodeDiscovery.discover(ex);
        }

        assertEquals(1, r.projects().size(), r.toString());
        ComposeProjectInfo demo = r.projects().get(0);
        assertEquals("demo", demo.name());
        assertEquals(List.of("/apps/demo/compose.yml", "/apps/demo/compose.override.yml"), demo.configFiles());
        assertEquals("/apps/demo", demo.workingDir());
        assertEquals(1, demo.containers().size());
        assertTrue(demo.containers().get(0).mounts().contains("volume:demo_data:/data"), demo.toString());
        assertTrue(r.standalone().stream().anyMatch(c -> c.name().equals("solo")), r.standalone().toString());
        assertTrue(r.volumes().contains("demo_data"), r.volumes().toString());
        assertTrue(r.risks().contains(new Risk("danger", "Port 8080 je objavljen na svim adresama.")),
                r.risks().toString());
        assertTrue(r.dockerVersion().startsWith("27."), r.dockerVersion());
        assertTrue(r.os().startsWith("Alpine"), r.os());
    }
}
