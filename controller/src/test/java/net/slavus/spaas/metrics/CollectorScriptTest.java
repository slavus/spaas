package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Kolektor {@code images/node/spaas-metrics} s lokalnim bashom, awkom i coreutilsima (u imageu su isti alati uz
 * busybox awk; to provjerava {@code backup.NodeImageIT}). Docker se zamjenjuje skriptom na PATH-u.
 */
class CollectorScriptTest {

    static final Path SCRIPT = Path.of("..", "images", "node", "spaas-metrics").toAbsolutePath().normalize();
    static final Path FIXTURES = Path.of("src", "test", "resources", "metrics");

    @TempDir Path tmp;

    record Out(int code, String stdout, String stderr) {}

    @BeforeAll
    static void tools() {
        for (String t : List.of("bash", "awk", "gzip", "base64", "find", "timeout", "nice", "df", "du")) {
            Assumptions.assumeTrue(onPath(t), t + " nije dostupan");
        }
    }

    static boolean onPath(String tool) {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(":")) {
            if (Files.isExecutable(Path.of(dir, tool))) return true;
        }
        return false;
    }

    Out run(Map<String, String> env, byte[] stdin, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().keySet().removeIf(k -> k.startsWith("SPAAS_"));
        pb.environment().put("SPAAS_METRICS_DIR", tmp.resolve("metrics").toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        CompletableFuture<byte[]> out = CompletableFuture.supplyAsync(() -> read(p.getInputStream()));
        CompletableFuture<byte[]> err = CompletableFuture.supplyAsync(() -> read(p.getErrorStream()));
        try (var in = p.getOutputStream()) {
            if (stdin != null) in.write(stdin);
        }
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "spaas-metrics " + String.join(" ", args));
        return new Out(p.exitValue(), new String(out.get(), StandardCharsets.UTF_8),
                new String(err.get(), StandardCharsets.UTF_8));
    }

    private static byte[] read(java.io.InputStream in) {
        try {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    Path hostsFile(String... hosts) throws Exception {
        Path f = tmp.resolve("hosts");
        Files.writeString(f, String.join("\n", hosts) + "\n");
        return f;
    }

    // ---- statička provjera ----

    @Test
    void bashSyntax() throws Exception {
        Process p = new ProcessBuilder("bash", "-n", SCRIPT.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        assertTrue(Files.isExecutable(SCRIPT), "spaas-metrics mora biti izvršna (0755)");
    }

    /**
     * Kolektor radi na preuzetim serverima pored tuđih kontejnera: od Dockera smije samo čitati ({@code ps},
     * {@code stats}) i {@code compose exec} u Caddy edgea zbog {@code /metrics}. Ništa što pokreće, zaustavlja,
     * briše ili mijenja kontejnere, i nikakav slušatelj.
     */
    @Test
    void scriptNeverMutatesContainers() throws Exception {
        Pattern docker = Pattern.compile("\\bdocker\\s+(compose\\s+-f\\s+\\S+\\s+)?([a-z-]+)");
        List<String> used = new ArrayList<>();
        for (String line : Files.readAllLines(SCRIPT)) {
            String code = line.strip();
            if (code.startsWith("#")) continue;
            assertFalse(code.matches(".*\\b(nc|socat|ncat)\\b.*") || code.contains(" -l "), line);
            Matcher m = docker.matcher(code);
            while (m.find()) {
                String sub = (m.group(1) == null ? "" : "compose ") + m.group(2);
                used.add(sub);
                assertTrue(List.of("ps", "stats", "events", "compose exec").contains(sub), "zabranjena naredba: " + line);
            }
            assertFalse(code.matches(".*\\bdocker\\b.*\\b(stop|restart|rm|kill|up|down|start|create|run|pause"
                    + "|unpause|update|rename|prune)\\b.*"), "naredba mijenja kontejnere: " + line);
            if (code.matches(".*\\bdocker\\s+compose\\b.*")) {
                assertTrue(code.contains("exec -T caddy wget -qO- http://127.0.0.1:2019/metrics"), line);
            }
        }
        assertTrue(used.containsAll(List.of("ps", "stats", "events", "compose exec")), used.toString());
        String text = Files.readString(SCRIPT);
        assertFalse(text.contains("2019:2019") || text.contains("-p 2019"), "port 2019 se nikad ne objavljuje");
    }

    // ---- Caddy ----

    /** Isti awk program kao fixture iz Taska 2: sirov Caddy tekst daje zbrojeni (LC_ALL=C sort). */
    @Test
    void awkAggregatesCaddyByHostCodeLe() throws Exception {
        byte[] raw = Files.readAllBytes(FIXTURES.resolve("caddy-2.11-raw.txt"));
        Path hosts = hostsFile("shop.example.com", "blog.example.com");
        Out o = run(Map.of(), raw, "caddy-agg", hosts.toString());
        assertEquals(0, o.code(), o.stderr());
        assertEquals(Files.readString(FIXTURES.resolve("caddy-2.11-agg.txt")), o.stdout());
    }

    /**
     * Caddy bilježi svaki Host zaglavlja (i na HTTPS serveru), pa bi uzorak imao neograničen broj hostova: hostovi
     * kojih nema u Caddyfileu edgea zbrajaju se pod {@code _other}. Labela koja samo završava na {@code host} se ne
     * uzima za host.
     */
    @Test
    void unknownHostsFoldIntoOther() throws Exception {
        String raw = """
                caddy_http_request_duration_seconds_count{code="200",host="shop.example.com",server="srv0"} 10
                caddy_http_request_duration_seconds_count{code="200",host="SHOP.example.com:443",server="srv0"} 1
                caddy_http_request_duration_seconds_count{code="200",host="evil.invalid",server="srv0"} 5
                caddy_http_request_duration_seconds_count{code="404",host="_other",server="srv0"} 2
                caddy_http_request_duration_seconds_count{code="200",xhost="shop.example.com",host="x.invalid"} 3
                caddy_http_request_duration_seconds_bucket{host="evil.invalid",le="0.1",server="srv0"} 5
                caddy_http_request_duration_seconds_bucket{host="other.invalid",xle="9",le="0.1"} 1
                """;
        Out o = run(Map.of(), raw.getBytes(StandardCharsets.UTF_8), "caddy-agg",
                hostsFile("shop.example.com").toString());
        assertEquals(0, o.code(), o.stderr());
        assertEquals("""
                caddy_http_request_duration_seconds_bucket{host="_other",le="0.1"} 6
                caddy_http_request_duration_seconds_count{host="_other",code="200"} 8
                caddy_http_request_duration_seconds_count{host="_other",code="404"} 2
                caddy_http_request_duration_seconds_count{host="shop.example.com",code="200"} 11
                """, o.stdout());

        // bez popisa domena: sve pod _other
        Out none = run(Map.of(), raw.getBytes(StandardCharsets.UTF_8), "caddy-agg");
        assertTrue(none.stdout().lines().allMatch(l -> l.contains("host=\"_other\"")), none.stdout());
    }

    /** Wildcard stranica pokriva točno jednu oznaku (kao Caddy i ConfiguredHosts); takva domena ostaje svoja. */
    @Test
    void wildcardSiteFoldsIntoPatternKey() throws Exception {
        String raw = """
                caddy_http_request_duration_seconds_count{code="200",host="crm.apps.example.com"} 4
                caddy_http_request_duration_seconds_count{code="200",host="erp.apps.example.com"} 5
                caddy_http_request_duration_seconds_count{code="200",host="shop.example.com"} 7
                caddy_http_request_duration_seconds_count{code="200",host="a.b.apps.example.com"} 1
                caddy_http_request_duration_seconds_count{code="200",host="apps.example.com"} 2
                """;
        Out o = run(Map.of(), raw.getBytes(StandardCharsets.UTF_8), "caddy-agg",
                hostsFile("*.apps.example.com", "shop.example.com").toString());
        assertEquals(0, o.code(), o.stderr());
        // poddomene wildcarda su jedna serija pod ključem wildcarda; točna stranica ostaje svoja
        assertEquals("""
                caddy_http_request_duration_seconds_count{host="*.apps.example.com",code="200"} 9
                caddy_http_request_duration_seconds_count{host="_other",code="200"} 3
                caddy_http_request_duration_seconds_count{host="shop.example.com",code="200"} 7
                """, o.stdout());
        java.util.Set<String> known = java.util.Set.of("*.apps.example.com", "shop.example.com");
        for (String h : List.of("crm.apps.example.com", "a.b.apps.example.com", "apps.example.com",
                "shop.example.com")) {
            String key = ConfiguredHosts.key(known, h);
            assertTrue(o.stdout().contains("host=\"" + (key == null ? "_other" : key) + "\""), h);
        }
    }

    /**
     * Servisi su host matcheri u wildcard bloku bazne domene ({@code @web host web.test.local}): njihove domene su točne
     * (svaka svoja serija), a samo ostale poddomene idu pod wildcard. Isto u kontroleru.
     */
    @Test
    void serviceUnderWildcardSiteKeepsOwnSeries() throws Exception {
        Path conf = Files.createDirectories(tmp.resolve("conf-svc"));
        String caddyfile = "*.test.local {\n\ttls internal\n\t@web host web.test.local\n\thandle @web {\n"
                + "\t\treverse_proxy 10.10.0.2:18000\n\t}\n\t@route-bad host bad.test.local\n}\n";
        Files.writeString(conf.resolve("Caddyfile"), caddyfile);
        Out hosts = run(Map.of(), null, "caddy-hosts", conf.toString());
        Path hostsFile = tmp.resolve("hosts-svc");
        Files.writeString(hostsFile, hosts.stdout());
        String raw = """
                caddy_http_request_duration_seconds_count{code="200",host="web.test.local"} 201
                caddy_http_request_duration_seconds_count{code="502",host="bad.test.local"} 21
                caddy_http_request_duration_seconds_count{code="404",host="scan1.test.local"} 3
                caddy_http_request_duration_seconds_count{code="404",host="scan2.test.local"} 4
                """;
        Out o = run(Map.of(), raw.getBytes(StandardCharsets.UTF_8), "caddy-agg", hostsFile.toString());
        assertEquals(0, o.code(), o.stderr());
        assertEquals("""
                caddy_http_request_duration_seconds_count{host="*.test.local",code="404"} 7
                caddy_http_request_duration_seconds_count{host="bad.test.local",code="502"} 21
                caddy_http_request_duration_seconds_count{host="web.test.local",code="200"} 201
                """, o.stdout());
        java.util.Set<String> controller = ConfiguredHosts.patterns(caddyfile, Map.of());
        for (String h : List.of("web.test.local", "bad.test.local", "scan1.test.local")) {
            String key = ConfiguredHosts.key(controller, h);
            assertTrue(o.stdout().contains("host=\"" + key + "\""), h + " → " + key);
        }
    }

    /** Nasumične poddomene wildcard stranice (skeneri) ne pune granicu domena: jedna serija, bez @err caddy. */
    @Test
    void manyRandomSubdomainsAreOneSeries() throws Exception {
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            raw.append("caddy_http_request_duration_seconds_count{code=\"404\",host=\"x").append(i)
                    .append(".apps.example.com\"} 1\n");
        }
        Out o = run(Map.of(), raw.toString().getBytes(StandardCharsets.UTF_8), "caddy-agg",
                hostsFile("*.apps.example.com").toString());
        assertEquals(0, o.code(), o.stdout());
        assertEquals("caddy_http_request_duration_seconds_count{host=\"*.apps.example.com\",code=\"404\"} 3000\n",
                o.stdout());
    }

    /** Više od 2000 konfiguriranih domena (kao CaddyCounters.MAX_HOSTS) daje grešku (@err caddy). */
    @Test
    void tooManyHostsFails() throws Exception {
        StringBuilder raw = new StringBuilder();
        String[] known = new String[CaddyCounters.MAX_HOSTS + 1];
        for (int i = 0; i <= CaddyCounters.MAX_HOSTS; i++) {
            known[i] = "h" + i + ".example.com";
            raw.append("caddy_http_request_duration_seconds_count{code=\"200\",host=\"h").append(i)
                    .append(".example.com\"} 1\n");
        }
        Out o = run(Map.of(), raw.toString().getBytes(StandardCharsets.UTF_8), "caddy-agg",
                hostsFile(known).toString());
        assertEquals(3, o.code(), o.stdout());
        assertEquals("", o.stdout());
    }

    /** Odrezan ili oštećen redak ne daje djelomičan zbroj nego grešku (uzorak tada ima @err caddy). */
    @Test
    void damagedCaddyValueFails() throws Exception {
        String raw = "caddy_http_request_duration_seconds_count{code=\"200\",host=\"_other\"} 1\n"
                + "caddy_http_request_duration_seconds_count{code=\"200\",host=\"_other\"} 1.2.3x\n";
        Out o = run(Map.of(), raw.getBytes(StandardCharsets.UTF_8), "caddy-agg");
        assertNotEquals(0, o.code());
    }

    /**
     * Domene iz {@code conf/} edgea (Caddyfile i uvezene datoteke, bez kandidata {@code *.new}) su iste kao one koje
     * kontroler čita iz gita ({@link ConfiguredHosts#patterns}).
     */
    @Test
    void caddyHostsFromCaddyfile() throws Exception {
        Path conf = Files.createDirectories(tmp.resolve("conf"));
        Files.createDirectories(conf.resolve("sites"));
        Path caddyfile = conf.resolve("Caddyfile");
        String imported = "*.apps.example.org, app.example.org:443 {\n\trespond \"x\"\n}\n";
        Files.writeString(conf.resolve("sites/app.caddy"), imported);
        String fragment = "reverse_proxy x:80 {\n\tlb_policy first\n}\n";
        Files.writeString(conf.resolve("frag.caddy"), fragment);
        Files.writeString(conf.resolve("Caddyfile.new"), "kandidat.example.com {\n}\n");
        Files.writeString(caddyfile, """
                # spaas: generirano iz gita.
                {
                	email admin@test.local
                	admin localhost:2019
                	metrics {
                		per_host
                	}
                }

                (zajednicko) {
                	encode gzip
                }

                *.test.local {
                	tls internal
                	@spaas host spaas.test.local
                	handle @spaas {
                		reverse_proxy spaas-controller-1:8080 {
                			header_up Host {host}
                		}
                	}
                	@shop host shop.test.local
                	handle @shop {
                		reverse_proxy shop-web-1:8080
                	}
                	@multi {
                		host a.test.local b.test.local
                	}
                	handle {
                		abort
                	}
                }

                Blog.Example.com, https://www.blog.example.com:443 {
                	reverse_proxy blog-web-1:2368
                }

                localhost, :8080, 10.0.0.1 {
                	respond "lokalno"
                }
                """);
        Out o = run(Map.of(), null, "caddy-hosts", conf.toString());
        assertEquals(0, o.code(), o.stderr());
        List<String> node = o.stdout().lines().toList();
        // host matcheri (servisi u wildcard bloku) su točne domene: svaka svoja serija, ne pod wildcardom
        assertEquals(List.of("*.apps.example.org", "*.test.local", "a.test.local", "app.example.org", "b.test.local",
                "blog.example.com", "shop.test.local", "spaas.test.local", "www.blog.example.com"), node);
        java.util.Set<String> controller = ConfiguredHosts.patterns(Files.readString(caddyfile),
                Map.of("caddy/conf/sites/app.caddy", imported, "caddy/conf/frag.caddy", fragment));
        assertEquals(new java.util.TreeSet<>(controller), new java.util.TreeSet<>(node),
                "kolektor i kontroler broje iste domene");
    }

    // ---- read ----

    private void samples(long from, long to) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("metrics"));
        for (long ts = from; ts <= to; ts++) {
            Files.writeString(dir.resolve(ts + ".smp"), "@sample " + ts + " 1\n@load\n0.1 0.1 0.1 1/1 1\n@end\n");
        }
    }

    private static List<Sample> decode(String line) throws Exception {
        byte[] gz = Base64.getDecoder().decode(line.strip());
        List<Sample> out = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new ByteArrayInputStream(gz)), StandardCharsets.UTF_8))) {
            SampleParser p = new SampleParser();
            p.parse(in, out::add);
            assertEquals(0, p.skippedLines());
        }
        return out;
    }

    @Test
    void readDeletesAckedAndPrintsAtMost40() throws Exception {
        samples(1, 50);
        Out o = run(Map.of(), null, "read", "10");
        assertEquals(0, o.code(), o.stderr());
        List<String> lines = o.stdout().lines().toList();
        assertEquals(2, lines.size(), o.stdout());
        assertEquals("spaas-metrics 1 0", lines.get(0));
        List<Sample> got = decode(lines.get(1));
        assertEquals(40, got.size());
        assertEquals(11, got.get(0).ts());
        assertEquals(50, got.get(39).ts());
        try (var s = Files.list(tmp.resolve("metrics"))) {
            assertEquals(40, s.count(), "potvrđeni (ts <= 10) su obrisani");
        }

        // zaostatak: 40 odjednom, ostatak se javlja kao preostalo
        samples(51, 100);
        Out next = run(Map.of(), null, "read", "20");
        List<String> l2 = next.stdout().lines().toList();
        assertEquals("spaas-metrics 1 40", l2.get(0));
        List<Sample> got2 = decode(l2.get(1));
        assertEquals(21, got2.get(0).ts());
        assertEquals(60, got2.get(39).ts());

        // ponovljeno čitanje istog kursora daje iste uzorke (idempotentno)
        Out again = run(Map.of(), null, "read", "20");
        assertEquals(next.stdout(), again.stdout());
    }

    @Test
    void readWithoutSamples() throws Exception {
        Out missing = run(Map.of(), null, "read", "0");
        assertEquals(0, missing.code(), missing.stderr());
        assertEquals("spaas-metrics 1 0\n\n", missing.stdout());
        samples(1, 3);
        Out acked = run(Map.of(), null, "read", "3");
        assertEquals("spaas-metrics 1 0\n\n", acked.stdout());
        Out bad = run(Map.of(), null, "read", "1; rm -rf /");
        assertNotEquals(0, bad.code());
    }

    @Test
    void readOutputParsesWithSampleParser() throws Exception {
        String text = Files.readString(FIXTURES.resolve("sample-node.smp"));
        Path dir = Files.createDirectories(tmp.resolve("metrics"));
        int second = text.indexOf("@sample 1800000015");
        Files.writeString(dir.resolve("1800000000.smp"), text.substring(0, second));
        Files.writeString(dir.resolve("1800000015.smp"), text.substring(second));
        Out o = run(Map.of(), null, "read", "0");
        List<Sample> got = decode(o.stdout().lines().toList().get(1));
        assertEquals(SampleParserTest.parseResource("sample-node.smp"), got);
    }

    // ---- uzorak ----

    /** Lažni /proc, korijen hosta i docker na PATH-u. */
    private Map<String, String> fakeNode(String dockerScript) throws Exception {
        Path proc = Files.createDirectories(tmp.resolve("proc/net"));
        Files.writeString(tmp.resolve("proc/stat"), "cpu  4705 150 1120 16250 520 0 30 0 0 0\ncpu0 1 2 3 4 5 6 7 8\n");
        Files.writeString(tmp.resolve("proc/loadavg"), "0.52 0.48 0.40 1/123 4567\n");
        Files.writeString(tmp.resolve("proc/meminfo"),
                "MemTotal:        2048000 kB\nMemFree:          100 kB\nMemAvailable:    1024000 kB\n");
        Files.writeString(proc.resolve("dev"), """
                Inter-|   Receive                                                |  Transmit
                 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                  eth0: 5000000    4000    0    0    0     0          0         0  2000000    3000    0    0    0     0       0          0
                docker0:  700    1    0    0    0     0          0         0      700    1    0    0    0     0       0          0
                vethab12: 800    1    0    0    0     0          0         0      800    1    0    0    0     0       0          0
                br-1a2b3c:900    1    0    0    0     0          0         0      900    1    0    0    0     0       0          0
                """);
        Path host = tmp.resolve("host");
        Files.createDirectories(host.resolve("srv/shop/_data"));
        Files.writeString(host.resolve("srv/shop/_data/a"), "x".repeat(5000));
        Files.createDirectories(host.resolve("srv/caddy/conf"));
        Files.writeString(host.resolve("srv/caddy/conf/Caddyfile"), "shop.example.com {\n}\n");
        Files.writeString(host.resolve("srv/caddy/compose.yml"),
                "name: caddy\nservices:\n  caddy:\n    image: spaas/caddy:0.5.0\n");
        Files.createDirectories(host.resolve("backups/shop"));
        Files.writeString(host.resolve("backups/shop/b"), "y".repeat(3000));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path docker = bin.resolve("docker");
        Files.writeString(docker, "#!/usr/bin/env bash\n" + dockerScript);
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwxr-xr-x"));
        Map<String, String> env = new HashMap<>();
        env.put("PATH", bin + ":" + System.getenv("PATH"));
        env.put("SPAAS_PROC", tmp.resolve("proc").toString());
        env.put("SPAAS_HOST_ROOT", host.toString());
        env.put("SPAAS_BASE", "/srv");
        return env;
    }

    private Sample onlySample() throws Exception {
        Path dir = tmp.resolve("metrics");
        List<Path> files;
        try (var s = Files.list(dir)) {
            files = s.filter(p -> p.getFileName().toString().endsWith(".smp")).toList();
        }
        assertEquals(1, files.size(), files.toString());
        List<Sample> out = new ArrayList<>();
        SampleParser p = new SampleParser();
        try (BufferedReader in = Files.newBufferedReader(files.get(0))) {
            p.parse(in, out::add);
        }
        assertEquals(0, p.skippedLines(), Files.readString(files.get(0)));
        assertEquals(1, out.size(), Files.readString(files.get(0)));
        return out.get(0);
    }

    private String onlySampleText() throws Exception {
        try (var s = Files.list(tmp.resolve("metrics"))) {
            return Files.readString(s.filter(p -> p.getFileName().toString().endsWith(".smp")).findFirst()
                    .orElseThrow());
        }
    }

    @Test
    void onceWritesParsableSample() throws Exception {
        Map<String, String> env = fakeNode("""
                case "$1" in
                  ps) [[ "$*" == *"--filter label=com.docker.compose.project"* ]] || exit 7
                    printf 'a1b2c3d4e5f6\\tshop-web-1\\trunning\\tshop\\tweb\\nd4e5f6a1b2c3\\told-thing\\texited\\t\\t\\n' ;;
                  stats) printf 'a1b2c3d4e5f6\\t2.00%%\\t13MiB / 256MiB\\n' ;;
                  compose) cat <<'EOF'
                caddy_http_request_duration_seconds_count{code="200",host="shop.example.com"} 7
                caddy_http_request_duration_seconds_count{code="200",host="random.invalid"} 3
                EOF
                    ;;
                  *) exit 9 ;;
                esac
                """);
        env.put("SPAAS_CADDY_COMPOSE", "/srv/caddy/compose.yml");
        Out o = run(env, null, "once");
        assertEquals(0, o.code(), o.stderr());

        Sample s = onlySample();
        assertNotNull(s.cpu());
        assertEquals(2048000L * 1024, s.memTotal());
        assertEquals(0.52, s.load1());
        assertEquals(List.of(tmp.resolve("host").toString(), tmp.resolve("host/srv").toString(),
                tmp.resolve("host/backups").toString()), s.fs().stream().map(Sample.Fs::mount).toList());
        assertTrue(s.fs().get(0).total() > 0);
        assertTrue(s.fs().stream().allMatch(f -> f.avail() >= 0 && f.used() + f.avail() <= f.total()),
                "df stupac slobodno: " + s.fs());
        assertEquals(5000000L, s.net().get("eth0").rx());
        // sučelja kontejnera ne ulaze u uzorak (ni u promet noda)
        assertEquals(java.util.Set.of("eth0"), s.net().keySet());
        // samo compose kontejneri (filtar po oznaci projekta)
        assertTrue(s.errors().isEmpty(), s.errors().toString());
        assertEquals(new Sample.Ps("d4e5f6a1b2c3", "old-thing", "exited", null, null), s.ps().get(1));
        assertEquals(2.0, s.stats().get("a1b2c3d4e5f6").cpuPct());
        assertEquals(7.0, s.caddy().hosts().get("shop.example.com").total());
        assertEquals(3.0, s.caddy().hosts().get("_other").total());
        assertNotNull(s.du());
        assertTrue(s.du().data().get("shop") >= 5000, s.du().toString());
        assertTrue(s.du().backups().get("shop") >= 3000, s.du().toString());
        assertTrue(Files.exists(tmp.resolve("metrics/.heartbeat")));
        assertEquals(0, run(env, null, "health").code());
    }

    /** Caddy iz registryja ({@code ghcr.io/slavus/spaas-caddy:<tag>}) je spaas Caddy kao i lokalni {@code spaas/caddy}. */
    @Test
    void registryCaddyImageIsSpaasCaddy() throws Exception {
        Map<String, String> env = fakeNode("""
                case "$1" in
                  compose) echo 'caddy_http_request_duration_seconds_count{code="200",host="shop.example.com"} 4' ;;
                  *) exit 0 ;;
                esac
                """);
        Files.writeString(tmp.resolve("host/srv/caddy/compose.yml"),
                "name: caddy\nservices:\n  caddy:\n    image: \"" + net.slavus.spaas.SpaasImages.caddy() + "\"\n");
        env.put("SPAAS_CADDY_COMPOSE", "/srv/caddy/compose.yml");
        assertEquals(0, run(env, null, "once").code());
        Sample s = onlySample();
        assertNotNull(s.caddy(), onlySampleText());
        assertEquals(4.0, s.caddy().hosts().get("shop.example.com").total());
    }

    /**
     * Greška jedne sekcije ne ruši uzorak: sekcija izostaje uz {@code @err}. Caddy greška nikad ne prenosi tekst
     * greške (compose može citirati redak iz .env s tajnom), pa ni nepotpun {@code @caddy}.
     */
    @Test
    void failingSectionGivesErrAndSampleStays() throws Exception {
        Map<String, String> env = fakeNode("""
                case "$1" in
                  ps) printf 'a1b2c3d4e5f6\\tshop-web-1\\trunning\\tshop\\tweb\\n' ;;
                  stats) echo 'Cannot connect to the Docker daemon' >&2; exit 1 ;;
                  compose)
                    echo 'caddy_http_request_duration_seconds_count{code="200",host="_other"} 7'
                    echo 'unexpected character in variable name "DNS_API_TOKEN=tajna123"' >&2
                    exit 1 ;;
                esac
                """);
        env.put("SPAAS_CADDY_COMPOSE", "/srv/caddy/compose.yml");
        Out o = run(env, null, "once");
        assertEquals(0, o.code(), o.stderr());
        String text = onlySampleText();
        assertTrue(text.contains("@err stats Cannot connect to the Docker daemon\n"), text);
        assertTrue(text.contains("@err caddy izlaz 1\n"), text);
        assertFalse(text.contains("tajna123"), text);
        assertFalse(text.contains("@caddy"), text);
        assertFalse(text.contains("@stats"), text);
        Sample s = onlySample();
        assertNull(s.caddy(), "neuspio Caddy nije prazan skup hostova (inače bi sljedeći uzorak skočio od nule)");
        assertEquals(1, s.ps().size());
        assertTrue(s.stats().isEmpty());
    }

    @Test
    void nonEdgeHasNoCaddySection() throws Exception {
        Map<String, String> env = fakeNode("case \"$1\" in compose) exit 1 ;; esac\n");
        assertEquals(0, run(env, null, "once").code());
        String text = onlySampleText();
        assertFalse(text.contains("caddy"), text);
        assertNull(onlySample().caddy());
    }

    /** Uzorci stariji od 6 h i najstariji iznad 64 MB se brišu, pa direktorij ne raste kad kontroler ne čita. */
    @Test
    void retentionBoundsDirectory() throws Exception {
        Map<String, String> env = fakeNode("exit 0\n");
        Path dir = Files.createDirectories(tmp.resolve("metrics"));
        long now = System.currentTimeMillis() / 1000;
        Files.writeString(dir.resolve((now - 7 * 3600) + ".smp"), "star");
        Files.writeString(dir.resolve((now - 5 * 3600) + ".smp"), "mlad");
        // rijetke datoteke: prividna veličina 2 × 40 MB bez stvarnog zauzeća
        for (long ts : List.of(now - 3600, now - 60)) {
            try (RandomAccessFile f = new RandomAccessFile(dir.resolve(ts + ".smp").toFile(), "rw")) {
                f.setLength(40L * 1024 * 1024);
            }
        }
        Files.writeString(dir.resolve((now - 30) + ".smp.tmp"), "prekinut");
        Files.writeString(dir.resolve((now + 3600) + ".smp"), "iz budućnosti (sat vraćen unatrag)");
        assertEquals(0, run(env, null, "once").code());
        List<String> left;
        try (var s = Files.list(dir)) {
            left = s.map(p -> p.getFileName().toString()).filter(n -> n.contains(".smp")).sorted().toList();
        }
        assertFalse(left.contains((now - 7 * 3600) + ".smp"), left.toString());
        assertFalse(left.contains((now - 5 * 3600) + ".smp"), "najstariji iznad 64 MB: " + left);
        assertFalse(left.contains((now - 3600) + ".smp"), "najstariji iznad 64 MB: " + left);
        assertTrue(left.contains((now - 60) + ".smp"), left.toString());
        assertFalse(left.stream().anyMatch(n -> n.endsWith(".tmp")), left.toString());
        assertEquals(2, left.size(), left.toString());
    }

    /**
     * Caddy koji spaas nije preuzeo (compose bez imagea spaas/caddy) se nikad ne dira: nema docker compose exec, a
     * uzorak ima samo stalan opis greške.
     */
    @Test
    void foreignCaddyIsNeverExecuted() throws Exception {
        Path marker = tmp.resolve("compose-called");
        Map<String, String> env = fakeNode("case \"$1\" in compose) touch '" + marker + "'; exit 0 ;; esac\n");
        Files.writeString(tmp.resolve("host/srv/caddy/compose.yml"),
                "services:\n  caddy:\n    image: caddy:2.8   # korisnikov Caddy, spaas/caddy u komentaru\n");
        env.put("SPAAS_CADDY_COMPOSE", "/srv/caddy/compose.yml");
        assertEquals(0, run(env, null, "once").code());
        String text = onlySampleText();
        assertTrue(text.contains("@err caddy nije spaas caddy"), text);
        assertFalse(Files.exists(marker), "docker compose se ne smije pozvati za tuđi Caddy");

        // nema compose datoteke (Caddy premješten ili još nije postavljen)
        Files.delete(tmp.resolve("host/srv/caddy/compose.yml"));
        try (var s = Files.list(tmp.resolve("metrics"))) {
            s.filter(p -> p.toString().endsWith(".smp")).forEach(p -> p.toFile().delete());
        }
        assertEquals(0, run(env, null, "once").code());
        assertTrue(onlySampleText().contains("@err caddy nema compose datoteke"), onlySampleText());
        assertFalse(Files.exists(marker));
    }

    /** {@code once} bilježi početak du u .du-at; {@code run} s nedavnim .du-at ne pokreće odmah novi puni du. */
    @Test
    void duStampSurvivesRestart() throws Exception {
        Map<String, String> env = fakeNode("exit 0\n");
        assertEquals(0, run(env, null, "once").code());
        Path stamp = tmp.resolve("metrics/.du-at");
        assertTrue(Files.exists(stamp));
        java.nio.file.attribute.FileTime at = Files.getLastModifiedTime(stamp);
        Thread.sleep(1100);
        env.put("SPAAS_METRICS_INTERVAL", "5");
        // run 2 s pa TERM
        List<String> cmd = List.of("timeout", "-s", "TERM", "2", "bash", SCRIPT.toString(), "run");
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(env);
        pb.environment().put("SPAAS_METRICS_DIR", tmp.resolve("metrics").toString());
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(20, TimeUnit.SECONDS));
        assertEquals(at, Files.getLastModifiedTime(stamp), "du se nije ponovno pokrenuo nakon restarta");
        assertFalse(Files.exists(tmp.resolve("metrics/.du")) || Files.exists(tmp.resolve("metrics/.du.part")));
    }

    @Test
    void healthFailsWithoutHeartbeat() throws Exception {
        assertNotEquals(0, run(Map.of(), null, "health").code());
        assertNotEquals(0, run(Map.of(), null, "nepoznato").code());
    }

    // ---- agent način (push preko wg0) ----

    static final String AGENT_KEY = "c2FtbyB6YSB0ZXN0IC0gMzIgYmFqdGEgbmFzdW1pY25vISE=";

    record Req(String path, Map<String, String> headers, byte[] body) {}

    /** Lažni primatelj na portu 7080 edgea: bilježi zahtjeve i vraća {@link #status}. */
    static final class Receiver implements AutoCloseable {
        final com.sun.net.httpserver.HttpServer server;
        final List<Req> reqs = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile int status = 204;

        Receiver() throws Exception {
            server = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", x -> {
                Map<String, String> h = new HashMap<>();
                x.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(java.util.Locale.ROOT), v.get(0)));
                reqs.add(new Req(x.getRequestURI().getPath(), h, x.getRequestBody().readAllBytes()));
                x.sendResponseHeaders(status, -1);
                x.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private Map<String, String> agentEnv(String dockerScript, String url) throws Exception {
        Map<String, String> env = fakeNode(dockerScript);
        Path key = tmp.resolve("agent/key");
        Files.createDirectories(key.getParent());
        Files.writeString(key, AGENT_KEY + "\n");
        env.put("SPAAS_AGENT_URL", url);
        env.put("SPAAS_NODE", "n1");
        env.put("SPAAS_AGENT_KEY_FILE", key.toString());
        return env;
    }

    private long smpCount() throws Exception {
        try (var s = Files.list(tmp.resolve("metrics"))) {
            return s.filter(p -> p.getFileName().toString().endsWith(".smp")).count();
        }
    }

    /** Tijelo uzoraka agenta: base64(gzip), kao izlaz read (busybox wget ne šalje binarno tijelo). */
    static String gunzip(byte[] b) throws Exception {
        String text = new String(b, StandardCharsets.US_ASCII);
        assertTrue(text.matches("[A-Za-z0-9+/=]+"), "base64 bez novog retka");
        try (var in = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(text)))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void pushesAndDeletesOnSuccess() throws Exception {
        Assumptions.assumeTrue(onPath("sha256sum") && onPath("wget"), "sha256sum i wget");
        try (Receiver rx = new Receiver()) {
            Map<String, String> env = agentEnv("case \"$1\" in ps) printf 'a1\\tx-web-1\\trunning\\tx\\tweb\\n' ;; "
                    + "esac\n", rx.url());
            Out o = run(env, null, "once");
            assertEquals(0, o.code(), o.stderr());
            assertEquals(1, rx.reqs.size());
            Req r = rx.reqs.get(0);
            assertEquals("/agent/v1/samples", r.path());
            assertEquals("n1", r.headers().get("x-spaas-node"));
            assertTrue(r.headers().get("x-spaas-signature").matches("v1=[0-9a-f]{64}"), r.headers().toString());
            String text = gunzip(r.body());
            assertTrue(text.startsWith("@sample "), text);
            assertTrue(text.contains("x-web-1"), text);
            assertTrue(text.endsWith("@end\n"), text);
            assertEquals(0, smpCount(), "poslan uzorak se briše");
            // ključ nikad u zaglavljima ni tijelu
            assertFalse(r.headers().toString().contains(AGENT_KEY));
        }
    }

    @Test
    void keepsSampleOnFailure() throws Exception {
        Assumptions.assumeTrue(onPath("sha256sum") && onPath("wget"), "sha256sum i wget");
        try (Receiver rx = new Receiver()) {
            rx.status = 401;
            Map<String, String> env = agentEnv("exit 0\n", rx.url());
            assertEquals(0, run(env, null, "once").code());
            assertEquals(1, rx.reqs.size());
            assertEquals(1, smpCount(), "neuspio push: uzorak ostaje za SSH rezervu");
            // primatelj ne radi
            rx.close();
            Thread.sleep(1100); // novi ts uzorka
            assertEquals(0, run(env, null, "once").code());
            assertEquals(2, smpCount());
            // bez ključa nema slanja
            Files.delete(tmp.resolve("agent/key"));
            rx.reqs.clear();
            Thread.sleep(1100);
            assertEquals(0, run(env, null, "once").code());
            assertEquals(3, smpCount());
            assertTrue(rx.reqs.isEmpty());
            // SSH čitanje i dalje vraća sve neposlane uzorke
            Out read = run(Map.of(), null, "read", "0");
            assertTrue(read.stdout().startsWith("spaas-metrics 1 0\n"), read.stdout());
            assertEquals(3, decode(read.stdout().lines().toList().get(1)).size());
        }
    }

    /**
     * Edge koji paket odbacuje (blackhole, npr. vatrozid DROP): push ne smije razvući ritam uzorkovanja od 5 s ni kad
     * uzorak traje (ovdje {@code docker stats} 2,5 s). E2E: uzorci su za vrijeme prekida dolazili svakih 10 s.
     */
    @Test
    void hangingPushKeepsFiveSecondRhythm() throws Exception {
        Assumptions.assumeTrue(onPath("sha256sum"), "sha256sum");
        Map<String, String> env = agentEnv("case \"$1\" in stats) sleep 2.5 ;; esac\nexit 0\n",
                "http://127.0.0.1:9");
        env.put("SPAAS_METRICS_INTERVAL", "5");
        env.put("SPAAS_METRICS_DU_INTERVAL", "3600");
        Path wget = tmp.resolve("bin/wget");
        Files.writeString(wget, "#!/usr/bin/env bash\nexec sleep 30\n");
        Files.setPosixFilePermissions(wget, PosixFilePermissions.fromString("rwxr-xr-x"));
        List<String> cmd = List.of("bash", SCRIPT.toString(), "run");
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.environment().keySet().removeIf(k -> k.startsWith("SPAAS_"));
        pb.environment().put("SPAAS_METRICS_DIR", tmp.resolve("metrics").toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        try {
            Thread.sleep(21_000);
        } finally {
            p.destroy();
            p.waitFor(10, TimeUnit.SECONDS);
            p.destroyForcibly();
        }
        // 21 s uz ritam od 5 s: najmanje 4 uzorka (uz 10 s samo 2–3)
        assertTrue(smpCount() >= 4, "uzoraka " + smpCount());
    }

    /** Ključ koji nije base64 od 16–64 znaka: slanje se preskače uz jedan redak na stderr (bez ključa). */
    @Test
    void badKeyExplainedOnStderr() throws Exception {
        try (Receiver rx = new Receiver()) {
            Map<String, String> env = agentEnv("exit 0\n", rx.url());
            Files.writeString(tmp.resolve("agent/key"), "kratak!\n");
            Out o = run(env, null, "once");
            assertEquals(0, o.code(), o.stderr());
            assertTrue(rx.reqs.isEmpty());
            assertEquals(1, o.stderr().lines().filter(l -> l.contains("ključ agenta")).count(), o.stderr());
            assertFalse(o.stderr().contains("kratak"), o.stderr());
            assertEquals(1, smpCount());
        }
    }

    /** Potpis iz bash-a (HMAC-SHA256 kroz printf i sha256sum) prolazi provjeru kontrolera ({@code AgentAuth}). */
    @Test
    void signatureMatchesJava() throws Exception {
        Assumptions.assumeTrue(onPath("sha256sum") && onPath("wget"), "sha256sum i wget");
        try (Receiver rx = new Receiver()) {
            Map<String, String> env = agentEnv("exit 0\n", rx.url());
            assertEquals(0, run(env, null, "once").code());
            Req r = rx.reqs.get(0);
            String ts = r.headers().get("x-spaas-timestamp");
            long now = java.time.Instant.now().getEpochSecond();
            assertTrue(Math.abs(Long.parseLong(ts) - now) < 60, ts);
            net.slavus.spaas.agent.AgentAuth auth = new net.slavus.spaas.agent.AgentAuth(
                    n -> n.equals("n1") ? new net.slavus.spaas.agent.AgentAuth.NodeInfo(true, "127.0.0.1") : null,
                    n -> AGENT_KEY.getBytes(StandardCharsets.UTF_8));
            assertEquals(net.slavus.spaas.agent.AgentAuth.Result.OK, auth.verify("n1", ts,
                    r.headers().get("x-spaas-signature"), r.body(), "127.0.0.1", now));
            assertEquals(net.slavus.spaas.agent.AgentAuth.Result.BAD_SIGNATURE, new net.slavus.spaas.agent.AgentAuth(
                    n -> new net.slavus.spaas.agent.AgentAuth.NodeInfo(true, "127.0.0.1"),
                    n -> "drugi".getBytes(StandardCharsets.UTF_8)).verify("n1", ts,
                    r.headers().get("x-spaas-signature"), r.body(), "127.0.0.1", now));
        }
    }

    /**
     * Ključ noda nikad nije u argumentima nijednog pokrenutog procesa (vidljivi su svim korisnicima hosta kroz
     * /proc): HMAC se računa ugrađenim {@code printf} i {@code sha256sum} sa stdina. Bilježe se svi execve (strace).
     */
    @Test
    void keyNeverInArgv() throws Exception {
        boolean tools = onPath("strace") && onPath("wget") && onPath("jq");
        // u CI-ju (i u workflowu releasea) alat mora postojati: test se ne smije tiho preskočiti
        if ("true".equals(System.getenv("CI"))) assertTrue(tools, "CI: strace, wget i jq moraju biti instalirani");
        Assumptions.assumeTrue(tools, "strace, wget i jq");
        String ev = "{\"Type\":\"container\",\"Action\":\"die\",\"Actor\":{\"ID\":\"" + "ab".repeat(32)
                + "\",\"Attributes\":{\"name\":\"x-web-1\"}},\"time\":1}";
        try (Receiver rx = new Receiver()) {
            Map<String, String> env = agentEnv("case \"$1\" in events) echo '" + ev + "' ;; esac\n", rx.url());
            Path trace = tmp.resolve("exec.log");
            for (String cmd : List.of("once", "events")) {
                ProcessBuilder pb = new ProcessBuilder("strace", "-f", "-qq", "-e", "trace=execve", "-s", "4096",
                        "-o", trace + "." + cmd, "bash", SCRIPT.toString(), cmd).redirectErrorStream(true);
                pb.environment().keySet().removeIf(k -> k.startsWith("SPAAS_"));
                pb.environment().put("SPAAS_METRICS_DIR", tmp.resolve("metrics").toString());
                pb.environment().putAll(env);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(p.waitFor(60, TimeUnit.SECONDS), cmd);
                assertEquals(0, p.exitValue(), out);
            }
            String execs = Files.readString(Path.of(trace + ".once")) + Files.readString(Path.of(trace + ".events"));
            assertTrue(execs.contains("sha256sum"), "HMAC ide kroz sha256sum");
            assertTrue(execs.contains("wget"), execs);
            assertFalse(execs.contains(AGENT_KEY), "ključ u argumentima procesa");
            assertFalse(execs.contains("openssl"), "openssl više ne treba");
            assertEquals(2, rx.reqs.size(), rx.reqs.toString());
            long now = java.time.Instant.now().getEpochSecond();
            net.slavus.spaas.agent.AgentAuth auth = new net.slavus.spaas.agent.AgentAuth(
                    n -> new net.slavus.spaas.agent.AgentAuth.NodeInfo(true, "127.0.0.1"),
                    n -> AGENT_KEY.getBytes(StandardCharsets.UTF_8));
            for (Req r : rx.reqs) {
                assertEquals(net.slavus.spaas.agent.AgentAuth.Result.OK, auth.verify("n1",
                        r.headers().get("x-spaas-timestamp"), r.headers().get("x-spaas-signature"), r.body(),
                        "127.0.0.1", now), r.path());
            }
        }
    }

    /**
     * {@code spaas-metrics events}: {@code docker events} (samo kontejneri: start, die, oom, health_status) se skuplja
     * 1 s pa šalje u jednom zahtjevu, sužen na polja koja kontroler čita (bez ostalih oznaka kontejnera).
     */
    @Test
    void eventsBatchedPerSecond() throws Exception {
        Assumptions.assumeTrue(onPath("sha256sum") && onPath("wget") && onPath("jq"), "sha256sum, wget i jq");
        String ev = "{\"status\":\"%s\",\"id\":\"%s\",\"Type\":\"container\",\"Action\":\"%s\",\"Actor\":{\"ID\":"
                + "\"%s\",\"Attributes\":{\"name\":\"shop-web-1\",\"com.docker.compose.project\":\"shop\","
                + "\"com.docker.compose.service\":\"web\",\"tajna.oznaka\":\"x\"}},\"scope\":\"local\",\"time\":%d,"
                + "\"timeNano\":1}";
        String id = "a1b2c3d4e5f6" + "0".repeat(52);
        StringBuilder docker = new StringBuilder("case \"$1\" in\n  events)\n")
                .append("    for f in 'type=container' 'event=start' 'event=die' 'event=oom' 'event=health_status'; do\n")
                .append("      [[ \"$*\" == *\"--filter $f\"* ]] || { echo \"filter $f\" >&2; exit 7; }\n    done\n");
        for (String a : List.of("die", "start", "health_status: unhealthy")) {
            docker.append("    echo '").append(String.format(ev, a, id, a, id, 1_800_000_000L)).append("'\n");
        }
        docker.append("    sleep 1.6\n");
        for (String a : List.of("oom", "die")) {
            docker.append("    echo '").append(String.format(ev, a, id, a, id, 1_800_000_002L)).append("'\n");
        }
        docker.append("    ;;\n  *) exit 0 ;;\nesac\n");
        try (Receiver rx = new Receiver()) {
            Map<String, String> env = agentEnv(docker.toString(), rx.url());
            Out o = run(env, null, "events");
            assertEquals(0, o.code(), o.stderr());
            assertEquals(2, rx.reqs.size(), rx.reqs.toString());
            List<List<net.slavus.spaas.agent.DockerEvent>> batches = new ArrayList<>();
            for (Req r : rx.reqs) {
                assertEquals("/agent/v1/events", r.path());
                String body = new String(r.body(), StandardCharsets.UTF_8);
                assertFalse(body.contains("tajna.oznaka"), body);
                // oznaka slanja: dva jednaka paketa u istoj sekundi imaju različit potpis (nisu ponavljanje)
                assertTrue(body.startsWith("{\"batch\":\""), body);
                batches.add(net.slavus.spaas.agent.AgentEvents.parse(r.body()));
            }
            assertEquals(List.of("die", "start", "health_status"),
                    batches.get(0).stream().map(net.slavus.spaas.agent.DockerEvent::action).toList());
            assertEquals("unhealthy", batches.get(0).get(2).health());
            assertEquals(List.of("oom", "die"),
                    batches.get(1).stream().map(net.slavus.spaas.agent.DockerEvent::action).toList());
            net.slavus.spaas.agent.DockerEvent e = batches.get(1).get(0);
            assertEquals(1_800_000_002L, e.ts());
            assertEquals("shop", e.project());
            assertEquals("web", e.service());
            assertEquals("shop-web-1", e.name());
            assertEquals(id, e.containerId());
        }
    }
}
