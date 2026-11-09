package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.SpaasImages;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Gradi {@code images/node} i provjerava alate koje skripte backupa trebaju te raspored (supercronic). */
class NodeImageIT {

    private static final Path CONTEXT = Path.of("..", "images", "node").toAbsolutePath().normalize();

    private record Out(int code, String text) {}

    @BeforeAll
    static void build() throws Exception {
        Out o = docker(300, "build", "--network", "host", "-t", SpaasImages.NODE, CONTEXT.toString());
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

    private static Out run(String script) throws Exception {
        return docker(60, "run", "--rm", "--entrypoint", "bash", SpaasImages.NODE, "-c", script);
    }

    @Test
    void tagJeIsprAvan() throws Exception {
        assertEquals("spaas/node:0.4.0", SpaasImages.NODE);
        assertEquals(0, docker(30, "image", "inspect", SpaasImages.NODE).code);
    }

    @Test
    void alatiIzBrief() throws Exception {
        for (String c : List.of("restic version", "docker compose version", "sqlite3 --version",
                "supercronic -test /dev/null")) {
            Out o = run(c);
            assertEquals(0, o.code, c + ": " + o.text);
        }
    }

    @Test
    void sviAlatiKojeSkriptaKoristi() throws Exception {
        String script = String.join("; ",
                "bash --version >/dev/null",
                "flock --version >/dev/null",
                "jq --version >/dev/null",
                "rsync --version >/dev/null",
                "zstd --version >/dev/null",
                "docker --version >/dev/null",
                "find --version | grep -q GNU",
                "xargs --version | grep -q GNU",
                "du --version | grep -q GNU",
                "date --version | grep -q GNU",
                "printf x | sha256sum -z >/dev/null",
                // restic sftp.command (SFTP cilj): OpenSSH klijent s opcijama iz SftpTarget.sshCommand
                "ssh -V 2>&1 | grep -q OpenSSH",
                SftpTarget.parse("sftp:u1@u1.your-storagebox.de:/spaas").sshCommand().replaceFirst("^ssh ", "ssh -G ")
                        + " | grep -qx 'stricthostkeychecking true'",
                "echo tools-ok");
        Out o = run(script);
        assertEquals(0, o.code, o.text);
        assertTrue(o.text.contains("tools-ok"), o.text);
    }

    @Test
    void sqliteBackupRadi() throws Exception {
        Out o = run("cd /tmp && sqlite3 a.db 'create table t(x); insert into t values (1);'"
                + " && sqlite3 a.db \".backup /tmp/b.db\" && sqlite3 b.db 'select x from t'");
        assertEquals(0, o.code, o.text);
        assertEquals("1", o.text.strip());
    }

    /** Točno kao pomoćni kontejner iz BackupPlanner.sqliteStep: zadani entrypoint, naredba kao argumenti. */
    @Test
    void pomocniSqliteKontejnerSZadanimEntrypointom() throws Exception {
        String vol = "spaas-node-it-vol-" + System.nanoTime();
        try {
            assertEquals(0, docker(30, "volume", "create", vol).code);
            Out c = docker(20, "run", "--rm", "--pull", "never", "-v", vol + ":/d", SpaasImages.NODE,
                    "sqlite3", "/d/x.db", "create table t(x); insert into t values (7);");
            assertEquals(0, c.code, c.text);
            Out b = docker(20, "run", "--rm", "--pull", "never", "-v", vol + ":/d", SpaasImages.NODE,
                    "sqlite3", "/d/x.db", ".backup '/d/y.db'");
            assertEquals(0, b.code, b.text);
            Out r = docker(20, "run", "--rm", "--pull", "never", "-v", vol + ":/d", SpaasImages.NODE,
                    "sqlite3", "/d/y.db", "select x from t");
            assertEquals("7", r.text.strip());
        } finally {
            docker(30, "volume", "rm", "-f", vol);
        }
    }

    @Test
    void cronIzvodiPosao(@TempDir Path tmp) throws Exception {
        Path crontab = tmp.resolve("crontab");
        Files.writeString(crontab, "* * * * * echo ok > /tmp/x\n");
        String name = "spaas-node-it-" + System.nanoTime();
        try {
            Out s = docker(60, "run", "-d", "--name", name, "-v", crontab + ":/etc/spaas/backup/crontab:ro",
                    SpaasImages.NODE);
            assertEquals(0, s.code, s.text);
            Out last = null;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < end) {
                Thread.sleep(5000);
                last = docker(30, "exec", name, "cat", "/tmp/x");
                if (last.code == 0) {
                    break;
                }
            }
            assertTrue(last != null && last.code == 0, "cron nije izvršio posao: " + (last == null ? "" : last.text));
            assertEquals("ok", last.text.strip());
        } finally {
            docker(30, "rm", "-f", name);
        }
    }

    @Test
    void prazanCrontabIHealthcheck() throws Exception {
        String name = "spaas-node-it-empty-" + System.nanoTime();
        try {
            // bez montiranog crontaba entrypoint pravi prazan; kontejner mora ostati živ i postati healthy
            Out s = docker(60, "run", "-d", "--name", name, "--health-interval", "2s", "--health-start-period", "1s",
                    SpaasImages.NODE);
            assertEquals(0, s.code, s.text);
            String status = "";
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < end && !status.equals("healthy")) {
                Thread.sleep(2000);
                status = docker(30, "inspect", "-f", "{{.State.Health.Status}}", name).text.strip();
            }
            assertEquals("healthy", status);
        } finally {
            docker(30, "rm", "-f", name);
        }
    }
}
