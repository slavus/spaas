package net.slavus.spaas.system;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pomoćni kontejner nadogradnje {@code images/node/spaas-self-upgrade} s lokalnim bashom, jq-om i flockom (u imageu
 * spaas-node su isti alati). {@code docker} i {@code wget} su zamjenske skripte na PATH-u: docker bilježi svaki poziv i
 * glumi kontejner kontrolera {@code ctl-1} (image, ID imagea, radi/zaustavljen), a wget javlja {@code UP} samo kad
 * radi „zdravi“ image.
 */
class SelfUpgradeScriptTest {

    static final Path SCRIPT = Path.of("..", "images", "node", "spaas-self-upgrade").toAbsolutePath().normalize();
    static final String ID = "20261113-101500-a1b2c3";
    static final String OLD = "ghcr.io/slavus/spaas-controller:0.9.0";
    static final String NEW = "ghcr.io/slavus/spaas-controller:0.9.1";
    static final String OLD_ID = "sha256:" + "a".repeat(64);
    static final String NEW_ID = "sha256:" + "b".repeat(64);
    static final String OLD_COMPOSE = "name: spaas\nservices:\n  controller:\n    image: x # stari\n";
    static final String NEW_COMPOSE = "name: spaas\nservices:\n  controller:\n    image: x # novi\n";
    static final String ENV = "SPAAS_CONTROLLER_IMAGE=" + OLD + "\nSPAAS_IMAGES_PREFIX=ghcr.io/slavus\n"
            + "SPAAS_GUI_PORT=8081\nSPAAS_ADMIN_PASSWORD=tajna\n";
    static final ObjectMapper JSON = Mappers.json();

    @TempDir Path tmp;
    Path dir;
    Path fake;
    Path up;
    Path state;

    record Out(int code, String output) {}

    @BeforeAll
    static void tools() {
        for (String t : List.of("bash", "jq", "flock", "sed", "cp", "chown", "chmod", "mv")) {
            Assumptions.assumeTrue(onPath(t), t + " nije dostupan");
        }
    }

    static boolean onPath(String tool) {
        for (String d : System.getenv().getOrDefault("PATH", "").split(":")) {
            if (Files.isExecutable(Path.of(d, tool))) return true;
        }
        return false;
    }

    @BeforeEach
    void setUp() throws Exception {
        dir = tmp.resolve("opt-spaas");
        state = dir.resolve("_data/state");
        up = state.resolve("upgrade/" + ID);
        fake = tmp.resolve("fake");
        Files.createDirectories(up);
        Files.createDirectories(fake.resolve("bin"));
        Files.writeString(dir.resolve(".env"), ENV);
        Files.setPosixFilePermissions(dir.resolve(".env"), PosixFilePermissions.fromString("rw-------"));
        Files.writeString(dir.resolve("compose.yml"), OLD_COMPOSE);
        Files.writeString(fake.resolve("new-compose.yml"), NEW_COMPOSE);
        // baza novog kontrolera (s WAL-om) i backup stare
        Files.writeString(state.resolve("spaas.db"), "nova-baza");
        Files.writeString(state.resolve("spaas.db-wal"), "wal");
        Files.writeString(state.resolve("spaas.db-shm"), "shm");
        Files.writeString(up.resolve("spaas.db"), "stara-baza");
        Files.writeString(state.resolve("metrics.db"), "metrike");
        // male datoteke stanja u backupu (M6) se vraćaju pri povratku
        Files.createDirectories(up.resolve("state"));
        Files.writeString(up.resolve("state/repo-url"), "ssh://git@stari/repo.git\n");
        Files.writeString(state.resolve("repo-url"), "ssh://git@novi/repo.git\n");
        marker("pending", OLD);
        // kontroler ctl-1 radi sa starim imageom
        Files.writeString(fake.resolve("image"), OLD + "\n");
        Files.writeString(fake.resolve("state"), "running\n");
        script("docker", """
                #!/usr/bin/env bash
                F=%s
                printf '%%s\\n' "$*" >> "$F/calls"
                id_of() { case "$1" in %s) echo %s ;; %s) echo %s ;; *) echo sha256:nepoznat ;; esac; }
                case "$1" in
                  create) echo cid-1234 ;;
                  cp) cp "$F/new-compose.yml" "$3" ;;
                  rm) ;;
                  ps)
                    if [[ " $* " == *" --filter status=running "* ]] && [ "$(cat "$F/state")" != running ]; then
                      exit 0
                    fi
                    echo ctl-1 ;;
                  kill) [ -f "$F/nostop" ] && exit 1; echo stopped > "$F/state" ;;
                  image) id_of "${@: -1}" ;;
                  inspect)
                    case "$3" in
                      '{{.Config.Image}}') cat "$F/image" ;;
                      '{{.Image}}') id_of "$(cat "$F/image")" ;;
                      '{{.Name}}') if [ -f "$F/name" ]; then cat "$F/name"; else echo /spaas-controller-1; fi ;;
                    esac ;;
                  compose)
                    case " $* " in
                      *" up -d controller "*)
                        if [ ! -f "$F/pinned" ]; then
                          sed -n 's/^SPAAS_CONTROLLER_IMAGE=//p' "$PWD/.env" | tail -n 1 > "$F/image"
                        fi
                        echo running > "$F/state" ;;
                      *" stop controller "*) [ -f "$F/nostop" ] || echo stopped > "$F/state" ;;
                      *" logs "*) for i in $(seq 1 60); do echo "log redak $i"; done ;;
                    esac ;;
                esac
                exit 0
                """.formatted(fake, OLD, OLD_ID, NEW, NEW_ID));
        script("wget", """
                #!/usr/bin/env bash
                F=%s
                printf 'wget %%s\\n' "$*" >> "$F/calls"
                if [ -f "$F/downbody" ]; then
                  echo '{"status": "DOWN", "checks": [{"name": "x", "status": "UP"}]}'
                  exit 0
                fi
                if [ "$(cat "$F/state")" = running ] && [ "$(cat "$F/image")" = "$(cat "$F/healthy")" ]; then
                  echo '{"status": "UP", "checks": []}'
                  exit 0
                fi
                exit 1
                """.formatted(fake));
    }

    void marker(String status, String fromImage) throws Exception {
        Files.writeString(state.resolve("self-upgrade.json"), """
                {"id":"%s","from":"0.9.0","to":"0.9.1","fromImage":"%s","toImage":"%s","headBefore":"abc",
                 "backupDir":"upgrade/%s","status":"%s","startedAt":"2026-11-13T10:15:00Z","user":"admin"}
                """.formatted(ID, fromImage, NEW, ID, status));
    }

    void script(String name, String body) throws Exception {
        Path p = fake.resolve("bin").resolve(name);
        Files.writeString(p, body);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    Out run(String healthyImage, String... args) throws Exception {
        Files.writeString(fake.resolve("healthy"), healthyImage + "\n");
        List<String> cmd = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        cmd.addAll(List.of(args.length > 0 ? args : new String[] {dir.toString(), ID, NEW, NEW_ID}));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("SPAAS_"));
        pb.environment().put("PATH", fake.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("SPAAS_UPGRADE_TIMEOUT", "2");
        pb.environment().put("SPAAS_UPGRADE_INTERVAL", "0");
        pb.environment().put("SPAAS_UPGRADE_STOP_WAIT", "1");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "spaas-self-upgrade nije završio");
        return new Out(p.exitValue(), out);
    }

    List<String> calls() throws Exception {
        Path f = fake.resolve("calls");
        return Files.exists(f) ? Files.readAllLines(f) : List.of();
    }

    JsonNode marker() throws Exception {
        return JSON.readTree(state.resolve("self-upgrade.json").toFile());
    }

    String log() throws Exception {
        Path f = up.resolve("helper.log");
        return Files.exists(f) ? Files.readString(f) : "";
    }

    String running() throws Exception {
        return Files.readString(fake.resolve("image")).strip();
    }

    void assertUntouched() throws Exception {
        assertEquals(ENV, Files.readString(dir.resolve(".env")));
        assertEquals(OLD_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("nova-baza", Files.readString(state.resolve("spaas.db")));
        assertTrue(calls().stream().noneMatch(c -> c.startsWith("compose")), calls().toString());
    }

    @Test
    void bashSyntax() throws Exception {
        Process p = new ProcessBuilder("bash", "-n", SCRIPT.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        assertTrue(Files.isExecutable(SCRIPT), "spaas-self-upgrade mora biti izvršna (0755)");
    }

    @Test
    void successKeepsNewImage() throws Exception {
        Out r = run(NEW);
        assertEquals(0, r.code(), r.output() + log());
        String env = Files.readString(dir.resolve(".env"));
        // mijenja se samo redak imagea; SPAAS_GUI_PORT i tajne ostaju
        assertEquals(ENV.replace(OLD, NEW).lines().sorted().toList(), env.lines().sorted().toList());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(".env"))));
        assertEquals(NEW_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("done", marker().path("status").asText(), marker().toString());
        assertFalse(marker().path("finishedAt").asText().isEmpty());
        assertEquals("nova-baza", Files.readString(state.resolve("spaas.db")));
        assertEquals(ENV, Files.readString(up.resolve("env.old")));
        assertEquals(OLD_COMPOSE, Files.readString(up.resolve("compose.yml.old")));
        assertTrue(calls().stream().filter(c -> c.startsWith("wget ")).count() >= 3, calls().toString());
        assertTrue(calls().stream().anyMatch(c -> c.contains("http://spaas-controller-1:8080/q/health/ready")));
        assertEquals(NEW, running());
    }

    /**
     * {@code container_name:} u compose.override.yml mijenja ime kontejnera: provjera zdravlja traži kontejner po
     * oznakama compose projekta, ne po zadanom imenu {@code spaas-controller-1}.
     */
    @Test
    void healthUrlFollowsContainerName() throws Exception {
        Files.writeString(fake.resolve("name"), "/moj-kontroler\n");
        Out r = run(NEW);
        assertEquals(0, r.code(), r.output() + log());
        assertTrue(calls().stream().anyMatch(c -> c.startsWith("wget ")
                && c.contains("http://moj-kontroler:8080/q/health/ready")), calls().toString());
    }

    @Test
    void unhealthyRollsBackEnvComposeAndDb() throws Exception {
        Out r = run(OLD);
        assertEquals(1, r.code(), r.output() + log());
        assertEquals(ENV, Files.readString(dir.resolve(".env")));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(".env"))));
        assertEquals(OLD_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("stara-baza", Files.readString(state.resolve("spaas.db")));
        assertFalse(Files.exists(state.resolve("spaas.db-wal")));
        assertFalse(Files.exists(state.resolve("spaas.db-shm")));
        // privremena kopija baze ne ostaje
        try (var s = Files.list(state)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith("spaas.db.restore")));
        }
        assertEquals("metrike", Files.readString(state.resolve("metrics.db")));
        // male datoteke stanja iz backupa
        assertEquals("ssh://git@stari/repo.git\n", Files.readString(state.resolve("repo-url")));
        JsonNode m = marker();
        assertEquals("rolled-back", m.path("status").asText(), m.toString());
        assertTrue(m.path("reason").asText().contains("2 s"), m.toString());
        assertTrue(m.path("rollbackReady").asBoolean(), m.toString());
        List<String> failed = Files.readAllLines(up.resolve("failed.log"));
        assertEquals(50, failed.size());
        assertEquals("log redak 60", failed.getLast());
        List<String> c = calls().stream().filter(x -> x.startsWith("compose")).toList();
        assertEquals(List.of("compose -p spaas up -d controller", "compose -p spaas stop controller",
                "compose -p spaas logs --no-color --tail 50 controller", "compose -p spaas up -d controller"), c);
        assertEquals(OLD, running());
    }

    @Test
    void secondRunLocked() throws Exception {
        Process holder = new ProcessBuilder("flock", dir.resolve(".self-upgrade.lock").toString(), "sleep", "30")
                .start();
        try {
            for (int i = 0; i < 50 && !Files.exists(dir.resolve(".self-upgrade.lock")); i++) Thread.sleep(50);
            Thread.sleep(200);
            Out r = run(NEW);
            assertEquals(3, r.code(), r.output());
            assertUntouched();
            assertEquals("pending", marker().path("status").asText());
            assertEquals(List.of(), calls());
        } finally {
            holder.destroy();
            holder.waitFor(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void refusesWrongMarkerOrArguments() throws Exception {
        assertNotEquals(0, run(NEW, dir.toString(), "20261113-000000-ffffff", NEW, NEW_ID).code());
        assertNotEquals(0, run(NEW, dir.toString(), ID, "ghcr.io/x;rm -rf /", NEW_ID).code());
        assertNotEquals(0, run(NEW, "relativni/dir", ID, NEW, NEW_ID).code());
        assertNotEquals(0, run(NEW, dir.toString(), ID, NEW, "sha256:kratko").code());
        assertNotEquals(0, run(NEW, dir.toString(), ID, NEW).code());
        assertUntouched();
        assertEquals("pending", marker().path("status").asText());
    }

    /** I2: .env ili kontroler koji radi ne odgovaraju {@code fromImage} iz zapisa → failed, ništa promijenjeno. */
    @Test
    void envOrRunningImageMismatchRefused() throws Exception {
        String other = ENV.replace(OLD, "ghcr.io/slavus/spaas-controller:0.8.9");
        Files.writeString(dir.resolve(".env"), other);
        Out r = run(NEW);
        assertEquals(2, r.code(), r.output() + log());
        assertEquals(other, Files.readString(dir.resolve(".env")));
        assertEquals(OLD_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("failed", marker().path("status").asText());
        assertTrue(marker().path("reason").asText().contains("0.8.9"), marker().toString());
        assertTrue(calls().stream().noneMatch(c -> c.startsWith("compose")));

        Files.writeString(dir.resolve(".env"), ENV);
        marker("pending", OLD);
        Files.writeString(fake.resolve("image"), "ghcr.io/slavus/spaas-controller:0.8.9\n");
        assertEquals(2, run(NEW).code());
        assertUntouched();
        assertEquals("failed", marker().path("status").asText());
    }

    /** M4: image s tagom mora biti točno onaj koji je kontroler provjerio (ID). */
    @Test
    void imageIdMismatchRefused() throws Exception {
        Out r = run(NEW, dir.toString(), ID, NEW, "sha256:" + "c".repeat(64));
        assertEquals(2, r.code(), r.output() + log());
        assertUntouched();
        assertEquals("failed", marker().path("status").asText());
    }

    /** I3: compose.override.yml zakucava image → nakon up radi stari image; to nije uspjeh. */
    @Test
    void pinnedImageIsNotDone() throws Exception {
        Files.writeString(fake.resolve("pinned"), "");
        Out r = run(OLD);
        assertEquals(1, r.code(), r.output() + log());
        JsonNode m = marker();
        assertEquals("rolled-back", m.path("status").asText(), m.toString());
        assertTrue(m.path("reason").asText().contains("compose.override.yml"), m.toString());
        assertEquals(ENV, Files.readString(dir.resolve(".env")));
    }

    /** I4: kontroler se ne da zaustaviti → baza se ne dira, razlog to kaže. */
    @Test
    void stopFailureLeavesDbUntouched() throws Exception {
        Files.writeString(fake.resolve("nostop"), "");
        Out r = run(OLD);
        assertEquals(1, r.code(), r.output() + log());
        assertEquals("nova-baza", Files.readString(state.resolve("spaas.db")));
        assertTrue(Files.exists(state.resolve("spaas.db-wal")));
        JsonNode m = marker();
        assertEquals("rolled-back", m.path("status").asText());
        assertTrue(m.path("reason").asText().contains("baza nije vraćena"), m.toString());
        assertTrue(calls().contains("kill ctl-1"), calls().toString());
        // N3: stari kontroler se ne pokreće na nevraćenoj bazi
        assertFalse(m.path("rollbackReady").asBoolean(true), m.toString());
        assertEquals(1, calls().stream().filter(c -> c.equals("compose -p spaas up -d controller")).count(),
                calls().toString());
    }

    /** M2: tijelo DOWN odgovora sadrži "UP" pojedinih provjera; to nije spremnost. */
    @Test
    void downBodyWithUpCheckIsNotReady() throws Exception {
        Files.writeString(fake.resolve("downbody"), "");
        Out r = run(NEW);
        assertEquals(1, r.code(), r.output() + log());
        assertEquals("rolled-back", marker().path("status").asText());
    }

    /**
     * I5: prekinuti pomoćni kontejner (nakon zapisa .env) se može ponovno pokrenuti istim argumentima: env.old se ne
     * gazi; env.old koji ne odgovara fromImage nije nastavak nego neispravno stanje.
     */
    @Test
    void resumeAfterInterruptedRun() throws Exception {
        Files.writeString(up.resolve("env.old"), ENV);
        Files.writeString(up.resolve("compose.yml.old"), OLD_COMPOSE);
        Files.writeString(dir.resolve(".env"), ENV.replace(OLD, NEW));
        Files.writeString(dir.resolve("compose.yml"), NEW_COMPOSE);
        Out r = run(NEW);
        assertEquals(0, r.code(), r.output() + log());
        assertEquals("done", marker().path("status").asText());
        assertEquals(ENV, Files.readString(up.resolve("env.old")));
        assertEquals(OLD_COMPOSE, Files.readString(up.resolve("compose.yml.old")));

        marker("pending", OLD);
        Files.writeString(dir.resolve(".env"), ENV.replace(OLD, NEW));
        Files.writeString(fake.resolve("image"), OLD + "\n");
        Files.writeString(up.resolve("env.old"), ENV.replace(OLD, "ghcr.io/slavus/spaas-controller:0.8.0"));
        Out bad = run(OLD);
        assertEquals(2, bad.code(), bad.output() + log());
        assertEquals("failed", marker().path("status").asText());
    }

    /** N2: prekid nakon .env, a prije compose.yml: nastavak ipak pokreće novi compose. */
    @Test
    void resumeCopiesNewCompose() throws Exception {
        Files.writeString(up.resolve("env.old"), ENV);
        Files.writeString(up.resolve("compose.yml.old"), OLD_COMPOSE);
        Files.writeString(up.resolve("compose.yml.new"), NEW_COMPOSE);
        Files.writeString(dir.resolve(".env"), ENV.replace(OLD, NEW));
        Out r = run(NEW);
        assertEquals(0, r.code(), r.output() + log());
        assertEquals(NEW_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("done", marker().path("status").asText());
    }

    /** N5: fromImage iz zapisa prolazi istu provjeru kao image. */
    @Test
    void invalidFromImageRefused() throws Exception {
        marker("pending", "ghcr.io/x:1 $(reboot)");
        Out r = run(NEW);
        assertEquals(2, r.code(), r.output() + log());
        assertUntouched();
        assertEquals("failed", marker().path("status").asText());
    }

    @Test
    void rollbackWritesFromImageExplicitly() throws Exception {
        // env.old postoji od ranijeg pokušaja (ne gazi se), ali u njemu je ručno izmijenjen image: povratak ipak piše
        // fromImage iz zapisa
        Files.writeString(up.resolve("env.old"), ENV + "# komentar\n");
        Files.writeString(up.resolve("compose.yml.old"), OLD_COMPOSE);
        Out r = run(OLD);
        assertEquals(1, r.code(), r.output() + log());
        assertEquals(ENV + "# komentar\n", Files.readString(up.resolve("env.old")));
        assertTrue(Files.readString(dir.resolve(".env")).contains("SPAAS_CONTROLLER_IMAGE=" + OLD + "\n"));
        assertEquals(OLD, running());
    }

    /**
     * Pomoćni kontejner dira samo servis {@code controller} projekta {@code spaas}, njegov kontejner (po ID-u iz
     * {@code docker ps} s labelama projekta) i privremeni kontejner iz kojeg čita compose novog imagea.
     */
    @Test
    void neverTouchesOtherContainers() throws Exception {
        run(NEW);
        reset();
        run(OLD);
        reset();
        Files.writeString(fake.resolve("nostop"), "");
        run(OLD);
        List<String> docker = calls().stream().filter(c -> !c.startsWith("wget ")).toList();
        assertFalse(docker.isEmpty());
        String labels = "--filter label=com\\.docker\\.compose\\.project=spaas"
                + " --filter label=com\\.docker\\.compose\\.service=controller";
        Pattern allowed = Pattern.compile(
                "create --name spaas-self-upgrade-cp-" + ID + " " + Pattern.quote(NEW_ID)
                        + "|cp cid-1234:/work/deploy/edge/spaas/compose\\.yml \\S+"
                        + "|rm cid-1234"
                        + "|image inspect --format \\{\\{\\.Id\\}\\} " + Pattern.quote(NEW)
                        + "|ps -a?q " + labels + "( --filter status=running)?"
                        + "|inspect --format \\{\\{\\.(Config\\.Image|Image|Name)\\}\\} ctl-1"
                        + "|kill ctl-1"
                        + "|compose -p spaas (up -d|stop|logs --no-color --tail 50) controller");
        for (String c : docker) {
            assertTrue(allowed.matcher(c).matches(), "nedopušten poziv dockera: " + c);
        }
    }

    void reset() throws Exception {
        Files.writeString(dir.resolve(".env"), ENV);
        Files.writeString(dir.resolve("compose.yml"), OLD_COMPOSE);
        Files.writeString(fake.resolve("image"), OLD + "\n");
        Files.writeString(fake.resolve("state"), "running\n");
        Files.deleteIfExists(up.resolve("env.old"));
        Files.deleteIfExists(up.resolve("compose.yml.old"));
        marker("pending", OLD);
    }

    /** M3: provjera portova iz SelfUpgradeService izvršena kao ljuska, s lažnim ss i dockerom. */
    @Test
    void portCheckScript() throws Exception {
        script("ss", """
                #!/usr/bin/env bash
                # slušaju 8081 (kontroler, docker-proxy) i 7080 (nešto tuđe)
                case "$*" in *":8081"*|*":7080"*) echo "LISTEN 0 4096 0.0.0.0:x 0.0.0.0:*" ;; esac
                """);
        script("docker", """
                #!/usr/bin/env bash
                case "$1" in
                  ps) echo ctl-1 ;;
                  port) printf '8080/tcp -> 127.0.0.1:8081\\n7080/tcp -> 0.0.0.0:7099\\n' ;;
                esac
                """);
        String cmd = SelfUpgradeService.portCheck(dir.toString());
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", cmd).redirectErrorStream(true);
        pb.environment().put("PATH", fake.resolve("bin") + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        // GUI port 8081 iz .env drži kontroler; agent 7080 (zadani) drži netko drugi
        assertEquals("busy 7080\n", out);
    }

    /**
     * Zapis pripada drugoj nadogradnji dok ovaj pomoćni kontejner još čeka spremnost (kontroler je sam označio
     * {@code done} i korisnik je odmah pokrenuo novu nadogradnju; E2E): pomoćni kontejner ne smije prepisati tuđi
     * zapis.
     */
    @Test
    void foreignMarkerNotOverwritten() throws Exception {
        String other = """
                {"id":"20261113-101600-ffffff","from":"0.9.1","to":"0.9.2","status":"failed","reason":"drugi"}
                """;
        Files.writeString(fake.resolve("other-marker"), other);
        script("wget", """
                #!/usr/bin/env bash
                F=%s
                cp "$F/other-marker" "%s"
                echo '{"status": "UP", "checks": []}'
                """.formatted(fake, state.resolve("self-upgrade.json")));
        Out r = run(NEW);
        assertEquals(0, r.code(), r.output() + log());
        assertEquals(other, Files.readString(state.resolve("self-upgrade.json")));
        assertTrue(log().contains("zapis više nije"), log());
    }
}
