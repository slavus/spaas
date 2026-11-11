package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.auth.LoginResult.Ok;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BreakglassTest {

    private static final String IP = "198.51.100.7";

    @TempDir
    Path tmp;

    TestLogin t;

    @BeforeEach
    void setUp() {
        t = new TestLogin(TestDb.create(tmp.resolve("bg.db")), tmp);
    }

    private List<String> kinds() {
        return t.breakglass.attention().stream().map(Attention::kind).toList();
    }

    @Test
    void breakglassCreatedWithInitialFile() throws Exception {
        t.breakglass.bootstrap();
        Path file = tmp.resolve(Breakglass.INITIAL_FILE);
        assertTrue(Files.exists(file));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        String password = Files.readString(file).strip();
        assertEquals(24, password.length());
        assertEquals(List.of("breakglass-initial"), kinds());

        Ok ok = assertInstanceOf(Ok.class, t.login.login("breakglass", password.toCharArray(), IP));
        Principal p = t.sessions.principal(ok.token()).orElseThrow();
        assertEquals(LoginService.PasswordChange.OK, t.login.changePassword(p, password.toCharArray(),
                "nova-breakglass-lozinka".toCharArray(), ok.token(), IP));
        assertFalse(Files.exists(file), "datoteka se briše čim se lozinka promijeni");
        assertFalse(kinds().contains("breakglass-initial"));

        // ponovno pokretanje ne stvara novu lozinku ni datoteku
        t.breakglass.bootstrap();
        assertFalse(Files.exists(file));
        assertInstanceOf(Ok.class, t.login.login("breakglass", "nova-breakglass-lozinka".toCharArray(), IP));
    }

    @Test
    void breakglassFromEnvironmentWritesNoFile() {
        t.breakglass.envPassword = Optional.of("lozinka-iz-okoline-1");
        t.breakglass.bootstrap();
        assertFalse(Files.exists(tmp.resolve(Breakglass.INITIAL_FILE)));
        assertInstanceOf(Ok.class, t.login.login("breakglass", "lozinka-iz-okoline-1".toCharArray(), IP));
        assertTrue(t.breakglass.attention().stream().noneMatch(a -> a.kind().equals("breakglass-initial")));
    }

    @Test
    void shortEnvironmentPasswordIgnored() throws Exception {
        t.breakglass.envPassword = Optional.of("kratka");
        t.breakglass.bootstrap();
        Path file = tmp.resolve(Breakglass.INITIAL_FILE);
        assertTrue(Files.exists(file), "prekratka lozinka iz okoline se ne koristi");
        assertInstanceOf(LoginResult.Refused.class, t.login.login("breakglass", "kratka".toCharArray(), IP));
        assertInstanceOf(Ok.class, t.login.login("breakglass", Files.readString(file).strip().toCharArray(), IP));
    }

    @Test
    void environmentPasswordRaisesAttentionUntilChanged() {
        t.breakglass.envPassword = Optional.of("lozinka-iz-okoline-1");
        t.breakglass.bootstrap();
        assertEquals(List.of("breakglass-env-password"), kinds());
        Ok ok = assertInstanceOf(Ok.class, t.login.login("breakglass", "lozinka-iz-okoline-1".toCharArray(), IP));
        Principal p = t.sessions.principal(ok.token()).orElseThrow();
        assertEquals(LoginService.PasswordChange.OK, t.login.changePassword(p, "lozinka-iz-okoline-1".toCharArray(),
                "nova-breakglass-lozinka".toCharArray(), ok.token(), IP));
        assertFalse(kinds().contains("breakglass-env-password"));
    }

    @Test
    void breakglassIgnoresInvalidRbac() {
        t.breakglass.envPassword = Optional.of("lozinka-iz-okoline-1");
        t.breakglass.bootstrap();
        t.rbacError = new RbacInvalidException("rbac.yml nije ispravan YAML: x");
        Ok ok = assertInstanceOf(Ok.class, t.login.login("breakglass", "lozinka-iz-okoline-1".toCharArray(), IP));
        Principal p = t.sessions.principal(ok.token()).orElseThrow();
        assertTrue(t.login.grants(p).canCluster(Perm.USERS_MANAGE));
    }

    @Test
    void breakglassLoginAuditedAndRaisesAttention() {
        t.breakglass.envPassword = Optional.of("lozinka-iz-okoline-1");
        t.breakglass.bootstrap();
        assertFalse(kinds().contains("breakglass-used"));
        assertInstanceOf(Ok.class, t.login.login("breakglass", "lozinka-iz-okoline-1".toCharArray(), IP));
        assertTrue(t.auditActions("breakglass").contains("prijava breakglass"));
        Attention used = t.breakglass.attention().stream().filter(a -> a.kind().equals("breakglass-used"))
                .findFirst().orElseThrow();
        assertEquals("warn", used.severity());

        t.breakglass.markReviewed("ana");
        assertFalse(kinds().contains("breakglass-used"));
        assertTrue(t.auditActions("ana").contains("breakglass pregledan"));
    }

    @Test
    void generatedPasswordsDiffer() {
        String a = Breakglass.generatePassword();
        assertEquals(24, a.length());
        assertFalse(a.equals(Breakglass.generatePassword()));
    }
}
