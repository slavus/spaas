package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kratkotrajne karte između koraka lozinke i TOTP koraka, u memoriji. Karta vrijedi {@link #TTL}, vezana je uz
 * korisnika, vrstu koraka i adresu klijenta iz koraka lozinke, nakon uspjeha se briše ({@link #consume}), a nakon {@value #MAX_ATTEMPTS} pogrešnih kodova
 * propada.
 */
@ApplicationScoped
public class LoginTickets {

    static final Duration TTL = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 3;
    private static final int MAX_TICKETS = 10_000;

    public enum Kind { TOTP, ENROLL }

    /** Karta: tko je prošao lozinku i, za upis, nova TOTP tajna (još nije u bazi). */
    public record Ticket(String id, Kind kind, Principal principal, String secret, String ip, Instant expires) {}

    private final Clock clock;
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Map<String, Integer> attempts = new ConcurrentHashMap<>();

    public LoginTickets() {
        this(Clock.systemUTC());
    }

    LoginTickets(Clock clock) {
        this.clock = clock;
    }

    public Ticket issue(Kind kind, Principal principal, String secret, String ip) {
        Instant now = clock.instant();
        if (tickets.size() >= MAX_TICKETS) {
            tickets.values().removeIf(t -> !t.expires().isAfter(now));
            attempts.keySet().retainAll(tickets.keySet());
        }
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Ticket t = new Ticket(id, kind, principal, secret, ip == null ? "" : ip, now.plus(TTL));
        tickets.put(id, t);
        return t;
    }

    /** Važeća karta te vrste s iste adrese kao korak lozinke (ne briše je). */
    public Optional<Ticket> peek(String id, Kind kind, String ip) {
        if (id == null) {
            return Optional.empty();
        }
        Ticket t = tickets.get(id);
        if (t == null) {
            return Optional.empty();
        }
        if (!t.expires().isAfter(clock.instant())) {
            remove(id);
            return Optional.empty();
        }
        return t.kind() == kind && t.ip().equals(ip == null ? "" : ip) ? Optional.of(t) : Optional.empty();
    }

    /** Briše kartu nakon uspjeha; vraća false ako ju je u međuvremenu iskoristio drugi zahtjev. */
    public boolean consume(Ticket t) {
        attempts.remove(t.id());
        return tickets.remove(t.id(), t);
    }

    /** Pogrešan kod: karta propada nakon {@value #MAX_ATTEMPTS} pokušaja. */
    public void failed(Ticket t) {
        int n = attempts.merge(t.id(), 1, Integer::sum);
        if (n >= MAX_ATTEMPTS) {
            remove(t.id());
        }
    }

    /** Briše sve karte korisnika (bez obzira na slova): nova lozinka ili reset TOTP-a poništava započete prijave. */
    public void removeFor(String username) {
        tickets.values().removeIf(t -> t.principal().username().equalsIgnoreCase(username));
        attempts.keySet().retainAll(tickets.keySet());
    }

    public void remove(String id) {
        tickets.remove(id);
        attempts.remove(id);
    }
}
