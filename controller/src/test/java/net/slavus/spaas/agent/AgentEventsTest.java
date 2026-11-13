package net.slavus.spaas.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.metrics.Sample;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AgentEventsTest {

    static final long NOW = 1_800_000_000L;
    static final String WEB_APP = "aaaaaaaaaaaa";
    static final String WEB_DB = "bbbbbbbbbbbb";

    final Map<String, byte[]> files = new HashMap<>();
    final NodeOps ops = new NodeOps();
    ContainerStatusCache cache;
    AgentEvents events;

    @BeforeEach
    void setUp() {
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"));
        files.put("nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"));
        files.put("nodes/n1.yml", utf8("name: n1\naddress: 10.0.0.2\nhostKey: SHA256:y\nmode: agent\n"
                + "wgIp: 10.10.0.2\n"));
        files.put("services/web/app.yml", RepoYaml.write(new ServiceSpec("web", "n1", null, null, null, null, null,
                null)));
        GitStore git = mock(GitStore.class);
        when(git.head()).thenReturn("h1");
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        RecordingExecutor ex = new RecordingExecutor().when("docker ps -a", new ExecResult(0, "", ""));
        cache = new ContainerStatusCache(git, n -> ex, ops, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
        cache.refresh();
        cache.feed("n1", List.of(new Sample.Ps(WEB_APP, "web-app-1", "running", "web", "app"),
                new Sample.Ps(WEB_DB, "web-db-1", "running", "web", "db")), NOW);
        events = new AgentEvents(cache, ops);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Događaj u obliku koji kolektor šalje ({@code docker events --format '{{json .}}'}, sužen jq-om). */
    static String event(String action, String id, String name, long ts) {
        return "{\"time\":" + ts + ",\"Action\":\"" + action + "\",\"Actor\":{\"ID\":\"" + id
                + "0123456789abcdef0123456789abcdef0123456789abcdef0123\",\"Attributes\":{\"name\":\"" + name
                + "\",\"com.docker.compose.project\":\"web\",\"com.docker.compose.service\":\"x\"}}}";
    }

    @Test
    void dieMarksContainerDown() {
        assertEquals(new ContainerStatusCache.Running(2, 2), cache.running("web"));
        List<DockerEvent> parsed = AgentEvents.parse(utf8(event("die", WEB_DB, "web-db-1", NOW + 1) + "\n"
                + "nije json\n" + "{\"Action\":\"exec_start: sh\",\"Actor\":{\"ID\":\"" + WEB_APP + "\"}}\n"));
        assertEquals(1, parsed.size());
        DockerEvent die = parsed.get(0);
        assertEquals(NOW + 1, die.ts());
        assertEquals("die", die.action());
        assertEquals("web-db-1", die.name());
        assertEquals("web", die.project());
        assertNull(die.health());
        events.accept("n1", parsed);
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
        // ponovno pokretanje
        events.accept("n1", AgentEvents.parse(utf8(event("start", WEB_DB, "web-db-1", NOW + 2) + "\n")));
        assertEquals(new ContainerStatusCache.Running(2, 2), cache.running("web"));
        // oom pa die
        events.accept("n1", AgentEvents.parse(utf8(event("oom", WEB_APP, "web-app-1", NOW + 3) + "\n")));
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
        // zauzet node (operacija zaustavlja kontejnere): događaji se ne primjenjuju, kao ni uzorci
        ops.claim("n1", "test");
        try {
            events.accept("n1", AgentEvents.parse(utf8(event("die", WEB_DB, "web-db-1", NOW + 4) + "\n")));
        } finally {
            ops.release("n1");
        }
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
    }

    @Test
    void healthStatusUpdatesCache() {
        List<DockerEvent> parsed = AgentEvents.parse(utf8(event("health_status: unhealthy", WEB_APP, "web-app-1",
                NOW + 1) + "\n"));
        assertEquals("health_status", parsed.get(0).action());
        assertEquals("unhealthy", parsed.get(0).health());
        events.accept("n1", parsed);
        assertEquals(new ContainerStatusCache.Running(2, 2, 1), cache.running("web"));
        // novi uzorak (docker ps nema zdravlje) ne briše poznato zdravlje kontejnera
        cache.feed("n1", List.of(new Sample.Ps(WEB_APP, "web-app-1", "running", "web", "app"),
                new Sample.Ps(WEB_DB, "web-db-1", "running", "web", "db")), NOW + 5);
        assertEquals(new ContainerStatusCache.Running(2, 2, 1), cache.running("web"));
        events.accept("n1", AgentEvents.parse(utf8(event("health_status: healthy", WEB_APP, "web-app-1", NOW + 6)
                + "\n")));
        assertEquals(new ContainerStatusCache.Running(2, 2, 0), cache.running("web"));
        // novi kontejner servisa (start) ulazi u zbroj
        events.accept("n1", AgentEvents.parse(utf8(event("start", "cccccccccccc", "web-app-2", NOW + 7) + "\n")));
        assertEquals(new ContainerStatusCache.Running(3, 3, 0), cache.running("web"));
    }
}
