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
import java.util.LinkedHashMap;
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
            + " userBase i filtar ili potvrdi da su svi uklonjeni)";

    /** Sinkronizacija bi onemogućila više korisnika od praga: potvrda {@code force}. */
    public static final String CODE_THRESHOLD = "LDAP_SYNC_THRESHOLD";
    /** LDAP nije vratio nijednog poznatog korisnika: potvrda {@code force} i {@code confirmEmpty}. */
    public static final String CODE_EMPTY = "LDAP_SYNC_EMPTY";
    /** LDAP nije dostupan ili postavke ne valjaju. */
    public static final String CODE_UNAVAILABLE = "LDAP_UNAVAILABLE";
    public static final String CODE_DISABLED = "LDAP_DISABLED";

    /**
     * Ishod: aktivnih korisnika prije sinkronizacije, onemogućenih, s promijenjenim grupama, greška ili null i strojni
     * kod greške ({@value #CODE_THRESHOLD}, {@value #CODE_EMPTY}, {@value #CODE_UNAVAILABLE}) ili null.
     */
    public record SyncResult(int users, int disabled, int changed, String error, String code) {
        public SyncResult(int users, int disabled, int changed) {
            this(users, disabled, changed, null, null);
        }
    }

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

    /** Lokalni računi: LDAP korisnik s istim imenom (bez obzira na slova) se ne sinkronizira (null u testovima). */
    @Inject
    net.slavus.spaas.auth.UserStore localUsers;

    static final String AUDIT_LOCAL_COLLISION = "LDAP korisnik onemogućen (isto ime kao lokalni račun)";

    Clock clock = Clock.systemUTC();
    private Consumer<UserAccessChanged> fixedEvents;
    /** Uspješna sinkronizacija: LDAP odgovara (prijava više ne javlja nedostupnost). */
    Runnable reachable = () -> { };

    @Inject
    void setAuthenticator(jakarta.enterprise.inject.Instance<LdapAuthenticator> auth) {
        reachable = () -> auth.get().ldapReachable();
    }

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

    /** Sinkronizacija bez potvrde praga (raspored i obični „Sinkroniziraj sada“). */
    public SyncResult syncNow(String user) {
        return syncNow(user, false, false);
    }

    /**
     * Sinkronizira odmah („Sinkroniziraj LDAP sada“ ili raspored). Istodobni pozivi idu jedan za drugim. Bilježi se u
     * audit kao {@value #AUDIT} sa sažetkom.
     *
     * <p>Korisnik kojeg pretraga po imenu ne nađe onemogućuje se tek kad ga potvrdi BASE pretraga na zapamćeni DN
     * ({@link LdapClient#confirmMissing}); korisnik čiji se DN promijenio smatra se drugom osobom (onemogućuje se, ne
     * nasljeđuje dodjele). Kad bi se onemogućilo više od {@link #threshold} korisnika, ne mijenja se ništa dok
     * {@code force} (administrator, uz audit) to ne potvrdi.
     */
    public synchronized SyncResult syncNow(String user, boolean force, boolean confirmEmpty) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        List<String> active = new java.util.ArrayList<>(users.activeNames());
        SyncResult result;
        Set<String> touched = new LinkedHashSet<>();
        disableLocalCollisions(active, now, user, touched);
        try {
            Optional<LdapConfig.Active> a = config.active();
            if (a.isEmpty()) {
                // isključen LDAP nije greška sinkronizacije (bez pažnje i audita)
                return new SyncResult(active.size(), 0, 0, "LDAP nije uključen", CODE_DISABLED);
            } else if (active.isEmpty()) {
                result = new SyncResult(0, 0, 0);
            } else {
                List<LdapUser> found = client.lookupAll(a.get().settings(), a.get().bindPassword(), active);
                if (found.isEmpty() && !(force && confirmEmpty)) {
                    result = new SyncResult(active.size(), 0, 0, EMPTY, CODE_EMPTY);
                } else {
                    result = plan(a.get(), active, found, now, touched, force);
                }
            }
        } catch (LdapUnavailableException e) {
            result = new SyncResult(active.size(), 0, 0, e.getMessage(), CODE_UNAVAILABLE);
        }
        if (result.error() == null) {
            reachable.run();
        }
        record(result, now, user, force);
        if (!touched.isEmpty()) {
            fire(new UserAccessChanged(touched));
        }
        return result;
    }

    /**
     * LDAP korisnik čije ime se (bez obzira na slova) poklapa s lokalnim računom: lokalni račun ima prednost, pa se
     * LDAP redak onemogućuje (sesije LDAP-a se brišu, audit) i izlazi iz sinkronizacije. Mijenja {@code active}.
     */
    private void disableLocalCollisions(List<String> active, Instant now, String user, Set<String> touched) {
        net.slavus.spaas.auth.UserStore local = localUsers;
        if (local == null) return;
        for (java.util.Iterator<String> it = active.iterator(); it.hasNext(); ) {
            String name = it.next();
            Optional<String> clash;
            try {
                clash = local.findNameIgnoreCase(name);
            } catch (RuntimeException e) {
                continue;
            }
            if (clash.isEmpty()) continue;
            users.disable(name, now);
            sessions.deleteAll(name, Principal.LDAP);
            touched.add(name);
            it.remove();
            try {
                audit.record(user, AUDIT_LOCAL_COLLISION, name, "lokalni račun " + clash.get(), null);
            } catch (RuntimeException e) {
                LOG.warnf(e, "Audit onemogućenog LDAP korisnika %s nije zapisan", name);
            }
        }
    }

    /** Najviše onemogućenih u jednoj sinkronizaciji bez potvrde: max(2, 10 % aktivnih). */
    static int threshold(int active) {
        return Math.max(2, active / 10);
    }

    private SyncResult plan(LdapConfig.Active a, List<String> active, List<LdapUser> found, Instant now,
            Set<String> touched, boolean force) throws LdapUnavailableException {
        Map<String, LdapUser> byName = new HashMap<>();
        found.forEach(u -> byName.put(u.username(), u));
        Map<String, String> notFound = new LinkedHashMap<>();
        Set<String> dnChanged = new LinkedHashSet<>();
        for (String name : active) {
            LdapUser u = byName.get(name);
            Optional<LdapUsers.Cached> cached = users.find(name);
            if (u == null) {
                cached.ifPresent(c -> notFound.put(name, c.dn()));
            } else if (cached.isPresent() && !net.slavus.spaas.rbac.Rbac.normalizeDn(cached.get().dn())
                    .equals(net.slavus.spaas.rbac.Rbac.normalizeDn(u.dn()))) {
                dnChanged.add(name);
            }
        }
        Set<String> gone = new LinkedHashSet<>(notFound.isEmpty() ? Set.of()
                : client.confirmMissing(a.settings(), a.bindPassword(), notFound));
        gone.addAll(dnChanged);
        if (gone.size() > threshold(active.size()) && !force) {
            return new SyncResult(active.size(), 0, 0, gone.size() + " od " + active.size() + " korisnika nije"
                    + " pronađeno u LDAP-u; ništa nije promijenjeno. Provjeri postavke ili potvrdi sinkronizaciju"
                    + " (prisilno).", CODE_THRESHOLD);
        }
        int disabled = 0;
        int changed = 0;
        for (String name : active) {
            LdapUser u = byName.get(name);
            if (gone.contains(name)) {
                users.disable(name, now);
                sessions.deleteAll(name, Principal.LDAP);
                disabled++;
                touched.add(name);
            } else if (u != null) {
                boolean groupsChanged = users.refresh(u, now);
                // otvorene sesije uvijek dobivaju grupe iz LDAP-a (i kad je predmemoriju već osvježila prijava)
                sessions.setGroups(name, Principal.LDAP, u.groups());
                if (groupsChanged) {
                    changed++;
                    touched.add(name);
                }
            }
        }
        return new SyncResult(active.size(), disabled, changed);
    }

    private void record(SyncResult r, Instant now, String user, boolean force) {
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
        audit.record(user, AUDIT, null, (force ? "prisilno, " : "") + summary, null);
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
