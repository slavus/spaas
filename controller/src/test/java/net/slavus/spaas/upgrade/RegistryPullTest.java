package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;
import org.junit.jupiter.api.Test;

/** Pull imagea s privremenim {@code DOCKER_CONFIG} za privatni registry ({@link RegistryPull}). */
class RegistryPullTest {

    static final String CMD = "docker compose -f /services/app/compose.yml --project-name app";
    static final String NAME = "spaas-registry.0123456789abcdef0123456789abcdef";
    static final String DIR = "/dev/shm/" + NAME;
    static final String PASSWORD = "Tajna-Lozinka-42";

    private final JobService jobs = new JobService(new Audit() {
        @Override
        public void record(String user, String action, String object) {}
    });

    private RecordingExecutor node(boolean pullFails) {
        return new RecordingExecutor()
                .when(c -> c.contains("mkdir -m 700"), () -> new ExecResult(0, DIR + "\n", ""))
                .when(c -> c.contains(" pull app"), () -> pullFails
                        ? new ExecResult(1, "", "unauthorized: authentication required")
                        : new ExecResult(0, "", ""));
    }

    private Job run(RecordingExecutor ex, ImageRef ref, Optional<Creds> creds) {
        String id = jobs.start("pull", "ana", job -> RegistryPull.pull(ex, CMD, "app", ref, creds,
                job.step("Dohvat imagea"), () -> NAME));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(10)));
        return job;
    }

    @Test
    void privatePullUsesTempDockerConfigRemovedAfter() throws Exception {
        for (boolean fails : List.of(false, true)) {
            RecordingExecutor ex = node(fails);
            Job job = run(ex, ImageRef.parse("ghcr.io/owner/app:1.1"), Optional.of(new Creds("ana", PASSWORD)));

            assertEquals(fails ? Job.FAILED : Job.OK, job.status());
            RecordingExecutor.Event write = ex.writes().getFirst();
            assertEquals(DIR + "/config.json", write.path());
            assertEquals("600", write.mode());
            JsonNode cfg = new ObjectMapper().readTree(write.content());
            assertEquals(Base64.getEncoder().encodeToString(("ana:" + PASSWORD).getBytes(StandardCharsets.UTF_8)),
                    cfg.path("auths").path("ghcr.io").path("auth").asText());

            List<String> cmds = ex.commands();
            int pull = indexOf(cmds, RegistryPull.bounded(RegistryPull.TIMEOUT, "DOCKER_CONFIG=" + DIR + " ",
                    CMD + " pull app"));
            int rm = indexOf(cmds, "rm -rf -- /dev/shm/" + NAME + " /tmp/" + NAME);
            // zaostali direktoriji vjerodajnica (pad usred pulla) brišu se prije novog
            assertTrue(cmds.getFirst().startsWith("find /dev/shm /tmp -maxdepth 1 -type d -name 'spaas-registry.*'"
                    + " -mmin +60"), cmds.toString());
            assertTrue(pull >= 0 && rm > pull, cmds.toString());
            String b64 = cfg.path("auths").path("ghcr.io").path("auth").asText();
            for (String c : cmds) {
                assertFalse(c.contains(PASSWORD) || c.contains(b64), c);
            }
            String log = job.snapshot().log();
            assertFalse(log.contains(PASSWORD) || log.contains(b64), log);
        }
    }

    @Test
    void dockerHubUsesIndexKeyAndPublicPullHasNoConfig() throws Exception {
        RecordingExecutor ex = node(false);
        run(ex, ImageRef.parse("acme/app:2"), Optional.of(new Creds("ana", PASSWORD)));
        JsonNode cfg = new ObjectMapper().readTree(ex.writes().getFirst().content());
        assertTrue(cfg.path("auths").has("https://index.docker.io/v1/"), cfg.toString());

        RecordingExecutor pub = node(false);
        Job job = run(pub, ImageRef.parse("postgres:16"), Optional.empty());
        assertEquals(Job.OK, job.status());
        assertEquals(List.of(RegistryPull.bounded(RegistryPull.TIMEOUT, CMD + " pull app")), pub.commands());
        assertTrue(pub.writes().isEmpty());
    }

    private static int indexOf(List<String> cmds, String cmd) {
        return cmds.indexOf(cmd);
    }

    @Test
    void boundedFallsBackWithoutTimeoutKill() {
        assertEquals("if timeout -k 1 1 true >/dev/null 2>&1; then A=b timeout -k 30 600 docker x; else A=b docker x;"
                + " fi", RegistryPull.bounded(Duration.ofMinutes(10), "A=b ", "docker x"));
    }
}
