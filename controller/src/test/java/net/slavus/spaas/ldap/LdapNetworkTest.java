package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapNetworkTest {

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
    private LdapNetwork fresh() {
        LdapNetwork n = new LdapNetwork();
        n.flags = new AuthFlags(ds);
        n.networkSync = false;
        n.sessionStore = () -> sessions;
        n.config = new LdapConfig() {
            @Override
            public Optional<LdapSettings> settings() {
                return Optional.ofNullable(current);
            }
        };
        return n;
    }

    private String ldapSession() {
        return sessions.create(new Principal("ana", Principal.LDAP, java.util.Set.of(), null));
    }

    @Test
    void endpointChangeWhileControllerWasDownRevokesAtStart() {
        fresh().transition("spaas");
        String ana = ldapSession();
        // isto stanje pri novom pokretanju: sesija ostaje
        fresh().transition("spaas");
        assertTrue(sessions.principal(ana).isPresent());

        // dok kontroler nije radio, URL je promijenjen (git push)
        current = LdapEndpoint.withUrl(current, "ldaps://drugi.example.hr");
        fresh().transition("spaas");
        assertTrue(sessions.principal(ana).isEmpty());

        // isključen LDAP opoziva
        String ivo = ldapSession();
        current = current.withEnabled(false);
        fresh().transition("spaas");
        assertTrue(sessions.principal(ivo).isEmpty());
    }

    @Test
    void serviceChangeFromAnySourceStartsRelocationJob() throws Exception {
        LdapNetwork n = fresh();
        n.transition("spaas"); // zapamćeno: bez ldap.service
        n.networkSync = true;
        n.jobs = new net.slavus.spaas.jobs.JobService(net.slavus.spaas.auth.TestAudit.of(ds));
        n.gitStore = () -> {
            throw new IllegalStateException("repo nije dostupan");
        };
        // ldap.service promijenjen (npr. git push): posao premještanja mreže
        current = new LdapSettings(true, null, false, current.bindDn(), current.userBase(), current.userFilter(),
                "uid", "mail", "displayName", null, "memberOf", 15, null,
                new LdapSettings.InternalLdap("ldap", "ldap", 389), List.of());
        Optional<String> job = n.transition("spaas");
        assertTrue(job.isPresent());
        var j = n.jobs.get(job.get()).orElseThrow();
        assertTrue(j.await(java.time.Duration.ofSeconds(10)));
        assertEquals("failed", j.status(), "repo nije dostupan: premještanje javlja grešku");
        // isti cilj drugi put: nema novog posla
        assertTrue(n.transition("spaas").isEmpty());
    }

    @Test
    void networkFailureRaisesAttentionUntilFixed() {
        LdapNetwork n = fresh();
        n.networkSync = true;
        n.gitStore = () -> {
            throw new IllegalStateException("repo nije dostupan");
        };
        assertTrue(n.ensure().isPresent());
        assertEquals(List.of(LdapNetwork.ATTENTION), n.attention().stream().map(a -> a.kind()).toList());
    }

    @Test
    void commandsKeepOnlyControllerAndTarget() {
        List<String> withTarget = LdapNetwork.commands("ldap-ldap-1");
        assertEquals(3, withTarget.size());
        assertTrue(withTarget.get(2).contains("spaas-controller-1|ldap-ldap-1)"), withTarget.get(2));
        // bez ldap.service: samo odspajanje (mreža se ne stvara, kontroler se ne spaja)
        List<String> none = LdapNetwork.commands(null);
        assertEquals(1, none.size());
        assertTrue(none.get(0).contains("in spaas-controller-1)"), none.get(0));
    }
}
