package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;
import javax.sql.DataSource;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetricsCollectorTest {

    static final long NOW = 1_800_000_000L;

    /** Sat koji test pomiče. */
    static final class TestClock extends Clock {
        volatile Instant now = Instant.ofEpochSecond(NOW);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void plus(Duration d) {
            now = now.plus(d);
        }
    }

    @TempDir
    Path tmp;

    final Map<String, byte[]> files = new HashMap<>();
    final Map<String, RecordingExecutor> execs = new TreeMap<>();
    final Map<String, RuntimeException> sshDown = new HashMap<>();
    final TestClock clock = new TestClock();
    final AtomicBoolean failInsert = new AtomicBoolean();
    final List<String> reinstalled = new ArrayList<>();
    DataSource ds;
    MetricsStore store;
    LatestMetrics latest;
    ContainerStatusCache cache;
    NodeOps ops = new NodeOps();
    GitStore git;
    MetricsCollector collector;

    @BeforeEach
    void setUp() {
        ds = MetricsDb.file(tmp.resolve("metrics.db"));
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();
        store = new MetricsStore(new MetricsDb(ds), 5000, 2000) {
            @Override
            public int insert(List<NodePoint> n, List<CtrPoint> c, List<HostPoint> h) {
                if (failInsert.get()) throw new IllegalStateException("disk je pun");
                return super.insert(n, c, h);
            }
        };
        latest = new LatestMetrics(store);
        latest.clock = clock;
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"
                + "allowServicesOnEdge: true\n"));
        node("edge");
        node("n1");
        put(new ServiceSpec("web", "n1", null, null, null, null, null, null));
        put(new ServiceSpec("old", "n1", null, null, null, null, null, null, new ServiceSpec.Adoption(
                ServiceSpec.Adoption.State.UNMANAGED, "/opt/old", "old_src", List.of("c.yml"), List.of())));
        git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> java.util.Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        NodeExecutors executors = n -> {
            RuntimeException down = sshDown.get(n);
            if (down != null) throw down;
            return exec(n);
        };
        cache = new ContainerStatusCache(git, executors, ops, clock);
        collector = collector(executors, Duration.ofSeconds(60));
    }

    private MetricsCollector collector(NodeExecutors executors, Duration interval) {
        MetricsCollector c = new MetricsCollector(store, latest, cache, executors, git, ops,
                () -> Set.of("shop.example.com"), true, interval, Runnable::run);
        c.clock = clock;
        c.reinstall = reinstalled::add;
        return c;
    }

    private void node(String name) {
        files.put("nodes/" + name + ".yml", utf8("name: " + name + "\naddress: 10.0.0." + (files.size() + 1)
                + "\nhostKey: SHA256:x\n"));
    }

    private void put(ServiceSpec s) {
        files.put("services/" + s.name() + "/app.yml", RepoYaml.write(s));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- uzorci

    /** Uzorak noda: CPU 25 % između uzastopnih uzoraka, kontejneri web i preuzeti old te jedan bez projekta. */
    static String sample(long ts) {
        long t = ts - NOW + 1_000_000;
        return "@sample " + ts + " 1\n"
                + "@stat\ncpu  " + t + " 0 0 " + 3 * t + " 0 0 0 0 0 0\n"
                + "@load\n0.50 0.40 0.30 1/100 123\n"
                + "@mem\nMemTotal:        2097152 kB\nMemAvailable:    1048576 kB\n"
                + "@df\n/host\t1000\t400\n/host/srv\t1000\t800\n"
                + "@net\nInter-|   Receive |  Transmit\n face |bytes packets|bytes packets\n"
                + "  eth0: " + 100 * t + " 0 0 0 0 0 0 0 " + 50 * t + " 0 0 0 0 0 0 0\n"
                + "@ps\nid1\tweb-app-1\trunning\tweb\tapp\nid2\told-main-1\trunning\told_src\tmain\n"
                + "id3\tstranger\trunning\t\t\nid4\tweb-db-1\texited\tweb\tdb\n"
                + "@stats\nid1\t1.50%\t10MiB / 1GiB\nid2\t0.50%\t5MiB / 1GiB\nid3\t9.00%\t1MiB / 1GiB\n"
                + "@end\n";
    }

    /** Uzorak edgea s Caddyjem ({@code total} zahtjeva za shop, od toga 10 % 5xx) ili bez njega. */
    static String edgeSample(long ts, Long total, String caddyErr) {
        StringBuilder b = new StringBuilder(sample(ts));
        b.setLength(b.length() - "@end\n".length());
        if (total != null) {
            b.append("@caddy\n")
                    .append("caddy_http_request_duration_seconds_count{host=\"shop.example.com\",code=\"200\"} ")
                    .append(total - total / 10).append('\n')
                    .append("caddy_http_request_duration_seconds_count{host=\"shop.example.com\",code=\"502\"} ")
                    .append(total / 10).append('\n')
                    .append("caddy_http_request_duration_seconds_count{host=\"evil.invalid\",code=\"404\"} ")
                    .append(total).append('\n')
                    .append("caddy_http_request_duration_seconds_bucket{host=\"shop.example.com\",le=\"0.1\"} ")
                    .append(total).append('\n')
                    .append("caddy_http_request_duration_seconds_bucket{host=\"shop.example.com\",le=\"+Inf\"} ")
                    .append(total).append('\n');
        } else if (caddyErr != null) {
            b.append("@err caddy ").append(caddyErr).append('\n');
        }
        return b.append("@end\n").toString();
    }

    static String gzip64(String text) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
                gz.write(text.getBytes(StandardCharsets.UTF_8));
            }
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Izlaz naredbe čitanja kao na nodeu. */
    static ExecResult readOutput(long nodeNow, long after, int remaining, String samples) {
        return new ExecResult(0, "@now " + nodeNow + " " + after + "\nspaas-metrics 1 " + remaining + "\n"
                + (samples.isEmpty() ? "" : gzip64(samples)) + "\n", "");
    }

    static String samples(long from, int count) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < count; i++) b.append(sample(from + 15L * i));
        return b.toString();
    }

    /** Trenutni izlaz naredbe čitanja po nodeu (pravila RecordingExecutora su „prvo pobjeđuje“). */
    final Map<String, Supplier<ExecResult>> outputs = new HashMap<>();

    private RecordingExecutor exec(String node) {
        return execs.computeIfAbsent(node, k -> new RecordingExecutor().when(c -> c.contains("spaas-metrics read"),
                () -> outputs.getOrDefault(k, () -> new ExecResult(0, "", "")).get()));
    }

    private RecordingExecutor out(String node, ExecResult r) {
        return out(node, () -> r);
    }

    private RecordingExecutor out(String node, Supplier<ExecResult> r) {
        outputs.put(node, r);
        return exec(node);
    }

    private long count(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long nonNull(Points p) {
        return p.values().stream().filter(Objects::nonNull).count();
    }

    // ---------------------------------------------------------------- testovi

    @Test
    void readStoresAndAdvancesCursor() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 45, 3)));

        MetricsCollector.ReadResult r = collector.readNode("n1");

        assertEquals(new MetricsCollector.ReadResult(3, 0, null), r);
        assertEquals(NOW - 15, store.cursor("n1").getAsLong());
        String cmd = exec("n1").commands().getFirst();
        assertTrue(cmd.contains("after=0;"), cmd);
        Map<String, Points> node = store.node("n1", Range.H1, NOW);
        // prvi uzorak je samo osnova
        assertEquals(2, nonNull(node.get("cpu")));
        assertEquals(25.0, node.get("cpu").values().stream().filter(Objects::nonNull).findFirst().orElseThrow(), 1e-9);
        // kontejner bez projekta se ne pohranjuje; web i preuzeti old da
        assertEquals(2, nonNull(store.containers("web", Range.H1, NOW).get("cpu")));
        assertEquals(2, nonNull(store.containers("old", Range.H1, NOW).get("cpu")));
        // zadnje očitanje u heapu
        LatestMetrics.NodeNow now = latest.node("n1").orElseThrow();
        assertEquals(NOW - 15, now.ts());
        assertEquals(25.0, now.cpu(), 1e-9);
        assertEquals(50.0, now.memPct(), 1e-9);
        assertEquals(80.0, now.diskPct(), 1e-9);
        assertEquals("ok", collector.health().get("n1").state());

        // sljedeće čitanje šalje novi kursor
        out("n1", readOutput(NOW, NOW - 15, 0, ""));
        collector.readNode("n1");
        assertTrue(exec("n1").commands().get(1).contains("after=" + (NOW - 15) + ";"));
        assertEquals(NOW - 15, store.cursor("n1").getAsLong());
    }

    @Test
    void readCommandChecksComposeProjectBeforeExec() {
        String cmd = MetricsCollector.readCommand(123);
        assertTrue(cmd.contains("docker inspect --type container"), cmd);
        assertTrue(cmd.contains("com.docker.compose.project"), cmd);
        assertTrue(cmd.contains("spaas-node"), cmd);
        // exec po ID-u kontejnera koji je provjeren, ne po imenu
        assertTrue(cmd.contains("exec $t2 docker exec \"$1\" spaas-metrics read \"$after\""), cmd);
        // kratki rokovi na nodeu (kad postoji timeout): provjera kontejnera 10 s, čitanje 20 s
        assertTrue(cmd.contains("t1='timeout 10'; t2='timeout 20'"), cmd);
    }

    @Test
    void readCommandShell() throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path log = tmp.resolve("docker.log");
        Path state = tmp.resolve("inspect");
        Path docker = bin.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\necho \"$*\" >> " + log + "\n"
                + "case \"$1\" in\n"
                + "  inspect) s=$(cat " + state + "); [ \"$s\" = missing ] && { echo 'Error: No such container: "
                + "spaas-metrics' >&2; exit 1; }; echo \"$s\" ;;\n"
                + "  exec) echo 'spaas-metrics 1 0'; echo ;;\n"
                + "esac\n");
        docker.toFile().setExecutable(true);
        long now = Instant.now().getEpochSecond();

        Files.writeString(state, "missing");
        String out = sh(bin, MetricsCollector.readCommand(now - 100));
        assertTrue(out.matches("(?s)@now \\d+ " + (now - 100) + "\n@nocollector Error: No such container: "
                + "spaas-metrics\\s*\n"), out);

        Files.writeString(state, "abc123 true tudji");
        out = sh(bin, MetricsCollector.readCommand(now - 100));
        assertTrue(out.contains("@nocollector kontejner spaas-metrics nije iz projekta spaas-node"), out);
        Files.writeString(state, "abc123 false spaas-node");
        out = sh(bin, MetricsCollector.readCommand(now - 100));
        assertTrue(out.contains("@nocollector kontejner spaas-metrics ne radi"), out);
        assertFalse(Files.readString(log).contains("exec"), Files.readString(log));

        Files.writeString(state, "abc123 true spaas-node");
        out = sh(bin, MetricsCollector.readCommand(now - 100));
        assertTrue(out.contains("spaas-metrics 1 0"), out);
        assertTrue(Files.readString(log).contains("exec abc123 spaas-metrics read " + (now - 100)),
                Files.readString(log));

        // kursor sat vremena ispred sata noda (sat vraćen unatrag): čita se od sata noda − 15 min
        out = sh(bin, MetricsCollector.readCommand(now + 3600));
        String[] head = out.lines().findFirst().orElseThrow().split(" ");
        long nodeNow = Long.parseLong(head[1]);
        assertEquals(nodeNow - MetricsCollector.STEP_BACK_REREAD, Long.parseLong(head[2]), out);
        assertTrue(Files.readString(log).contains("spaas-metrics read " + (nodeNow - 900)), Files.readString(log));
    }

    private static String sh(Path bin, String cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", cmd);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    @Test
    void cursorNotAdvancedWhenInsertFails() throws Exception {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 45, 3)));
        failInsert.set(true);

        MetricsCollector.ReadResult r = collector.readNode("n1");

        assertNotNull(r.error());
        assertTrue(r.error().contains("disk je pun"), r.error());
        assertTrue(store.cursor("n1").isEmpty());
        assertEquals(0, count("SELECT count(*) FROM node_raw"));

        // ponovno čitanje istog paketa nakon oporavka daje sve točke (niz brzina kreće od istog uzorka)
        failInsert.set(false);
        assertNull(collector.readNode("n1").error());
        assertEquals(NOW - 15, store.cursor("n1").getAsLong());
        assertEquals(2, count("SELECT count(*) FROM node_raw"));
    }

    @Test
    void replayIsIdempotent() throws Exception {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 60, 4)));
        collector.readNode("n1");
        long nodes = count("SELECT count(*) FROM node_raw");
        long ctrs = count("SELECT count(*) FROM ctr_raw");
        double cpuSum = sum("SELECT sum(cpu) FROM node_raw");

        // isti paket još jednom (npr. kursor nije stigao u bazu prije pada)
        collector.readNode("n1");

        assertEquals(3, nodes);
        assertEquals(nodes, count("SELECT count(*) FROM node_raw"));
        assertEquals(ctrs, count("SELECT count(*) FROM ctr_raw"));
        assertEquals(cpuSum, sum("SELECT sum(cpu) FROM node_raw"), 1e-9);
        assertEquals(NOW - 15, store.cursor("n1").getAsLong());
    }

    private double sum(String sql) throws Exception {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getDouble(1);
        }
    }

    @Test
    void backlogReadInChunks() throws Exception {
        // kontroler nije radio: 140 uzoraka čeka, node šalje po 40
        long from = NOW - 140 * 15;
        AtomicInteger reads = new AtomicInteger();
        out("n1", () -> {
            int i = reads.getAndIncrement();
            int n = Math.min(40, 140 - 40 * i);
            return readOutput(NOW, 0, 140 - 40 * i - n, samples(from + 15L * 40 * i, n));
        });
        // edge nema uzoraka
        out("edge", readOutput(NOW, 0, 0, ""));

        MetricsCollector.ReadResult first = collector.readNode("n1");
        assertEquals(new MetricsCollector.ReadResult(40, 100, null), first);
        assertEquals(from + 15 * 39, store.cursor("n1").getAsLong());

        // ostatak se čita u sljedećim tickovima (5 s), ne tek za minutu
        for (int i = 0; i < 3; i++) {
            clock.plus(Duration.ofSeconds(5));
            assertTrue(collector.tick().contains("n1"), "tick " + i);
        }
        assertEquals(4, reads.get());
        assertEquals(from + 15 * 139, store.cursor("n1").getAsLong());
        assertEquals(139, count("SELECT count(*) FROM node_raw"));
        clock.plus(Duration.ofSeconds(5));
        assertFalse(collector.tick().contains("n1"));
    }

    @Test
    void largePacketIsInsertedInParts() throws Exception {
        // 40 uzoraka × 60 kontejnera = 2400 točaka: preko granice dijela (2000), pa dva upisa bez gubitka točaka
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            String s = sample(NOW - 600 + 15L * i);
            StringBuilder ps = new StringBuilder("@ps\n");
            StringBuilder stats = new StringBuilder("@stats\n");
            for (int k = 0; k < 60; k++) {
                ps.append("c").append(k).append("\tweb-r").append(k).append("\trunning\tweb\tr").append(k).append('\n');
                stats.append("c").append(k).append("\t1.00%\t1MiB / 1GiB\n");
            }
            s = s.substring(0, s.indexOf("@ps\n")) + ps + stats + "@end\n";
            b.append(s);
        }
        out("n1", readOutput(NOW, 0, 0, b.toString()));

        assertNull(collector.readNode("n1").error());

        assertEquals(40 * 60, count("SELECT count(*) FROM ctr_raw"));
        assertEquals(NOW - 600 + 15 * 39, store.cursor("n1").getAsLong());
    }

    @Test
    void futureSampleRejectedWithAttention() throws Exception {
        // sat noda je ispravan, ali uzorak je 2 min u budućnosti (npr. sat noda vraćen nakon skoka)
        out("n1", readOutput(NOW, 0, 0,
                sample(NOW - 30) + sample(NOW - 15) + sample(NOW + 120)));

        MetricsCollector.ReadResult r = collector.readNode("n1");

        assertEquals(2, r.samples());
        assertEquals(1, count("SELECT count(*) FROM node_raw"));
        assertEquals(0, count("SELECT count(*) FROM node_raw WHERE ts > " + (NOW + 60)));
        // kursor ide preko odbačenog uzorka (inače bi se čitao zauvijek)
        assertEquals(NOW + 120, store.cursor("n1").getAsLong());
        assertEquals(120L, collector.health().get("n1").skewSeconds());

        // sat noda sam odstupa: skew iz sata noda
        out("edge", readOutput(NOW - 3600, 0, 0, ""));
        collector.readNode("edge");
        assertEquals(-3600L, collector.health().get("edge").skewSeconds());
    }

    @Test
    void sampleOlderThan24hSkippedButCursorMoves() throws Exception {
        // sat noda je točan, ali uzorci su od prije dva dana (kontroler nije radio): preskaču se
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 2 * 86_400) + sample(NOW - 2 * 86_400 + 15)));

        collector.readNode("n1");

        assertEquals(0, count("SELECT count(*) FROM node_raw"));
        assertEquals(NOW - 2 * 86_400 + 15, store.cursor("n1").getAsLong());
        assertNull(collector.health().get("n1").skewSeconds());
    }

    @Test
    void clockSkewIsNormalisedToControllerTime() throws Exception {
        // sat noda dva dana iza: uzorci se pomiču na sat kontrolera (ne gube se), kursor ostaje u satu noda, a
        // odstupanje je pažnja
        long nodeNow = NOW - 2 * 86_400;
        String withDu = sample(nodeNow - 15).replace("@end\n", "@du " + (nodeNow - 20) + "\n7\tdata\tweb\n@end\n");
        out("n1", readOutput(nodeNow, 0, 0, sample(nodeNow - 30) + withDu));

        collector.readNode("n1");

        assertEquals(1, count("SELECT count(*) FROM node_raw"));
        assertEquals(NOW - 15, count("SELECT max(ts) FROM node_raw"));
        assertEquals(nodeNow - 15, store.cursor("n1").getAsLong());
        assertEquals(-2 * 86_400L, collector.health().get("n1").skewSeconds());
        assertEquals(NOW - 15, latest.node("n1").orElseThrow().ts());
        // nijedna točka nije dva dana u prošlosti (rollup ne kreće unatrag), du je na satu kontrolera
        assertEquals(0, count("SELECT count(*) FROM node_raw WHERE ts < " + (NOW - 60)));
        assertEquals(NOW - 20, count("SELECT max(ts) FROM du WHERE node = 'n1'"));

        // sat noda sat vremena naprijed: uzorci nisu „iz budućnosti“, nego pomaknuti
        out("edge", readOutput(NOW + 3600, 0, 0, sample(NOW + 3600 - 30) + sample(NOW + 3600 - 15)));
        assertEquals(2, collector.readNode("edge").samples());
        assertEquals(3600L, collector.health().get("edge").skewSeconds());
        assertEquals(NOW + 3585, store.cursor("edge").getAsLong());
        assertEquals(0, count("SELECT count(*) FROM node_raw WHERE ts > " + NOW));
    }

    @Test
    void sshFailureWhileNodeBusyIsNotCounted() {
        // planirani restart: node drži ažuriranje OS-a, SSH ne radi
        ops.claim("n1", "restart noda");
        sshDown.put("n1", new IllegalStateException("Connection refused"));
        for (int i = 0; i < 5; i++) collector.readNode("n1");
        assertTrue(collector.health().get("n1") == null || collector.health().get("n1").failures() == 0);

        // nakon operacije node se čita u sljedećem ticku, bez odgode
        sshDown.clear();
        out("n1", readOutput(NOW, 0, 0, ""));
        out("edge", readOutput(NOW, 0, 0, ""));
        ops.release("n1");
        clock.plus(Duration.ofSeconds(5));
        assertTrue(collector.tick().contains("n1"));
        assertEquals("ok", collector.health().get("n1").state());
    }

    @Test
    void suspectLimitOnlyForUnreachableNodes() {
        collector.suspectSlots = 0;
        out("edge", readOutput(NOW, 0, 0, ""));
        sshDown.put("n1", new IllegalStateException("prolazna greška"));
        collector.readNode("n1");
        assertEquals(1, collector.health().getOrDefault("n1",
                new MetricsCollector.NodeHealth(null, 1, "", null, null)).failures());

        // jedna prolazna greška: ponovni pokušaj nije ograničen
        Map<String, Integer> r = reads(3);
        assertTrue(r.getOrDefault("n1", 0) >= 2, r.toString());
        // nakon tri greške (unreachable) i bez slobodnog mjesta za sumnjive: n1 se ne čita
        assertTrue(collector.health().get("n1").failures() >= 3);
        Map<String, Integer> later = reads(30);
        assertEquals(0, later.getOrDefault("n1", 0), later.toString());
        assertTrue(later.get("edge") >= 29);
    }

    @Test
    void oneOffRunContainersAreIgnored() throws Exception {
        String s = sample(NOW - 15).replace("@stats\n",
                "id9\tweb-app-run-3f2a9c1b\trunning\tweb\tapp\n@stats\nid9\t50.00%\t1MiB / 1GiB\n");
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 30) + s));

        collector.readNode("n1");

        assertEquals(Set.of("web-app-1", "web-db-1"), latest.containers("web").keySet());
        assertEquals(0, count("SELECT count(*) FROM series WHERE key LIKE '%-run-%'"));
    }

    @Test
    void backlogDoesNotFeedContainerCache() {
        out("n1", readOutput(NOW, 0, 30, samples(NOW - 60, 2))).when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        int ps = psCount("n1");

        collector.readNode("n1");

        // zaostatak se još čita: stanje kontejnera ostaje iz docker ps
        assertEquals(new ContainerStatusCache.Running(0, 0), cache.running("web"));
        cache.refresh();
        assertEquals(ps + 1, psCount("n1"));
    }

    @Test
    void caddyOnlyFromEdge() throws Exception {
        out("n1", readOutput(NOW, 0, 0, edgeSample(NOW - 30, 1000L, null) + edgeSample(NOW - 15, 1300L, null)));

        collector.readNode("n1");

        assertEquals(0, count("SELECT count(*) FROM host_raw"));
        assertTrue(latest.hosts().isEmpty());
    }

    @Test
    void lowDiskSkipsInsertsButKeepsLiveViewAndCursor() throws Exception {
        collector.freeBytes = () -> 100L * 1024 * 1024;
        collector.minFree = 2L * 1024 * 1024 * 1024;
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 30) + sample(NOW - 15)
                .replace("@end\n", "@du " + (NOW - 20) + "\n5\tdata\tweb\n@end\n")));

        assertNull(collector.readNode("n1").error());

        assertEquals(0, count("SELECT count(*) FROM node_raw"));
        assertTrue(store.du("n1", "data").isEmpty());
        assertEquals(NOW - 15, store.cursor("n1").getAsLong());
        assertTrue(latest.node("n1").isPresent());
        assertTrue(collector.diskLow().contains("100 MB"), collector.diskLow());

        collector.freeBytes = () -> 10L * 1024 * 1024 * 1024;
        clock.plus(Duration.ofMinutes(2));
        assertNull(collector.diskLow());
    }

    @Test
    void duTimeoutKeepsPreviousValueForServiceStillOnNode() {
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 30).replace("@end\n",
                "@du " + (NOW - 40) + "\n100\tdata\tweb\n200\tdata\told\n300\tdata\tgone\n@end\n")));
        collector.readNode("n1");
        assertEquals(Map.of("web", 100L, "old", 200L, "gone", 300L), store.du("n1", "data"));

        // du za old nije stigao (rok): ostaje prethodna vrijednost; gone više nije na nodeu i ispada
        out("n1", readOutput(NOW, NOW - 30, 0, sample(NOW - 15).replace("@end\n",
                "@du " + (NOW - 20) + "\n150\tdata\tweb\n@end\n")));
        collector.readNode("n1");
        assertEquals(Map.of("web", 150L, "old", 200L), store.du("n1", "data"));
    }

    @Test
    void clockStepBackResetsCursor() throws Exception {
        // kursor je sat vremena ispred sata noda: skripta čita od sata noda − 15 min i javlja to u @now
        store.setCursor("n1", NOW + 3600);
        out("n1", readOutput(NOW, NOW - 900, 0, samples(NOW - 45, 3)));

        MetricsCollector.ReadResult r = collector.readNode("n1");

        assertTrue(exec("n1").commands().getFirst().contains("after=" + (NOW + 3600) + ";"));
        assertEquals(3, r.samples());
        assertEquals(NOW - 15, store.cursor("n1").getAsLong());
        assertEquals(2, count("SELECT count(*) FROM node_raw"));

        // bez novih uzoraka nakon resetiranja kursor je granica skripte
        store.setCursor("n1", NOW + 3600);
        out("n1", readOutput(NOW, NOW - 900, 0, ""));
        assertNull(collector.readNode("n1").error());
        assertEquals(NOW - 900, store.cursor("n1").getAsLong());
    }

    @Test
    void threeFailuresMakeUnreachable() {
        sshDown.put("n1", new IllegalStateException("Connection refused"));

        for (int i = 1; i <= 2; i++) {
            MetricsCollector.ReadResult r = collector.readNode("n1");
            assertTrue(r.error().startsWith("SSH:"), r.error());
            MetricsCollector.NodeHealth h = collector.health().get("n1");
            assertTrue(h == null || !h.state().equals("unreachable"), String.valueOf(h));
        }
        collector.readNode("n1");

        MetricsCollector.NodeHealth h = collector.health().get("n1");
        assertEquals("unreachable", h.state());
        assertEquals(3, h.failures());
    }

    @Test
    void oneSuccessResetsFailures() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)));
        sshDown.put("n1", new IllegalStateException("timeout"));
        collector.readNode("n1");
        collector.readNode("n1");
        sshDown.clear();

        collector.readNode("n1");

        MetricsCollector.NodeHealth h = collector.health().get("n1");
        assertEquals(0, h.failures());
        assertEquals("ok", h.state());
        assertEquals(Instant.ofEpochSecond(NOW), h.lastOk());
        sshDown.put("n1", new IllegalStateException("timeout"));
        collector.readNode("n1");
        collector.readNode("n1");
        assertEquals("ok", collector.health().get("n1").state());
    }

    @Test
    void nodeWithoutCollectorIsUnavailableNotUnreachable() {
        out("n1", new ExecResult(0,
                "@now " + NOW + " 0\n@nocollector Error: No such container: spaas-metrics\n", ""));
        for (int i = 0; i < 4; i++) collector.readNode("n1");

        MetricsCollector.NodeHealth h = collector.health().get("n1");
        assertEquals("no-collector", h.state());
        assertEquals(0, h.failures());
        assertTrue(collector.collectorError("n1").contains("No such container"), collector.collectorError("n1"));

        // stari image: docker exec ne nađe skriptu (izlaz bez zaglavlja)
        out("edge", new ExecResult(126, "@now " + NOW + " 0\n",
                "OCI runtime exec failed: exec: \"spaas-metrics\": executable file not found in $PATH"));
        collector.readNode("edge");
        assertEquals("no-collector", collector.health().get("edge").state());
        assertTrue(collector.collectorError("edge").contains("executable file not found"));
    }

    @Test
    void staleWhenNoSamplesForFiveMinutes() {
        out("n1", readOutput(NOW, 0, 0, ""));
        collector.readNode("n1");
        assertEquals("ok", collector.health().get("n1").state());

        clock.plus(Duration.ofMinutes(6));
        collector.readNode("n1");

        assertEquals("stale", collector.health().get("n1").state());
    }

    @Test
    void fallbackPollingWhenNoSamples() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)))
                .when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        int ps = psCount("n1");
        collector.readNode("n1");

        // svjež uzorak: refresh ne pokreće docker ps na tom nodeu
        clock.plus(Duration.ofMinutes(1));
        cache.refresh();
        assertEquals(ps, psCount("n1"));

        // uzorci ne stižu 3 min: opet docker ps
        clock.plus(Duration.ofMinutes(3));
        cache.refresh();
        assertEquals(ps + 1, psCount("n1"));
    }

    private int psCount(String node) {
        return (int) exec(node).commands().stream().filter(c -> c.startsWith("docker ps -a")).count();
    }

    @Test
    void feedsContainerStatusCache() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)))
                .when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        assertEquals(new ContainerStatusCache.Running(0, 0), cache.running("web"));

        collector.readNode("n1");

        // web: app radi, db je zaustavljen; preuzeti old po izvornom projektu
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
        assertEquals(new ContainerStatusCache.Running(1, 1), cache.running("old"));
    }

    @Test
    void busyNodeIsReadButDoesNotFeedCache() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)))
                .when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        ops.claim("n1", "test");
        try {
            assertEquals(2, collector.readNode("n1").samples());
            assertEquals(new ContainerStatusCache.Running(0, 0), cache.running("web"));
        } finally {
            ops.release("n1");
        }
    }

    @Test
    void adoptedProjectMapsToService() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)));

        collector.readNode("n1");

        Map<String, LatestMetrics.CtrNow> old = latest.containers("old");
        assertEquals(Set.of("old-main-1"), old.keySet());
        assertEquals("main", old.get("old-main-1").container());
        assertEquals(0.5, old.get("old-main-1").cpu(), 1e-9);
        assertEquals(5L * 1024 * 1024, old.get("old-main-1").mem());
        // zaustavljeni kontejner bez očitanja: 0, ne nepoznato
        assertEquals(0.0, latest.containers("web").get("web-db-1").cpu());
        assertEquals(Set.of("web-app-1", "web-db-1"), latest.containers("web").keySet());
        assertEquals("exited", latest.containers("web").get("web-db-1").state());
        assertTrue(latest.containers("stranger").isEmpty());
        // očitanje starije od 3 min (po satu kontrolera) ne ulazi u popis
        clock.plus(Duration.ofMinutes(4));
        assertTrue(latest.containers("old").isEmpty());
    }

    @Test
    void edgeTrafficUsesConfiguredHostsAndBaselines() throws Exception {
        out("edge", readOutput(NOW, 0, 0,
                edgeSample(NOW - 45, 1000L, null) + edgeSample(NOW - 30, 1300L, null)
                        // bez Caddyja: prekida niz, sljedeći je samo nova osnova
                        + edgeSample(NOW - 15, null, "istek vremena (10 s)")
                        + edgeSample(NOW, 100_000L, null)));

        collector.readNode("edge");

        // samo jedna točka: 300 zahtjeva u 15 s (nepoznata domena ide u _other)
        assertEquals(1, count("SELECT count(*) FROM host_raw h JOIN series s ON s.id = h.sid "
                + "WHERE s.key = 'shop.example.com'"));
        assertEquals(0, count("SELECT count(*) FROM series WHERE key = 'evil.invalid'"));
        assertEquals(1, count("SELECT count(*) FROM series WHERE key = '_other'"));
        LatestMetrics.HostNow shop = latest.hosts().get("shop.example.com");
        assertEquals(20.0, shop.rps(), 1e-9);
        assertEquals(2.0, shop.e5(), 1e-9);
    }

    @Test
    void edgeWithoutCaddyReinstallsOnceAndReports() {
        out("edge", readOutput(NOW, 0, 0, edgeSample(NOW - 15, null, null)));
        collector.readNode("edge");
        assertNull(collector.health().get("edge").caddy());
        assertTrue(reinstalled.isEmpty());

        clock.plus(Duration.ofMinutes(11));
        collector.readNode("edge");
        assertEquals(List.of("edge"), reinstalled);
        assertTrue(collector.health().get("edge").caddy().contains("SPAAS_CADDY_COMPOSE"),
                collector.health().get("edge").caddy());

        // ograničeno: ne ponavlja se svaki krug
        clock.plus(Duration.ofHours(1));
        collector.readNode("edge");
        assertEquals(List.of("edge"), reinstalled);

        // Caddy koji ne odgovara (ne putanja) daje pažnju, ali ne ponovnu instalaciju
        clock.plus(Duration.ofHours(7));
        out("edge", readOutput(NOW, 0, 0, edgeSample(NOW - 15, null, "istek vremena (10 s)")));
        MetricsCollector fresh = collector(n -> exec(n), Duration.ofSeconds(60));
        fresh.readNode("edge");
        clock.plus(Duration.ofMinutes(11));
        fresh.readNode("edge");
        assertEquals(List.of("edge"), reinstalled);
        assertTrue(fresh.health().get("edge").caddy().contains("istek vremena"));

        // ne-edge node nikad nema stavku Caddyja
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)));
        fresh.readNode("n1");
        clock.plus(Duration.ofMinutes(11));
        fresh.readNode("n1");
        assertNull(fresh.health().get("n1").caddy());
    }

    @Test
    void readsAreSpreadOverInterval() {
        files.keySet().removeIf(k -> k.startsWith("nodes/"));
        for (int i = 0; i < 60; i++) {
            String n = String.format("m%02d", i);
            node(n);
            out(n, readOutput(NOW, 0, 0, ""));
        }
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: m00\n"));
        files.keySet().removeIf(k -> k.startsWith("services/"));
        AtomicInteger refreshes = new AtomicInteger();
        collector.refreshTarget = refreshes::incrementAndGet;

        Map<String, Integer> reads = new TreeMap<>();
        for (int t = 0; t < 120; t++) {
            List<String> due = collector.tick();
            // 60 nodeova, interval 60 s: najviše 6 čitanja po ticku od 5 s
            assertTrue(due.size() <= 6, "tick " + t + ": " + due.size());
            due.forEach(n -> reads.merge(n, 1, Integer::sum));
            clock.plus(Duration.ofSeconds(5));
        }
        // deset minuta: svaki node otprilike jednom u minuti
        assertEquals(60, reads.size());
        assertTrue(reads.values().stream().allMatch(c -> c >= 9 && c <= 11), reads.toString());
        // cilj kolektora na edgeu osvježava se i bez RepoWatchera, jednom u minuti
        assertEquals(10, refreshes.get());
    }

    @Test
    void removedNodeForgetsCursorDuAndState() {
        out("n1", readOutput(NOW, 0, 0,
                sample(NOW - 30) + sample(NOW - 15).replace("@end\n", "@du " + (NOW - 20) + "\n123\tdata\tweb\n@end\n")));
        collector.readNode("n1");
        assertEquals(Map.of("web", 123L), store.du("n1", "data"));
        assertTrue(store.cursor("n1").isPresent());
        // uklonjen dok kontroler nije radio: rollup ga nađe po kursoru i zauzeću diska
        assertEquals(Set.of("n1"), store.staleNodes(Set.of("edge")));

        collector.forget("n1");

        assertTrue(store.du("n1", "data").isEmpty());
        assertTrue(store.cursor("n1").isEmpty());
        assertTrue(latest.node("n1").isEmpty());
        assertTrue(latest.containers("web").isEmpty());
        assertNull(collector.health().get("n1"));
        assertTrue(store.staleNodes(Set.of("edge")).isEmpty());
    }

    @Test
    void cpuAvgFromStore() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 60, 4)));
        collector.readNode("n1");

        assertEquals(25.0, latest.cpuAvg("n1", Duration.ofMinutes(5)), 1e-9);
        assertTrue(Double.isNaN(latest.cpuAvg("edge", Duration.ofMinutes(5))));
    }

    // ---------------------------------------------------------------- krug ispravaka 1

    /** Uzorak u kojem {@code docker ps} i {@code docker stats} nisu uspjeli ({@code @err}), ili samo stats. */
    static String sampleWithErr(long ts, boolean psErr) {
        String s = sample(ts);
        String ps = s.substring(s.indexOf("@ps\n"), s.indexOf("@stats\n"));
        String stats = s.substring(s.indexOf("@stats\n"), s.indexOf("@end\n"));
        return s.replace(stats, "@err stats docker stats: istek vremena (10 s)\n")
                .replace(ps, psErr ? "@err ps istek vremena (10 s)\n" : ps);
    }

    @Test
    void psErrorDoesNotReportZeroContainers() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2))).when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        collector.readNode("n1");
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));

        // sljedeći paket: docker ps na nodeu nije uspio — to nije „nula kontejnera“
        clock.plus(Duration.ofMinutes(1));
        out("n1", readOutput(NOW + 60, NOW - 15, 0, sampleWithErr(NOW + 45, true)));
        assertEquals(1, collector.readNode("n1").samples());

        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
        assertEquals(Set.of("web-app-1", "web-db-1"), latest.containers("web").keySet());
        // uzorak s greškom ne produljuje svježinu: nakon 3 min od zadnjeg ispravnog popisa opet docker ps
        clock.plus(Duration.ofMinutes(3));
        int ps = psCount("n1");
        cache.refresh();
        assertEquals(ps + 1, psCount("n1"));

        // u paketu s više uzoraka vrijedi zadnji s ispravnim popisom
        out("n1", readOutput(NOW + 240, NOW + 45, 0, sample(NOW + 225) + sampleWithErr(NOW + 240, true)));
        collector.readNode("n1");
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
    }

    @Test
    void statsErrorGivesUnknownCpuAndMem() {
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 30) + sampleWithErr(NOW - 15, false)));

        collector.readNode("n1");

        Map<String, LatestMetrics.CtrNow> web = latest.containers("web");
        assertEquals(Set.of("web-app-1", "web-db-1"), web.keySet());
        // nepoznato, ne 0: i zaustavljeni, jer bez docker stats ništa se ne zna
        assertNull(web.get("web-app-1").cpu());
        assertNull(web.get("web-app-1").mem());
        assertNull(web.get("web-db-1").cpu());
        assertEquals("running", web.get("web-app-1").state());
    }

    /** Tickovi kroz {@code minutes} minuta (sinkrono): broj čitanja po nodeu. */
    private Map<String, Integer> reads(int minutes) {
        Map<String, Integer> reads = new TreeMap<>();
        for (int t = 0; t < minutes * 12; t++) {
            collector.tick().forEach(n -> reads.merge(n, 1, Integer::sum));
            clock.plus(Duration.ofSeconds(5));
        }
        return reads;
    }

    @Test
    void unreachableNodeBacksOffAndRecovers() {
        out("edge", readOutput(NOW, 0, 0, ""));
        sshDown.put("n1", new IllegalStateException("Connection timed out"));

        Map<String, Integer> r = reads(30);

        // bez odgode 30 čitanja; s odgodom 3 + 1, 2, 4, 8 min … (najviše 10 min)
        assertTrue(r.get("n1") <= 8, r.toString());
        assertTrue(r.get("edge") >= 29, r.toString());
        assertEquals("unreachable", collector.health().get("n1").state());
        assertEquals(60, collector.backoff(3));
        assertEquals(120, collector.backoff(4));
        assertEquals(600, collector.backoff(8));
        assertEquals(600, collector.backoff(40));

        // node se vrati: čita se najkasnije za 10 min, a zatim opet svaku minutu
        sshDown.clear();
        out("n1", readOutput(NOW, 0, 0, ""));
        Map<String, Integer> after = reads(20);
        assertTrue(after.get("n1") >= 9, after.toString());
        assertEquals(0, collector.health().get("n1").failures());
    }

    @Test
    void nodeWithoutCollectorReadEveryFiveMinutes() {
        out("edge", readOutput(NOW, 0, 0, ""));
        out("n1", new ExecResult(0, "@now " + NOW + " 0\n@nocollector Error: No such container: spaas-metrics\n", ""));

        Map<String, Integer> r = reads(30);

        assertTrue(r.get("n1") >= 5 && r.get("n1") <= 7, r.toString());
        assertEquals("no-collector", collector.health().get("n1").state());
    }

    @Test
    void slowNodesDoNotStarveHealthyOnes() {
        // 10 sporih nodeova (SSH istek nakon 35 s) i 50 zdravih; 4 čitača, interval 60 s. Bez odgode spori nodeovi
        // traže 10 × 35 s svake minute, više od 4 × 60 s čitača, pa red raste i zdravi nodeovi čekaju sve dulje.
        files.keySet().removeIf(k -> k.startsWith("nodes/") || k.startsWith("services/"));
        Set<String> slow = new java.util.TreeSet<>();
        for (int i = 0; i < 60; i++) {
            String n = String.format("s%02d", i);
            node(n);
            if (i < 10) {
                slow.add(n);
                sshDown.put(n, new IllegalStateException("istek veze"));
            } else {
                out(n, readOutput(NOW, 0, 0, ""));
            }
        }
        files.put("cluster.yml", utf8("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: s59\n"));
        // simulirani pool: posao zauzima čitača 35 s (spori node) ili 1 s; redoslijed kao u fiksnom poolu (FIFO)
        java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        String[] who = new String[1];
        MetricsCollector c = new MetricsCollector(store, latest, cache, n -> {
            who[0] = n;
            RuntimeException down = sshDown.get(n);
            if (down != null) throw down;
            return exec(n);
        }, git, ops, () -> Set.of(), true, Duration.ofSeconds(60), queue::add);
        c.clock = clock;
        long[] busyUntil = new long[4];
        Map<String, List<Long>> readAt = new TreeMap<>();
        for (int t = 0; t < 12 * 30; t++) {
            long now = clock.instant().getEpochSecond();
            c.tick();
            for (int w = 0; w < busyUntil.length; w++) {
                while (busyUntil[w] <= now && !queue.isEmpty()) {
                    queue.poll().run();
                    readAt.computeIfAbsent(who[0], k -> new ArrayList<>()).add(now);
                    busyUntil[w] = Math.max(busyUntil[w], now) + (slow.contains(who[0]) ? 35 : 1);
                }
            }
            clock.plus(Duration.ofSeconds(5));
        }
        // nakon prvih 10 min svaki zdravi node čitan barem jednom u dva intervala
        long start = NOW + 600;
        for (int i = 10; i < 60; i++) {
            String n = String.format("s%02d", i);
            List<Long> at = readAt.getOrDefault(n, List.of()).stream().filter(x -> x >= start).toList();
            assertTrue(at.size() >= 9, n + ": " + at);
            long prev = start;
            for (long x : at) {
                assertTrue(x - prev <= 120, n + " čeka " + (x - prev) + " s: " + at);
                prev = x;
            }
        }
    }

    @Test
    void topologyKeptWhenRepoUnreadable() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2)));
        collector.readNode("n1");
        // cluster.yml se ne može pročitati (npr. radna kopija usred toka): zadnja snimka ostaje
        when(git.read("cluster.yml")).thenThrow(new IllegalStateException("U repou nedostaje cluster.yml"));
        clock.plus(Duration.ofMinutes(2));

        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> collector.tick());
        out("n1", readOutput(NOW + 120, NOW - 15, 0, sample(NOW + 105)));
        assertNull(collector.readNode("n1").error());
        assertEquals(Set.of("web-app-1", "web-db-1"), latest.containers("web").keySet());
    }

    @Test
    void goneNodeForgottenOnlyAfterTwoRollups() {
        store.setCursor("old-node", NOW);
        collector.forgetGoneNodes();
        assertTrue(store.cursor("old-node").isPresent());
        collector.forgetGoneNodes();
        assertTrue(store.cursor("old-node").isEmpty());

        // node koji se vrati između dvaju rollupa ostaje
        store.setCursor("n1", NOW);
        files.remove("nodes/n1.yml");
        clock.plus(Duration.ofMinutes(2));
        collector.forgetGoneNodes();
        node("n1");
        clock.plus(Duration.ofMinutes(2));
        collector.forgetGoneNodes();
        assertTrue(store.cursor("n1").isPresent());
    }

    @Test
    void repeatedInsertFailureGivesAttention() {
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 45, 3)));
        failInsert.set(true);
        collector.readNode("n1");
        collector.readNode("n1");
        assertEquals("ok", collector.health().get("n1").state());

        collector.readNode("n1");

        assertEquals("no-collector", collector.health().get("n1").state());
        assertTrue(collector.collectorError("n1").contains("disk je pun"), collector.collectorError("n1"));
        failInsert.set(false);
        collector.readNode("n1");
        assertEquals("ok", collector.health().get("n1").state());
    }

    @Test
    void droppedSeriesCountedOncePerPacket() {
        // granica 10 serija kontejnera, paket 40 × 60 kontejnera u dva upisa; drugi upis prvi put ne uspije
        AtomicInteger inserts = new AtomicInteger();
        store = new MetricsStore(new MetricsDb(ds), 10, 2000) {
            @Override
            public int insert(List<NodePoint> n, List<CtrPoint> c, List<HostPoint> h) {
                if (inserts.incrementAndGet() == 2) throw new IllegalStateException("prekid");
                return super.insert(n, c, h);
            }
        };
        collector = collector(n -> exec(n), Duration.ofSeconds(60));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            String s = sample(NOW - 600 + 15L * i);
            StringBuilder ps = new StringBuilder("@ps\n");
            StringBuilder stats = new StringBuilder("@stats\n");
            for (int k = 0; k < 60; k++) {
                ps.append("c").append(k).append("\tweb-r").append(k).append("\trunning\tweb\tr").append(k).append('\n');
                stats.append("c").append(k).append("\t1.00%\t1MiB / 1GiB\n");
            }
            b.append(s, 0, s.indexOf("@ps\n")).append(ps).append(stats).append("@end\n");
        }
        out("n1", readOutput(NOW, 0, 0, b.toString()));

        assertNotNull(collector.readNode("n1").error());
        assertEquals(0, collector.droppedSeries());
        assertNull(collector.readNode("n1").error());

        // 60 kontejnera, 10 dopušteno: 50 odbijenih, jednom (iako su i oba upisa i ponovljeno čitanje odbili iste)
        assertEquals(50, collector.droppedSeries());
    }

    @Test
    void oversizedOutputIsCollectorProblemNotUnreachable() {
        out("n1", new ExecResult(0, "@now " + NOW + " 0\nspaas-metrics 1 0\n"
                + "A".repeat((int) MetricsCollector.MAX_OUTPUT + 1) + "\n", ""));

        for (int i = 0; i < 3; i++) collector.readNode("n1");

        MetricsCollector.NodeHealth h = collector.health().get("n1");
        assertEquals("no-collector", h.state());
        assertEquals(0, h.failures());
        assertTrue(collector.collectorError("n1").contains("8 MB"), collector.collectorError("n1"));
    }

    @Test
    void feedIgnoredForServicesMovedSinceRefresh() {
        when(git.head()).thenReturn("a");
        out("n1", readOutput(NOW, 0, 0, samples(NOW - 30, 2))).when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        assertEquals(new ContainerStatusCache.Running(0, 0), cache.running("web"));

        // web je premješten (novi commit) prije sljedećeg refresha: uzorak s n1 ga ne smije prepisati
        when(git.head()).thenReturn("b");
        collector.readNode("n1");
        assertEquals(new ContainerStatusCache.Running(0, 0), cache.running("web"));

        // nakon refresha (isti HEAD) uzorak opet vrijedi
        cache.refresh();
        assertEquals(new ContainerStatusCache.Running(1, 2), cache.running("web"));
    }

    @Test
    void freshnessByReceiveTimeNotNodeClock() {
        // sat noda 10 min iza: uzorci su stari po satu noda, ali upravo primljeni
        out("n1", readOutput(NOW - 600, 0, 0, samples(NOW - 630, 2))).when("docker ps -a", new ExecResult(0, "", ""));
        cache.refresh();
        int ps = psCount("n1");
        collector.readNode("n1");

        assertEquals(NOW, latest.node("n1").orElseThrow().receivedAt());
        assertEquals(Set.of("web-app-1", "web-db-1"), latest.containers("web").keySet());
        cache.refresh();
        assertEquals(ps, psCount("n1"));

        // stariji paket (npr. ponovno čitanje nakon vraćanja sata) ne zamjenjuje novije kontejnere
        out("n1", readOutput(NOW - 600, NOW - 615, 50, samples(NOW - 3000, 2)));
        collector.readNode("n1");
        assertEquals(NOW, latest.node("n1").orElseThrow().receivedAt());
        assertEquals(Set.of("web-app-1", "web-db-1"), latest.containers("web").keySet());
    }

    @Test
    void backlogIsNotFresh() {
        // zaostatak se još čita (preostalo > 0): prijem je ts uzorka, pa stari podaci nisu svježi
        out("n1", readOutput(NOW, 0, 50, samples(NOW - 3000, 2)));
        collector.readNode("n1");

        assertEquals(NOW - 2985, latest.node("n1").orElseThrow().receivedAt());
        assertTrue(latest.containers("web").isEmpty());
        assertTrue(net.slavus.spaas.metrics.LatestMetrics.CTR_STALE.toSeconds() < 2985);
    }

    // ---------------------------------------------------------------- agent (push preko wg0)

    private void agentNode(String name) {
        files.put("nodes/" + name + ".yml", utf8("name: " + name + "\naddress: 10.0.0.9\nhostKey: SHA256:x\n"
                + "wgIp: 10.10.0.2\nmode: agent\n"));
    }

    private static java.io.BufferedReader reader(String text) {
        return new java.io.BufferedReader(new java.io.StringReader(text));
    }

    /**
     * Agent šalje uzorke odmah; SSH rezerva kasnije čita ono što je ostalo na nodeu (neuspio push) i preklapa se s
     * već poslanim: upis je idempotentan, kursor SSH-a push ne pomiče (inače bi SSH obrisao neposlane uzorke).
     */
    @Test
    void pushThenSshFallbackNoDuplicates() throws Exception {
        agentNode("n1");
        MetricsCollector.ReadResult pushed = collector.ingest("n1", reader(sample(NOW - 30) + sample(NOW - 15)),
                MetricsCollector.SOURCE_AGENT);
        assertEquals(new MetricsCollector.ReadResult(2, 0, null), pushed);
        assertTrue(store.cursor("n1").isEmpty(), "push ne pomiče kursor SSH čitanja");
        assertEquals(NOW - 15, latest.node("n1").orElseThrow().ts());

        // SSH rezerva: NOW-45 (push nije uspio), NOW-15 (već poslan) i NOW
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 45) + sample(NOW - 15) + sample(NOW)));
        MetricsCollector.ReadResult ssh = collector.readNode("n1");
        assertEquals(3, ssh.samples());
        assertEquals(NOW, store.cursor("n1").getAsLong());
        // točke noda: NOW-15 i NOW (prvi uzorak je osnova, stariji uzorak ne kvari niz), bez duplikata
        assertEquals(2, count("SELECT count(*) FROM node_raw"));
        assertEquals(2, nonNull(store.node("n1", Range.H1, NOW).get("cpu")));
        assertEquals(25.0, latest.node("n1").orElseThrow().cpu(), 1e-9);
        assertEquals(NOW, latest.node("n1").orElseThrow().ts());

        // ponovljeni push istih uzoraka ništa ne dodaje
        collector.ingest("n1", reader(sample(NOW - 15) + sample(NOW)), MetricsCollector.SOURCE_AGENT);
        assertEquals(2, count("SELECT count(*) FROM node_raw"));
        // tijelo koje se ne može pročitati (npr. oštećen gzip): greška u rezultatu
        java.io.Reader broken = new java.io.Reader() {
            @Override
            public int read(char[] c, int off, int len) throws IOException {
                throw new IOException("Not in GZIP format");
            }

            @Override
            public void close() {}
        };
        MetricsCollector.ReadResult bad = collector.ingest("n1", new java.io.BufferedReader(broken),
                MetricsCollector.SOURCE_AGENT);
        assertNotNull(bad.error());
        assertEquals(2, count("SELECT count(*) FROM node_raw"));
    }

    @Test
    void agentLastPushInHealth() {
        agentNode("n1");
        out("edge", readOutput(NOW, 0, 0, sample(NOW - 15)));
        collector.readNode("edge");
        collector.ingest("n1", reader(sample(NOW - 5)), MetricsCollector.SOURCE_AGENT);

        MetricsCollector.NodeHealth n1 = collector.health().get("n1");
        assertEquals("agent", n1.mode());
        assertEquals(Instant.ofEpochSecond(NOW), n1.agentLastPush());
        assertEquals("ok", n1.state());
        assertNull(n1.lastOk(), "push nije SSH");
        MetricsCollector.NodeHealth edge = collector.health().get("edge");
        assertEquals("ssh", edge.mode());
        assertNull(edge.agentLastPush());

        // push dulje od 5 min: stale, kao i bez uzoraka preko SSH-a
        clock.plus(Duration.ofMinutes(6));
        assertEquals("stale", collector.health().get("n1").state());
    }

    @Test
    void sshFallbackIntervalInAgentMode() {
        agentNode("n1");
        out("n1", readOutput(NOW, 0, 0, ""));
        out("edge", readOutput(NOW, 0, 0, ""));
        // bez pusha agent node se čita kao SSH node (svakih 60 s)
        collector.readNode("n1");
        clock.plus(Duration.ofSeconds(60));
        assertTrue(collector.tick().contains("n1"));
        // svjež push: SSH rezerva tek nakon 10 min od zadnjeg SSH čitanja
        collector.ingest("n1", reader(sample(NOW + 55)), MetricsCollector.SOURCE_AGENT);
        for (int s = 65; s < 660; s += 5) {
            clock.now = Instant.ofEpochSecond(NOW + s);
            if (s % 15 == 0) collector.ingest("n1", reader(sample(NOW + s - 1)), MetricsCollector.SOURCE_AGENT);
            assertFalse(collector.tick().contains("n1"), "s=" + s);
        }
        clock.now = Instant.ofEpochSecond(NOW + 660);
        collector.ingest("n1", reader(sample(NOW + 659)), MetricsCollector.SOURCE_AGENT);
        assertTrue(collector.tick().contains("n1"));
        // push prestane: nakon 2 min bez pusha opet svakih 60 s
        clock.now = Instant.ofEpochSecond(NOW + 720);
        assertFalse(collector.tick().contains("n1"));
        clock.now = Instant.ofEpochSecond(NOW + 785);
        assertTrue(collector.tick().contains("n1"));
    }

    /**
     * Push se vraća nakon zastoja dok je SSH upravo pročitao (prekid dulji od 2 min, SSH na normalnom intervalu):
     * uzorci između zadnjeg SSH čitanja i nastavka pusha ostali su na nodeu, pa se node čita u prvom ticku, a ne tek
     * nakon {@code spaas.agent.ssh-fallback}.
     */
    @Test
    void pushResumingAfterLongOutageReadsBacklogPromptly() {
        agentNode("n1");
        out("n1", readOutput(NOW, 0, 0, ""));
        out("edge", readOutput(NOW, 0, 0, ""));
        collector.readNode("n1");
        for (int s = 0; s <= 60; s += 15) {
            clock.now = Instant.ofEpochSecond(NOW + s);
            collector.ingest("n1", reader(sample(NOW + s)), MetricsCollector.SOURCE_AGENT);
            assertFalse(collector.tick().contains("n1"), "s=" + s);
        }
        // push stoji: nakon 2 min bez pusha SSH čita na normalnom intervalu
        clock.now = Instant.ofEpochSecond(NOW + 185);
        assertTrue(collector.tick().contains("n1"));
        // push se nastavlja 5 s nakon SSH čitanja: uzorci 185–190 s ostali su na nodeu
        clock.now = Instant.ofEpochSecond(NOW + 190);
        collector.ingest("n1", reader(sample(NOW + 190)), MetricsCollector.SOURCE_AGENT);
        assertTrue(collector.tick().contains("n1"), "zaostatak nakon zastoja pusha čeka SSH rezervu");
        // zaostatak pročitan: dalje opet samo push
        clock.now = Instant.ofEpochSecond(NOW + 205);
        collector.ingest("n1", reader(sample(NOW + 205)), MetricsCollector.SOURCE_AGENT);
        assertFalse(collector.tick().contains("n1"));
    }

    /**
     * Kratak zastoj pusha (kraći od 2 min, SSH se ne pokreće): kad push nastavi s rupom u vremenima uzoraka većom od
     * 1,5 intervala uzorkovanja, node se čita odmah; neuspjelo SSH čitanje ponavlja se na intervalu čitanja.
     */
    @Test
    void pushGapReadsBacklogPromptly() {
        agentNode("n1");
        out("n1", readOutput(NOW, 0, 0, ""));
        out("edge", readOutput(NOW, 0, 0, ""));
        collector.readNode("n1");
        for (int s = 0; s <= 60; s += 15) {
            clock.now = Instant.ofEpochSecond(NOW + s);
            collector.ingest("n1", reader(sample(NOW + s)), MetricsCollector.SOURCE_AGENT);
            assertFalse(collector.tick().contains("n1"), "s=" + s);
        }
        // tri izgubljena pusha (75, 90, 105), push se vraća na 120 s; SSH prvi put ne uspije
        clock.now = Instant.ofEpochSecond(NOW + 120);
        collector.ingest("n1", reader(sample(NOW + 120)), MetricsCollector.SOURCE_AGENT);
        sshDown.put("n1", new IllegalStateException("veza odbijena"));
        assertTrue(collector.tick().contains("n1"));
        clock.now = Instant.ofEpochSecond(NOW + 135);
        collector.ingest("n1", reader(sample(NOW + 135)), MetricsCollector.SOURCE_AGENT);
        assertFalse(collector.tick().contains("n1"), "ponovni pokušaj tek na intervalu čitanja");
        sshDown.remove("n1");
        clock.now = Instant.ofEpochSecond(NOW + 180);
        collector.ingest("n1", reader(sample(NOW + 180)), MetricsCollector.SOURCE_AGENT);
        assertTrue(collector.tick().contains("n1"));
        clock.now = Instant.ofEpochSecond(NOW + 195);
        collector.ingest("n1", reader(sample(NOW + 195)), MetricsCollector.SOURCE_AGENT);
        assertFalse(collector.tick().contains("n1"));
    }

    /**
     * Zaostatak pročitan SSH-om nakon pusha koji je stigao preko rupe stariji je od zadnjeg uzorka u memoriji: prvi
     * uzorak zaostatka računa brzine prema uzorku prije rupe, pa točka nije izgubljena (prije: razmak prema novijem
     * uzorku bio je negativan i točka je trajno nedostajala).
     */
    @Test
    void backlogAfterPushGapKeepsEveryPoint() throws Exception {
        agentNode("n1");
        out("n1", readOutput(NOW, 0, 0, sample(NOW - 10) + sample(NOW - 5)));
        collector.readNode("n1");
        assertEquals(NOW - 5, store.cursor("n1").getAsLong());
        // push zastane (NOW … NOW+25 ostaju na nodeu), pa se vrati s NOW+30
        clock.now = Instant.ofEpochSecond(NOW + 30);
        collector.ingest("n1", reader(sample(NOW + 30)), MetricsCollector.SOURCE_AGENT);
        // SSH čita zaostatak (poslani NOW+30 agent je na nodeu već obrisao)
        StringBuilder backlog = new StringBuilder();
        for (long t = NOW; t <= NOW + 25; t += 5) backlog.append(sample(t));
        out("n1", readOutput(NOW + 30, NOW - 5, 0, backlog.toString()));
        assertTrue(collector.tick().contains("n1"));
        for (long t = NOW - 5; t <= NOW + 30; t += 5) {
            assertEquals(1, count("SELECT count(*) FROM node_raw WHERE ts = " + t), "točka " + (t - NOW));
        }
        // sljedeći push nastavlja niz bez rupe
        clock.now = Instant.ofEpochSecond(NOW + 35);
        collector.ingest("n1", reader(sample(NOW + 35)), MetricsCollector.SOURCE_AGENT);
        assertEquals(1, count("SELECT count(*) FROM node_raw WHERE ts = " + (NOW + 35)));
    }
}
