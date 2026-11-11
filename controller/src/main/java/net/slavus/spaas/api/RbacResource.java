package net.slavus.spaas.api;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacConfig;
import net.slavus.spaas.rbac.RbacService;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.rbac.Role;

/**
 * Postavke → Uloge i prava ({@code users.manage} na klasteru): uloge iz {@code cluster/rbac.yml} (ugrađene i vlastite)
 * i katalog prava. Spremanje uloga je jedan commit uz {@code expectedHead} (409 kad se repo u međuvremenu promijenio).
 */
@Path("/api/rbac")
@Produces(MediaType.APPLICATION_JSON)
public class RbacResource {

    /** Uloga; prava redom kataloga. {@code admin} je zaključana ({@code locked}) i ima sva prava. */
    public record RoleView(String id, String name, List<String> perms, boolean builtin, boolean locked) {}

    /** Pravo iz kataloga: id, skupina u GUI-ju i opis. */
    public record PermView(String id, String group, String label) {}

    /** {@code head}: commit na koji se odnose uloge (za {@code expectedHead} pri spremanju). */
    public record RbacView(String head, List<RoleView> roles, List<PermView> perms) {}

    public record RoleRequest(String id, String name, List<String> perms) {}

    /** Sve uloge osim {@code admin} (poslana {@code admin} se ignorira). */
    public record RolesRequest(List<RoleRequest> roles, String expectedHead) {}

    @Inject
    RbacService rbac;

    @Inject
    Access access;

    @Inject
    net.slavus.spaas.rbac.RbacState state;

    @Inject
    Audit audit;

    @Inject
    ProxySecret proxy;

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @GET
    public RbacView get() {
        String head = rbac.head();
        RbacConfig cfg = rbac.current();
        List<RoleView> roles = new ArrayList<>();
        roles.add(view(cfg.role(Role.ADMIN).orElseThrow()));
        cfg.roles().stream().map(RbacResource::view).forEach(roles::add);
        List<PermView> perms = Arrays.stream(Perm.values()).map(p -> new PermView(p.id(), p.group(), p.label()))
                .toList();
        return new RbacView(head, roles, perms);
    }

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/roles")
    @Consumes(MediaType.APPLICATION_JSON)
    public UserResource.CommitResult saveRoles(RolesRequest req, @Context HttpServerRequest http) {
        List<Role> roles = new ArrayList<>();
        for (RoleRequest r : req == null || req.roles() == null ? List.<RoleRequest>of() : req.roles()) {
            if (r == null || Role.ADMIN.equals(r.id())) {
                continue;
            }
            Set<Perm> perms = EnumSet.noneOf(Perm.class);
            for (String p : r.perms() == null ? List.<String>of() : r.perms()) {
                perms.add(Perm.parse(p)); // nepoznato pravo: IllegalArgumentException → 422
            }
            roles.add(new Role(r.id(), r.name(), perms, false, false));
        }
        String user = access.principal() == null ? null : access.principal().username();
        String expected = req == null ? null : req.expectedHead();
        String commit = rbac.saveRoles(roles, expected, user);
        if (!java.util.Objects.equals(commit, expected)) {
            audit.record(user, "izmjena uloga", "commit " + commit, "uloge: " + String.join(", ",
                    roles.stream().map(Role::id).toList()), proxy.clientIp(http));
        }
        return new UserResource.CommitResult(commit);
    }

    /** Tekst {@code rbac.yml} ({@code null} kad ga nema) i razlog zašto nije ispravan ({@code null} kad jest). */
    public record RawView(String head, String yaml, String invalid) {}

    public record RawRequest(String yaml, String expectedHead) {}

    /**
     * Tekst {@code rbac.yml} za popravak. Dok je neispravan, filtar prava pušta samo breakglass (ostali 403
     * {@code RBAC_INVALID}); inače traži {@code users.manage}.
     */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/raw")
    public RawView raw() {
        String head = rbac.head();
        return new RawView(head, rbac.raw().orElse(null), state.invalid().orElse(null));
    }

    /**
     * Sprema tekst {@code rbac.yml} (provjeren kao pri čitanju, prije commita); 409 na stari {@code expectedHead},
     * 422 {@code violations[RBAC_INVALID]} za neispravan tekst. Vraća {@code {commit}}.
     */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/raw")
    @Consumes(MediaType.APPLICATION_JSON)
    public UserResource.CommitResult saveRaw(RawRequest req, @Context HttpServerRequest http) {
        String user = access.principal() == null ? null : access.principal().username();
        String expected = req == null ? null : req.expectedHead();
        // je li datoteka bila neispravna utvrđuje se pod RepoLockom, nad HEAD-om koji commit mijenja; poruka parsera
        // (može citirati sadržaj datoteke) ne ide u audit
        RbacService.RawSaved saved = rbac.saveRawChecked(req == null ? null : req.yaml(), expected, user,
                "rbac: izmjena rbac.yml");
        if (!java.util.Objects.equals(saved.commit(), expected)) {
            audit.record(user, "izmjena rbac.yml", "commit " + saved.commit(),
                    saved.repairedInvalid() ? "popravak neispravnog rbac.yml" : null, proxy.clientIp(http));
        }
        return new UserResource.CommitResult(saved.commit());
    }

    private static RoleView view(Role r) {
        return new RoleView(r.id(), r.name(), Arrays.stream(Perm.values()).filter(r.perms()::contains).map(Perm::id)
                .toList(), r.builtin(), r.locked());
    }
}
