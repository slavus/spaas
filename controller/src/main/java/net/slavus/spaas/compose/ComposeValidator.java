package net.slavus.spaas.compose;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/** Provjerava pravila iz spec 7. */
public final class ComposeValidator {

    private static final String DATA_PREFIX = "./_data/";
    /** RFC 1123: oznake 1–63 znaka (mala slova, brojke, crtica ne na rubu), vršna domena slovima; bez zamjenskog *. */
    private static final Pattern HOSTNAME =
            Pattern.compile("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");
    private static final Pattern CONTAINER = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$");

    private ComposeValidator() {}

    /** Domena koja smije ući u Caddyfile: mala slova, brojke, crtice, bez razmaka i posebnih znakova. */
    public static boolean isValidDomain(String domain) {
        return domain != null && domain.length() <= 253 && HOSTNAME.matcher(domain).matches();
    }

    /**
     * Upozorenja koja ne blokiraju spremanje: domena izvan {@code *.<bazna domena>} (vlastita domena) dobiva vlastiti
     * blok u Caddyfileu i certifikat preko HTTP-01/TLS-ALPN, pa njezin DNS mora pokazivati na edge node.
     */
    public static List<Violation> warnings(ServiceSpec spec, ClusterConfig c) {
        String domain = spec.domain();
        if (domain == null || !isValidDomain(domain) || domain.endsWith("." + c.baseDomain())) {
            return List.of();
        }
        return List.of(new Violation("DOMAIN_OUTSIDE_BASE", null, "Domena " + domain + " nije pod *."
                + c.baseDomain() + ": Caddy za nju traži vlastiti certifikat (HTTP-01/TLS-ALPN), pa DNS za " + domain
                + " mora pokazivati na gateway (" + c.edgeNode() + "). Dok ne pokazuje, certifikat neće biti izdan."));
    }

    /** Domena s rutom u wildcard bloku {@code *.<bazna>}: točno jedna oznaka ispod bazne domene. */
    public static boolean isWildcardDomain(String domain, ClusterConfig c) {
        String suffix = "." + c.baseDomain();
        return domain != null && domain.endsWith(suffix)
                && domain.length() > suffix.length()
                && domain.substring(0, domain.length() - suffix.length()).indexOf('.') < 0;
    }

    /** Ime kontejnera koje smije ući u Caddyfile (upstream). */
    public static boolean isValidContainerName(String name) {
        return name != null && CONTAINER.matcher(name).matches();
    }

    /** True ako izvorni dio bind mounta ({@code izvor:cilj}) ima segment {@code ..}. */
    /**
     * Jedina dopuštena putanja hosta: vremenska zona samo za čitanje ({@code /etc/localtime} ili
     * {@code /etc/timezone}, {@code <izvor>:<odredište>:ro}).
     */
    public static boolean isAllowedHostBind(String volume) {
        return volume.matches("^/etc/(localtime|timezone):/[^:]+:ro$");
    }

    public static boolean hasDotDot(String volume) {
        int colon = volume.indexOf(':');
        String source = colon < 0 ? volume : volume.substring(0, colon);
        for (String seg : source.split("/")) {
            if (seg.equals("..")) {
                return true;
            }
        }
        return false;
    }

    public static List<Violation> validate(ComposeFile f, ServiceSpec spec, ClusterConfig c, NodeConfig node) {
        List<Violation> out = new ArrayList<>();
        if (f.root().containsKey("include")) {
            out.add(new Violation("COMPOSE_INCLUDE", null,
                    "include nije dopušten: servis mora biti potpuno opisan u svom compose.yml"));
        }
        if (hasMergeKey(f.root())) {
            // Jackson ne primjenjuje '<<', a docker compose da: provjera bi gledala drugi compose od pokrenutog
            out.add(new Violation("COMPOSE_MERGE_KEY", null, "YAML ključ za spajanje '<<' nije dopušten"));
        }
        String gw = c.gatewayNetworkName();
        if (f.root().get("networks") instanceof Map<?, ?> nets && nets.containsKey(gw)
                && !(nets.get(gw) instanceof Map<?, ?> edge && isTrue(edge.get("external")))) {
            out.add(new Violation("EDGE_NOT_EXTERNAL", null,
                    "Mreža " + gw + " mora biti vanjska (external: true), inače compose stvara vlastitu mrežu"));
        }
        String exposed = spec.expose() == null ? null : spec.expose().container();
        boolean isEdge = node.name().equals(c.edgeNode());
        boolean remote = isRemote(c, node);
        boolean remoteSwarm = isRemoteSwarm(c, node);
        String overlay = c.swarmSettings().overlay();
        java.util.Set<String> l4Containers = new java.util.HashSet<>();
        spec.l4Entries().forEach(l -> l4Containers.add(l.container()));
        out.addAll(l4Violations(f, spec, c, node));
        if (c.externalCaddy()) {
            if (!spec.l4Entries().isEmpty()) out.add(net.slavus.spaas.change.ChangeChecks.externalUnsupported("L4 rute"));
            if (!net.slavus.spaas.tls.TlsRequests.parse(f).isEmpty()) {
                out.add(net.slavus.spaas.change.ChangeChecks.externalUnsupported("Isporuka certifikata ("
                        + net.slavus.spaas.tls.TlsRequests.NAME + ")"));
            }
        }
        out.addAll(net.slavus.spaas.tls.TlsRequests.check(f, spec,
                c.dnsProvider() != null && !c.dnsProvider().isBlank()));

        for (String name : f.containers()) {
            boolean isExposed = name.equals(exposed);
            boolean isL4 = l4Containers.contains(name);

            if (f.service(name).containsKey("extends")) {
                out.add(new Violation("COMPOSE_EXTENDS", name,
                        "extends nije dopušten: servis mora biti potpuno opisan u svom compose.yml"));
            }

            if (f.service(name).containsKey("container_name")) {
                out.add(new Violation("CONTAINER_NAME_FORBIDDEN", name,
                        "container_name nije dopušten: ime kontejnera određuje compose (sudar među servisima)"));
            }
            if (replicas(f.service(name)) > 1) {
                out.add(new Violation("REPLICAS_FORBIDDEN", name,
                        "deploy.replicas veći od 1 nije dopušten"));
            }

            for (String v : f.volumes(name)) {
                if (v.startsWith(DATA_PREFIX) && hasDotDot(v)) {
                    out.add(new Violation("VOLUME_TRAVERSAL", name,
                            "Volumen ne smije sadržavati '..' (izlazak iz ./_data/): " + v));
                } else if ((!v.startsWith(DATA_PREFIX) || !v.contains(":")) && !isAllowedHostBind(v)) {
                    out.add(new Violation("VOLUME_NOT_UNDER_DATA", name,
                            "Volumen mora biti bind mount pod ./_data/: " + v));
                }
            }

            for (String p : f.ports(name)) {
                if (!(isExposed && (isAllowedWgPort(p, spec, c, node, isEdge) || isOriginalPort(p, spec)))
                        && !(remote && l4Publishes(spec, node, name).contains(p))) {
                    out.add(new Violation("PUBLIC_PORT", name, "Objavljeni port nije dopušten: " + p));
                }
            }

            List<String> nets = f.networks(name);
            if (!nets.contains("internal")) {
                out.add(new Violation("MISSING_INTERNAL_NETWORK", name, "Kontejner nije na mreži internal"));
            }
            boolean overlayWanted = remoteSwarm && isExposed && spec.domain() != null && !converting(spec);
            if (nets.contains(overlay) && !overlayWanted) {
                // overlay je zajednička mreža (Caddy po imenu kontejnera): samo izloženi kontejner ne-edge noda u Swarmu
                out.add(new Violation("OVERLAY_NOT_ALLOWED", name, "Mreža " + overlay + " je samo za izloženi kontejner"
                        + " servisa s domenom na radnom serveru u Swarm načinu"));
            }
            if (remote) {
                // spec 8: na ne-edge nodeu Caddy dolazi preko wg0 (WireGuard) ili overlaya (Swarm), a mreža edge
                // tamo ne postoji
                if (nets.stream().anyMatch(n -> n.equals(gw) || ClusterConfig.GATEWAY_NETWORKS.contains(n))) {
                    out.add(new Violation("EDGE_NETWORK_ON_REMOTE_NODE", name,
                            "Mreža " + gw + " postoji samo na gatewayu (" + c.edgeNode() + "); na nodeu " + node.name()
                                    + " izloženi kontejner objavljuje port na wg IP-u"));
                }
                if (overlayWanted && !nets.contains(overlay)) {
                    out.add(new Violation("EXPOSED_NOT_ON_OVERLAY", name, "Izloženi kontejner mora biti na mreži "
                            + overlay + " da bi ga Caddy na gatewayu dosegao u Swarm načinu"));
                }
                if (isExposed && spec.domain() != null && !overlayWanted) {
                    if (node.wgIp() == null || spec.hostPort() == null) {
                        out.add(new Violation("EXPOSED_NOT_PUBLISHED_ON_WG", name, "Servis s domenom na nodeu "
                                + node.name() + " treba wg IP noda i hostPort u app.yml"));
                    } else if (!f.ports(name).contains(wgPublish(spec, node))) {
                        out.add(new Violation("EXPOSED_NOT_PUBLISHED_ON_WG", name, "Izloženi kontejner mora objaviti "
                                + wgPublish(spec, node) + " da bi ga Caddy na gatewayu dosegao"));
                    }
                }
            } else {
                if (!isExposed && !isL4 && nets.contains(gw)) {
                    out.add(new Violation("EDGE_ON_NON_EXPOSED", name,
                            "Samo izloženi kontejner i kontejneri L4 ruta smiju biti na mreži " + gw));
                }
                if (isL4 && !nets.contains(gw)) {
                    out.add(new Violation("L4_NOT_ON_EDGE", name, "Kontejner L4 rute nije na mreži " + gw));
                }
                if (isExposed && spec.domain() != null && !nets.contains(gw)) {
                    out.add(new Violation("EXPOSED_NOT_ON_EDGE", name, "Izloženi kontejner nije na mreži " + gw));
                }
            }

            if (!f.envFiles(name).contains(".env")) {
                out.add(new Violation("MISSING_ENV_FILE", name, "Nedostaje env_file: .env"));
            }
            if (!f.hasLimits(name)) {
                out.add(new Violation("MISSING_LIMITS", name,
                        "Nedostaju deploy.resources.limits (cpus i memory)"));
            }

            Map<String, String> labels = f.labels(name);
            String backup = labels.get("spaas.backup");
            if (backup == null || !BackupKind.isValidLabel(backup)) {
                out.add(new Violation("MISSING_BACKUP_LABEL", name,
                        "Nedostaje ispravna labela spaas.backup"));
            } else if (backup.equals(BackupKind.SQLITE.label())
                    && (labels.get("spaas.backup.sqlite") == null
                            || labels.get("spaas.backup.sqlite").isBlank())) {
                out.add(new Violation("MISSING_SQLITE_PATH", name,
                        "Za sqlite nedostaje labela spaas.backup.sqlite"));
            }

            if (!"unless-stopped".equals(f.restart(name))) {
                out.add(new Violation("RESTART_POLICY", name, "restart mora biti unless-stopped"));
            }
        }

        String domain = spec.domain();
        if (domain != null) {
            if (!isValidDomain(domain)) {
                out.add(new Violation("DOMAIN_INVALID", null,
                        "Domena nije ispravno ime hosta (mala slova, brojke, crtice i točke): " + domain));
            } else if (domain.equals("spaas." + c.baseDomain())) {
                out.add(new Violation("DOMAIN_RESERVED", null, "Domena " + domain + " rezervirana je za kontroler"));
            }
        }
        if (spec.expose() != null) {
            if (!isValidContainerName(exposed) || !f.containers().contains(exposed)) {
                out.add(new Violation("EXPOSE_CONTAINER_MISSING", null,
                        "Izloženi kontejner ne postoji u compose.yml: " + exposed));
            }
            int port = spec.expose().port();
            if (port < 1 || port > 65535) {
                out.add(new Violation("EXPOSE_PORT_INVALID", null, "Port mora biti između 1 i 65535: " + port));
            }
        }
        return out;
    }

    private static final java.util.regex.Pattern CONTAINER_DNS = java.util.regex.Pattern.compile(
            "^[a-z0-9-]+-[^-]+-\\d+$");
    private static final java.util.Set<String> RESERVED_KEYS = java.util.Set.of("caddy", "spaas",
            "spaas-controller-1", "controller");

    /** Ključ servisa koji bi kao DNS alias na dijeljenoj mreži preuzeo ime drugog kontejnera. */
    static boolean reservedServiceKey(String key) {
        String k = key.toLowerCase(java.util.Locale.ROOT);
        return RESERVED_KEYS.contains(k) || CONTAINER_DNS.matcher(k).matches();
    }

    /** Mreže na kojima ime kontejnera određuje kamo ide Caddy: tu nitko ne smije preuzeti tuđe ime. */
    static final java.util.Set<String> SHARED_NETWORKS = ClusterConfig.GATEWAY_NETWORKS;

    /** {@link #SHARED_NETWORKS} i overlay klastera ({@code swarm.overlay}): Caddy i na njemu ide po imenu kontejnera. */
    static java.util.Set<String> sharedNetworks(ClusterConfig c) {
        java.util.Set<String> all = new java.util.HashSet<>(SHARED_NETWORKS);
        all.add(c.gatewayNetworkName());
        all.add(c.swarmSettings().overlay());
        return all;
    }

    /**
     * Identitet na mreži {@code edge}: Docker DNS bi drugo ime usmjerio na kontejner koji ga preuzme ({@code aliases},
     * {@code hostname}, {@code links} ili ključ servisa oblika imena drugog kontejnera), pa bi Caddy (i kontroler, čiji
     * je upstream {@code spaas-controller-1}) slali promet napadaču.
     */
    public static List<Violation> networkIdentity(ComposeFile f, ServiceSpec spec, ClusterConfig c, NodeConfig node) {
        List<Violation> out = new ArrayList<>();
        for (String name : f.containers()) {
            Map<String, Object> svc = f.service(name);
            List<String> nets = f.networks(name);
            java.util.Set<String> sharedNets = sharedNetworks(c);
            boolean shared = nets.stream().anyMatch(sharedNets::contains);
            if (svc.get("networks") instanceof Map<?, ?> m) {
                for (String net : sharedNets) {
                    if (m.get(net) instanceof Map<?, ?> cfg && cfg.containsKey("aliases")) {
                        out.add(new Violation("NETWORK_ALIAS_FORBIDDEN", name, "aliases na mreži " + net
                                + " nisu dopušteni: kontejner bi preuzeo ime drugog servisa"));
                    }
                }
            }
            if (shared && reservedServiceKey(name)) {
                // ključ servisa je DNS alias kontejnera na svakoj njegovoj mreži: ime oblika <servis>-<kontejner>-<n>
                // (kontroler, Caddy, upstreami drugih servisa) preuzelo bi tuđi promet
                out.add(new Violation("SERVICE_KEY_RESERVED", name, "Ime kontejnera " + name + " na mreži gatewaya nije"
                        + " dopušteno: oblik <servis>-<kontejner>-<broj>, caddy i spaas su imena drugih kontejnera"));
            }
            if (shared) {
                for (String key : List.of("hostname", "domainname", "links", "external_links")) {
                    if (svc.containsKey(key)) {
                        out.add(new Violation("NETWORK_IDENTITY_FORBIDDEN", name, key + " nije dopušten na kontejneru"
                                + " na mreži gatewaya"));
                    }
                }
            }
        }
        return out;
    }

    /** Objava L4 zapisa na wg IP-u noda: {@code <wgIp>:<hostPort>:<containerPort>} (UDP sa {@code /udp}). */
    public static String l4WgPublish(NodeConfig node, ServiceSpec.L4 l) {
        return node.wgIp() + ":" + l.hostPort() + ":" + l.containerPort() + ("udp".equals(l.protocol()) ? "/udp" : "");
    }

    private static List<String> l4Publishes(ServiceSpec spec, NodeConfig node, String container) {
        if (node.wgIp() == null) return List.of();
        return spec.l4Entries().stream().filter(l -> container.equals(l.container()) && l.hostPort() != null)
                .map(l -> l4WgPublish(node, l)).toList();
    }

    /**
     * L4 zapisi servisa: polja ({@code L4Ports.entryViolations}), kontejner u composeu, port kontejnera, jedinstven
     * port i protokol unutar servisa, a na ne-edge nodeu host port i objava na wg IP-u.
     */
    private static List<Violation> l4Violations(ComposeFile f, ServiceSpec spec, ClusterConfig c, NodeConfig node) {
        List<Violation> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (ServiceSpec.L4 l : spec.l4Entries()) {
            out.addAll(net.slavus.spaas.caddy.L4Ports.entryViolations(l.port(), l.protocol(), l.tls(), l.sni(),
                    l.container()));
            if (!isValidContainerName(l.container()) || !f.containers().contains(l.container())) {
                out.add(new Violation("L4_CONTAINER_MISSING", null, "Kontejner L4 rute ne postoji u compose.yml: "
                        + l.container()));
                continue;
            }
            if (l.containerPort() < 1 || l.containerPort() > 65535) {
                out.add(new Violation("L4_PORT_INVALID", l.container(), "Port kontejnera mora biti 1–65535: "
                        + l.containerPort()));
            }
            if (!seen.add(l.port() + "/" + l.protocol())) {
                out.add(new Violation("L4_PORT_TAKEN", l.container(), "Port " + l.port() + "/" + l.protocol()
                        + " je u servisu naveden više puta"));
            }
            if (isRemote(c, node)) {
                if (node.wgIp() == null || l.hostPort() == null) {
                    out.add(new Violation("L4_NOT_PUBLISHED_ON_WG", l.container(), "L4 ruta na nodeu " + node.name()
                            + " treba wg IP noda i hostPort u app.yml"));
                } else if (!f.ports(l.container()).contains(l4WgPublish(node, l))) {
                    out.add(new Violation("L4_NOT_PUBLISHED_ON_WG", l.container(), "Kontejner mora objaviti "
                            + l4WgPublish(node, l) + " da bi ga Caddy na gatewayu dosegao"));
                }
            }
        }
        return out;
    }

    private static boolean isTrue(Object v) {
        return v instanceof Boolean b ? b : v != null && "true".equalsIgnoreCase(v.toString());
    }

    private static long replicas(Map<String, Object> service) {
        if (service.get("deploy") instanceof Map<?, ?> d && d.get("replicas") != null) {
            try {
                return Long.parseLong(d.get("replicas").toString().trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    private static boolean hasMergeKey(Object node) {
        if (node instanceof Map<?, ?> m) {
            if (m.containsKey("<<")) {
                return true;
            }
            return m.values().stream().anyMatch(ComposeValidator::hasMergeKey);
        }
        if (node instanceof List<?> l) {
            return l.stream().anyMatch(ComposeValidator::hasMergeKey);
        }
        return false;
    }

    /** Tijekom usklađivanja ({@code converting}) izloženi kontejner smije zadržati točno izvorne portove. */
    private static boolean isOriginalPort(String entry, ServiceSpec spec) {
        ServiceSpec.Adoption a = spec.adoption();
        return a != null && a.state() == ServiceSpec.Adoption.State.CONVERTING && a.originalPorts() != null
                && a.originalPorts().contains(entry);
    }

    /**
     * Objava {@code <wgIp>:<hostPort>:<port>} izloženog kontejnera na ne-edge nodeu: u WireGuard načinu obavezna, a u
     * Swarm načinu dopuštena (ostaje zbog dvostrukog upstreama i povratka na WireGuard), uvijek s točno tim
     * {@code hostPort}.
     */
    private static boolean isAllowedWgPort(String entry, ServiceSpec spec, ClusterConfig c, NodeConfig node,
            boolean isEdge) {
        return !isEdge
                && node.wgIp() != null
                && spec.hostPort() != null
                && entry.equals(wgPublish(spec, node));
    }

    private static String wgPublish(ServiceSpec spec, NodeConfig node) {
        return node.wgIp() + ":" + spec.hostPort() + ":" + spec.expose().port();
    }

    /**
     * Ne-edge node (spec 8), u oba načina mreže: izloženi kontejner nije na mreži {@code edge} (ona postoji samo na
     * edgeu), objavljuje {@code <wgIp>:<hostPort>:<port>} (u Swarm načinu uz overlay), a L4 objave su uvijek na wg IP-u.
     */
    public static boolean isRemote(ClusterConfig c, NodeConfig node) {
        return !node.name().equals(c.edgeNode());
    }

    /** Ne-edge node u WireGuard načinu: Caddy dolazi samo preko objave na wg IP-u. */
    public static boolean isRemoteWg(ClusterConfig c, NodeConfig node) {
        return c.network() == ClusterConfig.Network.WIREGUARD && isRemote(c, node);
    }

    /**
     * Ne-edge node u Swarm načinu: izloženi kontejner servisa s domenom je na overlayu ({@code swarm.overlay}), a
     * objava na wg IP-u ostaje dopuštena.
     */
    public static boolean isRemoteSwarm(ClusterConfig c, NodeConfig node) {
        return c.network() == ClusterConfig.Network.SWARM && isRemote(c, node);
    }

    /** Servis u usklađivanju zadržava oblik WireGuarda i u Swarm načinu (prepisivanje mreže ga ne dira). */
    private static boolean converting(ServiceSpec spec) {
        return spec.adoption() != null && spec.adoption().state() == ServiceSpec.Adoption.State.CONVERTING;
    }
}
