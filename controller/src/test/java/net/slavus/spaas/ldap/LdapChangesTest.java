package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapChangesTest {

    @TempDir
    Path tmp;

    DataSource ds;
    SessionStore sessions;
    LdapSettings current;

    @BeforeEach
    void setUp() {
        ds = TestDb.create(tmp.resolve("t.db"));
        sessions = new SessionStore(ds);
        current = LdapSyncTest.SETTINGS;
    }

    /** Novi bean kao nakon ponovnog pokretanja kontrolera (stanje je samo u bazi). */
    private LdapChanges fresh() {
        LdapChanges c = new LdapChanges();
        c.flags = new AuthFlags(ds);
        c.sessionStore = () -> sessions;
        c.config = new LdapConfig() {
            @Override
            public net.slavus.spaas.rbac.RbacState.LdapView settingsView() {
                return new net.slavus.spaas.rbac.RbacState.LdapView(Optional.ofNullable(current), true);
            }
        };
        return c;
    }

    private String ldapSession() {
        return sessions.create(new Principal("ana", Principal.LDAP, Set.of(), null));
    }

    @Test
    void endpointChangeFromAnySourceRevokesLdapSessions() {
        assertFalse(fresh().check(), "prvo pokretanje samo zapamti stanje");
        String ana = ldapSession();
        // isto stanje pri novom pokretanju: sesija ostaje
        assertFalse(fresh().check());
        assertTrue(sessions.principal(ana).isPresent());

        // dok kontroler nije radio, URL je promijenjen (git push)
        current = current.withUrl("ldaps://drugi.example.hr");
        assertTrue(fresh().check());
        assertTrue(sessions.principal(ana).isEmpty());

        // druga grupa mapiranja nije promjena adrese
        String ivo = ldapSession();
        current = current.withGroups(java.util.List.of());
        assertFalse(fresh().check());
        assertTrue(sessions.principal(ivo).isPresent());

        // isključen LDAP opoziva
        current = current.withEnabled(false);
        assertTrue(fresh().check());
        assertTrue(sessions.principal(ivo).isEmpty());
    }
}
