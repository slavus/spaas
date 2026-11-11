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

    @Inject
    net.slavus.spaas.auth.SessionStore sessions;

    @Inject
    net.slavus.spaas.ldap.LdapUsers ldapUsers;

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
                // „prikaži kao“ vrijedi samo dok stvarni korisnik ima users.manage: bez njega nema prava, a način se
                // gasi u svim njegovim sesijama
                if (realCanViewAs()) {
                    grants = viewedGrants(principal.viewAs());
                } else {
                    sessions.clearViewAs(principal.username());
                    grants = new Grants(List.of(), List.of());
                }
            } else {
                grants = breakglass() ? Rbac.breakglass()
                        : rbac.grants(principal.username(), principal.source(), principal.groups());
            }
        }
        return grants;
    }

    /**
     * Ima li prijavljeni (stvarni) korisnik {@code users.manage} na klasteru; lokalni breakglass uvijek.
     *
     * @throws RbacInvalidException {@code rbac.yml} nije ispravan
     */
    private boolean realCanViewAs() {
        if (principal.local() && Breakglass.USER.equals(principal.username())) {
            return true;
        }
        return rbac.grants(principal.username(), principal.source(), principal.groups())
                .canCluster(Perm.USERS_MANAGE);
    }

    /**
     * Prava gledanog korisnika u načinu „prikaži kao“: lokalni račun kao da se sam prijavio, a poznati aktivni LDAP
     * korisnik s grupama iz predmemorije ({@code ldap_user}; lokalni račun istog imena ima prednost, kao pri prijavi).
     * Nepoznat ili onemogućen korisnik i breakglass nemaju prava (breakglass se ne može gledati).
     */
    private Grants viewedGrants(String user) {
        if (Breakglass.isName(user)) {
            return new Grants(List.of(), List.of());
        }
        if (users.exists(user)) {
            return rbac.grants(user, Principal.LOCAL, java.util.Set.of());
        }
        java.util.Optional<net.slavus.spaas.ldap.LdapUsers.Cached> ldap = ldapUsers.active(user);
        if (ldap.isPresent()) {
            return rbac.grants(user, Principal.LDAP, ldap.get().groups());
        }
        return new Grants(List.of(), List.of());
    }

    /**
     * Operacije s pravom klastera nad servisom (premještanje): interni LDAP servis ({@code ldap.service}) uz to traži
     * {@code users.manage}, kao i sve izmjene na njemu ({@link Grants}).
     */
    public void requireLdapServiceGuard(String service) {
        if (grants().isLdapService(service)) {
            requireCluster(Perm.USERS_MANAGE);
        }
    }

    public boolean canCluster(Perm p) {
        return grants().canCluster(p);
    }

    /**
     * Commit je vidljiv ako za svaku promijenjenu putanju pod {@code services/<s>/} korisnik vidi {@code s}, za
     * {@code cluster/rbac.yml} ima {@code users.manage}, za {@code secrets/*} {@code cluster.settings}, a za svaku
     * drugu putanju (i commit bez putanja) {@code node.view} na klasteru.
     */
    public boolean canSeePaths(java.util.Collection<String> paths) {
        if (paths.isEmpty()) {
            return canCluster(Perm.NODE_VIEW);
        }
        java.util.Map<String, Boolean> seen = new java.util.HashMap<>();
        for (String path : paths) {
            String svc = serviceOf(path);
            boolean ok;
            if (svc != null) {
                ok = seen.computeIfAbsent("services/" + svc, k -> canView(svc));
            } else if (path.equals(net.slavus.spaas.repo.RepoPaths.rbacYml())) {
                // dodjele i LDAP postavke: tko je što
                ok = seen.computeIfAbsent(path, k -> canCluster(Perm.USERS_MANAGE));
            } else if (path.startsWith("secrets/")) {
                ok = seen.computeIfAbsent("secrets/", k -> canCluster(Perm.CLUSTER_SETTINGS));
            } else {
                ok = seen.computeIfAbsent("", k -> canCluster(Perm.NODE_VIEW));
            }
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
        // imena pod kojima radi sam kontroler (spaas, sustav) i breakglass nikad nisu „pokretač“: LDAP račun ili
        // gledani korisnik takvog imena inače bi vidio sve sustavske poslove
        String me = effectiveUser();
        if (job.user() != null && job.user().equals(me) && !UserStore.isReserved(me)) {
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

    /**
     * Poruka bez imena servisa koje korisnik ne vidi (npr. „domenu već koristi servis X“): {@code servis X} postaje
     * „drugi servis“, a samo ime „(drugi servis)“. Bez prijavljenog korisnika ili prava poruka ostaje ista.
     */
    public String hideInvisibleServices(String message) {
        if (message == null || principal == null) {
            return message;
        }
        String out = message;
        try {
            for (ServiceRef s : rbac.services()) {
                if (!out.contains(s.name()) || grants().can(Perm.SVC_VIEW, s)) {
                    continue;
                }
                String name = java.util.regex.Pattern.quote(s.name());
                String edge = "(?![A-Za-z0-9._-])";
                out = out.replaceAll("servis(a|u|om)? " + name + edge, "drugi servis")
                        .replaceAll("(?<![A-Za-z0-9._-])" + name + edge, "(drugi servis)");
            }
        } catch (RbacInvalidException e) {
            return message;
        }
        return out;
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
        String detail = (p == null ? code : code + " " + p.id())
                + (principal != null && principal.viewAs() != null ? " kao " + principal.viewAs() : "");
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
