package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Točan tekst YAML-a koji kontroler piše u git: redoslijed ključeva (kao u recordu), stil navodnika i blokova. Izmjena
 * ovog izlaza znači diff u svakom repou klastera pri sljedećem pisanju, pa je očekivani tekst izlaz s Jacksonom 2
 * (SnakeYAML 1.x) prije prelaska na Jackson 3 (snakeyaml-engine). Jedina razlika: niz znamenki s vodećom nulom
 * ({@code 0644}) je u dvostrukim umjesto jednostrukih navodnika; bez navodnika bi ga YAML 1.1 čitači (Docker
 * Compose) pročitali kao oktalni broj.
 */
class RepoYamlFormatTest {

    private static String write(Object o) {
        return new String(RepoYaml.write(o), StandardCharsets.UTF_8);
    }

    private static <T> T read(String yaml, Class<T> type) {
        return RepoYaml.read(yaml.getBytes(StandardCharsets.UTF_8), type);
    }

    @Test
    void serviceSpecKeepsKeyOrderAndQuoting() {
        ServiceSpec s = read("""
                admins: [ana, "123"]
                backup:
                  verify: weekly
                  post: ["echo 'done' && echo \\"x\\"", "multi\\nline"]
                  pre:  ["docker compose exec -T app php occ maintenance:mode --on"]
                  keep: { monthly: 6, weekly: 4, daily: 7, local: 3 }
                  schedule: "0 3 * * *"
                  mode: app-stop
                hostPort: 18001
                expose: { port: 80, container: app }
                domain: cloud.apps.example.hr
                labels: { tim: office, "yes": "yes", "on": "off", zip: "0123", ver: "1.0", nul: "null", tilde: "~", colon: "a: b", hash: "x #y", empty: "", unicode: "čćžšđ", star: "*", lead: " sp", dash: "-x", date: "2026-12-26", bool: "true" }
                node: hel10
                name: nextcloud
                """, ServiceSpec.class);
        String expected = """
                name: nextcloud
                node: hel10
                labels:
                  tim: office
                  "yes": "yes"
                  "on": "off"
                  zip: "0123"
                  ver: 1.0
                  nul: "null"
                  tilde: "~"
                  colon: "a: b"
                  hash: "x #y"
                  empty: ""
                  unicode: čćžšđ
                  star: '*'
                  lead: ' sp'
                  dash: -x
                  date: 2026-12-26
                  bool: "true"
                domain: cloud.apps.example.hr
                expose:
                  container: app
                  port: 80
                hostPort: 18001
                backup:
                  mode: app-stop
                  schedule: 0 3 * * *
                  keep:
                    local: 3
                    daily: 7
                    weekly: 4
                    monthly: 6
                  verify: weekly
                  pre:
                  - docker compose exec -T app php occ maintenance:mode --on
                  post:
                  - echo 'done' && echo "x"
                  - |-
                    multi
                    line
                admins:
                - ana
                - 123
                """;
        assertEquals(expected, write(s));
        assertEquals(s, read(write(s), ServiceSpec.class));
    }

    @Test
    void clusterConfigWritesDefaultsInDeclarationOrder() {
        ClusterConfig c = read("""
                edgeNode: hel10
                dnsProvider: hetzner
                acmeEmail: admin@example.hr
                baseDomain: apps.example.hr
                name: demo
                """, ClusterConfig.class);
        assertEquals("""
                name: demo
                baseDomain: apps.example.hr
                acmeEmail: admin@example.hr
                dnsProvider: hetzner
                tlsMode: dns
                network: wireguard
                edgeNode: hel10
                basePath: /services
                allowServicesOnEdge: false
                defaultLanguage: hr
                wgSubnet: 10.10.0.0/24
                hostPortStart: 18000
                """, write(c));
    }

    @Test
    void nodeConfig() {
        assertEquals("""
                name: hel10
                address: 10.0.0.1
                sshPort: 0
                hostKey: SHA256:abc+/=
                """, write(read("hostKey: SHA256:abc+/=\naddress: 10.0.0.1\nname: hel10\n", NodeConfig.class)));
    }

    /** Stringovi koji izgledaju kao broj, bool ili null: navodnici kao s Jacksonom 2. */
    @Test
    void numberLikeStrings() {
        String[] values = {"123", "-5", "0", "00", "0123", "08", "0644", "007", "-0123", "+0123", "0x1F", "1_000",
            "1:20", "1.0", ".5", "1e3", ".inf", ".nan", "2026-12-26", "y", "N", "yes", "ON", "off", "true", "False",
            "null", "~", "", "1,000", "-", "@x", "*x", "|", ":x", "x:", "#x", "x#y"};
        Map<String, String> m = new LinkedHashMap<>();
        for (String v : values) m.put("k" + m.size(), v);
        assertEquals("""
                k0: 123
                k1: -5
                k2: 0
                k3: "00"
                k4: "0123"
                k5: "08"
                k6: "0644"
                k7: "007"
                k8: -0123
                k9: +0123
                k10: 0x1F
                k11: 1_000
                k12: 1:20
                k13: 1.0
                k14: .5
                k15: 1e3
                k16: .inf
                k17: .nan
                k18: 2026-12-26
                k19: "y"
                k20: "N"
                k21: "yes"
                k22: "ON"
                k23: "off"
                k24: "true"
                k25: "False"
                k26: "null"
                k27: "~"
                k28: ""
                k29: "1,000"
                k30: '-'
                k31: '@x'
                k32: '*x'
                k33: '|'
                k34: :x
                k35: "x:"
                k36: "#x"
                k37: x#y
                """, write(m));
    }

    /** Ključevi s vodećom nulom (npr. labela {@code 0644: x}) se također navode. */
    @Test
    void leadingZeroKeysAreQuoted() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("0644", "a");
        m.put("123", "b");
        String out = write(m);
        assertTrue(out.startsWith("\"0644\": a\n"), out);
        assertEquals(m, RepoYaml.read(out.getBytes(StandardCharsets.UTF_8), Map.class));
    }

    @Test
    void unknownKeyIsRejected() {
        assertThrows(tools.jackson.core.JacksonException.class,
                () -> read("name: hel10\naddress: 10.0.0.1\nhostKy: SHA256:x\n", NodeConfig.class));
        assertThrows(tools.jackson.core.JacksonException.class,
                () -> read("name: x\nnode: a\nadmns: [ana]\n", ServiceSpec.class));
    }
}
