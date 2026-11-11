package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ograničenje pokušaja prijave po paru (korisničko ime malim slovima, IP): {@value #MAX_FAILURES} neuspjeha u
 * {@link #WINDOW} blokira taj par do isteka najstarijeg neuspjeha u prozoru. Uspjeh briše brojač. Jer je ključ par,
 * neuspjesi s jedne adrese ne zaključavaju račun (ni {@code breakglass}) s druge. Stanje je u memoriji.
 */
@ApplicationScoped
public class LoginThrottle {

    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);
    /** Gornja granica broja parova u memoriji; preko nje se prvo brišu istekli, zatim najstariji. */
    static final int MAX_KEYS = 100_000;

    private final Clock clock;
    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();

    public LoginThrottle() {
        this(Clock.systemUTC());
    }

    LoginThrottle(Clock clock) {
        this.clock = clock;
    }

    /** Koliko još treba čekati ako je par blokiran. */
    public Optional<Duration> blocked(String username, String ip) {
        Deque<Instant> q = failures.get(key(username, ip));
        if (q == null) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        synchronized (q) {
            prune(q, now);
            if (q.size() < MAX_FAILURES) {
                return Optional.empty();
            }
            Duration wait = Duration.between(now, q.peekFirst().plus(WINDOW));
            return Optional.of(wait.isNegative() || wait.isZero() ? Duration.ofSeconds(1) : wait);
        }
    }

    public void fail(String username, String ip) {
        Instant now = clock.instant();
        if (failures.size() >= MAX_KEYS) {
            evict(now);
        }
        Deque<Instant> q = failures.computeIfAbsent(key(username, ip), k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q, now);
            q.addLast(now);
            while (q.size() > MAX_FAILURES) {
                q.removeFirst();
            }
        }
    }

    public void success(String username, String ip) {
        failures.remove(key(username, ip));
    }

    private void evict(Instant now) {
        failures.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                prune(e.getValue(), now);
                return e.getValue().isEmpty();
            }
        });
        Iterator<String> it = failures.keySet().iterator();
        while (failures.size() >= MAX_KEYS && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    private static void prune(Deque<Instant> q, Instant now) {
        Instant cutoff = now.minus(WINDOW);
        while (!q.isEmpty() && !q.peekFirst().isAfter(cutoff)) {
            q.removeFirst();
        }
    }

    private static String key(String username, String ip) {
        return username.toLowerCase(Locale.ROOT) + "\n" + (ip == null ? "" : ip);
    }
}
