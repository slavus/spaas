package net.slavus.spaas.rbac;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.UserStore;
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

    @Inject
    UserStore users;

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

    /**
     * Lokalni račun breakglass: uvijek admin klastera, neovisno o {@code rbac.yml}. Breakglass u načinu „prikaži kao“
     * ima prava gledanog korisnika, pa ovdje nije breakglass.
     */
    public boolean breakglass() {
        return principal != null && principal.viewAs() == null && principal.local()
                && Breakglass.USER.equals(principal.username());
    }

    /** Korisnik čija se prava primjenjuju: gledani korisnik u načinu „prikaži kao“, inače prijavljeni. */
    public String effectiveUser() {
        if (principal == null) {
            return null;
        }
        return principal.viewAs() != null ? principal.viewAs() : principal.username();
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
            if (principal.viewAs() != null) {
                grants = viewedGrants(principal.viewAs());
            } else {
                grants = breakglass() ? Rbac.breakglass()
                        : rbac.grants(principal.username(), principal.source(), principal.groups());
            }
        }
        return grants;
    }

    /**
     * Prava gledanog korisnika u načinu „prikaži kao“: lokalni račun kao da se sam prijavio; nepoznat korisnik i
     * breakglass nemaju prava (breakglass se ne može gledati). LDAP korisnici s grupama iz predmemorije dolaze s
     * LDAP-om (Task 7).
     */
    private Grants viewedGrants(String user) {
        if (Breakglass.isName(user) || !users.exists(user)) {
            return new Grants(List.of(), List.of());
        }
        return rbac.grants(user, Principal.LOCAL, java.util.Set.of());
    }

    public boolean canCluster(Perm p) {
        return grants().canCluster(p);
    }

    /**
     * Commit je vidljiv ako za svaku promijenjenu putanju pod {@code services/<s>/} korisnik vidi {@code s}, a za svaku
     * drugu putanju (i commit bez putanja) ima {@code node.view} na klasteru.
     */
    public boolean canSeePaths(java.util.Collection<String> paths) {
        if (paths.isEmpty()) {
            return canCluster(Perm.NODE_VIEW);
        }
        java.util.Map<String, Boolean> seen = new java.util.HashMap<>();
        for (String path : paths) {
            String svc = serviceOf(path);
            boolean ok = svc == null ? seen.computeIfAbsent("", k -> canCluster(Perm.NODE_VIEW))
                    : seen.computeIfAbsent("services/" + svc, k -> canView(svc));
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Posao vidi korisnik koji ga je pokrenuo, uz {@code svc.view} na servisu posla, a posao bez servisa uz
     * {@code node.view} na klasteru.
     */
    public boolean canSeeJob(net.slavus.spaas.jobs.Job job) {
        if (job.user() != null && job.user().equals(effectiveUser())) {
            return true;
        }
        return job.service() != null ? canView(job.service()) : canCluster(Perm.NODE_VIEW);
    }

    private static String serviceOf(String path) {
        String prefix = "services/";
        if (!path.startsWith(prefix)) {
            return null;
        }
        int slash = path.indexOf('/', prefix.length());
        return slash < 0 ? null : path.substring(prefix.length(), slash);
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

    /**
     * Odbijanje s kodom, zabilježeno u auditu (korisnik, zahtjev, kod i pravo): isto odbijanje istog korisnika na
     * istom endpointu najviše jednom u {@link #AUDIT_WINDOW}, da ponavljani pokušaji ne pune audit (koji se ne briše).
     */
    public ForbiddenException deny(String code, Perm p, String message) {
        String user = principal == null ? null : principal.username();
        String detail = p == null ? code : code + " " + p.id();
        if (firstInWindow(user + "\n" + request + "\n" + detail, System.nanoTime())) {
            audit.record(user, DENIED_ACTION, request, detail, ip);
        }
        return new ForbiddenException(code, p, message);
    }

    static final java.time.Duration AUDIT_WINDOW = java.time.Duration.ofMinutes(10);
    static final int AUDIT_KEYS = 10_000;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> LAST_AUDITED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Je li ovo prvo odbijanje s tim ključem u prozoru (i zapamti ga). */
    static boolean firstInWindow(String key, long now) {
        if (LAST_AUDITED.size() >= AUDIT_KEYS) {
            LAST_AUDITED.entrySet().removeIf(e -> now - e.getValue() >= AUDIT_WINDOW.toNanos());
            if (LAST_AUDITED.size() >= AUDIT_KEYS) {
                LAST_AUDITED.clear();
            }
        }
        boolean[] first = {false};
        LAST_AUDITED.compute(key, (k, last) -> {
            if (last == null || now - last >= AUDIT_WINDOW.toNanos()) {
                first[0] = true;
                return now;
            }
            return last;
        });
        return first[0];
    }
}
