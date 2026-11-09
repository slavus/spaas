package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Fixtureji u {@code resources/discovery/docker27|docker29} su stvarni izlazi Dockera 27 odnosno 29. */
class NodeDiscoveryTest {

    private static final List<String> WHITELIST = List.of(
            "cat /etc/os-release",
            "docker version --format '{{json .}}'",
            "docker compose ls --all --format json",
            "docker ps -a --no-trunc --format '{{json .}}'",
            "docker inspect ",
            "docker volume ls --format '{{json .}}'",
            "df -B1 --output=target,avail,size /",
            "sshd -T 2>/dev/null | grep -Ei '^(passwordauthentication|permitrootlogin|port) '",
            "cat ~/.ssh/authorized_keys 2>/dev/null | wc -l",
            "ufw status 2>/dev/null; firewall-cmd --state 2>/dev/null; nft list ruleset 2>/dev/null | head -c 20000");

    private static final String OS_RELEASE = "NAME=\"Ubuntu\"\nPRETTY_NAME=\"Ubuntu 24.04.1 LTS\"\nID=ubuntu\n";
    private static final String SSHD_HARDENED = "port 22\npermitrootlogin without-password\npasswordauthentication no\n";
    private static final String DF_OK = "Mounted on        Avail          1B-blocks\n/           50000000000       100000000000\n";

    private static String fixture(String dir, String name) {
        try (var in = NodeDiscoveryTest.class.getResourceAsStream("/discovery/" + (dir.isEmpty() ? "" : dir + "/") + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ExecResult ok(String out) {
        return new ExecResult(0, out, "");
    }

    /** Executor koji servira fixturee jedne verzije Dockera i uredan (hardened) host. */
    private static RecordingExecutor node(String dir) {
        return withFixtures(new RecordingExecutor(), dir);
    }

    @ParameterizedTest
    @ValueSource(strings = {"docker27", "docker29"})
    void parsesComposeProjectsWithMultipleConfigFiles(String dir) {
        DiscoveryReport r = NodeDiscovery.discover(node(dir));

        assertEquals(1, r.projects().size(), r.toString());
        ComposeProjectInfo demo = r.projects().get(0);
        assertEquals("demo", demo.name());
        String base = dir.equals("docker27") ? "/apps/demo" : "/srv/demo";
        assertEquals(List.of(base + "/compose.yml", base + "/compose.override.yml"), demo.configFiles());
        assertEquals(base, demo.workingDir());
        assertEquals(1, demo.containers().size());
        ContainerInfo web = demo.containers().get(0);
        assertEquals("demo-web-1", web.name());
        assertEquals("web", web.service());
        assertEquals("alpine", web.image());
        assertEquals("running", web.state());
        assertEquals(64, web.id().length());
        assertEquals(List.of("demo_default"), web.networks());
        assertTrue(web.mounts().contains("volume:demo_data:/data"), web.mounts().toString());
        assertTrue(web.ports().contains("0.0.0.0:8080->80/tcp"), web.ports().toString());
        assertTrue(r.volumes().contains("demo_data"), r.volumes().toString());
        assertEquals(dir.equals("docker27") ? "27.5.1" : "29.7.2-ce", r.dockerVersion());
        assertEquals("Ubuntu 24.04.1 LTS", r.os());
    }

    @ParameterizedTest
    @ValueSource(strings = {"docker27", "docker29"})
    void standaloneContainersListedSeparately(String dir) {
        DiscoveryReport r = NodeDiscovery.discover(node(dir));

        assertTrue(r.standalone().stream().anyMatch(c -> c.name().equals("solo")), r.standalone().toString());
        assertFalse(r.standalone().stream().anyMatch(c -> c.name().equals("demo-web-1")));
        ContainerInfo solo = r.standalone().stream().filter(c -> c.name().equals("solo")).findFirst().orElseThrow();
        assertEquals("alpine", solo.image());
        assertNull(solo.service());
        assertTrue(r.risks().stream().anyMatch(x ->
                x.level().equals("info") && x.message().matches("\\d+ samostaln\\w+ kontejner\\w* nije u compose projektu.*")),
                r.risks().toString());
    }

    @Test
    void detectsCaddyProxyAndConfigPath() {
        DiscoveryReport r = NodeDiscovery.discover(node("docker29"));

        assertEquals(1, r.proxies().size(), r.proxies().toString());
        ProxyInfo caddy = r.proxies().get(0);
        assertEquals("fxcaddy", caddy.container());
        assertNull(caddy.project());
        assertEquals("caddy:2", caddy.image());
        assertEquals("/srv/caddy/Caddyfile", caddy.configHostPath());
        assertTrue(caddy.networks().contains("bridge"), caddy.networks().toString());
    }

    @Test
    void proxyImagePatterns() {
        for (String img : List.of("caddy:2", "lucaslorentz/caddy-docker-proxy:2.9", "traefik:v3.1", "nginx:1.27",
                "nginxproxy/nginx-proxy:1.6", "jwilder/nginx-proxy")) {
            assertTrue(NodeDiscovery.isProxyImage(img), img);
        }
        for (String img : List.of("alpine", "traefik/whoami", "postgres:16", "caddy-user/app:1")) {
            assertFalse(NodeDiscovery.isProxyImage(img), img);
        }
    }

    @Test
    void oneFailingCommandBecomesWarningNotFailure() {
        RecordingExecutor failing = new RecordingExecutor()
                .when("docker volume ls", new ExecResult(1, "", "permission denied"))
                .when("sshd -T", new ExecResult(255, "", "boom"));
        withFixtures(failing, "docker29");

        DiscoveryReport r = NodeDiscovery.discover(failing);

        assertTrue(r.volumes().isEmpty());
        assertTrue(r.sshd().isEmpty());
        assertEquals(1, r.projects().size());
        assertEquals(2, r.warnings().size(), r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("docker volume ls")), r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("sshd")), r.warnings().toString());
        assertEquals(1, failing.commands().stream().filter(c -> c.startsWith("docker inspect")).count());
    }

    @Test
    void thrownExceptionBecomesWarning() {
        RecordingExecutor failing = new RecordingExecutor()
                .when(c -> c.startsWith("docker ps"), () -> {
                    throw new IllegalStateException("veza prekinuta");
                });

        DiscoveryReport r = NodeDiscovery.discover(failing);

        assertTrue(r.standalone().isEmpty());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("veza prekinuta")), r.warnings().toString());
    }

    @Test
    void inspectIsBatchedBy50() {
        String ps = IntStream.range(0, 120)
                .mapToObj(i -> "{\"ID\":\"%064x\",\"Names\":\"c%d\"}".formatted(i, i))
                .collect(Collectors.joining("\n"));
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker ps -a", ok(ps))
                .when("docker inspect", ok("[]"));

        NodeDiscovery.discover(ex);

        List<String> inspects = ex.commands().stream().filter(c -> c.startsWith("docker inspect")).toList();
        assertEquals(3, inspects.size());
        assertEquals(50, inspects.get(0).substring("docker inspect ".length()).split(" ").length);
        assertEquals(50, inspects.get(1).substring("docker inspect ".length()).split(" ").length);
        assertEquals(20, inspects.get(2).substring("docker inspect ".length()).split(" ").length);
    }

    @Test
    void inspectIdsAreShellEscaped() {
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker ps -a", ok("{\"ID\":\"a b;rm -rf /\",\"Names\":\"x\"}"))
                .when("docker inspect", ok("[]"));

        NodeDiscovery.discover(ex);

        assertTrue(ex.commands().contains("docker inspect 'a b;rm -rf /'"), ex.commands().toString());
    }

    @Test
    void risksPublishedPortAndPasswordAuth() {
        RecordingExecutor weak = new RecordingExecutor()
                .when("sshd -T", ok("port 22\npermitrootlogin yes\npasswordauthentication yes\n"))
                .when("ufw status", ok("Status: inactive\n"))
                .when("df -B1", ok("Mounted on Avail 1B-blocks\n/ 5000000000 100000000000\n"));
        withFixtures(weak, "docker29");

        DiscoveryReport r = NodeDiscovery.discover(weak);

        assertTrue(r.risks().contains(new Risk("danger", "Port 8080 je objavljen na svim adresama.")), r.risks().toString());
        assertTrue(r.risks().contains(new Risk("danger", "Port 80 je objavljen na svim adresama.")), r.risks().toString());
        assertTrue(r.risks().contains(new Risk("warn", "Prijava lozinkom je uključena.")), r.risks().toString());
        assertTrue(r.risks().contains(new Risk("warn", "Vatrozid nije aktivan.")), r.risks().toString());
        assertTrue(r.risks().contains(new Risk("warn", "Manje od 10% slobodnog diska.")), r.risks().toString());
        assertEquals("none", r.firewall());
        assertEquals(5_000_000_000L, r.diskFreeBytes());
        assertEquals("yes", r.sshd().get("passwordauthentication"));
    }

    @Test
    void hardenedHostHasNoHostRisks() {
        DiscoveryReport r = NodeDiscovery.discover(node("docker27"));

        assertFalse(r.risks().stream().anyMatch(x -> x.level().equals("warn")), r.risks().toString());
        assertEquals("ufw", r.firewall());
        assertEquals(50_000_000_000L, r.diskFreeBytes());
        assertEquals(2, r.authorizedKeys());
        assertEquals("no", r.sshd().get("passwordauthentication"));
        assertEquals("22", r.sshd().get("port"));
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
    }

    @Test
    void loopbackPortIsNotARisk() {
        String inspect = """
                [{"Id":"abc","Name":"/db","Config":{"Image":"postgres:16","Labels":{}},
                  "State":{"Status":"running"},"Mounts":[],
                  "NetworkSettings":{"Networks":{"bridge":{}},"Ports":{"5432/tcp":[{"HostIp":"127.0.0.1","HostPort":"5432"}]}},
                  "HostConfig":{"PortBindings":{}}, "NovoPolje": 1}]
                """;
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker ps -a", ok("{\"ID\":\"abc\"}"))
                .when("docker inspect", ok(inspect));

        DiscoveryReport r = NodeDiscovery.discover(ex);

        assertEquals(List.of("127.0.0.1:5432->5432/tcp"), r.standalone().get(0).ports());
        assertFalse(r.risks().stream().anyMatch(x -> x.level().equals("danger")), r.risks().toString());
    }

    @Test
    void dockerOnlyNftablesRulesetIsNotAFirewall() {
        RecordingExecutor ex = new RecordingExecutor().when("ufw status", ok(fixture("", "nft-docker-only.txt")));
        withFixtures(ex, "docker29");

        DiscoveryReport r = NodeDiscovery.discover(ex);

        assertEquals("none", r.firewall());
        assertTrue(r.risks().contains(new Risk("warn", "Vatrozid nije aktivan.")), r.risks().toString());
    }

    @Test
    void nftablesInputChainWithPolicyDropIsAFirewall() {
        String nft = fixture("", "nft-docker-only.txt") + """
                table inet filter {
                	chain input {
                		type filter hook input priority filter; policy drop;
                		ct state established,related accept
                		tcp dport 22 accept
                	}
                }
                """;
        RecordingExecutor ex = new RecordingExecutor().when("ufw status", ok(nft));
        withFixtures(ex, "docker29");

        DiscoveryReport r = NodeDiscovery.discover(ex);

        assertEquals("nftables", r.firewall());
        assertFalse(r.risks().contains(new Risk("warn", "Vatrozid nije aktivan.")), r.risks().toString());
    }

    @Test
    void nftablesInputChainWithDropRuleIsAFirewall() {
        String nft = "table inet f {\n\tchain in {\n\t\ttype filter hook input priority 0; policy accept;\n"
                + "\t\ttcp dport 23 drop\n\t}\n}\n";
        RecordingExecutor ex = new RecordingExecutor().when("ufw status", ok(nft));
        withFixtures(ex, "docker29");

        assertEquals("nftables", NodeDiscovery.discover(ex).firewall());
    }

    @Test
    void partialInspectFailureKeepsParsedContainersAndNamesMissingIds() {
        String ps = "{\"ID\":\"aaa\"}\n{\"ID\":\"bbb\"}";
        String inspect = "[{\"Id\":\"aaa\",\"Name\":\"/one\",\"Config\":{\"Image\":\"alpine\",\"Labels\":{}},"
                + "\"State\":{\"Status\":\"running\"},\"Mounts\":[],\"NetworkSettings\":{\"Networks\":{}},"
                + "\"HostConfig\":{}}]";
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker ps -a", ok(ps))
                .when("docker inspect", new ExecResult(1, inspect, "Error: No such object: bbb"));

        DiscoveryReport r = NodeDiscovery.discover(ex);

        assertEquals(1, r.standalone().size());
        assertEquals("one", r.standalone().get(0).name());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("bbb") && !w.contains("aaa,")), r.warnings().toString());
    }

    @Test
    void onlyWhitelistedCommandsRun() {
        RecordingExecutor ex = node("docker29");

        NodeDiscovery.discover(ex);

        assertFalse(ex.commands().isEmpty());
        for (String c : ex.commands()) {
            assertTrue(WHITELIST.stream().anyMatch(c::startsWith), "naredba izvan popisa: " + c);
        }
        assertTrue(ex.writes().isEmpty());
        // svaka naredba s popisa je stvarno pokrenuta
        for (String w : WHITELIST) {
            assertTrue(ex.commands().stream().anyMatch(c -> c.startsWith(w)), "nije pokrenuto: " + w);
        }
    }

    /** Jedan kontejner u compose projektu {@code project} s radnim direktorijem {@code dir}. */
    private static String container(String id, String project, String dir) {
        return "{\"Id\":\"" + id + "\",\"Name\":\"/" + project + "-app-1\",\"Config\":{\"Image\":\"alpine\","
                + "\"Labels\":{\"com.docker.compose.project\":\"" + project + "\","
                + "\"com.docker.compose.service\":\"app\",\"com.docker.compose.project.working_dir\":\"" + dir
                + "\",\"com.docker.compose.project.config_files\":\"" + dir + "/compose.yml\"}},"
                + "\"State\":{\"Status\":\"running\"},\"Mounts\":[],\"NetworkSettings\":{\"Networks\":{}},"
                + "\"HostConfig\":{}}";
    }

    private static List<String> projectNames(DiscoveryReport r) {
        return r.projects().stream().map(ComposeProjectInfo::name).toList();
    }

    private static RecordingExecutor withProjects(String... containers) {
        StringBuilder ps = new StringBuilder();
        for (String c : containers) {
            ps.append("{\"ID\":\"").append(c.substring(7, c.indexOf('"', 7))).append("\"}\n");
        }
        return new RecordingExecutor()
                .when("docker ps -a", ok(ps.toString()))
                .when("docker inspect", ok("[" + String.join(",", containers) + "]"));
    }

    @Test
    void spaasOwnProjectsAreNotDiscovered() {
        RecordingExecutor ex = withProjects(
                container("aaa", "spaas", "/opt/spaas"),
                container("bbb", "spaas-caddy", "/apps/spaas-caddy"),
                container("ccc", "spaas-node", "/apps/spaas-node"),
                container("ddd", "demo", "/apps/demo"));

        DiscoveryReport r = NodeDiscovery.discover(ex, DiscoveryExclusions.none());

        assertEquals(List.of("demo"), projectNames(r));
    }

    @Test
    void controllerProjectIsFoundByItsContainerAndWorkingDir() {
        RecordingExecutor ex = withProjects(
                container("abc123def4567890", "kontroler", "/opt/spaas"),
                container("eee", "kontroler-sidecar", "/opt/spaas"),
                container("ddd", "demo", "/apps/demo"));

        DiscoveryReport r = NodeDiscovery.discover(ex, new DiscoveryExclusions(Set.of(), "/apps", "abc123def456"));

        assertEquals(List.of("demo"), projectNames(r));
    }

    @Test
    void shortHostnameDoesNotIdentifyController() {
        RecordingExecutor ex = withProjects(
                container("abc123def4567890", "kontroler", "/opt/spaas"),
                container("ddd", "demo", "/apps/demo"));

        DiscoveryReport r = NodeDiscovery.discover(ex, new DiscoveryExclusions(Set.of(), "/apps", "abc1"));

        assertEquals(List.of("demo", "kontroler"), projectNames(r));
    }

    @Test
    void verifyCopiesOfManagedServicesAreNotDiscovered() {
        RecordingExecutor ex = withProjects(
                container("aaa", "demo-verify", "/apps/.verify/demo"),
                container("bbb", "other-verify", "/srv/other-verify"),
                container("ccc", "tmp", "/apps/.verify/tmp"),
                container("ddd", "demo", "/apps/demo"));

        DiscoveryReport r = NodeDiscovery.discover(ex, new DiscoveryExclusions(Set.of("demo"), "/apps", null));

        // demo-verify: kopija upravljanog servisa; tmp: radni direktorij ispod <base>/.verify/
        assertEquals(List.of("demo", "other-verify"), projectNames(r));
    }

    @Test
    void withoutExclusionsEverythingIsDiscovered() {
        RecordingExecutor ex = withProjects(container("aaa", "spaas", "/opt/spaas"));

        assertEquals(List.of("spaas"), projectNames(NodeDiscovery.discover(ex)));
    }

    /** Pravila su po redu: ona dodana prije ovog poziva pobjeđuju. */
    private static RecordingExecutor withFixtures(RecordingExecutor target, String dir) {
        return target.when("cat /etc/os-release", ok(OS_RELEASE))
                .when("docker version", ok(fixture(dir, "version.json")))
                .when("docker compose ls", ok(fixture(dir, "compose-ls.json")))
                .when("docker ps -a", ok(fixture(dir, "ps.jsonl")))
                .when("docker inspect", ok(fixture(dir, "inspect.json")))
                .when("docker volume ls", ok(fixture(dir, "volume-ls.jsonl")))
                .when("df -B1", ok(DF_OK))
                .when("sshd -T", ok(SSHD_HARDENED))
                .when("authorized_keys", ok("2\n"))
                .when("ufw status", ok("Status: active\n"));
    }
}
