package net.slavus.spaas.adopt;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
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
            	import /opt/old/conf/abs.caddy
            	reverse_proxy app:80
            }

            http://plain.example.com {
            	respond "plain"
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
        node.write("/opt/old/conf/abs.caddy", "header X-Abs 1\n".getBytes(StandardCharsets.UTF_8), "0644");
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
                List.of("0.0.0.0:443->443/tcp"), List.of("bind:/opt/old/conf:/etc/caddy", "volume:old_caddy_data:/data"),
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
        assertEquals(List.of("a.example.com", "www.example.com", "plain.example.com", "b.example.com"),
                p.domains());
        assertTrue(p.oldSites().contains("\timport abs.caddy\n"), p.oldSites());
        assertFalse(p.oldSites().contains("/opt/old/conf/abs.caddy"), p.oldSites());
        assertEquals("caddy", p.dir());
        assertEquals("volume:old_caddy_data", p.oldData());
        assertEquals(List.of("old_default", "web"), p.networks());
        assertEquals("proxy", p.oldService());
        assertArrayEquals("header X-Extra 1\n".getBytes(StandardCharsets.UTF_8), p.importFiles().get("extra.caddy"));
    }

    @Test
    void literalSecretInOldCaddyfileIsRefused() {
        String withToken = OLD_CADDYFILE.replace("https://b.example.com:8443 {\n",
                "https://b.example.com:8443 {\n\ttls {\n\t\tdns cloudflare abcdef123456\n\t}\n");
        node.write("/opt/old/conf/Caddyfile", withToken.getBytes(StandardCharsets.UTF_8), "0644");
        node.events().clear();
        int line = withToken.lines().toList().indexOf("\t\tdns cloudflare abcdef123456") + 1;

        ValidationException e = assertThrows(ValidationException.class, () -> takeover().plan(report()));

        assertEquals("SECRET_IN_CADDYFILE", e.violations().get(0).code());
        String msg = e.violations().get(0).message();
        assertTrue(msg.contains("/opt/old/conf/Caddyfile:" + line), msg);
        assertTrue(msg.contains("{env.") && msg.contains(".env"), msg);
        assertFalse(msg.contains("abcdef123456"), "poruka ne smije sadržavati vrijednost: " + msg);
        assertTrue(node.writes().isEmpty(), "plan ništa ne zapisuje");
    }

    @Test
    void literalSecretInImportedFileIsRefused() {
        node.write("/opt/old/conf/extra.caddy", "header X-Extra 1\napi_token supersecret1\n"
                .getBytes(StandardCharsets.UTF_8), "0644");

        ValidationException e = assertThrows(ValidationException.class, () -> takeover().plan(report()));

        assertEquals("SECRET_IN_CADDYFILE", e.violations().get(0).code());
        assertTrue(e.violations().get(0).message().contains("/opt/old/conf/extra.caddy:2"),
                e.violations().get(0).message());
        assertFalse(e.violations().get(0).message().contains("supersecret1"));
    }

    @Test
    void envPlaceholdersAndKeyTypeAreNotSecrets() {
        String ok = OLD_CADDYFILE.replace("\temail old@example.com\n",
                "\temail old@example.com\n\tkey_type ed25519\n\tacme_dns cloudflare {env.CF_API_TOKEN}\n");
        node.write("/opt/old/conf/Caddyfile", ok.getBytes(StandardCharsets.UTF_8), "0644");

        CaddyTakeover.TakeoverPlan p = takeover().plan(report());

        assertEquals("old-proxy-1", p.old().container());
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
    void missingCaddyImageIsBuiltBeforeOldCaddyStops() {
        node.when("docker image inspect '" + net.slavus.spaas.SpaasImages.caddy() + "'",
                new ExecResult(1, "", "No such image"));
        node.when("docker pull", new ExecResult(1, "", "manifest unknown"));
        node.when("--resolve b.example.com", new ExecResult(0, "308", ""));
        node.when("curl ", new ExecResult(0, "200", ""));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        List<String> cmds = node.commands();
        int build = indexOf(cmds, "-t '" + net.slavus.spaas.SpaasImages.caddy() + "'");
        int stop = indexOf(cmds, "docker compose -p old stop proxy");
        assertTrue(build >= 0 && stop > build, cmds.toString());
    }

    @Test
    void failedImageBuildNeverStopsProductionCaddy() {
        node.when("docker image inspect '" + net.slavus.spaas.SpaasImages.caddy() + "'",
                new ExecResult(1, "", "No such image"));
        node.when("docker pull", new ExecResult(1, "", "network unreachable"));
        node.when("docker build", new ExecResult(1, "", "network unreachable"));
        CaddyTakeover t = takeover();
        String before = store.head();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("failed", s.status(), s.log());
        List<String> cmds = node.commands();
        assertEquals(-1, indexOf(cmds, " stop "), cmds.toString());
        assertEquals(-1, indexOf(cmds, "docker update"), cmds.toString());
        assertTrue(node.writes().stream().noneMatch(w -> w.path().endsWith("/compose.yml")), node.writes().toString());
        assertEquals(before, store.head());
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
        int validate = indexOf(cmds, "exec -T caddy caddy validate --config /etc/caddy/Caddyfile");
        int curl = indexOf(cmds, "curl -sk -o /dev/null -w '%{http_code}' --resolve a.example.com:443:127.0.0.1"
                + " https://a.example.com/");
        assertTrue(stop >= 0 && up > stop && validate > up && curl > validate, cmds.toString());
        assertEquals(-1, indexOf(cmds, " down"), cmds.toString());
        // http:// stranica se ne provjerava, izričit port se provjerava na tom portu
        assertEquals(-1, indexOf(cmds, "plain.example.com"), cmds.toString());
        assertTrue(indexOf(cmds, "--resolve b.example.com:8443:127.0.0.1 https://b.example.com:8443/") > validate,
                cmds.toString());
        // stari /data se kopira samo za čitanje, prije pokretanja novog Caddyja
        int copy = indexOf(cmds, "docker run --rm -v old_caddy_data:/from:ro -v /services/caddy/_data/data:/to"
                + " alpine:3.20 cp -a /from/. /to/");
        assertTrue(copy >= 0 && copy < stop, cmds.toString());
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
        assertEquals(new ClusterConfig.CaddyState(true, "old", "old-proxy-1", List.of("old_default", "web"),
                "caddy"),
                cluster.caddy());
        assertEquals("test.local", cluster.baseDomain());
        // uvezene datoteke su u gitu i vidljive primjeni Caddyja
        assertArrayEquals("header X-Extra 1\n".getBytes(StandardCharsets.UTF_8),
                remote.read("caddy/conf/extra.caddy").orElseThrow());
        assertArrayEquals("header X-Abs 1\n".getBytes(StandardCharsets.UTF_8),
                remote.read("caddy/conf/abs.caddy").orElseThrow());
        assertEquals(Map.of("extra.caddy", "header X-Extra 1\n", "abs.caddy", "header X-Abs 1\n"),
                net.slavus.spaas.change.ClusterState.load(remote).caddyConfFiles().entrySet().stream()
                        .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> str(e.getValue()))));

        Job.StepView check = s.steps().stream().filter(v -> v.name().startsWith("Provjera domena")).findFirst()
                .orElseThrow();
        assertTrue(check.detail().contains("a.example.com: 200"), check.detail());
        assertTrue(check.detail().contains("b.example.com:8443: 308"), check.detail());
    }

    /** Preuzimanje ne ide kroz CaddyApplier: osnovicu drifta Caddyja zapisuje samo (bajtovi koje je stavilo na edge). */
    @Test
    void successRecordsCaddyDriftBaseline() {
        node.when("curl ", new ExecResult(0, "200", ""));
        var applyState = new net.slavus.spaas.change.ApplyState(net.slavus.spaas.testsupport.TestDb.create(
                tmp.resolve("baseline.db")));
        CaddyTakeover t = takeover().recordingBaseline(applyState);

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        Map<String, String> applied = applyState.caddyAppliedSha().orElseThrow();
        assertEquals(java.util.Set.of("Caddyfile", "conf/extra.caddy", "conf/abs.caddy"), applied.keySet());
        assertEquals(net.slavus.spaas.caddy.CaddyApplier.sha256(node.read(BASE + "/caddy/conf/Caddyfile")
                .orElseThrow()), applied.get("Caddyfile"));
        assertEquals(net.slavus.spaas.caddy.CaddyApplier.sha256(node.read(BASE + "/caddy/conf/extra.caddy")
                .orElseThrow()), applied.get("conf/extra.caddy"));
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
        assertTrue(check.detail().contains("b.example.com:8443: 000"), check.detail());
    }

    @Test
    void stoppedOldCaddyDoesNotRestartAfterRebootAndRollbackRestoresPolicy() {
        node.when("--resolve b.example.com", new ExecResult(0, "000", ""));
        node.when("curl ", new ExecResult(0, "200", ""));
        node.when("docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' old-proxy-1",
                new ExecResult(0, "unless-stopped\n", ""));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("rolled-back", s.status(), s.log());
        List<String> cmds = node.commands();
        int inspect = indexOf(cmds, "docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' old-proxy-1");
        int stop = indexOf(cmds, "docker compose -p old stop proxy");
        int disable = indexOf(cmds, "docker update --restart=no old-proxy-1");
        int start = indexOf(cmds, "docker compose -p old start proxy");
        int restore = indexOf(cmds, "docker update --restart=unless-stopped old-proxy-1");
        assertTrue(inspect >= 0 && inspect < stop && stop < disable, cmds.toString());
        assertTrue(start > disable && restore > start, cmds.toString());
        assertArrayEquals("old-proxy-1 unless-stopped\n".getBytes(StandardCharsets.UTF_8),
                node.read(CaddyTakeover.BACKUP_ROOT + "/restart-policy").orElseThrow());
    }

    @Test
    void abortAfterCrashStartsOldCaddyAndStopsSpaasCaddy() {
        node.write(CaddyTakeover.RESTART_POLICY_FILE, "old-proxy-1 unless-stopped\n".getBytes(StandardCharsets.UTF_8),
                "0600");
        node.spaasCaddy(BASE + "/spaas-caddy");
        node.seed(BASE + "/caddy/compose.yml", "services:\n  caddy:\n    image: caddy:2.8\n"
                .getBytes(StandardCharsets.UTF_8));
        node.events().clear();
        CaddyTakeover t = takeover();

        Job job = jobs.get(t.abort("edge", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));

        assertEquals("rolled-back", job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int down = indexOf(cmds, "docker compose -f /services/spaas-caddy/compose.yml down");
        int start = indexOf(cmds, "docker start old-proxy-1");
        int policy = indexOf(cmds, "docker update --restart=unless-stopped old-proxy-1");
        assertTrue(down >= 0 && start > down && policy > start, cmds.toString());
        assertEquals(-1, indexOf(cmds, "/services/caddy/compose.yml down"), "korisnikov Caddy se ne dira: " + cmds);
        assertFalse(cmds.stream().anyMatch(c -> c.contains(" down -v") || c.contains("--volumes")), cmds.toString());
        assertTrue(indexOf(cmds, "rm -f " + CaddyTakeover.RESTART_POLICY_FILE) > policy, cmds.toString());
    }

    @Test
    void abortWithoutInterruptedTakeoverIsRefused() {
        ValidationException e = assertThrows(ValidationException.class, () -> takeover().abort("edge", "ana"));

        assertEquals("NO_TAKEOVER_TO_ABORT", e.violations().get(0).code());
        assertTrue(node.commands().isEmpty(), node.commands().toString());
    }

    @Test
    void successKeepsOldCaddyRestartDisabled() {
        node.when("curl ", new ExecResult(0, "200", ""));
        node.when("docker inspect -f '{{.HostConfig.RestartPolicy.Name}}'", new ExecResult(0, "always\n", ""));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        assertTrue(indexOf(node.commands(), "docker update --restart=no old-proxy-1") >= 0, node.commands().toString());
        assertEquals(-1, indexOf(node.commands(), "--restart=always"), node.commands().toString());
    }

    @Test
    void oldCaddyMountsPortsAndEnvAreCarriedOver() {
        String withEnv = OLD_CADDYFILE.replace("https://b.example.com:8443 {\n",
                "https://b.example.com:8443 {\n\ttls {\n\t\tdns cloudflare {env.CF_API_TOKEN}\n\t}\n"
                        + "\theader X-Site {$SITE_NAME:x}\n");
        node.write("/opt/old/conf/Caddyfile", withEnv.getBytes(StandardCharsets.UTF_8), "0644");
        node.write("/opt/old/conf/extra.caddy", "header X-Missing {env.MISSING_VAR}\n"
                .getBytes(StandardCharsets.UTF_8), "0644");
        node.events().clear();
        node.when("curl ", new ExecResult(0, "200", ""));
        node.when("docker inspect -f '{{json .Config.Env}}' old-proxy-1",
                new ExecResult(0, "[\"PATH=/usr/bin\",\"CF_API_TOKEN=cf-secret-1\",\"SITE_NAME=moj\"]\n", ""));
        ContainerInfo c = new ContainerInfo("id1", "old-proxy-1", "proxy", "caddy:2.8", "running",
                List.of("0.0.0.0:80->80/tcp", "0.0.0.0:443->443/tcp", "[::]:443->443/tcp", "0.0.0.0:8443->8443/tcp",
                        "[::]:8443->8443/tcp", "127.0.0.1:2019->2019/tcp", "443/udp"),
                List.of("bind:/opt/old/conf:/etc/caddy", "volume:old_caddy_data:/data", "volume:old_config:/config",
                        "bind:/opt/old/certs:/certs", "volume:old_logs:/var/log/caddy"),
                List.of("old_default"));
        DiscoveryReport r = report();
        DiscoveryReport report = new DiscoveryReport(r.os(), r.dockerVersion(), List.of(new ComposeProjectInfo("old",
                "/opt/old", List.of("/opt/old/compose.yml"), List.of(c))), List.of(), List.of(), r.proxies(), Map.of(),
                0, -1, "none", List.of(), List.of());
        CaddyTakeover t = takeover();

        CaddyTakeover.TakeoverPlan plan = t.plan(report);
        Job.Snapshot s = runJob(t, plan);

        assertEquals("ok", s.status(), s.log());
        assertEquals(List.of("8443:8443", "127.0.0.1:2019:2019"), plan.extraPorts());
        assertEquals(List.of("/opt/old/certs:/certs:ro", "old_logs:/var/log/caddy:ro"), plan.extraMounts());
        assertEquals(List.of("CF_API_TOKEN", "SITE_NAME", "MISSING_VAR"), plan.envNames());
        assertTrue(plan.warnings().stream().anyMatch(w -> w.contains("CF_API_TOKEN")), plan.warnings().toString());
        String compose = str(node.read(BASE + "/caddy/compose.yml").orElseThrow());
        assertTrue(compose.contains("- \"8443:8443\"") && compose.contains("- \"127.0.0.1:2019:2019\""), compose);
        assertEquals(1, compose.split("\"443:443\"", -1).length - 1, compose);
        assertTrue(compose.contains("- \"/opt/old/certs:/certs:ro\"") && compose.contains("- \"old_logs:/var/log/caddy:ro\""),
                compose);
        assertTrue(compose.contains("volumes:\n  \"old_logs\":\n    external: true"), compose);
        RecordingExecutor.Event env = node.writes().stream().filter(w -> w.path().equals(BASE + "/caddy/.env"))
                .reduce((a, b) -> b).orElseThrow();
        assertEquals("0600", env.mode());
        String envText = str(env.content());
        assertTrue(envText.contains("DNS_API_TOKEN=x") && envText.contains("CF_API_TOKEN=cf-secret-1")
                && envText.contains("SITE_NAME=moj"), envText);
        assertTrue(s.log().contains("MISSING_VAR"), s.log());
        assertFalse(s.toString().contains("cf-secret-1"), "okolina starog Caddyja je u poslu");
        assertFalse(s.toString().contains("PATH=/usr/bin"), "okolina starog Caddyja je u poslu");
        // vrijednosti nikad u git
        JGitStore remote = remote();
        for (String path : List.of("caddy/Caddyfile", "caddy/conf/extra.caddy", "cluster.yml")) {
            assertFalse(str(remote.read(path).orElseThrow()).contains("cf-secret-1"), path);
        }
        // domena na portu 8443 se provjerava (port je sada objavljen)
        assertTrue(indexOf(node.commands(), "--resolve b.example.com:8443:127.0.0.1") >= 0, node.commands().toString());
    }

    @Test
    void foreignCaddyInBaseCaddyDirUsesSpaasCaddyDir() {
        node.when("curl ", new ExecResult(0, "200", ""));
        node.write(BASE + "/caddy/conf/Caddyfile", OLD_CADDYFILE.getBytes(StandardCharsets.UTF_8), "0644");
        node.write(BASE + "/caddy/conf/extra.caddy", "header X-Extra 1\n".getBytes(StandardCharsets.UTF_8), "0644");
        node.write(BASE + "/caddy/compose.yml", "services: {caddy: {image: caddy:2.8}}\n"
                .getBytes(StandardCharsets.UTF_8), "0644");
        node.events().clear();
        ContainerInfo c = new ContainerInfo("id1", "caddy-caddy-1", "caddy", "caddy:2.8", "running", List.of(),
                List.of("bind:/services/caddy/conf:/etc/caddy", "bind:/services/caddy/data:/data"), List.of("web"));
        ProxyInfo proxy = new ProxyInfo("caddy-caddy-1", "caddy", "caddy:2.8", BASE + "/caddy/conf", List.of("web"));
        DiscoveryReport r = new DiscoveryReport("Debian", "29", List.of(new ComposeProjectInfo("caddy",
                BASE + "/caddy", List.of(BASE + "/caddy/compose.yml"), List.of(c))), List.of(), List.of(),
                List.of(proxy), Map.of(), 0, -1, "none", List.of(), List.of());
        CaddyTakeover t = takeover();

        CaddyTakeover.TakeoverPlan plan = t.plan(r);
        Job.Snapshot s = runJob(t, plan);

        assertEquals("caddy-caddy-1", plan.old().container());
        assertEquals("spaas-caddy", plan.dir());
        assertEquals("ok", s.status(), s.log());
        for (RecordingExecutor.Event w : node.writes()) {
            assertTrue(w.path().startsWith(BASE + "/spaas-caddy/") || w.path().startsWith("/etc/spaas/"), w.path());
        }
        assertArrayEquals(OLD_CADDYFILE.getBytes(StandardCharsets.UTF_8),
                node.read(BASE + "/caddy/conf/Caddyfile").orElseThrow());
        List<String> cmds = node.commands();
        assertTrue(indexOf(cmds, "docker compose -f /services/spaas-caddy/compose.yml up -d") >= 0, cmds.toString());
        assertTrue(indexOf(cmds, "-v /services/caddy/data:/from:ro -v /services/spaas-caddy/_data/data:/to") >= 0,
                cmds.toString());
        assertTrue(str(node.read(BASE + "/spaas-caddy/compose.yml").orElseThrow()).contains("name: spaas-caddy"));
        ClusterConfig cluster = RepoYaml.read(remote().read("cluster.yml").orElseThrow(), ClusterConfig.class);
        assertEquals("spaas-caddy", cluster.caddy().dir());
        assertEquals("spaas-caddy", cluster.caddyDir());
    }

    @Test
    void spaasOwnCaddyIsNotTakenOver() {
        ProxyInfo own = new ProxyInfo("caddy-caddy-1", "caddy", "spaas/caddy:latest", BASE + "/caddy/conf",
                List.of("edge"));
        DiscoveryReport r = new DiscoveryReport("Debian", "29", List.of(), List.of(), List.of(), List.of(own),
                Map.of(), 0, -1, "none", List.of(), List.of());
        ValidationException e = assertThrows(ValidationException.class, () -> takeover().plan(r));
        assertEquals("CADDY_NOT_FOUND", e.violations().get(0).code());
    }

    @Test
    void existingDataTargetIsNotOverwritten() {
        node.when("curl ", new ExecResult(0, "200", ""));
        node.when("ls -A", new ExecResult(0, "caddy\n", ""));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        assertEquals(-1, indexOf(node.commands(), "alpine:3.20"), node.commands().toString());
    }

    @Test
    void composeStartFailureFallsBackToDockerStart() {
        node.when("--resolve b.example.com", new ExecResult(0, "502", ""));
        node.when("curl ", new ExecResult(0, "200", ""));
        node.when("docker compose -p old start", new ExecResult(1, "", "no such service"));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("rolled-back", s.status(), s.log());
        List<String> cmds = node.commands();
        assertTrue(indexOf(cmds, "docker start old-proxy-1") > indexOf(cmds, "docker compose -p old start proxy"),
                cmds.toString());
    }

    @Test
    void standaloneOldCaddyIsRestartedWithDockerStart() {
        node.when("exec -T caddy caddy validate", new ExecResult(1, "", "Error: adapting config"));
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
        assertTrue(s.log().contains("/data"), s.log());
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
        ObjectMapper yaml = Mappers.yaml();
        // predložak ima prefiks iz varijable (instalacija upisuje stvarni); preuzimanje piše stvarni prefiks
        JsonNode expected = yaml.readTree(Files.readString(Path.of("../deploy/gateway/caddy/compose.yml"))
                .replace("${SPAAS_IMAGES_PREFIX:-" + net.slavus.spaas.SpaasImages.DEFAULT_PREFIX + "}",
                        net.slavus.spaas.SpaasImages.prefix()));
        assertEquals(expected, yaml.readTree(CaddyTakeover.caddyCompose("caddy", "spaas-network", List.of(), List.of(), List.of())));
        // L4 portove kontroler upisuje u označeni blok (CaddyApplier), uz isti image kao deploy compose
        String text = str(CaddyTakeover.caddyCompose("caddy", List.of(), List.of("8080:8080"), List.of()));
        assertTrue(text.contains("image: " + net.slavus.spaas.SpaasImages.caddy() + "\n"), text);
        assertEquals(List.of(), net.slavus.spaas.caddy.CaddyCompose.l4Ports(text));
        assertEquals(List.of("636:636/tcp"), net.slavus.spaas.caddy.CaddyCompose.l4Ports(
                net.slavus.spaas.caddy.CaddyCompose.withL4Ports(text, List.of("636:636/tcp"))));
    }

    // ---- iz načina external ----

    private static final String EXTERNAL_CLUSTER = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            allowServicesOnEdge: true
            caddy:
              takenOver: false
              mode: external
              container: old-proxy-1
            """;

    /** Klaster s korisnikovim Caddyjem čiji Caddyfile uvozi spaasove datoteke na sve načine. */
    private void external() throws Exception {
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
        try (Git g = Git.cloneRepository().setURI(remoteUrl).setDirectory(tmp.resolve("ext").toFile()).call()) {
            Path d = tmp.resolve("ext");
            Files.writeString(d.resolve("cluster.yml"), EXTERNAL_CLUSTER);
            Files.createDirectories(d.resolve("caddy/external"));
            byte[] empty = net.slavus.spaas.caddy.CaddyfileRenderer.emptyExternal();
            Files.write(d.resolve("caddy/external/sites.caddy"), empty);
            Files.write(d.resolve("caddy/external/global.caddy"), empty);
            g.rm().addFilepattern("caddy/Caddyfile").call();
            g.add().addFilepattern(".").call();
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("external").setAuthor(r).setCommitter(r).call();
            g.push().call();
        }
        store.fetchAndFastForward();
        node.seed("/opt/old/conf/Caddyfile", ("{\n\temail a@b.hr\n\timport spaas/global.caddy\n}\n"
                + "import spaas/sites.caddy\nimport /etc/caddy/spaas/*.caddy\nimport sub/all.caddy\n"
                + "a.example.com {\n\trespond ok\n}\n").getBytes(StandardCharsets.UTF_8));
        node.seed("/opt/old/conf/sub/all.caddy", "import ../spaas/sites.caddy\n(x) {\n\theader A 1\n}\n"
                .getBytes(StandardCharsets.UTF_8));
        node.seed("/opt/old/conf/spaas/sites.caddy", "spaas.test.local {\n\trespond stari\n}\n"
                .getBytes(StandardCharsets.UTF_8));
        node.when("curl ", new ExecResult(0, "200", ""));
    }

    @Test
    void takeoverDropsSpaasImports() throws Exception {
        external();

        CaddyTakeover.TakeoverPlan p = takeover().plan(report());

        String manual = CaddyTakeover.manualPart(p);
        assertFalse(manual.contains("spaas/"), manual);
        assertTrue(manual.contains("import sub/all.caddy\n"), manual);
        assertEquals(java.util.Set.of("sub/all.caddy"), p.importFiles().keySet());
        assertEquals("(x) {\n\theader A 1\n}\n", str(p.importFiles().get("sub/all.caddy")));
        assertFalse(String.join("\n", p.warnings()).contains("spaas/"), p.warnings().toString());
        assertTrue(str(p.oldCaddyfile()).contains("import spaas/sites.caddy"), "kopija ostaje doslovna");
    }

    @Test
    void takeoverClearsExternalMode() throws Exception {
        external();
        net.slavus.spaas.caddy.EdgeCaddyState.setUserDomains(java.util.Set.of("a.example.com"));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        JGitStore r = remote();
        ClusterConfig c = net.slavus.spaas.change.ClusterState.load(r).cluster();
        assertFalse(c.externalCaddy());
        assertTrue(c.caddy().takenOver());
        assertFalse(str(r.read("cluster.yml").orElseThrow()).contains("external"));
        assertTrue(r.read("caddy/external/sites.caddy").isEmpty());
        assertTrue(r.read("caddy/external/global.caddy").isEmpty());
        String caddyfile = str(r.read("caddy/Caddyfile").orElseThrow());
        assertTrue(caddyfile.contains("# --- ručno ---"), caddyfile);
        assertTrue(caddyfile.contains("spaas.test.local"), caddyfile);
        assertTrue(caddyfile.contains("acme") || caddyfile.contains("email"), "cijeli Caddyfile: " + caddyfile);
        assertArrayEquals(r.read("caddy/Caddyfile").orElseThrow(),
                node.read(BASE + "/caddy/conf/Caddyfile").orElseThrow());
        assertEquals(java.util.Set.of(), net.slavus.spaas.caddy.EdgeCaddyState.userDomains());
    }

    @Test
    void failedTakeoverKeepsExternalMode() throws Exception {
        node.when("--resolve a.example.com", new ExecResult(0, "000", ""));
        external();
        net.slavus.spaas.caddy.EdgeCaddyState.setUserDomains(java.util.Set.of("a.example.com"));
        CaddyTakeover t = takeover();
        String before = store.head();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("rolled-back", s.status(), s.log());
        assertEquals(before, remote().head());
        assertTrue(net.slavus.spaas.change.ClusterState.load(store).cluster().externalCaddy());
        assertEquals(java.util.Set.of("a.example.com"), net.slavus.spaas.caddy.EdgeCaddyState.userDomains());
        assertTrue(str(node.read("/opt/old/conf/spaas/sites.caddy").orElseThrow()).contains("stari"));
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Vlastiti image bez „caddy“ u imenu i direktorij koji bi inače bio spaasov: kontejner određuje cluster.yml. */
    @Test
    void takeoverFindsConfiguredContainerWithCustomImage() throws Exception {
        external();
        node.seed(BASE + "/caddy/conf/Caddyfile", "a.example.com {\n\trespond ok\n}\n"
                .getBytes(StandardCharsets.UTF_8));
        ContainerInfo own = new ContainerInfo("id1", "old-proxy-1", "proxy", "registry.example.hr/moj-proxy:3",
                "running", List.of(), List.of("bind:" + BASE + "/caddy/conf:/etc/caddy"), List.of("edge", "web"));
        ProxyInfo other = new ProxyInfo("drugi", null, "caddy:2", "/opt/x", List.of());
        DiscoveryReport r = new DiscoveryReport("Debian", "29", List.of(new ComposeProjectInfo("proxy",
                BASE + "/caddy", List.of(BASE + "/caddy/compose.yml"), List.of(own))), List.of(), List.of(),
                List.of(other), Map.of(), 0, -1, "none", List.of(), List.of());

        CaddyTakeover.TakeoverPlan p = takeover().plan(r);

        assertEquals("old-proxy-1", p.old().container());
        assertEquals("proxy", p.old().project());
        assertEquals("spaas-caddy", p.dir());
        assertEquals(List.of("web"), p.networks());
    }

    /** Caddy {@code {$X}} zamjenjuje prije parsiranja, pa ga greška može citirati. */
    @Test
    void validationErrorDoesNotRevealEnvValues() {
        node.write("/opt/old/conf/Caddyfile", "a.example.com {\n\theader X {$TAJNA}\n}\n"
                .getBytes(StandardCharsets.UTF_8), "0644");
        node.when("{{json .Config.Env}}", new ExecResult(0, "[\"TAJNA=vrlo-tajno-77\"]\n", ""));
        node.when("run --rm --no-deps", new ExecResult(1, "", "Error: unexpected token 'vrlo-tajno-77'"));
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("failed", s.status(), s.log());
        assertTrue(s.toString().contains("unexpected token"), s.toString());
        assertFalse(s.toString().contains("vrlo-tajno-77"), "vrijednost varijable je u poslu");
    }

    /** Vlastiti {@code *.<osnovna>} ili modul koji spaas Caddy nema: ispad svih stranica bi bio uzaludan. */
    @Test
    void invalidNewConfigNeverStopsTheOldCaddy() throws Exception {
        node.when("run --rm --no-deps", new ExecResult(1, "", "Error: ambiguous site definition: *.test.local"));
        external();
        CaddyTakeover t = takeover();
        String before = store.head();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("failed", s.status(), s.log());
        assertTrue(s.toString().contains("ambiguous site definition: *.test.local"), s.toString());
        assertEquals(-1, indexOf(node.commands(), " stop "), node.commands().toString());
        assertEquals(-1, indexOf(node.commands(), " down"), node.commands().toString());
        assertTrue(indexOf(node.commands(), "rm -f " + BASE + "/caddy/compose.yml") > 0, node.commands().toString());
        assertEquals(before, remote().head());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Rute spaasa koje su radile na korisnikovu Caddyju moraju raditi i na novom, inače povratak. */
    @Test
    void spaasDomainsAreProbedAfterTakeover() throws Exception {
        // odgovara dok radi stari Caddy, a nakon njegova zaustavljanja više ne
        var probes = new java.util.concurrent.atomic.AtomicInteger();
        node.when(c -> c.contains("--resolve spaas.test.local"),
                () -> new ExecResult(0, probes.getAndIncrement() == 0 ? "200" : "000", ""));
        external();
        sites("spaas.test.local {\n\trespond gui\n}\n\nspava.test.local {\n\trespond x\n}\n");
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("rolled-back", s.status(), s.log());
        assertTrue(s.toString().contains("spaas.test.local: 000"), s.toString());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Servis koji ni prije nije odgovarao ne ruši preuzimanje. */
    @Test
    void brokenServiceDoesNotBlockTakeover() throws Exception {
        node.when("--resolve spava.test.local", new ExecResult(0, "502", ""));
        external();
        sites("spava.test.local {\n\trespond x\n}\n");
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("ok", s.status(), s.log());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Uz DNS-01 wildcard spaasa bez tokena nema certifikata: odbija se prije zaustavljanja. */
    @Test
    void missingDnsTokenNeverStopsTheOldCaddy() throws Exception {
        external();
        try (Git g = Git.open(tmp.resolve("ext").toFile())) {
            Files.writeString(tmp.resolve("ext/cluster.yml"),
                    EXTERNAL_CLUSTER.replace("tlsMode: internal", "tlsMode: dns\ndnsProvider: route53"));
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setAll(true).setMessage("dns").setAuthor(r).setCommitter(r).call();
            g.push().call();
        }
        store.fetchAndFastForward();
        CaddyTakeover t = takeover();

        Job.Snapshot s = runJob(t, t.plan(report()));

        assertEquals("failed", s.status(), s.log());
        assertTrue(s.toString().contains("AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_REGION"), s.toString());
        assertEquals(-1, indexOf(node.commands(), " stop "), node.commands().toString());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Sadržaj {@code caddy/external/sites.caddy} u gitu (iza zaglavlja). */
    private void sites(String text) throws Exception {
        try (Git g = Git.open(tmp.resolve("ext").toFile())) {
            Files.writeString(tmp.resolve("ext/caddy/external/sites.caddy"),
                    str(net.slavus.spaas.caddy.CaddyfileRenderer.emptyExternal()) + "\n" + text);
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setAll(true).setMessage("rute").setAuthor(r).setCommitter(r).call();
            g.push().call();
        }
        store.fetchAndFastForward();
    }

    @Test
    void takeoverHoldsTheGateway() throws Exception {
        var ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = Duration.ofMillis(1);
        ops.claim("edge", "drugi posao");
        CaddyTakeover t = takeover().holding(ops);
        assertThrows(net.slavus.spaas.node.NodeBusyException.class, () -> t.start("edge", "ana"));
        assertThrows(net.slavus.spaas.node.NodeBusyException.class, () -> t.start("edge", "ana"));
    }
}
