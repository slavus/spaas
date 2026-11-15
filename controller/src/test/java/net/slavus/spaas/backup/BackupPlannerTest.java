package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupPlannerTest {

    static final String COMPOSE = """
            services:
              db:
                image: postgres:17
                env_file: .env
                labels:
                  spaas.backup: postgres
                volumes:
                  - ./_data/db:/var/lib/postgresql/data
              app:
                image: gitea/gitea:1.22
                env_file: .env
                labels:
                  spaas.backup: files
                volumes:
                  - ./_data/files:/data
              worker:
                image: busybox:1.36
                env_file: .env
                labels:
                  spaas.backup: none
            """;

    static final ClusterConfig CLUSTER = new ClusterConfig("c", "example.hr", "a@example.hr", null, null, null,
            "edge", "/services", false, null, null, 0);

    static NodeConfig node(String basePath) {
        return new NodeConfig("n1", "10.0.0.1", 22, "root", "SHA256:x", null, Map.of(), List.of(),
                NodeConfig.Mode.SSH, basePath);
    }

    static ServiceSpec spec(String mode, List<String> pre, List<String> post) {
        ServiceSpec.Backup b = mode == null ? null
                : new ServiceSpec.Backup(mode, "0 3 * * *", new ServiceSpec.Keep(3, 7, 4, 6), null, pre, post);
        return new ServiceSpec("web", "n1", Map.of(), null, new ServiceSpec.Expose("app", 3000), null, b,
                List.of());
    }

    static ComposeFile compose(String yaml) {
        return ComposeFile.parse(yaml.getBytes(StandardCharsets.UTF_8));
    }

    static BackupPlan plan(String mode) {
        return BackupPlanner.plan(spec(mode, List.of(), List.of()), compose(COMPOSE), CLUSTER, node(null), "abc123");
    }

    static List<BackupStep> ofKind(BackupPlan p, String kind) {
        return p.steps().stream().filter(s -> s.kind().equals(kind)).toList();
    }

    static int indexOfKind(BackupPlan p, String kind) {
        for (int i = 0; i < p.steps().size(); i++) {
            if (p.steps().get(i).kind().equals(kind)) {
                return i;
            }
        }
        return -1;
    }

    static final String C = "docker compose -f /services/web/compose.yml --project-name web";

    @TempDir
    Path tmp;

    @Test
    void certsDirExcluded() {
        // isporučeni certifikati (plan 12) nisu u backupu: ključ ne ide u snimku, a nakon vraćanja ih spaas isporuči
        String yaml = COMPOSE.replace("      - ./_data/files:/data\n",
                "      - ./_data/files:/data\n      - ./_data/certs/web.example.hr:/certs:ro\n");
        for (String mode : List.of("online", "app-stop", "full-stop")) {
            BackupPlan p = BackupPlanner.plan(spec(mode, List.of(), List.of()), compose(yaml), CLUSTER, node(null),
                    "abc123");
            for (BackupStep s : p.steps()) {
                if (s.kind().equals("copy") || s.kind().equals("presync")) {
                    assertFalse(s.shell().contains("_data/certs"), mode + ": " + s.shell());
                    if (s.shell().contains("snap_rsync /services/web/_data/ ")) {
                        assertTrue(s.shell().contains("--exclude=/certs/"), mode + ": " + s.shell());
                    }
                }
            }
            assertFalse(p.snapshotTree().contains("data/certs/"), mode + ": " + p.snapshotTree());
        }
        BackupPlan full = BackupPlanner.plan(spec("full-stop", List.of(), List.of()), compose(yaml), CLUSTER,
                node(null), "abc123");
        assertTrue(ofKind(full, "copy").getFirst().shell().contains("--exclude=/certs/"));
    }

    @Test
    void onlinePostgresAndFiles() {
        BackupPlan p = plan("online");
        assertEquals("online", p.mode());
        assertEquals("web", p.service());
        List<String> dumps = ofKind(p, "dump").stream().map(BackupStep::shell).toList();
        assertEquals(2, dumps.size());
        // svaka baza koja nije predložak: popis i pg_dump unutar kontejnera, ime kao pozicijski argument
        String each = dumps.get(0);
        assertTrue(each.contains(C + " exec -T db sh -c 'psql -U \"$POSTGRES_USER\" -d postgres -Atc"
                + " \"select datname from pg_database where not datistemplate\"'"), each);
        assertTrue(each.contains(C + " exec -T db sh -c 'pg_dump -Fc -U \"$POSTGRES_USER\" -d \"$1\"' sh \"$dbname\""
                + " </dev/null > \"$SNAP\"/db/db-\"$dbname\".dump"), each);
        assertTrue(each.contains("^[A-Za-z0-9_.][A-Za-z0-9_.-]*$"), each);
        assertEquals(C + " exec -T db sh -c 'pg_dumpall --globals-only -U \"$POSTGRES_USER\"' > \"$SNAP\"/db/db-globals.sql",
                dumps.get(1));
        List<String> copies = ofKind(p, "copy").stream().map(BackupStep::shell).toList();
        assertEquals(List.of("snap_rsync /services/web/_data/files/ files/"), copies);
        assertTrue(ofKind(p, "stop").isEmpty());
        assertTrue(ofKind(p, "start").isEmpty());
        assertTrue(ofKind(p, "presync").isEmpty(), "online: jedan prolaz dok servis radi");
        assertTrue(p.snapshotTree().containsAll(List.of("manifest.json", "config/compose.yml", "config/app.yml",
                "config/env.age", "db/db-*.dump", "db/db-globals.sql", "data/files/")));
        assertFalse(p.snapshotTree().contains("data/db/"));
        assertEquals(List.of("space", "config", "dump", "copy", "manifest", "prune", "offsite"),
                p.steps().stream().map(BackupStep::kind).distinct().toList());
        // procjena mjesta: kopirani direktoriji datoteka i direktoriji baza (za dumpove), plus 1 GiB
        String space = ofKind(p, "space").getFirst().shell();
        assertTrue(space.contains("copy_kb=\"$(dir_kb /services/web/_data/files)\""), space);
        assertTrue(space.contains("dump_kb=\"$(dir_kb /services/web/_data/db)\""), space);
        assertTrue(space.contains("need_kb=$(( copy_kb + dump_kb + 1048576 ))"), space);
        assertEquals(1, ofKind(p, "manifest").size());
        assertTrue(ofKind(p, "manifest").getFirst().shell().contains("\"db\":\"postgres\""));
    }

    @Test
    void appStopStopsOnlyAppContainers() {
        BackupPlan p = plan("app-stop");
        List<BackupStep> stops = ofKind(p, "stop");
        assertEquals(1, stops.size());
        String stop = stops.getFirst().shell();
        assertTrue(stop.contains("running=\"$(" + C + " ps --services --status running)\""), stop);
        assertTrue(stop.contains("for c in app worker; do"), stop);
        assertTrue(stop.contains(C + " stop \"${STOPPED[@]}\""), stop);
        assertFalse(stop.contains(" db"), stop);
        int presync = indexOfKind(p, "presync");
        int stopI = indexOfKind(p, "stop");
        int dump = indexOfKind(p, "dump");
        int copy = indexOfKind(p, "copy");
        int start = indexOfKind(p, "start");
        assertTrue(presync >= 0 && presync < stopI && stopI < dump && dump < copy && copy < start,
                p.steps().toString());
        assertTrue(ofKind(p, "presync").getFirst().shell().contains("snap_rsync /services/web/_data/files/ files/"));
        assertTrue(ofKind(p, "start").getFirst().shell().contains(C + " start \"${STOPPED[@]}\""));
    }

    @Test
    void fullStopColdCopiesWholeData() {
        BackupPlan p = plan("full-stop");
        String stop = ofKind(p, "stop").getFirst().shell();
        assertTrue(stop.contains("running=\"$(" + C + " ps --services --status running)\""), stop);
        assertTrue(stop.endsWith(C + " stop"), stop);
        assertTrue(ofKind(p, "dump").isEmpty());
        List<BackupStep> copies = ofKind(p, "copy");
        assertEquals(1, copies.size());
        assertTrue(copies.getFirst().shell().contains("snap_rsync /services/web/_data/ ''"));
        String presync = ofKind(p, "presync").getFirst().shell();
        assertTrue(presync.contains("snap_rsync /services/web/_data/ ''"), presync);
        assertTrue(presync.endsWith("find \"$SNAP\"/data -type f -newermt \"@$(( PRESYNC_START - 2 ))\" -delete"),
                presync);
        assertTrue(indexOfKind(p, "presync") < indexOfKind(p, "stop"));
        assertTrue(ofKind(p, "start").getFirst().shell().contains(C + " start \"${STOPPED[@]}\""));
        String space = ofKind(p, "space").getFirst().shell();
        assertTrue(space.contains("copy_kb=\"$(dir_kb /services/web/_data)\""), space);
        assertTrue(space.contains("dump_kb=\"$(dir_kb)\""), space);
        assertTrue(p.snapshotTree().containsAll(List.of("data/db/", "data/files/")));
    }

    @Test
    void hooksRunAsCommandsInServiceDirectory() {
        BackupPlan p = BackupPlanner.plan(
                spec("online", List.of("docker compose exec -T app php occ maintenance:mode --on", "touch /tmp/x"),
                        List.of("docker compose exec -T app php occ maintenance:mode --off")),
                compose(COMPOSE), CLUSTER, node(null), "abc123");
        List<String> hooks = ofKind(p, "hook").stream().map(BackupStep::shell).toList();
        assertEquals(List.of(
                "(cd /services/web && docker compose exec -T app php occ maintenance:mode --on\n)",
                "(cd /services/web && touch /tmp/x\n)",
                "(cd /services/web && docker compose exec -T app php occ maintenance:mode --off\n)"), hooks);
        assertEquals(List.of("(cd /services/web && docker compose exec -T app php occ maintenance:mode --off\n)"),
                p.postHooks().stream().map(BackupStep::shell).toList());
        // pre hookovi idu prije svega osim provjere mjesta, post nakon starta, a prije manifesta
        assertEquals(0, indexOfKind(p, "space"));
        assertEquals(1, indexOfKind(p, "hook"));
        assertTrue(p.steps().indexOf(p.postHooks().getFirst()) < indexOfKind(p, "manifest"));
    }

    @Test
    void unknownComposeDefaultsFullStop() {
        String unknown = """
                services:
                  web:
                    image: nginx:1.27
                    volumes:
                      - ./_data/html:/usr/share/nginx/html
                  cache:
                    image: memcached:1.6
                """;
        ServiceSpec s = new ServiceSpec("web", "n1", Map.of(), null, null, null, null, List.of());
        BackupPlan p = BackupPlanner.plan(s, compose(unknown), CLUSTER, node(null), "abc123");
        assertEquals("full-stop", p.mode());
        assertEquals(Strategy.FILES, Strategy.of(compose(unknown), "web"));
        assertEquals(Strategy.NONE, Strategy.of(compose(unknown), "cache"));
        assertEquals(Strategy.POSTGRES, Strategy.of(compose(COMPOSE), "db"));
        assertEquals(3, p.keepLocal());
        assertThrows(IllegalArgumentException.class, () -> plan("hot"));
    }

    @Test
    void noneStrategySkipsContainer() {
        for (String mode : List.of("online", "app-stop")) {
            BackupPlan p = plan(mode);
            for (BackupStep s : p.steps()) {
                if (s.kind().equals("dump") || s.kind().equals("copy")) {
                    assertFalse(s.shell().contains("worker"), s.shell());
                }
            }
            assertFalse(p.snapshotTree().stream().anyMatch(t -> t.contains("worker")));
        }
    }

    @Test
    void passwordNeverInHostArguments() {
        String withSecrets = """
                services:
                  db:
                    image: postgres:17
                    environment:
                      POSTGRES_PASSWORD: hunter2
                    labels:
                      spaas.backup: postgres
                  maria:
                    image: mariadb:11
                    environment:
                      MARIADB_ROOT_PASSWORD: hunter3
                    labels:
                      spaas.backup: mariadb
                  cache:
                    image: redis:7
                    environment:
                      REDIS_PASSWORD: hunter4
                """;
        BackupPlan p = BackupPlanner.plan(spec("online", List.of(), List.of()), compose(withSecrets), CLUSTER,
                node(null), "abc123");
        assertEquals(4, ofKind(p, "dump").size());
        for (BackupStep s : p.steps()) {
            assertFalse(s.shell().contains("hunter"), s.shell());
            String outsideSingleQuotes = s.shell().replaceAll("'[^']*'", "''");
            assertFalse(outsideSingleQuotes.contains("PASSWORD"), s.shell());
            assertFalse(outsideSingleQuotes.contains("$POSTGRES_"), s.shell());
        }
        String maria = ofKind(p, "dump").stream().map(BackupStep::shell).filter(x -> x.contains("maria"))
                .findFirst().orElseThrow();
        assertTrue(maria.contains("MYSQL_PWD=\"$pw\""), maria);
        assertTrue(maria.endsWith("' | zstd -q > \"$SNAP\"/db/maria.sql.zst"), maria);
    }

    @Test
    void mysqlImageUsesMysqldumpAndPasswordFile() throws Exception {
        String mysql = """
                services:
                  db:
                    image: mysql:8
                    volumes:
                      - ./_data/db:/var/lib/mysql
                """;
        BackupPlan p = BackupPlanner.plan(spec("online", List.of(), List.of()), compose(mysql), CLUSTER, node(null),
                "abc123");
        String dump = ofKind(p, "dump").getFirst().shell();
        String prefix = C + " exec -T db sh -c '";
        assertTrue(dump.startsWith(prefix), dump);
        String inner = dump.substring(prefix.length(), dump.indexOf("' | zstd"));
        assertTrue(inner.contains("command -v mariadb-dump || command -v mysqldump"), inner);

        // ponašanje unutarnje naredbe u sh: mysql image nema mariadb-dump, lozinka iz *_FILE ide u MYSQL_PWD
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path fake = bin.resolve("mysqldump");
        Files.writeString(fake, "#!/bin/sh\necho \"pwd=$MYSQL_PWD args=$*\"\n");
        Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwxr-xr-x"));
        // PATH sadrži samo bin (lokalni mariadb-dump ne smije se naći); cat treba za *_FILE
        Path cat = Files.exists(Path.of("/usr/bin/cat")) ? Path.of("/usr/bin/cat") : Path.of("/bin/cat");
        Files.createSymbolicLink(bin.resolve("cat"), cat);
        Path pwFile = tmp.resolve("pw");
        Files.writeString(pwFile, "s3cr3t");
        for (Map<String, String> env : List.of(Map.of("MYSQL_ROOT_PASSWORD_FILE", pwFile.toString()),
                Map.of("MYSQL_ROOT_PASSWORD", "s3cr3t"), Map.of("MARIADB_ROOT_PASSWORD_FILE", pwFile.toString()))) {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", inner).redirectErrorStream(true);
            pb.environment().put("PATH", bin.toString());
            pb.environment().keySet().removeIf(k -> k.contains("ROOT_PASSWORD"));
            pb.environment().putAll(env);
            Process proc = pb.start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, proc.exitValue(), out);
            assertEquals("pwd=s3cr3t args=--single-transaction --routines --triggers --all-databases -uroot\n", out);
        }
    }

    @Test
    void sqliteUsesPinnedHelperImageOverHostDir() {
        String sq = """
                services:
                  kuma:
                    image: louislam/uptime-kuma:1
                    labels:
                      spaas.backup: sqlite
                      spaas.backup.sqlite: /app/data/kuma.db
                    volumes:
                      - ./_data/kuma:/app/data
                """;
        BackupPlan p = BackupPlanner.plan(spec("online", List.of(), List.of()), compose(sq), CLUSTER,
                node("/srv"), "abc123");
        assertTrue(SpaasImages.node().matches("[a-z0-9./:-]+/spaas-node:[0-9][0-9A-Za-z.-]*"), SpaasImages.node());
        String dump = ofKind(p, "dump").getFirst().shell();
        assertTrue(dump.contains("docker run --rm --pull never -v /srv/web/_data/kuma:/d " + SpaasImages.node()
                + " sqlite3 /d/kuma.db \".backup '/d/.spaas-backup.sqlite3'\""), dump);
        assertTrue(dump.contains("mv /srv/web/_data/kuma/.spaas-backup.sqlite3 \"$SNAP\"/db/kuma.sqlite3"), dump);
        String copy = ofKind(p, "copy").getFirst().shell();
        assertTrue(copy.startsWith("snap_rsync /srv/web/_data/kuma/ kuma/ --exclude=/kuma.db"), copy);
        assertTrue(p.snapshotTree().contains("db/kuma.sqlite3"));
    }

    @Test
    void stepsForEveryModeAndOffsiteOnlyWithTarget() {
        BackupPlan p = BackupPlanner.plan(spec("online", List.of(), List.of()), compose(COMPOSE), CLUSTER,
                node(null), "abc123", "s3:https://s3.example.hr/bucket");
        assertEquals(List.of("online", "app-stop", "full-stop"), List.copyOf(p.stepsByMode().keySet()));
        assertEquals(p.steps(), p.stepsByMode().get("online"));
        String offsite = ofKind(p, "offsite").getFirst().shell();
        assertTrue(offsite.contains("RESTIC_REPOSITORY=s3:https://s3.example.hr/bucket/spaas/web"), offsite);
        assertTrue(offsite.contains("restic backup \"$SNAP\" --tag web ${KEEP_UNTIL:+--tag spaas-final --tag \"keep-until-$KEEP_UNTIL\"} --host \"$NODE\""), offsite);
        assertFalse(ofKind(plan("online"), "offsite").getFirst().shell().contains("restic backup"));
    }
}
