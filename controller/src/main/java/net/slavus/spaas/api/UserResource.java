package net.slavus.spaas.api;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.LoginService;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.ldap.LdapUsers;
import net.slavus.spaas.provision.UserSshKeys;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Assignment;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Rbac;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.rbac.RbacService;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.rbac.Scope;

/**
 * Postavke → Korisnici ({@code users.manage} na klasteru): lokalni računi u bazi kontrolera, izravne dodjele u
 * {@code cluster/rbac.yml} (svaka izmjena je commit kroz {@link RbacService}). Greške su {@code {code, error}}: 404
 * {@code USER_NOT_FOUND}, 409 {@code USER_EXISTS}, 422 {@code USERNAME_INVALID}, {@code USERNAME_RESERVED},
 * {@code PASSWORD_TOO_SHORT}, {@code PASSWORD_TOO_LONG}, {@code DISPLAY_NAME_INVALID}, {@code BREAKGLASS},
 * {@code SELF}. Lozinke se ne pišu ni u audit ni u odgovor.
 */
@Path("/api/users")
@Produces(MediaType.APPLICATION_JSON)
public class UserResource {

    /** Korisnik u popisu; {@code grants} su efektivne dodjele (izravne, LDAP grupe, {@code app.yml}). */
    public record UserView(String username, String displayName, String source, List<String> groups,
            List<Grants.Grant> grants, boolean mfa, String lastLogin, boolean disabled, boolean hasSshKey) {}

    public record CreateRequest(String username, String displayName, String password) {}

    /** Polja koja su null se ne mijenjaju. */
    public record UpdateRequest(String displayName, String password, Boolean disabled) {}

    public record AssignmentRequest(String role, String scope) {}

    /** Commit izmjene {@code rbac.yml} (ili HEAD kad se ništa nije promijenilo). */
    public record CommitResult(String commit) {}

    static final int MAX_DISPLAY_NAME = 128;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int UNPROCESSABLE = 422;

    @Inject
    UserStore users;

    @Inject
    SessionStore sessions;

    @Inject
    net.slavus.spaas.auth.LoginTickets tickets;

    @Inject
    RbacService rbac;

    @Inject
    RbacState state;

    @Inject
    LdapUsers ldapUsers;

    @Inject
    Access access;

    @Inject
    Audit audit;

    @Inject
    ProxySecret proxy;

    @Inject
    UserSshKeys sshKeys;

    /**
     * Lokalni korisnici (i breakglass) i poznati LDAP korisnici (barem jednom prijavljeni, s grupama iz zadnje prijave
     * ili sinkronizacije). LDAP korisnik istog imena kao lokalni račun se ne prikazuje (prijava ide lokalnim).
     */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @GET
    public List<UserView> list() {
        Set<String> withKeys = sshKeys.withKeys();
        List<UserView> out = new ArrayList<>(users.list().stream().map(u -> view(u, withKeys)).toList());
        Set<String> local = new java.util.HashSet<>(out.stream().map(UserView::username).toList());
        for (LdapUsers.Cached u : ldapUsers.list()) {
            if (!local.contains(u.username())) {
                out.add(view(u, withKeys));
            }
        }
        return out;
    }

    /** SSH ključ korisnika za nodeove: {@code {key, fingerprint}}. */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{username}/ssh-key")
    public Response sshKey(@PathParam("username") String username) {
        if (!known(username)) {
            return notFound();
        }
        return Response.ok(net.slavus.spaas.auth.AuthResource.sshKeyView(sshKeys, username)).build();
    }

    /**
     * Postavlja SSH ključ korisnika (commit izvora gui); na nodeove ide kad korisnik ima {@code node.manage} na
     * klasteru. 422 {@code SSH_KEY_INVALID}.
     */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{username}/ssh-key")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putSshKey(@PathParam("username") String username,
            net.slavus.spaas.auth.AuthResource.SshKeyRequest req) {
        if (!known(username)) {
            return notFound();
        }
        return net.slavus.spaas.auth.AuthResource.putSshKey(sshKeys, username, req == null ? null : req.key(),
                actor());
    }

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/{username}/ssh-key")
    public Response deleteSshKey(@PathParam("username") String username) {
        if (!known(username)) {
            return notFound();
        }
        return net.slavus.spaas.auth.AuthResource.deleteSshKey(sshKeys, username, actor());
    }

    private boolean known(String username) {
        return users.exists(username) || ldapUsers.find(username).isPresent();
    }

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(CreateRequest req, @Context HttpServerRequest http) {
        String username = req == null || req.username() == null ? "" : req.username().strip();
        if (!USERNAME.matcher(username).matches()) {
            return error(UNPROCESSABLE, "USERNAME_INVALID",
                    "Korisničko ime smije imati 1–64 znaka: slova, brojke, točku, crticu i podvlaku");
        }
        if (UserStore.isReserved(username)) {
            return error(UNPROCESSABLE, "USERNAME_RESERVED", "Ime " + username + " je rezervirano");
        }
        Optional<Response> bad = checkDisplayName(req.displayName());
        if (bad.isEmpty()) {
            bad = checkPassword(req.password());
        }
        if (bad.isPresent()) {
            return bad.get();
        }
        Optional<String> existing = users.findNameIgnoreCase(username);
        if (existing.isPresent()) {
            return error(Response.Status.CONFLICT.getStatusCode(), "USER_EXISTS",
                    "Korisnik " + existing.get() + " već postoji");
        }
        // lokalni račun imena poznatog LDAP korisnika preuzeo bi njegove dodjele i poslove
        if (ldapUsers.find(username.toLowerCase(java.util.Locale.ROOT)).isPresent()) {
            return error(Response.Status.CONFLICT.getStatusCode(), "USER_EXISTS",
                    "LDAP korisnik " + username.toLowerCase(java.util.Locale.ROOT) + " već postoji");
        }
        // ključ koji je ostao u gitu pod tim imenom (npr. bivši LDAP korisnik) ne prelazi na novi račun
        sshKeys.removeIfPresent(username, actor());
        users.create(username, displayName(req.displayName()), req.password().toCharArray());
        audit.record(actor(), "korisnik stvoren", username, null, ip(http));
        return Response.status(Response.Status.CREATED).entity(view(summary(username))).build();
    }

    /** Lozinka i {@code disabled: true} opozivaju sesije korisnika (vlastita lozinka: sve osim ove sesije). */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{username}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response update(@PathParam("username") String username, UpdateRequest req,
            @CookieParam(SessionFilter.COOKIE) String token, @Context HttpServerRequest http) {
        if (req == null) {
            req = new UpdateRequest(null, null, null);
        }
        if (!users.exists(username)) {
            return notFound();
        }
        boolean protectedChange = req.password() != null || req.disabled() != null;
        if (Breakglass.isName(username) && protectedChange) {
            return error(UNPROCESSABLE, "BREAKGLASS", "Lozinka i stanje računa breakglass mijenjaju se samo"
                    + " prijavom breakglassom ili naredbom spaas breakglass-reset");
        }
        boolean self = username.equals(actor());
        if (self && Boolean.TRUE.equals(req.disabled())) {
            return error(UNPROCESSABLE, "SELF", "Ne možeš onemogućiti sam sebe");
        }
        Optional<Response> bad = req.displayName() == null ? Optional.empty() : checkDisplayName(req.displayName());
        if (bad.isEmpty() && req.password() != null) {
            bad = checkPassword(req.password());
        }
        if (bad.isPresent()) {
            return bad.get();
        }
        List<String> changed = new ArrayList<>();
        if (req.displayName() != null) {
            users.setDisplayName(username, displayName(req.displayName()));
            changed.add("ime");
        }
        if (req.password() != null) {
            users.setPassword(username, req.password().toCharArray());
            tickets.removeFor(username);
            if (self) {
                sessions.deleteOthers(username, token);
            } else {
                sessions.deleteAll(username);
            }
            changed.add("lozinka");
        }
        if (Boolean.FALSE.equals(req.disabled())) {
            users.setDisabled(username, false);
            changed.add("omogućen");
        }
        if (!changed.isEmpty()) {
            audit.record(actor(), "korisnik izmijenjen", username, String.join(", ", changed), ip(http));
        }
        if (Boolean.TRUE.equals(req.disabled())) {
            users.setDisabled(username, true); // opoziva sesije
            audit.record(actor(), "korisnik onemogućen", username, null, ip(http));
        }
        if (req.disabled() != null) {
            // onemogućen korisnik gubi SSH ključ na nodeovima, omogućen ga dobiva natrag
            sshKeys.safeReconcile("korisnik " + username + (req.disabled() ? " onemogućen" : " omogućen"), actor());
        }
        return Response.ok(view(summary(username))).build();
    }

    /** Briše lokalni račun, njegove sesije i (prvo, jednim commitom) njegove izravne dodjele. */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/{username}")
    public Response delete(@PathParam("username") String username, @Context HttpServerRequest http) {
        if (Breakglass.isName(username)) {
            return error(UNPROCESSABLE, "BREAKGLASS", "Račun breakglass se ne može obrisati");
        }
        if (username.equals(actor())) {
            return error(UNPROCESSABLE, "SELF", "Ne možeš obrisati sam sebe");
        }
        if (!users.exists(username)) {
            if (ldapUsers.find(username).isPresent()) {
                // poznati LDAP korisnik: dodjele, predmemorija i sesije; nova prijava (npr. novi DN, druga osoba) počinje
                // bez starih dodjela
                Optional<String> commit = rbac.removeUser(username, actor());
                // ni SSH ključ ne prelazi na novu osobu istog imena
                sshKeys.removeIfPresent(username, actor());
                ldapUsers.delete(username);
                Optional<String> late = rbac.removeUser(username, actor());
                sessions.deleteAll(username, Principal.LDAP);
                audit.record(actor(), "korisnik obrisan", username, "LDAP" + commits(commit, late)
                        .map(c -> ", " + c).orElse(""), ip(http));
                return Response.noContent().build();
            }
            return notFound();
        }
        // dodjele prije računa: ako commit ne uspije, ne ostaju dodjele bez računa (novi račun istog imena bi ih dobio)
        Optional<String> commit = rbac.removeUser(username, actor());
        sshKeys.removeIfPresent(username, actor());
        users.delete(username);
        // dodjela upisana između uklanjanja dodjela i brisanja računa (npr. kartica Pristup, koja pod bravom provjerava
        // da korisnik postoji) ne smije prijeći na novi račun istog imena: uklanja se još jednom
        Optional<String> late = rbac.removeUser(username, actor());
        audit.record(actor(), "korisnik obrisan", username, commits(commit, late).orElse(null), ip(http));
        return Response.noContent().build();
    }

    private static Optional<String> commits(Optional<String> first, Optional<String> late) {
        return java.util.stream.Stream.of(first, late).flatMap(Optional::stream).map(c -> "commit " + c)
                .reduce((a, b) -> a + ", " + b);
    }

    /** Briše TOTP (sljedeća prijava traži novi upis) i opoziva sesije korisnika. */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{username}/totp/reset")
    public Response resetTotp(@PathParam("username") String username, @Context HttpServerRequest http) {
        if (Breakglass.isName(username)) {
            // TOTP breakglassa (kao i lozinka) mijenja se samo prijavom breakglassom ili naredbom breakglass-reset
            return error(UNPROCESSABLE, "BREAKGLASS", "TOTP računa breakglass resetira se samo prijavom breakglassom"
                    + " ili naredbom spaas breakglass-reset");
        }
        if (!users.exists(username)) {
            return notFound();
        }
        users.clearTotp(username);
        tickets.removeFor(username);
        sessions.deleteAll(username);
        audit.record(actor(), "TOTP resetiran", username, null, ip(http));
        return Response.noContent().build();
    }

    /** Zamjenjuje izravne dodjele korisnika ({@code [{role, scope}]}) jednim commitom {@code rbac.yml}. */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{username}/assignments")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response assignments(@PathParam("username") String username, List<AssignmentRequest> req,
            @Context HttpServerRequest http) {
        if (Breakglass.isName(username)) {
            return error(UNPROCESSABLE, "BREAKGLASS",
                    "Račun breakglass ima ugrađenu ulogu Admin klastera i nema dodjela u rbac.yml");
        }
        // lokalni ili poznati LDAP korisnik
        if (!users.exists(username) && ldapUsers.find(username).isEmpty()) {
            return notFound();
        }
        List<Assignment> next = new ArrayList<>();
        for (AssignmentRequest a : req == null ? List.<AssignmentRequest>of() : req) {
            if (a == null) {
                continue;
            }
            // neispravan opseg: IllegalArgumentException → 422
            next.add(new Assignment(username, a.role(), Scope.parse(a.scope())));
        }
        String commit = rbac.replaceAssignments(username, next, actor());
        audit.record(actor(), "dodjela uloga", username, next.isEmpty() ? "bez uloga" : String.join(", ",
                next.stream().map(a -> a.role() + " @ " + a.scope().text()).toList()), ip(http));
        return Response.ok(new CommitResult(commit)).build();
    }

    private UserView view(UserStore.Summary u) {
        return view(u, sshKeys.withKeys());
    }

    private UserView view(UserStore.Summary u, Set<String> withKeys) {
        List<Grants.Grant> grants;
        if (Breakglass.USER.equals(u.username())) {
            grants = Rbac.breakglass().sources();
        } else {
            try {
                grants = state.grants(u.username(), Principal.LOCAL, Set.of()).sources();
            } catch (RbacInvalidException e) {
                grants = List.of();
            }
        }
        return new UserView(u.username(), u.displayName(), Principal.LOCAL, List.of(), grants, u.totpEnabled(),
                u.lastLogin(), u.disabled(), withKeys.contains(u.username()));
    }

    private UserView view(LdapUsers.Cached u, Set<String> withKeys) {
        List<Grants.Grant> grants;
        try {
            grants = state.grants(u.username(), Principal.LDAP, u.groups()).sources();
        } catch (RbacInvalidException e) {
            grants = List.of();
        }
        return new UserView(u.username(), u.displayName(), Principal.LDAP, u.groups().stream().sorted().toList(),
                grants, false, u.lastLogin(), u.disabled(), withKeys.contains(u.username()));
    }

    private UserStore.Summary summary(String username) {
        return users.list().stream().filter(s -> s.username().equals(username)).findFirst().orElseThrow();
    }

    private static Optional<Response> checkPassword(String password) {
        if (password == null || password.length() < LoginService.MIN_PASSWORD) {
            return Optional.of(error(UNPROCESSABLE, "PASSWORD_TOO_SHORT",
                    "Lozinka mora imati najmanje " + LoginService.MIN_PASSWORD + " znakova"));
        }
        if (password.length() > LoginService.MAX_PASSWORD) {
            return Optional.of(error(UNPROCESSABLE, "PASSWORD_TOO_LONG", "Lozinka je predugačka"));
        }
        return Optional.empty();
    }

    private static Optional<Response> checkDisplayName(String name) {
        if (name != null && (name.strip().length() > MAX_DISPLAY_NAME
                || name.chars().anyMatch(Character::isISOControl))) {
            return Optional.of(error(UNPROCESSABLE, "DISPLAY_NAME_INVALID",
                    "Ime smije imati najviše " + MAX_DISPLAY_NAME + " znakova, bez kontrolnih znakova"));
        }
        return Optional.empty();
    }

    private static String displayName(String name) {
        return name == null || name.isBlank() ? null : name.strip();
    }

    /** Prijavljeni korisnik (u načinu „prikaži kao“ izmjene ionako odbija filtar prava). */
    private String actor() {
        Principal p = access.principal();
        return p == null ? null : p.username();
    }

    private String ip(HttpServerRequest http) {
        return proxy.clientIp(http);
    }

    private static Response notFound() {
        return error(Response.Status.NOT_FOUND.getStatusCode(), "USER_NOT_FOUND", "Korisnik ne postoji");
    }

    private static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", code, "error", message)).build();
    }
}
