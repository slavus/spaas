package net.slavus.spaas.compose;


import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

class ComposeValidatorTest {

    static final ClusterConfig CLUSTER = new ClusterConfig("c", "example.com", "a@example.com", "cloudflare",
            null, ClusterConfig.Network.WIREGUARD, "edge1", null, false, null, null, 0);
    static final NodeConfig EDGE = node("edge1", "10.10.0.1");
    static final NodeConfig REMOTE = node("remote1", "10.10.0.2");

    static NodeConfig node(String name, String wgIp) {
        return new NodeConfig(name, "1.2.3.4", 22, "root", "SHA256:x", wgIp, null, null, null, null);
    }

    static ServiceSpec spec(String domain, Integer hostPort) {
        return new ServiceSpec("n8n", "edge1", null, domain, new ServiceSpec.Expose("app", 5678), hostPort, null,
                null);
    }

    static final String VALID = """
            services:
              app:
                image: n8nio/n8n:1.70.0
                env_file: .env
                restart: unless-stopped
                volumes: ["./_data/app:/home/node/.n8n"]
                networks: [internal, edge]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1.0", memory: 512M}
              db:
                image: postgres:16.6
                env_file: .env
                restart: unless-stopped
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                networks: [internal]
                labels:
                  spaas.backup: postgres
                deploy:
                  resources:
                    limits: {cpus: "1.0", memory: 512M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    /** Kao {@link #VALID}, ali za ne-edge node: bez mreže edge (ta mreža na takvom nodeu ne postoji). */
    static final String REMOTE_VALID = VALID.replace("networks: [internal, edge]", "networks: [internal]")
            .replace("  edge:\n    external: true\n", "");

    static List<Violation> check(String yaml, ServiceSpec spec, NodeConfig node) {
        return ComposeValidator.validate(
                ComposeFile.parse(yaml.getBytes(StandardCharsets.UTF_8)), spec, CLUSTER, node);
    }

    static List<String> codes(String yaml) {
        return check(yaml, spec("n8n.example.com", null), EDGE).stream().map(Violation::code).toList();
    }

    @Test
    void validServicePassesAllRules() {
        assertTrue(check(VALID, spec("n8n.example.com", null), EDGE).isEmpty());
    }

    /** Nova instalacija: mreža gatewaya je spaas-network; stara mreža edge tada nije mreža gatewaya. */
    @Test
    void newClusterUsesSpaasNetwork() {
        ClusterConfig fresh = CLUSTER.withGatewayNetwork("spaas-network");
        String onNew = VALID.replace("networks: [internal, edge]", "networks: [internal, spaas-network]")
                .replace("  edge:\n    external: true\n", "  spaas-network:\n    external: true\n");
        assertTrue(ComposeValidator.validate(ComposeFile.parse(onNew.getBytes(StandardCharsets.UTF_8)),
                spec("n8n.example.com", null), fresh, EDGE).isEmpty());
        List<String> old = ComposeValidator.validate(ComposeFile.parse(VALID.getBytes(StandardCharsets.UTF_8)),
                spec("n8n.example.com", null), fresh, EDGE).stream().map(Violation::code).toList();
        assertEquals(List.of("EXPOSED_NOT_ON_EDGE"), old);
        List<Violation> internal = ComposeValidator.validate(ComposeFile.parse(onNew.replace(
                "postgresql/data\"]\n    networks: [internal]",
                "postgresql/data\"]\n    networks: [internal, spaas-network]")
                .getBytes(StandardCharsets.UTF_8)), spec("n8n.example.com", null), fresh, EDGE);
        assertEquals(List.of("EDGE_ON_NON_EXPOSED"), internal.stream().map(Violation::code).toList());
        assertTrue(internal.get(0).message().contains("spaas-network"), internal.get(0).message());
        // ni stara ni nova mreža gatewaya ne smije na radni server
        String remoteNew = onNew.replace("networks: [internal, spaas-network]", "networks: [internal, spaas-network]");
        assertTrue(ComposeValidator.validate(ComposeFile.parse(remoteNew.getBytes(StandardCharsets.UTF_8)),
                spec("n8n.example.com", 18001), fresh, REMOTE).stream()
                .anyMatch(v -> v.code().equals("EDGE_NETWORK_ON_REMOTE_NODE")));
    }

    @Test
    void volumeNotUnderData() {
        assertEquals(List.of("VOLUME_NOT_UNDER_DATA"), codes(VALID.replace("./_data/db:", "pgdata:")));
    }

    @Test
    void readOnlyTimezoneBindsAreAllowed() {
        String base = VALID.replace("./_data/db:", "/etc/localtime:");
        assertEquals(List.of("VOLUME_NOT_UNDER_DATA"), codes(base), "bez :ro nije dopušteno");
        String ro = VALID.replace("\"./_data/db:/var/lib/postgresql/data\"",
                "\"./_data/db:/var/lib/postgresql/data\", \"/etc/localtime:/etc/localtime:ro\","
                        + " \"/etc/timezone:/etc/timezone:ro\"");
        assertTrue(ro.contains("/etc/timezone"), "VALID se promijenio: " + ro);
        assertEquals(List.of(), codes(ro));
        assertEquals(List.of("VOLUME_NOT_UNDER_DATA"), codes(ro.replace("/etc/timezone:/etc/timezone:ro",
                "/etc/passwd:/etc/passwd:ro")));
    }

    @Test
    void publicPort() {
        String withPort = VALID.replace("  db:\n", "  db:\n    ports: [\"5432:5432\"]\n");
        assertEquals(List.of("PUBLIC_PORT"), codes(withPort));
    }

    @Test
    void missingInternalNetwork() {
        assertEquals(List.of("MISSING_INTERNAL_NETWORK"), codes(VALID.replace("networks: [internal]", "networks: [other]")));
    }

    @Test
    void edgeOnNonExposed() {
        assertEquals(List.of("EDGE_ON_NON_EXPOSED"), codes(VALID.replace("networks: [internal]", "networks: [internal, edge]")));
    }

    @Test
    void exposedNotOnEdge() {
        assertEquals(List.of("EXPOSED_NOT_ON_EDGE"), codes(VALID.replace("networks: [internal, edge]", "networks: [internal]")));
        assertTrue(check(VALID.replace("networks: [internal, edge]", "networks: [internal]"), spec(null, null),
                EDGE).isEmpty());
    }

    @Test
    void missingEnvFile() {
        assertEquals(List.of("MISSING_ENV_FILE"), codes(VALID.replaceFirst("(?m)^  db:\n    image: postgres:16.6\n    env_file: .env\n",
                "  db:\n    image: postgres:16.6\n")));
    }

    @Test
    void missingLimits() {
        assertEquals(List.of("MISSING_LIMITS"), codes(VALID.replaceFirst("(?s)(  db:.*?)    deploy:\n      resources:\n        limits: \\{[^}]*\\}\n",
                "$1")));
    }

    @Test
    void missingBackupLabel() {
        assertEquals(List.of("MISSING_BACKUP_LABEL"), codes(VALID.replace("spaas.backup: postgres", "other: x")));
    }

    @Test
    void missingSqlitePath() {
        assertEquals(List.of("MISSING_SQLITE_PATH"), codes(VALID.replace("spaas.backup: postgres", "spaas.backup: sqlite")));
        assertTrue(codes(VALID.replace("spaas.backup: postgres",
                "spaas.backup: sqlite\n      spaas.backup.sqlite: /data/db.sqlite")).isEmpty());
    }

    @Test
    void volumeWithDotDotSegmentIsRejected() {
        for (String bad : List.of("./_data/../../etc:", "./_data/..:", "./_data/x/../../y:", "./_data/./../z:")) {
            assertEquals(List.of("VOLUME_TRAVERSAL"), codes(VALID.replace("./_data/db:", bad)), bad);
        }
        // ".." unutar imena dijela putanje nije prelazak
        assertTrue(codes(VALID.replace("./_data/db:", "./_data/db..old:")).isEmpty());
    }

    @Test
    void yamlMergeKeyIsRejected() {
        String merged = """
                x-base: &base
                  restart: unless-stopped
                services:
                  app:
                    <<: *base
                    image: nginx:1
                """;
        List<String> codes = codes(merged);
        assertTrue(codes.contains("COMPOSE_MERGE_KEY"), codes.toString());
    }

    @Test
    void extendsAndIncludeAreRejected() {
        String ext = VALID.replace("  db:\n", "  db:\n    extends: {file: ../../x.yml, service: s}\n");
        assertEquals(List.of("COMPOSE_EXTENDS"), codes(ext));
        String inc = "include:\n  - ../../other/compose.yml\n" + VALID;
        assertEquals(List.of("COMPOSE_INCLUDE"), codes(inc));
    }

    @Test
    void restartPolicy() {
        assertEquals(List.of("RESTART_POLICY"), codes(VALID.replaceFirst("restart: unless-stopped", "restart: always")));
    }

    @Test
    void domainOutsideBaseIsWarningNotViolation() {
        for (String custom : List.of("n8n.other.org", "example.com", "www.drugi.hr")) {
            assertEquals(List.of(), domainCodes(custom), custom);
            List<Violation> w = ComposeValidator.warnings(spec(custom, null), CLUSTER);
            assertEquals(List.of("DOMAIN_OUTSIDE_BASE"), w.stream().map(Violation::code).toList(), custom);
            assertTrue(w.get(0).message().contains(custom) && w.get(0).message().contains("DNS"), w.toString());
        }
        assertEquals(List.of(), ComposeValidator.warnings(spec("n8n.example.com", null), CLUSTER));
        assertEquals(List.of(), ComposeValidator.warnings(spec("a.b.example.com", null), CLUSTER));
        assertEquals(List.of(), ComposeValidator.warnings(spec(null, null), CLUSTER));
    }

    @Test
    void domainLabelsFollowRfc1123() {
        String longLabel = "a".repeat(64);
        for (String bad : List.of(longLabel + ".example.com", "*.drugi.hr", "x.*.drugi.hr", "drugi.HR", "drugi.h",
                "a.b-.hr", ("a".repeat(60) + ".").repeat(5) + "hr")) {
            assertTrue(domainCodes(bad).contains("DOMAIN_INVALID"), bad + " " + domainCodes(bad));
        }
        assertEquals(List.of(), domainCodes("a".repeat(63) + ".drugi.hr"));
        assertEquals(List.of(), domainCodes("xn--rnik-xqa.hr"));
    }

    static List<String> domainCodes(String domain) {
        return check(VALID, spec(domain, null), EDGE).stream().map(Violation::code).toList();
    }

    @Test
    void domainMustBeValidHostname() {
        for (String bad : List.of("x.example.com\n}\nevil.example.com", "a b.example.com", "N8N.example.com",
                "-x.example.com", "x-.example.com", "x..example.com", "x_y.example.com", "x.example.com ",
                "*.example.com", "x.example.com{")) {
            assertTrue(domainCodes(bad).contains("DOMAIN_INVALID"), bad.replace("\n", "\\n") + " " + domainCodes(bad));
        }
        assertTrue(domainCodes("a-1.b2.example.com").isEmpty());
    }

    @Test
    void controllerDomainIsReserved() {
        assertEquals(List.of("DOMAIN_RESERVED"), domainCodes("spaas.example.com"));
    }

    @Test
    void exposeContainerMustExistAndPortBeInRange() {
        ServiceSpec missing = new ServiceSpec("n8n", "edge1", null, null, new ServiceSpec.Expose("nema", 80), null,
                null, null);
        assertEquals(List.of("EXPOSE_CONTAINER_MISSING"),
                check(VALID.replace("networks: [internal, edge]", "networks: [internal]"), missing, EDGE).stream()
                        .map(Violation::code).toList());
        for (int port : new int[] {0, -1, 65536}) {
            ServiceSpec s = new ServiceSpec("n8n", "edge1", null, "n8n.example.com", new ServiceSpec.Expose("app", port),
                    null, null, null);
            assertEquals(List.of("EXPOSE_PORT_INVALID"), check(VALID, s, EDGE).stream().map(Violation::code).toList(),
                    "port " + port);
        }
    }

    @Test
    void wireguardPortOnWgIpAllowedOnlyForExposedOnRemoteNode() {
        String exposedPort = REMOTE_VALID.replace("  app:\n", "  app:\n    ports: [\"10.10.0.2:18001:5678\"]\n");
        ServiceSpec s = spec("n8n.example.com", 18001);

        assertTrue(check(exposedPort, s, REMOTE).isEmpty());
        // na edge nodeu iznimka ne vrijedi (i izloženi kontejner s domenom mora biti na mreži edge)
        assertEquals(List.of("PUBLIC_PORT", "EXPOSED_NOT_ON_EDGE"),
                check(exposedPort, s, EDGE).stream().map(Violation::code).toList());
        // krivi zapis
        assertEquals(List.of("PUBLIC_PORT", "EXPOSED_NOT_PUBLISHED_ON_WG"),
                check(exposedPort.replace("10.10.0.2:18001:5678", "0.0.0.0:18001:5678"), s, REMOTE).stream()
                        .map(Violation::code).toList());
        // neizloženi kontejner nikad ne smije imati port
        String dbPort = exposedPort.replace("  db:\n", "  db:\n    ports: [\"10.10.0.2:18001:5678\"]\n");
        assertEquals(List.of("PUBLIC_PORT"), check(dbPort, s, REMOTE).stream().map(Violation::code).toList());
    }

    @Test
    void convertingAllowsOnlyOriginalPortsOnExposedContainer() {
        String withPorts = VALID.replace("  app:\n", "  app:\n    ports: [\"8080:5678\"]\n");
        ServiceSpec converting = new ServiceSpec("n8n", "edge1", null, "n8n.example.com",
                new ServiceSpec.Expose("app", 5678), null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/opt/n8n", "n8n",
                        List.of("compose.yml"), List.of("8080:5678")));

        assertTrue(check(withPorts, converting, EDGE).isEmpty());
        // port koji nije u originalPorts
        assertEquals(List.of("PUBLIC_PORT"), check(withPorts.replace("8080:5678", "9090:5678"), converting, EDGE)
                .stream().map(Violation::code).toList());
        // isti port na neizloženom kontejneru
        String dbPort = VALID.replace("  db:\n", "  db:\n    ports: [\"8080:5678\"]\n");
        assertEquals(List.of("PUBLIC_PORT"), check(dbPort, converting, EDGE).stream().map(Violation::code).toList());
        // nakon usklađivanja (managed) iznimka više ne vrijedi
        ServiceSpec managed = new ServiceSpec("n8n", "edge1", null, "n8n.example.com",
                new ServiceSpec.Expose("app", 5678), null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.MANAGED, "/opt/n8n", "n8n",
                        List.of("compose.yml"), List.of("8080:5678")));
        assertEquals(List.of("PUBLIC_PORT"), check(withPorts, managed, EDGE).stream().map(Violation::code).toList());
    }

    @Test
    void containerNameForbidden() {
        assertEquals(List.of("CONTAINER_NAME_FORBIDDEN"),
                codes(VALID.replace("  db:\n", "  db:\n    container_name: moj-db\n")));
    }

    @Test
    void replicasAboveOneForbidden() {
        String replicated = VALID.replace("    limits: {cpus: \"1.0\", memory: 512M}\n  db:",
                "    limits: {cpus: \"1.0\", memory: 512M}\n      replicas: 3\n  db:");
        assertEquals(List.of("REPLICAS_FORBIDDEN"), codes(replicated));
        assertTrue(codes(replicated.replace("replicas: 3", "replicas: 1")).isEmpty());
    }

    @Test
    void edgeNetworkMustBeExternal() {
        assertEquals(List.of("EDGE_NOT_EXTERNAL"), codes(VALID.replace("  edge:\n    external: true\n", "  edge: {}\n")));
        assertEquals(List.of("EDGE_NOT_EXTERNAL"),
                codes(VALID.replace("  edge:\n    external: true\n", "  edge:\n    driver: bridge\n")));
    }

    @Test
    void remoteNodeWithDomainMustPublishOnWgIpInsteadOfEdgeNetwork() {
        ServiceSpec s = spec("n8n.example.com", 18001);
        String published = REMOTE_VALID.replace("  app:\n", "  app:\n    ports: [\"10.10.0.2:18001:5678\"]\n");

        assertEquals(List.of(), check(published, s, REMOTE));
        // bez objave Caddy na edgeu nema kamo
        assertEquals(List.of("EXPOSED_NOT_PUBLISHED_ON_WG"),
                check(REMOTE_VALID, s, REMOTE).stream().map(Violation::code).toList());
        // mreža edge ne postoji na ne-edge nodeu
        assertEquals(List.of("EDGE_NETWORK_ON_REMOTE_NODE"),
                check(published.replace("networks: [internal]\n    labels:\n      spaas.backup: files",
                        "networks: [internal, edge]\n    labels:\n      spaas.backup: files")
                        + "  edge:\n    external: true\n", s, REMOTE).stream().map(Violation::code).toList());
    }

    @Test
    void remoteNodeWithoutDomainNeedsNoPublish() {
        ServiceSpec s = spec(null, null);
        assertEquals(List.of(), check(REMOTE_VALID, s, REMOTE));
    }

    static final ClusterConfig SWARM = new ClusterConfig("c", "example.com", "a@example.com", "cloudflare", null,
            ClusterConfig.Network.SWARM, "edge1", null, false, null, null, 0);

    static List<String> swarmCodes(String yaml, ServiceSpec spec, NodeConfig node) {
        return ComposeValidator.validate(ComposeFile.parse(yaml.getBytes(StandardCharsets.UTF_8)), spec, SWARM, node)
                .stream().map(Violation::code).toList();
    }

    /** Ne-edge node u Swarm načinu: izloženi kontejner na overlayu, kao i u WG načinu bez mreže edge. */
    static final String SWARM_REMOTE = REMOTE_VALID
            .replace("networks: [internal]\n    labels:\n      spaas.backup: files",
                    "networks: [internal, spaas-overlay]\n    labels:\n      spaas.backup: files")
            + "  spaas-overlay:\n    external: true\n";

    @Test
    void swarmRemoteNeedsOverlay() {
        ServiceSpec s = spec("n8n.example.com", 18001);
        assertTrue(ComposeValidator.isRemoteSwarm(SWARM, REMOTE));
        assertFalse(ComposeValidator.isRemoteSwarm(SWARM, EDGE));
        assertFalse(ComposeValidator.isRemoteSwarm(CLUSTER, REMOTE));

        assertEquals(List.of(), swarmCodes(SWARM_REMOTE, s, REMOTE));
        assertEquals(List.of("EXPOSED_NOT_ON_OVERLAY"), swarmCodes(REMOTE_VALID, s, REMOTE));
        // mreža edge ni u Swarm načinu ne postoji na ne-edge nodeu
        assertEquals(List.of("EDGE_NETWORK_ON_REMOTE_NODE", "EXPOSED_NOT_ON_OVERLAY"), swarmCodes(VALID, s, REMOTE));
        // servis bez domene ne treba overlay
        assertEquals(List.of(), swarmCodes(REMOTE_VALID, spec(null, null), REMOTE));
        // na edgeu vrijedi mreža edge, overlay nije potreban
        assertEquals(List.of(), swarmCodes(VALID, s, EDGE));
    }

    @Test
    void swarmAllowsOwnWgPublishOnly() {
        ServiceSpec s = spec("n8n.example.com", 18001);
        String own = SWARM_REMOTE.replace("  app:\n", "  app:\n    ports: [\"10.10.0.2:18001:5678\"]\n");
        assertEquals(List.of(), swarmCodes(own, s, REMOTE));
        assertEquals(List.of("PUBLIC_PORT"), swarmCodes(SWARM_REMOTE.replace("  app:\n",
                "  app:\n    ports: [\"10.10.0.2:18002:5678\"]\n"), s, REMOTE));
        assertEquals(List.of("PUBLIC_PORT"), swarmCodes(SWARM_REMOTE.replace("  app:\n",
                "  app:\n    ports: [\"8080:5678\"]\n"), s, REMOTE));
        // overlay samo na izloženom kontejneru ne-edge noda u Swarm načinu
        assertEquals(List.of("OVERLAY_NOT_ALLOWED"), swarmCodes(SWARM_REMOTE.replace(
                "networks: [internal]\n    labels:\n      spaas.backup: postgres",
                "networks: [internal, spaas-overlay]\n    labels:\n      spaas.backup: postgres"), s, REMOTE));
        String published = SWARM_REMOTE.replace("  app:\n", "  app:\n    ports: [\"10.10.0.2:18001:5678\"]\n");
        assertEquals(List.of("OVERLAY_NOT_ALLOWED"), check(published, s, REMOTE).stream().map(Violation::code)
                .toList());
    }
}
