package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class CaddyImageUpgradeTest {

    private static final String COMPOSE_PATH = "/services/caddy/compose.yml";
    private static final byte[] OLD = ("name: caddy\nservices:\n  caddy:\n    image: spaas/caddy\n    ports:\n"
            + "      - \"80:80\"\n").getBytes(StandardCharsets.UTF_8);

    private static Job.Snapshot run(RecordingExecutor ex) {
        JobService jobs = new JobService(new net.slavus.spaas.auth.Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        String id = jobs.start("nadogradnja", "ana", job -> CaddyImageUpgrade.upgrade(job, ex, COMPOSE_PATH));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(10)));
        return job.snapshot();
    }

    @Test
    void buildsImageOnEdgeWhenMissingAndSwitchesComposeToTag() {
        var ex = new RecordingExecutor().seed(COMPOSE_PATH, OLD)
                .when("docker image inspect", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(1, "", "manifest unknown"));
        Job.Snapshot s = run(ex);

        assertEquals(Job.OK, s.status(), s.log());
        String dir = net.slavus.spaas.deploy.ImageEnsure.buildDir(SpaasImages.caddy());
        assertTrue(ex.read(dir + "/Dockerfile").map(b -> new String(b, StandardCharsets.UTF_8))
                .orElseThrow().contains("github.com/mholt/caddy-l4@v0.1.2"));
        assertTrue(ex.commands().contains("docker build --label 'net.slavus.spaas.context-sha256="
                + SpaasImages.CADDY_CONTEXT_SHA256 + "' -t '" + SpaasImages.caddy() + "' '" + dir + "'"),
                ex.commands().toString());
        assertTrue(s.steps().stream().anyMatch(st -> st.detail() != null && st.detail().startsWith("izgrađen iz ugrađenog konteksta")), s.steps().toString());
        String compose = new String(ex.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(compose.contains("    image: " + SpaasImages.caddy() + "\n"), compose);
        assertTrue(ex.commands().contains("docker compose -f /services/caddy/compose.yml up -d --pull never --wait"
                + " --wait-timeout 60 caddy"), ex.commands().toString());
    }

    /** Image iz registryja: bez builda i bez build konteksta na edgeu. */
    @Test
    void pullsImageFromRegistryWhenMissing() {
        var ex = new RecordingExecutor().seed(COMPOSE_PATH, OLD)
                .when("docker image inspect -f", new ExecResult(0, SpaasImages.CADDY_CONTEXT_SHA256 + "\n", ""))
                .when("docker image inspect", new ExecResult(1, "", "No such image"));
        Job.Snapshot s = run(ex);

        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(ex.commands().contains("timeout 300 docker pull -q '" + SpaasImages.caddy() + "'"),
                ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.startsWith("docker build")), ex.commands().toString());
        assertTrue(s.steps().stream().anyMatch(st -> "povučen iz registryja".equals(st.detail())), s.steps().toString());
        String compose = new String(ex.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(compose.contains("    image: " + SpaasImages.caddy() + "\n"), compose);
    }

    @Test
    void rollbackFailureReportsStdoutAndMarksCaddyDown() {
        EdgeCaddyState.reset();
        var ex = new RecordingExecutor().seed(COMPOSE_PATH, OLD)
                .when(c -> c.contains(" up -d"), () -> new ExecResult(1, "container caddy-caddy-1 is unhealthy", ""));
        Job.Snapshot s = run(ex);

        assertEquals(Job.FAILED, s.status(), s.log());
        assertTrue(s.steps().stream().anyMatch(st -> st.detail() != null
                && st.detail().contains("container caddy-caddy-1 is unhealthy")), s.steps().toString());
        assertTrue(EdgeCaddyState.attention().containsKey("caddy-down"), EdgeCaddyState.attention().toString());
        EdgeCaddyState.reset();
    }

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp;

    @Test
    void successfulUpgradeAppliesCaddyfileFromGitWithL4() throws Exception {
        EdgeCaddyState.reset();
        java.nio.file.Path bare = tmp.resolve("remote.git");
        org.eclipse.jgit.api.Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call()
                .close();
        java.nio.file.Path dir = tmp.resolve("seed");
        try (org.eclipse.jgit.api.Git g = org.eclipse.jgit.api.Git.init().setInitialBranch("main")
                .setDirectory(dir.toFile()).call()) {
            java.util.Map<String, String> files = java.util.Map.of(
                    "cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\ntlsMode: internal\n"
                            + "edgeNode: edge\nallowServicesOnEdge: true\n",
                    "nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n",
                    "caddy/Caddyfile", "# caddy\n",
                    "services/alfa/app.yml", "name: alfa\nnode: edge\nl4:\n- port: 5433\n  protocol: tcp\n"
                            + "  container: db\n  containerPort: 5432\n",
                    "services/alfa/compose.yml", "services:\n  db:\n    image: postgres:16\n    restart: unless-stopped\n"
                            + "    env_file: [.env]\n    networks: [internal, edge]\n    labels:\n      spaas.backup: none\n    deploy:\n"
                            + "      resources:\n        limits: {cpus: \"1\", memory: 256M}\nnetworks:\n"
                            + "  internal: {}\n  edge:\n    external: true\n");
            for (var e : files.entrySet()) {
                java.nio.file.Path f = dir.resolve(e.getKey());
                java.nio.file.Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                java.nio.file.Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            org.eclipse.jgit.lib.PersonIdent r = new org.eclipse.jgit.lib.PersonIdent("r", "r@x");
            g.commit().setMessage("seed").setAuthor(r).setCommitter(r).call();
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        var store = new net.slavus.spaas.repo.JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.fetchAndFastForward();
        var applyState = new net.slavus.spaas.change.ApplyState(net.slavus.spaas.testsupport.TestDb.create(
                tmp.resolve("t.db")));
        applyState.setCaddyPending(true);
        var ex = new RecordingExecutor().seed(COMPOSE_PATH, OLD).seed("/services/caddy/conf/Caddyfile",
                "{\n}\n".getBytes(StandardCharsets.UTF_8));
        EdgeCaddyState.markNoL4("/services/caddy", "spaas/caddy", java.util.Set.of("5433/tcp"));
        JobService jobs = new JobService(new net.slavus.spaas.auth.Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        var ops = new net.slavus.spaas.node.NodeOps();
        String id = new CaddyImageUpgrade(store, n -> ex, jobs, ops, applyState).start("ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));

        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().toString());
        String compose = new String(ex.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(compose.contains(SpaasImages.caddy()) && compose.contains("5433:5433/tcp"), compose + job.snapshot().steps());
        String caddyfile = new String(ex.read("/services/caddy/conf/Caddyfile.new").orElseThrow(),
                StandardCharsets.UTF_8);
        assertTrue(caddyfile.contains("tcp/:5433"), caddyfile);
        assertFalse(applyState.caddyPending());
        assertTrue(EdgeCaddyState.noL4Image().isEmpty());
        assertTrue(ops.busy("edge").isEmpty(), "posao otpušta edge");
        EdgeCaddyState.reset();
    }

    @Test
    void unhealthyNewCaddyRestoresOldCompose() {
        int[] ups = {0};
        var ex = new RecordingExecutor().seed(COMPOSE_PATH, OLD)
                .when(c -> c.contains(" up -d"), () -> ++ups[0] == 1 ? new ExecResult(1, "", "container caddy is"
                        + " unhealthy") : new ExecResult(0, "", ""));
        Job.Snapshot s = run(ex);

        assertEquals(Job.ROLLED_BACK, s.status(), s.log());
        assertArrayEquals(OLD, ex.read(COMPOSE_PATH).orElseThrow());
        assertEquals(2, ups[0]);
        assertTrue(ex.commands().stream().noneMatch(c -> c.startsWith("docker build")), "image već postoji");
    }
}
