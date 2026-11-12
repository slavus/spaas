package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.ldap.LdapClient.LdapUser;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapSyncTest {

    @TempDir
    Path tmp;

    DataSource ds;
    LdapUsers users;
    SessionStore sessions;
    FakeClient client;
    List<UserAccessChanged> events;
    LdapSync sync;
    Instant now = Instant.parse("2026-11-11T10:00:00Z");

    static final LdapSettings SETTINGS = new LdapSettings(true, "ldaps://ldap.example.hr", false, "cn=spaas,dc=x",
            "dc=x", LdapSettings.DEFAULT_USER_FILTER, "uid", "mail", "displayName", null, "memberOf", 15, null,
            List.of());

    /** Lažni LDAP: korisnici po imenu, ili greška. */
    static class FakeClient implements LdapClient {
        final Map<String, LdapUser> dir = new ConcurrentHashMap<>();
        LdapUnavailableException fail;
        int calls;

        @Override
        public Optional<LdapUser> authenticate(LdapSettings s, String bp, String u, char[] p)
                throws LdapUnavailableException {
            return Optional.ofNullable(dir.get(u));
        }

        @Override
        public Optional<LdapUser> lookup(LdapSettings s, String bp, String u) {
            return Optional.ofNullable(dir.get(u));
        }

        @Override
        public List<LdapUser> lookupAll(LdapSettings s, String bp, Collection<String> names)
                throws LdapUnavailableException {
            calls++;
            if (fail != null) {
                throw fail;
            }
            return names.stream().filter(dir::containsKey).map(dir::get).toList();
        }

        /** DN-ovi koji u LDAP-u još postoje i odgovaraju filtru, iako ih pretraga po imenu ne nađe. */
        final Set<String> stillThere = new java.util.HashSet<>();
        LdapUnavailableException confirmFail;

        @Override
        public Set<String> confirmMissing(LdapSettings s, String bp, Map<String, String> dnByUser)
                throws LdapUnavailableException {
            if (confirmFail != null) {
                throw confirmFail;
            }
            Set<String> out = new java.util.LinkedHashSet<>();
            dnByUser.forEach((u, dn) -> {
                if (!stillThere.contains(dn)) out.add(u);
            });
            return out;
        }

        @Override
        public List<String> testConnection(LdapSettings s, String bp) {
            return List.of();
        }
    }

    @BeforeEach
    void setUp() {
        ds = TestDb.create(tmp.resolve("t.db"));
        users = new LdapUsers(ds);
        sessions = new SessionStore(ds);
        client = new FakeClient();
        events = new ArrayList<>();
        LdapConfig config = new LdapConfig() {
            @Override
            public Optional<Active> active() {
                return Optional.of(new Active(SETTINGS, "servis"));
            }

            @Override
            public Optional<LdapSettings> settings() {
                return Optional.of(SETTINGS);
            }
        };
        sync = new LdapSync(config, client, users, sessions, TestAudit.of(ds), new AuthFlags(ds), events::add,
                Clock.fixed(now, ZoneOffset.UTC));
    }

    private static LdapUser user(String name, String... groups) {
        return new LdapUser("uid=" + name + ",dc=x", name, name, name + "@x", Set.of(groups));
    }

    private String login(LdapUser u) {
        users.recordLogin(u, now);
        client.dir.put(u.username(), u);
        return sessions.create(new Principal(u.username(), Principal.LDAP, u.groups(), null));
    }

    @Test
    void syncDisablesRemovedUserAndRevokesSessions() {
        String ana = login(user("ana", "cn=office"));
        String marko = login(user("marko"));
        client.dir.remove("marko");

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(new LdapSync.SyncResult(2, 1, 0), r);
        assertTrue(users.find("marko").orElseThrow().disabled());
        assertTrue(sessions.principal(marko).isEmpty(), "sesija uklonjenog korisnika je opozvana");
        assertTrue(sessions.principal(ana).isPresent());
        assertEquals(List.of(new UserAccessChanged(Set.of("marko"))), events);
        assertTrue(sync.attention().isEmpty());
        assertEquals(Optional.of(now.toString()), sync.lastSync());
        // sljedeća sinkronizacija ne broji onemogućenog
        assertEquals(new LdapSync.SyncResult(1, 0, 0), sync.syncNow("admin"));
    }

    @Test
    void syncWithEmptyResultDisablesNobody() {
        String ana = login(user("ana", "cn=office"));
        login(user("marko"));
        client.dir.clear();

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertNotNull(r.error());
        assertEquals(LdapSync.CODE_EMPTY, r.code());
        assertEquals(0, r.disabled());
        assertFalse(users.find("ana").orElseThrow().disabled());
        assertFalse(users.find("marko").orElseThrow().disabled());
        assertTrue(sessions.principal(ana).isPresent());
        assertTrue(events.isEmpty());
        assertEquals(List.of("ldap-sync-failed"), sync.attention().stream().map(a -> a.kind()).toList());
        assertEquals(Optional.of(r.error()), sync.lastError());
    }

    @Test
    void syncErrorKeepsState() {
        String ana = login(user("ana", "cn=office"));
        client.fail = new LdapUnavailableException("LDAP nije dostupan (ldap.example.hr:636): nema odgovora");

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(new LdapSync.SyncResult(1, 0, 0, client.fail.getMessage(), LdapSync.CODE_UNAVAILABLE), r);
        assertFalse(users.find("ana").orElseThrow().disabled());
        assertEquals(Set.of("cn=office"), sessions.principal(ana).orElseThrow().groups());
        assertEquals("ldap-sync-failed", sync.attention().get(0).kind());

        // uspješna sinkronizacija briše pažnju
        client.fail = null;
        assertNull(sync.syncNow("admin").error());
        assertTrue(sync.attention().isEmpty());
        assertTrue(sync.lastError().isEmpty());
    }

    @Test
    void groupChangeAppliesToExistingSession() {
        String ana = login(user("ana", "cn=office"));
        client.dir.put("ana", user("ana", "cn=admins"));

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(new LdapSync.SyncResult(1, 0, 1), r);
        assertEquals(Set.of("cn=admins"), sessions.principal(ana).orElseThrow().groups());
        assertEquals(Set.of("cn=admins"), users.find("ana").orElseThrow().groups());
        assertEquals(List.of(new UserAccessChanged(Set.of("ana"))), events);
    }

    @Test
    void partialResultAboveThresholdDisablesNobody() {
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tokens.add(login(user("u" + i, "cn=office")));
        }
        for (int i = 0; i < 3; i++) {
            client.dir.remove("u" + i);
        }

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(LdapSync.CODE_THRESHOLD, r.code());
        assertEquals("3 od 10 korisnika nije pronađeno u LDAP-u; ništa nije promijenjeno. Provjeri postavke ili potvrdi"
                + " sinkronizaciju (prisilno).", r.error());
        assertEquals(0, r.disabled());
        assertTrue(users.activeNames().containsAll(List.of("u0", "u1", "u2")));
        assertTrue(sessions.principal(tokens.get(0)).isPresent());
        assertEquals("ldap-sync-failed", sync.attention().get(0).kind());
        assertTrue(events.isEmpty());
    }

    @Test
    void missingButDnExistsNotDisabled() {
        String ana = login(user("ana", "cn=office"));
        login(user("marko"));
        client.dir.remove("ana");
        client.stillThere.add("uid=ana,dc=x");

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(new LdapSync.SyncResult(2, 0, 0), r);
        assertFalse(users.find("ana").orElseThrow().disabled());
        assertTrue(sessions.principal(ana).isPresent());

        // greška pri potvrdi: sinkronizacija nije uspjela, nitko nije onemogućen
        client.stillThere.clear();
        client.confirmFail = new LdapUnavailableException("nema odgovora", null, true);
        assertEquals("nema odgovora", sync.syncNow("admin").error());
        assertFalse(users.find("ana").orElseThrow().disabled());
    }

    @Test
    void forceSyncAppliesAndAudits() {
        for (int i = 0; i < 5; i++) {
            login(user("u" + i));
        }
        for (int i = 0; i < 3; i++) {
            client.dir.remove("u" + i);
        }
        assertEquals(0, sync.syncNow("admin").disabled());

        LdapSync.SyncResult r = sync.syncNow("admin", true, false);

        assertEquals(new LdapSync.SyncResult(5, 3, 0), r);
        assertTrue(users.find("u0").orElseThrow().disabled());
        assertTrue(TestAudit.of(ds).query("admin", "LDAP sinkronizacija", null, null, 5).entries().get(0).detail()
                .startsWith("prisilno"));
    }

    @Test
    void forceWithConfirmationOverridesEmptyResult() {
        login(user("ana"));
        login(user("marko"));
        client.dir.clear();
        // samo force (prag) ne dira prazan rezultat
        assertEquals(LdapSync.CODE_EMPTY, sync.syncNow("admin", true, false).code());
        assertFalse(users.find("ana").orElseThrow().disabled());
        // izričita potvrda: nestanak se i dalje potvrđuje na DN-u (ana još postoji)
        client.stillThere.add("uid=ana,dc=x");
        LdapSync.SyncResult r = sync.syncNow("admin", true, true);
        assertEquals(new LdapSync.SyncResult(2, 1, 0), r);
        assertFalse(users.find("ana").orElseThrow().disabled());
        assertTrue(users.find("marko").orElseThrow().disabled());
    }

    @Test
    void dnChangeTreatedAsRemoval() {
        String ana = login(user("ana", "cn=office"));
        login(user("marko"));
        client.dir.put("ana", new LdapUser("uid=ana,ou=novi,dc=x", "ana", "Druga Ana", null, Set.of("cn=office")));

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(1, r.disabled());
        assertTrue(users.find("ana").orElseThrow().disabled());
        assertTrue(sessions.principal(ana).isEmpty());
    }

    @Test
    void syncAlignsSessionGroupsEvenWhenCacheIsCurrent() {
        login(user("ana", "cn=office"));
        // sesija sa starim grupama (npr. otvorena prije prijave koja je osvježila ldap_user)
        String stale = sessions.create(new Principal("ana", Principal.LDAP, Set.of("cn=office", "cn=admins"), null));
        LdapSync.SyncResult r = sync.syncNow("admin");
        assertEquals(0, r.changed());
        assertEquals(Set.of("cn=office"), sessions.principal(stale).orElseThrow().groups());
    }

    @Test
    void scheduledSyncHonoursInterval() {
        login(user("ana"));
        sync.tick();
        assertEquals(1, client.calls, "prva sinkronizacija odmah");
        sync.tick();
        assertEquals(1, client.calls, "15 min još nije prošlo");
        sync.clock = Clock.fixed(now.plusSeconds(15 * 60), ZoneOffset.UTC);
        sync.tick();
        assertEquals(2, client.calls);
    }

    @Test
    void disabledSessionNotAcceptedEvenWithoutRevocation() {
        String ana = login(user("ana"));
        users.disable("ana", now);
        assertTrue(sessions.principal(ana).isEmpty());
    }

    @Test
    void ldapUserCollidingWithLocalAccountIsDisabled() throws Exception {
        String ana = login(user("Ana", "cn=office"));
        String marko = login(user("marko"));
        net.slavus.spaas.auth.UserStore local = new net.slavus.spaas.auth.UserStore(ds);
        local.create("ana", "lozinka-12345".toCharArray());
        sync.localUsers = local;

        LdapSync.SyncResult r = sync.syncNow("admin");

        assertEquals(1, r.users(), "samo marko se sinkronizira");
        assertTrue(users.find("Ana").orElseThrow().disabled(), "lokalni račun ana ima prednost");
        assertTrue(sessions.principal(ana).isEmpty(), "LDAP sesija s istim imenom je opozvana");
        assertTrue(sessions.principal(marko).isPresent());
        assertTrue(events.stream().anyMatch(e -> e.usernames().contains("Ana")), events.toString());
        try (var c = ds.getConnection(); var ps = c.prepareStatement(
                "SELECT object, detail FROM audit WHERE action = ?")) {
            ps.setString(1, LdapSync.AUDIT_LOCAL_COLLISION);
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("Ana", rs.getString(1));
                assertEquals("lokalni račun ana", rs.getString(2));
            }
        }
        // sljedeća sinkronizacija ga više ne vidi (onemogućen), bez ponovnog audita
        assertEquals(1, sync.syncNow("admin").users());
    }
}
