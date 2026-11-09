package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code images/node/entrypoint.sh} s pravim bashom i lažnim dockerom/supercronicom: pri pokretanju kontejnera
 * pokreće kontejnere koje je zaustavio prekinuti backup ({@code /backups/<svc>/.stopped}).
 */
class NodeEntrypointTest {

    private static final String DOCKER_SHIM = """
            #!/usr/bin/env bash
            echo "docker $*" >> "$SHIM_LOG"
            case "$*" in
              "ps -aq --filter label=com.docker.compose.project=web --filter label=com.docker.compose.service=app")
                echo cid-app ;;
              "ps -aq --filter label=com.docker.compose.project=web --filter label=com.docker.compose.service=worker")
                printf 'cid-w1\\ncid-w2\\n' ;;
              *"service=broken") echo "Cannot connect to the Docker daemon" >&2; exit 1 ;;
              "ps -aq "*) ;;
              "start cid-w2") exit 1 ;;
            esac
            exit 0
            """;

    @TempDir
    Path tmp;

    private Path backups;
    private Path log;

    private int runEntrypoint() throws Exception {
        assumeTrue(Stream.of(System.getenv("PATH").split(":")).anyMatch(d -> Files.isExecutable(Path.of(d, "bash"))));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        shim(bin.resolve("docker"), DOCKER_SHIM);
        shim(bin.resolve("supercronic"), "#!/usr/bin/env bash\necho \"supercronic $*\" >> \"$SHIM_LOG\"\n");
        ProcessBuilder pb = new ProcessBuilder("bash", Path.of("..", "images", "node", "entrypoint.sh").toString())
                .redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("PATH", bin + ":" + System.getenv("PATH"));
        env.put("SPAAS_BACKUPS", backups.toString());
        env.put("SPAAS_CRONTAB", tmp.resolve("crontab").toString());
        env.put("SHIM_LOG", log.toString());
        Process p = pb.start();
        Files.write(tmp.resolve("out.log"), p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        return p.exitValue();
    }

    private static void shim(Path f, String body) throws IOException {
        Files.writeString(f, body);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void startsContainersLeftStoppedByInterruptedBackup() throws Exception {
        backups = Files.createDirectories(tmp.resolve("backups"));
        log = tmp.resolve("shim.log");
        Files.createDirectories(backups.resolve("web"));
        Files.writeString(backups.resolve("web/.stopped"), "app\n");
        // vraćanje u tijeku: kontejnere je zaustavilo vraćanje, ne diraju se
        Files.createDirectories(backups.resolve("crm"));
        Files.writeString(backups.resolve("crm/.stopped"), "app\n");
        Files.writeString(backups.resolve("crm/.restore-running"), "");
        Files.createDirectories(backups.resolve("idle"));

        assertEquals(0, runEntrypoint());

        String calls = Files.readString(log);
        assertTrue(calls.contains("docker start cid-app\n"), calls);
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
        assertTrue(Files.readString(backups.resolve("web/backup.log")).contains("app"), "zapis u logu backupa");
        assertFalse(calls.contains("project=crm"), calls);
        assertTrue(Files.exists(backups.resolve("crm/.stopped")));
        assertTrue(calls.indexOf("supercronic -inotify") > calls.indexOf("start cid-app"), calls);
    }

    /**
     * Ime bez kontejnera (servis uklonjen) se bilježi i izbacuje, kao u skripti backupa; neuspio {@code docker ps}
     * nije uspjeh: popis ostaje.
     */
    @Test
    void nameWithoutContainerIsDroppedButDockerPsFailureKeepsList() throws Exception {
        backups = Files.createDirectories(tmp.resolve("backups"));
        log = tmp.resolve("shim.log");
        Files.createDirectories(backups.resolve("web"));
        Files.writeString(backups.resolve("web/.stopped"), "gone\napp\n");

        assertEquals(0, runEntrypoint());
        assertTrue(Files.readString(log).contains("docker start cid-app\n"));
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
        assertTrue(Files.readString(backups.resolve("web/backup.log")).contains("gone"), "izbačeno ime je u logu");

        Files.writeString(backups.resolve("web/.stopped"), "broken\napp\n");
        assertEquals(0, runEntrypoint());
        assertEquals("broken\napp\n", Files.readString(backups.resolve("web/.stopped")),
                "docker ps nije uspio: popis ostaje");
    }

    @Test
    void failedStartKeepsListAndStaleRestoreMarkerIsIgnored() throws Exception {
        backups = Files.createDirectories(tmp.resolve("backups"));
        log = tmp.resolve("shim.log");
        Files.createDirectories(backups.resolve("web"));
        Files.writeString(backups.resolve("web/.stopped"), "worker\napp\n");
        Path marker = backups.resolve("web/.restore-running");
        Files.writeString(marker, "");
        Files.setLastModifiedTime(marker, FileTime.from(Instant.now().minus(Duration.ofHours(13))));

        assertEquals(0, runEntrypoint());

        String calls = Files.readString(log);
        assertTrue(calls.contains("docker start cid-w1\n") && calls.contains("docker start cid-w2\n")
                && calls.contains("docker start cid-app\n"), calls);
        assertEquals("worker\napp\n", Files.readString(backups.resolve("web/.stopped")),
                "neuspjelo pokretanje: popis ostaje za sljedeći backup");
        assertTrue(calls.contains("supercronic -inotify"), "scheduler se pokreće i kad oporavak ne uspije");
    }
}
