package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class RepoLockAwaitTest {

    @Test
    void awaitIdleWaitsForHolder() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        Thread t = Thread.ofVirtual().start(() -> RepoLock.run(() -> {
            held.countDown();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        held.await();
        long start = System.nanoTime();
        assertTrue(RepoLock.awaitIdle(Duration.ofSeconds(5)));
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 200);
        t.join();
        assertFalse(RepoLock.heldByCurrentThread());
    }

    @Test
    void awaitIdleGivesUpAfterMax() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread t = Thread.ofVirtual().start(() -> RepoLock.run(() -> {
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        held.await();
        assertFalse(RepoLock.awaitIdle(Duration.ofMillis(100)));
        release.countDown();
        t.join();
    }
}
