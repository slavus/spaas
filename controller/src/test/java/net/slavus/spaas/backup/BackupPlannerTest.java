package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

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

    @Test
    void onlinePostgresAndFiles() {
        BackupPlan p = plan("online");
        assertEquals("online", p.mode());
        assertEquals("web", p.service());
        List<String> dumps = ofKind(p, "dump").stream().map(BackupStep::shell).toList();
        assertEquals(List.of(
                C + " exec -T db sh -c 'pg_dump -Fc -U \"$POSTGRES_USER\" \"$POSTGRES_DB\"' > \"$SNAP\"/db/db.dump",
                C + " exec -T db sh -c 'pg_dumpall --globals-only -U \"$POSTGRES_USER\"' > \"$SNAP\"/db/db-globals.sql"),
                dumps);
        List<String> copies = ofKind(p, "copy").stream().map(BackupStep::shell).toList();
        assertEquals(List.of("rsync -a --delete /services/web/_data/files/ \"$SNAP\"/data/files/"), copies);
        assertTrue(ofKind(p, "stop").isEmpty());
        assertTrue(ofKind(p, "start").isEmpty());
        assertTrue(p.snapshotTree().containsAll(List.of("manifest.json", "config/compose.yml", "config/app.yml",
                "config/env.age", "db/db.dump", "db/db-globals.sql", "data/files/")));
        assertFalse(p.snapshotTree().contains("data/db/"));
        assertEquals(List.of("config", "dump", "copy", "manifest", "prune", "offsite"),
                p.steps().stream().map(BackupStep::kind).distinct().toList());
        assertEquals(1, ofKind(p, "manifest").size());
        assertTrue(ofKind(p, "manifest").getFirst().shell().contains("\"db\":\"postgres\""));
    }

    @Test
    void appStopStopsOnlyAppContainers() {
        BackupPlan p = plan("app-stop");
        List<BackupStep> stops = ofKind(p, "stop");
        assertEquals(1, stops.size());
        assertTrue(stops.getFirst().shell().contains(C + " stop app worker"), stops.getFirst().shell());
        assertFalse(stops.getFirst().shell().contains(" db"));
        int stop = indexOfKind(p, "stop");
        int dump = indexOfKind(p, "dump");
        int copy = indexOfKind(p, "copy");
        int start = indexOfKind(p, "start");
        assertTrue(stop < dump && dump < copy && copy < start, p.steps().toString());
        assertTrue(ofKind(p, "start").getFirst().shell().contains(C + " start app worker"));
    }

    @Test
    void fullStopColdCopiesWholeData() {
        BackupPlan p = plan("full-stop");
        assertTrue(ofKind(p, "stop").getFirst().shell().contains(C + " stop\n")
                || ofKind(p, "stop").getFirst().shell().endsWith(C + " stop"));
        assertTrue(ofKind(p, "dump").isEmpty());
        List<BackupStep> copies = ofKind(p, "copy");
        assertEquals(1, copies.size());
        assertTrue(copies.getFirst().shell().contains("rsync -a /services/web/_data/ \"$SNAP\"/data/"));
        assertTrue(ofKind(p, "start").getFirst().shell().contains(C + " start"));
        assertTrue(p.snapshotTree().containsAll(List.of("data/db/", "data/files/")));
    }

    @Test
    void hooksRunInContainerUnlessHostPrefixed() {
        BackupPlan p = BackupPlanner.plan(
                spec("online", List.of("php occ maintenance:mode --on", "host:touch /tmp/x",
                        "db: psql -c 'select 1'"), List.of("php occ maintenance:mode --off")),
                compose(COMPOSE), CLUSTER, node(null), "abc123");
        List<String> hooks = ofKind(p, "hook").stream().map(BackupStep::shell).toList();
        assertEquals(List.of(
                C + " exec -T app sh -c 'php occ maintenance:mode --on'",
                "(cd /services/web && touch /tmp/x)",
                C + " exec -T db sh -c 'psql -c '\\''select 1'\\'''",
                C + " exec -T app sh -c 'php occ maintenance:mode --off'"), hooks);
        assertEquals(List.of(C + " exec -T app sh -c 'php occ maintenance:mode --off'"),
                p.postHooks().stream().map(BackupStep::shell).toList());
        // pre hookovi idu prije svega, post nakon starta, a prije manifesta
        assertEquals(0, indexOfKind(p, "hook"));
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
        assertTrue(maria.contains("exec -T maria sh -c 'MYSQL_PWD=\"$MARIADB_ROOT_PASSWORD\" mariadb-dump"
                + " --single-transaction --routines --triggers --all-databases -uroot' | zstd -q >"
                + " \"$SNAP\"/db/maria.sql.zst"), maria);
    }

    @Test
    void sqliteUsesHelperContainerOverHostDir() {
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
        String dump = ofKind(p, "dump").getFirst().shell();
        assertTrue(dump.contains("docker run --rm -v /srv/web/_data/kuma:/d spaas/node sqlite3 /d/kuma.db"
                + " \".backup '/d/.spaas-backup.sqlite3'\""), dump);
        assertTrue(dump.contains("mv /srv/web/_data/kuma/.spaas-backup.sqlite3 \"$SNAP\"/db/kuma.sqlite3"), dump);
        String copy = ofKind(p, "copy").getFirst().shell();
        assertTrue(copy.startsWith("rsync -a --delete --exclude=/kuma.db"), copy);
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
        assertTrue(offsite.contains("restic backup \"$SNAP\" --tag web --host \"$NODE\""), offsite);
        assertFalse(ofKind(plan("online"), "offsite").getFirst().shell().contains("restic backup"));
    }
}
