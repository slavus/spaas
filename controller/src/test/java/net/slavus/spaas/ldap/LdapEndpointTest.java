package net.slavus.spaas.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.rbac.LdapSettings;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapEndpointTest {

    @TempDir
    Path tmp;

    private ClusterState state(Map<String, String> extra) throws Exception {
        Path bare = tmp.resolve("remote-" + System.nanoTime() + ".git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        JGitStore git = new JGitStore(tmp.resolve("work-" + System.nanoTime()), bare.toUri().toString(), null);
        Map<String, String> files = new HashMap<>(Map.of(
                "cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\ntlsMode: internal\n"
                        + "edgeNode: edge\n",
                "nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n",
                "nodes/n2.yml", "name: n2\naddress: 127.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n"));
        files.putAll(extra);
        Map<String, byte[]> bytes = new HashMap<>();
        files.forEach((k, v) -> bytes.put(k, v.getBytes(StandardCharsets.UTF_8)));
        git.commit(bytes, Set.of(), "test", "test");
        return ClusterState.load(git);
    }

    private static LdapSettings settings(String url, LdapSettings.InternalLdap svc) {
        return new LdapSettings(true, url, false, "cn=spaas,dc=x", "dc=x", LdapSettings.DEFAULT_USER_FILTER, "uid",
                "mail", "displayName", null, "memberOf", 15, null, svc, List.of());
    }

    private static final LdapSettings.InternalLdap LDAP = new LdapSettings.InternalLdap("ldap", "ldap", 389);

    static final String JOINED = """
            services:
              ldap:
                image: vegardit/openldap:2.6.10
                networks: [internal, spaas-ldap]
            networks:
              internal: {}
              spaas-ldap: {external: true}
            """;

    static final String ON_EDGE = "name: ldap\nnode: edge\nexpose: {container: ldap, port: 389}\ninternal: true\n";

    @Test
    void endpointForInternalService() throws Exception {
        assertEquals("ldap://ldap-ldap-1:389", LdapEndpoint.resolve(settings(null, LDAP),
                state(Map.of("services/ldap/app.yml", ON_EDGE, "services/ldap/compose.yml", JOINED))));

        // bez internog servisa: url iz postavki
        assertEquals("ldaps://ldap.example.hr", LdapEndpoint.resolve(settings("ldaps://ldap.example.hr", null),
                state(Map.of())));
    }

    @Test
    void internalEndpointOnlyOnEdgeAndOnSpaasLdap() throws Exception {
        // drugi node: nešifrirani LDAP ne ide kroz mrežu
        String onN2 = "name: ldap\nnode: n2\nexpose: {container: ldap, port: 389}\nhostPort: 18000\ninternal: true\n";
        LdapUnavailableException e = assertThrows(LdapUnavailableException.class, () -> LdapEndpoint.resolve(
                settings(null, LDAP), state(Map.of("services/ldap/app.yml", onN2, "services/ldap/compose.yml",
                        JOINED))));
        assertTrue(e.getMessage().contains("edge nodeu"), e.getMessage());

        // na edgeu, ali još nije na mreži spaas-ldap: provjera cilja prolazi, adresa još ne
        String notJoined = JOINED.replace("[internal, spaas-ldap]", "[internal]");
        ClusterState st = state(Map.of("services/ldap/app.yml", ON_EDGE, "services/ldap/compose.yml", notJoined));
        LdapEndpoint.checkTarget(settings(null, LDAP), st);
        assertThrows(LdapUnavailableException.class, () -> LdapEndpoint.resolve(settings(null, LDAP), st));
    }

    @Test
    void internalEndpointRequiresInternalExposedService() throws Exception {
        String notInternal = "name: ldap\nnode: edge\ndomain: ldap.test.local\nexpose: {container: ldap, port: 389}\n";
        LdapUnavailableException e = assertThrows(LdapUnavailableException.class,
                () -> LdapEndpoint.resolve(settings(null, LDAP), state(Map.of("services/ldap/app.yml", notInternal))));
        assertTrue(e.getMessage().contains("internal"), e.getMessage());

        String otherPort = "name: ldap\nnode: edge\nexpose: {container: ldap, port: 1389}\ninternal: true\n";
        assertThrows(LdapUnavailableException.class,
                () -> LdapEndpoint.resolve(settings(null, LDAP), state(Map.of("services/ldap/app.yml", otherPort))));

        assertThrows(LdapUnavailableException.class, () -> LdapEndpoint.resolve(settings(null, LDAP),
                state(Map.of())));
    }
}
