package net.slavus.spaas.compose;

import net.slavus.spaas.Mappers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Compose datoteka kao mapa (čuva redoslijed ključeva); samo čitanje je javno. */
public final class ComposeFile {

    private static final ObjectMapper MAPPER = Mappers.yamlBuilder()
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
            .enable(YAMLWriteFeature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
            .build();

    /** Obje mreže gatewaya (stara {@code edge} i {@code spaas-network}): na radnom serveru ne postoji nijedna. */
    private static final java.util.Set<String> GATEWAY_NETWORKS =
            net.slavus.spaas.repo.ClusterConfig.GATEWAY_NETWORKS;

    private final Map<String, Object> root;

    private ComposeFile(Map<String, Object> root) {
        this.root = root;
    }

    public static ComposeFile parse(byte[] yaml) {
        Map<String, Object> m = MAPPER.readValue(yaml, new TypeReference<LinkedHashMap<String, Object>>() {});
        if (m == null) {
            m = new LinkedHashMap<>();
        }
        return new ComposeFile(m);
    }

    public byte[] toYaml() {
        return MAPPER.writeValueAsBytes(root);
    }

    /**
     * Kopija bez objavljenih portova, bez {@code container_name} i bez mreže {@code edge}, da se kopija servisa bez
     * domene (npr. {@code <svc>-restore}) na istom nodeu ne sudari s originalom (portovi, imena kontejnera, alias
     * na mreži edge). Original se ne mijenja.
     */
    public ComposeFile isolatedCopy() {
        ComposeFile c = withoutEdgeNetwork();
        for (String name : c.containers()) {
            Map<String, Object> s = c.service(name);
            s.remove("ports");
            s.remove("container_name");
        }
        return c;
    }

    /** Kopija bez mreže {@code edge} (na kontejnerima i na vrhu); ostalo je nepromijenjeno. */
    public ComposeFile withoutEdgeNetwork() {
        ComposeFile c = parse(toYaml());
        for (String name : c.containers()) {
            c.removeEdge(c.service(name));
        }
        if (c.root.get("networks") instanceof Map<?, ?> top) {
            top.keySet().removeAll(GATEWAY_NETWORKS);
        }
        return c;
    }

    /** Kopija bez mreže {@code network} (na kontejnerima i na vrhu); ostalo je nepromijenjeno. */
    public ComposeFile withoutNetwork(String network) {
        ComposeFile c = parse(toYaml());
        for (String name : c.containers()) {
            c.removeNetwork(c.service(name), network);
        }
        if (c.root.get("networks") instanceof Map<?, ?> top) {
            top.remove(network);
        }
        return c;
    }

    /**
     * Kopija za ne-edge node u WireGuard načinu (spec 8): izloženi kontejner nije na mreži {@code edge} i ima točno
     * jedan {@code ports} unos {@code "<wgIp>:<hostPort>:<port>"}. Mreža {@code edge} na vrhu nestaje kad je više
     * nijedan kontejner ne koristi. Objava istog {@code <wgIp>:<hostPort>} na drugom kontejneru (dotad izloženom)
     * nestaje, da se izloženi kontejner može promijeniti. Original se ne mijenja.
     */
    public ComposeFile publishOnWg(String container, String wgIp, int hostPort, int port) {
        ComposeFile c = parse(toYaml());
        String prefix = wgIp + ":" + hostPort + ":";
        for (String other : c.containers()) {
            Map<String, Object> o = c.service(other);
            if (!other.equals(container) && o.get("ports") instanceof List<?> ports) {
                List<Object> kept = new ArrayList<>(ports);
                kept.removeIf(p -> String.valueOf(p).startsWith(prefix));
                if (kept.isEmpty()) {
                    o.remove("ports");
                } else {
                    o.put("ports", kept);
                }
            }
        }
        Map<String, Object> s = c.service(container);
        c.removeEdge(s);
        s.put("ports", new ArrayList<>(List.of(wgIp + ":" + hostPort + ":" + port)));
        if (c.root.get("networks") instanceof Map<?, ?> top) {
            for (String gw : GATEWAY_NETWORKS) {
                if (c.containers().stream().noneMatch(n -> c.networks(n).contains(gw))) top.remove(gw);
            }
        }
        return c;
    }

    /**
     * L4 objave servisa na ne-edge nodeu: s kontejnera nestaju zapisi {@code <wgIp>:<p>:} za svaki host port iz
     * {@code owned} (stari i novi L4 host portovi servisa), a kontejner svakog zapisa iz {@code wanted}
     * (kontejner → objave {@code <wgIp>:<hostPort>:<port>[/udp]}) ih dobiva na kraj popisa. Original se ne mijenja.
     */
    public ComposeFile withL4Publishes(String wgIp, java.util.Set<Integer> owned, Map<String, List<String>> wanted) {
        ComposeFile c = parse(toYaml());
        for (String name : c.containers()) {
            Map<String, Object> s = c.service(name);
            List<Object> ports = s.get("ports") instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
            ports.removeIf(p -> owned.stream().anyMatch(h -> String.valueOf(p).startsWith(wgIp + ":" + h + ":")));
            for (String w : wanted.getOrDefault(name, List.of())) {
                if (!ports.contains(w)) ports.add(w);
            }
            if (ports.isEmpty()) s.remove("ports");
            else s.put("ports", ports);
        }
        return c;
    }

    /** Kopija u kojoj su kontejneri {@code containers} na vanjskoj mreži gatewaya {@code network}. */
    public ComposeFile withGatewayNetwork(String network, java.util.Collection<String> containers) {
        return withExternalNetwork(network, containers);
    }

    /** Kopija u kojoj su kontejneri {@code containers} na vanjskoj mreži {@code network} (dodaje je na vrh). */
    public ComposeFile withExternalNetwork(String network, java.util.Collection<String> containers) {
        ComposeFile c = parse(toYaml());
        boolean any = false;
        for (String name : containers) {
            if (!c.containers().contains(name) || c.networks(name).contains(network)) continue;
            Map<String, Object> s = c.service(name);
            Object nets = s.get("networks");
            if (nets instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> mm = (Map<String, Object>) m;
                mm.put(network, null);
            } else {
                List<Object> l = nets instanceof List<?> x ? new ArrayList<>(x) : new ArrayList<>();
                l.add(network);
                s.put("networks", l);
            }
            any = true;
        }
        if (any) {
            @SuppressWarnings("unchecked")
            Map<String, Object> top = c.root.get("networks") instanceof Map<?, ?> t ? (Map<String, Object>) t
                    : new LinkedHashMap<>();
            if (!(top.get(network) instanceof Map<?, ?>)) {
                top.put(network, new LinkedHashMap<>(Map.of("external", true)));
            }
            c.root.put("networks", top);
        }
        return c;
    }

    private void removeEdge(Map<String, Object> s) {
        for (String gw : GATEWAY_NETWORKS) removeNetwork(s, gw);
    }

    private void removeNetwork(Map<String, Object> s, String network) {
        Object nets = s.get("networks");
        if (nets instanceof Map<?, ?> m) {
            m.remove(network);
        } else if (nets instanceof List<?> l) {
            s.put("networks", new ArrayList<>(l.stream().filter(n -> !network.equals(String.valueOf(n))).toList()));
        }
    }

    /** Kopija u kojoj svaki kontejner ima {@code restart: <policy>} (npr. {@code "no"} za privremenu kopiju). */
    public ComposeFile withRestart(String policy) {
        ComposeFile c = parse(toYaml());
        for (String name : c.containers()) {
            c.service(name).put("restart", policy);
        }
        return c;
    }

    /** Ključ najviše razine postoji (npr. {@code include}). */
    /** Ima li {@code networks:} na najvišoj razini mrežu {@code network}, po ključu (bez drugog imena) ili {@code name}. */
    public boolean declaresNetwork(String network) {
        if (!(root().get("networks") instanceof Map<?, ?> nets)) return false;
        return nets.entrySet().stream().anyMatch(e -> network.equals(
                e.getValue() instanceof Map<?, ?> n && n.get("name") != null ? n.get("name") : e.getKey()));
    }

    public boolean hasTopLevel(String key) {
        return root.containsKey(key);
    }

    public List<String> containers() {
        return new ArrayList<>(services().keySet());
    }

    public String image(String c) {
        Object v = service(c).get("image");
        return v == null ? null : v.toString();
    }

    public Map<String, String> labels(String c) {
        Map<String, String> out = new LinkedHashMap<>();
        Object v = service(c).get("labels");
        if (v instanceof Map<?, ?> m) {
            m.forEach((k, val) -> out.put(String.valueOf(k), val == null ? "" : String.valueOf(val)));
        } else if (v instanceof List<?> l) {
            for (Object o : l) {
                String s = String.valueOf(o);
                int eq = s.indexOf('=');
                out.put(eq < 0 ? s : s.substring(0, eq), eq < 0 ? "" : s.substring(eq + 1));
            }
        }
        return out;
    }

    public List<String> volumes(String c) {
        return stringList(service(c).get("volumes"));
    }

    public List<String> ports(String c) {
        return stringList(service(c).get("ports"));
    }

    /** {@code ports} zapisi kakvi jesu: tekst (kratka sintaksa) ili mapa (duga sintaksa). */
    public List<Object> rawPorts(String c) {
        Object v = service(c).get("ports");
        return v instanceof List<?> l ? new ArrayList<>(l) : v == null ? List.of() : List.of(v);
    }

    public List<String> networks(String c) {
        Object v = service(c).get("networks");
        if (v instanceof Map<?, ?> m) {
            return m.keySet().stream().map(String::valueOf).toList();
        }
        return stringList(v);
    }

    /** {@code command} kao riječi: popis ostaje popis, a tekst se dijeli po razmacima. */
    public List<String> command(String c) {
        Object v = service(c).get("command");
        if (v instanceof String s) {
            return s.isBlank() ? List.of() : List.of(s.strip().split("\\s+"));
        }
        return stringList(v);
    }

    public List<String> envFiles(String c) {
        return stringList(service(c).get("env_file"));
    }

    /** Polje kontejnera kakvo jest (tekst, popis, mapa) ili null ako ga nema. */
    public Object raw(String c, String key) {
        return service(c).get(key);
    }

    /** Polje kontejnera kao tekst (npr. {@code network_mode}; popis kao {@code [a, b]}) ili null ako ga nema. */
    public String field(String c, String key) {
        Object v = service(c).get(key);
        return v == null ? null : v.toString();
    }

    /**
     * Definicije najviše razine ({@code volumes}, {@code networks}, {@code configs}, {@code secrets}): ime →
     * postavke; definicija bez postavki (npr. {@code internal: {}} ili {@code internal:}) je prazna mapa.
     */
    public Map<String, Map<String, Object>> definitions(String section) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (root.get(section) instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                Map<String, Object> settings = new LinkedHashMap<>();
                if (v instanceof Map<?, ?> vm) {
                    vm.forEach((sk, sv) -> settings.put(String.valueOf(sk), sv));
                }
                out.put(String.valueOf(k), settings);
            });
        }
        return out;
    }

    public String restart(String c) {
        Object v = service(c).get("restart");
        return v == null ? null : v.toString();
    }

    public boolean hasLimits(String c) {
        Object limits = path(service(c), "deploy", "resources", "limits");
        return limits instanceof Map<?, ?> m && m.get("cpus") != null && m.get("memory") != null;
    }

    /**
     * {@code deploy.resources.limits.cpus} kao broj, a bez njega stari ključ {@code cpus} kontejnera; null ako ga nema
     * ili nije broj.
     */
    public java.math.BigDecimal cpusLimit(String c) {
        Object v = path(service(c), "deploy", "resources", "limits", "cpus");
        if (v == null) {
            v = service(c).get("cpus");
        }
        try {
            return v == null ? null : new java.math.BigDecimal(v.toString().strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * {@code deploy.resources.limits.memory} (bez njega stari {@code mem_limit}) u MiB; null ako se ne može pročitati.
     * Jedinice kao u dockeru (go-units RAMInBytes): broj bajtova ili {@code k}, {@code m}, {@code g}, {@code t} s
     * neobaveznim {@code i} i {@code b} ({@code 512m}, {@code 512MB}, {@code 512MiB}), sve binarne.
     */
    public Long memoryLimitMb(String c) {
        Object v = path(service(c), "deploy", "resources", "limits", "memory");
        if (v == null) {
            v = service(c).get("mem_limit");
        }
        if (v == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^(\\d+(?:\\.\\d+)?)\\s?([kmgt])?i?b?$")
                .matcher(v.toString().strip());
        if (!m.matches()) {
            return null;
        }
        double n = Double.parseDouble(m.group(1));
        String unit = m.group(2) == null ? "" : m.group(2).toLowerCase(java.util.Locale.ROOT);
        double mb = switch (unit) {
            case "k" -> n / 1024;
            case "m" -> n;
            case "g" -> n * 1024;
            case "t" -> n * 1024 * 1024;
            default -> n / (1024 * 1024);
        };
        return Math.round(mb);
    }

    Map<String, Object> root() {
        return root;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> services() {
        Object s = root.get("services");
        if (s instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException("Compose nema 'services'");
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> service(String c) {
        Object s = services().get(c);
        if (s instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException("Nepoznat kontejner: " + c);
    }

    private static Object path(Map<?, ?> m, String... keys) {
        Object cur = m;
        for (String k : keys) {
            if (!(cur instanceof Map<?, ?> mm)) {
                return null;
            }
            cur = mm.get(k);
        }
        return cur;
    }

    private static List<String> stringList(Object v) {
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> l) {
            return l.stream().map(String::valueOf).toList();
        }
        return List.of(String.valueOf(v));
    }
}
