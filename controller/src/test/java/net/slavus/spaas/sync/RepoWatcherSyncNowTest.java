package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Sinkronizacija izvan rasporeda (webhook): ne blokira pozivatelja, spaja pozive i nikad ne radi dvaput paralelno.
 * Pozadinski zadaci idu u ručni red, pa je redoslijed deterministički (bez spavanja i stvarnih dretvi).
 */
class RepoWatcherSyncNowTest {

    /** Broji krugove i istodobne krugove; {@code during} se izvodi usred kruga (pozivi koji stižu dok krug radi). */
    static final class CountingWatcher extends RepoWatcher {
        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        Consumer<Integer> during = n -> {};

        CountingWatcher(boolean enabled) {
            super(enabled);
        }

        @Override
        public void sync() {
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                during.accept(runs.incrementAndGet());
            } finally {
                active.decrementAndGet();
            }
        }
    }

    final Deque<Runnable> queue = new ArrayDeque<>();
    final AtomicInteger delays = new AtomicInteger();
    CountingWatcher w;

    @BeforeEach
    void setUp() {
        w = watcher(true);
    }

    private CountingWatcher watcher(boolean enabled) {
        CountingWatcher c = new CountingWatcher(enabled);
        c.async(queue::add, d -> delays.incrementAndGet());
        return c;
    }

    private void runQueue() {
        while (!queue.isEmpty()) {
            queue.poll().run();
        }
    }

    @Test
    void syncNowCoalescesAndNeverRunsInParallel() {
        AtomicInteger rounds = new AtomicInteger();
        w.onSynced(rounds::incrementAndGet);
        w.during = n -> {
            if (n == 1) {
                // dok prvi krug radi: pozivi se vraćaju odmah, ne pokreću novi zadatak i spajaju se u jedan krug
                for (int i = 0; i < 5; i++) {
                    w.syncNow();
                }
                w.scheduledSync();
                w.syncSoon();
                assertTrue(queue.isEmpty(), "dok krug radi ne smije krenuti drugi");
            }
        };

        w.syncNow();
        assertEquals(1, queue.size(), "syncNow samo zakazuje krug, ne izvodi ga u pozivatelju");
        assertEquals(0, w.runs.get());
        w.syncNow(); // već zakazan: spaja se
        assertEquals(1, queue.size());

        runQueue();
        assertEquals(2, w.runs.get(), "pozivi tijekom kruga daju točno još jedan krug");
        assertEquals(1, w.maxActive.get());
        assertEquals(2, rounds.get(), "slušatelji se zovu nakon svakog kruga");

        // nakon završetka novi poziv opet pokreće krug
        w.syncNow();
        runQueue();
        assertEquals(3, w.runs.get());
        assertEquals(1, w.maxActive.get());
    }

    @Test
    void syncSoonWhenIdleRunsOnceAfterDelay() {
        w.syncSoon();
        w.syncSoon();
        w.syncSoon();
        assertEquals(1, queue.size(), "odgođeni krug se zakazuje jednom");
        assertEquals(0, w.runs.get());
        runQueue();
        assertEquals(1, delays.get(), "odgođeni krug čeka prije pokretanja");
        assertEquals(1, w.runs.get());

        // odgoda je prošla: novi syncSoon opet zakazuje
        w.syncSoon();
        runQueue();
        assertEquals(2, w.runs.get());
    }

    @Test
    void syncSoonDoesNotDuplicateScheduledRound() {
        w.syncSoon();
        w.syncNow(); // krug je zakazan dvaput, ali radi jednom
        runQueue();
        assertEquals(1, w.runs.get());
        assertEquals(1, w.maxActive.get());
    }

    @Test
    void disabledWatcherIgnoresSyncNow() {
        CountingWatcher off = watcher(false);
        off.syncNow();
        off.syncSoon();
        off.scheduledSync();
        runQueue();
        assertEquals(0, off.runs.get());
        assertTrue(queue.isEmpty());
    }
}
