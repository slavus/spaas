package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.slavus.spaas.compose.ComposeFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Skripte vraćanja izvode se pravim bashom nad privremenim direktorijima (bez dockera). */
class RestoreStepsTest {

    static final String COMPOSE = """
            services:
              app:
                image: nginx:1.27
                volumes: ["./_data/app:/srv", "./_data/state:/var/lib/app"]
                labels: {spaas.backup: sqlite, spaas.backup.sqlite: /var/lib/app/db/app.db}
              cache:
                image: redis:7
                volumes: ["./_data/redis:/data"]
                labels: {spaas.backup: redis}
              maria:
                image: mariadb:11
                volumes: ["./_data/maria:/var/lib/mysql"]
                labels: {spaas.backup: mariadb}
            """;

    @TempDir Path tmp;

    private record Run(int exit, String out) {}

    private static Run bash(String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        return new Run(p.exitValue(), out);
    }

    private static void tools() {
        for (String t : List.of("jq", "sha256sum", "realpath", "rsync")) {
            boolean found = Stream.of(System.getenv("PATH").split(":")).anyMatch(d -> Files.isExecutable(Path.of(d, t)));
            assumeTrue(found, t + " nije dostupan");
        }
    }

    private static void write(Path f, String content) throws Exception {
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    /** manifest.json sa sha256 svih običnih datoteka, kao skripta backupa. */
    private static void manifest(Path snap, Map<String, String> extra) throws Exception {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> s = Files.walk(snap)) {
            for (Path f : s.filter(f -> Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList()) {
                String rel = snap.relativize(f).toString();
                if (!rel.equals("manifest.json")) {
                    files.put(rel, sha(Files.readAllBytes(f)));
                }
            }
        }
        files.putAll(extra);
        StringBuilder sb = new StringBuilder("{\"service\":\"alfa\",\"files\":{");
        String sep = "";
        for (var e : files.entrySet()) {
            sb.append(sep).append('"').append(e.getKey()).append("\":\"").append(e.getValue()).append('"');
            sep = ",";
        }
        Files.writeString(snap.resolve("manifest.json"), sb.append("}}").toString());
    }

    private static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private Path snapshot() throws Exception {
        Path snap = tmp.resolve("work");
        write(snap.resolve("config/compose.yml"), "services: {}\n");
        write(snap.resolve("db/app.sqlite3"), "sqlite");
        write(snap.resolve("data/app/index.html"), "<h1>stara</h1>");
        return snap;
    }

    @Test
    void verifyAcceptsIntactSnapshot() throws Exception {
        tools();
        Path snap = snapshot();
        Files.createSymbolicLink(snap.resolve("data/app/link"), Path.of("index.html"));
        manifest(snap, Map.of());

        Run r = bash(RestoreSteps.verifyManifest(snap.toString()));

        assertEquals(0, r.exit(), r.out());
        assertEquals("ok 3", r.out().strip());
    }

    @Test
    void verifyRejectsChangedMissingAndUnlistedFiles() throws Exception {
        tools();
        Path snap = snapshot();
        manifest(snap, Map.of("data/app/nestala.txt", "a".repeat(64)));
        Files.writeString(snap.resolve("db/app.sqlite3"), "promijenjeno");
        write(snap.resolve("data/app/podmetnuto.php"), "<?php system($_GET['c']);");

        Run r = bash(RestoreSteps.verifyManifest(snap.toString()));

        assertEquals(RestoreSteps.MANIFEST_MISMATCH_EXIT, r.exit(), r.out());
        assertTrue(r.out().contains("MANIFEST_MISMATCH: kontrolni zbroj se ne slaže: db/app.sqlite3"), r.out());
        assertTrue(r.out().contains("MANIFEST_MISMATCH: nema obične datoteke na putanji iz manifesta:"
                + " data/app/nestala.txt"), r.out());
        assertTrue(r.out().contains("MANIFEST_MISMATCH: datoteka nije u manifestu: data/app/podmetnuto.php"), r.out());
        assertFalse(r.out().contains("ok "), r.out());
    }

    @Test
    void verifyRejectsPathsOutsideSnapshotAndSymlinks() throws Exception {
        tools();
        Path snap = snapshot();
        Path outside = tmp.resolve("izvan.txt");
        Files.writeString(outside, "tajna");
        String outsideSha = sha(Files.readAllBytes(outside));
        Files.createSymbolicLink(snap.resolve("config/app.yml"), outside);
        Files.createDirectories(snap.resolve("data/x"));
        Files.createSymbolicLink(snap.resolve("data/x/dir"), tmp);
        manifest(snap, Map.of("../izvan.txt", outsideSha, outside.toString(), outsideSha,
                "data/x/dir/izvan.txt", outsideSha, "config/./compose.yml", "b".repeat(64)));

        Run r = bash(RestoreSteps.verifyManifest(snap.toString()));

        assertEquals(RestoreSteps.MANIFEST_MISMATCH_EXIT, r.exit(), r.out());
        assertTrue(r.out().contains("putanja nije unutar snimke: ../izvan.txt"), r.out());
        assertTrue(r.out().contains("putanja nije unutar snimke: " + outside), r.out());
        assertTrue(r.out().contains("putanja nije unutar snimke: config/./compose.yml"), r.out());
        assertTrue(r.out().contains("nema obične datoteke na putanji iz manifesta: data/x/dir/izvan.txt"), r.out());
        assertTrue(r.out().contains("simbolička poveznica izvan data/: config/app.yml"), r.out());
    }

    @Test
    void verifyRejectsMissingOrBrokenManifest() throws Exception {
        tools();
        Path snap = snapshot();
        Run r = bash(RestoreSteps.verifyManifest(snap.toString()));
        assertEquals(RestoreSteps.MANIFEST_MISMATCH_EXIT, r.exit(), r.out());
        Files.writeString(snap.resolve("manifest.json"), "{\"files\": [1]}");
        r = bash(RestoreSteps.verifyManifest(snap.toString()));
        assertEquals(RestoreSteps.MANIFEST_MISMATCH_EXIT, r.exit(), r.out());
        assertTrue(r.out().contains("manifest.json nedostaje ili nije ispravan"), r.out());
    }

    @Test
    void filesAndStoppedDatabasesRestoreIntoTarget() throws Exception {
        tools();
        Path work = tmp.resolve("work");
        write(work.resolve("data/app/index.html"), "<h1>stara</h1>");
        write(work.resolve("data/state/conf.ini"), "a=1");
        write(work.resolve("db/app.sqlite3"), "sqlite iz snimke");
        write(work.resolve("db/cache.rdb"), "REDIS0011");
        Path target = tmp.resolve("services/alfa");
        write(target.resolve("_data/app/novo.html"), "nastalo nakon snimke");
        write(target.resolve("_data/state/db/app.db"), "trenutna baza");
        write(target.resolve("_data/state/db/app.db-wal"), "wal");
        write(target.resolve("_data/redis/dump.rdb"), "stari redis");
        RestoreSteps steps = new RestoreSteps(work.toString(), target.toString(), "docker compose -f x",
                ComposeFile.parse(COMPOSE.getBytes(StandardCharsets.UTF_8)),
                Map.of("app", "sqlite", "cache", "redis", "maria", "mariadb"),
                Set.of("data/app/index.html", "data/state/conf.ini", "db/app.sqlite3", "db/cache.rdb"), true, true,
                false);

        Run files = bash(steps.filesShell());
        assertEquals(0, files.exit(), files.out());
        assertEquals("<h1>stara</h1>", Files.readString(target.resolve("_data/app/index.html")));
        assertFalse(Files.exists(target.resolve("_data/app/novo.html")), "rsync --delete");
        assertEquals("trenutna baza", Files.readString(target.resolve("_data/state/db/app.db")),
                "sqlite baza nije dio datoteka");

        Run db = bash(steps.stoppedDbShell());
        assertEquals(0, db.exit(), db.out());
        assertEquals("sqlite iz snimke", Files.readString(target.resolve("_data/state/db/app.db")));
        assertFalse(Files.exists(target.resolve("_data/state/db/app.db-wal")), "zastarjeli WAL se briše");
        assertEquals("REDIS0011", Files.readString(target.resolve("_data/redis/dump.rdb")));
        // mariadb bez dumpa u snimci: data/maria nema, pa se preskače
        assertTrue(db.out().contains("U snimci nema data/maria, preskačem"), db.out());
        assertTrue(steps.liveDbContainers().isEmpty());
        assertTrue(steps.problems(List.of("app", "cache", "maria")).isEmpty());
    }

    @Test
    void mariadbDumpStreamsWithoutPasswordInArguments() {
        RestoreSteps steps = new RestoreSteps("/backups/alfa/.restore-x", "/services/alfa", "docker compose -f c",
                ComposeFile.parse(COMPOSE.getBytes(StandardCharsets.UTF_8)), Map.of("maria", "mariadb"),
                Set.of("db/maria.sql.zst"), true, false, true);

        assertEquals(List.of("maria"), steps.liveDbContainers());
        String sh = steps.liveDbShell();
        assertTrue(sh.contains("zstd -dc -- /backups/alfa/.restore-x/db/maria.sql.zst | docker compose -f c exec -T"
                + " maria sh -c "), sh);
        assertTrue(sh.contains("MYSQL_PWD=\"$pw\" exec \"$bin\" -uroot"), sh);
        assertNull(steps.filesShell(), "opseg db");
        assertEquals(List.of("Kontejner maria iz snimke ne postoji u compose.yml cilja, baza se ne može vratiti"),
                steps.problems(List.of("app")));
    }

    @Test
    void forgedVolumePathsAreProblemsAndNeverReachShell() {
        String compose = """
                services:
                  a:
                    image: nginx:1
                    volumes: ["./_data/../../etc:/x"]
                    labels: {spaas.backup: files}
                  b:
                    image: nginx:1
                    volumes: ["./_data/./ok:/y"]
                    labels: {spaas.backup: files}
                  c:
                    image: nginx:1
                    volumes: ["./_data/app:/var/lib/app"]
                    labels: {spaas.backup: sqlite, spaas.backup.sqlite: /var/lib/app/../../../../etc/shadow}
                """;
        RestoreSteps steps = new RestoreSteps("/w", "/services/alfa", "c",
                ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8)), Map.of(),
                Set.of("db/c.sqlite3"), true, true, false);

        List<String> problems = steps.problems(List.of("a", "b", "c"));
        assertTrue(problems.stream().anyMatch(p -> p.contains("./_data/../../etc")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("./_data/./ok")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("/var/lib/app/../../../../etc/shadow")),
                problems.toString());
        assertThrows(IllegalArgumentException.class, steps::filesShell);
        assertThrows(IllegalArgumentException.class, steps::stoppedDbShell);
    }

    @Test
    void redisWithAppendonlyIsRefused() {
        String compose = """
                services:
                  cache:
                    image: redis:7
                    command: ["redis-server", "--appendonly", "yes"]
                    volumes: ["./_data/redis:/data"]
                    labels: {spaas.backup: redis}
                  cache2:
                    image: redis:7
                    command: redis-server --save 60 1 --appendonly yes
                    volumes: ["./_data/redis2:/data"]
                    labels: {spaas.backup: redis}
                """;
        RestoreSteps steps = new RestoreSteps("/w", "/services/alfa", "c",
                ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8)), Map.of(),
                Set.of("db/cache.rdb", "db/cache2.rdb"), true, false, false);

        List<String> problems = steps.problems(List.of("cache", "cache2"));
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("appendonly"), problems.toString());
        // opseg files ne vraća redis, pa nema ni problema
        assertTrue(new RestoreSteps("/w", "/services/alfa", "c",
                ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8)), Map.of(),
                Set.of("db/cache.rdb"), false, true, false).problems(List.of("cache", "cache2")).isEmpty());
    }

    @Test
    void redisAppendonlyDetectedInShellFormAndInLiveCompose() {
        String snapshot = """
                services:
                  cache:
                    image: redis:7
                    volumes: ["./_data/redis:/data"]
                    labels: {spaas.backup: redis}
                """;
        String shForm = snapshot.replace("    image: redis:7\n",
                "    image: redis:7\n    command: [\"sh\", \"-c\", \"exec redis-server --appendonly 'yes'\"]\n");
        String live = snapshot.replace("    image: redis:7\n",
                "    image: redis:7\n    command: sh -c \"redis-server --appendonly yes\"\n");
        RestoreSteps fromSh = new RestoreSteps("/w", "/services/alfa", "c",
                ComposeFile.parse(shForm.getBytes(StandardCharsets.UTF_8)), Map.of(), Set.of("db/cache.rdb"), true,
                false, false);
        assertTrue(fromSh.appendOnly("cache"));

        // snimka bez AOF-a, ali trenutni compose (u kojem redis kreće nakon vraćanja) ga ima
        RestoreSteps steps = new RestoreSteps("/w", "/services/alfa", "c",
                ComposeFile.parse(snapshot.getBytes(StandardCharsets.UTF_8)), Map.of(), Set.of("db/cache.rdb"), true,
                false, false);
        assertTrue(steps.problems(List.of("cache")).isEmpty());
        List<String> problems = steps.problems(ComposeFile.parse(live.getBytes(StandardCharsets.UTF_8)));
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("appendonly"), problems.toString());
    }

    @Test
    void mariadbIsRestartedAfterRestoreSoGrantsApply() {
        RestoreSteps steps = new RestoreSteps("/w", "/services/alfa", "docker compose -f c",
                ComposeFile.parse(COMPOSE.getBytes(StandardCharsets.UTF_8)), Map.of("maria", "mariadb"),
                Set.of("db/maria.sql.zst"), true, false, true);

        String sh = steps.liveDbShell();
        int restore = sh.indexOf("zstd -dc");
        int restart = sh.indexOf("docker compose -f c restart maria");
        assertTrue(restore >= 0 && restart > restore, sh);
    }

    @Test
    void isolatedCopyDropsPortsContainerNameAndEdge() {
        String compose = """
                services:
                  web:
                    image: nginx:1.27
                    container_name: web
                    ports: ["10.0.0.2:8080:80"]
                    networks: {internal: {}, edge: {aliases: [web]}}
                  db:
                    image: postgres:16
                    networks: [internal, edge]
                networks:
                  internal: {}
                  edge: {external: true}
                """;
        ComposeFile original = ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8));
        ComposeFile copy = ComposeFile.parse(original.isolatedCopy().toYaml());

        for (String c : List.of("web", "db")) {
            assertTrue(copy.ports(c).isEmpty(), c);
            assertEquals(List.of("internal"), copy.networks(c), c);
        }
        assertFalse(new String(copy.toYaml(), StandardCharsets.UTF_8).contains("container_name"));
        assertFalse(new String(copy.toYaml(), StandardCharsets.UTF_8).contains("external"));
        assertEquals(List.of("10.0.0.2:8080:80"), original.ports("web"), "original se ne mijenja");
    }

    @Test
    void postgresDumpNamesAreValidatedAndOwnedByTheirContainer() {
        String compose = """
                services:
                  db: {image: postgres:16, labels: {spaas.backup: postgres}}
                  db-x: {image: postgres:16, labels: {spaas.backup: postgres}}
                """;
        RestoreSteps steps = new RestoreSteps("/w", "/services/alfa", "c",
                ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8)), Map.of(),
                Set.of("db/db-app.dump", "db/db-x-other.dump", "db/db-bad name.dump", "db/db--clean.dump",
                        "db/db-globals.sql"), true, false, false);

        assertEquals(Map.of("app", "db/db-app.dump"), steps.postgresDumps("db"));
        assertEquals(Map.of("other", "db/db-x-other.dump"), steps.postgresDumps("db-x"));
    }
}
