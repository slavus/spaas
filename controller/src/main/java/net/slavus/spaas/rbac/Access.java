package net.slavus.spaas.rbac;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.change.ServiceNotFoundException;

/**
 * Prava prijavljenog korisnika u jednom zahtjevu: {@link Grants} se računa jednom. Puni ga
 * {@link AuthorizationFilter}; provjere po poljima i servisu iz tijela zahtjeva idu kroz {@link #require}.
 */
@RequestScoped
public class Access {

    static final String DENIED_ACTION = "pristup odbijen";

    @Inject
    RbacState rbac;

    @Inject
    Audit audit;

    private Principal principal;
    private Grants grants;
    private String request = "";
    private String ip = "";

    void init(Principal p, String method, String path, String ip) {
        this.principal = p;
        this.grants = null;
        this.request = method + " " + path;
        this.ip = ip == null ? "" : ip;
    }

    /** Prijavljeni korisnik; null za {@link Public} metode. */
    public Principal principal() {
        return principal;
    }

    /** Lokalni račun breakglass: uvijek admin klastera, neovisno o {@code rbac.yml}. */
    public boolean breakglass() {
        return principal != null && principal.local() && Breakglass.USER.equals(principal.username());
    }

    /**
     * @throws RbacInvalidException {@code rbac.yml} nije ispravan (osim za breakglass)
     * @throws ForbiddenException nema prijavljenog korisnika
     */
    public Grants grants() {
        if (grants == null) {
            if (principal == null) {
                throw deny(ForbiddenException.FORBIDDEN, null, "Prijava je obavezna");
            }
            grants = breakglass() ? Rbac.breakglass()
                    : rbac.grants(principal.username(), principal.source(), principal.groups());
        }
        return grants;
    }

    /** Postojeći servis s oznakama iz HEAD-a, inače servis bez oznaka (pokriva ga samo klaster ili njegovo ime). */
    public ServiceRef ref(String svc) {
        return rbac.service(svc).orElseGet(() -> new ServiceRef(svc, Map.of()));
    }

    public boolean canView(String svc) {
        return grants().can(Perm.SVC_VIEW, ref(svc));
    }

    /**
     * Pravo {@code p} na servisu {@code svc}.
     *
     * @throws ServiceNotFoundException korisnik servis ne vidi (404 kao nepostojeći)
     * @throws ForbiddenException nema pravo
     */
    public void require(Perm p, String svc) {
        ServiceRef ref = ref(svc);
        if (!grants().can(Perm.SVC_VIEW, ref)) {
            throw new ServiceNotFoundException(svc);
        }
        require(p, ref);
    }

    /** Pravo {@code p} na servisu kakav će biti (novi servis, nove oznake); bez provjere vidljivosti. */
    public void require(Perm p, ServiceRef ref) {
        if (!grants().can(p, ref)) {
            throw denied(p);
        }
    }

    public void requireCluster(Perm p) {
        if (!grants().canCluster(p)) {
            throw denied(p);
        }
    }

    /** 403 {@code FORBIDDEN} „Nemaš pravo: <opis>“, zabilježen u auditu. */
    public ForbiddenException denied(Perm p) {
        return deny(ForbiddenException.FORBIDDEN, p, "Nemaš pravo: " + p.label());
    }

    /** Odbijanje s kodom, zabilježeno u auditu (korisnik, zahtjev, kod i pravo). */
    public ForbiddenException deny(String code, Perm p, String message) {
        String user = principal == null ? null : principal.username();
        audit.record(user, DENIED_ACTION, request, p == null ? code : code + " " + p.id(), ip);
        return new ForbiddenException(code, p, message);
    }
}
