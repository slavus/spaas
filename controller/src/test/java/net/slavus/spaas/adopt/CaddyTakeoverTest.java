package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CaddyTakeoverTest {

    static final String OLD_CADDYFILE = """
            # stari proxy
            {
            	email old@example.com
            	admin localhost:2019
            	servers {
            		protocols h1 h2
            	}
            }

            (common) {
            	encode gzip
            	header X-Brace "}"
            }

            a.example.com, www.example.com {
            	import common
            	import extra.caddy
            	reverse_proxy app:80
            }

            https://b.example.com:8443 {
            	reverse_proxy b:80
            }

            *.wild.example.com {
            	respond "wild"
            }

            :8080 {
            	respond "ok"
            }
            """;

    static final String BASE = "/services";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor node;
    JobService jobs;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        remoteCommit(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        """,
                "nodes/edge.yml", """
                        name: edge
                        address: 127.0.0.1
                        hostKey: SHA256:x
                        """,
                "caddy/Caddyfile", "# spaas\n# --- ručno ---\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        node = new RecordingExecutor();
        node.write("/opt/old/conf/Caddyfile", OLD_CADDYFILE.getBytes(StandardCharsets.UTF_8), "0644");
        node.write("/opt/old/conf/extra.caddy", "header X-Extra 1\n".getBytes(StandardCharsets.UTF_8), "0644");
        node.write(BASE + "/caddy/.env", "DNS_API_TOKEN=x\n".getBytes(StandardCharsets.UTF_8), "0600");
        node.events().clear();
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    private CaddyTakeover takeover() {
        return new CaddyTakeover(store, n -> node, jobs, 2, Duration.ZERO);
    }

    private static DiscoveryReport report() {
        ContainerInfo c = new ContainerInfo("id1", "old-proxy-1", "proxy", "caddy:2.8", "running",
                List.of("0.0.0.0:443->443/tcp"), List.of("bind:/opt/old/conf:/etc/caddy"),
                List.of("old_default", "web"));
        ProxyInfo proxy = new ProxyInfo("old-proxy-1", "old", "caddy:2.8", "/opt/old/conf",
                List.of("old_default", "web", "bridge"));
        return new DiscoveryReport("Debian", "29", List.of(new ComposeProjectInfo("old", "/opt/old",
                List.of("/opt/old/compose.yml"), List.of(c))), List.of(), List.of(), List.of(proxy), Map.of(),
                0, -1, "none", List.of(), List.of());
    }

    private void remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("other");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check" + System.nanoTime()), remoteUrl, null);
    }

    private Job.Snapshot runJob(CaddyTakeover t, CaddyTakeover.TakeoverPlan plan) {
        String id = jobs.start("Preuzimanje Caddyja", "ana", job -> t.run(plan, "ana", job));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job.snapshot();
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private int indexOf(List<String> cmds, String fragment) {
        for (int i = 0; i < cmds.size(); i++) {
            if (cmds.get(i).contains(fragment)) return i;
        }
        return -1;
    }

    @Test
    void planSplitsGlobalBlockAndListsDomains() {
        CaddyTakeover.TakeoverPlan p = takeover().plan(report());

        assertEquals("old-proxy-1", p.old().container());
        assertArrayEquals(OLD_CADDYFILE.getBytes(StandardCharsets.UTF_8), p.oldCaddyfile());
        assertTrue(p.oldGlobalBlock().startsWith("{\n\temail old@example.com"), p.oldGlobalBlock());
        assertTrue(p.oldGlobalBlock().strip().endsWith("}"), p.oldGlobalBlock());
        assertFalse(p.oldSites().contains("email old@example.com"), p.oldSites());
        assertTrue(p.oldSites().contains("(common) {"), p.oldSites());
        assertTrue(p.oldSites().contains("import common"), p.oldSites());
        assertTrue(p.oldSites().contains(":8080 {"), p.oldSites());
        assertEquals(List.of("a.example.com", "www.example.com", "b.example.com"), p.domains());
        assertEquals(List.of("old_default", "web"), p.networks());
        assertEquals("proxy", p.oldService());
        assertArrayEquals("header X-Extra 1\n".getBytes(StandardCharsets.UTF_8), p.importFiles().get("extra.caddy"));
    }

    @Test
    void planRequiresOldCaddyWithKnownConfig() {
        DiscoveryReport r = report();
        DiscoveryReport none = new DiscoveryReport(r.os(), r.dockerVersion(), r.projects(), r.standalone(),
                r.volumes(), List.of(), r.sshd(), 0, -1, "none", List.of(), List.of());
        ValidationException e = assertThrows(ValidationException.class, () -> takeover().plan(none));
        assertEquals("CADDY_NOT_FOUND", e.violations().get(0).code());
    }

    @Test
    void successCommitsAfterAllDomainsAnswer() {
        node.when("--resolve b.example.com", new ExecResult(0, "308", ""));
        node.when("curl ", new ExecResult(0, "200", ""));
        CaddyTakeover t = takeover();
        String before = store.head();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        List<String> cmds = node.commands();
        int stop = indexOf(cmds, "docker compose -p old stop proxy");
        int up = indexOf(cmds, "docker compose -f /services/caddy/compose.yml up -d");
        int validate = indexOf(cmds, "caddy validate --config /etc/caddy/Caddyfile");
        int curl = indexOf(cmds, "curl -sk -o /dev/null -w '%{http_code}' --resolve a.example.com:443:127.0.0.1"
                + " https://a.example.com/");
        assertTrue(stop >= 0 && up > stop && validate > up && curl > validate, cmds.toString());
        assertEquals(-1, indexOf(cmds, " down"), cmds.toString());
        assertEquals(-1, indexOf(cmds, "start proxy"), cmds.toString());

        // kopija starog Caddyfilea prije bilo čega drugog
        RecordingExecutor.Event backup = node.writes().get(0);
        assertTrue(backup.path().startsWith("/etc/spaas/adopt-backup/") && backup.path().endsWith("/Caddyfile"),
                backup.path());
        assertArrayEquals(OLD_CADDYFILE.getBytes(StandardCharsets.UTF_8), backup.content());

        String compose = str(node.read(BASE + "/caddy/compose.yml").orElseThrow());
        assertTrue(compose.contains("\"web\":\n    external: true"), compose);
        assertTrue(compose.contains("\"old_default\":\n    external: true"), compose);
        assertTrue(compose.contains("edge:\n    external: true"), compose);
        assertArrayEquals("header X-Extra 1\n".getBytes(StandardCharsets.UTF_8),
                node.read(BASE + "/caddy/conf/extra.caddy").orElseThrow());

        JGitStore remote = remote();
        assertFalse(before.equals(remote.head()));
        assertEquals("caddy: preuzet postojeći old", remote.log(1, null).get(0).message());
        assertEquals("ana", remote.log(1, null).get(0).author());
        String caddyfile = str(remote.read("caddy/Caddyfile").orElseThrow());
        assertArrayEquals(remote.read("caddy/Caddyfile").orElseThrow(),
                node.read(BASE + "/caddy/conf/Caddyfile").orElseThrow());
        String manual = caddyfile.substring(caddyfile.indexOf("# --- ručno ---\n") + "# --- ručno ---\n".length());
        assertTrue(manual.contains("# iz starog globalnog bloka:"), manual);
        assertTrue(manual.contains("a.example.com, www.example.com {\n\timport common\n\timport extra.caddy"), manual);
        ClusterConfig cluster = RepoYaml.read(remote.read("cluster.yml").orElseThrow(), ClusterConfig.class);
        assertEquals(new ClusterConfig.CaddyState(true, "old", "old-proxy-1", List.of("old_default", "web")),
                cluster.caddy());
        assertEquals("test.local", cluster.baseDomain());

        Job.StepView check = s.steps().stream().filter(v -> v.name().startsWith("Provjera domena")).findFirst()
                .orElseThrow();
        assertTrue(check.detail().contains("a.example.com: 200"), check.detail());
        assertTrue(check.detail().contains("b.example.com: 308"), check.detail());
    }

    @Test
    void domainCheckFailureRollsBackAndNoCommit() {
        node.when("--resolve b.example.com", new ExecResult(0, "000", ""));
        node.when("curl ", new ExecResult(0, "200", ""));
        CaddyTakeover t = takeover();
        String before = store.head();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("rolled-back", s.status(), s.log());
        List<String> cmds = node.commands();
        int down = indexOf(cmds, "docker compose -f /services/caddy/compose.yml down");
        int start = indexOf(cmds, "docker compose -p old start proxy");
        assertTrue(down > indexOf(cmds, "--resolve b.example.com") && start > down, cmds.toString());
        assertEquals(before, store.head());
        assertEquals(before, remote().head());
        // datoteke koje je preuzimanje zapisalo uklanjaju se, a postojeće se vraćaju
        assertTrue(indexOf(cmds, "rm -f /services/caddy/compose.yml") > down, cmds.toString());
        assertArrayEquals("DNS_API_TOKEN=x\n".getBytes(StandardCharsets.UTF_8),
                node.read(BASE + "/caddy/.env").orElseThrow());
        Job.StepView check = s.steps().stream().filter(v -> v.name().startsWith("Provjera domena")).findFirst()
                .orElseThrow();
        assertEquals("failed", check.status());
        assertTrue(check.detail().contains("b.example.com: 000"), check.detail());
    }

    @Test
    void standaloneOldCaddyIsRestartedWithDockerStart() {
        node.when("caddy validate", new ExecResult(1, "", "Error: adapting config"));
        DiscoveryReport r = report();
        ProxyInfo proxy = new ProxyInfo("caddy-old", null, "caddy:2.8", "/opt/old/conf/Caddyfile", List.of("bridge"));
        DiscoveryReport standalone = new DiscoveryReport(r.os(), r.dockerVersion(), List.of(), List.of(),
                List.of(), List.of(proxy), Map.of(), 0, -1, "none", List.of(), List.of());
        node.when("test -d", new ExecResult(1, "", ""));
        CaddyTakeover t = takeover();
        String before = store.head();

        CaddyTakeover.TakeoverPlan plan = t.plan(standalone);
        Job.Snapshot s = runJob(t, plan);

        assertEquals(List.of(), plan.networks());
        assertEquals("rolled-back", s.status(), s.log());
        List<String> cmds = node.commands();
        int stop = indexOf(cmds, "docker stop caddy-old");
        int down = indexOf(cmds, "compose.yml down");
        int start = indexOf(cmds, "docker start caddy-old");
        assertTrue(stop >= 0 && down > stop && start > down, cmds.toString());
        assertEquals(-1, indexOf(cmds, "curl "), cmds.toString());
        assertEquals(before, remote().head());
    }

    @Test
    void globalBlockNotDuplicated() {
        node.when("curl ", new ExecResult(0, "200", ""));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        String caddyfile = str(remote().read("caddy/Caddyfile").orElseThrow());
        long globalBlocks = caddyfile.lines().filter(l -> l.equals("{")).count();
        assertEquals(1, globalBlocks, caddyfile);
        assertFalse(caddyfile.lines().anyMatch(l -> l.equals("\temail old@example.com")), caddyfile);
        assertTrue(caddyfile.contains("# \temail old@example.com"), caddyfile);
        assertTrue(caddyfile.contains("# \tservers {"), caddyfile);
        assertTrue(s.log().contains("email") && s.log().contains("servers"), s.log());
    }

    @Test
    void composeHasSameLayoutAsEdgeCompose() throws Exception {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        JsonNode expected = yaml.readTree(Files.readAllBytes(Path.of("../deploy/edge/caddy/compose.yml")));
        assertEquals(expected, yaml.readTree(CaddyTakeover.caddyCompose(List.of())));
    }
}
