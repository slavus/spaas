package net.slavus.spaas.deploy;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServiceActionsTest {

    final Map<String, byte[]> files = new HashMap<>();
    RecordingExecutor node;
    ServiceActions actions;

    @BeforeEach
    void setUp() {
        files.put("cluster.yml", utf8("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                edgeNode: edge
                """));
        files.put("nodes/edge.yml", utf8("""
                name: edge
                address: 127.0.0.1
                hostKey: SHA256:x
                """));
        files.put("services/web/app.yml",
                RepoYaml.write(new ServiceSpec("web", "edge", null, null, null, null, null, null)));
        files.put("services/demo/app.yml", RepoYaml.write(new ServiceSpec("demo", "edge", null, null, null, null,
                null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/demo", "demo",
                        List.of("docker-compose.yml", "docker-compose.prod.yml"), List.of()))));
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        node = new RecordingExecutor().when(" logs ", new ExecResult(0, "redak 1\nredak 2\n", ""));
        actions = new ServiceActions(git, n -> node);
    }

    /** Zauzet servis (posao ili čuvar premještanja/Postgresa) se ne dira: 409 SERVICE_BUSY, bez naredbe, node slobodan. */
    @Test
    void busyServiceRefusesStartStopRestart() {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        ServiceActions a = new ServiceActions(git, n -> node, ops, busy);
        busy.claim("web", "premještanje: stanje commita nepoznato");

        for (Runnable r : List.<Runnable>of(() -> a.start("web"), () -> a.stop("web"), () -> a.restart("web"))) {
            net.slavus.spaas.change.ServiceBusyException e = org.junit.jupiter.api.Assertions.assertThrows(
                    net.slavus.spaas.change.ServiceBusyException.class, r::run);
            org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("nepoznato"), e.getMessage());
        }
        org.junit.jupiter.api.Assertions.assertTrue(node.commands().isEmpty(), node.commands().toString());
        org.junit.jupiter.api.Assertions.assertTrue(ops.all().isEmpty());

        busy.release("web");
        org.junit.jupiter.api.Assertions.assertTrue(a.restart("web").ok());
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void adoptedRestartUsesOriginalProjectAndAllFiles() {
        ServiceActions.Result r = actions.restart("demo");

        assertTrue(r.ok());
        assertEquals(List.of("docker compose --project-directory /opt/demo -p demo"
                + " -f /opt/demo/docker-compose.yml -f /opt/demo/docker-compose.prod.yml restart"),
                node.commands());
    }

    @Test
    void actionsOnConvertingServiceAreRejectedWithoutNodeCommand() {
        files.put("services/conv/app.yml", RepoYaml.write(new ServiceSpec("conv", "edge", null, null, null, null,
                null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/opt/conv", "conv_src",
                        List.of("compose.yml"), List.of()))));

        for (Runnable action : List.<Runnable>of(() -> actions.restart("conv"), () -> actions.stop("conv"),
                () -> actions.start("conv"))) {
            net.slavus.spaas.change.ValidationException e =
                    assertThrows(net.slavus.spaas.change.ValidationException.class, action::run);
            assertEquals("SERVICE_CONVERTING", e.violations().get(0).code());
            assertEquals("Servis se upravo usklađuje; akcije nisu dostupne.", e.violations().get(0).message());
        }
        assertEquals(List.of(), node.commands());
    }

    @Test
    void actionsRefusedWhileNodeBusyAndHoldNodeWhileRunning() {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = java.time.Duration.ofMillis(100);
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        List<String> seen = new java.util.ArrayList<>();
        node.when(c -> c.endsWith(" restart"), () -> {
            seen.add(ops.busy("edge").orElse("slobodan"));
            return new ExecResult(0, "", "");
        });
        ServiceActions guarded = new ServiceActions(git, n -> node, ops);

        ops.claim("edge", "ažuriranje OS-a");
        for (Runnable action : List.<Runnable>of(() -> guarded.restart("web"), () -> guarded.stop("web"),
                () -> guarded.start("web"))) {
            net.slavus.spaas.node.NodeBusyException e =
                    assertThrows(net.slavus.spaas.node.NodeBusyException.class, action::run);
            assertEquals("ažuriranje OS-a", e.holder());
        }
        assertTrue(node.commands().isEmpty(), node.commands().toString());
        // logovi i stanje samo čitaju
        guarded.logs("web", 10);
        ops.release("edge");

        assertTrue(guarded.restart("web").ok());
        assertEquals(List.of("servis web: restart"), seen);
        assertTrue(ops.busy("edge").isEmpty());
    }

    @Test
    void adoptedArgumentsAreQuoted() {
        String cmd = ComposeCmd.forAdopted(new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED,
                "/srv/moj app", "it's", List.of("a b.yml"), List.of()));

        assertEquals("docker compose --project-directory '/srv/moj app' -p 'it'\\''s' -f '/srv/moj app/a b.yml'",
                cmd);
    }

    @Test
    void managedActionsUseComposeCmd() {
        actions.stop("web");
        ServiceActions.Result r = actions.start("web");

        assertTrue(r.ok());
        assertEquals(List.of(ComposeCmd.of("/services", "web") + " stop", ComposeCmd.of("/services", "web") + " up -d"),
                node.commands());
    }

    @Test
    void failedActionReturnsOutputWithoutThrowing() {
        node.when(" restart", new ExecResult(1, "", "no such service"));

        ServiceActions.Result r = actions.restart("web");

        assertFalse(r.ok());
        assertTrue(r.output().contains("no such service"), r.output());
    }

    @Test
    void logsTailClamped() {
        String prefix = ComposeCmd.of("/services", "web") + " logs --no-color --tail ";

        assertEquals("redak 1\nredak 2\n", actions.logs("web", 0));
        actions.logs("web", 5000);
        actions.logs("web", 50);

        assertEquals(List.of(prefix + "1", prefix + "2000", prefix + "50"), node.commands());
    }

    @Test
    void unknownServiceIsNotFound() {
        assertThrows(ServiceNotFoundException.class, () -> actions.restart("nema"));
        assertTrue(node.commands().isEmpty());
    }

    @Test
    void parsePsAcceptsJsonLinesAndArray() {
        String lines = "{\"Name\":\"web-db-1\",\"Service\":\"db\",\"State\":\"running\",\"Health\":\"healthy\"}\n"
                + "{\"Name\":\"web-app-1\",\"Service\":\"app\",\"State\":\"exited\",\"Health\":\"\"}\n";
        String array = "[" + lines.strip().replace("\n", ",") + "]";

        for (String out : List.of(lines, array)) {
            List<ServiceActions.ContainerState> st = ServiceActions.parsePs(out);
            assertEquals(List.of(new ServiceActions.ContainerState("web-app-1", "app", "exited", ""),
                    new ServiceActions.ContainerState("web-db-1", "db", "running", "healthy")), st);
        }
        assertEquals(List.of(), ServiceActions.parsePs(""));
    }

    @Test
    void statusRunsPsOnServiceNode() {
        actions.status("web");

        assertEquals(List.of(ComposeCmd.of("/services", "web") + " ps -a --format json"), node.commands());
    }
}
