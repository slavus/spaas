package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

class TlsRequestsTest {

    static final String COMPOSE = """
            services:
              ldap:
                image: lldap/lldap:v0.6.1
                env_file: .env
                restart: unless-stopped
                volumes:
                  - ./_data/ldap:/data
                  - ./_data/certs/ldap.example.com:/certs:ro
                networks: [internal, edge]
                labels:
                  spaas.backup: files
                  spaas.owner: "1000:1000"
                  spaas.tls.name: "ldap.example.com, idp.ldap.example.com"
                  spaas.tls.format: combined
                  spaas.tls.dir: /certs
                  spaas.tls.reload: '["kill", "-HUP", "1"]'
                deploy:
                  resources:
                    limits: {cpus: "1.0", memory: 256M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    static ServiceSpec spec(String domain, List<ServiceSpec.L4> l4) {
        return new ServiceSpec("ldap", "edge1", null, domain, new ServiceSpec.Expose("ldap", 17170), null, null,
                null, null, l4);
    }

    static ComposeFile compose(String yaml) {
        return ComposeFile.parse(yaml.getBytes(StandardCharsets.UTF_8));
    }

    static List<String> codes(String yaml, ServiceSpec spec, boolean dns) {
        return TlsRequests.check(compose(yaml), spec, dns).stream().map(Violation::code).toList();
    }

    static String withNames(String names) {
        return COMPOSE.replace("\"ldap.example.com, idp.ldap.example.com\"", "\"" + names + "\"");
    }

    @Test
    void parsesNamesFormatDirReload() {
        List<TlsRequest> r = TlsRequests.parse(compose(COMPOSE));
        assertEquals(List.of(new TlsRequest("ldap", List.of("ldap.example.com", "idp.ldap.example.com"),
                TlsRequest.Format.COMBINED, "/certs", List.of("kill", "-HUP", "1"), "1000:1000")), r);
        assertEquals(List.of(), codes(COMPOSE, spec("ldap.example.com", null), false));
    }

    @Test
    void namesAreLowercased() {
        String yaml = withNames("LDAP.Example.com");
        assertEquals(List.of("ldap.example.com"), TlsRequests.parse(compose(yaml)).getFirst().names());
        assertEquals(List.of(), codes(yaml, spec("ldap.example.com", null), false));
    }

    @Test
    void defaultFormatPem() {
        String yaml = COMPOSE.replace("      spaas.tls.format: combined\n", "")
                .replace("      spaas.tls.reload: '[\"kill\", \"-HUP\", \"1\"]'\n", "");
        TlsRequest r = TlsRequests.parse(compose(yaml)).getFirst();
        assertEquals(TlsRequest.Format.PEM, r.format());
        assertEquals(List.of(), r.reload());
        assertEquals(List.of(), codes(yaml, spec("ldap.example.com", null), false));
        assertEquals(List.of("TLS_FORMAT_INVALID"),
                codes(COMPOSE.replace("format: combined", "format: jks"), spec("ldap.example.com", null), false));
    }

    @Test
    void rejectsForeignDomain() {
        assertEquals(List.of("TLS_NAME_FOREIGN"),
                codes(withNames("ldap.example.com, mail.other.org"), spec("ldap.example.com", null), false));
        // sufiks bez točke nije poddomena
        assertEquals(List.of("TLS_NAME_FOREIGN"),
                codes(withNames("ldap.example.com, xldap.example.com"), spec("ldap.example.com", null), false));
        // servis bez domene i bez L4 ruta ne smije tražiti ništa
        assertEquals(List.of("TLS_NAME_FOREIGN", "TLS_NAME_FOREIGN"),
                codes(COMPOSE, spec(null, null), false));
        assertEquals(List.of("TLS_NAME_INVALID"),
                codes(withNames("ldap.example.com, LDAP;x"), spec("ldap.example.com", null), false));
    }

    @Test
    void allowsSubdomainAndL4Name() {
        var l4 = new ServiceSpec.L4(636, "tcp", "ldap", 3890, "terminate", "dir.corp.example", null);
        assertEquals(List.of(), codes(withNames("ldap.example.com, a.b.ldap.example.com, dir.corp.example"),
                spec("ldap.example.com", List.of(l4)), false));
    }

    @Test
    void wildcardNeedsDnsProvider() {
        String yaml = withNames("ldap.example.com, *.ldap.example.com");
        assertEquals(List.of("TLS_WILDCARD_NEEDS_DNS"), codes(yaml, spec("ldap.example.com", null), false));
        assertEquals(List.of(), codes(yaml, spec("ldap.example.com", null), true));
        // wildcard samo za domenu servisa, ne dublje ni tuđe
        assertEquals(List.of("TLS_NAME_FOREIGN"), codes(withNames("ldap.example.com, *.example.com"),
                spec("ldap.example.com", null), true));
        // direktorij wildcarda ne sadrži zvjezdicu
        assertEquals("_wildcard.ldap.example.com", TlsRequests.dirName("*.ldap.example.com"));
    }

    @Test
    void requiresMountOfOwnCertsDir() {
        // pogrešan mount pod certs je ujedno i izloženost certs (nije točan vlastiti :ro mount)
        assertEquals(List.of("TLS_MOUNT_MISSING", "TLS_CERTS_EXPOSED"), codes(
                COMPOSE.replace("./_data/certs/ldap.example.com:/certs:ro", "./_data/certs/other:/certs:ro"),
                spec("ldap.example.com", null), false));
        assertEquals(List.of("TLS_MOUNT_MISSING", "TLS_CERTS_EXPOSED"), codes(
                COMPOSE.replace("spaas.tls.dir: /certs", "spaas.tls.dir: /etc/certs"),
                spec("ldap.example.com", null), false));
        // kontejner ne smije pisati u direktorij certifikata (root ga puni): samo :ro
        assertEquals(List.of("TLS_MOUNT_MISSING", "TLS_CERTS_EXPOSED"), codes(
                COMPOSE.replace("./_data/certs/ldap.example.com:/certs:ro", "./_data/certs/ldap.example.com:/certs"),
                spec("ldap.example.com", null), false));
        assertEquals(List.of("TLS_MOUNT_MISSING", "TLS_CERTS_EXPOSED"), codes(
                COMPOSE.replace("/certs:ro", "/certs:rw"), spec("ldap.example.com", null), false));
        assertEquals(List.of(), codes(COMPOSE.replace("/certs:ro", "/certs:ro,z"), spec("ldap.example.com", null), false));
        assertEquals(List.of("TLS_DIR_INVALID", "TLS_CERTS_EXPOSED"), codes(
                COMPOSE.replace("spaas.tls.dir: /certs", "spaas.tls.dir: certs"),
                spec("ldap.example.com", null), false));
    }

    @Test
    void reloadMustBeArgvNotShell() {
        ServiceSpec s = spec("ldap.example.com", null);
        assertEquals(List.of("TLS_RELOAD_INVALID"), codes(
                COMPOSE.replace("'[\"kill\", \"-HUP\", \"1\"]'", "\"kill -HUP 1\""), s, false));
        assertEquals(List.of("TLS_RELOAD_INVALID"), codes(
                COMPOSE.replace("'[\"kill\", \"-HUP\", \"1\"]'", "'[\"sh\", \"-c\", \"kill -HUP 1; rm x\"]'"), s,
                false));
        assertEquals(List.of("TLS_RELOAD_INVALID"), codes(COMPOSE.replace("'[\"kill\", \"-HUP\", \"1\"]'", "'[]'"),
                s, false));
    }

    @Test
    void catalogTemplateCannotRequestForeignName() {
        // predložak iz kataloga prolazi isti ComposeValidator (CatalogService.composeProblems) s domenom predloška
        ClusterConfig cluster = new ClusterConfig("c", "example.com", "a@example.com", null, null,
                ClusterConfig.Network.WIREGUARD, "edge1", null, false, null, null, 0);
        NodeConfig edge = new NodeConfig("edge1", "1.2.3.4", 22, "root", "SHA256:x", "10.10.0.1", null, null, null,
                null);
        List<String> codes = ComposeValidator.validate(compose(withNames("ldap.example.com, bank.example.org")),
                spec("ldap.example.com", null), cluster, edge).stream().map(Violation::code).toList();
        assertTrue(codes.contains("TLS_NAME_FOREIGN"), codes.toString());
        // reload predloška iz kataloga je hook u kontejneru predloška
        assertEquals(List.of(), net.slavus.spaas.templates.CatalogPolicy.tlsReloadProblems(compose(COMPOSE)));
        assertEquals(1, net.slavus.spaas.templates.CatalogPolicy.tlsReloadProblems(compose(
                COMPOSE.replace("'[\"kill\", \"-HUP\", \"1\"]'", "'[\"kill\", \"$(id)\"]'"))).size());
    }

    /** Uz spaas.tls nijedan drugi mount (u bilo kojem kontejneru) ne smije dati pristup ./_data/certs ni cijelom _data. */
    @Test
    void otherMountsCannotExposeCertsDir() {
        ServiceSpec s = spec("ldap.example.com", null);
        String own = "      - ./_data/certs/ldap.example.com:/certs:ro\n";
        for (String v : List.of("./_data/certs:/x", "./_data/certs/:/x:ro", "./_data/certs/ldap.example.com:/y",
                "./_data/certs/ldap.example.com:/y:ro", "./_data/certs/.staging:/s", "./_data:/d", "./_data/:/d:ro",
                "./_data/.:/d", "./_data/./certs:/c", "./_data/ldap/../certs:/c")) {
            // isti kontejner
            assertEquals(List.of("TLS_CERTS_EXPOSED"), codes(COMPOSE.replace(own, own + "      - " + v + "\n"), s, false), v);
            // drugi kontejner istog servisa (bez TLS labela)
            String other = COMPOSE.replace("networks:\n  internal: {}", "  side:\n    image: busybox:1.37\n"
                    + "    volumes:\n      - " + v + "\n" + "networks:\n  internal: {}");
            assertTrue(other.contains("side:"), other);
            assertEquals(List.of("TLS_CERTS_EXPOSED"), codes(other, s, false), v);
        }
        // duga sintaksa prema _data uz TLS: odbija se
        String longSyntax = COMPOSE.replace(own, own + "      - {type: bind, source: ./_data/certs, target: /x}\n");
        assertEquals(List.of("TLS_CERTS_EXPOSED"), codes(longSyntax, s, false));
        // ostali _data direktoriji su u redu; bez TLS labela _data smije cijeli
        assertEquals(List.of(), codes(COMPOSE.replace(own, own + "      - ./_data/other:/o\n"), s, false));
        String noTls = COMPOSE.replaceAll("(?m)^\\s+spaas\\.tls\\..*\\n", "").replace(own, "      - ./_data:/all\n");
        assertEquals(List.of(), codes(noTls, s, false));
    }
}
