package net.slavus.spaas.system;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * pamti s kojim je imageom kontroler pokrenut, a wget javlja {@code UP} samo kad radi „zdravi“ image.
 */
class SelfUpgradeScriptTest {

    static final Path SCRIPT = Path.of("..", "images", "node", "spaas-self-upgrade").toAbsolutePath().normalize();
    static final String ID = "20261113-101500-a1b2c3";
    static final String OLD = "ghcr.io/slavus/spaas-controller:0.9.0";
    static final String NEW = "ghcr.io/slavus/spaas-controller:0.9.1";
    static final String OLD_COMPOSE = "name: spaas\nservices:\n  controller:\n    image: x # stari\n";
    static final String NEW_COMPOSE = "name: spaas\nservices:\n  controller:\n    image: x # novi\n";
    static final String ENV = "SPAAS_CONTROLLER_IMAGE=" + OLD + "\nSPAAS_IMAGES_PREFIX=ghcr.io/slavus\n"
            + "SPAAS_ADMIN_PASSWORD=tajna\n";
    static final ObjectMapper JSON = new ObjectMapper();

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
        Files.writeString(state.resolve("self-upgrade.json"), """
                {"id":"%s","from":"0.9.0","to":"0.9.1","fromImage":"%s","toImage":"%s","headBefore":"abc",
                 "backupDir":"upgrade/%s","status":"pending","startedAt":"2026-11-13T10:15:00Z","user":"admin"}
                """.formatted(ID, OLD, NEW, ID));
        script("docker", """
                #!/usr/bin/env bash
                F=%s
                printf '%%s\\n' "$*" >> "$F/calls"
                case "$1" in
                  create) echo cid-1234 ;;
                  cp) cp "$F/new-compose.yml" "$3" ;;
                  rm) ;;
                  compose)
                    case " $* " in
                      *" up -d controller "*) sed -n 's/^SPAAS_CONTROLLER_IMAGE=//p' "$PWD/.env" > "$F/running" ;;
                      *" stop controller "*) echo stopped > "$F/running" ;;
                      *" logs "*) for i in $(seq 1 60); do echo "log redak $i"; done ;;
                    esac ;;
                esac
                exit 0
                """.formatted(fake));
        script("wget", """
                #!/usr/bin/env bash
                F=%s
                printf 'wget %%s\\n' "$*" >> "$F/calls"
                if [ -f "$F/running" ] && [ "$(cat "$F/running")" = "$(cat "$F/healthy")" ]; then
                  echo '{"status": "UP", "checks": []}'
                  exit 0
                fi
                exit 1
                """.formatted(fake));
    }

    void script(String name, String body) throws Exception {
        Path p = fake.resolve("bin").resolve(name);
        Files.writeString(p, body);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    Out run(String healthyImage, String... args) throws Exception {
        Files.writeString(fake.resolve("healthy"), healthyImage + "\n");
        List<String> cmd = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        cmd.addAll(List.of(args.length > 0 ? args : new String[] {dir.toString(), ID, NEW}));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("SPAAS_"));
        pb.environment().put("PATH", fake.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("SPAAS_UPGRADE_TIMEOUT", "3");
        pb.environment().put("SPAAS_UPGRADE_INTERVAL", "0");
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
        return Files.readString(up.resolve("helper.log"));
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
        assertTrue(env.contains("SPAAS_CONTROLLER_IMAGE=" + NEW + "\n"), env);
        // ostali retci .env ostaju, prava 0600
        assertTrue(env.contains("SPAAS_ADMIN_PASSWORD=tajna\n"), env);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(".env"))));
        assertEquals(NEW_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("done", marker().path("status").asText(), marker().toString());
        assertFalse(marker().path("finishedAt").asText().isEmpty());
        assertEquals("nova-baza", Files.readString(state.resolve("spaas.db")));
        // stari .env i compose ostaju u direktoriju nadogradnje (za ručni povratak)
        assertEquals(ENV, Files.readString(up.resolve("env.old")));
        assertEquals(OLD_COMPOSE, Files.readString(up.resolve("compose.yml.old")));
        long ups = calls().stream().filter(c -> c.startsWith("wget ")).count();
        assertTrue(ups >= 3, "3 uzastopna UP: " + calls());
        assertTrue(calls().stream().anyMatch(c -> c.contains("http://spaas-controller-1:8080/q/health/ready")),
                calls().toString());
        assertTrue(log().contains(NEW), log());
    }

    @Test
    void unhealthyRollsBackEnvComposeAndDb() throws Exception {
        Out r = run(OLD);
        assertNotEquals(0, r.code(), r.output());
        assertEquals(ENV, Files.readString(dir.resolve(".env")));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(".env"))));
        assertEquals(OLD_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("stara-baza", Files.readString(state.resolve("spaas.db")));
        assertFalse(Files.exists(state.resolve("spaas.db-wal")));
        assertFalse(Files.exists(state.resolve("spaas.db-shm")));
        // metrics.db se ne vraća
        assertEquals("metrike", Files.readString(state.resolve("metrics.db")));
        JsonNode m = marker();
        assertEquals("rolled-back", m.path("status").asText(), m.toString());
        assertTrue(m.path("reason").asText().contains("300") || m.path("reason").asText().contains("3 s"),
                m.toString());
        assertTrue(m.path("rollbackReady").asBoolean(), m.toString());
        // zadnjih 50 redaka loga novog kontrolera
        List<String> failed = Files.readAllLines(up.resolve("failed.log"));
        assertEquals(50, failed.size());
        assertEquals("log redak 60", failed.getLast());
        // redoslijed: novi up, stop, logovi, pa stari up
        List<String> c = calls().stream().filter(x -> x.startsWith("compose")).toList();
        assertEquals(List.of("compose -p spaas up -d controller", "compose -p spaas stop controller",
                "compose -p spaas logs --no-color --tail 50 controller", "compose -p spaas up -d controller"), c);
        // nakon povratka radi stari image
        assertEquals(OLD, Files.readString(fake.resolve("running")).strip());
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
            // ništa nije promijenjeno
            assertEquals(ENV, Files.readString(dir.resolve(".env")));
            assertEquals(OLD_COMPOSE, Files.readString(dir.resolve("compose.yml")));
            assertEquals("pending", marker().path("status").asText());
            assertEquals(List.of(), calls());
        } finally {
            holder.destroy();
            holder.waitFor(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void refusesWrongMarkerOrArguments() throws Exception {
        // zapis je za drugu nadogradnju: ništa se ne dira
        Out r = run(NEW, dir.toString(), "20261113-000000-ffffff", NEW);
        assertNotEquals(0, r.code());
        // neispravan image (ide u .env i naredbe)
        Out bad = run(NEW, dir.toString(), ID, "ghcr.io/x;rm -rf /");
        assertNotEquals(0, bad.code());
        Out rel = run(NEW, "relativni/dir", ID, NEW);
        assertNotEquals(0, rel.code());
        assertEquals(ENV, Files.readString(dir.resolve(".env")));
        assertEquals(OLD_COMPOSE, Files.readString(dir.resolve("compose.yml")));
        assertEquals("pending", marker().path("status").asText());
        assertTrue(calls().stream().noneMatch(c -> c.startsWith("compose")), calls().toString());
    }

    /**
     * Pomoćni kontejner dira samo servis {@code controller} projekta {@code spaas} i privremeni kontejner iz kojeg čita
     * compose novog imagea (stvara ga i briše sam, po ID-u koji je dobio).
     */
    @Test
    void neverTouchesOtherContainers() throws Exception {
        run(NEW);
        Files.writeString(dir.resolve(".env"), ENV);
        Files.writeString(dir.resolve("compose.yml"), OLD_COMPOSE);
        Files.writeString(state.resolve("self-upgrade.json"), Files.readString(state.resolve("self-upgrade.json"))
                .replace("\"done\"", "\"pending\""));
        run(OLD);
        List<String> docker = calls().stream().filter(c -> !c.startsWith("wget ")).toList();
        assertFalse(docker.isEmpty());
        Pattern allowed = Pattern.compile(
                "create --name spaas-self-upgrade-cp-" + ID + " " + Pattern.quote(NEW)
                        + "|cp cid-1234:/work/deploy/edge/spaas/compose\\.yml \\S+"
                        + "|rm cid-1234"
                        + "|compose -p spaas (up -d|stop|logs --no-color --tail 50) controller");
        for (String c : docker) {
            assertTrue(allowed.matcher(c).matches(), "nedopušten poziv dockera: " + c);
        }
    }
}
