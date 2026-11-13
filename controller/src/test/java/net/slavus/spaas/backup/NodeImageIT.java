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
        Out o = docker(300, "build", "--network", "host", "-t", SpaasImages.node(), CONTEXT.toString());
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
        return docker(60, "run", "--rm", "--entrypoint", "bash", SpaasImages.node(), "-c", script);
    }

    @Test
    void tagJeIsprAvan() throws Exception {
        assertEquals("ghcr.io/slavus/spaas-node:0.6.0", SpaasImages.node());
        assertEquals(0, docker(30, "image", "inspect", SpaasImages.node()).code);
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
            Out c = docker(20, "run", "--rm", "--pull", "never", "-v", vol + ":/d", SpaasImages.node(),
                    "sqlite3", "/d/x.db", "create table t(x); insert into t values (7);");
            assertEquals(0, c.code, c.text);
            Out b = docker(20, "run", "--rm", "--pull", "never", "-v", vol + ":/d", SpaasImages.node(),
                    "sqlite3", "/d/x.db", ".backup '/d/y.db'");
            assertEquals(0, b.code, b.text);
            Out r = docker(20, "run", "--rm", "--pull", "never", "-v", vol + ":/d", SpaasImages.node(),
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
                    SpaasImages.node());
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
                    SpaasImages.node());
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
        Out o = docker(60, "run", "--rm", "-v", FIXTURES + ":/f:ro", "--entrypoint", "bash", SpaasImages.node(), "-c",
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
                    "-v", metrics + ":/var/lib/spaas/metrics", SpaasImages.node(), "spaas-metrics", "run");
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

    /**
     * Agent način (plan 9, Task 7): HMAC bez ključa u argumentima (printf + sha256sum), kolektor s ključem noda šalje uzorke (svakih 5 s) i
     * događaje kontejnera lažnom primatelju na hostu; potpis prolazi {@code AgentAuth}, poslani uzorci se brišu.
     * Ograničenja kontejnera su ista kao u {@code deploy/node/compose.yml}.
     */
    @Test
    void kolektorUAgentNacinuSaljePrimatelju(@TempDir Path tmp) throws Exception {
        assertEquals(0, run("printf x | sha256sum >/dev/null && ! command -v openssl").code, "openssl više nije u imageu");
        String key = "dGVzdC1rbGp1Yy1hZ2VudGEtMzItYmFqdGEtbmFzdW1pY25v";
        Path agent = Files.createDirectories(tmp.resolve("agent"));
        Files.writeString(agent.resolve("key"), key + "\n");
        Files.setPosixFilePermissions(agent.resolve("key"),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        Path metrics = Files.createDirectories(tmp.resolve("metrics"));
        Files.setPosixFilePermissions(metrics, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        List<String[]> got = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<byte[]> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        int[] status = {204};
        com.sun.net.httpserver.HttpServer rx = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        rx.createContext("/", x -> {
            got.add(new String[] {x.getRequestURI().getPath(), x.getRequestHeaders().getFirst("X-Spaas-Node"),
                    x.getRequestHeaders().getFirst("X-Spaas-Timestamp"),
                    x.getRequestHeaders().getFirst("X-Spaas-Signature")});
            bodies.add(x.getRequestBody().readAllBytes());
            x.sendResponseHeaders(status[0], -1);
            x.close();
        });
        rx.start();
        String name = "spaas-metrics-agent-it-" + System.nanoTime();
        String probe = "spaas-agent-it-probe-" + System.nanoTime();
        try {
            Out s = docker(60, "run", "-d", "--name", name, "--network", "host", "--memory", "96m", "--cpus", "0.25",
                    "--pids-limit", "64", "--read-only", "--tmpfs", "/tmp:size=16m", "--cap-drop", "ALL",
                    "--cap-add", "DAC_READ_SEARCH", "--security-opt", "label=disable",
                    "--security-opt", "no-new-privileges:true",
                    "-e", "SPAAS_BASE=" + tmp, "-e", "SPAAS_METRICS_INTERVAL=5", "-e", "SPAAS_NODE=n1",
                    "-e", "SPAAS_AGENT_URL=http://127.0.0.1:" + rx.getAddress().getPort(),
                    "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v", "/:/host:ro,rslave",
                    "-v", agent + ":/etc/spaas/agent:ro",
                    "-v", metrics + ":/var/lib/spaas/metrics", SpaasImages.node(), "spaas-metrics", "run");
            assertEquals(0, s.code, s.text);
            Thread.sleep(2000);
            // kontejner s oznakom compose projekta: start i die
            Out p = docker(60, "run", "--name", probe, "--label", "com.docker.compose.project=agent-it",
                    "--label", "com.docker.compose.service=probe", "--entrypoint", "true", SpaasImages.node());
            assertEquals(0, p.code, p.text);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            while (System.nanoTime() < end && (got.stream().filter(g -> g[0].endsWith("/samples")).count() < 2
                    || got.stream().noneMatch(g -> g[0].endsWith("/events")))) {
                Thread.sleep(500);
            }
            net.slavus.spaas.agent.AgentAuth auth = new net.slavus.spaas.agent.AgentAuth(
                    n -> new net.slavus.spaas.agent.AgentAuth.NodeInfo(true, "127.0.0.1"),
                    n -> key.getBytes(StandardCharsets.UTF_8));
            long now = java.time.Instant.now().getEpochSecond();
            int samples = 0;
            List<net.slavus.spaas.agent.DockerEvent> events = new ArrayList<>();
            for (int i = 0; i < got.size(); i++) {
                String[] g = got.get(i);
                assertEquals("n1", g[1]);
                assertEquals(net.slavus.spaas.agent.AgentAuth.Result.OK,
                        auth.verify("n1", g[2], g[3], bodies.get(i), "127.0.0.1", now), String.join(" ", g));
                if (g[0].equals("/agent/v1/samples")) {
                    samples++;
                    byte[] gz = java.util.Base64.getDecoder().decode(new String(bodies.get(i), StandardCharsets.US_ASCII));
                    try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
                        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        assertTrue(text.startsWith("@sample ") && text.contains("@ps"), text);
                    }
                } else {
                    assertEquals("/agent/v1/events", g[0]);
                    events.addAll(net.slavus.spaas.agent.AgentEvents.parse(bodies.get(i)));
                }
            }
            assertTrue(samples >= 2, "uzorci svakih 5 s: " + samples);
            assertTrue(events.stream().anyMatch(e -> e.action().equals("die") && "agent-it".equals(e.project())),
                    events.toString());
            // poslani uzorci se brišu (ostaje najviše onaj koji se upravo šalje)
            assertTrue(files(metrics).size() <= 1, files(metrics).toString());
            // provjera dosega iz posla promjene načina (NodeModeService.probeCommand): busybox wget ispisuje 401
            status[0] = 401;
            Out reach = docker(30, "exec", name, "timeout", "8", "wget", "-T", "5", "-O", "/dev/null", "--post-data=",
                    "http://127.0.0.1:" + rx.getAddress().getPort() + "/agent/v1/events");
            assertTrue(reach.code != 0 && reach.text.matches("(?s).*\\b401\\b.*"), reach.text);
            Out refused = docker(30, "exec", name, "timeout", "8", "wget", "-T", "5", "-O", "/dev/null",
                    "--post-data=", "http://127.0.0.1:9/agent/v1/events");
            assertTrue(refused.code != 0 && !refused.text.matches("(?s).*\\b401\\b.*"), refused.text);
            long t0 = System.nanoTime();
            assertEquals(0, docker(30, "stop", name).code);
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(8), "kolektor ne reagira na SIGTERM");
            Out ps = docker(30, "ps", "-a", "--filter", "name=" + name, "--format", "{{.Status}}");
            assertTrue(ps.text.startsWith("Exited (0)"), ps.text);
        } finally {
            rx.stop(0);
            docker(30, "rm", "-f", name);
            docker(30, "rm", "-f", probe);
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
