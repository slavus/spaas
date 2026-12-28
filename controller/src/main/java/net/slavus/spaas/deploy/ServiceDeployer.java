package net.slavus.spaas.deploy;

import net.slavus.spaas.Mappers;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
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
    /** Vlasnik novog {@code _data/<dir>} kontejnera (spec 7: npr. 999 za postgres). */
    public static final String OWNER_LABEL = "spaas.owner";
    private static final Pattern OWNER = Pattern.compile("^[0-9]{1,10}(:[0-9]{1,10})?$");
    private static final Set<String> DB_KINDS = Set.of(
            BackupKind.POSTGRES.label(), BackupKind.MARIADB.label(), BackupKind.REDIS.label());
    private static final Duration CMD_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration DB_WAIT = Duration.ofSeconds(180);
    private static final ObjectMapper JSON = Mappers.json();

    private final Sleeper sleeper;
    private final Duration pollInterval;
    private final Duration waitTimeout;
    private final Duration dbWaitTimeout;

    public ServiceDeployer() {
        this(ServiceDeployer::realSleep, Duration.ofSeconds(2), Duration.ofSeconds(120), DB_WAIT);
    }

    public ServiceDeployer(Sleeper sleeper, Duration pollInterval, Duration waitTimeout) {
        this(sleeper, pollInterval, waitTimeout, waitTimeout);
    }

    public ServiceDeployer(Sleeper sleeper, Duration pollInterval, Duration waitTimeout, Duration dbWaitTimeout) {
        this.sleeper = sleeper;
        this.pollInterval = pollInterval;
        this.waitTimeout = waitTimeout;
        this.dbWaitTimeout = dbWaitTimeout;
    }

    /**
     * Naredba nakon instalacije ({@code postInstall} predloška): {@code script} je POSIX sh skripta koja se izvodi
     * u kontejneru ({@code docker compose exec -T [-u user] container sh -c script}). Tajne se u skripti navode
     * samo kao reference na varijable okoline kontejnera ({@code "$KLJUČ"} iz {@code .env}), nikad doslovno.
     */
    public record ExecStep(String container, String user, String script) {}

    /**
     * Kuka prije starta servisa (isporuka certifikata, {@code spaas.tls.*}): poziva se nakon zapisa datoteka, prije
     * {@code up}; vraća kontejnere koji se još ne smiju pokrenuti (certifikat ne postoji) i za koje je sama pokrenula
     * kasnije pokretanje.
     */
    @FunctionalInterface
    public interface CertGate {
        Set<String> beforeStart(NodeExecutor ex, String basePath, ServiceSpec spec, byte[] compose, EnvFile env,
                StringBuilder log);

        /** Deploy nakon kuke nije uspio: čekanje koje je kuka pokrenula se otkazuje. */
        default void deployFailed(String service) {}
    }

    /** Postavlja je {@code CertDeliveryService} pri startu aplikacije; bez nje (testovi) nema odgode. */
    private static volatile CertGate certGate;

    public static void useCertGate(CertGate gate) {
        certGate = gate;
    }

    /** Kontejneri koji se ne smiju pokrenuti dok certifikat ne stigne (prazno bez kuke ili bez zahtjeva). */
    public static Set<String> beforeStart(NodeExecutor ex, String basePath, ServiceSpec spec, byte[] compose,
            EnvFile env, StringBuilder log) {
        CertGate g = certGate;
        return g == null ? Set.of() : g.beforeStart(ex, basePath, spec, compose, env, log);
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

        // 2a. certifikati (spaas.tls.*): kontejner bez certifikata se ne pokreće, kasnije ga pokreće čekanje
        Set<String> deferred;
        try {
            deferred = beforeStart(ex, basePath, spec, compose, env, log);
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), "Isporuka certifikata nije uspjela: " + e.getMessage());
        }

        DeployResult res = startAfterGate(ex, spec, cf, cmd, deferred, log);
        if (!res.ok() && !deferred.isEmpty()) {
            CertGate g = certGate;
            if (g != null) g.deployFailed(svc);
        }
        return res;
    }

    private DeployResult startAfterGate(NodeExecutor ex, ServiceSpec spec, ComposeFile cf, String cmd,
            Set<String> deferred, StringBuilder log) {
        // 3. mreža gatewaya (samo kad je compose koristi: na radnom serveru servis objavljuje port na wg IP-u)
        ExecResult r;
        String gw = gatewayNetwork(cf);
        if (spec.domain() != null && gw != null) {
            r = run(ex, "docker network inspect " + gw + " >/dev/null 2>&1 || docker network create " + gw, log);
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
        List<String> dbs = databases(cf).stream().filter(c -> !deferred.contains(c)).toList();
        if (!dbs.isEmpty()) {
            List<String> quoted = dbs.stream().map(ComposeCmd::quote).toList();
            r = run(ex, cmd + " up -d " + String.join(" ", quoted), log);
            if (!r.ok()) {
                return fail(log, r);
            }
            DeployResult w = waitReady(ex, cmd, dbs, dbWaitTimeout, log);
            if (!w.ok()) {
                return w;
            }
        }

        // 6. ostalo
        List<String> started = cf.containers().stream().filter(c -> !deferred.contains(c)).toList();
        if (deferred.isEmpty()) {
            r = run(ex, cmd + " up -d --remove-orphans", log);
        } else if (!started.isEmpty()) {
            r = run(ex, cmd + " up -d --remove-orphans " + String.join(" ",
                    started.stream().map(ComposeCmd::quote).toList()), log);
        }
        if (!r.ok()) {
            return fail(log, r);
        }

        // 7. čekanje
        return waitReady(ex, cmd, started, waitTimeout, log);
    }

    /**
     * Naredbe nakon instalacije ({@code postInstall}), redom, nakon što je servis zdrav; prva neuspjela zaustavlja
     * ostale. Svaka vrijednost iz {@code redact} (tajne servisa) u logu i poruci greške postaje {@code ***}, za
     * slučaj da je program u kontejneru ispiše.
     */
    public DeployResult postInstall(NodeExecutor ex, String basePath, String svc, List<ExecStep> steps,
            Collection<String> redact) {
        String cmd = ComposeCmd.of(basePath, svc);
        StringBuilder log = new StringBuilder();
        for (ExecStep s : steps) {
            String exec = cmd + " exec -T" + (s.user() == null ? "" : " -u " + quote(s.user())) + " "
                    + quote(s.container()) + " sh -c " + quote(s.script());
            ExecResult r = run(ex, exec, log);
            if (!r.ok()) {
                DeployResult f = fail(log, r);
                return new DeployResult(false, redact(f.log(), redact), redact(f.error(), redact));
            }
        }
        return new DeployResult(true, redact(log.toString(), redact), "");
    }

    private static String redact(String text, Collection<String> secrets) {
        String out = text;
        for (String s : secrets) {
            if (s != null && !s.isEmpty()) {
                out = out.replace(s, "***");
            }
        }
        return out;
    }

    /**
     * Koraci instalacije za pregled u čarobnjaku, istim redom i s istim direktorijima kao {@link #deploy}
     * (bez provjera i čekanja koja se ne mogu unaprijed prikazati).
     */
    public static List<String> installSteps(String basePath, ServiceSpec spec, byte[] compose) {
        String dir = basePath + "/" + spec.name();
        ComposeFile cf = ComposeFile.parse(compose);
        DataDirs d = dataDirs(cf, dir);
        List<String> out = new ArrayList<>();
        out.add("mkdir -p " + String.join(" ", d.plain()));
        d.owned().forEach((path, owner) -> out.add("mkdir -p " + path + " && chown " + owner + " " + path));
        out.add("compose.yml, app.yml i .env (0600) u " + quote(dir));
        String gw = gatewayNetwork(cf);
        if (spec.domain() != null && gw != null) {
            out.add("docker network create " + gw + " (ako ne postoji)");
        }
        out.add("docker compose pull");
        List<String> dbs = databases(cf);
        if (!dbs.isEmpty()) {
            out.add("docker compose up -d " + String.join(" ", dbs) + ", čekaj healthy (do " + DB_WAIT.toSeconds()
                    + " s)");
        }
        out.add("docker compose up -d, čekaj da su svi kontejneri spremni (health check)");
        return out;
    }

    private static List<String> databases(ComposeFile cf) {
        return cf.containers().stream()
                .filter(c -> cf.labels(c).containsKey("spaas.backup")
                        && DB_KINDS.contains(cf.labels(c).get("spaas.backup")))
                .toList();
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

        // 1. direktoriji: ./_data/<dir>; novi direktorij kontejnera s labelom spaas.owner dobiva vlasnika prije prvog
        // starta (npr. 999:999 za postgres), a postojeći se ne dira
        DataDirs d;
        try {
            d = dataDirs(cf, dir);
        } catch (IllegalArgumentException e) {
            return new DeployResult(false, "", e.getMessage());
        }
        ExecResult r = run(ex, "mkdir -p " + String.join(" ", d.plain()), log);
        if (!r.ok()) {
            return fail(log, r);
        }
        for (Map.Entry<String, String> o : d.owned().entrySet()) {
            r = run(ex, "test -e " + o.getKey() + " || { mkdir -p " + o.getKey() + " && chown " + o.getValue() + " "
                    + o.getKey() + "; }", log);
            if (!r.ok()) {
                return fail(log, r);
            }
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

    /** {@code plain}: citirani direktoriji za {@code mkdir -p}; {@code owned}: citirani direktorij → vlasnik. */
    private record DataDirs(List<String> plain, Map<String, String> owned) {}

    /**
     * Direktorij servisa i {@code ./_data/<dir>} iz volumena; dublja putanja može biti bind datoteka
     * ({@code ./_data/<dir>/<datoteka>}), pa se stvara samo njezin roditelj, a ostatak po potrebi stvara docker.
     *
     * @throws IllegalArgumentException kad {@code spaas.owner} nije {@code uid} ili {@code uid:gid}
     */
    private static DataDirs dataDirs(ComposeFile cf, String dir) {
        Set<String> plain = new LinkedHashSet<>();
        Map<String, String> owned = new LinkedHashMap<>();
        plain.add(quote(dir));
        for (String c : cf.containers()) {
            String owner = cf.labels(c).get(OWNER_LABEL);
            if (owner != null && !OWNER.matcher(owner).matches()) {
                throw new IllegalArgumentException("Labela " + OWNER_LABEL + " kontejnera " + c
                        + " mora biti uid ili uid:gid (brojevi): " + owner);
            }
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
                    if (owner != null) {
                        owned.putIfAbsent(q, owner);
                    } else {
                        plain.add(q);
                    }
                }
            }
        }
        plain.removeAll(owned.keySet());
        return new DataDirs(List.copyOf(plain), owned);
    }

    /**
     * Čeka da su kontejneri {@code expected} pokrenuti (i zdravi ako imaju health check), najviše vrijeme čekanja
     * ovog deployera. {@code cmd} je prefiks {@link ComposeCmd#of}.
     */
    public DeployResult waitReady(NodeExecutor ex, String cmd, List<String> expected) {
        return waitReady(ex, cmd, expected, waitTimeout, new StringBuilder());
    }

    /** Čeka da Docker javi da kontejner {@code container} (izvan spaasovih compose projekata) radi. */
    public DeployResult waitRunning(NodeExecutor ex, String container) {
        StringBuilder log = new StringBuilder();
        Duration elapsed = Duration.ZERO;
        while (true) {
            ExecResult r = run(ex, "docker inspect --type container -f '{{.State.Running}}' " + quote(container), log);
            if (r.ok() && r.stdout().strip().equals("true")) return new DeployResult(true, log.toString(), "");
            if (elapsed.compareTo(waitTimeout) >= 0) {
                return new DeployResult(false, log.toString(), "Istek vremena od " + waitTimeout.toSeconds()
                        + " s: kontejner " + container + " ne radi");
            }
            sleeper.sleep(pollInterval);
            elapsed = elapsed.plus(pollInterval);
        }
    }

    private DeployResult waitReady(NodeExecutor ex, String cmd, List<String> expected, Duration waitTimeout,
            StringBuilder log) {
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

    /**
     * Compose servisi koji su u izlazu {@code docker compose ps -a --format json} završili sami i uspješno
     * ({@code State} exited, {@code ExitCode} 0), npr. jednokratni init kontejneri.
     */
    public static List<String> exitedCleanly(String psAllStdout) {
        if (psAllStdout == null || psAllStdout.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        parsePs(psAllStdout).forEach((name, n) -> {
            if (n.path("State").asText("").equals("exited") && n.path("ExitCode").isInt()
                    && n.path("ExitCode").asInt(0) == 0) {
                out.add(name);
            }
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
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("Neispravan izlaz naredbe docker compose ps: " + e.getMessage(), e);
        }
        Map<String, JsonNode> out = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode n : nodes) {
            String name = n.hasNonNull("Service") ? n.get("Service").asString("") : n.path("Name").asText("");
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

    /**
     * Mreža gatewaya koju compose navodi ({@code spaas-network} ili stara {@code edge}); null kad nijednu. Ime je
     * jedna od dviju konstanti, pa smije u naredbu.
     */
    static String gatewayNetwork(ComposeFile cf) {
        var defs = cf.definitions("networks");
        if (defs.containsKey(net.slavus.spaas.repo.ClusterConfig.DEFAULT_GATEWAY_NETWORK)) {
            return net.slavus.spaas.repo.ClusterConfig.DEFAULT_GATEWAY_NETWORK;
        }
        return defs.containsKey(net.slavus.spaas.repo.ClusterConfig.LEGACY_GATEWAY_NETWORK)
                ? net.slavus.spaas.repo.ClusterConfig.LEGACY_GATEWAY_NETWORK : null;
    }
}
