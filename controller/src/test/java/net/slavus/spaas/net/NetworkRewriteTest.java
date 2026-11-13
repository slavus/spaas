package net.slavus.spaas.net;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.testsupport.MemGit;
import org.junit.jupiter.api.Test;

class NetworkRewriteTest {

    static final String CLUSTER = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            edgeNode: edge
            allowServicesOnEdge: true
            """;

    /** Compose kakav ChangeService generira za ne-edge node (Jackson, objava na wg IP-u). */
    static final String SOURCE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/web:/usr/share/nginx/html"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
              db:
                image: postgres:16
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                labels:
                  spaas.backup: postgres
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
            """;

    static final String GENERATED = new String(ComposeFile.parse(bytes(SOURCE))
            .publishOnWg("web", "10.10.0.2", 18000, 80).toYaml(), StandardCharsets.UTF_8);

    /** Ručno pisan compose (komentari, popisi u jednom retku). */
    static final String MANUAL = """
            # ručno: blog
            services:
              web:
                image: ghost:5 # verzija se diže ručno
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]   # samo interna mreža
                ports: ["10.10.0.2:18001:2368"]
                volumes: ["./_data/web:/var/lib/ghost/content"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}

            # mreže
            networks:
              internal: {} # bridge
            """;

    static final String ON_EDGE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    static MemGit repo() {
        return new MemGit()
                .put("cluster.yml", CLUSTER)
                .put("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n")
                .put("nodes/n2.yml", "name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n")
                .put("services/app/app.yml", "name: app\nnode: n2\ndomain: app.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\nhostPort: 18000\n")
                .put("services/app/compose.yml", GENERATED)
                .put("services/blog/app.yml", "name: blog\nnode: n2\ndomain: blog.test.local\nexpose:\n"
                        + "  container: web\n  port: 2368\nhostPort: 18001\n")
                .put("services/blog/compose.yml", MANUAL)
                .put("services/interni/app.yml", "name: interni\nnode: n2\n")
                .put("services/interni/compose.yml", SOURCE)
                .put("services/rub/app.yml", "name: rub\nnode: edge\ndomain: rub.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\n")
                .put("services/rub/compose.yml", ON_EDGE)
                .put("services/legacy/app.yml", "name: legacy\nnode: n2\ndomain: legacy.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\nadoption:\n  state: unmanaged\n  sourceDir: /opt/legacy\n"
                        + "  project: legacy\n")
                .put("services/legacy/compose.yml", GENERATED)
                .put("services/conv/app.yml", "name: conv\nnode: n2\ndomain: conv.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\nhostPort: 18002\nadoption:\n  state: converting\n"
                        + "  sourceDir: /opt/conv\n  project: conv-old\n  composeFiles: [compose.yml]\n")
                .put("services/conv/compose.yml", GENERATED);
    }

    static ClusterState state() {
        return ClusterState.load(repo());
    }

    static Map<String, byte[]> composes(ClusterState s) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (String svc : s.services().keySet()) out.put(svc, s.compose(svc));
        return out;
    }

    @Test
    void toSwarmAddsOverlayKeepsWgPublish() {
        ClusterState s = state();
        Map<String, byte[]> out = NetworkRewrite.rewrite(s, composes(s), Network.SWARM);

        assertEquals(Set.of("services/app/compose.yml", "services/blog/compose.yml"), out.keySet());
        ComposeFile app = ComposeFile.parse(out.get("services/app/compose.yml"));
        assertEquals(List.of("internal", "spaas-overlay"), app.networks("web"));
        assertEquals(List.of("10.10.0.2:18000:80"), app.ports("web"));
        assertEquals(List.of("internal"), app.networks("db"));
        assertEquals(Map.of("external", true), app.definitions("networks").get("spaas-overlay"));
    }

    @Test
    void toWireguardRemovesOverlay() {
        ClusterState s = state();
        Map<String, byte[]> swarm = new LinkedHashMap<>(composes(s));
        NetworkRewrite.rewrite(s, composes(s), Network.SWARM)
                .forEach((path, b) -> swarm.put(path.split("/")[1], b));

        Map<String, byte[]> out = NetworkRewrite.rewrite(s, swarm, Network.WIREGUARD);

        assertEquals(Set.of("services/app/compose.yml", "services/blog/compose.yml"), out.keySet());
        ComposeFile app = ComposeFile.parse(out.get("services/app/compose.yml"));
        assertEquals(List.of("internal"), app.networks("web"));
        assertEquals(List.of("10.10.0.2:18000:80"), app.ports("web"));
        assertFalse(app.definitions("networks").containsKey("spaas-overlay"));
        // compose bez overlaya se ne mijenja
        assertTrue(NetworkRewrite.rewrite(s, composes(s), Network.WIREGUARD).isEmpty());
    }

    @Test
    void edgeServicesUntouched() {
        ClusterState s = state();
        assertFalse(NetworkRewrite.rewrite(s, composes(s), Network.SWARM).containsKey("services/rub/compose.yml"));
        Map<String, byte[]> withOverlay = new LinkedHashMap<>(composes(s));
        withOverlay.put("rub", bytes(ON_EDGE.replace("networks: [internal, edge]",
                "networks: [internal, edge, spaas-overlay]")));
        assertFalse(NetworkRewrite.rewrite(s, withOverlay, Network.WIREGUARD)
                .containsKey("services/rub/compose.yml"));
    }

    @Test
    void unmanagedAndConvertingUntouched() {
        ClusterState s = state();
        Map<String, byte[]> out = NetworkRewrite.rewrite(s, composes(s), Network.SWARM);
        assertFalse(out.containsKey("services/legacy/compose.yml"));
        assertFalse(out.containsKey("services/conv/compose.yml"));
        // servis bez domene nema što objaviti preko overlaya
        assertFalse(out.containsKey("services/interni/compose.yml"));
    }

    @Test
    void roundTripIsByteIdentical() {
        ClusterState s = state();
        byte[] there = NetworkRewrite.rewrite(s, composes(s), Network.SWARM).get("services/app/compose.yml");
        Map<String, byte[]> swarm = new LinkedHashMap<>(composes(s));
        swarm.put("app", there);

        byte[] back = NetworkRewrite.rewrite(s, swarm, Network.WIREGUARD).get("services/app/compose.yml");

        assertEquals(GENERATED, str(back));
    }

    @Test
    void manualComposeCommentsKept() {
        ClusterState s = state();
        String there = str(NetworkRewrite.rewrite(s, composes(s), Network.SWARM).get("services/blog/compose.yml"));
        assertTrue(there.contains("# ručno: blog\n"), there);
        assertTrue(there.contains("image: ghost:5 # verzija se diže ručno\n"), there);
        assertTrue(there.contains("networks: [internal, spaas-overlay]   # samo interna mreža\n"), there);
        assertTrue(there.contains("internal: {} # bridge\n"), there);
        assertTrue(there.contains("ports: [\"10.10.0.2:18001:2368\"]\n"), there);

        Map<String, byte[]> swarm = new LinkedHashMap<>(composes(s));
        swarm.put("blog", bytes(there));
        assertEquals(MANUAL, str(NetworkRewrite.rewrite(s, swarm, Network.WIREGUARD)
                .get("services/blog/compose.yml")));
    }
}
