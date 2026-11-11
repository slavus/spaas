package net.slavus.spaas.api;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.ldap.LdapClient;
import net.slavus.spaas.ldap.LdapConfig;
import net.slavus.spaas.ldap.LdapEndpoint;
import net.slavus.spaas.ldap.LdapSync;
import net.slavus.spaas.ldap.LdapUnavailableException;
import net.slavus.spaas.ldap.UnboundLdapClient;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.GroupMapping;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.rbac.RbacService;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.rbac.Scope;
import net.slavus.spaas.secrets.JaggedAgeCrypto;

/**
 * Postavke → LDAP ({@code users.manage}): postavke u {@code cluster/rbac.yml}, bind lozinka u
 * {@code secrets/ldap.age} (nikad u odgovoru, logu ni auditu), test veze, test korisnika i sinkronizacija. Mrežni
 * pozivi idu izvan RepoLocka.
 */
@Path("/api/ldap")
@Produces(MediaType.APPLICATION_JSON)
public class LdapResource {

    static final String AUDIT_SETTINGS = "LDAP postavke";
    static final String AUDIT_TEST_USER = "LDAP test korisnika";
    static final String AUDIT_TEST = "LDAP test veze";
    static final String PASSWORD_REQUIRED = "BIND_PASSWORD_REQUIRED";
    static final String URL_NOT_ALLOWED = "LDAP_URL_NOT_ALLOWED";
    static final int MAX_PASSWORD = 1024;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int UNPROCESSABLE = 422;

    /** Mapiranje LDAP grupe; {@code scope} je tekst ({@code cluster}, {@code service:x}, {@code label:k=v}). */
    public record GroupDto(String group, String role, String scope) {}

    /** LDAP postavke u API-ju (bez lozinke). */
    public record SettingsDto(boolean enabled, String url, boolean startTls, String bindDn, String userBase,
            String userFilter, String uidAttr, String mailAttr, String nameAttr, String groupBase, String memberAttr,
            Integer syncMinutes, String caCertPem, LdapSettings.InternalLdap service, List<GroupDto> groups) {}

    public record View(String head, SettingsDto settings, boolean hasPassword, String lastSync, String lastError) {}

    /** {@code bindPassword} null ili prazan: lozinka se ne mijenja. */
    public record SaveRequest(SettingsDto settings, String bindPassword, String expectedHead) {
        @Override
        public String toString() {
            return "SaveRequest[expectedHead=" + expectedHead + "]";
        }
    }

    /** Test veze: bez tijela spremljene postavke, inače poslane (lozinka iz zahtjeva ili spremljena). */
    public record TestRequest(SettingsDto settings, String bindPassword) {
        @Override
        public String toString() {
            return "TestRequest";
        }
    }

    /** {@code force}: onemogući i kad bi nestalo više korisnika od praga (administrator potvrđuje, audit). */
    public record SyncRequest(Boolean force) {}

    public record TestUserRequest(String username) {}

    public record TestUserResult(String dn, String username, String displayName, List<String> groups,
            List<Grants.Grant> grants) {}

    @Inject
    RbacService rbacService;

    @Inject
    RbacState rbac;

    @Inject
    LdapConfig config;

    @Inject
    LdapClient client;

    @Inject
    LdapSync sync;

    @Inject
    SessionStore sessions;

    @Inject
    Access access;

    @Inject
    Audit audit;

    @Inject
    ProxySecret proxy;

    @Inject
    jakarta.enterprise.inject.Instance<net.slavus.spaas.repo.GitStore> git;

    @Inject
    net.slavus.spaas.change.ChangeService changes;

    @Inject
    net.slavus.spaas.jobs.JobService jobs;

    @Inject
    net.slavus.spaas.ldap.LdapNetwork network;

    @Inject
    net.slavus.spaas.ldap.LdapAuthenticator authenticator;

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @GET
    public View get() {
        LdapSettings s = rbacService.current().ldap();
        return new View(rbacService.head(), dto(s), config.hasPassword(), sync.lastSync().orElse(null),
                sync.lastError().orElse(null));
    }

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, Object> save(SaveRequest req, @Context HttpServerRequest http) {
        if (req == null || req.settings() == null) {
            throw invalid("RBAC_INVALID", "Nedostaju LDAP postavke");
        }
        LdapSettings next = settings(req.settings());
        LdapSettings old = rbacService.current().ldap();
        String password = blank(req.bindPassword()) ? null : req.bindPassword();
        checkPassword(password);
        checkUrlPolicy(next);
        if (next.service() != null) {
            // interni servis: postoji, internal: true, na edge nodeu (nešifrirani ldap:// samo na mreži spaas-ldap)
            try {
                LdapEndpoint.checkTarget(next, ClusterState.load(git.get()));
            } catch (LdapUnavailableException e) {
                throw invalid("LDAP_SERVICE_INVALID", e.getMessage());
            }
        }
        if (password == null && config.hasPassword() && LdapConfig.endpointChanged(old, next)) {
            // spremljena lozinka ne ide automatski na novu adresu: tko mijenja adresu, upisuje i lozinku
            throw invalid(PASSWORD_REQUIRED, "Promijenjena je adresa LDAP-a: upiši bind lozinku ponovno");
        }
        JaggedAgeCrypto crypto = new JaggedAgeCrypto();
        String commit;
        try {
            commit = rbacService.saveLdap(next, password == null ? null
                    : recipients -> LdapConfig.encryptPassword(crypto, password, recipients), req.expectedHead(),
                    actor());
        } catch (IllegalArgumentException e) {
            // npr. lozinka s novim redom ili navodnikom (EnvFile); poruka bez vrijednosti
            throw invalid("BIND_PASSWORD_INVALID", "Bind lozinka sadrži nedopušteni znak (novi red ili ')");
        }
        if (old.enabled() && (!next.enabled() || LdapConfig.endpointChanged(old, next))) {
            // isključen LDAP ili druga adresa: LDAP sesije se gase odmah, a ne tek istekom
            sessions.deleteSource(Principal.LDAP);
        }
        audit.record(actor(), AUDIT_SETTINGS, null, (next.enabled() ? "uključen" : "isključen") + ", "
                + (next.service() != null ? "interni servis " + next.service().service() : String.valueOf(next.url()))
                + (password != null ? ", nova bind lozinka" : ""), ip(http));
        // interni servis ulazi u mrežu spaas-ldap (a prethodni izlazi) ponovnim spremanjem i primjenom; zatim se
        // kontroler spaja na mrežu
        List<String> warnings = new ArrayList<>(relocate(old.service() == null ? null : old.service().service(),
                next.service() == null ? null : next.service().service()));
        if (next.service() != null) {
            network.ensure().ifPresent(err -> warnings.add("Kontroler nije spojen na mrežu spaas-ldap: " + err));
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("commit", commit);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * Ponovno spremanje servisa čije se članstvo u mreži spaas-ldap mijenja ({@code ChangeService} ga dodaje samo servisu
     * iz {@code ldap.service}). Greška je upozorenje: postavke su već spremljene.
     */
    private List<String> relocate(String oldService, String newService) {
        List<String> warnings = new ArrayList<>();
        java.util.Set<String> affected = new java.util.LinkedHashSet<>();
        if (oldService != null) affected.add(oldService);
        if (newService != null) affected.add(newService);
        for (String svc : affected) {
            try {
                ClusterState st = ClusterState.load(git.get());
                net.slavus.spaas.repo.ServiceSpec spec = st.services().get(svc);
                byte[] compose = st.compose(svc);
                if (spec == null || compose == null || spec.expose() == null) {
                    continue;
                }
                boolean has = ComposeFile.parse(compose).networks(spec.expose().container())
                        .contains(ComposeValidator.LDAP_NETWORK);
                boolean want = svc.equals(newService) && spec.internalOnly()
                        && Objects.equals(spec.node(), st.cluster().edgeNode());
                if (has == want) {
                    continue;
                }
                changes.save(new ChangeRequest(svc, compose, spec, null, svc + ": mreža "
                        + ComposeValidator.LDAP_NETWORK + (want ? "" : " uklonjena") + " (LDAP postavke)", true,
                        git.get().head(), actor()));
            } catch (RuntimeException e) {
                warnings.add(svc + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        return warnings;
    }

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/test")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, List<String>> test(TestRequest req, @Context HttpServerRequest http) {
        LdapSettings saved = rbacService.current().ldap();
        LdapSettings s = req == null || req.settings() == null ? saved : settings(req.settings());
        String problem = s.service() != null ? null : UnboundLdapClient.urlProblem(s);
        if (problem != null) {
            return Map.of("lines", List.of("greška " + problem));
        }
        String password;
        try {
            if (req != null && !blank(req.bindPassword())) {
                password = req.bindPassword();
            } else if (LdapConfig.endpointChanged(saved, s)) {
                return Map.of("lines", List.of("greška Za test druge adrese upiši bind lozinku"));
            } else {
                password = config.bindPassword().orElse(null);
            }
            LdapConfig.Active a = config.resolve(s, password);
            List<String> lines = client.testConnection(a.settings(), a.bindPassword());
            boolean ok = lines.stream().noneMatch(l -> l.startsWith("greška"));
            audit.record(actor(), AUDIT_TEST, host(a.settings()), ok ? "uspjeh" : "neuspjeh", ip(http));
            if (ok) {
                authenticator.ldapReachable();
            }
            return Map.of("lines", lines);
        } catch (LdapUnavailableException e) {
            audit.record(actor(), AUDIT_TEST, host(s), "neuspjeh", ip(http));
            return Map.of("lines", List.of("greška " + e.getMessage()));
        }
    }

    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/test-user")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response testUser(TestUserRequest req, @Context HttpServerRequest http) {
        String username = req == null || req.username() == null ? "" : req.username().strip();
        if (!USERNAME.matcher(username).matches()) {
            return error(UNPROCESSABLE, "USERNAME_INVALID", "Neispravno korisničko ime");
        }
        LdapSettings saved = rbacService.current().ldap();
        Optional<LdapClient.LdapUser> u;
        try {
            LdapConfig.Active a = config.resolve(saved, config.bindPassword().orElse(null));
            u = client.lookup(a.settings(), a.bindPassword(), username);
        } catch (LdapUnavailableException e) {
            return error(Response.Status.SERVICE_UNAVAILABLE.getStatusCode(), "LDAP_UNAVAILABLE", e.getMessage());
        }
        authenticator.ldapReachable();
        audit.record(actor(), AUDIT_TEST_USER, username, u.isPresent() ? "pronađen" : "nije pronađen", ip(http));
        if (u.isEmpty()) {
            return error(Response.Status.NOT_FOUND.getStatusCode(), "USER_NOT_FOUND",
                    "Korisnik nije pronađen u LDAP-u");
        }
        LdapClient.LdapUser user = u.get();
        List<Grants.Grant> grants;
        try {
            grants = rbac.grants(user.username(), Principal.LDAP, user.groups()).sources();
        } catch (RbacInvalidException e) {
            grants = List.of();
        }
        return Response.ok(new TestUserResult(user.dn(), user.username(), user.displayName(),
                user.groups().stream().sorted().toList(), grants)).build();
    }

    /**
     * „Sinkroniziraj LDAP sada“ kao posao: 202 {@code {jobId}}; ishod je u logu posla. {@code force} potvrđuje
     * onemogućavanje iznad praga (bilježi se u audit kao prisilno).
     */
    @Requires(value = Perm.USERS_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/sync")
    @Consumes(MediaType.WILDCARD)
    public Response syncNow(SyncRequest req) {
        boolean force = req != null && Boolean.TRUE.equals(req.force());
        String user = actor();
        String id = jobs.start("LDAP sinkronizacija" + (force ? " (prisilno)" : ""), user, job -> {
            var step = job.step("Sinkronizacija");
            LdapSync.SyncResult r = sync.syncNow(user, force);
            String summary = "korisnika " + r.users() + ", onemogućeno " + r.disabled() + ", promijenjene grupe "
                    + r.changed();
            if (r.error() != null) {
                step.fail(r.error());
                throw new IllegalStateException(r.error());
            }
            step.ok(summary);
        });
        return Response.accepted(Map.of("jobId", id)).build();
    }

    private static String host(LdapSettings s) {
        if (s.service() != null) {
            return "interni servis " + s.service().service();
        }
        try {
            com.unboundid.ldap.sdk.LDAPURL u = new com.unboundid.ldap.sdk.LDAPURL(s.url());
            return u.getHost() + ":" + u.getPort();
        } catch (com.unboundid.ldap.sdk.LDAPException | RuntimeException e) {
            return "neispravan URL";
        }
    }

    private static void checkUrlPolicy(LdapSettings s) {
        if (s.service() != null) {
            return; // interni servis: adresu daje LdapEndpoint (samo servis s internal: true)
        }
        if (s.url() == null && !s.enabled()) {
            return;
        }
        String problem = UnboundLdapClient.urlProblem(s);
        if (problem != null) {
            throw invalid(URL_NOT_ALLOWED, problem);
        }
    }

    private static void checkPassword(String password) {
        if (password != null && (password.length() > MAX_PASSWORD
                || password.chars().anyMatch(c -> c == '\n' || c == '\r' || c == '\''))) {
            throw invalid("BIND_PASSWORD_INVALID", "Bind lozinka sadrži nedopušteni znak (novi red ili ') ili je"
                    + " predugačka");
        }
    }

    static LdapSettings settings(SettingsDto d) {
        List<GroupMapping> groups = new ArrayList<>();
        for (GroupDto g : d.groups() == null ? List.<GroupDto>of() : d.groups()) {
            if (g == null) {
                continue;
            }
            Scope scope;
            try {
                scope = Scope.parse(g.scope());
            } catch (IllegalArgumentException | NullPointerException e) {
                throw invalid("RBAC_INVALID", "Neispravan opseg mapiranja grupe: " + g.scope());
            }
            groups.add(new GroupMapping(trim(g.group()), g.role(), scope));
        }
        LdapSettings def = LdapSettings.defaults();
        return new LdapSettings(d.enabled(), trim(d.url()), d.startTls(), trim(d.bindDn()), trim(d.userBase()),
                or(d.userFilter(), def.userFilter()), or(d.uidAttr(), def.uidAttr()), or(d.mailAttr(), def.mailAttr()),
                or(d.nameAttr(), def.nameAttr()), trim(d.groupBase()), or(d.memberAttr(), def.memberAttr()),
                d.syncMinutes() == null ? def.syncMinutes() : d.syncMinutes(), trim(d.caCertPem()), d.service(),
                groups);
    }

    static SettingsDto dto(LdapSettings s) {
        return new SettingsDto(s.enabled(), s.url(), s.startTls(), s.bindDn(), s.userBase(), s.userFilter(),
                s.uidAttr(), s.mailAttr(), s.nameAttr(), s.groupBase(), s.memberAttr(), s.syncMinutes(), s.caCertPem(),
                s.service(), s.groups().stream().map(g -> new GroupDto(g.group(), g.role(), g.scope().text()))
                        .toList());
    }

    private String actor() {
        Principal p = access.principal();
        return p == null ? null : p.username();
    }

    private String ip(HttpServerRequest http) {
        return proxy.clientIp(http);
    }

    private static String trim(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    private static String or(String v, String def) {
        return v == null || v.isBlank() ? def : v.strip();
    }

    private static boolean blank(String v) {
        return v == null || v.isEmpty();
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    private static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", code, "error", message)).build();
    }
}
