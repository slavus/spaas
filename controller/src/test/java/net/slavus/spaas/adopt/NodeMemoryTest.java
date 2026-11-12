package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class NodeMemoryTest {

    static final String MEMINFO = """
            MemTotal:       16303428 kB
            MemFree:          512000 kB
            MemAvailable:   10485760 kB
            Buffers:          102400 kB
            """;
    static final NodeService.Memory MEM = new NodeService.Memory(15921L, 10240L);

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
    final ExecutorService runner = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void tearDown() {
        runner.shutdownNow();
    }

    private NodeService.MemoryCache cache(Function<String, NodeExecutor> executors) {
        return new NodeService.MemoryCache(executors, clock, runner, 16, Duration.ofSeconds(60));
    }

    private static RecordingExecutor ok() {
        return new RecordingExecutor().when("/proc/meminfo", new ExecResult(0, MEMINFO, ""));
    }

    /** Executor koji drži čitanje dok se {@code release} ne otpusti i broji istodobna čitanja. */
    private static Function<String, NodeExecutor> blocking(CountDownLatch release, AtomicInteger active,
            AtomicInteger max, AtomicInteger opened) {
        return n -> {
            opened.incrementAndGet();
            max.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                active.decrementAndGet();
            }
            return ok();
        };
    }

    @Test
    void parsesMeminfoInMegabytes() {
        assertEquals(MEM, NodeService.Memory.parse(MEMINFO));
        assertEquals(NodeService.Memory.UNKNOWN, NodeService.Memory.parse("nešto drugo\n"));
    }

    @Test
    void cachedForFiveMinutes() {
        RecordingExecutor ex = ok();
        NodeService.MemoryCache cache = cache(n -> ex);

        cache.refresh(List.of("a")).join();
        assertEquals(Map.of("a", MEM), cache.snapshot(List.of("a")));
        now.set(now.get().plus(Duration.ofMinutes(4)));
        cache.refresh(List.of("a")).join();
        assertEquals(1, ex.commands().size(), ex.commands().toString());

        now.set(now.get().plus(Duration.ofMinutes(2)));
        cache.refresh(List.of("a")).join();
        assertEquals(2, ex.commands().size(), ex.commands().toString());
    }

    @Test
    void failuresAreCachedOnlyBriefly() {
        AtomicInteger reads = new AtomicInteger();
        NodeService.MemoryCache cache = cache(n -> {
            reads.incrementAndGet();
            throw new IllegalStateException("SSH nije dostupan");
        });

        cache.refresh(List.of("c")).join();
        assertEquals(NodeService.Memory.UNKNOWN, cache.snapshot(List.of("c")).get("c"));
        now.set(now.get().plus(Duration.ofSeconds(20)));
        cache.refresh(List.of("c")).join();
        assertEquals(1, reads.get());
        now.set(now.get().plus(Duration.ofSeconds(11)));
        cache.refresh(List.of("c")).join();
        assertEquals(2, reads.get());
    }

    @Test
    void unreachableNodeGivesNullsAndOthersStillWork() {
        RecordingExecutor failing = new RecordingExecutor().when("/proc/meminfo", new ExecResult(1, "", "greška"));
        NodeService.MemoryCache cache = cache(n -> switch (n) {
            case "a" -> ok();
            case "b" -> failing;
            default -> throw new IllegalStateException("SSH nije dostupan");
        });

        cache.refresh(List.of("a", "b", "c")).join();
        Map<String, NodeService.Memory> out = cache.snapshot(List.of("a", "b", "c"));

        assertEquals(MEM, out.get("a"));
        assertEquals(NodeService.Memory.UNKNOWN, out.get("b"));
        assertNull(out.get("c").totalMb());
    }

    @Test
    void listNeverWaitsOnSshAndReadsAreDeduplicated() {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger opened = new AtomicInteger();
        NodeService.MemoryCache cache = cache(blocking(release, new AtomicInteger(), new AtomicInteger(), opened));

        Map<String, NodeService.Memory> first = assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> cache.snapshot(List.of("a")));
        assertEquals(NodeService.Memory.UNKNOWN, first.get("a"));
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> cache.snapshot(List.of("a")));

        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cache.cachedNodes().contains("a") && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(1, opened.get(), "isto čitanje se ne pokreće dvaput dok traje");
        assertEquals(MEM, cache.snapshot(List.of("a")).get("a"));
    }

    @Test
    void concurrentReadsAreBounded() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        NodeService.MemoryCache cache = cache(blocking(release, active, max, new AtomicInteger()));
        List<String> nodes = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            nodes.add("n" + i);
        }

        var batch = cache.refresh(nodes);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (active.get() < 16 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        Thread.sleep(100);
        assertEquals(16, active.get());
        release.countDown();
        batch.join();

        assertEquals(16, max.get());
        assertEquals(40, cache.snapshot(nodes).values().stream().filter(MEM::equals).count());
    }

    @Test
    void readsNotStartedBeforeBatchDeadlineAreSkipped() {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger opened = new AtomicInteger();
        NodeService.MemoryCache cache = new NodeService.MemoryCache(
                blocking(release, new AtomicInteger(), new AtomicInteger(), opened), clock, runner, 1,
                Duration.ofMillis(200));

        var batch = cache.refresh(List.of("a", "b"));
        try {
            Thread.sleep(400);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        release.countDown();
        batch.join();

        // jedno čitanje drži jedino mjesto; drugo do roka ne započne i ne upisuje ništa
        assertEquals(1, opened.get());
        assertEquals(1, cache.cachedNodes().size(), cache.cachedNodes().toString());
    }

    @Test
    void removedNodesAreEvicted() {
        NodeService.MemoryCache cache = cache(n -> ok());

        cache.refresh(List.of("a", "b")).join();
        assertEquals(Set.of("a", "b"), cache.cachedNodes());

        cache.snapshot(List.of("a"));
        assertEquals(Set.of("a"), cache.cachedNodes());
    }

    @Test
    void freshSampleReplacesMeminfoAndStaleFallsBack() {
        RecordingExecutor ex = ok();
        NodeService.MemoryCache cache = cache(n -> ex);
        long ts = now.get().getEpochSecond() - 30;
        // 2 GiB ukupno, 1 GiB dostupno (bajtovi iz uzorka metrika)
        // ts uzorka (sat noda) je sat unaprijed: svježina je po trenutku prijema
        var sample = new net.slavus.spaas.metrics.LatestMetrics.NodeNow(ts + 3600, 10, 50, 40, List.of(), 2L << 30,
                1L << 30, ts);
        cache.fromSamples = n -> NodeService.MemoryCache.fromSample(java.util.Optional.of(sample), clock);

        assertEquals(Map.of("a", new NodeService.Memory(2048L, 1024L)), cache.snapshot(List.of("a")));
        assertEquals(new NodeService.Memory(2048L, 1024L), cache.peek("a"));
        // bez SSH-a dok uzorci stižu
        cache.refresh(List.of()).join();
        assertTrue(ex.commands().isEmpty(), ex.commands().toString());

        // uzorak stariji od 3 min: opet /proc/meminfo
        now.set(now.get().plus(Duration.ofMinutes(3)));
        assertEquals(NodeService.Memory.UNKNOWN, cache.peek("a"));
        cache.refresh(List.of("a")).join();
        assertEquals(List.of("cat /proc/meminfo"), ex.commands());
        assertEquals(MEM, cache.peek("a"));
    }
}
