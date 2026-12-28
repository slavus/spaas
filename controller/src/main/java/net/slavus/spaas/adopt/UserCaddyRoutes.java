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
    private static final Set<String> LOOPBACK = Set.of("localhost", "::1", "host.docker.internal",
            "gateway.docker.internal");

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
            return hosts.contains(h) || onGateway && (LOOPBACK.contains(h) || h.startsWith("127.")
                    || BRIDGE.matcher(h).matches());
        }
    }

    private UserCaddyRoutes() {}

    /**
     * @param config konfiguracija korisnikova Caddyja ({@code caddy adapt})
     * @param caddyNetworks mreže kontejnera Caddyja
     * @param compose spojeni compose projekta ({@code docker compose config})
     * @param ports portovi koje projekt objavljuje na hostu
     */
    static List<Violation> check(JsonNode config, List<String> caddyNetworks, Map<String, Object> compose,
            String project, NodeConfig node, boolean onGateway, Set<Integer> ports) {
        Target t = target(caddyNetworks, compose, project, node, onGateway, ports);
        Map<String, Violation> out = new LinkedHashMap<>();
        walk(config, "bez domene", t, out);
        return List.copyOf(out.values());
    }

    private static Target target(List<String> caddyNetworks, Map<String, Object> compose, String project,
            NodeConfig node, boolean onGateway, Set<Integer> ports) {
        Set<String> names = new HashSet<>();
        Set<String> aliases = new HashSet<>();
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
        return new Target(names, Pattern.compile(Pattern.quote(lower(project)) + "[-_](?:" + keys + ")[-_]\\d+"),
                aliases, onGateway, hosts, ports);
    }

    private static void walk(JsonNode n, String site, Target t, Map<String, Violation> out) {
        String here = site;
        if (n.isObject()) {
            for (JsonNode m : n.path("match")) {
                if (!m.path("host").isEmpty()) here = m.path("host").get(0).asString(site);
            }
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
