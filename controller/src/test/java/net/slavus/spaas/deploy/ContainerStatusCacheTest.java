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
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ContainerStatusCacheTest {

    static final String PS = """
            {"Names":"web-app-1","State":"running","Labels":"com.docker.compose.project=web,com.docker.compose.service=app"}
            {"Names":"web-db-1","State":"exited","Labels":"com.docker.compose.project=web,com.docker.compose.service=db"}
            {"Names":"old-1","State":"running","Labels":"com.docker.compose.project=old_src"}
            {"Names":"stranger","State":"running","Labels":""}
            """;

    final Map<String, byte[]> files = new HashMap<>();
    RecordingExecutor edge;
    RecordingExecutor w1;
    NodeOps ops = new NodeOps();
    ContainerStatusCache cache;

    @BeforeEach
    void setUp() {
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"
                + "allowServicesOnEdge: true\n"));
        files.put("nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"));
        files.put("nodes/w1.yml", utf8("name: w1\naddress: 10.0.0.2\nhostKey: SHA256:y\n"));
        put(new ServiceSpec("web", "edge", null, null, null, null, null, null));
        put(new ServiceSpec("old", "edge", null, null, null, null, null, null, new ServiceSpec.Adoption(
                ServiceSpec.Adoption.State.UNMANAGED, "/opt/old", "old_src", List.of("c.yml"), List.of())));
        put(new ServiceSpec("far", "w1", null, null, null, null, null, null));
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        edge = new RecordingExecutor().when("docker ps -a", new ExecResult(0, PS, ""));
        w1 = new RecordingExecutor().when("docker ps -a", new ExecResult(0, "", ""));
        cache = new ContainerStatusCache(git, n -> n.equals("edge") ? edge : w1, ops);
    }

    private void put(ServiceSpec s) {
        files.put("services/" + s.name() + "/app.yml", RepoYaml.write(s));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void countsRunningPerComposeProjectWithOnePsPerNode() {
        cache.refresh();

        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
        // preuzeti servis se traži po izvornom projektu
        assertEquals(new ContainerStatusCache.Running(1, 1), cache.running("old"));
        // node bez kontejnera: servis je zaustavljen / nepostojeći, ali poznat
        assertEquals(new ContainerStatusCache.Running(0, 0), cache.running("far"));
        assertNull(cache.running("nepoznat"));
        assertEquals(1, edge.commands().size());
        assertTrue(edge.commands().get(0).startsWith("docker ps -a --format json"), edge.commands().get(0));
    }

    @Test
    void busyNodeIsSkippedAndKeepsPreviousValues() {
        cache.refresh();
        ops.claim("edge", "ažuriranje");

        cache.refresh();

        assertEquals(1, edge.commands().size());
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
        // cache ne drži node: na zauzetom nodeu ostaje samo onaj tko ga je zauzeo
        assertEquals(Optional.of("ažuriranje"), ops.busy("edge"));
    }

    @Test
    void unreachableNodeDropsItsServicesAndDoesNotBreakOthers() {
        cache.refresh();
        edge = new RecordingExecutor().when(c -> true, () -> {
            throw new IllegalStateException("ssh: nedostupan");
        });
        w1 = new RecordingExecutor().when("docker ps -a", new ExecResult(0,
                "{\"State\":\"running\",\"Labels\":\"com.docker.compose.project=far\"}\n", ""));

        cache.refresh();

        assertNull(cache.running("web"), "nepoznato stanje se ne pokazuje kao staro");
        assertEquals(new ContainerStatusCache.Running(1, 1), cache.running("far"));
    }

    @Test
    void convertedServiceIsLookedUpByItsOwnName() {
        // nakon pretvorbe servis radi kao compose projekt svojeg imena; adoption.project ostaje samo kao trag
        put(new ServiceSpec("conv", "edge", null, null, null, null, null, null, new ServiceSpec.Adoption(
                ServiceSpec.Adoption.State.MANAGED, "/opt/conv", "conv_src", List.of("c.yml"), List.of())));
        edge = new RecordingExecutor().when("docker ps -a", new ExecResult(0, PS
                + "{\"State\":\"running\",\"Labels\":\"com.docker.compose.project=conv\"}\n", ""));

        cache.refresh();

        assertEquals(new ContainerStatusCache.Running(1, 1), cache.running("conv"));
    }

    @Test
    void serviceWithoutNodeIsSkipped() {
        put(new ServiceSpec("bez-noda", null, null, null, null, null, null, null));

        cache.refresh();

        assertNull(cache.running("bez-noda"));
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
    }

    @Test
    void refreshNeverClaimsNode() {
        cache.refresh();
        assertTrue(ops.busy("edge").isEmpty());
    }
}
