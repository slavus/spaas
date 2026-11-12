package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Ograničenja pokušaja prijave, sva s prozorom {@link #WINDOW}, u memoriji:
 * <ul>
 *   <li>{@value #MAX_FAILURES} neuspjeha po paru (korisničko ime malim slovima, IP) blokira taj par; uspjeh briše
 *       brojač. Neuspjesi s jedne adrese ne zaključavaju račun (ni {@code breakglass}) s druge.</li>
 *   <li>{@value #MAX_IP_FAILURES} neuspjeha s jedne adrese (bilo koje ime) blokira tu adresu: pogađanje po mnogo
 *       imena ne troši argon2 i audit bez granice. Ne vrijedi za breakglass (njega štite par, TOTP i pažnja).</li>
 *   <li>{@value #MAX_TOTP_FAILURES} pogrešnih TOTP kodova po korisniku (s bilo koje adrese) blokira drugi korak za
 *       tog korisnika, neovisno o adresi.</li>
 * </ul>
 * Uz to broji neuspjehe breakglassa (pažnja) i propušta samo prvi audit istog odbijanja u prozoru. Broj ključeva je
 * ograničen ({@value #MAX_KEYS}, LRU).
 */
@ApplicationScoped
public class LoginThrottle {

    static final int MAX_FAILURES = 5;
    static final int MAX_IP_FAILURES = 20;
    static final int MAX_TOTP_FAILURES = 10;
    /** Neuspjeha breakglassa u prozoru nakon kojih se diže pažnja. */
    static final int BREAKGLASS_ALERT = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);
    static final int MAX_KEYS = 100_000;

    private final Clock clock;
    /** Ključ: vrsta i subjekt ({@code p\n<ime>\n<ip>}, {@code i\n<ip>}, {@code t\n<ime>}, {@code b}, {@code n\n…}). */
    private final Map<String, Deque<Instant>> windows = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Deque<Instant>> eldest) {
            return size() > MAX_KEYS;
        }
    };

    public LoginThrottle() {
        this(Clock.systemUTC());
    }

    LoginThrottle(Clock clock) {
        this.clock = clock;
    }

    /** Koliko još treba čekati ako je par ili adresa blokirana. */
    public synchronized Optional<Duration> blocked(String username, String ip) {
        Instant now = clock.instant();
        Optional<Duration> pair = wait(pairKey(username, ip), MAX_FAILURES, now);
        // breakglass mora raditi i s adrese (npr. ured iza NAT-a) s koje je netko pogađao druga imena; za njega
        // vrijede par, TOTP i pažnja pri nizu neuspjeha
        Optional<Duration> addr = Breakglass.isName(username) ? Optional.empty()
                : wait(ipKey(ip), MAX_IP_FAILURES, now);
        if (pair.isPresent() && addr.isPresent()) {
            return Optional.of(pair.get().compareTo(addr.get()) >= 0 ? pair.get() : addr.get());
        }
        return pair.isPresent() ? pair : addr;
    }

    /** Neuspjela prijava: broji se paru i adresi. */
    public synchronized void fail(String username, String ip) {
        Instant now = clock.instant();
        add(pairKey(username, ip), MAX_FAILURES, now);
        add(ipKey(ip), MAX_IP_FAILURES, now);
    }

    /** Uspjeh briše brojač para (ne adrese). */
    public synchronized void success(String username, String ip) {
        windows.remove(pairKey(username, ip));
    }

    /** Je li drugi korak (TOTP) blokiran za korisnika, s bilo koje adrese. */
    public synchronized Optional<Duration> totpBlocked(String username) {
        return wait(totpKey(username), MAX_TOTP_FAILURES, clock.instant());
    }

    public synchronized void totpFail(String username) {
        add(totpKey(username), MAX_TOTP_FAILURES, clock.instant());
    }

    /**
     * Neuspjeh breakglassa s bilo koje adrese; true (najviše jednom u prozoru) kad broj u prozoru dosegne
     * {@value #BREAKGLASS_ALERT}.
     */
    public synchronized boolean breakglassFail() {
        Deque<Instant> q = add("b", BREAKGLASS_ALERT, clock.instant());
        return q.size() >= BREAKGLASS_ALERT && firstNotice("breakglass-alert", "");
    }

    /**
     * Prvi put u prozoru za ovu vrstu obavijesti i ključ (npr. audit blokiranog pokušaja ili neispravnog unosa s
     * jedne adrese); kasnija ista obavijest u prozoru vraća false.
     */
    public synchronized boolean firstNotice(String kind, String key) {
        Instant now = clock.instant();
        String k = "n\n" + kind + "\n" + key;
        Deque<Instant> q = windows.get(k);
        if (q != null) {
            prune(q, now);
            if (!q.isEmpty()) {
                return false;
            }
        }
        add(k, 1, now);
        return true;
    }

    private Optional<Duration> wait(String key, int max, Instant now) {
        Deque<Instant> q = windows.get(key);
        if (q == null) {
            return Optional.empty();
        }
        prune(q, now);
        if (q.isEmpty()) {
            windows.remove(key);
            return Optional.empty();
        }
        if (q.size() < max) {
            return Optional.empty();
        }
        Duration w = Duration.between(now, q.peekFirst().plus(WINDOW));
        return Optional.of(w.isNegative() || w.isZero() ? Duration.ofSeconds(1) : w);
    }

    private Deque<Instant> add(String key, int keep, Instant now) {
        Deque<Instant> q = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        prune(q, now);
        q.addLast(now);
        while (q.size() > keep) {
            q.removeFirst();
        }
        return q;
    }

    private static void prune(Deque<Instant> q, Instant now) {
        Instant cutoff = now.minus(WINDOW);
        while (!q.isEmpty() && !q.peekFirst().isAfter(cutoff)) {
            q.removeFirst();
        }
    }

    private static String pairKey(String username, String ip) {
        return "p\n" + username.toLowerCase(Locale.ROOT) + "\n" + (ip == null ? "" : ip);
    }

    private static String ipKey(String ip) {
        return "i\n" + (ip == null ? "" : ip);
    }

    private static String totpKey(String username) {
        return "t\n" + username.toLowerCase(Locale.ROOT);
    }
}
