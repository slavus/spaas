package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.ExternalAuthenticator.ExternalUser;
import net.slavus.spaas.ldap.LdapClient.LdapUser;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapAuthenticatorTest {

    @TempDir
    Path tmp;

    LdapAuthenticator auth;
    LdapSyncTest.FakeClient client;
    LdapUsers users;
    Instant now = Instant.parse("2026-11-11T10:00:00Z");
    net.slavus.spaas.auth.UserStore localUsers;
    net.slavus.spaas.auth.SessionStore sessions;
    final List<UserAccessChanged> events = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        javax.sql.DataSource ds = TestDb.create(tmp.resolve("t.db"));
        users = new LdapUsers(ds);
        localUsers = new net.slavus.spaas.auth.UserStore(ds);
        sessions = new net.slavus.spaas.auth.SessionStore(ds);
        client = new LdapSyncTest.FakeClient() {
            @Override
            public Optional<LdapUser> authenticate(LdapSettings s, String bp, String u, char[] p)
                    throws LdapUnavailableException {
                calls++;
                if (fail != null) {
                    throw fail;
                }
                return Optional.ofNullable(dir.get(u));
            }
        };
        auth = new LdapAuthenticator();
        auth.client = client;
        auth.users = users;
        auth.localUsers = localUsers;
        auth.sessionStore = () -> sessions;
        auth.accessEvents = events::add;
        auth.config = new LdapConfig() {
            @Override
            public Optional<Active> active() {
                return Optional.of(new Active(LdapSyncTest.SETTINGS, "servis"));
            }
        };
        auth.clock = Clock.fixed(now, ZoneOffset.UTC);
    }

    @Test
    void localAccountNameNeverRecordedAsLdapUser() throws Exception {
        localUsers.create("Marko", "lokalna-lozinka-1".toCharArray());
        client.dir.put("marko", new LdapUser("uid=marko,dc=x", "marko", "Marko", null, Set.of("cn=admins")));
        assertTrue(auth.authenticate("marko", "x".toCharArray()).isEmpty());
        assertTrue(users.find("marko").isEmpty(), "ne upisuje se u ldap_user");
    }

    @Test
    void reloginWithFewerGroupsUpdatesOtherSessions() throws Exception {
        client.dir.put("ana", new LdapUser("uid=ana,dc=x", "ana", "Ana", null, Set.of("cn=admins", "cn=office")));
        auth.authenticate("ana", "x".toCharArray()).orElseThrow();
        String older = sessions.create(new net.slavus.spaas.auth.Principal("ana", net.slavus.spaas.auth.Principal.LDAP,
                Set.of("cn=admins", "cn=office"), null));
        assertTrue(events.isEmpty());

        client.dir.put("ana", new LdapUser("uid=ana,dc=x", "ana", "Ana", null, Set.of("cn=office")));
        auth.authenticate("ana", "x".toCharArray()).orElseThrow();

        assertEquals(Set.of("cn=office"), sessions.principal(older).orElseThrow().groups(),
                "starija sesija gubi grupu odmah, ne tek pri sinkronizaciji");
        assertEquals(List.of(new UserAccessChanged(Set.of("ana"))), events);
        // ista prijava bez promjene grupa ne šalje događaj
        auth.authenticate("ana", "x".toCharArray()).orElseThrow();
        assertEquals(1, events.size());
    }

    @Test
    void stateTokenFollowsAddressAndTrust() {
        String before = auth.stateToken();
        LdapSettings[] current = {LdapSyncTest.SETTINGS};
        boolean[] stable = {true};
        auth.config = new LdapConfig() {
            @Override
            public net.slavus.spaas.rbac.RbacState.LdapView settingsView() {
                return new net.slavus.spaas.rbac.RbacState.LdapView(
                        stable[0] ? Optional.of(current[0]) : Optional.empty(), stable[0]);
            }
        };
        String a = auth.stateToken();
        current[0] = current[0].withUrl("ldaps://drugi.example.hr");
        String b = auth.stateToken();
        assertTrue(!a.equals(b));
        assertTrue(before != null);
        // prolazna greška čitanja rbac.yml: zadnje stabilno stanje, ne „off“ (bez lažnog „postavke su se promijenile“)
        stable[0] = false;
        assertEquals(b, auth.stateToken());
    }

    @Test
    void unstableViewIsOutageWithoutThrottle() {
        auth.config = new LdapConfig() {
            @Override
            public net.slavus.spaas.rbac.RbacState.LdapView settingsView() {
                return new net.slavus.spaas.rbac.RbacState.LdapView(Optional.empty(), false);
            }
        };
        org.junit.jupiter.api.Assertions.assertThrows(net.slavus.spaas.auth.AuthUnavailableException.class,
                () -> auth.authenticate("ana", "x".toCharArray()));
        assertEquals(0, client.calls);
    }

    @Test
    void reservedNamesNeverAskLdap() throws Exception {
        for (String name : List.of("spaas", "SPAAS", "sustav", "Breakglass", "breakglass")) {
            assertTrue(auth.authenticate(name, "x".toCharArray()).isEmpty(), name);
        }
        assertEquals(0, client.calls);
        // LDAP vrati rezervirano ime za drugo upisano: odbija se
        client.dir.put("ana", new LdapUser("uid=ana,dc=x", "spaas", null, null, Set.of()));
        assertTrue(auth.authenticate("ana", "x".toCharArray()).isEmpty());
        assertTrue(users.find("spaas").isEmpty());
    }

    @Test
    void successRecordsKnownUser() throws Exception {
        client.dir.put("ana", new LdapUser("uid=ana,dc=x", "ana", "Ana", "ana@x", Set.of("cn=office")));
        ExternalUser u = auth.authenticate("ana", "x".toCharArray()).orElseThrow();
        assertEquals(new ExternalUser("ana", "Ana", Set.of("cn=office")), u);
        assertEquals(Set.of("cn=office"), users.find("ana").orElseThrow().groups());
    }

    @Test
    void outageFailsFastAndStaysUntilLdapAnswers() throws Exception {
        client.fail = new LdapUnavailableException("nema odgovora", null, true);
        LdapUnavailableException e = assertThrows(LdapUnavailableException.class,
                () -> auth.authenticate("ana", "x".toCharArray()));
        assertEquals(LdapAuthenticator.UNAVAILABLE, e.getMessage());
        assertEquals(Optional.of(LdapAuthenticator.UNAVAILABLE), auth.outage());
        // za vrijeme pauze bez novog pokušaja
        assertThrows(LdapUnavailableException.class, () -> auth.authenticate("ana", "x".toCharArray()));
        assertEquals(1, client.calls);
        // nakon pauze novi pokušaj; dok ne uspije, outage ostaje
        auth.clock = Clock.fixed(now.plus(LdapAuthenticator.COOLDOWN), ZoneOffset.UTC);
        assertThrows(LdapUnavailableException.class, () -> auth.authenticate("ana", "x".toCharArray()));
        assertEquals(2, client.calls);
        assertTrue(auth.outage().isPresent());
        auth.clock = Clock.fixed(now.plus(LdapAuthenticator.COOLDOWN.multipliedBy(3)), ZoneOffset.UTC);
        client.fail = null;
        assertTrue(auth.authenticate("ana", "x".toCharArray()).isEmpty());
        assertTrue(auth.outage().isEmpty());
    }

    @Test
    void configErrorKeepsUniformAnswerWithoutCooldown() throws Exception {
        client.fail = new LdapUnavailableException("Servisni bind nije uspio");
        assertThrows(LdapUnavailableException.class, () -> auth.authenticate("ana", "x".toCharArray()));
        assertTrue(auth.outage().isPresent());
        // bez pauze: odmah novi pokušaj
        assertThrows(LdapUnavailableException.class, () -> auth.authenticate("ana", "x".toCharArray()));
        assertEquals(2, client.calls);
        // sinkronizacija ili test veze potvrde da LDAP odgovara
        auth.ldapReachable();
        assertTrue(auth.outage().isEmpty());
    }

    @Test
    void newDnForKnownNameRefused() throws Exception {
        client.dir.put("ana", new LdapUser("uid=ana,dc=x", "ana", "Ana", null, Set.of()));
        assertTrue(auth.authenticate("ana", "x".toCharArray()).isPresent());
        client.dir.put("ana", new LdapUser("uid=ana,ou=novi,dc=x", "ana", "Druga Ana", null, Set.of("cn=admins")));
        assertTrue(auth.authenticate("ana", "x".toCharArray()).isEmpty());
        assertEquals("uid=ana,dc=x", users.find("ana").orElseThrow().dn());
        // isti DN drugačije napisan je ista osoba
        client.dir.put("ana", new LdapUser("UID=Ana, DC=x", "ana", "Ana", null, Set.of()));
        assertTrue(auth.authenticate("ana", "x".toCharArray()).isPresent());
        // ime koje se ne podudara s upisanim
        client.dir.put("ana", new LdapUser("uid=ana,dc=x", "marko", null, null, Set.of()));
        assertTrue(auth.authenticate("ana", "x".toCharArray()).isEmpty());
    }
}
