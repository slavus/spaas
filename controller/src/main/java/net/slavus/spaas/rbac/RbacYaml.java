package net.slavus.spaas.rbac;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Čitanje, provjera i pisanje {@code cluster/rbac.yml}. Pisanje je stabilno: ugrađene uloge sa zadanim imenom i
 * pravima se izostavljaju, ostale idu redom ugrađene pa vlastite po id-u, dodjele i mapiranja grupa po korisniku
 * (grupi), ulozi i opsegu, prava redom kataloga.
 */
public final class RbacYaml {

    static final Pattern ROLE_ID = Pattern.compile("[a-z][a-z0-9-]{1,31}");
    static final Pattern USER = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    static final String BREAKGLASS = "breakglass";
    static final Set<Integer> SYNC_MINUTES = Set.of(0, 15, 60);
    static final int MAX_ROLE_NAME = 64;
    /** Ime kontejnera u composeu (kao Docker Compose servis). */
    static final Pattern CONTAINER = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}");
    /** Ime LDAP atributa (RFC 4512 descr) ili OID. */
    static final Pattern ATTRIBUTE = Pattern.compile("[A-Za-z][A-Za-z0-9-]{0,63}|[0-9]+(\\.[0-9]+){1,31}");

    private RbacYaml() {}

    @RegisterForReflection
    @JsonPropertyOrder({"roles", "assignments", "ldap"})
    record FileDto(List<RoleDto> roles, List<AssignmentDto> assignments, LdapDto ldap) {}

    @RegisterForReflection
    @JsonPropertyOrder({"id", "name", "perms"})
    record RoleDto(String id, String name, List<String> perms) {}

    @RegisterForReflection
    @JsonPropertyOrder({"user", "role", "scope"})
    record AssignmentDto(String user, String role, String scope) {}

    @RegisterForReflection
    @JsonPropertyOrder({"group", "role", "scope"})
    record GroupDto(String group, String role, String scope) {}

    @RegisterForReflection
    @JsonPropertyOrder({"service", "container", "port"})
    record InternalDto(String service, String container, Integer port) {}

    @RegisterForReflection
    @JsonPropertyOrder({"enabled", "url", "startTls", "bindDn", "userBase", "userFilter", "uidAttr", "mailAttr",
        "nameAttr", "groupBase", "memberAttr", "syncMinutes", "caCertPem", "service", "groups"})
    record LdapDto(Boolean enabled, String url, Boolean startTls, String bindDn, String userBase, String userFilter,
            String uidAttr, String mailAttr, String nameAttr, String groupBase, String memberAttr, Integer syncMinutes,
            String caCertPem, InternalDto service, List<GroupDto> groups) {}

    public static RbacConfig parse(byte[] yaml) {
        FileDto f;
        try {
            f = yaml.length == 0 ? null : RepoYaml.readStrict(yaml, FileDto.class);
        } catch (UncheckedIOException e) {
            String msg = e.getCause() instanceof JsonProcessingException j ? j.getOriginalMessage() : e.getMessage();
            throw new RbacInvalidException("rbac.yml nije ispravan YAML: " + msg);
        }
        if (f == null) {
            return RbacConfig.empty();
        }
        List<Role> roles = roles(f.roles());
        Set<String> roleIds = new HashSet<>();
        roleIds.add(Role.ADMIN);
        roles.forEach(r -> roleIds.add(r.id()));
        List<Assignment> assignments = new ArrayList<>();
        for (AssignmentDto a : nonNull(f.assignments())) {
            if (a == null || a.user() == null || !USER.matcher(a.user()).matches()) {
                throw new RbacInvalidException("Neispravno korisničko ime u dodjeli: " + (a == null ? null : a.user()));
            }
            if (BREAKGLASS.equals(a.user().toLowerCase(java.util.Locale.ROOT))) {
                throw new RbacInvalidException("Račun breakglass ne može imati dodjele u rbac.yml");
            }
            assignments.add(new Assignment(a.user(), role(a.role(), roleIds), adminScope(a.role(), scope(a.scope()))));
        }
        return new RbacConfig(roles, assignments, ldap(f.ldap(), roleIds));
    }

    private static List<Role> roles(List<RoleDto> dtos) {
        Map<String, Role> builtin = new LinkedHashMap<>();
        Role.builtins().stream().filter(r -> !r.id().equals(Role.ADMIN)).forEach(r -> builtin.put(r.id(), r));
        List<Role> custom = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (RoleDto d : nonNull(dtos)) {
            if (d == null || d.id() == null || !ROLE_ID.matcher(d.id()).matches()) {
                throw new RbacInvalidException("Neispravan id uloge: " + (d == null ? null : d.id()));
            }
            if (d.id().equals(Role.ADMIN)) {
                throw new RbacInvalidException("Uloga admin je ugrađena i zaključana; ne smije biti u roles");
            }
            if (!seen.add(d.id())) {
                throw new RbacInvalidException("Uloga " + d.id() + " je navedena više puta");
            }
            List<Perm> perms = new ArrayList<>();
            for (String p : nonNull(d.perms())) {
                try {
                    perms.add(Perm.parse(p));
                } catch (IllegalArgumentException e) {
                    throw new RbacInvalidException("Uloga " + d.id() + ": nepoznato pravo " + p);
                }
            }
            if (d.name() != null && (d.name().length() > MAX_ROLE_NAME
                    || d.name().chars().anyMatch(Character::isISOControl))) {
                throw new RbacInvalidException("Uloga " + d.id() + ": ime smije imati najviše " + MAX_ROLE_NAME
                        + " znakova, bez kontrolnih znakova");
            }
            Role b = builtin.get(d.id());
            if (b != null) {
                builtin.put(d.id(), b.with(d.name() == null || d.name().isBlank() ? b.name() : d.name(),
                        Set.copyOf(perms)));
            } else {
                String name = d.name() == null || d.name().isBlank() ? d.id() : d.name();
                custom.add(new Role(d.id(), name, Set.copyOf(perms), false, false));
            }
        }
        custom.sort(Comparator.comparing(Role::id));
        List<Role> out = new ArrayList<>(builtin.values());
        out.addAll(custom);
        return out;
    }

    private static String role(String id, Set<String> roleIds) {
        if (id == null || !roleIds.contains(id)) {
            throw new RbacInvalidException("Nepoznata uloga: " + id);
        }
        return id;
    }

    /**
     * Ugrađene uloge {@code admin} i {@code operator} (prava i za klaster) dodjeljuju se samo na cijelom klasteru;
     * na servisu ili oznaci bi tiho izgubile dio prava, a kartica Pristup ih ionako ne dodjeljuje.
     */
    private static Scope adminScope(String role, Scope scope) {
        if (Role.CLUSTER_ONLY_ROLES.contains(role) && !(scope instanceof Scope.Cluster)) {
            throw new RbacInvalidException("Uloga " + role + " (" + (Role.ADMIN.equals(role) ? "Admin klastera"
                    : "Operater") + ") dodjeljuje se samo na opsegu cluster, a ne " + scope.text());
        }
        return scope;
    }

    private static Scope scope(String text) {
        try {
            return Scope.parse(text);
        } catch (IllegalArgumentException e) {
            throw new RbacInvalidException(e.getMessage());
        }
    }

    private static LdapSettings ldap(LdapDto d, Set<String> roleIds) {
        LdapSettings def = LdapSettings.defaults();
        if (d == null) {
            return def;
        }
        int sync = d.syncMinutes() == null ? def.syncMinutes() : d.syncMinutes();
        if (!SYNC_MINUTES.contains(sync)) {
            throw new RbacInvalidException("ldap.syncMinutes mora biti 0, 15 ili 60, a ne " + sync);
        }
        boolean enabled = Boolean.TRUE.equals(d.enabled());
        if (d.url() != null && !(d.url().startsWith("ldap://") || d.url().startsWith("ldaps://"))) {
            throw new RbacInvalidException("ldap.url mora počinjati s ldap:// ili ldaps://");
        }
        if (d.url() != null && !validUrl(d.url())) {
            throw new RbacInvalidException("ldap.url nije ispravan LDAP URL s hostom: " + d.url());
        }
        if (enabled && (d.url() == null || d.url().isBlank()) && d.service() == null) {
            throw new RbacInvalidException("ldap.url (ili ldap.service) je obavezan kad je LDAP uključen");
        }
        dn("ldap.bindDn", d.bindDn());
        dn("ldap.userBase", d.userBase());
        dn("ldap.groupBase", d.groupBase());
        if (d.userFilter() != null && !d.userFilter().isBlank()) {
            try {
                com.unboundid.ldap.sdk.Filter.create(d.userFilter());
            } catch (com.unboundid.ldap.sdk.LDAPException e) {
                throw new RbacInvalidException("ldap.userFilter nije ispravan LDAP filtar: " + d.userFilter());
            }
        }
        for (String[] attr : new String[][] {{"uidAttr", d.uidAttr()}, {"mailAttr", d.mailAttr()},
                {"nameAttr", d.nameAttr()}, {"memberAttr", d.memberAttr()}}) {
            if (attr[1] != null && !attr[1].isBlank() && !ATTRIBUTE.matcher(attr[1]).matches()) {
                throw new RbacInvalidException("ldap." + attr[0] + " nije ispravno ime LDAP atributa: " + attr[1]);
            }
        }
        LdapSettings.InternalLdap svc = null;
        if (d.service() != null) {
            InternalDto s = d.service();
            if (s.service() == null || s.container() == null || s.port() == null || s.port() < 1
                    || s.port() > 65535) {
                throw new RbacInvalidException("ldap.service traži service, container i port");
            }
            if (!net.slavus.spaas.repo.ServiceName.isValid(s.service())) {
                throw new RbacInvalidException("ldap.service.service nije ispravno ime servisa: " + s.service());
            }
            if (!CONTAINER.matcher(s.container()).matches()) {
                throw new RbacInvalidException("ldap.service.container nije ispravno ime kontejnera: "
                        + s.container());
            }
            svc = new LdapSettings.InternalLdap(s.service(), s.container(), s.port());
        }
        List<GroupMapping> groups = new ArrayList<>();
        for (GroupDto g : nonNull(d.groups())) {
            if (g == null || g.group() == null || g.group().isBlank()) {
                throw new RbacInvalidException("ldap.groups: grupa nije zadana");
            }
            dn("ldap.groups", g.group());
            groups.add(new GroupMapping(g.group(), role(g.role(), roleIds), adminScope(g.role(), scope(g.scope()))));
        }
        return new LdapSettings(enabled, d.url(), Boolean.TRUE.equals(d.startTls()), d.bindDn(), d.userBase(),
                or(d.userFilter(), def.userFilter()), or(d.uidAttr(), def.uidAttr()),
                or(d.mailAttr(), def.mailAttr()), or(d.nameAttr(), def.nameAttr()), d.groupBase(),
                or(d.memberAttr(), def.memberAttr()), sync, d.caCertPem(), svc, groups);
    }

    public static byte[] write(RbacConfig c) {
        List<RoleDto> roles = new ArrayList<>();
        List<Role> custom = new ArrayList<>();
        for (Role r : c.roles()) {
            if (r.id().equals(Role.ADMIN)) {
                continue;
            }
            Role def = Role.builtin(r.id()).orElse(null);
            if (def == null) {
                custom.add(r);
            } else if (!def.name().equals(r.name()) || !def.perms().equals(r.perms())) {
                roles.add(dto(r));
            }
        }
        roles.sort(Comparator.comparingInt(d -> builtinIndex(d.id())));
        custom.stream().sorted(Comparator.comparing(Role::id)).forEach(r -> roles.add(dto(r)));
        List<AssignmentDto> asg = c.assignments().stream()
                .sorted(Comparator.comparing(Assignment::user).thenComparing(Assignment::role)
                        .thenComparing(a -> a.scope().text()))
                .map(a -> new AssignmentDto(a.user(), a.role(), a.scope().text())).toList();
        LdapDto ldap = c.ldap().equals(LdapSettings.defaults()) ? null : dto(c.ldap());
        return RepoYaml.write(new FileDto(roles.isEmpty() ? null : roles, asg.isEmpty() ? null : asg, ldap));
    }

    private static int builtinIndex(String id) {
        List<Role> b = Role.builtins();
        for (int i = 0; i < b.size(); i++) {
            if (b.get(i).id().equals(id)) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static RoleDto dto(Role r) {
        return new RoleDto(r.id(), r.name(), r.perms().stream().map(Perm::id).toList());
    }

    private static LdapDto dto(LdapSettings l) {
        List<GroupDto> groups = l.groups().stream()
                .sorted(Comparator.comparing(GroupMapping::group).thenComparing(GroupMapping::role)
                        .thenComparing(g -> g.scope().text()))
                .map(g -> new GroupDto(g.group(), g.role(), g.scope().text())).toList();
        InternalDto svc = l.service() == null ? null
                : new InternalDto(l.service().service(), l.service().container(), l.service().port());
        return new LdapDto(l.enabled(), l.url(), l.startTls(), l.bindDn(), l.userBase(), l.userFilter(), l.uidAttr(),
                l.mailAttr(), l.nameAttr(), l.groupBase(), l.memberAttr(), l.syncMinutes(), l.caCertPem(), svc,
                groups.isEmpty() ? null : groups);
    }

    /** DN (null i prazno su dopušteni: polje nije postavljeno) po RFC 4514, provjerom UnboundID SDK-a. */
    private static void dn(String field, String value) {
        if (value != null && !value.isBlank() && !com.unboundid.ldap.sdk.DN.isValidDN(value)) {
            throw new RbacInvalidException(field + " nije ispravan DN: " + value);
        }
    }

    private static boolean validUrl(String url) {
        try {
            String host = new com.unboundid.ldap.sdk.LDAPURL(url.strip()).getHost();
            return host != null && !host.isBlank();
        } catch (com.unboundid.ldap.sdk.LDAPException e) {
            return false;
        }
    }

    private static String or(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    private static <T> List<T> nonNull(List<T> l) {
        return Objects.requireNonNullElse(l, List.of());
    }
}
