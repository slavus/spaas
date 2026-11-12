package net.slavus.spaas.logs;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.Objects;
import java.util.Optional;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.ldap.LdapConfig;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.GrantsResolver;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.rbac.ServiceRef;

/**
 * Ponovna provjera prava otvorenog toka (izvan zahtjeva): ista pravila kao {@code SessionFilter} i
 * {@code AuthorizationFilter} za {@code @Requires(perm, SERVICE)}. Svaka greška znači „nema prava“ (fail-closed).
 */
@ApplicationScoped
public class StreamAuth {

    @Inject
    SessionStore sessions;

    @Inject
    GrantsResolver resolver;

    @Inject
    RbacState rbac;

    @Inject
    Instance<LdapConfig> ldap;

    /**
     * Sesija postoji i nije istekla ni opozvana (bez osvježavanja aktivnosti), LDAP sesija samo dok je LDAP
     * uključen, način „prikaži kao“ je isti kao pri otvaranju toka ({@code viewAs}; kraj ili promjena tog načina
     * mijenja čija se prava primjenjuju), {@code rbac.yml} je ispravan (osim za breakglass), a efektivna prava daju
     * {@code svc.view} i {@code perm} na servisu (s oznakama iz HEAD-a).
     */
    public boolean allowed(String sessionToken, String service, Perm perm, String viewAs) {
        try {
            Optional<Principal> found = sessions.principal(sessionToken, false);
            if (found.isEmpty()) {
                return false;
            }
            Principal p = found.get();
            if (Principal.LDAP.equals(p.source()) && !ldapEnabled()) {
                return false;
            }
            if (!Objects.equals(p.viewAs(), viewAs)) {
                return false;
            }
            if (!GrantsResolver.breakglass(p) && rbac.invalid().isPresent()) {
                return false;
            }
            Optional<ServiceRef> ref = rbac.service(service);
            if (ref.isEmpty()) {
                return false;
            }
            Grants g = resolver.grants(p);
            return g.can(Perm.SVC_VIEW, ref.get()) && g.can(perm, ref.get());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean ldapEnabled() {
        return ldap.get().settings().map(LdapSettings::enabled).orElse(false);
    }
}
