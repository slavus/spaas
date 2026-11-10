package net.slavus.spaas.caddy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Stanje spaas Caddyja na edgeu u memoriji kontrolera (jedan klaster po kontroleru):
 * <ul>
 *   <li>brava po direktoriju Caddyja: svaka primjena ({@link CaddyApplier}) i nadogradnja imagea
 *       ({@link CaddyImageUpgrade}) piše {@code Caddyfile.new}, {@code Caddyfile} i {@code compose.yml} samo pod njom;
 *   <li>neuspjele promjene L4 portova (sha256 Caddyfilea): automatski pokušaj (watcher) ih ne ponavlja. Ne preživljava
 *       restart kontrolera: nakon restarta watcher pokuša još jednom (jedan kratak prekid HTTP-a), pa je opet zapamćena;
 *   <li>Caddy ne radi (ni vraćanje nije uspjelo): kritična pažnja edgea i ponovno {@code up -d} uz odgodu;
 *   <li>L4 portovi koje Docker nije mogao objaviti (port zauzet na hostu): sljedeći Caddyfile se iscrtava bez njih
 *       (pažnja edgea), dok ih korisnik ponovno ne spremi.
 * </ul>
 */
public final class EdgeCaddyState {

    static final String DOWN = "caddy-down";
    static final String UNBINDABLE = "l4-unbindable:";
    /** Najdulja odgoda ponovnog pokretanja Caddyja koji ne radi. */
    static final Duration MAX_BACKOFF = Duration.ofMinutes(30);

    private static final Map<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final Map<String, String> FAILED_PORT_CHANGES = new ConcurrentHashMap<>();
    private static final Map<String, Down> DOWN_BY_ROOT = new ConcurrentHashMap<>();
    /** {@code 636/tcp} → razlog (Docker poruka). */
    private static final Map<String, String> UNBINDABLE_KEYS = new ConcurrentHashMap<>();
    static volatile Supplier<Instant> clock = Instant::now;

    /** Caddy ne radi od {@code since}; sljedeći automatski pokušaj nakon {@code nextTry}. */
    record Down(String message, int attempts, Instant nextTry) {}

    private EdgeCaddyState() {}

    static ReentrantLock lock(String root) {
        return LOCKS.computeIfAbsent(root, r -> new ReentrantLock());
    }

    static boolean failedBefore(String root, String sha) {
        return sha.equals(FAILED_PORT_CHANGES.get(root));
    }

    static void portChangeFailed(String root, String sha) {
        FAILED_PORT_CHANGES.put(root, sha);
    }

    static void portChangeDone(String root) {
        FAILED_PORT_CHANGES.remove(root);
    }

    static Down down(String root) {
        return DOWN_BY_ROOT.get(root);
    }

    /** Caddy ne radi: pažnja i odgoda sljedećeg pokušaja (1, 2, 4… min, najviše {@link #MAX_BACKOFF}). */
    static void markDown(String root, String message) {
        Down old = DOWN_BY_ROOT.get(root);
        int attempts = old == null ? 1 : old.attempts() + 1;
        long minutes = Math.min(MAX_BACKOFF.toMinutes(), 1L << Math.min(attempts - 1, 10));
        DOWN_BY_ROOT.put(root, new Down(message, attempts, clock.get().plus(Duration.ofMinutes(minutes))));
    }

    static void markUp(String root) {
        DOWN_BY_ROOT.remove(root);
    }

    /** L4 ključevi ({@code 636/tcp}) koji se ne iscrtavaju jer ih Docker nije mogao objaviti. */
    public static Map<String, String> unbindable() {
        return Map.copyOf(UNBINDABLE_KEYS);
    }

    static void markUnbindable(Set<String> keys, String reason) {
        keys.forEach(k -> UNBINDABLE_KEYS.put(k, reason));
    }

    /** Korisnik ponovno sprema L4 rutu s ovim portovima: pokušava se opet objaviti. */
    public static void retry(Set<String> keys) {
        keys.forEach(UNBINDABLE_KEYS::remove);
    }

    /** Pažnja edgea: {@code caddy-down} (kritično) i {@code l4-unbindable:<ključ>}. */
    public static Map<String, String> attention() {
        Map<String, String> out = new TreeMap<>();
        DOWN_BY_ROOT.forEach((root, d) -> out.put(DOWN, "Caddy ne radi (" + root + "): " + d.message()
                + "; kontroler ga ponovno pokreće (pokušaj " + d.attempts() + ")"));
        UNBINDABLE_KEYS.forEach((k, r) -> out.put(UNBINDABLE + k, "L4 port " + k + " nije objavljen (" + r
                + "), pa nije u Caddyfileu; oslobodi port na edgeu i ponovno spremi rutu"));
        return out;
    }

    /** Testovi: sat za odgodu ponovnog pokretanja. */
    public static void useClock(Supplier<Instant> c) {
        clock = c;
    }

    /** Je li vrijeme za sljedeći automatski pokušaj pokretanja Caddyja koji ne radi. */
    static boolean retryDue(Down d) {
        return !clock.get().isBefore(d.nextTry());
    }

    /** Testovi: zaboravi sve (stanje je statično, dijele ga svi primjeri {@link CaddyApplier}). */
    public static void reset() {
        FAILED_PORT_CHANGES.clear();
        DOWN_BY_ROOT.clear();
        UNBINDABLE_KEYS.clear();
        clock = Instant::now;
    }
}
