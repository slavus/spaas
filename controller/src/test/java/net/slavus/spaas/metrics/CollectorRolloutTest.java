package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.node.NodeOps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CollectorRolloutTest {

    static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);

    final Map<String, MetricsCollector.NodeHealth> health = new HashMap<>();
    final Map<String, String> result = new HashMap<>();
    final List<String> installed = new ArrayList<>();
    final NodeOps ops = new NodeOps();
    MetricsCollector collector;
    CollectorRollout rollout;
    Instant now = NOW;

    static MetricsCollector.NodeHealth state(String s) {
        return new MetricsCollector.NodeHealth(NOW, 0, s, null, null);
    }

    @BeforeEach
    void setUp() {
        collector = mock(MetricsCollector.class);
        when(collector.health()).thenAnswer(i -> new HashMap<>(health));
        rollout = new CollectorRollout(collector, ops, true, node -> {
            // instalacija radi kao vlasnik noda koji je rollout zauzeo
            assertTrue(ops.owns(node));
            assertEquals(CollectorRollout.HOLDER, ops.busy(node).orElse(null));
            installed.add(node);
            return result.get(node);
        });
        rollout.clock = new Clock() {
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
                return now;
            }
        };
    }

    @Test
    void installsOneNodeWithoutCollectorPerRun() {
        health.put("a", state("no-collector"));
        health.put("b", state("stale"));
        health.put("c", state("ok"));
        health.put("d", state("unreachable"));

        assertEquals("a", rollout.run());
        assertEquals(List.of("a"), installed);
        assertTrue(ops.busy("a").isEmpty(), "node je otpušten");
        verify(collector).readSoon("a");

        assertEquals("b", rollout.run());
        // a čeka 30 min do sljedeće provjere (kolektor još nije javio uzorak); ok i unreachable se ne diraju
        assertNull(rollout.run());
        assertEquals(List.of("a", "b"), installed);
    }

    @Test
    void busyNodeIsSkipped() {
        health.put("a", state("no-collector"));
        health.put("b", state("no-collector"));
        ops.claim("a", "ažuriranje OS-a");

        assertEquals("b", rollout.run());
        assertEquals("ažuriranje OS-a", ops.busy("a").orElse(null));
    }

    @Test
    void failureBacksOffAndBecomesAttention() {
        health.put("a", state("no-collector"));
        result.put("a", "spaas-node se ne obnavlja dok radi backup ili vraćanje servisa: shop");

        rollout.run();
        assertTrue(rollout.problems().isEmpty());
        // odgoda 30 min, pa 60, pa 120
        now = NOW.plus(Duration.ofMinutes(29));
        assertNull(rollout.run());
        now = NOW.plus(Duration.ofMinutes(31));
        rollout.run();
        now = now.plus(Duration.ofMinutes(59));
        assertNull(rollout.run());
        now = now.plus(Duration.ofMinutes(2));
        rollout.run();
        assertEquals(3, installed.size());
        assertTrue(rollout.problems().get("a").contains("3 pokušaja"), rollout.problems().toString());
        assertTrue(rollout.problems().get("a").contains("radi backup"), rollout.problems().toString());

        // uspjeh (ili kolektor ponovno radi) briše pažnju
        health.put("a", state("ok"));
        rollout.run();
        assertTrue(rollout.problems().isEmpty());
    }

    @Test
    void installErrorIsCaught() {
        health.put("a", state("no-collector"));
        rollout = new CollectorRollout(collector, ops, true, node -> {
            throw new IllegalStateException("veza prekinuta");
        });
        assertEquals("a", rollout.run());
        assertTrue(ops.busy("a").isEmpty());
    }
}
