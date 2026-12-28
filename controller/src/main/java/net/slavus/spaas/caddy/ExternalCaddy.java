package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.caddy.ExternalCaddyException.Step;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Korisnikov Caddy ({@code caddy.mode: external}): čitanje kontejnera, provjera i učitavanje njegove konfiguracije. U
 * njegovu imageu se pretpostavlja samo naredba {@code caddy}. Ovdje se ništa ne zapisuje, a kontejner se ne zaustavlja
 * i ne rekreira. Konfiguracija (može sadržavati tajne) ostaje u memoriji; greške nose samo korak, datoteku i redak.
 */
public final class ExternalCaddy {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** Gornja granica prilagođene konfiguracije. */
    private static final long MAX_CONFIG = 16L * 1024 * 1024;
    private static final String CONF = "/etc/caddy";
    private static final String CONFIG_ARGS = " --config " + CONF + "/Caddyfile --adapter caddyfile";
    /** Samo potrebna polja: cijeli {@code docker inspect} sadrži i okolinu kontejnera. */
    private static final String FORMAT = "{\"name\":{{json .Name}},\"image\":{{json .Config.Image}},\"running\":{{json .State.Running}},"
            + "\"pid\":{{json .State.Pid}},\"mounts\":{{json .Mounts}},"
            + "\"networks\":{{json .NetworkSettings.Networks}},\"networkMode\":{{json .HostConfig.NetworkMode}},"
            + "\"labels\":{{json .Config.Labels}}}";
    /** Samo putanje ispod {@code /etc/caddy}: bilo koji drugi {@code tekst:broj} može biti dio konfiguracije. */
    private static final Pattern LOCATION = Pattern.compile("(?<![A-Za-z0-9_./-])" + CONF
            + "/([A-Za-z0-9_./-]{1,200}):([0-9]{1,7})(?![0-9])");
    private static final Pattern AMBIGUOUS = Pattern.compile("ambiguous site definition: (\\S+)");
    private static final ObjectMapper JSON = new ObjectMapper();

    private ExternalCaddy() {}

    /**
     * Stanje kontejnera u trenutku čitanja. {@code confHostDir}: direktorij na gatewayu montiran na {@code /etc/caddy},
     * null kad nije bind mount direktorija ({@code confIsDirectory} false). {@code uid}: vlasnik procesa Caddyja na hostu.
     */
    public record Facts(String container, String image, boolean running, String confHostDir, boolean confIsDirectory,
            List<String> networks, boolean hostNetwork, String project, List<String> composeFiles, int uid) {}

    /** Prilagođena konfiguracija i sva imena stranica u njoj (mala slova, i ugniježđeni {@code host} matcheri). */
    public record Adapted(JsonNode config, Set<String> hosts) {
        @Override
        public String toString() {
            return "Adapted[hosts=" + hosts.size() + "]";
        }
    }

    public static Facts inspect(NodeExecutor ex, String container) {
        ExecResult r = ex.exec("docker inspect --type container -f " + quote(FORMAT) + " " + quote(container), TIMEOUT);
        if (!r.ok()) throw new ExternalCaddyException(Step.INSPECT);
        JsonNode n = json(r.stdout(), Step.INSPECT);
        // ID kontejnera se mijenja pri svakoj rekreaciji, pa se prihvaća samo ime
        String name = n.path("name").asString("");
        if (!name.isEmpty() && !name.equals("/" + container)) throw new ExternalCaddyException(Step.INSPECT);
        String conf = null;
        for (JsonNode m : n.path("mounts")) {
            if ("bind".equals(m.path("Type").asString("")) && CONF.equals(m.path("Destination").asString(""))) {
                String src = m.path("Source").asString("");
                if (src.startsWith("/") && ex.exec("test -d " + quote(src), TIMEOUT).ok()) conf = src;
            }
        }
        List<String> networks = new ArrayList<>(n.path("networks").propertyNames());
        JsonNode labels = n.path("labels");
        String files = labels.path("com.docker.compose.project.config_files").asString("");
        String project = labels.path("com.docker.compose.project").asString("");
        long pid = n.path("pid").asLong(0);
        int uid = 0;
        if (pid > 0) {
            ExecResult s = ex.exec("stat -c %u /proc/" + pid, TIMEOUT);
            String out = s.stdout().strip();
            if (s.ok() && out.matches("[0-9]{1,9}")) uid = Integer.parseInt(out);
        }
        return new Facts(container, n.path("image").asString(""), n.path("running").asBoolean(false), conf,
                conf != null, List.copyOf(networks), "host".equals(n.path("networkMode").asString("")),
                project.isEmpty() ? null : project,
                files.isEmpty() ? List.of() : List.of(files.split(",")), uid);
    }

    /** Je li sigurno da kontejner ne postoji (Docker odgovara, a nema ga na popisu). */
    static boolean missing(NodeExecutor ex, String container) {
        ExecResult r = ex.exec("docker ps -a --format '{{.Names}}'", TIMEOUT);
        return r.ok() && r.stdout().lines().map(String::strip).noneMatch(container::equals);
    }

    /** Konfiguracija iz Caddyfilea na disku (sa svim importima), kakvu bi Caddy učitao. */
    public static Adapted adapt(NodeExecutor ex, Facts f) {
        ExecResult r = ex.exec(caddy(f, "adapt"), TIMEOUT, MAX_CONFIG);
        if (!r.ok()) throw failure(Step.ADAPT, r);
        JsonNode config = json(r.stdout(), Step.ADAPT);
        Set<String> hosts = new TreeSet<>();
        for (JsonNode server : config.path("apps").path("http").path("servers")) hosts(server, hosts);
        return new Adapted(config, java.util.Collections.unmodifiableSet(hosts));
    }

    /**
     * Konfiguracija koja trenutno radi. Čita se iz mreže kontejnera spaasovim imageom, jer korisnikov image ne mora
     * imati {@code wget}; pozivatelj image prije toga osigura ({@code ImageEnsure}).
     */
    public static JsonNode running(NodeExecutor ex, Facts f) {
        ExecResult r = ex.exec("docker run --rm --pull never --network " + quote("container:" + f.container())
                + " --entrypoint wget " + quote(SpaasImages.node()) + " -qO- http://127.0.0.1:2019/config/", TIMEOUT,
                MAX_CONFIG);
        if (!r.ok()) throw new ExternalCaddyException(Step.ADMIN);
        return json(r.stdout(), Step.ADMIN);
    }

    public static void validate(NodeExecutor ex, Facts f) {
        ExecResult r = ex.exec(caddy(f, "validate"), TIMEOUT);
        if (!r.ok()) throw failure(Step.VALIDATE, r);
    }

    public static void reload(NodeExecutor ex, Facts f) {
        ExecResult r = ex.exec(caddy(f, "reload"), TIMEOUT);
        if (!r.ok()) throw failure(Step.RELOAD, r);
    }

    private static String caddy(Facts f, String command) {
        return "docker exec " + quote(f.container()) + " caddy " + command + CONFIG_ARGS;
    }

    private static void hosts(JsonNode n, Set<String> out) {
        if (n.isObject()) {
            for (JsonNode m : n.path("match")) {
                for (JsonNode h : m.path("host")) out.add(h.asString("").toLowerCase(Locale.ROOT));
            }
        }
        if (n.isContainer()) for (JsonNode child : n) hosts(child, out);
    }

    private static ExternalCaddyException failure(Step step, ExecResult r) {
        String text = r.stderr() + "\n" + r.stdout();
        Matcher l = LOCATION.matcher(text);
        boolean located = l.find();
        Matcher a = AMBIGUOUS.matcher(text);
        return new ExternalCaddyException(step, located ? l.group(1) : null,
                located ? Integer.valueOf(l.group(2)) : null, a.find() ? host(a.group(1)) : null);
    }

    /** {@code https://A.example.hr:443} → {@code a.example.hr}. */
    private static String host(String address) {
        return address.toLowerCase(Locale.ROOT).replaceFirst("^[a-z]+://", "").replaceFirst("[:/].*$", "");
    }

    private static JsonNode json(String text, Step step) {
        JsonNode n;
        try {
            n = JSON.readTree(text);
        } catch (JacksonException e) {
            // poruka parsera citira sadržaj
            throw new ExternalCaddyException(step);
        }
        if (n == null || n.isMissingNode()) throw new ExternalCaddyException(step);
        return n;
    }
}
