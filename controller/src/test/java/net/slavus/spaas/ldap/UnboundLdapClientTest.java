package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.slavus.spaas.ldap.LdapClient.LdapUser;
import net.slavus.spaas.rbac.LdapSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UnboundLdapClientTest {

    @TempDir
    Path dir;

    LdapTestServer ldap;
    UnboundLdapClient client = new UnboundLdapClient();

    @BeforeEach
    void start() throws Exception {
        ldap = LdapTestServer.start(dir);
    }

    @AfterEach
    void stop() {
        ldap.close();
    }

    private static char[] pw(String p) {
        return p.toCharArray();
    }

    @Test
    void authenticatesAndReadsGroupsBySearch() throws Exception {
        LdapSettings s = ldap.groupSearchSettings(ldap.startTlsUrl(), true);
        LdapUser u = client.authenticate(s, LdapTestServer.BIND_PASSWORD, "Ana", pw(LdapTestServer.ANA_PASSWORD))
                .orElseThrow();
        assertEquals("ana", u.username(), "ime je uvijek malim slovima");
        assertEquals(LdapTestServer.ANA_DN, u.dn());
        assertEquals("Ana Anić", u.displayName());
        assertEquals("ana@example.hr", u.mail());
        assertEquals(Set.of(LdapTestServer.OFFICE, LdapTestServer.ADMINS), u.groups());
        // marko nije ni u jednoj grupi
        LdapUser m = client.authenticate(s, LdapTestServer.BIND_PASSWORD, "marko",
                pw(LdapTestServer.MARKO_PASSWORD)).orElseThrow();
        assertEquals(Set.of(), m.groups());
    }

    @Test
    void failedGroupSearchIsLdapErrorNotEmptyGroups() {
        // groupBase koji ne postoji: prije su se tiho spremale prazne grupe (gubitak prava i SSH ključeva)
        LdapSettings g = ldap.groupSearchSettings(ldap.startTlsUrl(), true);
        LdapSettings missing = new LdapSettings(true, g.url(), true, g.bindDn(), g.userBase(), g.userFilter(),
                g.uidAttr(), g.mailAttr(), g.nameAttr(), "ou=nema," + LdapTestServer.BASE, g.memberAttr(),
                g.syncMinutes(), g.caCertPem(), null, List.of());
        LdapUnavailableException e = assertThrows(LdapUnavailableException.class, () -> client.authenticate(missing,
                LdapTestServer.BIND_PASSWORD, "ana", pw(LdapTestServer.ANA_PASSWORD)));
        assertTrue(e.getMessage().contains("groupBase"), e.getMessage());
    }

    @Test
    void authenticatesWithMemberOf() throws Exception {
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        LdapUser u = client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", pw(LdapTestServer.ANA_PASSWORD))
                .orElseThrow();
        assertEquals(Set.of(LdapTestServer.OFFICE, LdapTestServer.ADMINS), u.groups());
    }

    @Test
    void wrongPasswordAndUnknownUserRefused() throws Exception {
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", pw("pogresna-lozinka")).isEmpty());
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "nitko", pw("x")).isEmpty());
    }

    @Test
    void emptyPasswordRefused() throws Exception {
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", new char[0]).isEmpty());
        // odbija se prije ikakve veze: i s ugašenim poslužiteljem rezultat je „pogrešna lozinka“, a ne greška veze
        ldap.server.shutDown(true);
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", new char[0]).isEmpty());
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", null).isEmpty());
    }

    @Test
    void usernameIsFilterEscaped() throws Exception {
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "*)(uid=*",
                pw(LdapTestServer.ANA_PASSWORD)).isEmpty());
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "*", pw(LdapTestServer.ANA_PASSWORD))
                .isEmpty());
        assertTrue(client.lookup(s, LdapTestServer.BIND_PASSWORD, "ana)(|(uid=*").isEmpty());
    }

    @Test
    void twoMatchesRefused() throws Exception {
        ldap.addOu("other");
        ldap.addUser("ana", "other", LdapTestServer.ANA_PASSWORD);
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        LdapSettings wide = new LdapSettings(true, s.url(), false, s.bindDn(), LdapTestServer.BASE, s.userFilter(),
                s.uidAttr(), s.mailAttr(), s.nameAttr(), null, s.memberAttr(), 15, s.caCertPem(), null, List.of());
        assertTrue(client.authenticate(wide, LdapTestServer.BIND_PASSWORD, "ana", pw(LdapTestServer.ANA_PASSWORD))
                .isEmpty());
        assertTrue(client.lookup(wide, LdapTestServer.BIND_PASSWORD, "ana").isEmpty());
        // ispod ou=people je samo jedna ana
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", pw(LdapTestServer.ANA_PASSWORD))
                .isPresent());
    }

    @Test
    void plainLdapRejectedForExternalUrl() {
        LdapSettings plain = ldap.memberOfSettings("ldap://127.0.0.1:" + ldap.ldapPort(), false);
        assertNotNull(UnboundLdapClient.urlProblem(plain));
        LdapUnavailableException e = assertThrows(LdapUnavailableException.class,
                () -> client.authenticate(plain, LdapTestServer.BIND_PASSWORD, "ana",
                        pw(LdapTestServer.ANA_PASSWORD)));
        assertTrue(e.getMessage().contains("ldaps://"), e.getMessage());
        // StartTLS ili interni servis smiju ldap://
        assertNull(UnboundLdapClient.urlProblem(ldap.memberOfSettings(plain.url(), true)));
        LdapSettings internal = new LdapSettings(true, plain.url(), false, plain.bindDn(), plain.userBase(),
                plain.userFilter(), "uid", "mail", "displayName", null, "memberOf", 15, null,
                new LdapSettings.InternalLdap("ldap", "ldap", 389), List.of());
        assertNull(UnboundLdapClient.urlProblem(internal));
        assertNotNull(UnboundLdapClient.urlProblem(ldap.memberOfSettings("http://x", false)));
        assertNotNull(UnboundLdapClient.urlProblem(ldap.memberOfSettings(null, false)));
    }

    @Test
    void internalServiceWorksWithoutTls() throws Exception {
        LdapSettings s = new LdapSettings(true, ldap.startTlsUrl(), false, LdapTestServer.BIND_DN,
                LdapTestServer.PEOPLE, LdapSettings.DEFAULT_USER_FILTER, "uid", "mail", "displayName", null,
                "memberOf", 15, null, new LdapSettings.InternalLdap("ldap", "ldap", 389), List.of());
        assertTrue(client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", pw(LdapTestServer.ANA_PASSWORD))
                .isPresent());
    }

    @Test
    void tlsVerifiesCertificateAndHostname() throws Exception {
        LdapSettings noCa = withCa(ldap.memberOfSettings(ldap.startTlsUrl(), true), null);
        // samopotpisan certifikat nije u sistemskom truststoreu
        assertThrows(LdapUnavailableException.class, () -> client.lookup(noCa, LdapTestServer.BIND_PASSWORD, "ana"));
        LdapSettings ldapsNoCa = withCa(ldap.memberOfSettings(ldap.ldapsUrl(), false), null);
        assertThrows(LdapUnavailableException.class,
                () -> client.lookup(ldapsNoCa, LdapTestServer.BIND_PASSWORD, "ana"));
        LdapSettings badPem = withCa(ldap.memberOfSettings(ldap.ldapsUrl(), false), "nije certifikat");
        assertThrows(LdapUnavailableException.class, () -> client.lookup(badPem, LdapTestServer.BIND_PASSWORD, "ana"));

        // certifikat za drugo ime hosta (ldap.test), potpisan CA-om kojem vjerujemo: odbija se i StartTLS i ldaps
        try (LdapTestServer other = LdapTestServer.start(dir, null, "ldap.test")) {
            LdapSettings startTls = other.memberOfSettings(other.startTlsUrl(), true);
            assertThrows(LdapUnavailableException.class,
                    () -> client.lookup(startTls, LdapTestServer.BIND_PASSWORD, "ana"));
            LdapSettings ldaps = other.memberOfSettings(other.ldapsUrl(), false);
            assertThrows(LdapUnavailableException.class,
                    () -> client.lookup(ldaps, LdapTestServer.BIND_PASSWORD, "ana"));
        }
        // ispravan CA i ime: radi
        assertTrue(client.lookup(ldap.memberOfSettings(ldap.startTlsUrl(), true), LdapTestServer.BIND_PASSWORD,
                "ana").isPresent());
    }

    @Test
    void silentServerTimesOut() throws Exception {
        client.connectMs = 1_000;
        client.operationMs = 2_000;
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            String base = "127.0.0.1:" + silent.getLocalPort();
            for (LdapSettings s : List.of(ldap.memberOfSettings("ldaps://" + base, false),
                    ldap.memberOfSettings("ldap://" + base, true))) {
                long t = System.nanoTime();
                assertThrows(LdapUnavailableException.class,
                        () -> client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", pw("x")));
                long ms = (System.nanoTime() - t) / 1_000_000;
                assertTrue(ms < 2_500, s.url() + ": " + ms + " ms");
            }
        }
    }

    @Test
    void callDeadlineBoundsWholeLogin() throws Exception {
        client.callDeadlineMs = 700;
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            LdapSettings s = ldap.memberOfSettings("ldap://127.0.0.1:" + silent.getLocalPort(), true);
            long t = System.nanoTime();
            LdapUnavailableException e = assertThrows(LdapUnavailableException.class,
                    () -> client.authenticate(s, LdapTestServer.BIND_PASSWORD, "ana", pw("x")));
            assertTrue((System.nanoTime() - t) / 1_000_000 < 2_000);
            assertTrue(e.connection(), "timeout je greška veze");
        }
        // greška postavki nije greška veze
        LdapUnavailableException bind = assertThrows(LdapUnavailableException.class, () -> client.authenticate(
                ldap.memberOfSettings(ldap.ldapsUrl(), false), "kriva", "ana", pw("x")));
        assertTrue(!bind.connection());
    }

    @Test
    void confirmMissingUsesStoredDn() throws Exception {
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        java.util.Map<String, String> dns = new java.util.LinkedHashMap<>();
        dns.put("ana", LdapTestServer.ANA_DN);
        dns.put("nestao", "uid=nestao," + LdapTestServer.PEOPLE);
        dns.put("grupa", LdapTestServer.OFFICE); // postoji, ali ne odgovara filtru korisnika
        assertEquals(Set.of("nestao", "grupa"), client.confirmMissing(s, LdapTestServer.BIND_PASSWORD, dns));
    }

    @Test
    void serviceBindFailureIsUnavailable() {
        LdapSettings s = ldap.memberOfSettings(ldap.ldapsUrl(), false);
        LdapUnavailableException e = assertThrows(LdapUnavailableException.class,
                () -> client.authenticate(s, "kriva", "ana", pw(LdapTestServer.ANA_PASSWORD)));
        assertTrue(e.getMessage().contains("Servisni bind"), e.getMessage());
        assertTrue(!e.getMessage().contains("kriva"));
        assertThrows(LdapUnavailableException.class,
                () -> client.authenticate(s, null, "ana", pw(LdapTestServer.ANA_PASSWORD)));
    }

    @Test
    void lookupAllReturnsOnlyExisting() throws Exception {
        LdapSettings s = ldap.groupSearchSettings(ldap.ldapsUrl(), false);
        List<LdapUser> found = client.lookupAll(s, LdapTestServer.BIND_PASSWORD, List.of("ana", "marko", "nestao"));
        assertEquals(List.of("ana", "marko"), found.stream().map(LdapUser::username).toList());
        assertEquals(Set.of(LdapTestServer.OFFICE, LdapTestServer.ADMINS), found.get(0).groups());
    }

    @Test
    void testConnectionDescribesTlsBindAndUsers() {
        List<String> lines = client.testConnection(ldap.memberOfSettings(ldap.ldapsUrl(), false),
                LdapTestServer.BIND_PASSWORD);
        assertTrue(lines.get(0).startsWith("ok veza ldaps, TLS"), lines.toString());
        assertTrue(lines.get(0).contains("certifikat valjan do"), lines.toString());
        assertEquals("ok bind kao " + LdapTestServer.BIND_DN, lines.get(1));
        assertEquals("ok pronađeno 2 korisnika, 2 grupa", lines.get(2));
        assertEquals("! marko: nema grupe, prijava ovisi o izravnoj dodjeli", lines.get(3));

        List<String> search = client.testConnection(ldap.groupSearchSettings(ldap.startTlsUrl(), true),
                LdapTestServer.BIND_PASSWORD);
        assertTrue(search.get(0).startsWith("ok veza ldap + StartTLS"), search.toString());
        assertEquals("ok pronađeno 2 korisnika, 2 grupa", search.get(2));

        List<String> bad = client.testConnection(ldap.memberOfSettings(ldap.ldapsUrl(), false), "kriva");
        assertTrue(bad.get(1).startsWith("greška Servisni bind"), bad.toString());
        assertTrue(bad.stream().noneMatch(l -> l.contains("kriva")));
    }

    private static LdapSettings withCa(LdapSettings s, String pem) {
        return new LdapSettings(s.enabled(), s.url(), s.startTls(), s.bindDn(), s.userBase(), s.userFilter(),
                s.uidAttr(), s.mailAttr(), s.nameAttr(), s.groupBase(), s.memberAttr(), s.syncMinutes(), pem,
                s.service(), s.groups());
    }
}
