package net.slavus.spaas.api;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.ldap.LdapUsers;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Assignment;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacConfig;
import net.slavus.spaas.rbac.RbacService;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.rbac.Role;
import net.slavus.spaas.rbac.Scope;
import net.slavus.spaas.rbac.ServiceRef;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Kartica Pristup servisa: tko ima pristup servisu iz svih izvora (izravna dodjela, oznaka, LDAP grupa,
 * {@code app.yml admins}) te dodjela i uklanjanje izravne dodjele s opsegom tog servisa (commit {@code rbac.yml}).
 * Dodjeljivač ne može dati (ni oduzeti) ulogu s pravom koje sam na servisu nema; uloge {@code admin} i
 * {@code operator} se ne dodjeljuju na servis. Greške su {@code {code, error}}.
 */
@Path("/api/services/{name}/access")
@Produces(MediaType.APPLICATION_JSON)
public class AccessResource {

    static final String ROLE_NOT_SERVICE_SCOPED = "ROLE_NOT_SERVICE_SCOPED";
    static final String GRANT_EXCEEDS_OWN = "GRANT_EXCEEDS_OWN";
    /** Uloge koje vrijede za klaster i ne dodjeljuju se na jedan servis. */
    static final Set<String> CLUSTER_ROLES = Role.CLUSTER_ONLY_ROLES;
    private static final int UNPROCESSABLE = 422;

    /**
     * Redak kartice: korisnik, izvor računa ({@code local}, {@code ldap}; null za ime koje kontroler još ne zna, npr.
     * LDAP korisnik koji se nikad nije prijavio), uloga, opseg i porijeklo dodjele ({@code izravno},
     * {@code LDAP <grupa>}, {@code app.yml}).
     */
    public record AccessRow(String user, String source, String role, String roleName, String scope, String origin) {}

    public record GrantRequest(String user, String role) {}

    public record UserOption(String username, String displayName, String source) {}

    public record RoleOption(String id, String name) {}

    /** Korisnici i uloge koje dodjeljivač smije dodijeliti na servis. */
    public record Options(List<UserOption> users, List<RoleOption> roles) {}

    public record CommitResult(String commit) {}

    @Inject
    GitStore git;

    @Inject
    UserStore users;

    @Inject
    LdapUsers ldapUsers;

    @Inject
    RbacState state;

    @Inject
    RbacService rbac;

    @Inject
    Access access;

    @Inject
    Audit audit;

    @Inject
    ProxySecret proxy;

    @Requires(value = Perm.SVC_VIEW, scope = Requires.Target.SERVICE)
    @GET
    public List<AccessRow> list(@PathParam("name") String name) {
        ServiceSpec spec = existing(name);
        ServiceRef ref = ServiceRef.of(spec);
        RbacConfig cfg = rbac.current();
        // kandidati: lokalni i poznati LDAP korisnici, imena iz dodjela i admins servisa
        Map<String, String> sources = new LinkedHashMap<>();
        Map<String, Set<String>> groups = new LinkedHashMap<>();
        for (UserStore.Summary u : users.list()) {
            if (!u.disabled()) {
                sources.put(u.username(), Principal.LOCAL);
            }
        }
        for (LdapUsers.Cached u : ldapUsers.list()) {
            if (!u.disabled() && !users.exists(u.username())) {
                sources.put(u.username(), Principal.LDAP);
                groups.put(u.username(), u.groups());
            }
        }
        List<String> named = new ArrayList<>(cfg.assignments().stream().map(Assignment::user).toList());
        if (spec.admins() != null) {
            named.addAll(spec.admins());
        }
        for (String u : named) {
            // onemogućeni (lokalno ili u LDAP-u) se ne mogu prijaviti, kao u mockupu
            if (!sources.containsKey(u) && !users.exists(u) && ldapUsers.find(u).isEmpty()) {
                sources.put(u, null);
            }
        }
        List<AccessRow> out = new ArrayList<>();
        sources.forEach((user, source) -> {
            Grants g = state.grants(user, source == null ? Principal.LOCAL : source,
                    groups.getOrDefault(user, Set.of()));
            for (Grants.Grant gr : g.sources()) {
                if (gr.scope().covers(ref)) {
                    out.add(new AccessRow(user, source, gr.role(), roleName(gr.role()), gr.scope().text(),
                            gr.origin()));
                }
            }
        });
        out.sort(Comparator.comparing(AccessRow::user).thenComparing(AccessRow::role)
                .thenComparing(AccessRow::scope));
        return out;
    }

    /** Za izbor u kartici: aktivni korisnici (bez breakglassa) i uloge koje dodjeljivač smije dati na ovom servisu. */
    @Requires(value = Perm.SVC_ACCESS, scope = Requires.Target.SERVICE)
    @GET
    @Path("/options")
    public Options options(@PathParam("name") String name) {
        ServiceRef ref = ServiceRef.of(existing(name));
        List<UserOption> people = new ArrayList<>();
        for (UserStore.Summary u : users.list()) {
            if (!u.disabled() && !Breakglass.isName(u.username())) {
                people.add(new UserOption(u.username(), u.displayName(), Principal.LOCAL));
            }
        }
        for (LdapUsers.Cached u : ldapUsers.list()) {
            if (!u.disabled() && !users.exists(u.username()) && !Breakglass.isName(u.username())) {
                people.add(new UserOption(u.username(), u.displayName(), Principal.LDAP));
            }
        }
        people.sort(Comparator.comparing(UserOption::username));
        Set<Perm> own = access.grants().on(ref);
        List<RoleOption> roles = rbac.current().roles().stream()
                .filter(r -> !CLUSTER_ROLES.contains(r.id()) && missing(r, own).isEmpty())
                .map(r -> new RoleOption(r.id(), r.name())).toList();
        return new Options(people, roles);
    }

    @Requires(value = Perm.SVC_ACCESS, scope = Requires.Target.SERVICE)
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response grant(@PathParam("name") String name, GrantRequest req, @Context HttpServerRequest http) {
        ServiceRef ref = ServiceRef.of(existing(name));
        String user = req == null || req.user() == null ? "" : req.user().strip();
        if (Breakglass.isName(user)) {
            return error(UNPROCESSABLE, "BREAKGLASS",
                    "Račun breakglass ima ugrađenu ulogu Admin klastera i nema dodjela u rbac.yml");
        }
        if (user.isEmpty() || (!users.exists(user) && ldapUsers.find(user).isEmpty())) {
            return error(Response.Status.NOT_FOUND.getStatusCode(), "USER_NOT_FOUND", "Korisnik ne postoji");
        }
        // onemogućen lokalni račun ili LDAP korisnik kojeg sinkronizacija više ne nalazi: dodjela ne bi bila vidljiva
        // (popis ih ne nudi), a vrijedila bi čim se račun vrati
        boolean disabled = users.exists(user) ? users.find(user).map(UserStore.LocalUser::disabled).orElse(false)
                : ldapUsers.find(user).map(LdapUsers.Cached::disabled).orElse(false);
        if (disabled) {
            return error(UNPROCESSABLE, "USER_DISABLED", "Korisnik je onemogućen");
        }
        Optional<Response> bad = checkRole(req.role(), ref);
        if (bad.isPresent()) {
            return bad.get();
        }
        Assignment a = new Assignment(user, req.role(), new Scope.Service(name));
        String target = user;
        // korisnik se mogao obrisati u međuvremenu: pod bravom se provjerava da još postoji (brisanje uklanja dodjele
        // i nakon brisanja računa, pa dodjela ne prelazi na novi račun istog imena)
        java.util.function.Consumer<RbacConfig> stillExists = cfg -> {
            if (!users.exists(target) && ldapUsers.find(target).isEmpty()) {
                throw new jakarta.ws.rs.WebApplicationException(error(Response.Status.NOT_FOUND.getStatusCode(),
                        "USER_NOT_FOUND", "Korisnik ne postoji"));
            }
        };
        String commit = rbac.addAssignment(a, guard(name, req.role()).andThen(stillExists), actor(), "rbac: " + user
                + " dobiva "
                + req.role() + " na " + name);
        audit.record(actor(), "pristup dodijeljen", name, user + ": " + req.role(), proxy.clientIp(http));
        return Response.ok(new CommitResult(commit)).build();
    }

    /** Samo izravna dodjela s opsegom ovog servisa; ostali izvori se mijenjaju u Postavkama, LDAP-u ili app.yml. */
    @Requires(value = Perm.SVC_ACCESS, scope = Requires.Target.SERVICE)
    @DELETE
    @Consumes(MediaType.APPLICATION_JSON)
    public Response revoke(@PathParam("name") String name, GrantRequest req, @Context HttpServerRequest http) {
        ServiceRef ref = ServiceRef.of(existing(name));
        Assignment a = req == null || req.user() == null || req.role() == null ? null
                : new Assignment(req.user(), req.role(), new Scope.Service(name));
        if (a == null || !rbac.current().assignments().contains(a)) {
            return error(Response.Status.NOT_FOUND.getStatusCode(), "ASSIGNMENT_NOT_FOUND",
                    "Izravna dodjela na servis " + name + " ne postoji; dodjele iz oznake, LDAP grupe i app.yml"
                            + " ovdje se ne uklanjaju");
        }
        // uloga s pravom koje dodjeljivač nema ne smije se ni oduzeti (npr. developer s dodjelom vlasniku)
        Optional<Role> role = state.role(a.role());
        if (role.isPresent()) {
            Set<Perm> lacking = missing(role.get(), access.grants().on(ref));
            if (!lacking.isEmpty()) {
                throw exceeds(lacking);
            }
        }
        Optional<String> commit = rbac.removeAssignment(a, guard(name, a.role()), actor(), "rbac: " + a.user()
                + " više nema " + a.role() + " na " + name);
        audit.record(actor(), "pristup uklonjen", name, a.user() + ": " + a.role(), proxy.clientIp(http));
        return Response.ok(new CommitResult(commit.orElseGet(rbac::head))).build();
    }

    /**
     * Ista provjera kao prije commita, ali nad {@code rbac.yml} i servisima pod RepoLockom (nakon sinkronizacije):
     * ako je dodjeljivač u međuvremenu izgubio {@code svc.access} ili pravo uloge, ili je uloga dobila pravo koje on
     * nema, ništa se ne zapisuje.
     */
    private java.util.function.Consumer<RbacConfig> guard(String service, String roleId) {
        Principal p = access.principal();
        boolean breakglass = access.breakglass();
        return cfg -> {
            Map<String, ServiceSpec> services = ClusterState.load(git).services();
            ServiceSpec spec = services.get(service);
            if (spec == null) {
                throw new ServiceNotFoundException(service);
            }
            ServiceRef ref = ServiceRef.of(spec);
            Grants g = breakglass ? net.slavus.spaas.rbac.Rbac.breakglass()
                    : net.slavus.spaas.rbac.Rbac.grants(p.username(),
                            Principal.LDAP.equals(p.source()) && p.groups() != null ? p.groups() : Set.of(), cfg,
                            services);
            if (!g.can(Perm.SVC_ACCESS, ref)) {
                throw access.denied(Perm.SVC_ACCESS);
            }
            Role role = cfg.role(roleId).orElse(null);
            if (role != null) {
                Set<Perm> lacking = missing(role, g.on(ref));
                if (!lacking.isEmpty()) {
                    throw exceeds(lacking);
                }
            }
        };
    }

    private Optional<Response> checkRole(String roleId, ServiceRef ref) {
        if (roleId != null && CLUSTER_ROLES.contains(roleId)) {
            return Optional.of(error(UNPROCESSABLE, ROLE_NOT_SERVICE_SCOPED, "Uloge Admin klastera i Operater"
                    + " vrijede za cijeli klaster i dodjeljuju se u Postavkama → Korisnici, ne na servis"));
        }
        Optional<Role> role = roleId == null ? Optional.empty() : state.role(roleId);
        if (role.isEmpty()) {
            return Optional.of(error(UNPROCESSABLE, "ROLE_NOT_FOUND", "Uloga ne postoji: " + roleId));
        }
        Set<Perm> lacking = missing(role.get(), access.grants().on(ref));
        if (!lacking.isEmpty()) {
            throw exceeds(lacking);
        }
        return Optional.empty();
    }

    private net.slavus.spaas.rbac.ForbiddenException exceeds(Set<Perm> lacking) {
        return access.deny(GRANT_EXCEEDS_OWN, lacking.iterator().next(), "Uloga ima prava koja na ovom servisu"
                + " nemaš: " + String.join(", ", lacking.stream().map(Perm::id).toList()));
    }

    /** Prava uloge (bez onih koja vrijede samo na klasteru) koja dodjeljivač na servisu nema. */
    private static Set<Perm> missing(Role role, Set<Perm> own) {
        EnumSet<Perm> out = EnumSet.noneOf(Perm.class);
        role.perms().stream().filter(p -> !p.clusterOnly() && !own.contains(p)).forEach(out::add);
        return out;
    }

    private ServiceSpec existing(String name) {
        ServiceName.validate(name);
        ServiceSpec spec = ClusterState.load(git).services().get(name);
        if (spec == null) {
            throw new ServiceNotFoundException(name);
        }
        return spec;
    }

    private String roleName(String id) {
        return state.role(id).map(Role::name).orElse(id);
    }

    private String actor() {
        Principal p = access.principal();
        return p == null ? null : p.username();
    }

    private static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", code, "error", message)).build();
    }
}
