package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.compose.ComposeFile;
import org.junit.jupiter.api.Test;

class VerifyIsolationTest {

    static final String COMPOSE = RestoreServiceTest.COMPOSE;

    private static List<String> problems(String yaml) {
        return VerifyIsolation.problems(ComposeFile.parse(yaml.getBytes(StandardCharsets.UTF_8)).isolatedCopy());
    }

    private static String onDb(String line) {
        return COMPOSE.replace("image: postgres:16", "image: postgres:16\n    " + line);
    }

    @Test
    void composeThatCannotBeIsolatedIsRefused() {
        Map<String, String> bad = new LinkedHashMap<>();
        bad.put("named volume", COMPOSE.replace("\"./_data/db:/var/lib/postgresql/data\"", "\"pgdata:/var/lib/x\""));
        bad.put("absolute bind", COMPOSE.replace("./_data/web:", "/srv/shared:"));
        bad.put("long volume syntax", COMPOSE.replace("volumes: [\"./_data/web:/usr/share/nginx/html\"]",
                "volumes: [{type: bind, source: /srv, target: /x}]"));
        bad.put("external network", COMPOSE.replace("  internal: {}", "  internal:\n    external: true"));
        bad.put("named network", COMPOSE.replace("  internal: {}", "  internal:\n    name: prod_internal"));
        bad.put("external volume", COMPOSE + "volumes:\n  v:\n    external: true\n");
        bad.put("secret file outside", COMPOSE + "secrets:\n  s:\n    file: /etc/shadow\n");
        bad.put("host network", onDb("network_mode: host"));
        bad.put("container network", onDb("network_mode: \"container:alfa-db-1\""));
        bad.put("volumes_from", onDb("volumes_from: [x]"));
        bad.put("env_file outside", COMPOSE.replace("env_file: [.env]\n    networks: [internal]",
                "env_file: [.env, /etc/prod.env]\n    networks: [internal]"));
        bad.put("include", "include: [other.yml]\n" + COMPOSE);
        bad.put("extends string", onDb("extends: base"));
        bad.put("extends map", onDb("extends: {file: ../alfa/compose.yml, service: db}"));
        bad.put("pid host", onDb("pid: host"));
        bad.put("ipc host", onDb("ipc: host"));
        bad.put("ipc container", onDb("ipc: \"container:x\""));
        bad.put("uts host", onDb("uts: host"));
        bad.put("userns host", onDb("userns_mode: host"));
        bad.put("privileged", onDb("privileged: true"));
        bad.put("devices", onDb("devices: [\"/dev/sda:/dev/sda\"]"));
        for (var e : bad.entrySet()) {
            assertFalse(problems(e.getValue()).isEmpty(), e.getKey());
        }
    }

    @Test
    void ordinaryServiceComposeIsAccepted() {
        assertEquals(List.of(), problems(COMPOSE));
        assertEquals(List.of(), problems(COMPOSE.replace("volumes: [\"./_data/web:/usr/share/nginx/html\"]",
                "volumes: [\"./_data/web:/usr/share/nginx/html\", \"/etc/localtime:/etc/localtime:ro\"]")));
        assertEquals(List.of(), problems(onDb("privileged: false")));
        assertEquals(List.of(), problems(onDb("cap_add: [SYS_PTRACE]")));
        // edge (external) miče isolatedCopy, pa nije problem
        assertTrue(COMPOSE.contains("external: true"));
    }
}
