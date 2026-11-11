package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class RbacYamlTest {

    /** Kanonski oblik: ono što {@link RbacYaml#write} piše (ugrađene uloge sa zadanim pravima se izostavljaju). */
    static final String CANONICAL = """
            roles:
            - id: operator
              name: Operater
              perms:
              - svc.view
              - svc.logs
              - node.view
            - id: auditor
              name: Revizor
              perms:
              - node.view
              - audit.view
            assignments:
            - user: ana
              role: owner
              scope: service:outline
            - user: hrvoje
              role: admin
              scope: cluster
            - user: marko
              role: viewer
              scope: label:tim=office
            ldap:
              enabled: true
              url: ldaps://ldap.example.hr:636
              startTls: false
              bindDn: "cn=spaas,ou=services,dc=example,dc=hr"
              userBase: "ou=people,dc=example,dc=hr"
              userFilter: (objectClass=inetOrgPerson)
              uidAttr: uid
              mailAttr: mail
              nameAttr: displayName
              groupBase: "ou=groups,dc=example,dc=hr"
              memberAttr: memberOf
              syncMinutes: 15
              service:
                service: openldap
                container: openldap
                port: 389
              groups:
              - group: "cn=ops,ou=groups,dc=example,dc=hr"
                role: operator
                scope: cluster
              - group: "cn=spaas-admins,ou=groups,dc=example,dc=hr"
                role: admin
                scope: cluster
            """;

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void roundTripStable() {
        RbacConfig cfg = RbacYaml.parse(b(CANONICAL));
        assertEquals(CANONICAL, new String(RbacYaml.write(cfg), StandardCharsets.UTF_8));
        assertEquals(cfg, RbacYaml.parse(RbacYaml.write(cfg)));
    }

    @Test
    void parsesCanonicalExample() {
        RbacConfig cfg = RbacYaml.parse(b(CANONICAL));
        Role op = cfg.role("operator").orElseThrow();
        assertEquals(EnumSet.of(Perm.SVC_VIEW, Perm.SVC_LOGS, Perm.NODE_VIEW), op.perms());
        assertTrue(op.builtin());
        Role dev = cfg.role("dev").orElseThrow();
        assertEquals(Role.builtin("dev").orElseThrow().perms(), dev.perms(), "ugrađena uloga bez zapisa: zadano");
        Role auditor = cfg.role("auditor").orElseThrow();
        assertFalse(auditor.builtin());
        assertEquals("Revizor", auditor.name());
        assertTrue(cfg.role("admin").orElseThrow().locked());
        assertFalse(cfg.roles().stream().anyMatch(r -> r.id().equals("admin")));
        assertEquals(new Assignment("ana", "owner", new Scope.Service("outline")), cfg.assignments().get(0));
        assertEquals(new Scope.Label("tim", "office"), cfg.assignments().get(2).scope());
        assertEquals(new LdapSettings.InternalLdap("openldap", "openldap", 389), cfg.ldap().service());
        assertEquals(2, cfg.ldap().groups().size());
    }

    @Test
    void writeSortsAssignmentsAndOmitsDefaults() {
        RbacConfig cfg = new RbacConfig(Role.builtins().stream().filter(r -> !r.id().equals("admin")).toList(),
                List.of(new Assignment("zoran", "dev", Scope.CLUSTER),
                        new Assignment("ana", "viewer", new Scope.Service("gitea"))),
                LdapSettings.defaults());
        assertEquals("""
                assignments:
                - user: ana
                  role: viewer
                  scope: service:gitea
                - user: zoran
                  role: dev
                  scope: cluster
                """, new String(RbacYaml.write(cfg), StandardCharsets.UTF_8));
    }

    @Test
    void emptyFileIsEmptyConfig() {
        assertEquals(RbacConfig.empty(), RbacYaml.parse(b("")));
        assertEquals(RbacConfig.empty(), RbacYaml.parse(b("{}\n")));
        assertEquals(4, RbacConfig.empty().roles().size());
        assertFalse(RbacConfig.empty().ldap().enabled());
    }

    @Test
    void adminRoleCannotBeRedefined() {
        var e = assertThrows(RbacInvalidException.class,
                () -> RbacYaml.parse(b("roles:\n- {id: admin, name: Ja, perms: [svc.view]}\n")));
        assertTrue(e.getMessage().contains("admin"), e.getMessage());
    }

    @Test
    void unknownPermRejected() {
        var e = assertThrows(RbacInvalidException.class,
                () -> RbacYaml.parse(b("roles:\n- {id: x1, name: X, perms: [svc.fly]}\n")));
        assertTrue(e.getMessage().contains("svc.fly"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Perm.parse("svc.fly"));
    }

    @Test
    void breakglassNotAssignable() {
        var e = assertThrows(RbacInvalidException.class,
                () -> RbacYaml.parse(b("assignments:\n- {user: breakglass, role: viewer, scope: cluster}\n")));
        assertTrue(e.getMessage().contains("breakglass"), e.getMessage());
    }

    @Test
    void invalidInputsRejected() {
        for (String yaml : List.of(
                "roles: [\n",
                "nepoznato: 1\n",
                "roles:\n- {id: X, name: X, perms: []}\n",
                "roles:\n- {id: a, name: X, perms: []}\n",
                "roles:\n- {id: aa, perms: []}\n- {id: aa, perms: []}\n",
                "assignments:\n- {user: ana, role: nepoznata, scope: cluster}\n",
                "assignments:\n- {user: 'ana b', role: viewer, scope: cluster}\n",
                "assignments:\n- {user: ana, role: viewer, scope: 'label:Tim=office'}\n",
                "assignments:\n- {user: ana, role: viewer, scope: 'label:tim'}\n",
                "assignments:\n- {user: ana, role: viewer, scope: 'service:Krivo'}\n",
                "assignments:\n- {user: ana, role: viewer, scope: 'svijet'}\n",
                "assignments:\n- {user: ana, role: viewer}\n",
                "ldap:\n  enabled: true\n  syncMinutes: 7\n",
                "ldap:\n  groups:\n  - {group: 'cn=x', role: nema, scope: cluster}\n")) {
            assertThrows(RbacInvalidException.class, () -> RbacYaml.parse(b(yaml)), yaml);
        }
    }

    @Test
    void reviewHardeningRejected() {
        for (String yaml : List.of(
                // dvostruki ključ: drugi assignments bi tiho obrisao prvi
                "assignments:\n- {user: ana, role: admin, scope: cluster}\nassignments: []\n",
                "roles:\n- {id: aa, name: X, name: Y, perms: []}\n",
                // breakglass u bilo kojem obliku slova
                "assignments:\n- {user: BreakGlass, role: viewer, scope: cluster}\n",
                // ldap.service: ime servisa i kontejnera
                "ldap:\n  service: {service: 'Krivo Ime', container: openldap, port: 389}\n",
                "ldap:\n  service: {service: ldap, container: 'a b;rm', port: 389}\n",
                // ime uloge
                "roles:\n- {id: aa, name: '" + "x".repeat(65) + "', perms: []}\n",
                "roles:\n- {id: aa, name: \"a\\nb\", perms: []}\n")) {
            assertThrows(RbacInvalidException.class, () -> RbacYaml.parse(b(yaml)), yaml);
        }
        RbacYaml.parse(b("ldap:\n  service: {service: ldap, container: openldap, port: 389}\n"));
    }

    @Test
    void ldapFieldsValidatedWithUnboundId() {
        for (String yaml : List.of(
                "ldap:\n  userFilter: '(objectClass=inetOrgPerson'\n",
                "ldap:\n  userFilter: 'objectClass=*)(uid=*'\n",
                "ldap:\n  bindDn: 'cn=spaas,,dc=example'\n",
                "ldap:\n  userBase: 'nije dn'\n",
                "ldap:\n  groupBase: 'ou=groups,dc'\n",
                "ldap:\n  uidAttr: 'u id'\n",
                "ldap:\n  memberAttr: 'member)(x'\n",
                "ldap:\n  url: 'ldaps://'\n",
                "ldap:\n  groups:\n  - {group: 'cn=a,,b', role: viewer, scope: cluster}\n",
                // uključen LDAP treba url ili interni servis
                "ldap:\n  enabled: true\n")) {
            assertThrows(RbacInvalidException.class, () -> RbacYaml.parse(b(yaml)), yaml);
        }
        RbacConfig ok = RbacYaml.parse(b("""
                ldap:
                  enabled: true
                  bindDn: 'cn=Doe\\, John,ou=services,dc=example,dc=hr'
                  userFilter: '(&(objectClass=inetOrgPerson)(!(pwdAccountLockedTime=*)))'
                  service: {service: ldap, container: ldap, port: 389}
                  groups:
                  - {group: 'cn=Doe\\, John,ou=groups,dc=example,dc=hr', role: viewer, scope: cluster}
                """));
        assertEquals("cn=Doe\\, John,ou=services,dc=example,dc=hr", ok.ldap().bindDn());
        assertNull(ok.ldap().url());
    }

    @Test
    void adminRoleOnlyOnClusterScope() {
        for (String yaml : List.of(
                "assignments:\n- {user: ana, role: admin, scope: 'service:outline'}\n",
                "assignments:\n- {user: ana, role: admin, scope: 'label:tim=office'}\n",
                "ldap:\n  groups:\n  - {group: 'cn=x,dc=y', role: admin, scope: 'service:outline'}\n",
                // operater također (odluka reviewa C): na servisu bi tiho izgubio prava klastera
                "assignments:\n- {user: ana, role: operator, scope: 'service:outline'}\n",
                "assignments:\n- {user: ana, role: operator, scope: 'label:tim=office'}\n",
                "ldap:\n  groups:\n  - {group: 'cn=x,dc=y', role: operator, scope: 'label:tim=office'}\n")) {
            RbacInvalidException e = assertThrows(RbacInvalidException.class, () -> RbacYaml.parse(b(yaml)), yaml);
            assertTrue(e.getMessage().contains("samo na opsegu cluster"), e.getMessage());
        }
        RbacYaml.parse(b("assignments:\n- {user: ana, role: admin, scope: cluster}\n"));
        RbacYaml.parse(b("assignments:\n- {user: ana, role: operator, scope: cluster}\n"));
    }

    @Test
    void scopeTextRoundTrip() {
        for (String s : List.of("cluster", "service:outline", "label:tim=office")) {
            assertEquals(s, Scope.parse(s).text());
        }
        assertThrows(IllegalArgumentException.class, () -> Scope.parse("label:tim=office=x y"));
    }
}
