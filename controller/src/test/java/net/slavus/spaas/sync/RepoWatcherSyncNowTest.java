package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Sinkronizacija izvan rasporeda (webhook): ne blokira pozivatelja, spaja pozive i nikad ne radi dvaput paralelno. */
class RepoWatcherSyncNowTest {

    /** Broji krugove i najveći broj istodobnih krugova; prvi krug čeka na {@code release}. */
    static final class CountingWatcher extends RepoWatcher {
        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile CountDownLatch done = new CountDownLatch(2);

        CountingWatcher() {
            super(null, null, null, null, null, null, null);
        }

        @Override
        public void sync() {
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (runs.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    release.await(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                active.decrementAndGet();
                done.countDown();
            }
        }
    }

    @Test
    void syncNowCoalescesAndNeverRunsInParallel() throws Exception {
        CountingWatcher w = new CountingWatcher();

        long start = System.nanoTime();
        w.syncNow();
        assertTrue(w.firstStarted.await(5, TimeUnit.SECONDS), "prvi krug mora krenuti");
        // dok prvi krug radi: pozivi se vraćaju odmah i spajaju u jedan sljedeći krug
        for (int i = 0; i < 5; i++) {
            w.syncNow();
        }
        w.scheduledSync(); // ni raspored ne pokreće drugi krug paralelno
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2), "syncNow ne smije čekati na krug");
        assertEquals(1, w.runs.get());

        w.release.countDown();
        assertTrue(w.done.await(5, TimeUnit.SECONDS), "spojeni pozivi moraju dati još točno jedan krug");
        Thread.sleep(200);
        assertEquals(2, w.runs.get());
        assertEquals(1, w.maxActive.get());

        // nakon završetka novi poziv opet pokreće krug
        w.done = new CountDownLatch(1);
        w.syncNow();
        assertTrue(w.done.await(5, TimeUnit.SECONDS));
        assertEquals(3, w.runs.get());
        assertEquals(1, w.maxActive.get());
    }
}
