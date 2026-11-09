package net.slavus.spaas.adopt;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Otkrivanje stanja postojećeg noda, samo čitanjem. Izvodi isključivo naredbe s popisa u {@link #discover};
 * svaka može pasti (ili baciti iznimku) a da se otkrivanje ne prekine: greška ide u {@code warnings}.
 * Izlaz Dockera čita se kao JSON, nepoznata polja se ignoriraju.
 */
public final class NodeDiscovery {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int INSPECT_BATCH = 50;
    private static final ObjectMapper JSON =
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final String L_PROJECT = "com.docker.compose.project";
    private static final String L_SERVICE = "com.docker.compose.service";
    private static final String L_CONFIG_FILES = "com.docker.compose.project.config_files";
    private static final String L_WORKING_DIR = "com.docker.compose.project.working_dir";

    private final NodeExecutor ex;
    private final DiscoveryExclusions exclusions;
    private final List<String> warnings = new ArrayList<>();

    private NodeDiscovery(NodeExecutor ex, DiscoveryExclusions exclusions) {
        this.ex = ex;
        this.exclusions = exclusions;
    }

    /** Otkrivanje bez izostavljanja projekata. */
    public static DiscoveryReport discover(NodeExecutor ex) {
        return new NodeDiscovery(ex, null).run();
    }

    /** Otkrivanje koje izostavlja spaasove projekte (vidi {@link DiscoveryExclusions}). */
    public static DiscoveryReport discover(NodeExecutor ex, DiscoveryExclusions exclusions) {
        return new NodeDiscovery(ex, exclusions).run();
    }

    private DiscoveryReport run() {
        String os = osName();
        String dockerVersion = dockerVersion();
        Map<String, List<String>> lsConfigFiles = composeLs();
        List<ContainerInfo> containers = new ArrayList<>();
        Map<String, Labels> labelsById = new LinkedHashMap<>();
        Map<String, List<Mount>> mountsById = new LinkedHashMap<>();
        inspectAll(containers, labelsById, mountsById);

        // projekti: oni iz `compose ls` (mogu biti bez kontejnera) plus oni iz labela kontejnera
        Map<String, List<ContainerInfo>> byProject = new TreeMap<>();
        Map<String, Labels> projectLabels = new LinkedHashMap<>();
        List<ContainerInfo> standalone = new ArrayList<>();
        for (String name : lsConfigFiles.keySet()) {
            byProject.put(name, new ArrayList<>());
        }
        for (ContainerInfo c : containers) {
            Labels l = labelsById.get(c.id());
            String project = l.get(L_PROJECT);
            if (project == null || project.isEmpty()) {
                standalone.add(c);
            } else {
                byProject.computeIfAbsent(project, k -> new ArrayList<>()).add(c);
                projectLabels.putIfAbsent(project, l);
            }
        }
        String controllerDir = exclusions == null ? null : controllerDir(containers, labelsById);
        List<ComposeProjectInfo> projects = new ArrayList<>();
        for (var e : byProject.entrySet()) {
            Labels l = projectLabels.get(e.getKey());
            List<String> files = l == null ? List.of() : splitFiles(l.get(L_CONFIG_FILES));
            if (files.isEmpty()) {
                files = lsConfigFiles.getOrDefault(e.getKey(), List.of());
            }
            String workingDir = l == null ? null : l.get(L_WORKING_DIR);
            if ((workingDir == null || workingDir.isEmpty()) && !files.isEmpty()) {
                workingDir = parent(files.get(0));
            }
            if (exclusions != null && exclusions.excludes(e.getKey(), workingDir, controllerDir)) {
                continue;
            }
            projects.add(new ComposeProjectInfo(e.getKey(), workingDir, List.copyOf(files), List.copyOf(e.getValue())));
        }

        List<ProxyInfo> proxies = new ArrayList<>();
        for (ContainerInfo c : containers) {
            if (isProxyImage(c.image())) {
                String project = labelsById.get(c.id()).get(L_PROJECT);
                proxies.add(new ProxyInfo(c.name(), project == null || project.isEmpty() ? null : project, c.image(),
                        isCaddy(c.image()) ? caddyConfigPath(mountsById.get(c.id())) : null, c.networks()));
            }
        }

        List<String> volumes = volumes();
        Map<String, String> sshd = sshd();
        int authorizedKeys = authorizedKeys();
        long[] disk = disk();
        String firewall = firewall();

        List<Risk> risks = risks(containers, sshd, firewall, disk, standalone.size());
        return new DiscoveryReport(os, dockerVersion, List.copyOf(projects), List.copyOf(standalone),
                List.copyOf(volumes), List.copyOf(proxies), Map.copyOf(sshd), authorizedKeys,
                disk == null ? -1 : disk[0], firewall, List.copyOf(risks), List.copyOf(warnings));
    }

    /** Radni direktorij compose projekta kontejnera kontrolera (ako je na ovom nodeu), inače null. */
    private String controllerDir(List<ContainerInfo> containers, Map<String, Labels> labelsById) {
        for (ContainerInfo c : containers) {
            if (exclusions.isSelf(c.id())) {
                String dir = labelsById.get(c.id()).get(L_WORKING_DIR);
                return dir == null || dir.isEmpty() ? null : dir;
            }
        }
        return null;
    }

    // ---- naredbe ----

    /** Izvodi naredbu; greška (exit != 0 ili iznimka) postaje upozorenje i vraća se prazan Optional. */
    private Optional<String> exec(String command, String label) {
        try {
            ExecResult r = ex.exec(command, TIMEOUT);
            if (!r.ok()) {
                String err = r.stderr() == null ? "" : r.stderr().strip();
                warnings.add(label + ": izlazni kod " + r.exitCode() + (err.isEmpty() ? "" : " (" + err + ")"));
                return Optional.empty();
            }
            return Optional.of(r.stdout() == null ? "" : r.stdout());
        } catch (RuntimeException e) {
            warnings.add(label + ": " + e.getMessage());
            return Optional.empty();
        }
    }

    private String osName() {
        String out = exec("cat /etc/os-release", "cat /etc/os-release").orElse("");
        for (String line : out.split("\n")) {
            if (line.startsWith("PRETTY_NAME=")) {
                return unquote(line.substring("PRETTY_NAME=".length()).strip());
            }
        }
        return "";
    }

    private String dockerVersion() {
        String out = exec("docker version --format '{{json .}}'", "docker version").orElse("");
        JsonNode n = parse(out, "docker version");
        if (n == null) {
            return "";
        }
        String v = n.path("Server").path("Version").asText("");
        return v.isEmpty() ? n.path("Client").path("Version").asText("") : v;
    }

    private Map<String, List<String>> composeLs() {
        Map<String, List<String>> result = new LinkedHashMap<>();
        String out = exec("docker compose ls --all --format json", "docker compose ls").orElse("");
        JsonNode n = parse(out, "docker compose ls");
        if (n != null && n.isArray()) {
            for (JsonNode p : n) {
                String name = p.path("Name").asText("");
                if (!name.isEmpty()) {
                    result.put(name, splitFiles(p.path("ConfigFiles").asText("")));
                }
            }
        }
        return result;
    }

    private void inspectAll(
            List<ContainerInfo> containers, Map<String, Labels> labelsById, Map<String, List<Mount>> mountsById) {
        List<String> ids = new ArrayList<>();
        String ps = exec("docker ps -a --no-trunc --format '{{json .}}'", "docker ps").orElse("");
        for (String line : ps.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode n = parse(line, "docker ps");
            String id = n == null ? "" : n.path("ID").asText("");
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        for (int i = 0; i < ids.size(); i += INSPECT_BATCH) {
            List<String> batch = ids.subList(i, Math.min(ids.size(), i + INSPECT_BATCH));
            StringBuilder cmd = new StringBuilder("docker inspect");
            for (String id : batch) {
                cmd.append(' ').append(ComposeCmd.quote(id));
            }
            JsonNode arr = inspectBatch(cmd.toString(), batch);
            if (arr == null || !arr.isArray()) {
                continue;
            }
            for (JsonNode c : arr) {
                String id = c.path("Id").asText("");
                Labels labels = new Labels(c.path("Config").path("Labels"));
                List<Mount> mounts = mounts(c.path("Mounts"));
                labelsById.put(id, labels);
                mountsById.put(id, mounts);
                containers.add(new ContainerInfo(id, stripSlash(c.path("Name").asText("")), labels.get(L_SERVICE),
                        c.path("Config").path("Image").asText(""), c.path("State").path("Status").asText(""),
                        ports(c), mounts.stream().map(Mount::describe).toList(), networks(c)));
            }
        }
    }

    /**
     * Jedna serija inspecta. Ako naredba padne (npr. kontejner je u međuvremenu obrisan) ali je izlaz ipak
     * valjan JSON, zadržava se što je pročitano, a upozorenje imenuje ID-ove koji nedostaju.
     */
    private JsonNode inspectBatch(String cmd, List<String> batch) {
        ExecResult r;
        try {
            r = ex.exec(cmd, TIMEOUT);
        } catch (RuntimeException e) {
            warnings.add("docker inspect: " + e.getMessage());
            return null;
        }
        String out = r.stdout() == null ? "" : r.stdout();
        if (r.ok()) {
            return parse(out, "docker inspect");
        }
        String err = r.stderr() == null ? "" : r.stderr().strip();
        JsonNode arr = null;
        try {
            arr = out.isBlank() ? null : JSON.readTree(out);
        } catch (Exception e) {
            // nije JSON: cijela serija je izgubljena
        }
        if (arr == null || !arr.isArray()) {
            warnings.add("docker inspect: izlazni kod " + r.exitCode() + (err.isEmpty() ? "" : " (" + err + ")"));
            return null;
        }
        Set<String> seen = new LinkedHashSet<>();
        arr.forEach(c -> seen.add(c.path("Id").asText("")));
        List<String> missing = batch.stream().filter(id -> !seen.contains(id)).toList();
        warnings.add("docker inspect: izlazni kod " + r.exitCode() + ", nedostaju kontejneri " + String.join(", ", missing)
                + (err.isEmpty() ? "" : " (" + err + ")"));
        return arr;
    }

    private List<String> volumes() {
        List<String> names = new ArrayList<>();
        String out = exec("docker volume ls --format '{{json .}}'", "docker volume ls").orElse("");
        for (String line : out.split("\n")) {
            if (!line.isBlank()) {
                JsonNode n = parse(line, "docker volume ls");
                if (n != null && !n.path("Name").asText("").isEmpty()) {
                    names.add(n.path("Name").asText());
                }
            }
        }
        return names;
    }

    private Map<String, String> sshd() {
        Map<String, String> result = new LinkedHashMap<>();
        String cmd = "sshd -T 2>/dev/null | grep -Ei '^(passwordauthentication|permitrootlogin|port) '";
        for (String line : exec(cmd, "sshd -T").orElse("").split("\n")) {
            String[] kv = line.strip().split("\\s+", 2);
            if (kv.length == 2) {
                result.putIfAbsent(kv[0].toLowerCase(), kv[1].strip().toLowerCase());
            }
        }
        return result;
    }

    private int authorizedKeys() {
        String out = exec("cat ~/.ssh/authorized_keys 2>/dev/null | wc -l", "authorized_keys").orElse("").strip();
        try {
            return Integer.parseInt(out);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** {avail, size} u bajtovima ili null; zaglavlje se preskače, a nečitljiv izlaz je upozorenje. */
    private long[] disk() {
        Optional<String> out = exec("df -B1 --output=target,avail,size /", "df");
        if (out.isEmpty()) {
            return null;
        }
        String[] lines = out.get().strip().split("\n");
        String[] t = lines[lines.length - 1].strip().split("\\s+");
        try {
            if (lines.length >= 2 && t.length == 3) {
                return new long[] {Long.parseLong(t[1]), Long.parseLong(t[2])};
            }
        } catch (NumberFormatException e) {
            // upozorenje niže
        }
        warnings.add("df: neočekivan izlaz");
        return null;
    }

    /** ufw / firewalld / nftables (samo ako ima input hook s drop pravilom) ili none. */
    private String firewall() {
        String cmd = "ufw status 2>/dev/null; firewall-cmd --state 2>/dev/null; nft list ruleset 2>/dev/null | head -c 20000";
        String out = exec(cmd, "vatrozid").orElse("");
        if (out.contains("Status: active")) {
            return "ufw";
        }
        for (String line : out.split("\n")) {
            if (line.strip().equals("running")) {
                return "firewalld";
            }
        }
        return nftInputFilters(out) ? "nftables" : "none";
    }

    /**
     * Je li u izlazu {@code nft list ruleset} pravi filter na ulazu: lanac s {@code hook input} koji ima
     * {@code policy drop} ili pravilo s {@code drop}/{@code reject}. Dockerovi lanci se ne računaju (tablica ili
     * lanac čije ime počinje s "docker"); iptables-nft Dockera inače ostavlja samo prazan INPUT s policy accept,
     * a {@code drop} pravila su mu u lancima DOCKER*, koji nemaju input hook.
     */
    static boolean nftInputFilters(String ruleset) {
        String table = "";
        String chain = null;
        boolean inputHook = false;
        for (String raw : ruleset.split("\n")) {
            String line = raw.strip();
            if (line.startsWith("table ") && line.endsWith("{")) {
                String[] t = line.split("\\s+");
                table = t.length > 2 ? t[2] : "";
            } else if (line.startsWith("chain ") && line.endsWith("{")) {
                chain = line.split("\\s+")[1];
                inputHook = false;
            } else if (chain != null && !dockerOwned(table, chain)) {
                if (line.contains("hook input")) {
                    inputHook = true;
                    if (line.contains("policy drop")) {
                        return true;
                    }
                } else if (inputHook && line.matches(".*\\b(drop|reject)\\b.*")) {
                    return true;
                }
            }
            if (line.equals("}") && chain != null) {
                chain = null;
            }
        }
        return false;
    }

    private static boolean dockerOwned(String table, String chain) {
        return table.toLowerCase().startsWith("docker") || chain.toLowerCase().startsWith("docker");
    }

    // ---- rizici ----

    private static List<Risk> risks(
            List<ContainerInfo> containers, Map<String, String> sshd, String firewall, long[] disk, int standalone) {
        List<Risk> risks = new ArrayList<>();
        Set<String> ports = new LinkedHashSet<>();
        for (ContainerInfo c : containers) {
            for (String p : c.ports()) {
                // oblik "<ip>:<host-port>->..."; IPv6 je u uglatim zagradama
                int arrow = p.indexOf("->");
                String left = arrow < 0 ? p : p.substring(0, arrow);
                int colon = left.lastIndexOf(':');
                if (colon < 0) {
                    continue;
                }
                String ip = left.substring(0, colon);
                if (ip.isEmpty() || ip.equals("0.0.0.0") || ip.equals("[::]") || ip.equals("::")) {
                    ports.add(left.substring(colon + 1));
                }
            }
        }
        for (String port : ports) {
            risks.add(new Risk("danger", "Port " + port + " je objavljen na svim adresama."));
        }
        if ("yes".equals(sshd.get("passwordauthentication"))) {
            risks.add(new Risk("warn", "Prijava lozinkom je uključena."));
        }
        if (firewall.equals("none")) {
            risks.add(new Risk("warn", "Vatrozid nije aktivan."));
        }
        if (disk != null && disk[1] > 0 && (double) disk[0] / disk[1] < 0.10) {
            risks.add(new Risk("warn", "Manje od 10% slobodnog diska."));
        }
        if (standalone > 0) {
            risks.add(new Risk("info", standalone
                    + " samostalnih kontejnera nije u compose projektu i ne mogu se preuzeti automatski."));
        }
        return risks;
    }

    // ---- inspect ----

    private record Mount(String type, String source, String name, String destination) {
        String describe() {
            return "volume".equals(type) ? "volume:" + name + ":" + destination : type + ":" + source + ":" + destination;
        }
    }

    private static List<Mount> mounts(JsonNode mounts) {
        List<Mount> result = new ArrayList<>();
        for (JsonNode m : mounts) {
            result.add(new Mount(m.path("Type").asText(""), m.path("Source").asText(""), m.path("Name").asText(""),
                    m.path("Destination").asText("")));
        }
        return result;
    }

    private static List<String> networks(JsonNode c) {
        List<String> result = new ArrayList<>();
        c.path("NetworkSettings").path("Networks").fieldNames().forEachRemaining(result::add);
        return result;
    }

    /** Stvarne veze iz NetworkSettings.Ports; za zaustavljene kontejnere HostConfig.PortBindings. */
    private static List<String> ports(JsonNode c) {
        JsonNode source = c.path("NetworkSettings").path("Ports");
        boolean published = false;
        for (JsonNode v : source) {
            published |= v.isArray() && !v.isEmpty();
        }
        if (!published) {
            source = c.path("HostConfig").path("PortBindings");
        }
        List<String> result = new ArrayList<>();
        var it = source.fields();
        while (it.hasNext()) {
            var e = it.next();
            if (!e.getValue().isArray()) {
                continue;
            }
            for (JsonNode b : e.getValue()) {
                String ip = b.path("HostIp").asText("");
                ip = ip.isEmpty() ? "0.0.0.0" : ip.contains(":") ? "[" + ip + "]" : ip;
                result.add(ip + ":" + b.path("HostPort").asText("") + "->" + e.getKey());
            }
        }
        return result;
    }

    private static String caddyConfigPath(List<Mount> mounts) {
        for (Mount m : mounts) {
            if ("bind".equals(m.type())
                    && (m.destination().equals("/etc/caddy/Caddyfile") || m.destination().equals("/etc/caddy"))) {
                return m.source();
            }
        }
        return null;
    }

    private record Labels(JsonNode node) {
        String get(String key) {
            JsonNode v = node.path(key);
            return v.isTextual() ? v.asText() : null;
        }
    }

    // ---- pomoćne ----

    /** Image bez registra-prefiksa i oznake; proxy je caddy*, traefik*, nginx* ili *nginx-proxy*. */
    static boolean isProxyImage(String image) {
        String n = baseName(image);
        String last = n.substring(n.lastIndexOf('/') + 1);
        return last.startsWith("caddy") || last.startsWith("traefik") || last.startsWith("nginx")
                || n.contains("nginx-proxy");
    }

    private static boolean isCaddy(String image) {
        String n = baseName(image);
        return n.substring(n.lastIndexOf('/') + 1).startsWith("caddy");
    }

    private static String baseName(String image) {
        String n = image == null ? "" : image;
        int at = n.indexOf('@');
        if (at >= 0) {
            n = n.substring(0, at);
        }
        int colon = n.lastIndexOf(':');
        if (colon > n.lastIndexOf('/')) {
            n = n.substring(0, colon);
        }
        return n.toLowerCase();
    }

    private JsonNode parse(String json, String label) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            warnings.add(label + ": izlaz nije JSON (" + e.getMessage().lines().findFirst().orElse("") + ")");
            return null;
        }
    }

    private static List<String> splitFiles(String csv) {
        List<String> files = new ArrayList<>();
        if (csv != null) {
            for (String f : csv.split(",")) {
                if (!f.isBlank()) {
                    files.add(f.strip());
                }
            }
        }
        return files;
    }

    private static String parent(String path) {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }

    private static String stripSlash(String name) {
        return name.startsWith("/") ? name.substring(1) : name;
    }

    private static String unquote(String s) {
        return s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))
                ? s.substring(1, s.length() - 1)
                : s;
    }
}
