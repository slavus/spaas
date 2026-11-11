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
        LoginResult longUser = login("a".repeat(65), PASS, IP_A);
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
    void externalBreakglassNeverAccepted() {
        t.external = (u, p) -> Optional.of(new ExternalAuthenticator.ExternalUser(u, u, Set.of()));
        assertInstanceOf(Refused.class, login("breakglass", PASS, IP_A));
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
