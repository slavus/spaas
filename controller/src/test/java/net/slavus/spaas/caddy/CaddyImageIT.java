package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gradi {@code images/caddy} ({@link SpaasImages#caddy()}) i provjerava module (L4 i DNS plugin), da Caddy u imageu
 * prihvaća Caddyfile s {@code layer4} blokom kakav generira {@link CaddyfileRenderer} i da healthcheck (na koji čeka
 * {@code up --wait} pri promjeni L4 portova) prijavi zdrav kontejner.
 */
class CaddyImageIT {

    private static final Path CONTEXT = Path.of("..", "images", "caddy").toAbsolutePath().normalize();

    private record Out(int code, String text) {}

    @BeforeAll
    static void build() throws Exception {
        Out o = docker(900, "build", "--network", "host", "-t", SpaasImages.caddy(), CONTEXT.toString());
        assertEquals(0, o.code, o.text);
    }

    private static Out docker(int timeoutSec, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("env", "docker"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("istek vremena: " + String.join(" ", cmd));
        }
        return new Out(p.exitValue(), new String(out, StandardCharsets.UTF_8));
    }

    @Test
    void caddyImageHasLayer4Module() throws Exception {
        Out o = docker(60, "run", "--rm", SpaasImages.caddy(), "caddy", "list-modules");
        assertEquals(0, o.code, o.text);
        List<String> modules = o.text.lines().map(String::strip).toList();
        for (String m : List.of("layer4", "layer4.handlers.proxy", "layer4.handlers.tls", "layer4.matchers.tls",
                "dns.providers.hetzner")) {
            assertTrue(modules.contains(m), m + " nije u imageu:\n" + o.text);
        }
        Out v = docker(60, "run", "--rm", SpaasImages.caddy(), "caddy", "version");
        assertTrue(v.text.startsWith("v2.11.9"), v.text);
    }

    @Test
    void renderedLayer4CaddyfileValidates(@TempDir Path tmp) throws Exception {
        for (ClusterConfig.TlsMode mode : ClusterConfig.TlsMode.values()) {
            ClusterConfig c = new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", "hetzner", mode,
                    ClusterConfig.Network.WIREGUARD, "edge", null, true, null, null, 0);
            Map<String, NodeConfig> nodes = Map.of(
                    "edge", new NodeConfig("edge", "203.0.113.1", 22, "root", "SHA256:x", "10.10.0.1", Map.of(),
                            List.of(), NodeConfig.Mode.SSH, "/srv"),
                    "n2", new NodeConfig("n2", "203.0.113.2", 22, "root", "SHA256:x", "10.10.0.2", Map.of(),
                            List.of(), NodeConfig.Mode.SSH, "/srv"));
            ServiceSpec ldap = new ServiceSpec("ldap", "edge", Map.of(), "ldapadmin.apps.example.hr",
                    new ServiceSpec.Expose("admin", 80), null, null, List.of()).withL4(List.of(
                            new ServiceSpec.L4(636, "tcp", "slapd", 389, "terminate", "ldap.apps.example.hr", null),
                            new ServiceSpec.L4(389, "tcp", "slapd", 389, "none", null, null)));
            ServiceSpec git = new ServiceSpec("git", "n2", Map.of(), null, null, null, null, List.of())
                    .withL4(List.of(new ServiceSpec.L4(2222, "tcp", "gitea", 22, "none", null, 20001)));
            List<ExternalRoute> routes = List.of(
                    ExternalRoute.l4("stari", "tcp", 8443, "192.168.1.5:443", "passthrough", "stari.example.org",
                            ExternalRoute.Via.DIRECT, null, true),
                    ExternalRoute.l4("novi", "tcp", 8443, "192.168.1.6:443", "passthrough", "novi.example.org",
                            ExternalRoute.Via.DIRECT, null, true),
                    ExternalRoute.l4("dns", "udp", 5353, "[2001:db8::53]:53", "none", null,
                            ExternalRoute.Via.DIRECT, null, true),
                    ExternalRoute.l4("baza", "tcp", 5432, "db.example.org:5432", "none", null,
                            ExternalRoute.Via.DIRECT, null, false).withResolved("203.0.113.7"),
                    new ExternalRoute("web", "web.apps.example.hr", "https://192.168.1.9", true,
                            ExternalRoute.Via.DIRECT, null, null, null, true));
            // plan 12: imena bez rute (tls_automate_names, Caddy >= 2.11.6) i wildcard s DNS-01 (vlastiti blok)
            byte[] caddyfile = CaddyfileRenderer.render(c, List.of(ldap, git), routes, nodes, null,
                    new java.util.TreeSet<>(List.of("ldap.apps.example.hr", "mail.example.org",
                            "*.ldapadmin.apps.example.hr")));
            String text = new String(caddyfile, StandardCharsets.UTF_8);
            assertTrue(text.contains("\ttls_automate_names ldap.apps.example.hr mail.example.org\n"), text);
            assertTrue(text.contains("layer4 {") && text.contains("udp/:5353") && text.contains("\t\t\t\ttls\n"), text);
            assertEquals(List.of("389:389/tcp", "636:636/tcp", "2222:2222/tcp", "5353:5353/udp", "5432:5432/tcp",
                    "8443:8443/tcp").stream().sorted().toList(),
                    CaddyfileRenderer.l4Publishes(caddyfile).stream().sorted().toList());
            Path dir = Files.createDirectories(tmp.resolve(mode.name()));
            Files.write(dir.resolve("Caddyfile"), caddyfile);
            Out v = docker(120, "run", "--rm", "-e", "DNS_API_TOKEN=dummy-token-for-validate", "-v",
                    dir + ":/etc/caddy:ro", SpaasImages.caddy(), "caddy", "validate", "--config", "/etc/caddy/Caddyfile",
                    "--adapter", "caddyfile");
            assertEquals(0, v.code, mode + ":\n" + text + "\n" + v.text);
            assertTrue(v.text.contains("Valid configuration"), v.text);
        }
    }

    @Test
    void healthcheckReportsHealthyWithGeneratedGlobalBlock(@TempDir Path tmp) throws Exception {
        ClusterConfig c = new ClusterConfig("c1", "apps.example.hr", "ops@example.hr", "hetzner",
                ClusterConfig.TlsMode.INTERNAL, ClusterConfig.Network.WIREGUARD, "edge", null, true, null, null, 0);
        Files.write(tmp.resolve("Caddyfile"), CaddyfileRenderer.render(c, List.of(), List.of(
                ExternalRoute.l4("echo", "tcp", 7000, "192.0.2.10:7000", "none", null, ExternalRoute.Via.DIRECT,
                        null, false)), Map.of(), null));
        String name = "spaas-caddy-it-" + System.nanoTime();
        try {
            Out s = docker(60, "run", "-d", "--name", name, "-v", tmp + ":/etc/caddy:ro", SpaasImages.caddy());
            assertEquals(0, s.code, s.text);
            String status = "";
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < end && !status.equals("healthy")) {
                Thread.sleep(1000);
                status = docker(30, "inspect", "-f", "{{.State.Health.Status}}", name).text.strip();
            }
            assertEquals("healthy", status, docker(30, "logs", name).text);
        } finally {
            docker(30, "rm", "-f", name);
        }
    }
}
