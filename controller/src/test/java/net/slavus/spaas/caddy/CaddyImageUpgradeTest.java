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
                .when("docker image inspect", new ExecResult(1, "", "No such image"));
        Job.Snapshot s = run(ex);

        assertEquals(Job.OK, s.status(), s.log());
        assertTrue(ex.read(CaddyImageUpgrade.IMAGE_DIR + "/Dockerfile").map(b -> new String(b, StandardCharsets.UTF_8))
                .orElseThrow().contains("github.com/mholt/caddy-l4@v0.1.2"));
        assertTrue(ex.commands().contains("docker build -t " + SpaasImages.CADDY + " " + CaddyImageUpgrade.IMAGE_DIR),
                ex.commands().toString());
        String compose = new String(ex.read(COMPOSE_PATH).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(compose.contains("    image: " + SpaasImages.CADDY + "\n"), compose);
        assertTrue(ex.commands().contains("docker compose -f /services/caddy/compose.yml up -d --pull never --wait"
                + " --wait-timeout 60 caddy"), ex.commands().toString());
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
