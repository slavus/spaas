package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertEquals("spaas/node:0.5.0", SpaasImages.NODE);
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

    // ---- kolektor metrika spaas-metrics (plan 8, Task 3) ----

    private static final Path FIXTURES = Path.of("src", "test", "resources", "metrics").toAbsolutePath();

    /** Awk u imageu je busybox; zbrajanje Caddy /metrics mora dati isto što i fixture (napravljen gawkom). */
    @Test
    void kolektorBusyboxAwkZbrajaCaddy() throws Exception {
        Out o = docker(60, "run", "--rm", "-v", FIXTURES + ":/f:ro", "--entrypoint", "bash", SpaasImages.NODE, "-c",
                "readlink -f \"$(command -v awk)\"; printf 'shop.example.com\\nblog.example.com\\n' > /tmp/h; "
                        + "spaas-metrics caddy-agg /tmp/h < /f/caddy-2.11-raw.txt > /tmp/agg"
                        + " && cmp /tmp/agg /f/caddy-2.11-agg.txt && echo agg-ok");
        assertEquals(0, o.code, o.text);
        assertTrue(o.text.contains("busybox"), "awk u imageu: " + o.text);
        assertTrue(o.text.contains("agg-ok"), o.text);
    }

    /**
     * Kolektor kao u {@code deploy/node/compose.yml} (host mreža, read-only korijen, bez sposobnosti osim
     * DAC_READ_SEARCH, label=disable, granice memorije i CPU-a, {@code /:/host:ro,rslave}, docker.sock) uz vlastiti
     * Caddy bez objavljenih portova: uzorci se pišu svakih 5 s, {@code read} ih vraća u formatu koji SampleParser
     * čita, Caddy /metrics stiže kroz {@code docker compose exec} (nepoznat host pod {@code _other}), a
     * {@code docker stop} kolektor zaustavlja odmah (trap, ne istek od 10 s).
     */
    @Test
    void kolektorPiseUzorkeKaoNaNodeu(@TempDir Path tmp) throws Exception {
        long id = System.nanoTime();
        String project = "spaas-mit-caddy-" + id;
        String name = "spaas-metrics-it-" + id;
        Path caddy = Files.createDirectories(tmp.resolve("caddy/conf"));
        Files.writeString(caddy.resolve("Caddyfile"), """
                {
                	admin localhost:2019
                	metrics {
                		per_host
                	}
                	auto_https off
                }

                http://shop.it.local:18080 {
                	respond "ok"
                }
                """);
        // kolektor ulazi samo u spaas Caddy (image spaas/caddy): lokalni caddy:2-alpine pod privremenim tagom
        String caddyImage = "spaas/caddy:metrics-it-" + id;
        Path compose = tmp.resolve("caddy/compose.yml");
        Files.writeString(compose, "name: " + project + "\nservices:\n  caddy:\n    image: " + caddyImage + "\n"
                + "    volumes:\n      - ./conf:/etc/caddy:ro\n");
        Path base = Files.createDirectories(tmp.resolve("base/shop/_data"));
        Files.writeString(base.resolve("x"), "x".repeat(10000));
        Path metrics = Files.createDirectories(tmp.resolve("metrics"));
        Files.setPosixFilePermissions(metrics, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        try {
            assertEquals(0, docker(30, "tag", "caddy:2-alpine", caddyImage).code);
            Out up = docker(120, "compose", "-f", compose.toString(), "up", "-d", "--pull", "never");
            assertEquals(0, up.code, up.text);
            String cfile = compose.toString();
            for (String host : List.of("shop.it.local", "evil.invalid")) {
                Out w = waitFor(() -> docker(30, "compose", "-f", cfile, "exec", "-T", "caddy", "wget", "-qO-",
                        "--header", "Host: " + host, "http://127.0.0.1:18080/"), 30);
                assertTrue(w.code == 0 || host.equals("evil.invalid"), w.text);
            }
            Out s = docker(60, "run", "-d", "--name", name, "--network", "host", "--memory", "96m", "--cpus", "0.25",
                    "--pids-limit", "64", "--read-only", "--tmpfs", "/tmp:size=16m", "--cap-drop", "ALL",
                    "--cap-add", "DAC_READ_SEARCH", "--security-opt", "label=disable",
                    "--security-opt", "no-new-privileges:true",
                    "-e", "SPAAS_BASE=" + tmp.resolve("base"), "-e", "SPAAS_METRICS_INTERVAL=5",
                    "-e", "SPAAS_CADDY_COMPOSE=" + compose,
                    "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v", "/:/host:ro,rslave",
                    "-v", metrics + ":/var/lib/spaas/metrics", SpaasImages.NODE, "spaas-metrics", "run");
            assertEquals(0, s.code, s.text);
            String cid = s.text.strip().substring(0, 12);

            List<net.slavus.spaas.metrics.Sample> samples = new ArrayList<>();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            String raw = "";
            while (System.nanoTime() < end
                    && (samples.size() < 2 || samples.stream().noneMatch(x -> x.du() != null))) {
                Thread.sleep(3000);
                Out r = docker(30, "exec", name, "spaas-metrics", "read", "0");
                assertEquals(0, r.code, r.text);
                raw = r.text;
                samples = decode(r.text);
            }
            assertTrue(samples.size() >= 2, raw + "\n" + docker(10, "logs", name).text);
            String first = files(metrics).get(0);
            String text = Files.readString(metrics.resolve(first));
            assertFalse(text.contains("@err"), text);

            var last = samples.get(samples.size() - 1);
            assertTrue(samples.stream().skip(1).allMatch(x -> x.ts() % 5 == 0),
                    "poravnato na višekratnik intervala: " + samples.stream().map(x -> x.ts()).toList());
            assertTrue(last.cpu() != null && last.memTotal() > 0 && !last.net().isEmpty(), last.toString());
            assertTrue(last.fs().stream().anyMatch(f -> f.mount().equals("/host") && f.total() > 0 && f.avail() >= 0
                    && f.used() + f.avail() <= f.total()), last.fs()
                    .toString());
            // @ps ima samo compose kontejnere: kolektor ovdje radi s docker run, pa ga nema
            assertTrue(last.ps().stream().noneMatch(p -> p.id().equals(cid)), last.ps().toString());
            var caddyPs = last.ps().stream().filter(p -> project.equals(p.project()) && "caddy".equals(p.service()))
                    .findFirst().orElseThrow(() -> new AssertionError(last.ps().toString()));
            assertTrue(last.stats().containsKey(caddyPs.id()), "ID iz docker stats = ID iz docker ps: " + last.stats());
            assertTrue(last.caddy() != null && last.caddy().hosts().containsKey("shop.it.local"), text);
            assertTrue(last.caddy().hosts().keySet().stream().allMatch(h -> h.equals("shop.it.local")
                    || h.equals("_other")), last.caddy().hosts().keySet().toString());
            assertTrue(samples.stream().anyMatch(x -> x.du() != null && x.du().data().getOrDefault("shop", 0L)
                    >= 10000), samples.toString());

            // potvrda: read <ts> briše potvrđene
            Out ack = docker(30, "exec", name, "spaas-metrics", "read", String.valueOf(last.ts()));
            assertTrue(ack.text.startsWith("spaas-metrics 1 0\n"), ack.text);
            assertTrue(files(metrics).stream().allMatch(f -> Long.parseLong(f.replace(".smp", "")) > last.ts()),
                    files(metrics).toString());

            Out health = docker(30, "exec", name, "spaas-metrics", "health");
            assertEquals(0, health.code, health.text);
            long t0 = System.nanoTime();
            assertEquals(0, docker(30, "stop", name).code);
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(8), "kolektor ne reagira na SIGTERM");
        } finally {
            docker(30, "rm", "-f", name);
            docker(60, "compose", "-f", compose.toString(), "down", "-t", "1");
            docker(30, "rmi", caddyImage);
        }
    }

    private interface Call {
        Out call() throws Exception;
    }

    private static Out waitFor(Call c, int seconds) throws Exception {
        Out last = c.call();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (last.code != 0 && System.nanoTime() < end) {
            Thread.sleep(1000);
            last = c.call();
        }
        return last;
    }

    private static List<String> files(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".smp")).sorted().toList();
        }
    }

    private static List<net.slavus.spaas.metrics.Sample> decode(String read) throws IOException {
        List<String> lines = read.lines().toList();
        assertTrue(lines.size() == 2 && lines.get(0).matches("spaas-metrics 1 \\d+"), read);
        List<net.slavus.spaas.metrics.Sample> out = new ArrayList<>();
        if (lines.get(1).isEmpty()) return out;
        byte[] gz = java.util.Base64.getDecoder().decode(lines.get(1));
        net.slavus.spaas.metrics.SampleParser p = new net.slavus.spaas.metrics.SampleParser();
        try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(new java.util.zip.GZIPInputStream(
                new java.io.ByteArrayInputStream(gz)), StandardCharsets.UTF_8))) {
            p.parse(in, out::add);
        }
        assertEquals(0, p.skippedLines(), read);
        return out;
    }
}
