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

    public static void run(Runnable body) {
        run(() -> {
            body.run();
            return null;
        });
    }
}
