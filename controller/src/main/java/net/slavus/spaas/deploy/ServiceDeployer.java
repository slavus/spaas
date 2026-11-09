package net.slavus.spaas.deploy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.compose.BackupKind;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvFile;

/** Primjenjuje servis na node: direktoriji, datoteke, pull, baze pa ostali kontejneri, uz čekanje zdravlja. */
public final class ServiceDeployer {

    /** Spavanje se ubrizgava da testovi ne čekaju stvarno. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration d);
    }

    private static final String DATA_PREFIX = "./_data/";
    private static final Set<String> DB_KINDS = Set.of(
            BackupKind.POSTGRES.label(), BackupKind.MARIADB.label(), BackupKind.REDIS.label());
    private static final Duration CMD_TIMEOUT = Duration.ofMinutes(10);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Sleeper sleeper;
    private final Duration pollInterval;
    private final Duration waitTimeout;

    public ServiceDeployer() {
        this(ServiceDeployer::realSleep, Duration.ofSeconds(2), Duration.ofSeconds(120));
    }

    public ServiceDeployer(Sleeper sleeper, Duration pollInterval, Duration waitTimeout) {
        this.sleeper = sleeper;
        this.pollInterval = pollInterval;
        this.waitTimeout = waitTimeout;
    }

    private static void realSleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Prekinuto tijekom čekanja", e);
        }
    }

    public DeployResult deploy(
            NodeExecutor ex, String basePath, ServiceSpec spec, byte[] compose, byte[] appYml, EnvFile env) {
        String svc = spec.name();
        String dir = basePath + "/" + svc;
        String cmd = ComposeCmd.of(basePath, svc);
        StringBuilder log = new StringBuilder();
        ComposeFile cf = ComposeFile.parse(compose);

        DeployResult files = writeFiles(ex, dir, compose, appYml, env, log);
        if (!files.ok()) {
            return files;
        }

        // 3. edge mreža (samo kad je compose koristi: na ne-edge nodeu servis objavljuje port na wg IP-u)
        ExecResult r;
        if (spec.domain() != null && cf.definitions("networks").containsKey("edge")) {
            r = run(ex, "docker network inspect edge >/dev/null 2>&1 || docker network create edge", log);
            if (!r.ok()) {
                return fail(log, r);
            }
        }

        // 4. pull
        r = run(ex, cmd + " pull", log);
        if (!r.ok()) {
            return fail(log, r);
        }

        // 5. baze prve
        List<String> dbs = cf.containers().stream()
                .filter(c -> cf.labels(c).containsKey("spaas.backup")
                        && DB_KINDS.contains(cf.labels(c).get("spaas.backup")))
                .toList();
        if (!dbs.isEmpty()) {
            List<String> quoted = dbs.stream().map(ComposeCmd::quote).toList();
            r = run(ex, cmd + " up -d " + String.join(" ", quoted), log);
            if (!r.ok()) {
                return fail(log, r);
            }
            DeployResult w = waitReady(ex, cmd, dbs, log);
            if (!w.ok()) {
                return w;
            }
        }

        // 6. ostalo
        r = run(ex, cmd + " up -d --remove-orphans", log);
        if (!r.ok()) {
            return fail(log, r);
        }

        // 7. čekanje
        return waitReady(ex, cmd, cf.containers(), log);
    }

    /**
     * Direktorij servisa {@code dir} s direktorijima {@code ./_data/...} iz composea, {@code compose.yml},
     * {@code app.yml} i {@code .env} (0600), bez pokretanja. Koristi ga i provjera vraćanja, koja kopiju podiže u
     * vlastitom direktoriju i projektu.
     */
    public DeployResult writeFiles(NodeExecutor ex, String dir, byte[] compose, byte[] appYml, EnvFile env) {
        return writeFiles(ex, dir, compose, appYml, env, new StringBuilder());
    }

    private DeployResult writeFiles(NodeExecutor ex, String dir, byte[] compose, byte[] appYml, EnvFile env,
            StringBuilder log) {
        ComposeFile cf = ComposeFile.parse(compose);
        // 0. obrana i bez validatora: mkdir -p ne smije izaći iz direktorija servisa
        for (String c : cf.containers()) {
            for (String v : cf.volumes(c)) {
                if (ComposeValidator.hasDotDot(v)) {
                    return new DeployResult(false, "", "Volumen ne smije sadržavati '..': " + v);
                }
            }
        }

        // 1. direktoriji: ./_data/<dir>; dublja putanja može biti bind datoteka (./_data/<dir>/<datoteka>), pa se
        // stvara samo njezin roditelj, a ostatak po potrebi stvara docker
        List<String> dirs = new ArrayList<>();
        dirs.add(quote(dir));
        for (String c : cf.containers()) {
            for (String v : cf.volumes(c)) {
                if (v.startsWith(DATA_PREFIX)) {
                    int colon = v.indexOf(':');
                    String rel = (colon < 0 ? v : v.substring(0, colon)).substring(2);
                    while (rel.endsWith("/")) {
                        rel = rel.substring(0, rel.length() - 1);
                    }
                    if (rel.indexOf('/', "_data/".length()) > 0) {
                        rel = rel.substring(0, rel.lastIndexOf('/'));
                    }
                    String q = quote(dir + "/" + rel);
                    if (!dirs.contains(q)) {
                        dirs.add(q);
                    }
                }
            }
        }
        ExecResult r = run(ex, "mkdir -p " + String.join(" ", dirs), log);
        if (!r.ok()) {
            return fail(log, r);
        }

        // 2. datoteke
        try {
            write(ex, dir + "/compose.yml", compose, "0644", log);
            write(ex, dir + "/app.yml", appYml, "0644", log);
            write(ex, dir + "/.env", env.serialize(), "0600", log);
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), e.getMessage());
        }
        return new DeployResult(true, log.toString(), "");
    }

    /**
     * Čeka da su kontejneri {@code expected} pokrenuti (i zdravi ako imaju health check), najviše vrijeme čekanja
     * ovog deployera. {@code cmd} je prefiks {@link ComposeCmd#of}.
     */
    public DeployResult waitReady(NodeExecutor ex, String cmd, List<String> expected) {
        return waitReady(ex, cmd, expected, new StringBuilder());
    }

    private DeployResult waitReady(NodeExecutor ex, String cmd, List<String> expected, StringBuilder log) {
        Duration elapsed = Duration.ZERO;
        while (true) {
            ExecResult r = run(ex, cmd + " ps --format json", log);
            if (!r.ok()) {
                return fail(log, r);
            }
            Map<String, String> notReady = notReady(expected, parsePs(r.stdout()));
            if (notReady.isEmpty()) {
                return new DeployResult(true, log.toString(), "");
            }
            if (elapsed.compareTo(waitTimeout) >= 0) {
                List<String> parts = new ArrayList<>();
                notReady.forEach((c, why) -> parts.add(c + " (" + why + ")"));
                return new DeployResult(false, log.toString(), "Istek vremena od " + waitTimeout.toSeconds()
                        + " s: kontejneri nisu spremni: " + String.join(", ", parts));
            }
            sleeper.sleep(pollInterval);
            elapsed = elapsed.plus(pollInterval);
        }
    }

    /** Kontejner → razlog zašto nije spreman; prazno ako su svi spremni. */
    private static Map<String, String> notReady(List<String> expected, Map<String, JsonNode> ps) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String c : expected) {
            JsonNode n = ps.get(c);
            if (n == null) {
                out.put(c, "ne radi");
                continue;
            }
            String state = n.path("State").asText("");
            String health = n.path("Health").asText("");
            if (!state.equals("running")) {
                out.put(c, state.isEmpty() ? "nepoznato stanje" : state);
            } else if (!health.isEmpty() && !health.equals("healthy")) {
                out.put(c, health);
            }
        }
        return out;
    }

    /**
     * Compose servisi (kontejneri) koji su u izlazu {@code docker compose ps --format json} u stanju {@code running}.
     * Služi za snimku prije održavanja noda, s kojom se poslije uspoređuje {@link #waitReady}.
     */
    public static List<String> running(String psStdout) {
        if (psStdout == null || psStdout.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        parsePs(psStdout).forEach((name, n) -> {
            if (n.path("State").asText("").equals("running")) out.add(name);
        });
        return out;
    }

    /** Podržava JSON polje i JSON objekt po retku (noviji compose). Ključ je ime servisa. */
    private static Map<String, JsonNode> parsePs(String stdout) {
        List<JsonNode> nodes = new ArrayList<>();
        String text = stdout.trim();
        try {
            if (text.startsWith("[")) {
                JSON.readTree(text).forEach(nodes::add);
            } else {
                for (String line : text.split("\n")) {
                    if (!line.isBlank()) {
                        nodes.add(JSON.readTree(line));
                    }
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Neispravan izlaz naredbe docker compose ps: " + e.getMessage(), e);
        }
        Map<String, JsonNode> out = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode n : nodes) {
            String name = n.hasNonNull("Service") ? n.get("Service").asText() : n.path("Name").asText("");
            if (seen.add(name)) {
                out.put(name, n);
            }
        }
        return out;
    }

    private static ExecResult run(NodeExecutor ex, String command, StringBuilder log) {
        ExecResult r = ex.exec(command, CMD_TIMEOUT);
        log.append("$ ").append(command).append('\n').append(r.stdout()).append(r.stderr());
        if (log.charAt(log.length() - 1) != '\n') {
            log.append('\n');
        }
        return r;
    }

    private static void write(NodeExecutor ex, String path, byte[] content, String mode, StringBuilder log) {
        log.append("# write ").append(path).append(" (").append(mode).append(")\n");
        ex.write(path, content, mode);
    }

    private static DeployResult fail(StringBuilder log, ExecResult r) {
        String err = r.stderr().trim();
        return new DeployResult(false, log.toString(), err.isEmpty() ? r.stdout().trim() : err);
    }
}
