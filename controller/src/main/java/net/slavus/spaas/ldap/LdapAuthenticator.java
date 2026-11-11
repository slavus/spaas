package net.slavus.spaas.ldap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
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
            markDown();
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
            markDown();
            LOG.warnf("LDAP nije dostupan (sljedeći pokušaj za %d s): %s", COOLDOWN.toSeconds(), e.getMessage());
            throw new LdapUnavailableException(UNAVAILABLE, e);
        } finally {
            slots.release();
        }
        down = false;
        if (found.isEmpty()) {
            return Optional.empty();
        }
        LdapUser u = found.get();
        if (UserStore.isReserved(u.username())) {
            LOG.warnf("LDAP je za '%s' vratio rezervirano ime; prijava odbijena.", username);
            return Optional.empty();
        }
        users.recordLogin(u, clock.instant());
        return Optional.of(new ExternalUser(u.username(), u.displayName(), u.groups()));
    }

    /** Nove postavke (rbac.yml): sljedeća prijava odmah pokušava LDAP, bez čekanja kraja pauze nakon greške. */
    void onRbacChanged(@jakarta.enterprise.event.Observes net.slavus.spaas.rbac.RbacChanged e) {
        downUntil = Instant.EPOCH;
        down = false;
    }

    private void markDown() {
        downUntil = clock.instant().plus(COOLDOWN);
        down = true;
    }

    /**
     * LDAP je uključen, a zadnji pokušaj nije uspio (do prvog uspješnog odgovora): odbijene lokalne prijave dobivaju
     * isti odgovor (503) kao LDAP računi, pa odgovor ne otkriva postoji li lokalni račun tog imena.
     */
    @Override
    public Optional<String> outage() {
        return down ? Optional.of(UNAVAILABLE) : Optional.empty();
    }
}
