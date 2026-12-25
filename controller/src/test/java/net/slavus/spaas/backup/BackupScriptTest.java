package net.slavus.spaas.backup;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupScriptTest {

    private static final ObjectMapper JSON = Mappers.json();

    /**
     * Lažni docker: bilježi pozive; ispisuje "DUMP" za pg_dump; puca ako argumenti sadrže $FAIL_ON; ubija skriptu
     * (SIGKILL, bez trapa) ako sadrže $KILL_ON; uz {@code stop} bilježi sadržaj {@code .stopped}.
     */
    private static final String DOCKER_SHIM = """
            #!/usr/bin/env bash
            echo "docker $*" >> "$SHIM_LOG"
            if [ -n "${FAIL_ON:-}" ] && [[ "$*" == *"$FAIL_ON"* ]]; then
              echo "lažni docker: pukao" >&2
              exit 1
            fi
            if [ -n "${KILL_ON:-}" ] && [[ "$*" == *"$KILL_ON"* ]]; then
              kill -9 "$PPID"
              exit 137
            fi
            if [[ "$*" == *" stop"* ]] && [ -f "$SPAAS_BACKUPS/web/.stopped" ]; then
              sed 's/^/stopped-file: /' "$SPAAS_BACKUPS/web/.stopped" >> "$SHIM_LOG"
            fi
            # izmjena pri zaustavljanju uz istu veličinu i isti mtime (granularnost vremena datoteka)
            if [[ "$*" == *" stop"* ]] && [ -n "${MUTATE_FILE:-}" ]; then
              m="$(stat -c %Y "$MUTATE_FILE")"
              printf 'B\\n' > "$MUTATE_FILE"
              touch -d "@$m" "$MUTATE_FILE"
            fi
            if [ -n "${PROBE_PROGRESS:-}" ] && [ -f "$SPAAS_BACKUPS/web/progress.json" ]; then
              cat "$SPAAS_BACKUPS/web/progress.json" >> "$SHIM_LOG.progress"
            fi
            case "$*" in
              *"pg_database"*) printf '%b' "${PG_DATABASES:-app\\n}" ;;
              *"pg_dump -Fc"*) echo "$*" | sed 's/.* sh /DUMP /' ;;
              *"pg_dumpall"*) echo GLOBALS ;;
              *"ps --services --status running"*) printf '%b' "${RUNNING:-db\\napp\\nworker\\n}" ;;
              *"config --services"*) printf '%b' "${SERVICES:-db\\napp\\nworker\\n}" ;;
              *"ps -a --services"*) printf '%b' "${CONTAINERS:-db\\napp\\nworker\\n}" ;;
              *" ps -a -q "*)
                if [ "${NO_CID:-}" != "${!#}" ]; then
                  echo "cid-${!#}"
                fi ;;
              *" ps -q "*) echo cid123 ;;
              *"{{.Config.Image}}"*) c="${!#}"; echo "runtime/${c#cid-}:2" ;;
              *"redis-cli BGSAVE"*) echo "${REDIS_BGSAVE-Background saving started}" ;;
              *"redis-cli LASTSAVE"*)
                if [ -n "${REDIS_LASTSAVE+x}" ]; then
                  echo "$REDIS_LASTSAVE"
                else
                  n=$(( $(cat "$SHIM_LOG.ls" 2>/dev/null || echo 1000) + 1 ))
                  echo "$n" > "$SHIM_LOG.ls"
                  echo "$n"
                fi ;;
              "cp "*) echo RDB > "${!#}" ;;
              *"image inspect"*) echo "gitea/gitea@sha256:dig" ;;
              *"inspect"*) echo sha256:img ;;
            esac
            exit 0
            """;

    /** Pravi rsync, uz zapis poziva (redoslijed prema docker stop/start). */
    private static final String RSYNC_SHIM = """
            #!/usr/bin/env bash
            echo "rsync $*" >> "$SHIM_LOG"
            n=$(( $(cat "$SHIM_LOG.rsync" 2>/dev/null || echo 0) + 1 ))
            echo "$n" > "$SHIM_LOG.rsync"
            # $RSYNC_24_ON=<n>: n-ti poziv kopira pa izlazi s 24 (datoteke nestale tijekom prijenosa)
            if [ "${RSYNC_24_ON:-}" = "$n" ]; then
              PATH="${PATH#*:}" rsync "$@"
              exit 24
            fi
            # $PROBE_PROGRESS: ispiše redak napretka kao rsync --info=progress2 (37 %), ostaje dovoljno dugo da skripta
            # zapiše napredak, pa ga bilježi
            if [ -n "${PROBE_PROGRESS:-}" ]; then
              printf '        1,024  37%%    1.00MB/s    0:00:01 (xfr#1, to-chk=2/3)\\r'
              sleep 2.5
              cat "$SPAAS_BACKUPS/web/progress.json" >> "$SHIM_LOG.progress"
              PATH="${PATH#*:}" exec rsync "$@"
            fi
            PATH="${PATH#*:}" exec rsync "$@"
            """;

    /** Pravi df, osim kad je zadan $FAKE_AVAIL_KB (slobodno mjesto u KiB). */
    private static final String DF_SHIM = """
            #!/usr/bin/env bash
            if [ -n "${FAKE_AVAIL_KB:-}" ]; then
              printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\\nfake 1 1 %s 1%% /\\n' "$FAKE_AVAIL_KB"
              exit 0
            fi
            PATH="${PATH#*:}" exec df "$@"
            """;

    private static final String RESTIC_SHIM = """
            #!/usr/bin/env bash
            echo "restic $* repo=$RESTIC_REPOSITORY pass=$RESTIC_PASSWORD_FILE key=${AWS_ACCESS_KEY_ID:-}" >> "$SHIM_LOG"
            # $RESTIC_FAIL: slanje snimke (restic backup) ne uspijeva
            if [ -n "${RESTIC_FAIL:-}" ] && [ "${1:-}" = "backup" ]; then
              exit 1
            fi
            exit 0
            """;

    @TempDir
    Path tmp;

    private Path base;
    private Path backups;
    private Path etc;
    private Path log;

    private BackupPlan plan(String mode, String target, List<String> pre, List<String> post) {
        return plan(BackupPlannerTest.COMPOSE, mode, target, pre, post);
    }

    private BackupPlan plan(String compose, String mode, String target, List<String> pre, List<String> post) {
        base = tmp.resolve("services");
        return BackupPlanner.plan(
                new ServiceSpec("web", "n1", Map.of(), null, new ServiceSpec.Expose("app", 3000), null,
                        new ServiceSpec.Backup(mode, null, new ServiceSpec.Keep(2, 7, 4, 6), null, pre, post),
                        List.of()),
                BackupPlannerTest.compose(compose), BackupPlannerTest.CLUSTER,
                BackupPlannerTest.node(base.toString()), "abc123", target);
    }

    private Path prepare(BackupPlan p) throws IOException {
        backups = tmp.resolve("backups");
        etc = tmp.resolve("etc");
        log = tmp.resolve("shim.log");
        Path svc = base.resolve("web");
        Files.createDirectories(svc.resolve("_data/files/sub"));
        Files.createDirectories(svc.resolve("_data/db"));
        Files.writeString(svc.resolve("compose.yml"), BackupPlannerTest.COMPOSE);
        Files.writeString(svc.resolve("app.yml"), "name: web\n");
        Files.writeString(svc.resolve("_data/files/a.txt"), "a\n");
        Files.writeString(svc.resolve("_data/files/sub/b.txt"), "b\n");
        Files.writeString(svc.resolve("_data/db/PG_VERSION"), "17\n");
        Files.createDirectories(etc.resolve("backup/web"));
        Files.writeString(etc.resolve("backup/web/env.age"), "age-encrypted\n");
        Files.createDirectories(etc.resolve("restic"));
        Files.writeString(etc.resolve("restic/web.pass"), "pw\n");
        Files.writeString(etc.resolve("restic/node.env"), "AWS_ACCESS_KEY_ID=nodekey\n");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        shim(bin.resolve("docker"), DOCKER_SHIM);
        shim(bin.resolve("restic"), RESTIC_SHIM);
        shim(bin.resolve("rsync"), RSYNC_SHIM);
        shim(bin.resolve("df"), DF_SHIM);
        Path script = tmp.resolve("web.sh");
        Files.writeString(script, BackupScript.render(p, base.toString()));
        return script;
    }

    private static void shim(Path f, String body) throws IOException {
        Files.writeString(f, body);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private int run(Path script, Map<String, String> extraEnv) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", script.toString()).redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        env.put("SPAAS_BACKUPS", backups.toString());
        env.put("SPAAS_ETC", etc.toString());
        env.put("SHIM_LOG", log.toString());
        env.remove("SPAAS_MODE");
        env.putAll(extraEnv);
        Process proc = pb.start();
        Files.write(tmp.resolve("out.log"), proc.getInputStream().readAllBytes());
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS));
        return proc.exitValue();
    }

    private static void assumeTools() {
        for (String t : List.of("bash", "jq", "flock", "sha256sum", "rsync")) {
            assumeTrue(onPath(t), t + " nije dostupan");
        }
    }

    private static boolean onPath(String tool) {
        return Stream.of(System.getenv("PATH").split(":")).anyMatch(d -> Files.isExecutable(Path.of(d, tool)));
    }

    private List<Path> snapshots() throws IOException {
        try (Stream<Path> s = Files.list(backups.resolve("web"))) {
            return s.filter(Files::isDirectory).sorted().toList();
        }
    }

    private JsonNode last() throws IOException {
        return JSON.readTree(backups.resolve("web/last.json").toFile());
    }

    @Test
    void scriptHasLockTrapManifestRetentionRestic() {
        String s = BackupScript.render(plan("online", "s3:https://s3.example.hr/b", List.of(), List.of()),
                "/services");
        assertTrue(s.startsWith("#!/usr/bin/env bash\n"));
        assertTrue(s.contains("set -euo pipefail"));
        assertTrue(s.contains("COMMIT=abc123"));
        assertTrue(s.contains("NODE=n1"));
        assertTrue(s.contains("MODE=\"${SPAAS_MODE:-$PLANNED_MODE}\""));
        assertTrue(s.contains("BACKUPS=\"${SPAAS_BACKUPS:-/backups}\""));
        assertTrue(s.contains("ETC=\"${SPAAS_ETC:-/etc/spaas}\""));
        // koraci su u funkciji po načinu; glavni tok: flock, trap, poziv funkcije načina, last.json ok
        int fn = s.indexOf("steps_online() {");
        int dump = s.indexOf("pg_dump -Fc", fn);
        int manifest = s.indexOf("sha256sum", fn);
        int prune = s.indexOf("KEEP_LOCAL ))", fn);
        int restic = s.indexOf("restic backup \"$SNAP\" --tag web ${KEEP_UNTIL:+--tag spaas-final --tag \"keep-until-$KEEP_UNTIL\"}"
                + " --host \"$NODE\" --retry-lock 30m\n", fn);
        int fnEnd = s.indexOf("\n}\n", fn);
        assertTrue(fn > 0 && fn < dump && dump < manifest && manifest < prune && prune < restic && restic < fnEnd, s);
        int lock = s.indexOf("flock -n 9");
        int trap = s.indexOf("trap on_exit EXIT");
        int call = s.indexOf("online) steps_online ;;");
        int ok = s.lastIndexOf("write_last ok");
        assertTrue(fnEnd < lock && lock < trap && trap < call && call < ok, s);
        assertTrue(s.contains("rm -rf -- \"$SNAP\""));
        assertTrue(s.contains("write_last failed \"${FAIL_REASON:-korak nije uspio: $CURRENT_STEP (izlaz $rc)}\""), s);
        assertTrue(s.contains("RESTIC_PASSWORD_FILE=\"$ETC\"/restic/web.pass"));
        assertTrue(s.contains("backup već radi"));
    }

    @Test
    void trapRestartsStoppedAndRunsPostHooks() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of("echo \"pre $PWD\" >> \"$SHIM_LOG\""),
                List.of("docker compose exec -T app php occ maintenance:mode --off")));
        int rc = run(script, Map.of("FAIL_ON", "pg_dumpall"));
        assertTrue(rc != 0);
        String calls = Files.readString(log);
        assertTrue(calls.contains("pre " + base.resolve("web") + "\n"), calls);
        assertTrue(calls.contains("stop app worker"), calls);
        assertTrue(calls.contains("pg_dump -Fc"), calls);
        assertTrue(calls.contains("start app worker"), calls);
        assertTrue(calls.contains("docker compose exec -T app php occ maintenance:mode --off"), calls);
        assertTrue(calls.indexOf("start app worker") > calls.indexOf("pg_dumpall"), calls);
        assertFalse(calls.contains("restic"), calls);
        JsonNode last = last();
        assertEquals("failed", last.get("status").asText());
        assertTrue(last.get("error").asText().contains("pg_dumpall") || last.get("error").asText().contains("db"),
                last.toString());
    }

    @Test
    void incompleteSnapshotRemoved() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        Path old = backups.resolve("web/20200101T000000Z");
        Files.createDirectories(old);
        Files.writeString(old.resolve("manifest.json"), "{}");
        int rc = run(script, Map.of("FAIL_ON", "pg_dumpall"));
        assertTrue(rc != 0);
        assertEquals(List.of(old), snapshots());
        assertEquals("failed", last().get("status").asText());
    }

    @Test
    void successfulRunWritesManifestPrunesAndUploads() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", "s3:https://s3.example.hr/b", List.of(), List.of()));
        String weird = "we\\ird\nname.txt";
        Files.writeString(base.resolve("web/_data/files").resolve(weird), "w\n");
        Path svcDir = backups.resolve("web");
        for (String ts : List.of("20200101T000000Z", "20200102T000000Z")) {
            Files.createDirectories(svcDir.resolve(ts));
            Files.writeString(svcDir.resolve(ts).resolve("manifest.json"), "{}");
        }
        // nepotpuna snimka (prekinuti backup, bez manifesta) se briše na početku; direktorij drugog imena ostaje
        Files.createDirectories(svcDir.resolve("20200103T000000Z/data"));
        Files.createDirectories(svcDir.resolve("nije-snimka"));
        int rc = run(script, Map.of());
        assertEquals(0, rc);
        List<Path> snaps = snapshots();
        assertEquals(3, snaps.size(), snaps.toString());
        assertEquals("20200102T000000Z", snaps.get(0).getFileName().toString());
        Path snap = snaps.get(1);
        assertEquals("nije-snimka", snaps.get(2).getFileName().toString());
        assertTrue(Files.readString(tmp.resolve("out.log")).contains("20200103T000000Z"), "brisanje je u logu");
        JsonNode m = JSON.readTree(snap.resolve("manifest.json").toFile());
        assertEquals("web", m.get("service").asText());
        assertEquals("abc123", m.get("commit").asText());
        assertEquals("online", m.get("mode").asText());
        assertEquals("postgres", m.get("strategies").get("db").asText());
        assertEquals("sha256:img", m.get("images").get("app").get("id").asText());
        assertEquals("gitea/gitea@sha256:dig", m.get("images").get("app").get("repoDigest").asText());
        JsonNode files = m.get("files");
        assertEquals(sha256("DUMP app\n"), files.get("db/db-app.dump").asText());
        assertEquals(sha256("w\n"), files.get("data/files/" + weird).asText(), files.toString());
        assertEquals(8, files.size(), files.toString());
        assertEquals(sha256("GLOBALS\n"), files.get("db/db-globals.sql").asText());
        assertEquals(sha256("b\n"), files.get("data/files/sub/b.txt").asText());
        assertEquals(sha256("name: web\n"), files.get("config/app.yml").asText());
        assertEquals(sha256("age-encrypted\n"), files.get("config/env.age").asText());
        assertTrue(files.has("config/compose.yml"));
        assertFalse(files.has("data/db/PG_VERSION"));
        assertTrue(m.get("sizeBytes").asLong() > 0);
        JsonNode last = last();
        assertEquals("ok", last.get("status").asText());
        assertFalse(last.has("error"));
        String calls = Files.readString(log);
        assertTrue(calls.contains("restic backup " + snap + " --tag web --host n1 --retry-lock 30m"
                + " repo=s3:https://s3.example.hr/b/spaas/web pass=" + etc + "/restic/web.pass key=nodekey"), calls);
        assertTrue(calls.contains("sh -c pg_dump -Fc -U \"$POSTGRES_USER\" -d \"$1\" sh app"), calls);
    }

    /**
     * Završna snimka (brisanje servisa, {@code SPAAS_KEEP_UNTIL}): oznaka {@link BackupScript#KEEP_UNTIL_FILE} je u
     * snimci i u manifestu, restic dobiva oznaku {@code keep-until-<datum>}, a lokalna retencija ne broji ni ne briše
     * snimku s oznakom koja još vrijedi. Snimka s isteklom oznakom ide pod uobičajenu retenciju.
     */
    @Test
    void finalSnapshotSurvivesRetention() throws Exception {
        assumeTools();
        // KEEP_LOCAL = 2
        Path script = prepare(plan("online", "s3:https://s3.example.hr/b", List.of(), List.of()));
        Path svcDir = backups.resolve("web");
        for (String ts : List.of("20200101T000000Z", "20200102T000000Z", "20200103T000000Z", "20200104T000000Z")) {
            Files.createDirectories(svcDir.resolve(ts));
            Files.writeString(svcDir.resolve(ts).resolve("manifest.json"), "{}");
        }
        Files.writeString(svcDir.resolve("20200101T000000Z/.keep-until"), "29991231\n"); // vrijedi
        Files.writeString(svcDir.resolve("20200102T000000Z/.keep-until"), "20200201\n"); // istekla
        // podaci obrisanog servisa (bez manifesta) nisu snimka
        Files.createDirectories(svcDir.resolve("final-20200101T000000Z-data/files"));

        int rc = run(script, Map.of("SPAAS_KEEP_UNTIL", "29991230"));

        assertEquals(0, rc, Files.readString(tmp.resolve("out.log")));
        List<String> names = snapshots().stream().map(p -> p.getFileName().toString()).toList();
        assertEquals(5, names.size(), names.toString());
        assertEquals(List.of("20200101T000000Z", "20200103T000000Z", "20200104T000000Z"), names.subList(0, 3));
        assertEquals("final-20200101T000000Z-data", names.get(4));
        Path snap = svcDir.resolve(names.get(3));
        assertEquals("29991230\n", Files.readString(snap.resolve(".keep-until")));
        JsonNode files = JSON.readTree(snap.resolve("manifest.json").toFile()).get("files");
        assertEquals(sha256("29991230\n"), files.get(".keep-until").asText(), files.toString());
        String calls = Files.readString(log);
        assertTrue(calls.contains("restic backup " + snap + " --tag web --tag spaas-final --tag keep-until-29991230"
                + " --host n1"), calls);
        assertEquals("ok", last().get("status").asText());

        // sljedeći redovni backup (bez oznake) i dalje čuva obje završne snimke; snimka je po sekundi
        Thread.sleep(1100);
        rc = run(script, Map.of());
        assertEquals(0, rc, Files.readString(tmp.resolve("out.log")));
        names = snapshots().stream().map(p -> p.getFileName().toString()).toList();
        assertTrue(names.contains("20200101T000000Z") && names.contains(snap.getFileName().toString()), names.toString());
        assertFalse(names.contains("20200103T000000Z"), names.toString());
        assertFalse(Files.readString(log).lines().filter(l -> l.startsWith("restic backup"))
                .reduce((a, b) -> b).orElseThrow().contains("keep-until"));
    }

    /** Povod snimke ({@code SPAAS_REASON}) ulazi u manifest; zadano je {@code schedule}. */
    @Test
    void manifestCarriesReason() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));

        assertEquals(0, run(script, Map.of()));
        assertEquals("schedule", JSON.readTree(snapshots().getFirst().resolve("manifest.json").toFile())
                .get("reason").asText());

        for (String reason : List.of("manual", "final", "safety", "verify")) {
            Thread.sleep(1100); // ime snimke je vrijeme s točnošću do sekunde
            assertEquals(0, run(script, Map.of("SPAAS_REASON", reason)), reason);
            JsonNode m = JSON.readTree(snapshots().getLast().resolve("manifest.json").toFile());
            assertEquals(reason, m.get("reason").asText());
        }
    }

    /** Neuspjeli pokušaj nema manifest, pa povod i način nosi {@code last.json}. */
    @Test
    void failedAttemptRecordsReasonAndModeInLastJson() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));

        assertTrue(run(script, Map.of("FAIL_ON", "pg_dump -Fc", "SPAAS_REASON", "manual")) != 0);

        assertEquals("failed", last().get("status").asText());
        assertEquals("manual", last().get("reason").asText(), last().toString());
        assertEquals("online", last().get("mode").asText(), last().toString());
    }

    @Test
    void unknownReasonFailsBackupWithoutSnapshot() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));

        int rc = run(script, Map.of("SPAAS_REASON", "x; rm -rf /"));

        assertTrue(rc != 0);
        assertEquals("failed", last().get("status").asText());
        assertTrue(last().get("error").asText().contains("SPAAS_REASON"), last().toString());
        assertTrue(snapshots().stream().noneMatch(p -> p.getFileName().toString().matches("\\d{8}T\\d{6}Z")));
    }

    /**
     * {@code progress.json} postoji dok backup traje (korak, a tijekom rsynca i postotak iz bajtova kopije prema
     * {@code du} izvora) i nestaje na kraju, uspješnom ili ne, da popis servisa ne prikaže završeni backup kao tekući.
     */
    @Test
    void progressMarkerShowsPhaseAndPercentAndDisappears() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));

        assertEquals(0, run(script, Map.of("PROBE_PROGRESS", "1", "SPAAS_PROGRESS_EVERY", "1")));

        List<String> seen = Files.readAllLines(Path.of(log + ".progress"));
        assertFalse(seen.isEmpty());
        boolean percent = false;
        for (String l : seen) {
            JsonNode n = JSON.readTree(l);
            assertFalse(n.get("phase").asText().isBlank(), l);
            if (n.has("percent")) {
                percent = true;
                assertTrue(n.get("percent").asInt() >= 0 && n.get("percent").asInt() <= 99, l);
            }
        }
        assertTrue(percent, "postotak tijekom rsynca: " + seen);
        // postotak je rsyncov (--info=progress2), ne du kopije prema du izvora
        assertTrue(seen.stream().anyMatch(l -> l.contains("\"percent\":37")), seen.toString());
        assertFalse(Files.exists(backups.resolve("web/progress.json")));

        Files.delete(Path.of(log + ".progress"));
        assertTrue(run(script, Map.of("FAIL_ON", "pg_dump -Fc")) != 0);
        assertEquals("failed", last().get("status").asText());
        assertFalse(Files.exists(backups.resolve("web/progress.json")));
    }

    /**
     * Dok su kontejneri zaustavljeni nema {@code du} preko izvora ni kopije: napredak čita rsyncov
     * {@code --info=progress2}, a čitač radi pod {@code nice}/{@code ionice} i piše najčešće svakih 30 s.
     */
    @Test
    void noDuWhileServiceIsStoppedAndWatcherIsNiced() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of(), List.of()));
        Path bin = tmp.resolve("bin");
        shim(bin.resolve("du"), """
                #!/usr/bin/env bash
                echo "du $*" >> "$SHIM_LOG"
                PATH="${PATH#*:}" exec du "$@"
                """);
        for (String tool : List.of("renice", "ionice")) {
            shim(bin.resolve(tool), "#!/usr/bin/env bash\necho \"" + tool + " $*\" >> \"$SHIM_LOG\"\nexit 0\n");
        }

        assertEquals(0, run(script, Map.of("PROBE_PROGRESS", "1", "SPAAS_PROGRESS_EVERY", "1")),
                Files.readString(tmp.resolve("out.log")));

        List<String> calls = Files.readAllLines(log);
        int stop = indexOf(calls, l -> l.startsWith("docker") && l.contains(" stop"));
        int start = indexOf(calls, l -> l.startsWith("docker") && l.contains(" start"));
        assertTrue(stop >= 0 && start > stop, calls.toString());
        for (String l : calls.subList(stop, start)) {
            assertFalse(l.startsWith("du "), "du dok je servis zaustavljen: " + calls);
        }
        assertTrue(calls.stream().filter(l -> l.startsWith("rsync ")).allMatch(l -> l.contains("--info=progress2")),
                calls.toString());
        assertTrue(calls.stream().anyMatch(l -> l.startsWith("renice -n 19")), calls.toString());
        assertTrue(calls.stream().anyMatch(l -> l.startsWith("ionice -c 3")), calls.toString());
        assertTrue(Files.readString(script).contains("PROGRESS_EVERY=\"${SPAAS_PROGRESS_EVERY:-30}\""));
    }

    @Test
    void invalidKeepUntilFailsBackup() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));

        int rc = run(script, Map.of("SPAAS_KEEP_UNTIL", "2026-12-09; rm -rf /"));

        assertTrue(rc != 0);
        assertEquals("failed", last().get("status").asText());
        assertTrue(last().get("error").asText().contains("SPAAS_KEEP_UNTIL"), last().toString());
        assertFalse(Files.exists(backups.resolve("web")) && snapshots().stream()
                .anyMatch(p -> p.getFileName().toString().matches("\\d{8}T\\d{6}Z")), "nema snimke");
    }

    /**
     * SFTP cilj: svaki poziv restica (u skripti, vraćanju, stanju i održavanju) dobiva isti {@code sftp.command} s
     * ključem noda, pinanim known_hosts i strogom provjerom host ključa; port je 23 za Storage Box.
     */
    @Test
    void sftpCommandUsesNodeKeyAndStrictKnownHosts() throws Exception {
        assumeTools();
        String target = "sftp:u123456@u123456.your-storagebox.de:/spaas";
        String repo = target + "/spaas/web";
        String ssh = "ssh -i /etc/spaas/ssh/backup_ed25519 -o IdentitiesOnly=yes -o BatchMode=yes"
                + " -o UserKnownHostsFile=/etc/spaas/ssh/known_hosts -o StrictHostKeyChecking=yes"
                + " -p 23 u123456@u123456.your-storagebox.de -s sftp";
        assertEquals(ssh, SftpTarget.parse(target).sshCommand());
        Path script = prepare(plan("online", target, List.of(), List.of()));
        // svaki argument u svojim zagradama: sftp.command mora stići kao jedan argument
        shim(tmp.resolve("bin/restic"), """
                #!/usr/bin/env bash
                { printf 'restic'; printf ' [%s]' "$@"; printf ' repo=%s\\n' "$RESTIC_REPOSITORY"; } >> "$SHIM_LOG"
                exit 0
                """);
        assertEquals(0, run(script, Map.of()), Files.readString(tmp.resolve("out.log")));
        String calls = Files.readString(log);
        String opt = "[-o] [sftp.command=" + ssh + "]";
        assertTrue(calls.contains("restic " + opt + " [cat] [config] repo=" + repo + "\n"), calls);
        assertTrue(calls.contains("restic " + opt + " [backup] "), calls);
        assertFalse(calls.lines().anyMatch(l -> l.startsWith("restic") && !l.startsWith("restic " + opt)), calls);

        // isti graditelj na svim mjestima koja pozivaju restic
        String option = SftpTarget.resticOption(repo);
        assertEquals(" -o 'sftp.command=" + ssh + "'", option);
        assertTrue(RestoreSteps.prepareRestic(repo, "web", "/backups/web/x", "/backups/web/.restore-x")
                .contains("restic" + option + " restore "));
        assertTrue(ResticMaintenance.command(ResticMaintenance.Kind.CHECK, "/dev/shm/d",
                new ResticMaintenance.Svc("web", repo, new byte[0], null)).contains("restic" + option + " -r "));
        assertTrue(BackupStatusService.snapshotsCommand(repo, "web").contains("restic" + option + " snapshots "));
        // ne-sftp cilj nema opciju
        assertEquals("", SftpTarget.resticOption("s3:https://s3.example.hr/b/spaas/web"));
    }

    /**
     * Baza čije ime ne smije u naredbu (ili počinje s {@code -}, pa bi bila opcija) ne preskače se tiho: ostale baze
     * se dumpaju, ali backup završava s {@code failed} i imenom baze, bez snimke.
     */
    @Test
    void postgresDatabaseWithInvalidNameFailsBackup() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        assertEquals(1, run(script, Map.of("PG_DATABASES", "app\\nbad;name\\n-clean\\n")));
        String calls = Files.readString(log);
        assertTrue(calls.contains("pg_dump -Fc -U \"$POSTGRES_USER\" -d \"$1\" sh app"), calls);
        assertFalse(calls.contains("sh bad;name") || calls.contains("sh -clean"), calls);
        JsonNode last = last();
        assertEquals("failed", last.get("status").asText());
        assertTrue(last.get("error").asText().contains("bad;name") && last.get("error").asText().contains("-clean"),
                last.toString());
        assertTrue(snapshots().isEmpty());
    }

    /**
     * Repozitorij servisa na cilju još ne postoji (prvi backup): skripta ga inicijalizira vjerodajnicama noda
     * ({@code restic init}) prije {@code restic backup}, i samo jednom (spec 7, korak 4).
     */
    @Test
    void missingResticRepositoryIsInitializedOnce() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", "s3:https://s3.example.hr/b", List.of(), List.of()));
        shim(tmp.resolve("bin/restic"), """
                #!/usr/bin/env bash
                repo="$(dirname "$SHIM_LOG")/restic-repo"
                echo "restic $* repo=$RESTIC_REPOSITORY pass=$RESTIC_PASSWORD_FILE key=${AWS_ACCESS_KEY_ID:-}" \\
                    >> "$SHIM_LOG"
                case "$1" in
                  cat)
                    if [ ! -f "$repo" ]; then
                      echo "Fatal: unable to open config file: <config/> does not exist" >&2
                      echo "Is there a repository at the following location?" >&2
                      exit 1
                    fi ;;
                  init) touch "$repo" ;;
                  backup) [ -f "$repo" ] || exit 1 ;;
                esac
                exit 0
                """);
        assertEquals(0, run(script, Map.of()));
        String calls = Files.readString(log);
        int init = calls.indexOf("restic init repo=s3:https://s3.example.hr/b/spaas/web pass=" + etc
                + "/restic/web.pass key=nodekey");
        assertTrue(init > 0 && init < calls.indexOf("restic backup "), calls);
        assertEquals("ok", last().get("status").asText());

        Thread.sleep(1100); // nova snimka treba novi ts
        Files.writeString(log, "");
        assertEquals(0, run(script, Map.of()));
        calls = Files.readString(log);
        assertFalse(calls.contains("restic init"), calls);
        assertTrue(calls.contains("restic backup "), calls);
    }

    @Test
    void modeOverrideAndNoTargetSkipsOffsite() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        int rc = run(script, Map.of("SPAAS_MODE", "full-stop"));
        assertEquals(0, rc);
        String calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web stop\n"), calls);
        assertTrue(calls.contains("--project-name web start db app worker\n"), calls);
        assertFalse(calls.contains("pg_dump"), calls);
        assertFalse(calls.contains("restic"), calls);
        Path snap = snapshots().getFirst();
        assertTrue(Files.exists(snap.resolve("data/db/PG_VERSION")));
        assertEquals("full-stop", JSON.readTree(snap.resolve("manifest.json").toFile()).get("mode").asText());
        assertEquals("ok", last().get("status").asText());
    }

    @Test
    void holdMarkerSkipsEveryBackupWithoutExpiry() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        for (String ts : List.of("20200101T000000Z", "20200102T000000Z", "20200103T000000Z")) {
            Files.createDirectories(backups.resolve("web/" + ts));
            Files.writeString(backups.resolve("web/" + ts + "/manifest.json"), "{}");
        }
        // nedovršena nova glavna verzija Postgresa: oznaka bez roka, ne zaobilazi je ni sigurnosna snimka
        Path hold = backups.resolve("web/" + BackupScript.HOLD_MARKER);
        Files.writeString(hold, "");
        Files.setLastModifiedTime(hold, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(30))));

        assertEquals(0, run(script, Map.of("SPAAS_MODE", "full-stop", "SPAAS_IGNORE_RESTORE_MARKER", "1")));

        assertEquals("skipped", last().get("status").asText());
        assertTrue(last().get("error").asText().contains("Postgresa"), last().toString());
        assertEquals(3, snapshots().size(), "nema nove snimke ni lokalne retencije");
        assertFalse(Files.exists(log) && Files.readString(log).contains("compose"), "servis se ne dira");

        Files.delete(hold);
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of()));
        assertEquals("ok", last().get("status").asText());
    }

    @Test
    void restoreMarkerSkipsBackupWithoutFailureOrPrune() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        for (String ts : List.of("20200101T000000Z", "20200102T000000Z", "20200103T000000Z")) {
            Files.createDirectories(backups.resolve("web/" + ts));
            Files.writeString(backups.resolve("web/" + ts + "/manifest.json"), "{}");
        }
        Path marker = backups.resolve("web/.restore-running");
        Files.writeString(marker, "");

        assertEquals(0, run(script, Map.of()));

        assertEquals("skipped", last().get("status").asText());
        assertTrue(last().get("error").asText().contains("vraćanje"), last().toString());
        assertEquals(3, snapshots().size(), "nema nove snimke ni lokalne retencije");
        assertFalse(Files.exists(log) && Files.readString(log).contains("compose"), "servis se ne dira");

        // sigurnosna snimka samog vraćanja zaobilazi oznaku
        Thread.sleep(1100); // nova snimka mora imati drugi timestamp
        assertEquals(0, run(script, Map.of("SPAAS_MODE", "full-stop", "SPAAS_IGNORE_RESTORE_MARKER", "1")));
        assertEquals("ok", last().get("status").asText());
        assertEquals(2, snapshots().size(), "snimka napravljena, retencija na 2");
        Thread.sleep(1100);

        // zastarjela oznaka (kontroler pao usred vraćanja) ne blokira backup zauvijek
        Files.setLastModifiedTime(marker, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(java.time.Duration.ofHours(13))));
        assertEquals(0, run(script, Map.of()));
        assertEquals("ok", last().get("status").asText());
        assertEquals(2, snapshots().size(), "retencija radi kad je oznaka zastarjela");
    }

    @Test
    void onlyPreviouslyRunningContainersAreRestarted() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of("RUNNING", "db\\napp\\n")));
        String calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web stop app\n"), calls);
        assertTrue(calls.contains("--project-name web start app\n"), calls);
        assertFalse(calls.lines().anyMatch(l -> l.matches(".*web (stop|start) .*worker.*")), calls);

        Files.delete(log);
        Thread.sleep(1100); // nova snimka mora imati drugi timestamp (isti se odbija)
        assertEquals(0, run(script, Map.of("RUNNING", "db\\nworker\\n", "SPAAS_MODE", "full-stop")));
        calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web stop\n"), calls);
        assertTrue(calls.contains("--project-name web start db worker\n"), calls);
    }

    /**
     * Popis zaustavljenih kontejnera je u {@code .stopped} dok su zaustavljeni (zapisan prije {@code stop}), a nakon
     * uspješnog pokretanja ga nema.
     */
    @Test
    void stoppedContainersArePersistedUntilStarted() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of()));
        String calls = Files.readString(log);
        // lažni docker bilježi sadržaj .stopped kakav je bio u trenutku zaustavljanja (redovi nakon naredbe)
        String stopLine = "--project-name web stop app worker\nstopped-file: app\nstopped-file: worker\n";
        assertTrue(calls.contains(stopLine), calls);
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
        assertFalse(last().has("recovered"), last().toString());

        Files.delete(log);
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of("SPAAS_MODE", "full-stop", "RUNNING", "db\\napp\\n")));
        calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web stop\nstopped-file: db\nstopped-file: app\n"), calls);
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
    }

    /**
     * Backup ubijen dok su kontejneri zaustavljeni (SIGKILL: trap se ne izvodi) ostavlja {@code .stopped}; sljedeće
     * izvođenje ih najprije pokreće (pod flockom), briše popis i to bilježi u {@code last.json}.
     */
    @Test
    void killedBackupLeavesStoppedListAndNextRunStartsThem() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of(), List.of()));
        assertEquals(137, run(script, Map.of("KILL_ON", "pg_dumpall")));
        String calls = Files.readString(log);
        assertTrue(calls.contains("stop app worker"), calls);
        assertFalse(calls.contains("start app worker"), "SIGKILL: trap ne pokreće ništa\n" + calls);
        assertEquals("app\nworker\n", Files.readString(backups.resolve("web/.stopped")));

        Files.delete(log);
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of("RUNNING", "db\\n")));
        calls = Files.readString(log);
        int recovered = calls.indexOf("--project-name web start app worker\n");
        assertTrue(recovered >= 0 && recovered < calls.indexOf("ps --services --status running"), calls);
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
        JsonNode last = last();
        assertEquals("ok", last.get("status").asText());
        assertEquals("[\"app\",\"worker\"]", last.get("recovered").toString(), last.toString());
        assertTrue(Files.readString(tmp.resolve("out.log")).contains("app worker"), "zapis u logu backupa");
    }

    /**
     * Zaostali popis s imenom koje više nije servis s kontejnerom (servis uklonjen iz composea) ne blokira backupe:
     * ime se bilježi i izbacuje, ostali se pokreću. Ako compose ne odgovara, popis se ne filtrira.
     */
    @Test
    void staleNamesInLeftoverStoppedAreDropped() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        Files.createDirectories(backups.resolve("web"));
        Files.writeString(backups.resolve("web/.stopped"), "app\ngone\nworker\n");
        assertEquals(0, run(script, Map.of("SERVICES", "db\\napp\\nworker\\n", "CONTAINERS", "db\\napp\\n")));
        String calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web start app\n"), calls);
        assertFalse(calls.contains("gone") || calls.contains("start app worker"), calls);
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
        assertEquals("[\"app\"]", last().get("recovered").toString(), last().toString());
        String out = Files.readString(tmp.resolve("out.log"));
        assertTrue(out.contains("gone") && out.contains("worker"), out);

        // compose config ne odgovara: ništa se ne izbacuje, pokreće se cijeli popis
        Files.writeString(backups.resolve("web/.stopped"), "app\ngone\n");
        Files.delete(log);
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of("FAIL_ON", "config --services")));
        assertTrue(Files.readString(log).contains("--project-name web start app gone\n"), Files.readString(log));
        assertEquals("[\"app\",\"gone\"]", last().get("recovered").toString(), last().toString());
    }

    /**
     * Vruća predkopija tolerira rsync izlaz 24 (datoteke nestale tijekom prijenosa: pg_wal, privremene datoteke žive
     * baze); prolaz nakon zaustavljanja ostaje strog.
     */
    @Test
    void hotPresyncToleratesVanishedFilesColdPassDoesNot() throws Exception {
        assumeTools();
        Path script = prepare(plan("full-stop", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of("RSYNC_24_ON", "1")));
        assertEquals("ok", last().get("status").asText());
        assertTrue(Files.readString(tmp.resolve("out.log")).contains("nestale"), Files.readString(tmp.resolve("out.log")));

        Files.delete(log);
        Files.delete(tmp.resolve("shim.log.rsync"));
        Thread.sleep(1100);
        assertTrue(run(script, Map.of("RSYNC_24_ON", "2")) != 0);
        assertEquals("failed", last().get("status").asText());
        assertTrue(Files.readString(log).contains("start db app worker"), "servis se ipak pokreće");
    }

    /** Ako se kontejneri iz {@code .stopped} ne mogu pokrenuti, popis ostaje, a backup ne počinje. */
    @Test
    void leftoverStoppedThatCannotStartFailsWithoutBackup() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        Files.createDirectories(backups.resolve("web"));
        Files.writeString(backups.resolve("web/.stopped"), "app\n");
        assertEquals(1, run(script, Map.of("FAIL_ON", "start app")));
        assertEquals("app\n", Files.readString(backups.resolve("web/.stopped")));
        assertEquals("failed", last().get("status").asText());
        assertTrue(last().get("error").asText().contains("app"), last().toString());
        assertFalse(Files.readString(log).contains("pg_dump"));
        assertTrue(snapshots().isEmpty());
    }

    /**
     * Nepromijenjene datoteke su tvrde poveznice na prethodnu potpunu snimku ({@code --link-dest}); izmijenjena
     * datoteka u novoj snimci ne mijenja staru (rsync piše novu datoteku i preimenuje je, nikad {@code --inplace}).
     * Obje snimke i dalje prolaze provjeru manifesta i {@code cp -al} pripremu vraćanja, a retencija briše staru bez
     * diranja nove.
     */
    @Test
    void unchangedFilesAreHardlinkedToPreviousSnapshot() throws Exception {
        assumeTools();
        BackupPlan p = plan("online", null, List.of(), List.of());
        Path script = prepare(p);
        assertFalse(BackupScript.render(p, base.toString()).contains("--inplace"));
        assertEquals(0, run(script, Map.of()));
        Path a = base.resolve("web/_data/files/a.txt");
        Files.writeString(a, "a izmijenjen\n");
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of()));

        List<Path> snaps = snapshots();
        assertEquals(2, snaps.size(), snaps.toString());
        Path older = snaps.get(0);
        Path newer = snaps.get(1);
        assertEquals("a\n", Files.readString(older.resolve("data/files/a.txt")));
        assertEquals("a izmijenjen\n", Files.readString(newer.resolve("data/files/a.txt")));
        Object oldB = Files.getAttribute(older.resolve("data/files/sub/b.txt"), "unix:ino");
        assertEquals(oldB, Files.getAttribute(newer.resolve("data/files/sub/b.txt"), "unix:ino"), "tvrda poveznica");
        assertEquals(2, Files.getAttribute(newer.resolve("data/files/sub/b.txt"), "unix:nlink"));
        assertTrue(Files.readString(log).contains("--link-dest=" + older + "/data/files/"), Files.readString(log));

        for (Path s : snaps) {
            assertEquals(0, bash(RestoreSteps.verifyManifest(s.toString())), s.toString());
        }
        Path work = tmp.resolve("work");
        assertEquals(0, bash(RestoreSteps.prepareLocal(older.toString(), work.toString())
                + RestoreSteps.verifyManifest(work.toString())));

        // retencija (KEEP_LOCAL 2): najstarija snimka se briše, a dijeljene datoteke ostaju u novijima
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of()));
        snaps = snapshots();
        assertEquals(List.of(newer), snaps.subList(0, 1));
        assertEquals("b\n", Files.readString(newer.resolve("data/files/sub/b.txt")));
        assertEquals(0, bash(RestoreSteps.verifyManifest(newer.toString())));
    }

    private int bash(String script) throws Exception {
        Process proc = new ProcessBuilder("bash", "-c", script).redirectErrorStream(true).start();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS));
        assertTrue(proc.exitValue() == 0 || out.contains("MANIFEST_MISMATCH"), out);
        return proc.exitValue();
    }

    /**
     * Premalo slobodnog mjesta: backup ne počinje (nijedan kontejner se ne zaustavlja, hookovi se ne izvode), a
     * {@code last.json} kaže zašto. Prva snimka treba cijelu veličinu podataka, sljedeće (uz tvrde poveznice) 10 %.
     */
    @Test
    void notEnoughDiskSpaceFailsBeforeTouchingTheService() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of("echo pre >> \"$SHIM_LOG\""),
                List.of("echo post >> \"$SHIM_LOG\"")));
        Files.write(base.resolve("web/_data/files/big.bin"), new byte[2 * 1024 * 1024]);
        String tight = String.valueOf(1024 * 1024 + 1024); // 1 GiB + 1 MiB
        assertEquals(1, run(script, Map.of("FAKE_AVAIL_KB", tight)));
        JsonNode last = last();
        assertEquals("failed", last.get("status").asText());
        assertTrue(last.get("error").asText().startsWith("nema dovoljno mjesta na disku"), last.toString());
        String calls = Files.exists(log) ? Files.readString(log) : "";
        assertFalse(calls.contains(" stop") || calls.contains("pre\n") || calls.contains("post\n")
                || calls.contains("rsync "), calls);
        assertTrue(snapshots().isEmpty());

        assertEquals(0, run(script, Map.of()));
        Thread.sleep(1100);
        Files.deleteIfExists(log);
        assertEquals(0, run(script, Map.of("FAKE_AVAIL_KB", tight)), "uz prethodnu snimku treba 10 %");
        assertEquals("ok", last().get("status").asText());
    }

    /**
     * full-stop u dva prolaza: vruća predkopija dok servis radi, pa zaustavljanje, kopija razlika i pokretanje.
     * Datoteka izmijenjena nakon predkopije s istom veličinom i istim mtimeom (gruba granularnost vremena) ipak
     * završi u snimci s novim sadržajem.
     */
    @Test
    void fullStopPresyncsHotThenCopiesDeltaWhileStopped() throws Exception {
        assumeTools();
        Path script = prepare(plan("full-stop", null, List.of(), List.of()));
        Path db = base.resolve("web/_data/db/PG_VERSION");
        Files.writeString(db, "A\n");
        Files.setLastModifiedTime(db, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().plusSeconds(5).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
        assertEquals(0, run(script, Map.of("MUTATE_FILE", db.toString())));
        String calls = Files.readString(log);
        List<String> lines = calls.lines().toList();
        int presync = indexOf(lines, l -> l.startsWith("rsync ") && l.contains("/_data/ "));
        int stop = indexOf(lines, l -> l.endsWith("--project-name web stop"));
        int delta = indexOf(lines.subList(stop + 1, lines.size()), l -> l.startsWith("rsync ")) + stop + 1;
        int start = indexOf(lines, l -> l.contains("--project-name web start "));
        assertTrue(presync >= 0 && presync < stop && stop < delta && delta < start, calls);
        assertTrue(lines.get(delta).contains("--delete"), lines.get(delta));
        Path snap = snapshots().getFirst();
        assertEquals("B\n", Files.readString(snap.resolve("data/db/PG_VERSION")));
        assertEquals("ok", last().get("status").asText());
    }

    /** app-stop: predkopija datoteka dok aplikacija radi; dumpovi i kopija razlika dok je zaustavljena. */
    @Test
    void appStopPresyncsFilesBeforeStoppingApps() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of()));
        List<String> lines = Files.readString(log).lines().toList();
        int presync = indexOf(lines, l -> l.startsWith("rsync ") && l.contains("/_data/files/ "));
        int stop = indexOf(lines, l -> l.endsWith("stop app worker"));
        int dump = indexOf(lines, l -> l.contains("pg_dump -Fc"));
        int delta = indexOf(lines.subList(stop + 1, lines.size()), l -> l.startsWith("rsync ")) + stop + 1;
        int start = indexOf(lines, l -> l.endsWith("start app worker"));
        assertTrue(presync >= 0 && presync < stop && stop < dump && dump < delta && delta < start, lines.toString());
        assertTrue(lines.get(delta).contains("/_data/files/ ") && lines.get(delta).contains("--delete"),
                lines.get(delta));
    }

    private static int indexOf(List<String> lines, java.util.function.Predicate<String> p) {
        for (int i = 0; i < lines.size(); i++) {
            if (p.test(lines.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Komentar na kraju hooka ne smije progutati zagradu koja ga zatvara (skripta se inače ne može ni parsirati). */
    @Test
    void hooksWithTrailingCommentsKeepScriptValid() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of("echo pre >> \"$SHIM_LOG\" # uključi održavanje"),
                List.of("echo post >> \"$SHIM_LOG\" # isključi održavanje")));
        int rc = run(script, Map.of());
        String calls = Files.exists(log) ? Files.readString(log) : "";
        assertEquals(0, rc, calls);
        assertTrue(calls.contains("pre\n") && calls.contains("post\n"), calls);
        assertEquals("ok", last().get("status").asText());
        assertEquals(1, calls.split("post\n", -1).length - 1, calls);
    }

    @Test
    void failingPostHookDoesNotSkipTheOthers() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(),
                List.of("false", "echo post2 >> \"$SHIM_LOG\"")));
        int rc = run(script, Map.of());
        assertTrue(rc != 0);
        String calls = Files.readString(log);
        assertEquals(1, calls.split("post2\n", -1).length - 1, calls); // izveden jednom, trap ga ne ponavlja
        assertEquals("failed", last().get("status").asText());
        assertTrue(last().get("error").asText().contains("Post hook"), last().toString());
    }

    static final String REDIS_COMPOSE = """
            services:
              cache:
                image: redis:7
                labels:
                  spaas.backup: redis
            """;

    @Test
    void redisWaitsForLastsaveChange() throws Exception {
        assumeTools();
        Path script = prepare(plan(REDIS_COMPOSE, "online", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of()));
        Path snap = snapshots().getFirst();
        assertEquals("RDB\n", Files.readString(snap.resolve("db/cache.rdb")));
        assertTrue(Files.readString(log).contains("cp cid123:/data/dump.rdb"));
    }

    @Test
    void redisBgsaveErrorReplyFails() throws Exception {
        assumeTools();
        Path script = prepare(plan(REDIS_COMPOSE, "online", null, List.of(), List.of()));
        assertTrue(run(script, Map.of("REDIS_BGSAVE", "ERR NOPERM no permission")) != 0);
        assertEquals("failed", last().get("status").asText());
        assertFalse(Files.readString(log).contains("cp cid123"));
        assertTrue(snapshots().isEmpty());
    }

    @Test
    void redisNonNumericLastsaveFails() throws Exception {
        assumeTools();
        Path script = prepare(plan(REDIS_COMPOSE, "online", null, List.of(), List.of()));
        for (String reply : List.of("", "NOAUTH Authentication required.")) {
            assertTrue(run(script, Map.of("REDIS_LASTSAVE", reply)) != 0, reply);
            assertEquals("failed", last().get("status").asText());
            assertFalse(Files.readString(log).contains("BGSAVE"), reply);
        }
    }

    @Test
    void lockBusyWritesFailed() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        Files.createDirectories(backups.resolve("web"));
        Path lockFile = backups.resolve("web/.lock");
        Process holder = new ProcessBuilder("flock", lockFile.toString(), "sleep", "30").start();
        try {
            Thread.sleep(300);
            int rc = run(script, Map.of());
            assertTrue(rc != 0);
            assertEquals("backup već radi", last().get("error").asText());
            assertTrue(snapshots().isEmpty());
        } finally {
            holder.destroy();
        }
    }

    @Test
    void shellcheckClean() throws Exception {
        assumeTrue(dockerAvailable(), "Docker nije dostupan");
        for (String target : java.util.Arrays.asList("s3:https://s3.example.hr/b", null)) {
            shellcheck(target);
        }
    }

    private void shellcheck(String target) throws Exception {
        BackupPlan p = BackupPlanner.plan(
                new ServiceSpec("web", "n1", Map.of(), null, new ServiceSpec.Expose("app", 3000), null,
                        new ServiceSpec.Backup("app-stop", null, null, null, List.of("echo pre", "docker compose exec -T db true"),
                                List.of("echo post")),
                        List.of()),
                BackupPlannerTest.compose(BackupPlannerTest.COMPOSE + """
                          cache:
                            image: redis:7
                            labels:
                              spaas.backup: redis
                          maria:
                            image: mariadb:11
                            labels:
                              spaas.backup: mariadb
                          kuma:
                            image: louislam/uptime-kuma:1
                            labels:
                              spaas.backup: sqlite
                              spaas.backup.sqlite: /app/data/kuma.db
                            volumes:
                              - ./_data/kuma:/app/data
                        """),
                BackupPlannerTest.CLUSTER, BackupPlannerTest.node(null), "abc123", target);
        Path script = tmp.resolve("web.sh");
        Files.writeString(script, BackupScript.render(p, "/services"));
        Process proc = new ProcessBuilder("docker", "run", "--rm", "-i", "koalaman/shellcheck-alpine:v0.10.0",
                "shellcheck", "-S", "warning", "-").redirectInput(script.toFile()).redirectErrorStream(true).start();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(300, TimeUnit.SECONDS));
        assertEquals(0, proc.exitValue(), out);
    }

    /**
     * Snimka prije premještanja ({@code SPAAS_LEAVE_STOPPED=1}, full-stop): nakon kopije servis ostaje zaustavljen,
     * ni korak pokretanja ni trap ga ne pokreću. Uspjeh briše {@code .stopped} (stanje drži kontroler); neuspjeh
     * nakon zaustavljanja ostavlja popis, da sljedeći backup ili entrypoint servis ipak pokrenu ako kontroler stane.
     */
    @Test
    void leaveStoppedDoesNotRestart() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of("SPAAS_MODE", "full-stop", "SPAAS_LEAVE_STOPPED", "1",
                "SPAAS_REASON", "move")), Files.readString(tmp.resolve("out.log")));
        String calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web stop\n"), calls);
        assertFalse(calls.contains(" start"), calls);
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
        assertEquals("ok", last().get("status").asText());
        assertEquals("move", JSON.readTree(snapshots().getFirst().resolve("manifest.json").toFile())
                .get("reason").asText());

        // neuspjela hladna kopija (drugi rsync) nakon zaustavljanja: trap ne pokreće
        Files.delete(log);
        Files.deleteIfExists(Path.of(log + ".rsync"));
        Thread.sleep(1100);
        assertTrue(run(script, Map.of("SPAAS_MODE", "full-stop", "SPAAS_LEAVE_STOPPED", "1", "SPAAS_REASON", "move",
                "RSYNC_24_ON", "2")) != 0);
        calls = Files.readString(log);
        assertTrue(calls.contains("--project-name web stop\n"), calls);
        assertFalse(calls.contains(" start"), calls);
        assertEquals("failed", last().get("status").asText());
        assertTrue(Files.exists(backups.resolve("web/.stopped")));
        assertTrue(Files.readString(tmp.resolve("out.log")).contains("ostaju zaustavljeni"),
                Files.readString(tmp.resolve("out.log")));
    }

    @Test
    void leaveStoppedRequiresFullStop() throws Exception {
        assumeTools();
        Path script = prepare(plan("app-stop", null, List.of(), List.of()));
        for (Map<String, String> env : List.of(Map.of("SPAAS_LEAVE_STOPPED", "1"),
                Map.of("SPAAS_LEAVE_STOPPED", "1", "SPAAS_MODE", "online"))) {
            int rc = run(script, env);
            assertTrue(rc != 0, env.toString());
            assertEquals("failed", last().get("status").asText());
            assertTrue(last().get("error").asText().contains("SPAAS_LEAVE_STOPPED"), last().toString());
            assertFalse(Files.exists(log) && Files.readString(log).contains(" stop"), "ništa se ne zaustavlja");
            assertTrue(snapshots().stream().noneMatch(p -> p.getFileName().toString().matches("\\d{8}T\\d{6}Z")));
        }
    }

    /**
     * Manifest nosi image s tagom po kontejneru ({@code imageRefs}), pročitan s kontejnera u trenutku snimke
     * ({@code .Config.Image}, i zaustavljenog); kontejner kojeg nema dobiva image iz composea. Povod upgrade se
     * prihvaća.
     */
    @Test
    void manifestHasImageRefs() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", null, List.of(), List.of()));
        assertEquals(0, run(script, Map.of("SPAAS_REASON", "upgrade", "NO_CID", "worker")),
                Files.readString(tmp.resolve("out.log")));
        JsonNode m = JSON.readTree(snapshots().getFirst().resolve("manifest.json").toFile());
        assertEquals("upgrade", m.get("reason").asText());
        assertEquals(Map.of("db", "runtime/db:2", "app", "runtime/app:2", "worker", "busybox:1.36"),
                JSON.convertValue(m.get("imageRefs"), Map.class));
        assertEquals("sha256:img", m.get("images").get("app").get("id").asText());
    }

    /**
     * {@code SPAAS_LEAVE_STOPPED}: kasni neuspjeh (offsite restic, nakon koraka pokretanja i manifesta) ostavlja
     * {@code .stopped}, pa servis ne ostaje zaustavljen bez zapisa; briše se tek zajedno s {@code ok} u last.json.
     */
    @Test
    void leaveStoppedOffsiteFailureKeepsStoppedList() throws Exception {
        assumeTools();
        Path script = prepare(plan("online", "s3:https://s3.example.hr/b", List.of(), List.of()));
        assertTrue(run(script, Map.of("SPAAS_MODE", "full-stop", "SPAAS_LEAVE_STOPPED", "1", "SPAAS_REASON", "move",
                "RESTIC_FAIL", "1")) != 0, Files.readString(tmp.resolve("out.log")));
        String calls = Files.readString(log);
        assertTrue(calls.contains("restic backup"), calls);
        assertFalse(calls.contains(" start"), calls);
        assertEquals("failed", last().get("status").asText());
        assertTrue(Files.exists(backups.resolve("web/.stopped")), "popis zaustavljenih ostaje");
        assertEquals("db\napp\nworker\n", Files.readString(backups.resolve("web/.stopped")));

        // uspjeh: popis nestaje tek s ok
        Files.delete(log);
        Files.deleteIfExists(Path.of(log + ".rsync"));
        Thread.sleep(1100);
        assertEquals(0, run(script, Map.of("SPAAS_MODE", "full-stop", "SPAAS_LEAVE_STOPPED", "1",
                "SPAAS_REASON", "move")), Files.readString(tmp.resolve("out.log")));
        assertEquals("ok", last().get("status").asText());
        assertFalse(Files.exists(backups.resolve("web/.stopped")));
    }

    private static boolean dockerAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }
}
