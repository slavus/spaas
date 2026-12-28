package net.slavus.spaas.adopt;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.NodeConfig;
import tools.jackson.databind.JsonNode;

/**
 * Rute korisnikova Caddyja ({@code caddy.mode: external}) koje vode na compose projekt koji se usklađuje. Usklađivanje
 * mijenja ime, mreže i objavljene portove kontejnera, pa bi takva ruta prestala raditi, a spaas korisnikov Caddyfile ne
 * smije mijenjati.
 */
final class UserCaddyRoutes {

    static final String CODE = "USER_ROUTE_TO_SERVICE";

    /** {@code tcp/host:port}, {@code [::1]:80}, {@code host}. */
    private static final Pattern DIAL = Pattern.compile("^(?:[a-z0-9]+/)?(\\[[^\\]]+]|[^:/]+)(?::(\\d{1,5}))?$");
    /** Adresa hosta na Dockerovoj bridge mreži. */
    private static final Pattern BRIDGE = Pattern.compile("^172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.1$");
    /** Host iz kontejnera; {@code localhost} je sam kontejner Caddyja (mreža hosta nije podržana). */
    private static final Set<String> HOST = Set.of("host.docker.internal", "gateway.docker.internal");

    /**
     * Stanje iz Dockera, jer compose bez interpolacije ne zna vrijednosti varijabli. {@code names} su imena i adrese
     * kontejnera, {@code aliases} imena na mrežama koje dijeli s Caddyjem, {@code gateways} adrese hosta na Docker
     * mrežama, {@code ports} portovi objavljeni na hostu.
     */
    record Live(Set<String> names, Set<String> aliases, Set<String> gateways, Set<Integer> ports) {}

    /**
     * Po čemu Caddy na gatewayu dolazi do projekta. {@code names} su imena kontejnera, {@code replicas} imena koja daje
     * compose, {@code aliases} imena na mrežama koje dijeli s Caddyjem, {@code hosts} adrese noda, a {@code ports}
     * portovi objavljeni na hostu.
     */
    private record Target(Set<String> names, Pattern replicas, Set<String> aliases, boolean onGateway,
            Set<String> hosts, Set<Integer> ports) {

        boolean matches(String host, Integer port) {
            String h = host.toLowerCase(Locale.ROOT);
            if (onGateway && (names.contains(h) || aliases.contains(h) || replicas.matcher(h).matches())) return true;
            if (port == null || !ports.contains(port)) return false;
            return hosts.contains(h) || onGateway && (HOST.contains(h) || BRIDGE.matcher(h).matches());
        }
    }

    private UserCaddyRoutes() {}

    /**
     * @param config konfiguracija korisnikova Caddyja ({@code caddy adapt})
     * @param caddyNetworks mreže kontejnera Caddyja
     * @param compose spojeni compose projekta ({@code docker compose config})
     * @param ports portovi koje projekt objavljuje na hostu, po composeu
     * @param live stanje iz Dockera
     */
    static List<Violation> check(JsonNode config, List<String> caddyNetworks, Map<String, Object> compose,
            String project, NodeConfig node, boolean onGateway, Set<Integer> ports, Live live) {
        Target t = target(caddyNetworks, compose, project, node, onGateway, ports, live);
        Map<String, Violation> out = new LinkedHashMap<>();
        walk(config, "bez domene", t, out);
        return List.copyOf(out.values());
    }

    private static Target target(List<String> caddyNetworks, Map<String, Object> compose, String project,
            NodeConfig node, boolean onGateway, Set<Integer> composePorts, Live live) {
        Set<String> names = new HashSet<>(live.names());
        Set<String> aliases = new HashSet<>(live.aliases());
        Set<Integer> ports = new HashSet<>(composePorts);
        ports.addAll(live.ports());
        Map<?, ?> networks = map(compose.get("networks"));
        Map<?, ?> services = map(compose.get("services"));
        services.forEach((key, v) -> {
            Map<?, ?> s = map(v);
            add(names, s.get("container_name"));
            Map<?, ?> own = map(s.get("networks"));
            boolean shared = own.keySet().stream().anyMatch(n -> {
                Object real = map(networks.get(n)).get("name");
                return caddyNetworks.contains(real != null ? real.toString() : project + "_" + n);
            });
            if (!shared) return;
            add(aliases, key);
            add(aliases, s.get("hostname"));
            own.values().forEach(n -> {
                if (map(n).get("aliases") instanceof List<?> l) l.forEach(a -> add(aliases, a));
            });
        });
        String keys = String.join("|", services.keySet().stream().map(k -> Pattern.quote(lower(k))).toList());
        Set<String> hosts = new HashSet<>();
        add(hosts, node.address());
        add(hosts, node.wgIp());
        add(hosts, node.publicAddress());
        if (onGateway) hosts.addAll(live.gateways());
        return new Target(names, Pattern.compile(Pattern.quote(lower(project)) + "[-_](?:" + keys + ")[-_]\\d+"),
                aliases, onGateway, hosts, ports);
    }

    /** Stranice čiji upstream sadrži varijablu: ne zna se kamo vode. */
    static Set<String> unresolved(JsonNode config) {
        Set<String> out = new java.util.TreeSet<>();
        unresolved(config, "bez domene", out);
        return out;
    }

    private static void unresolved(JsonNode n, String site, Set<String> out) {
        String here = site(n, site);
        if (n.isObject()) {
            JsonNode dial = n.path("dial");
            if (dial.isArray()) {
                for (JsonNode d : dial) if (d.asString("").contains("{")) out.add(here);
            } else if (dial.asString("").contains("{")) {
                out.add(here);
            }
            if (n.path("dynamic_upstreams").path("name").asString("").contains("{")) out.add(here);
        }
        if (n.isContainer()) for (JsonNode child : n) unresolved(child, here, out);
    }

    private static String site(JsonNode n, String site) {
        String here = site;
        if (n.isObject()) {
            for (JsonNode m : n.path("match")) {
                if (!m.path("host").isEmpty()) here = m.path("host").get(0).asString(site);
            }
        }
        return here;
    }

    private static final java.time.Duration TIMEOUT = java.time.Duration.ofSeconds(60);
    /** Samo potrebna polja: cijeli {@code docker inspect} sadrži i okolinu kontejnera. */
    private static final String FORMAT = "{\"name\":{{json .Name}},\"networks\":{{json .NetworkSettings.Networks}},"
            + "\"ports\":{{json .NetworkSettings.Ports}},\"bindings\":{{json .HostConfig.PortBindings}}}";

    /**
     * Čita kontejnere projekta na njegovu nodeu ({@code ex}) i adrese Docker mreža gatewaya ({@code gateway}).
     *
     * @throws IllegalStateException Docker nije odgovorio
     */
    static Live live(net.slavus.spaas.node.NodeExecutor ex, net.slavus.spaas.node.NodeExecutor gateway, String project,
            List<String> caddyNetworks) {
        Set<String> names = new HashSet<>();
        Set<String> aliases = new HashSet<>();
        Set<String> gateways = new HashSet<>();
        Set<Integer> ports = new HashSet<>();
        String containers = read(ex, "ids=$(docker ps -aq --filter "
                + net.slavus.spaas.deploy.ComposeCmd.quote("label=com.docker.compose.project=" + project)
                + ") && { [ -z \"$ids\" ] || docker inspect -f "
                + net.slavus.spaas.deploy.ComposeCmd.quote(FORMAT) + " $ids; }");
        for (String line : containers.lines().filter(l -> !l.isBlank()).toList()) {
            JsonNode n;
            try {
                n = JSON.readTree(line);
            } catch (tools.jackson.core.JacksonException e) {
                throw new IllegalStateException("Stanje kontejnera projekta nije čitljivo");
            }
            add(names, n.path("name").asString("").replaceFirst("^/", ""));
            for (var net : n.path("networks").properties()) {
                add(names, net.getValue().path("IPAddress").asString(""));
                add(names, net.getValue().path("GlobalIPv6Address").asString(""));
                if (!caddyNetworks.contains(net.getKey())) continue;
                for (JsonNode a : net.getValue().path("Aliases")) add(aliases, a.asString(""));
                for (JsonNode a : net.getValue().path("DNSNames")) add(aliases, a.asString(""));
            }
            for (String key : List.of("ports", "bindings")) {
                for (JsonNode list : n.path(key)) {
                    for (JsonNode b : list) {
                        String p = b.path("HostPort").asString("");
                        if (p.matches("\\d{1,5}")) ports.add(Integer.valueOf(p));
                    }
                }
            }
        }
        String nets = read(gateway, "ids=$(docker network ls -q) && { [ -z \"$ids\" ] || docker network inspect -f "
                + "'{{range .IPAM.Config}}{{.Gateway}} {{end}}' $ids; }");
        for (String g : nets.split("\\s+")) add(gateways, g);
        return new Live(names, aliases, gateways, ports);
    }

    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();

    private static String read(net.slavus.spaas.node.NodeExecutor ex, String cmd) {
        var r = ex.exec(cmd, TIMEOUT);
        if (!r.ok()) throw new IllegalStateException("Docker nije odgovorio");
        return r.stdout();
    }

    private static void walk(JsonNode n, String site, Target t, Map<String, Violation> out) {
        String here = site(n, site);
        if (n.isObject()) {
            check(n.path("dial"), null, here, t, out);
            JsonNode dynamic = n.path("dynamic_upstreams");
            check(dynamic.path("name"), dynamic.path("port"), here, t, out);
        }
        if (n.isContainer()) for (JsonNode child : n) walk(child, here, t, out);
    }

    /** {@code dial} je niz (reverse_proxy) ili popis (L4). */
    private static void check(JsonNode dial, JsonNode port, String site, Target t, Map<String, Violation> out) {
        if (dial.isArray()) {
            for (JsonNode d : dial) check(d, port, site, t, out);
            return;
        }
        Matcher m = DIAL.matcher(dial.asString(""));
        if (!m.matches()) return;
        String host = m.group(1).replaceAll("^\\[|]$", "");
        String p = m.group(2) != null ? m.group(2) : port == null ? "" : port.asString("");
        if (!t.matches(host, p.matches("\\d{1,5}") ? Integer.valueOf(p) : null)) return;
        out.putIfAbsent(site + "|" + host, new Violation(CODE, null, "Stranica " + site + " u tvojem Caddyju vodi na "
                + dial.asString("") + ". Usklađivanje mijenja ime, mreže i portove kontejnera, pa bi prestala raditi."
                + " Ukloni taj blok iz svog Caddyfilea, pa ponovno pokreni usklađivanje s tom domenom."));
    }

    private static Map<?, ?> map(Object o) {
        return o instanceof Map<?, ?> m ? m : Map.of();
    }

    private static void add(Set<String> to, Object v) {
        if (v != null && !v.toString().isBlank()) to.add(lower(v));
    }

    private static String lower(Object v) {
        return String.valueOf(v).toLowerCase(Locale.ROOT);
    }
}
