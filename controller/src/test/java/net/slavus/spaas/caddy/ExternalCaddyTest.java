package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.slavus.spaas.caddy.ExternalCaddyException.Step;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

/** Čitanje i provjera Caddyja koji nije spaasov: samo kroz {@code docker} i naredbu {@code caddy}, bez curenja ispisa. */
class ExternalCaddyTest {

    static String inspect(String mounts, String extra) {
        return """
                {"image":"moj/caddy:1","running":true,"pid":4242,"mounts":%s,
                 "networks":{"spaas-network":{"IPAddress":"172.20.0.4"},"web":{}},"networkMode":"web",
                 "labels":{"com.docker.compose.project":"proxy",
                  "com.docker.compose.project.config_files":"/srv/proxy/compose.yml,/srv/proxy/compose.override.yml"}%s}
                """.formatted(mounts, extra);
    }

    static final String CONF_BIND = "[{\"Type\":\"bind\",\"Source\":\"/srv/proxy/conf\",\"Destination\":\"/etc/caddy\"},"
            + "{\"Type\":\"volume\",\"Name\":\"d\",\"Source\":\"/var/lib/docker/volumes/d/_data\",\"Destination\":\"/data\"}]";

    private static ExecResult ok(String out) {
        return new ExecResult(0, out, "");
    }

    private static ExecResult fail(String err) {
        return new ExecResult(1, "", err);
    }

    private static RecordingExecutor node(String inspect) {
        return new RecordingExecutor().when("docker inspect", ok(inspect)).when("stat -c %u", ok("1000\n"))
                .when("test -d", ok(""));
    }

    private static final ExternalCaddy.Facts FACTS = new ExternalCaddy.Facts("moj-caddy", "moj/caddy:1", true,
            "/srv/proxy/conf", true, List.of("web"), false, "proxy", List.of(), 0);

    @Test
    void inspectReadsMountsNetworksAndUid() {
        RecordingExecutor ex = node(inspect(CONF_BIND, ""));
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, "moj-caddy");
        assertEquals(new ExternalCaddy.Facts("moj-caddy", "moj/caddy:1", true, "/srv/proxy/conf", true,
                List.of("spaas-network", "web"), false, "proxy",
                List.of("/srv/proxy/compose.yml", "/srv/proxy/compose.override.yml"), 1000), f);
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("stat -c %u /proc/4242")), ex.commands().toString());
        // okolina kontejnera (tajne) se ne čita
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(".Config.Env") || c.contains("{{json .}}")));
    }

    @Test
    void fileMountIsNotDirectory() {
        ExternalCaddy.Facts f = ExternalCaddy.inspect(node(inspect("[{\"Type\":\"bind\",\"Source\":\"/srv/Caddyfile\","
                + "\"Destination\":\"/etc/caddy/Caddyfile\"}]", "")), "moj-caddy");
        assertFalse(f.confIsDirectory());
        assertNull(f.confHostDir());
        // volume nije direktorij korisnikova composea
        assertFalse(ExternalCaddy.inspect(node(inspect("[{\"Type\":\"volume\",\"Source\":\"/var/lib/docker/v/_data\","
                + "\"Destination\":\"/etc/caddy\"}]", "")), "moj-caddy").confIsDirectory());
    }

    @Test
    void stoppedAndHostNetworkContainersAreRecognised() {
        ExternalCaddy.Facts f = ExternalCaddy.inspect(node("""
                {"image":"caddy:2","running":false,"pid":0,"mounts":[],"networks":{"host":{}},"networkMode":"host",
                 "labels":null}"""), "c");
        assertFalse(f.running());
        assertTrue(f.hostNetwork());
        assertNull(f.project());
        assertEquals(List.of(), f.composeFiles());
    }

    @Test
    void movedMountIsReadFreshAndMissingContainerFails() {
        String[] mount = {CONF_BIND};
        RecordingExecutor ex = new RecordingExecutor()
                .when(c -> c.contains("docker inspect"), () -> mount[0] == null
                        ? fail("Error: No such container: moj-caddy") : ok(inspect(mount[0], "")))
                .when("stat -c %u", ok("0"));
        assertEquals("/srv/proxy/conf", ExternalCaddy.inspect(ex, "moj-caddy").confHostDir());
        mount[0] = CONF_BIND.replace("/srv/proxy/conf", "/srv/novi");
        assertEquals("/srv/novi", ExternalCaddy.inspect(ex, "moj-caddy").confHostDir());
        mount[0] = null;
        ExternalCaddyException e = assertThrows(ExternalCaddyException.class,
                () -> ExternalCaddy.inspect(ex, "moj-caddy"));
        assertEquals(Step.INSPECT, e.step());
    }

    @Test
    void userDomainsAreLowercasedAndCoverAllServers() {
        RecordingExecutor ex = new RecordingExecutor().when("caddy adapt", ok("""
                {"apps":{"http":{"servers":{
                  "srv0":{"listen":[":443"],"routes":[
                    {"match":[{"host":["App.Example.com","*.example.org"]}],"handle":[{"handler":"subroute","routes":[
                       {"match":[{"host":["x.example.org"]}]},{"match":[{"not":[{"host":["ne.example.org"]}]}]}]}]}]},
                  "srv1":{"listen":[":80"],"routes":[{"match":[{"host":["plain.example.net"]}]}]}}}}}
                """));
        ExternalCaddy.Adapted a = ExternalCaddy.adapt(ex, FACTS);
        assertEquals(Set.of("app.example.com", "*.example.org", "x.example.org", "plain.example.net"), a.hosts());
        assertFalse(a.toString().contains("srv0"), a.toString());
        assertEquals(List.of("docker exec moj-caddy caddy adapt --config /etc/caddy/Caddyfile --adapter caddyfile"),
                ex.commands());
    }

    @Test
    void errorNeverQuotesCaddyOutput() {
        ExecResult bad = fail("Error: adapting config using caddyfile: parsing caddyfile tokens for 'dns': "
                + "/etc/caddy/Caddyfile:7 - Error during parsing: wrong token tajna-123, admin:4567");
        RecordingExecutor ex = new RecordingExecutor().when("docker exec", bad).when("docker run", bad);
        for (Runnable r : List.<Runnable>of(() -> ExternalCaddy.adapt(ex, FACTS),
                () -> ExternalCaddy.validate(ex, FACTS), () -> ExternalCaddy.reload(ex, FACTS))) {
            ExternalCaddyException e = assertThrows(ExternalCaddyException.class, r::run);
            assertEquals("Caddyfile", e.file());
            assertEquals(7, e.line());
            assertTrue(e.getMessage().contains("Caddyfile") && e.getMessage().contains("7"), e.getMessage());
            for (String s : List.of(e.getMessage(), e.toString())) {
                assertFalse(s.contains("tajna-123") || s.contains("4567") || s.contains("token"), s);
            }
            assertNull(e.getCause());
        }
        ExternalCaddyException admin = assertThrows(ExternalCaddyException.class,
                () -> ExternalCaddy.running(ex, FACTS));
        assertEquals(Step.ADMIN, admin.step());
        assertFalse(admin.toString().contains("tajna-123"));
        // neispravan JSON: ni greška parsera ne smije citirati sadržaj
        ExternalCaddyException json = assertThrows(ExternalCaddyException.class, () -> ExternalCaddy.adapt(
                new RecordingExecutor().when("caddy adapt", ok("tajna-123 {")), FACTS));
        assertFalse(json.toString().contains("tajna-123"));
        assertNull(json.getCause());
    }

    @Test
    void importedFileIsNamedRelativeToConf() {
        ExternalCaddyException e = assertThrows(ExternalCaddyException.class, () -> ExternalCaddy.validate(
                new RecordingExecutor().when("caddy validate",
                        fail("Error: unrecognized directive: x, at /etc/caddy/spaas/sites.caddy:12")), FACTS));
        assertEquals("spaas/sites.caddy", e.file());
        assertEquals(12, e.line());
    }

    @Test
    void ambiguousDomainIsParsed() {
        for (String name : List.of("a.example.hr", "https://A.example.hr", "a.example.hr:443")) {
            ExternalCaddyException e = assertThrows(ExternalCaddyException.class, () -> ExternalCaddy.validate(
                    new RecordingExecutor().when("caddy validate",
                            fail("Error: adapting config using caddyfile: ambiguous site definition: " + name + "\n")),
                    FACTS));
            assertEquals(Step.VALIDATE, e.step());
            assertEquals("a.example.hr", e.ambiguousDomain());
            assertFalse(e.getMessage().contains("example.hr"), e.getMessage());
        }
    }

    @Test
    void containerNameIsQuoted() {
        RecordingExecutor ex = node(inspect(CONF_BIND, "")).when("caddy adapt", ok("{}")).when("docker run", ok("{}"));
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, "a b; rm");
        ExternalCaddy.adapt(ex, f);
        ExternalCaddy.running(ex, f);
        ExternalCaddy.validate(ex, f);
        ExternalCaddy.reload(ex, f);
        List<String> docker = ex.commands().stream().filter(c -> c.contains("a b; rm")).toList();
        assertEquals(5, docker.size(), docker.toString());
        for (String c : docker) {
            assertTrue(c.contains(" 'a b; rm'") || c.contains(" 'container:a b; rm' "), c);
        }
        assertTrue(docker.stream().anyMatch(c -> c.contains("--pull never") && c.contains("--entrypoint wget")));
    }
}
