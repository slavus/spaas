package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RepoYamlTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void readsAppYmlFromSpec() {
        String yaml = """
                name: nextcloud
                node: hel10
                labels: { tim: office }
                domain: cloud.apps.example.hr
                expose: { container: app, port: 80 }
                backup:
                  mode: app-stop
                  schedule: "0 3 * * *"
                  keep: { local: 3, daily: 7, weekly: 4, monthly: 6 }
                  verify: weekly
                  pre:  ["docker compose exec -T app php occ maintenance:mode --on"]
                  post: ["docker compose exec -T app php occ maintenance:mode --off"]
                admins: [ana]
                """;
        ServiceSpec s = RepoYaml.read(b(yaml), ServiceSpec.class);
        assertEquals("nextcloud", s.name());
        assertEquals("app", s.expose().container());
        assertEquals(80, s.expose().port());
        assertEquals(3, s.backup().keep().local());
        assertEquals(1, s.backup().pre().size());
        assertEquals("office", s.labels().get("tim"));
        assertNull(s.hostPort());
        assertEquals(s, RepoYaml.read(RepoYaml.write(s), ServiceSpec.class));
    }

    @Test
    void readsAdoptionBlock() {
        String yaml = """
                name: demo
                node: edge
                adoption:
                  state: unmanaged
                  sourceDir: /apps/demo
                  project: demo
                  composeFiles: [compose.yml, compose.override.yml]
                  originalPorts: ["8080:80"]
                """;
        ServiceSpec s = RepoYaml.read(b(yaml), ServiceSpec.class);
        ServiceSpec.Adoption a = s.adoption();
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, a.state());
        assertEquals("/apps/demo", a.sourceDir());
        assertEquals("demo", a.project());
        assertEquals(java.util.List.of("compose.yml", "compose.override.yml"), a.composeFiles());
        assertEquals(java.util.List.of("8080:80"), a.originalPorts());
        assertFalse(s.isManaged());
        String out = new String(RepoYaml.write(s), StandardCharsets.UTF_8);
        assertTrue(out.contains("state: unmanaged"), out);
        assertFalse(out.contains("managed: "), out);
        assertEquals(s, RepoYaml.read(out.getBytes(StandardCharsets.UTF_8), ServiceSpec.class));

        assertTrue(RepoYaml.read(b("name: x\nnode: edge\n"), ServiceSpec.class).isManaged());
        assertTrue(RepoYaml.read(b("name: x\nadoption: {state: managed}\n"), ServiceSpec.class).isManaged());
        assertFalse(RepoYaml.read(b("name: x\nadoption: {state: converting}\n"), ServiceSpec.class).isManaged());
        assertEquals("services/demo/source/compose.yml", RepoPaths.adoptedFile("demo", "compose.yml"));
        assertEquals("services/demo/source/.env.age", RepoPaths.adoptedEnvAge("demo"));
    }

    @Test
    void roundTripsClusterConfigWithDefaults() {
        ClusterConfig c = RepoYaml.read(b("""
                name: demo
                baseDomain: apps.example.hr
                acmeEmail: admin@example.hr
                dnsProvider: hetzner
                edgeNode: hel10
                """), ClusterConfig.class);
        assertEquals("/services", c.basePath());
        assertEquals(ClusterConfig.TlsMode.DNS, c.tlsMode());
        assertEquals(ClusterConfig.Network.WIREGUARD, c.network());
        assertEquals("10.10.0.0/24", c.wgSubnet());
        assertEquals(18000, c.hostPortStart());
        assertEquals("hr", c.defaultLanguage());
        assertFalse(c.allowServicesOnEdge());

        byte[] out = RepoYaml.write(c);
        String text = new String(out, StandardCharsets.UTF_8);
        assertTrue(text.contains("network: wireguard"), text);
        assertTrue(text.contains("tlsMode: dns"), text);
        assertEquals(c, RepoYaml.read(out, ClusterConfig.class));

        ClusterConfig explicit = RepoYaml.read(b("name: x\ntlsMode: internal\nnetwork: swarm\n"), ClusterConfig.class);
        assertEquals(ClusterConfig.TlsMode.INTERNAL, explicit.tlsMode());
        assertEquals(ClusterConfig.Network.SWARM, explicit.network());
    }

    @Test
    void readsNodeConfig() {
        NodeConfig n = RepoYaml.read(b("""
                name: hel10
                address: 10.0.0.5
                sshPort: 2222
                sshUser: root
                hostKey: "SHA256:abc"
                wgIp: 10.10.0.2
                labels: { zona: eu }
                profiles: [docker]
                mode: ssh
                basePath: /srv
                """), NodeConfig.class);
        assertEquals(NodeConfig.Mode.SSH, n.mode());
        assertEquals(2222, n.sshPort());
        assertEquals(n, RepoYaml.read(RepoYaml.write(n), NodeConfig.class));
        assertTrue(new String(RepoYaml.write(n), StandardCharsets.UTF_8).contains("mode: ssh"));
    }

    @Test
    void rejectsInvalidServiceNames() {
        for (String bad : new String[] {"../etc", "Nextcloud", "a", "ima razmak"}) {
            assertThrows(IllegalArgumentException.class, () -> ServiceName.validate(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> ServiceName.validate(null));
        assertDoesNotThrow(() -> ServiceName.validate("n8n"));
        assertDoesNotThrow(() -> ServiceName.validate("uptime-kuma"));
    }

    @Test
    void pathsFollowRepoLayout() {
        assertEquals("cluster.yml", RepoPaths.clusterYml());
        assertEquals("nodes/hel10.yml", RepoPaths.nodeYml("hel10"));
        assertEquals("services/n8n", RepoPaths.serviceDir("n8n"));
        assertEquals("services/n8n/compose.yml", RepoPaths.composeYml("n8n"));
        assertEquals("services/n8n/app.yml", RepoPaths.appYml("n8n"));
        assertEquals("services/n8n/.env.age", RepoPaths.envAge("n8n"));
        assertEquals("caddy/Caddyfile", RepoPaths.caddyfile());
        assertThrows(IllegalArgumentException.class, () -> RepoPaths.serviceDir("../x"));
        assertThrows(IllegalArgumentException.class, () -> RepoPaths.nodeYml("../x"));
    }
}
