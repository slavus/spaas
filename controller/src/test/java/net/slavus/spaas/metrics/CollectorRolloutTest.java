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

    /** Repo u novijem formatu: kontroler samo čita, pa ni uvođenje kolektora ne dira nodeove. */
    @Test
    void skipsWhileRepoFormatNewer() {
        health.put("a", state("no-collector"));
        rollout.repoFormatNewer = () -> true;
        assertNull(rollout.run());
        assertEquals(List.of(), installed);
        rollout.repoFormatNewer = () -> false;
        assertEquals("a", rollout.run());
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
    /**
     * Node s kolektorom koji radi, ali sa starim imageom {@code spaas-node} (npr. {@code spaas/node:0.5.0} nakon
     * nadogradnje kontrolera) prelazi na trenutni image istim uvođenjem: jedan po jedan, a provjera imagea (SSH) se za
     * node s trenutnim imageom ne ponavlja.
     */
    @Test
    void outdatedNodeImageReinstalledOneByOne() {
        health.put("a", state("ok"));
        health.put("b", state("ok"));
        health.put("c", state("unreachable"));
        List<String> checked = new ArrayList<>();
        Map<String, Boolean> outdated = new HashMap<>(Map.of("a", true, "b", true, "c", true));
        rollout.outdatedImage = node -> {
            checked.add(node);
            return outdated.get(node);
        };

        assertEquals("a", rollout.run());
        assertEquals(List.of("a"), installed);
        assertTrue(ops.busy("a").isEmpty());
        outdated.put("a", false);

        assertEquals("b", rollout.run());
        assertEquals(List.of("a", "b"), installed);
        outdated.put("b", false);

        // a i b čekaju 30 min nakon uspjeha; nedostupan node se ne provjerava
        assertNull(rollout.run());
        assertEquals(List.of("a", "b"), checked);

        now = NOW.plus(Duration.ofMinutes(31));
        assertNull(rollout.run());
        assertEquals(List.of("a", "b", "a", "b"), checked);
        // trenutni image: bez nove provjere
        now = NOW.plus(Duration.ofMinutes(62));
        assertNull(rollout.run());
        assertEquals(4, checked.size());
        assertEquals(2, installed.size());
    }

    /** Provjera imagea koja ne uspije (SSH) nije neuspjeh uvođenja: node se samo preskače. */
    @Test
    void imageCheckErrorSkipsNode() {
        health.put("a", state("ok"));
        rollout.outdatedImage = node -> {
            throw new IllegalStateException("veza prekinuta");
        };
        assertNull(rollout.run());
        assertTrue(installed.isEmpty());
        assertTrue(rollout.problems().isEmpty());
    }

    /** Neuspjeli prelazak na novi image: odgoda kao kod kolektora, pa pažnja s tekstom o imageu. */
    @Test
    void imageMigrationFailureBacksOffAndBecomesAttention() {
        health.put("a", state("ok"));
        rollout.outdatedImage = node -> true;
        result.put("a", "spaas-node se ne obnavlja dok radi backup ili vraćanje servisa: shop");

        assertEquals("a", rollout.run());
        now = NOW.plus(Duration.ofMinutes(29));
        assertNull(rollout.run());
        now = NOW.plus(Duration.ofMinutes(31));
        assertEquals("a", rollout.run());
        now = now.plus(Duration.ofMinutes(61));
        assertEquals("a", rollout.run());
        assertEquals(3, installed.size());
        String p = rollout.problems().get("a");
        assertTrue(p != null && p.contains("ne može prebaciti") && p.contains("3 pokušaja"), rollout.problems().toString());

        // node privremeno nedostupan: odgoda i pažnja ostaju (ne kreće ispočetka)
        health.put("a", state("unreachable"));
        assertNull(rollout.run());
        assertTrue(rollout.problems().containsKey("a"), rollout.problems().toString());

        // kolektor prestane raditi usred niza prelaska: novi niz (uvođenje kolektora), odmah
        health.put("a", state("stale"));
        assertEquals("a", rollout.run());
        assertEquals(4, installed.size());
        assertTrue(rollout.problems().isEmpty(), "prvi neuspjeh novog niza: " + rollout.problems());
    }
}
