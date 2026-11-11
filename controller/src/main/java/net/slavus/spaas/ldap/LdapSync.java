package net.slavus.spaas.ldap;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.ldap.LdapClient.LdapUser;
import org.jboss.logging.Logger;

/**
 * Sinkronizacija poznatih LDAP korisnika ({@link LdapUsers}): grupe se osvježavaju (i u otvorenim sesijama), a
 * korisnik kojeg LDAP više ne nalazi postaje onemogućen i gubi sesije. Greška ili prazan odgovor (dok ima aktivnih
 * korisnika) ne mijenja ništa: ostaje zadnje poznato stanje, uz pažnju {@value #ATTENTION}. Mrežni pozivi idu bez
 * RepoLocka; git se ovdje ne piše.
 */
@ApplicationScoped
public class LdapSync {

    private static final Logger LOG = Logger.getLogger(LdapSync.class);

    public static final String ATTENTION = "ldap-sync-failed";
    static final String LAST_SYNC = "ldap-last-sync";
    static final String LAST_OK = "ldap-last-sync-ok";
    static final String LAST_ERROR = "ldap-last-error";
    static final String AUDIT = "LDAP sinkronizacija";
    static final String EMPTY = "LDAP nije vratio nijednog poznatog korisnika; nitko nije onemogućen (provjeri"
            + " userBase i filtar)";

    /** Ishod: aktivnih korisnika prije sinkronizacije, onemogućenih, s promijenjenim grupama, greška ili null. */
    public record SyncResult(int users, int disabled, int changed, String error) {}

    @Inject
    LdapConfig config;

    @Inject
    LdapClient client;

    @Inject
    LdapUsers users;

    @Inject
    SessionStore sessions;

    @Inject
    Audit audit;

    @Inject
    AuthFlags flags;

    @Inject
    Event<UserAccessChanged> events;

    Clock clock = Clock.systemUTC();
    private Consumer<UserAccessChanged> fixedEvents;

    public LdapSync() {}

    /** Izvan CDI-ja (testovi). */
    LdapSync(LdapConfig config, LdapClient client, LdapUsers users, SessionStore sessions, Audit audit,
            AuthFlags flags, Consumer<UserAccessChanged> events, Clock clock) {
        this.config = config;
        this.client = client;
        this.users = users;
        this.sessions = sessions;
        this.audit = audit;
        this.flags = flags;
        this.fixedEvents = events;
        this.clock = clock;
    }

    /** Svake minute: sinkronizacija kad je prošlo {@code ldap.syncMinutes} od zadnje (0 = samo pri prijavi). */
    @Scheduled(every = "1m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        try {
            int minutes = config.settings().filter(s -> s.enabled()).map(s -> s.syncMinutes()).orElse(0);
            if (minutes <= 0) {
                return;
            }
            Optional<String> last = lastAttempt();
            if (last.isPresent() && Instant.parse(last.get()).plus(Duration.ofMinutes(minutes))
                    .isAfter(clock.instant())) {
                return;
            }
            syncNow(Audit.SYSTEM_USER);
        } catch (RuntimeException e) {
            LOG.warnf("LDAP sinkronizacija nije uspjela: %s", e.getMessage());
        }
    }

    /**
     * Sinkronizira odmah („Sinkroniziraj LDAP sada“ ili raspored). Istodobni pozivi idu jedan za drugim. Bilježi se u
     * audit kao {@value #AUDIT} sa sažetkom.
     */
    public synchronized SyncResult syncNow(String user) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        List<String> active = users.activeNames();
        SyncResult result;
        Set<String> touched = new LinkedHashSet<>();
        try {
            Optional<LdapConfig.Active> a = config.active();
            if (a.isEmpty()) {
                // isključen LDAP nije greška sinkronizacije (bez pažnje i audita)
                return new SyncResult(active.size(), 0, 0, "LDAP nije uključen");
            } else if (active.isEmpty()) {
                result = new SyncResult(0, 0, 0, null);
            } else {
                List<LdapUser> found = client.lookupAll(a.get().settings(), a.get().bindPassword(), active);
                if (found.isEmpty()) {
                    result = new SyncResult(active.size(), 0, 0, EMPTY);
                } else {
                    result = apply(active, found, now, touched);
                }
            }
        } catch (LdapUnavailableException e) {
            result = new SyncResult(active.size(), 0, 0, e.getMessage());
        }
        record(result, now, user);
        if (!touched.isEmpty()) {
            fire(new UserAccessChanged(touched));
        }
        return result;
    }

    private SyncResult apply(List<String> active, List<LdapUser> found, Instant now, Set<String> touched) {
        Map<String, LdapUser> byName = new HashMap<>();
        found.forEach(u -> byName.put(u.username(), u));
        int disabled = 0;
        int changed = 0;
        for (String name : active) {
            LdapUser u = byName.get(name);
            if (u == null) {
                users.disable(name, now);
                sessions.deleteAll(name, Principal.LDAP);
                disabled++;
                touched.add(name);
            } else if (users.refresh(u, now)) {
                sessions.setGroups(name, Principal.LDAP, u.groups());
                changed++;
                touched.add(name);
            }
        }
        return new SyncResult(active.size(), disabled, changed, null);
    }

    private void record(SyncResult r, Instant now, String user) {
        flags.set(LAST_SYNC, now.toString());
        if (r.error() == null) {
            flags.clear(LAST_ERROR);
            flags.set(LAST_OK, now.toString());
        } else {
            flags.set(LAST_ERROR, r.error());
            LOG.warnf("LDAP sinkronizacija: %s", r.error());
        }
        String summary = r.error() != null ? "greška: " + r.error()
                : "korisnika " + r.users() + ", onemogućeno " + r.disabled() + ", promijenjene grupe " + r.changed();
        audit.record(user, AUDIT, null, summary, null);
    }

    private void fire(UserAccessChanged e) {
        try {
            if (fixedEvents != null) {
                fixedEvents.accept(e);
            } else {
                events.fire(e);
            }
        } catch (RuntimeException ex) {
            LOG.warnf(ex, "Slušatelj promjene pristupa korisnika nije uspio");
        }
    }

    /** Zadnja uspješna sinkronizacija (UTC, ISO). */
    public Optional<String> lastSync() {
        return flags.get(LAST_OK);
    }

    /** Zadnji pokušaj, uspješan ili ne (za razmak rasporeda). */
    Optional<String> lastAttempt() {
        return flags.get(LAST_SYNC);
    }

    /** Greška zadnje sinkronizacije; prazno nakon uspješne. */
    public Optional<String> lastError() {
        return flags.get(LAST_ERROR);
    }

    /** Pažnja klastera {@value #ATTENTION} dok zadnja sinkronizacija nije uspjela. */
    public List<Attention> attention() {
        List<Attention> out = new ArrayList<>();
        lastError().ifPresent(e -> out.add(new Attention(ATTENTION, "warn", "LDAP sinkronizacija nije uspjela: " + e
                + ". Vrijedi zadnje poznato stanje korisnika i grupa.")));
        return out;
    }
}
