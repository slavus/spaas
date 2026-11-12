package net.slavus.spaas.rbac;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.ldap.LdapUsers;

/**
 * Efektivna prava principala, izvan zahtjeva (npr. ponovna provjera toka logova) i u njemu ({@link Access}):
 * breakglass ima sva prava, „prikaži kao“ daje prava gledanog korisnika samo dok stvarni korisnik ima
 * {@code users.manage} (inače nema prava, a način se gasi u svim njegovim sesijama), LDAP korisnik dobiva grupe iz
 * predmemorije ({@code ldap_user}).
 */
@ApplicationScoped
public class GrantsResolver {

    @Inject
    RbacState rbac;

    @Inject
    UserStore users;

    @Inject
    SessionStore sessions;

    @Inject
    LdapUsers ldapUsers;

    public GrantsResolver() {}

    /** Izvan CDI-ja (testovi, {@link Access} bez injekcije). */
    public GrantsResolver(RbacState rbac, UserStore users, SessionStore sessions, LdapUsers ldapUsers) {
        this.rbac = rbac;
        this.users = users;
        this.sessions = sessions;
        this.ldapUsers = ldapUsers;
    }

    /** Lokalni račun breakglass izvan načina „prikaži kao“. */
    public static boolean breakglass(Principal p) {
        return p != null && p.viewAs() == null && p.local() && Breakglass.USER.equals(p.username());
    }

    /**
     * @throws RbacInvalidException {@code rbac.yml} nije ispravan (osim za breakglass)
     */
    public Grants grants(Principal p) {
        if (p.viewAs() != null) {
            if (realCanViewAs(p)) {
                return viewedGrants(p.viewAs());
            }
            sessions.clearViewAs(p.username());
            return none();
        }
        return breakglass(p) ? Rbac.breakglass() : rbac.grants(p.username(), p.source(), p.groups());
    }

    /** Ima li stvarni korisnik {@code users.manage} na klasteru; lokalni breakglass uvijek. */
    private boolean realCanViewAs(Principal p) {
        if (p.local() && Breakglass.USER.equals(p.username())) {
            return true;
        }
        return rbac.grants(p.username(), p.source(), p.groups()).canCluster(Perm.USERS_MANAGE);
    }

    /**
     * Lokalni račun kao da se sam prijavio, a poznati aktivni LDAP korisnik s grupama iz predmemorije (lokalni račun
     * istog imena ima prednost, kao pri prijavi). Nepoznat ili onemogućen korisnik i breakglass nemaju prava.
     */
    private Grants viewedGrants(String user) {
        if (Breakglass.isName(user)) {
            return none();
        }
        if (users.exists(user)) {
            return rbac.grants(user, Principal.LOCAL, Set.of());
        }
        Optional<LdapUsers.Cached> ldap = ldapUsers.active(user);
        if (ldap.isPresent()) {
            return rbac.grants(user, Principal.LDAP, ldap.get().groups());
        }
        return none();
    }

    private static Grants none() {
        return new Grants(List.of(), List.of());
    }
}
