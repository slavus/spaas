package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Optional;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapConfigTest {

    @TempDir
    Path tmp;

    /** Postavke koje test mijenja: prolazna greška čitanja rbac.yml ili ispravne postavke. */
    static final class FakeConfig extends LdapConfig {
        RbacState.LdapView view = new RbacState.LdapView(Optional.of(LdapSyncTest.SETTINGS), true);
        int reads;

        FakeConfig() {
            headFn = () -> "h1";
        }

        @Override
        public RbacState.LdapView settingsView() {
            reads++;
            return view;
        }

        @Override
        public Optional<String> bindPassword() {
            return Optional.of("servis");
        }
    }

    @Test
    void transientRbacErrorDoesNotDisableLdapUntilNextCommit() throws Exception {
        FakeConfig c = new FakeConfig();
        c.view = new RbacState.LdapView(Optional.empty(), false);
        // dok se rbac.yml ne može pročitati, ne zna se je li LDAP uključen: ispad (503), ne „isključen“
        org.junit.jupiter.api.Assertions.assertThrows(LdapUnavailableException.class, c::active);
        // isti HEAD, greška je prošla: LDAP radi odmah, ne tek od sljedećeg commita
        c.view = new RbacState.LdapView(Optional.of(LdapSyncTest.SETTINGS), true);
        assertTrue(c.active().isPresent());
        // ispravno stanje se pamti po HEAD-u
        int reads = c.reads;
        assertTrue(c.active().isPresent());
        assertEquals(reads, c.reads);
    }

    @Test
    void transientRbacErrorNeitherRevokesNorRemembers() {
        javax.sql.DataSource ds = TestDb.create(tmp.resolve("t.db"));
        SessionStore sessions = new SessionStore(ds);
        FakeConfig c = new FakeConfig();
        LdapChanges changes = new LdapChanges();
        changes.flags = new AuthFlags(ds);
        changes.sessionStore = () -> sessions;
        changes.config = c;
        changes.check();
        String ana = sessions.create(new Principal("ana", Principal.LDAP, java.util.Set.of(), null));
        c.view = new RbacState.LdapView(Optional.empty(), false);
        assertFalse(changes.check());
        assertTrue(sessions.principal(ana).isPresent(), "prolazna greška nije isključen LDAP");
        c.view = new RbacState.LdapView(Optional.of(LdapSyncTest.SETTINGS), true);
        assertFalse(changes.check(), "zapamćeno stanje je ostalo ono prije greške");
        assertTrue(sessions.principal(ana).isPresent());
    }
}
