package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class NodeMemoryTest {

    static final String MEMINFO = """
            MemTotal:       16303428 kB
            MemFree:          512000 kB
            MemAvailable:   10485760 kB
            Buffers:          102400 kB
            """;

    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-09T10:00:00Z"));
    final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    @Test
    void parsesMeminfoInMegabytes() {
        assertEquals(new NodeService.Memory(15921L, 10240L), NodeService.Memory.parse(MEMINFO));
        assertEquals(NodeService.Memory.UNKNOWN, NodeService.Memory.parse("nešto drugo\n"));
    }

    @Test
    void cachedForFiveMinutes() {
        RecordingExecutor ex = new RecordingExecutor().when("/proc/meminfo", new ExecResult(0, MEMINFO, ""));
        NodeService.MemoryCache cache = new NodeService.MemoryCache(n -> ex, clock);

        assertEquals(Map.of("a", new NodeService.Memory(15921L, 10240L)), cache.get(List.of("a")));
        now.set(now.get().plus(Duration.ofMinutes(4)));
        cache.get(List.of("a"));
        assertEquals(1, ex.commands().size(), ex.commands().toString());

        now.set(now.get().plus(Duration.ofMinutes(2)));
        cache.get(List.of("a"));
        assertEquals(2, ex.commands().size(), ex.commands().toString());
    }

    @Test
    void unreachableNodeGivesNullsAndOthersStillWork() {
        RecordingExecutor ok = new RecordingExecutor().when("/proc/meminfo", new ExecResult(0, MEMINFO, ""));
        RecordingExecutor failing = new RecordingExecutor().when("/proc/meminfo", new ExecResult(1, "", "greška"));
        NodeService.MemoryCache cache = new NodeService.MemoryCache(n -> switch (n) {
            case "a" -> ok;
            case "b" -> failing;
            default -> throw new IllegalStateException("SSH nije dostupan");
        }, clock);

        Map<String, NodeService.Memory> out = cache.get(List.of("a", "b", "c"));

        assertEquals(new NodeService.Memory(15921L, 10240L), out.get("a"));
        assertEquals(NodeService.Memory.UNKNOWN, out.get("b"));
        assertEquals(NodeService.Memory.UNKNOWN, out.get("c"));
        assertNull(out.get("c").totalMb());
    }
}
