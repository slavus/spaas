package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

class RbacTest {

    static final ServiceRef OUTLINE = new ServiceRef("outline", Map.of("tim", "office"));
    static final ServiceRef GITEA = new ServiceRef("gitea", Map.of("tim", "web"));

    static RbacConfig cfg(String yaml) {
        return RbacYaml.parse(yaml.getBytes(StandardCharsets.UTF_8));
    }

    static ServiceSpec spec(String name, Map<String, String> labels, List<String> admins) {
        return new ServiceSpec(name, "hel10", labels, null, null, null, null, admins);
    }

    static Map<String, ServiceSpec> services() {
        return Map.of("outline", spec("outline", Map.of("tim", "office"), null),
                "gitea", spec("gitea", Map.of("tim", "web"), List.of("ana")));
    }

    static Set<String> ids(Set<Perm> perms) {
        return perms.stream().map(Perm::id).collect(Collectors.toSet());
    }

    @Test
    void builtinRolesMatchMockup() {
        List<Role> b = Role.builtins();
        assertEquals(List.of("admin", "operator", "owner", "dev", "viewer"), b.stream().map(Role::id).toList());
        assertEquals(List.of("Admin klastera", "Operater", "Vlasnik servisa", "Developer", "Čitač"),
                b.stream().map(Role::name).toList());
        assertEquals(17, Perm.values().length);
        assertEquals(EnumSet.allOf(Perm.class), b.get(0).perms());
        assertTrue(b.get(0).locked());
        assertTrue(b.stream().allMatch(Role::builtin));
        assertTrue(b.stream().skip(1).noneMatch(Role::locked));
        Set<String> all = ids(EnumSet.allOf(Perm.class));
        Set<String> operator = new java.util.HashSet<>(all);
        operator.removeAll(Set.of("users.manage", "cluster.settings", "svc.access"));
        assertEquals(operator, ids(b.get(1).perms()));
        assertEquals(Set.of("svc.view", "svc.logs", "svc.control", "svc.deploy", "svc.upgrade", "svc.env",
                "svc.secrets", "svc.backup", "svc.restore", "svc.delete", "svc.access"), ids(b.get(2).perms()));
        assertEquals(Set.of("svc.view", "svc.logs", "svc.control", "svc.deploy", "svc.upgrade", "svc.env",
                "svc.backup"), ids(b.get(3).perms()));
        assertEquals(Set.of("svc.view", "svc.logs", "node.view"), ids(b.get(4).perms()));
        assertEquals(Set.of("svc.view", "svc.logs", "svc.control", "svc.deploy", "svc.upgrade", "svc.env",
                "svc.secrets", "svc.backup", "svc.restore", "svc.create", "svc.delete", "svc.access", "node.view",
                "node.manage", "cluster.settings", "users.manage", "audit.view"), all);
        assertTrue(Perm.NODE_VIEW.clusterOnly() && Perm.AUDIT_VIEW.clusterOnly() && !Perm.SVC_CREATE.clusterOnly());
        assertEquals("Infrastruktura", Perm.NODE_MANAGE.group());
        assertEquals("Klaster", Perm.USERS_MANAGE.group());
        assertEquals("čitanje tajni", Perm.SVC_SECRETS.label());
        assertEquals(Perm.SVC_ENV, Perm.parse("svc.env"));
    }

    @Test
    void clusterOnlyPermsNeedClusterScope() {
        Grants g = Rbac.grants("ivo", Set.of(),
                cfg("roles:\n- {id: ops, name: Ops, perms: [svc.view, svc.deploy, node.view, audit.view]}\n"
                        + "assignments:\n- {user: ivo, role: ops, scope: 'service:outline'}\n"), services());
        assertFalse(g.can(Perm.NODE_VIEW, OUTLINE));
        assertFalse(g.canCluster(Perm.NODE_VIEW));
        assertTrue(g.can(Perm.SVC_DEPLOY, OUTLINE));
        assertFalse(g.can(Perm.SVC_DEPLOY, GITEA));
        assertFalse(g.on(OUTLINE).contains(Perm.AUDIT_VIEW));
        assertTrue(g.cluster().isEmpty());
        assertTrue(g.canAnyService(Perm.SVC_DEPLOY));
        assertFalse(g.canAnyService(Perm.NODE_VIEW));
        assertTrue(g.any());

        Grants c = Rbac.grants("ivo", Set.of(),
                cfg("assignments:\n- {user: ivo, role: operator, scope: cluster}\n"), services());
        assertTrue(c.canCluster(Perm.NODE_VIEW));
        assertTrue(c.can(Perm.SVC_DEPLOY, GITEA));
        assertFalse(c.canCluster(Perm.USERS_MANAGE));
    }

    @Test
    void labelScopeMatchesTeam() {
        Grants g = Rbac.grants("marko", Set.of(),
                cfg("assignments:\n- {user: marko, role: viewer, scope: 'label:tim=office'}\n"), services());
        assertTrue(g.can(Perm.SVC_VIEW, OUTLINE));
        assertFalse(g.can(Perm.SVC_VIEW, GITEA));
        assertFalse(g.can(Perm.SVC_VIEW, new ServiceRef("bez", Map.of())));
        assertEquals(EnumSet.of(Perm.SVC_VIEW, Perm.SVC_LOGS), g.on(OUTLINE));
        assertFalse(g.canCluster(Perm.NODE_VIEW), "node.view kroz oznaku ne vrijedi");
    }

    @Test
    void appYmlAdminsAreOwners() {
        Grants g = Rbac.grants("ana", Set.of(), RbacConfig.empty(), services());
        assertTrue(g.can(Perm.SVC_SECRETS, GITEA));
        assertFalse(g.can(Perm.SVC_VIEW, OUTLINE));
        assertEquals(List.of(new Grants.Grant("owner", new Scope.Service("gitea"), "app.yml")), g.sources());
        assertTrue(g.any());
        assertFalse(Rbac.grants("nitko", Set.of(), RbacConfig.empty(), services()).any());
    }

    @Test
    void ldapGroupGrants() {
        RbacConfig c = cfg("""
                ldap:
                  enabled: true
                  url: ldaps://ldap.example.hr:636
                  groups:
                  - {group: "cn=Office, ou=groups,dc=example,dc=hr", role: viewer, scope: "label:tim=office"}
                  - {group: "cn=ops,ou=groups,dc=example,dc=hr", role: operator, scope: cluster}
                """);
        Grants g = Rbac.grants("petra", Set.of("CN=office,OU=Groups , DC=example,dc=hr"), c, services());
        assertTrue(g.can(Perm.SVC_LOGS, OUTLINE));
        assertFalse(g.can(Perm.SVC_LOGS, GITEA));
        assertFalse(g.canCluster(Perm.NODE_VIEW));
        assertEquals(List.of(new Grants.Grant("viewer", new Scope.Label("tim", "office"),
                "LDAP cn=Office, ou=groups,dc=example,dc=hr")), g.sources());

        Grants ops = Rbac.grants("ivana", Set.of("cn=ops,ou=groups,dc=example,dc=hr"), c, services());
        assertTrue(ops.canCluster(Perm.NODE_MANAGE));

        RbacConfig off = new RbacConfig(c.roles(), c.assignments(), c.ldap().withEnabled(false));
        assertFalse(Rbac.grants("ivana", Set.of("cn=ops,ou=groups,dc=example,dc=hr"), off, services()).any(),
                "isključen LDAP: mapiranja grupa ne vrijede");
    }

    @Test
    void groupDnComparedByUnboundIdNormalization() {
        RbacConfig c = cfg("""
                ldap:
                  enabled: true
                  url: ldaps://ldap.example.hr:636
                  groups:
                  - {group: 'cn=Doe\\, John,ou=groups,dc=example,dc=hr', role: viewer, scope: cluster}
                """);
        // escapani zarez, hex escape i razmaci: isti DN
        for (String dn : List.of("CN=doe\\, john, OU=Groups,DC=example,dc=hr", "cn=Doe\\2c John,ou=groups,dc=example,dc=hr")) {
            assertTrue(Rbac.grants("petra", Set.of(dn), c, services()).canCluster(Perm.NODE_VIEW), dn);
        }
        // grupa cn=Doe (bez nastavka imena) nije ista grupa
        assertFalse(Rbac.grants("petra", Set.of("cn=Doe,ou=groups,dc=example,dc=hr"), c, services()).any());
        assertEquals(Rbac.normalizeDn("cn=a, dc=b"), Rbac.normalizeDn("CN=A,DC=B"));
    }

    @Test
    void ldapServiceNeedsUsersManage() {
        RbacConfig c = cfg("""
                assignments:
                - {user: ana, role: owner, scope: "service:outline"}
                - {user: ivana, role: admin, scope: cluster}
                - {user: ops, role: operator, scope: cluster}
                ldap:
                  service: {service: outline, container: outline, port: 389}
                """);
        Grants ana = Rbac.grants("ana", Set.of(), c, services());
        assertTrue(ana.can(Perm.SVC_VIEW, OUTLINE));
        assertTrue(ana.can(Perm.SVC_LOGS, OUTLINE));
        for (Perm p : List.of(Perm.SVC_DEPLOY, Perm.SVC_ENV, Perm.SVC_SECRETS, Perm.SVC_RESTORE, Perm.SVC_DELETE,
                Perm.SVC_ACCESS, Perm.SVC_UPGRADE, Perm.SVC_CONTROL, Perm.SVC_BACKUP)) {
            assertFalse(ana.can(p, OUTLINE), p.id());
        }
        assertEquals(EnumSet.of(Perm.SVC_VIEW, Perm.SVC_LOGS), EnumSet.copyOf(ana.on(OUTLINE)));
        assertFalse(Rbac.grants("ops", Set.of(), c, services()).can(Perm.SVC_DEPLOY, OUTLINE));
        assertTrue(Rbac.grants("ops", Set.of(), c, services()).can(Perm.SVC_DEPLOY, GITEA));
        assertTrue(Rbac.grants("ivana", Set.of(), c, services()).can(Perm.SVC_DEPLOY, OUTLINE));
    }

    @Test
    void invalidRbacYmlOnlyBreakglassWorks() {
        assertThrows(RbacInvalidException.class, () -> cfg("assignments: [ {user: \n"));
        assertThrows(RbacInvalidException.class, () -> cfg("assignments: 7\n"));
        Grants b = Rbac.breakglass();
        assertTrue(b.canCluster(Perm.USERS_MANAGE));
        assertEquals(EnumSet.allOf(Perm.class), b.cluster());
        assertTrue(b.can(Perm.SVC_SECRETS, GITEA));
        assertEquals("admin", b.sources().get(0).role());
        assertEquals(Scope.CLUSTER, b.sources().get(0).scope());
    }

    @Test
    void rbacWithoutAdminsBreakglassStillAdmin() {
        RbacConfig c = cfg("assignments:\n- {user: hrvoje, role: viewer, scope: cluster}\n");
        Grants h = Rbac.grants("hrvoje", Set.of(), c, services());
        assertFalse(h.canCluster(Perm.USERS_MANAGE));
        assertTrue(h.canCluster(Perm.NODE_VIEW));
        Grants b = Rbac.grants("breakglass", Set.of(), c, services());
        assertTrue(b.canCluster(Perm.USERS_MANAGE));
        assertEquals(Rbac.breakglass().sources(), b.sources());
        assertTrue(Rbac.grants("breakglass", Set.of(), RbacConfig.empty(), Map.of()).canCluster(Perm.AUDIT_VIEW));
        // samo točno ime: inačica slovima nema ni prava breakglassa ni ikakve druge
        RbacConfig withVariant = new RbacConfig(c.roles(), List.of(new Assignment("BreakGlass", "viewer",
                Scope.CLUSTER)), null);
        assertFalse(Rbac.grants("BreakGlass", Set.of(), withVariant, services()).any());
    }

    @Test
    void customRoleAndOverriddenBuiltin() {
        RbacConfig c = cfg("""
                roles:
                - {id: dev, name: Developer, perms: [svc.view]}
                - {id: auditor, name: Revizor, perms: [audit.view, svc.view]}
                assignments:
                - {user: zoran, role: dev, scope: cluster}
                - {user: zoran, role: auditor, scope: 'service:gitea'}
                """);
        Grants g = Rbac.grants("zoran", Set.of(), c, services());
        assertEquals(EnumSet.of(Perm.SVC_VIEW), g.on(OUTLINE));
        assertEquals(EnumSet.of(Perm.SVC_VIEW), g.cluster());
        assertFalse(g.canCluster(Perm.AUDIT_VIEW));
        assertEquals(2, g.sources().size());
        assertEquals("izravno", g.sources().get(0).origin());
    }
}
