package net.slavus.spaas.change;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Jedna zajednička brava za radnu kopiju repoa (kontroler ima točno jedan repo). Drži se kroz cijeli slijed
 * dohvat/učitavanje/commit/push/poništavanje odnosno dohvat/primjena, da se koraci različitih tokova ne isprepletu.
 */
public final class RepoLock {

    private static final ReentrantLock LOCK = new ReentrantLock();

    private RepoLock() {}

    public static <T> T run(Supplier<T> body) {
        LOCK.lock();
        try {
            return body.get();
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * Čeka najviše {@code max} da tok koji drži bravu (npr. commit i push) završi; vraća je li brava slobodna.
     * Ne zadržava bravu.
     */
    public static boolean awaitIdle(java.time.Duration max) {
        try {
            if (!LOCK.tryLock(max.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        LOCK.unlock();
        return true;
    }

    /** Drži li trenutna dretva bravu (npr. rad na nodeu koji ne smije blokirati ostale tokove). */
    public static boolean heldByCurrentThread() {
        return LOCK.isHeldByCurrentThread();
    }

    public static void run(Runnable body) {
        run(() -> {
            body.run();
            return null;
        });
    }
}
