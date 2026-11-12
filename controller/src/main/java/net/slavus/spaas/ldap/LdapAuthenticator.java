package net.slavus.spaas.ldap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import net.slavus.spaas.auth.AuthUnavailableException;
import net.slavus.spaas.auth.ExternalAuthenticator;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.ldap.LdapClient.LdapUser;
import org.jboss.logging.Logger;

/**
 * Prijava LDAP računom (zamjenjuje {@code NoExternalAuthenticator}). Isključen LDAP znači „nema vanjskih računa“.
 * Imena pod kojima radi kontroler ({@code spaas}, {@code sustav}) i breakglass u bilo kojem obliku nikad ne idu u
 * LDAP. Ime je uvijek malim slovima. Uspješna prijava upisuje korisnika i njegove grupe u {@link LdapUsers}.
 *
 * <p>Nedostupan LDAP daje {@link #UNAVAILABLE} (503). Nakon greške veze LDAP se {@link #COOLDOWN} smatra nedostupnim
 * bez novog pokušaja, a istodobnih LDAP prijava je najviše {@value #MAX_CONCURRENT}, pa spor LDAP ne zauzme sve
 * dretve prijave; lokalni računi i breakglass ne ovise o tome.
 */
@ApplicationScoped
public class LdapAuthenticator implements ExternalAuthenticator {

    private static final Logger LOG = Logger.getLogger(LdapAuthenticator.class);

    public static final String UNAVAILABLE = "LDAP nije dostupan; lokalni računi (breakglass) rade";
    static final Duration COOLDOWN = Duration.ofSeconds(15);
    static final int MAX_CONCURRENT = 8;

    @Inject
    LdapConfig config;

    @Inject
    LdapClient client;

    @Inject
    LdapUsers users;

    @Inject
    UserStore localUsers;

    @Inject
    jakarta.enterprise.inject.Instance<net.slavus.spaas.auth.SessionStore> sessions;

    @Inject
    jakarta.enterprise.event.Event<UserAccessChanged> events;

    /** Zamjenjivo u testovima (bez CDI-ja). */
    java.util.function.Supplier<net.slavus.spaas.auth.SessionStore> sessionStore = () -> sessions.get();
    java.util.function.Consumer<UserAccessChanged> accessEvents = e -> events.fire(e);

    Clock clock = Clock.systemUTC();
    final Semaphore slots = new Semaphore(MAX_CONCURRENT);
    private volatile Instant downUntil = Instant.EPOCH;
    /** Zadnji pokušaj LDAP-a nije uspio (veza ili postavke); vrijedi do prvog uspješnog odgovora. */
    private volatile boolean down;

    @Override
    public Optional<ExternalUser> authenticate(String username, char[] password) throws AuthUnavailableException {
        Optional<LdapConfig.Active> active;
        try {
            active = config.active();
        } catch (LdapUnavailableException e) {
            markDown(e);
            LOG.warnf("LDAP prijava nije moguća: %s", e.getMessage());
            throw new LdapUnavailableException(UNAVAILABLE, e);
        }
        if (active.isEmpty() || username == null || UserStore.isReserved(username)) {
            return Optional.empty();
        }
        if (clock.instant().isBefore(downUntil)) {
            throw new LdapUnavailableException(UNAVAILABLE);
        }
        if (!slots.tryAcquire()) {
            throw new LdapUnavailableException(UNAVAILABLE);
        }
        Optional<LdapUser> found;
        try {
            found = client.authenticate(active.get().settings(), active.get().bindPassword(), username, password);
        } catch (LdapUnavailableException e) {
            markDown(e);
            LOG.warnf("LDAP nije dostupan: %s", e.getMessage());
            throw new LdapUnavailableException(UNAVAILABLE, e);
        } finally {
            slots.release();
        }
        down = false;
        if (found.isEmpty()) {
            return Optional.empty();
        }
        LdapUser u = found.get();
        // ime se provjerava prije upisa u ldap_user (LoginService ga provjerava ponovno)
        if (u.username() == null || !USERNAME.matcher(u.username()).matches()
                || !u.username().equalsIgnoreCase(username) || UserStore.isReserved(u.username())) {
            LOG.warnf("LDAP je za '%s' vratio drugo, neispravno ili rezervirano ime; prijava odbijena.", username);
            return Optional.empty();
        }
        Optional<LdapUsers.Cached> known = users.find(u.username());
        if (known.isPresent() && !net.slavus.spaas.rbac.Rbac.normalizeDn(known.get().dn())
                .equals(net.slavus.spaas.rbac.Rbac.normalizeDn(u.dn()))) {
            // isto ime, drugi zapis (nova osoba): ne nasljeđuje dodjele ni poslove dok administrator ne ukloni starog
            LOG.warnf("LDAP korisnik %s ima novi DN (%s, prije %s); prijava odbijena dok se stari korisnik ne"
                    + " ukloni u Postavke → Korisnici.", u.username(), u.dn(), known.get().dn());
            return Optional.empty();
        }
        // lokalni račun istog imena (bilo koja slova) ima prednost: LDAP korisnik ga ne smije preuzeti ni u predmemoriji
        if (localUsers.findNameIgnoreCase(u.username()).isPresent()) {
            LOG.warnf("LDAP korisnik %s ima isto ime kao lokalni račun; prijava LDAP-om odbijena.", u.username());
            return Optional.empty();
        }
        boolean groupsChanged = known.isPresent() && !known.get().groups().equals(new java.util.TreeSet<>(u.groups()));
        users.recordLogin(u, clock.instant());
        if (groupsChanged) {
            // nove grupe vrijede odmah i u drugim otvorenim sesijama (ne tek pri sinkronizaciji); slušatelji (SSH
            // ključevi) ponovno računaju pristup
            sessionStore.get().setGroups(u.username(), net.slavus.spaas.auth.Principal.LDAP, u.groups());
            try {
                accessEvents.accept(new UserAccessChanged(Set.of(u.username())));
            } catch (RuntimeException ex) {
                LOG.warnf(ex, "Slušatelj promjene pristupa korisnika nije uspio");
            }
        }
        return Optional.of(new ExternalUser(u.username(), u.displayName(), u.groups()));
    }

    /** Otisak adrese i povjerenja trenutnih postavki ({@link LdapChanges#fingerprint}); {@code off} kad ih nema. */
    @Override
    public String stateToken() {
        try {
            net.slavus.spaas.rbac.RbacState.LdapView view = config.settingsView();
            if (!view.stable()) {
                // prolazna greška čitanja: zadnje stabilno stanje (inače bi prijava dobila lažno „postavke su se
                // promijenile“)
                String last = lastStateToken;
                return last != null ? last : "nepoznato";
            }
            String token = view.settings().map(LdapChanges::fingerprint).orElse("off");
            lastStateToken = token;
            return token;
        } catch (RuntimeException e) {
            return "nepoznato";
        }
    }

    private volatile String lastStateToken;

    /** Nove postavke (rbac.yml): sljedeća prijava odmah pokušava LDAP, bez čekanja kraja pauze nakon greške. */
    void onRbacChanged(@jakarta.enterprise.event.Observes net.slavus.spaas.rbac.RbacChanged e) {
        downUntil = Instant.EPOCH;
        down = false;
    }

    /**
     * Greška LDAP-a: odgovor ostaje jednak (outage) do prvog uspješnog odgovora, a pauza bez novih pokušaja vrijedi
     * samo za grešku veze (ne za grešku postavki, npr. pogrešan bind DN).
     */
    private void markDown(LdapUnavailableException e) {
        if (e.connection()) {
            downUntil = clock.instant().plus(COOLDOWN);
        }
        down = true;
    }

    /** LDAP je odgovorio (sinkronizacija, test veze ili test korisnika): prijava više ne javlja nedostupnost. */
    public void ldapReachable() {
        downUntil = Instant.EPOCH;
        down = false;
    }

    private static final java.util.regex.Pattern USERNAME = java.util.regex.Pattern.compile("[a-z0-9._-]{1,64}");

    /**
     * LDAP je uključen, a zadnji pokušaj nije uspio (do prvog uspješnog odgovora): odbijene lokalne prijave dobivaju
     * isti odgovor (503) kao LDAP računi, pa odgovor ne otkriva postoji li lokalni račun tog imena.
     */
    @Override
    public Optional<String> outage() {
        return down ? Optional.of(UNAVAILABLE) : Optional.empty();
    }
}
