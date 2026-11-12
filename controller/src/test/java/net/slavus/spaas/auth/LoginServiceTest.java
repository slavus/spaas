package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.LoginResult.NeedEnroll;
import net.slavus.spaas.auth.LoginResult.NeedTotp;
import net.slavus.spaas.auth.LoginResult.Ok;
import net.slavus.spaas.auth.LoginResult.Refused;
import net.slavus.spaas.auth.LoginResult.Throttled;
import net.slavus.spaas.auth.LoginResult.Unavailable;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoginServiceTest {

    private static final String IP_A = "203.0.113.1";
    private static final String IP_B = "203.0.113.2";
    private static final String PASS = "dugacka-lozinka-1";

    @TempDir
    Path tmp;

    TestLogin t;

    @BeforeEach
    void setUp() {
        t = new TestLogin(TestDb.create(tmp.resolve("login.db")), tmp);
    }

    private LoginResult login(String user, String password, String ip) {
        return t.login.login(user, password.toCharArray(), ip);
    }

    /** Upisuje TOTP kroz prijavu (uz obavezan TOTP) i vraća tajnu. */
    private String enroll(String user) {
        boolean required = t.login.totpRequired;
        t.login.totpRequired = true;
        NeedEnroll e = assertInstanceOf(NeedEnroll.class, login(user, PASS, IP_A));
        assertInstanceOf(Ok.class, t.login.enroll(e.ticket(), t.currentCode(e.secret()), IP_A));
        t.login.totpRequired = required;
        t.clock.advance(Duration.ofSeconds(31));
        return e.secret();
    }

    @Test
    void localLoginWithoutTotpCreatesSession() {
        t.admin("ana", PASS);
        Ok ok = assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        Principal p = t.sessions.principal(ok.token()).orElseThrow();
        assertEquals(new Principal("ana", Principal.LOCAL, Set.of(), null), p);
        assertTrue(t.auditActions("ana").contains("prijava"));
        assertTrue(t.users.find("ana").orElseThrow().lastLogin() != null);
    }

    @Test
    void localLoginNeedsTotpWhenEnrolled() {
        t.admin("ana", PASS);
        String secret = enroll("ana");
        assertTrue(t.auditActions("ana").contains("TOTP upisan"));

        NeedTotp need = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        Ok ok = assertInstanceOf(Ok.class, t.login.totp(need.ticket(), t.currentCode(secret), IP_A));
        assertEquals("ana", t.sessions.principal(ok.token()).orElseThrow().username());
    }

    @Test
    void totpCodeCannotBeReusedAcrossLogins() {
        t.admin("ana", PASS);
        String secret = enroll("ana");
        String code = t.currentCode(secret);
        NeedTotp first = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        assertInstanceOf(Ok.class, t.login.totp(first.ticket(), code, IP_A));
        NeedTotp second = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        assertInstanceOf(Refused.class, t.login.totp(second.ticket(), code, IP_A));
    }

    @Test
    void firstLoginEnrolls() {
        t.admin("ana", PASS);
        t.login.totpRequired = true;
        NeedEnroll e = assertInstanceOf(NeedEnroll.class, login("ana", PASS, IP_A));
        assertTrue(e.uri().startsWith("otpauth://totp/spaas:ana?secret=" + e.secret()), e.uri());

        String wrong = t.currentCode(e.secret()).equals("000000") ? "111111" : "000000";
        assertInstanceOf(Refused.class, t.login.enroll(e.ticket(), wrong, IP_A));
        assertTrue(!t.users.find("ana").orElseThrow().totpEnabled(), "pogrešan kod ne upisuje TOTP");

        // isti ticket još vrijedi za ispravan kod (ograničen broj pokušaja), a tajna je u bazi šifrirana
        assertInstanceOf(Ok.class, t.login.enroll(e.ticket(), t.currentCode(e.secret()), IP_A));
        UserStore.LocalUser u = t.users.find("ana").orElseThrow();
        assertTrue(u.totpEnabled());
        assertTrue(!new String(u.totpSecret(), java.nio.charset.StandardCharsets.ISO_8859_1).contains(e.secret()));
        assertEquals(e.secret(), new String(t.totpKey.open(u.totpSecret()), java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void wrongPasswordSameResponseForUnknownUser() {
        t.admin("ana", PASS);
        LoginResult wrong = login("ana", "kriva-lozinka-xx", IP_A);
        LoginResult unknown = login("nepostojeci", "kriva-lozinka-xx", IP_A);
        assertInstanceOf(Refused.class, wrong);
        assertEquals(wrong, unknown);
        // i nepoznati korisnik prolazi argon2 (DUMMY_HASH), da vrijeme ne otkriva postojanje računa
        assertEquals(2, t.hasherCalls);
        assertTrue(t.auditActions("nepostojeci").contains("prijava odbijena"));
    }

    @Test
    void ticketSingleUseAndExpires() {
        t.admin("ana", PASS);
        String secret = enroll("ana");

        NeedTotp need = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        assertInstanceOf(Ok.class, t.login.totp(need.ticket(), t.currentCode(secret), IP_A));
        t.clock.advance(Duration.ofSeconds(31));
        assertInstanceOf(Refused.class, t.login.totp(need.ticket(), t.currentCode(secret), IP_A));

        NeedTotp late = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        t.clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertInstanceOf(Refused.class, t.login.totp(late.ticket(), t.currentCode(secret), IP_A));

        // karta za TOTP ne vrijedi za upis i obrnuto
        NeedTotp other = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        assertInstanceOf(Refused.class, t.login.enroll(other.ticket(), t.currentCode(secret), IP_A));
    }

    @Test
    void ticketDiesAfterThreeWrongCodes() {
        t.admin("ana", PASS);
        String secret = enroll("ana");
        NeedTotp need = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        String good = t.currentCode(secret);
        String wrong = good.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 3; i++) {
            assertInstanceOf(Refused.class, t.login.totp(need.ticket(), wrong, IP_A));
        }
        assertInstanceOf(Refused.class, t.login.totp(need.ticket(), good, IP_A));
    }

    @Test
    void throttlePerUserAndIp() {
        t.admin("breakglass", PASS);
        for (int i = 0; i < 5; i++) {
            assertInstanceOf(Refused.class, login("breakglass", "kriva-lozinka-xx", IP_A));
        }
        int calls = t.hasherCalls;
        Throttled th = assertInstanceOf(Throttled.class, login("BreakGlass", PASS, IP_A));
        assertTrue(th.retryAfter().compareTo(Duration.ZERO) > 0 && th.retryAfter().compareTo(Duration.ofMinutes(15)) <= 0);
        assertEquals(calls, t.hasherCalls, "blokiran pokušaj ne računa argon2");

        // s druge adrese radi
        assertInstanceOf(Ok.class, login("breakglass", PASS, IP_B));

        // nakon 15 min i s adrese A
        t.clock.advance(Duration.ofMinutes(15).plusSeconds(1));
        assertInstanceOf(Ok.class, login("breakglass", PASS, IP_A));
    }

    @Test
    void successResetsThrottle() {
        t.admin("ana", PASS);
        for (int i = 0; i < 4; i++) {
            login("ana", "kriva-lozinka-xx", IP_A);
        }
        assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        for (int i = 0; i < 4; i++) {
            assertInstanceOf(Refused.class, login("ana", "kriva-lozinka-xx", IP_A));
        }
        assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
    }

    @Test
    void userWithoutRolesRefused() {
        t.users.create("bez-uloge", PASS.toCharArray());
        Refused r = assertInstanceOf(Refused.class, login("bez-uloge", PASS, IP_A));
        assertEquals("Korisnik nema nijednu ulogu", r.message());
    }

    @Test
    void invalidRbacRefusesOthers() {
        t.admin("ana", PASS);
        t.rbacError = new RbacInvalidException("rbac.yml nije ispravan YAML: x");
        Refused r = assertInstanceOf(Refused.class, login("ana", PASS, IP_A));
        assertTrue(r.message().contains("breakglass"), r.message());
    }

    @Test
    void disabledUserSessionsRevoked() {
        t.admin("ana", PASS);
        Ok ok = assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        Ok second = assertInstanceOf(Ok.class, login("ana", PASS, IP_B));
        t.users.setDisabled("ana", true);
        assertTrue(t.sessions.principal(ok.token()).isEmpty());
        assertTrue(t.sessions.principal(second.token()).isEmpty());
        assertInstanceOf(Refused.class, login("ana", PASS, IP_A));

        t.users.setDisabled("ana", false);
        Ok again = assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        t.users.delete("ana");
        assertTrue(t.sessions.principal(again.token()).isEmpty());
    }

    @Test
    void oversizedInputRefused() {
        t.admin("ana", PASS);
        LoginResult longPassword = login("ana", "x".repeat(2000), IP_A);
        LoginResult longUser = login("a".repeat(65), PASS, "203.0.113.9");
        LoginResult badChars = login("ana\nlažni", PASS, IP_A);
        assertEquals(0, t.hasherCalls, "argon2 se ne računa za predug ulaz");
        assertEquals(login("nepostojeci", "kriva-lozinka-xx", IP_B), longPassword);
        assertEquals(longPassword, longUser);
        assertEquals(longPassword, badChars);
        // lozinka točno 1024 znaka i ime od 64 znaka još prolaze provjeru
        t.admin("b".repeat(64), "y".repeat(1024));
        assertInstanceOf(Ok.class, login(" " + "b".repeat(64) + " ", "y".repeat(1024), IP_A));
        assertTrue(t.auditActions("a".repeat(64)).contains("prijava odbijena"), "audit reže korisničko ime");
    }

    @Test
    void idleTimeoutExpiresSession() {
        t.admin("ana", PASS);
        Ok ok = assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        t.clock.advance(Duration.ofMinutes(119));
        assertTrue(t.sessions.principal(ok.token()).isPresent(), "aktivnost produljuje sesiju");
        t.clock.advance(Duration.ofMinutes(119));
        assertTrue(t.sessions.principal(ok.token()).isPresent());
        t.clock.advance(Duration.ofMinutes(121));
        assertTrue(t.sessions.principal(ok.token()).isEmpty(), "2 h neaktivnosti");

        Ok fresh = assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        for (int i = 0; i < 12; i++) {
            t.clock.advance(Duration.ofMinutes(60));
            if (i < 11) {
                assertTrue(t.sessions.principal(fresh.token()).isPresent(), "sat " + (i + 1));
            }
        }
        assertTrue(t.sessions.principal(fresh.token()).isEmpty(), "najdulje 12 h");
    }

    @Test
    void externalUserLoginsWithoutTotpAndKeepsGroups() {
        t.login.totpRequired = true;
        t.admins.add("ivo");
        t.external = (u, p) -> u.equals("ivo") && new String(p).equals(PASS)
                ? Optional.of(new ExternalAuthenticator.ExternalUser("ivo", "Ivo", Set.of("cn=dev")))
                : Optional.empty();
        Ok ok = assertInstanceOf(Ok.class, login("ivo", PASS, IP_A));
        assertEquals(new Principal("ivo", Principal.LDAP, Set.of("cn=dev"), null),
                t.sessions.principal(ok.token()).orElseThrow());
        assertInstanceOf(Refused.class, login("ivo", "kriva-lozinka-xx", IP_A));
    }

    @Test
    void externalUnavailableDoesNotBlockLocal() {
        t.admin("ana", PASS);
        t.external = (u, p) -> {
            throw new AuthUnavailableException("LDAP ne odgovara");
        };
        assertInstanceOf(Unavailable.class, login("ivo", PASS, IP_A));
        assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
    }

    @Test
    void ldapCannotTakeOverLocalAccountByCase() {
        t.admin("admin", PASS);
        // LDAP bi prihvatio bilo koju lozinku i vratio upisano ime
        t.external = (u, p) -> Optional.of(new ExternalAuthenticator.ExternalUser(u.toLowerCase(), u, Set.of()));
        for (String name : new String[] {"ADMIN", "Admin", "aDmin"}) {
            assertEquals(new Refused(LoginService.GENERIC_FAILURE), login(name, "ldap-lozinka-napadaca", IP_A),
                    name);
        }
        assertEquals(0, t.externalCalls, "ime lokalnog računa (u bilo kojem obliku slova) nikad ne ide u LDAP");
    }

    @Test
    void localCaseVariantUsesLocalPath() {
        t.admin("Marko", PASS);
        Ok ok = assertInstanceOf(Ok.class, login("marko", PASS, IP_A));
        assertEquals(new Principal("Marko", Principal.LOCAL, Set.of(), null),
                t.sessions.principal(ok.token()).orElseThrow());
        // vanjski izvor koji vrati ime lokalnog računa (drugo upisano ime nije moguće, ali obrana u dubinu)
        t.external = (u, p) -> Optional.of(new ExternalAuthenticator.ExternalUser("MARKO", "x", Set.of()));
        t.admins.add("MARKO");
        assertInstanceOf(Refused.class, login("ivo", PASS, IP_A));
    }

    @Test
    void ldapOutageDoesNotThrottleAfterRecovery() {
        t.admins.add("ivo");
        boolean[] down = {true};
        t.external = (u, p) -> {
            if (down[0]) {
                throw new AuthUnavailableException("LDAP ne odgovara");
            }
            return Optional.of(new ExternalAuthenticator.ExternalUser("ivo", "Ivo", Set.of()));
        };
        for (int i = 0; i < 25; i++) {
            assertInstanceOf(Unavailable.class, login(i < 10 ? "ivo" : "user" + i, PASS, IP_A));
        }
        down[0] = false;
        assertInstanceOf(Ok.class, login("ivo", PASS, IP_A), "ispad LDAP-a ne broji se u throttle");
    }

    @Test
    void breakglassNotBlockedByPerIpLimit() {
        t.admin("breakglass", PASS);
        for (int i = 0; i < 25; i++) {
            login("netko" + i, "kriva-lozinka-xx", IP_A);
        }
        assertInstanceOf(LoginResult.Throttled.class, login("netko-novi", "kriva-lozinka-xx", IP_A));
        assertInstanceOf(Ok.class, login("breakglass", PASS, IP_A), "breakglass s iste (NAT) adrese");
    }

    @Test
    void ticketsDroppedWhenAdminResetsUser() {
        t.login.totpRequired = true;
        t.admin("ana", PASS);
        LoginResult.NeedEnroll enroll = assertInstanceOf(LoginResult.NeedEnroll.class, login("ana", PASS, IP_A));
        t.login.tickets.removeFor("ANA");
        assertEquals(new Refused(LoginService.TICKET_EXPIRED),
                t.login.enroll(enroll.ticket(), t.currentCode(enroll.secret()), IP_A),
                "nakon nove lozinke ili reseta TOTP-a stara karta ne vrijedi");
    }

    @Test
    void ldapSettingsChangedDuringLoginLeaveNoSession() {
        t.admins.add("ivo");
        String[] token = {"stara-adresa"};
        t.login.external = new ExternalAuthenticator() {
            @Override
            public Optional<ExternalUser> authenticate(String u, char[] p) {
                // administrator mijenja adresu LDAP-a dok se provjerava lozinka
                token[0] = "nova-adresa";
                return Optional.of(new ExternalUser("ivo", "Ivo", Set.of()));
            }

            @Override
            public String stateToken() {
                return token[0];
            }
        };
        assertInstanceOf(Unavailable.class, login("ivo", PASS, IP_A));
        try (var c = t.ds.getConnection(); var ps = c.prepareStatement(
                "SELECT count(*) FROM sessions WHERE username = 'ivo'"); var rs = ps.executeQuery()) {
            rs.next();
            assertEquals(0, rs.getInt(1), "sesija sa starog poslužitelja je opozvana");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void externalBreakglassNeverAccepted() {
        t.external = (u, p) -> Optional.of(new ExternalAuthenticator.ExternalUser(u, u, Set.of()));
        assertInstanceOf(Refused.class, login("breakglass", PASS, IP_A));
    }

    @Test
    void breakglassNameCaseInsensitiveNeverExternal() {
        t.external = (u, p) -> Optional.of(new ExternalAuthenticator.ExternalUser(u.toLowerCase(), u, Set.of()));
        for (String name : new String[] {"BREAKGLASS", "BreakGlass", "breakGlass"}) {
            assertEquals(new Refused(LoginService.GENERIC_FAILURE), login(name, PASS, IP_A));
        }
        assertEquals(0, t.externalCalls, "ime breakglassa se nikad ne šalje vanjskom izvoru");
    }

    @Test
    void externalReturningOtherNameRefused() {
        t.admins.add("ana");
        t.admins.add("breakglass");
        String[] returned = {"breakglass"};
        t.external = (u, p) -> Optional.of(new ExternalAuthenticator.ExternalUser(returned[0], "x", Set.of()));
        assertInstanceOf(Refused.class, login("ivo", PASS, IP_A));
        returned[0] = "ana";
        assertInstanceOf(Refused.class, login("ivo", PASS, IP_A));
        returned[0] = "ivo\nana";
        assertInstanceOf(Refused.class, login("ivo", PASS, IP_A));
        assertTrue(t.auditActions("ivo").contains("prijava odbijena"));
        // isto ime u drugom obliku slova je ono što je upisano
        t.admins.add("Ivo");
        returned[0] = "Ivo";
        Ok ok = assertInstanceOf(Ok.class, login("ivo", PASS, IP_B));
        assertEquals("Ivo", t.sessions.principal(ok.token()).orElseThrow().username());
    }

    @Test
    void ticketBoundToIpOfPasswordStep() {
        t.admin("ana", PASS);
        String secret = enroll("ana");
        NeedTotp need = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        assertEquals(new Refused(LoginService.TICKET_EXPIRED), t.login.totp(need.ticket(), t.currentCode(secret), IP_B));
        assertInstanceOf(Ok.class, t.login.totp(need.ticket(), t.currentCode(secret), IP_A));
    }

    @Test
    void totpFailuresCappedPerUserAcrossIps() {
        t.admin("ana", PASS);
        String secret = enroll("ana");
        String good = t.currentCode(secret);
        String wrong = good.equals("000000") ? "111111" : "000000";
        // 10 pogrešnih kodova s 10 adresa (svaka ispod granice para i adrese)
        for (int i = 0; i < 10; i++) {
            String ip = "198.51.100." + (10 + i);
            NeedTotp need = assertInstanceOf(NeedTotp.class, login("ana", PASS, ip));
            assertInstanceOf(Refused.class, t.login.totp(need.ticket(), wrong, ip));
        }
        NeedTotp fresh = assertInstanceOf(NeedTotp.class, login("ana", PASS, "198.51.100.99"));
        assertInstanceOf(Throttled.class, t.login.totp(fresh.ticket(), good, "198.51.100.99"));
        t.clock.advance(Duration.ofMinutes(15).plusSeconds(1));
        String later = t.currentCode(secret);
        NeedTotp again = assertInstanceOf(NeedTotp.class, login("ana", PASS, "198.51.100.99"));
        assertInstanceOf(Ok.class, t.login.totp(again.ticket(), later, "198.51.100.99"));
    }

    @Test
    void ipCappedAcrossUsernames() {
        t.admin("ana", PASS);
        for (int i = 0; i < 20; i++) {
            assertInstanceOf(Refused.class, login("pogadjanje-" + i, "kriva-lozinka-xx", IP_A));
        }
        int calls = t.hasherCalls;
        assertInstanceOf(Throttled.class, login("ana", PASS, IP_A));
        assertInstanceOf(Throttled.class, login("netko-novi", "kriva-lozinka-xx", IP_A));
        assertEquals(calls, t.hasherCalls, "blokirana adresa ne troši argon2");
        assertInstanceOf(Ok.class, login("ana", PASS, IP_B));
    }

    @Test
    void throttledAndMalformedAuditedOncePerWindow() {
        t.admin("ana", PASS);
        for (int i = 0; i < 5; i++) {
            login("ana", "kriva-lozinka-xx", IP_A);
        }
        for (int i = 0; i < 20; i++) {
            assertInstanceOf(Throttled.class, login("ana", PASS, IP_A));
            login("los\nunos" + i, PASS, IP_A);
        }
        long blocked = t.audit.query("ana", "prijava odbijena", "privremeno", null, 200).entries().size();
        assertEquals(1, blocked);
        long malformed = t.audit.query(null, "prijava odbijena", "neispravan unos", null, 200).entries().size();
        assertEquals(1, malformed);
    }

    @Test
    void argon2ConcurrencyLimited() throws Exception {
        t.admin("ana", PASS);
        t.login.hashWait = Duration.ZERO;
        t.login.hashing.acquire(LoginService.MAX_CONCURRENT_HASHES);
        try {
            assertEquals(new Unavailable(LoginService.BUSY), login("ana", PASS, IP_A));
        } finally {
            t.login.hashing.release(LoginService.MAX_CONCURRENT_HASHES);
        }
        assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
    }

    @Test
    void concurrentEnrollDoesNotOverwriteSecret() {
        t.admin("ana", PASS);
        t.login.totpRequired = true;
        NeedEnroll first = assertInstanceOf(NeedEnroll.class, login("ana", PASS, IP_A));
        NeedEnroll second = assertInstanceOf(NeedEnroll.class, login("ana", PASS, IP_A));
        assertInstanceOf(Ok.class, t.login.enroll(first.ticket(), t.currentCode(first.secret()), IP_A));
        assertInstanceOf(Refused.class, t.login.enroll(second.ticket(), t.currentCode(second.secret()), IP_A));
        assertTrue(!t.users.enableTotp("ana", new byte[] {1, 2, 3}, 1), "upisan TOTP se ne prepisuje");
        assertEquals(first.secret(), new String(t.totpKey.open(t.users.find("ana").orElseThrow().totpSecret()),
                java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void replacedTotpKeyIs503NotCrash() throws Exception {
        t.admin("ana", PASS);
        String secret = enroll("ana");
        t.login.totpKey = new TotpKey(tmp.resolve("drugi").resolve("totp.key"));
        NeedTotp need = assertInstanceOf(NeedTotp.class, login("ana", PASS, IP_A));
        assertEquals(new Unavailable(LoginService.TOTP_UNAVAILABLE),
                t.login.totp(need.ticket(), t.currentCode(secret), IP_A));
    }

    @Test
    void breakglassFailuresRaiseAttention() {
        t.breakglass.envPassword = Optional.of("lozinka-iz-okoline-1");
        t.breakglass.bootstrap();
        for (int i = 0; i < 4; i++) {
            login("breakglass", "kriva-lozinka-xx", "192.0.2." + (i + 1));
        }
        assertTrue(t.breakglass.attention().stream().noneMatch(a -> a.kind().equals("breakglass-attacked")));
        login("BREAKGLASS", "kriva-lozinka-xx", "192.0.2.50");
        assertTrue(t.breakglass.attention().stream().anyMatch(a -> a.kind().equals("breakglass-attacked")));
        t.breakglass.markReviewed("ana");
        assertTrue(t.breakglass.attention().stream().noneMatch(a -> a.kind().equals("breakglass-attacked")));
    }

    @Test
    void passwordChangeRevokesOtherSessions() {
        t.admin("ana", PASS);
        Ok keep = assertInstanceOf(Ok.class, login("ana", PASS, IP_A));
        Ok other = assertInstanceOf(Ok.class, login("ana", PASS, IP_B));
        Principal p = t.sessions.principal(keep.token()).orElseThrow();

        assertEquals(LoginService.PasswordChange.WRONG_PASSWORD,
                t.login.changePassword(p, "kriva".toCharArray(), "nova-lozinka-12".toCharArray(), keep.token(), IP_A));
        assertEquals(LoginService.PasswordChange.TOO_SHORT,
                t.login.changePassword(p, PASS.toCharArray(), "kratka".toCharArray(), keep.token(), IP_A));
        assertEquals(LoginService.PasswordChange.OK,
                t.login.changePassword(p, PASS.toCharArray(), "nova-lozinka-12".toCharArray(), keep.token(), IP_A));

        assertTrue(t.sessions.principal(keep.token()).isPresent());
        assertTrue(t.sessions.principal(other.token()).isEmpty());
        assertInstanceOf(Refused.class, login("ana", PASS, IP_A));
        assertInstanceOf(Ok.class, login("ana", "nova-lozinka-12", IP_A));
        assertTrue(t.auditActions("ana").contains("lozinka promijenjena"));
        assertEquals(LoginService.PasswordChange.NOT_LOCAL, t.login.changePassword(
                new Principal("ivo", Principal.LDAP, Set.of(), null), PASS.toCharArray(),
                "nova-lozinka-12".toCharArray(), null, IP_A));
    }
}
