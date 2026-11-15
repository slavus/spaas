package net.slavus.spaas.caddy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;

/**
 * L4 portovi na edgeu (Task 11b): svaki L4 zapis servisa ({@code app.yml l4:}) i L4 vanjska ruta postaje slušatelj
 * Caddyja ({@code layer4} u Caddyfileu), port objavljen u compose datoteci spaas Caddyja i dopušten u vatrozidu
 * edgea ({@code firewallAllow}).
 *
 * <p>Pravila: port 1–65535, nikad {@value #RESERVED_TEXT} ni sshd port edgea; UDP samo bez TLS-a; {@code terminate}
 * traži {@code sni} za koji Caddy ima certifikat (jedna oznaka ispod bazne domene ili domena HTTP rute). Isti
 * port i protokol dijele samo slušatelji s različitim {@code sni} ({@code passthrough} ili {@code terminate}); inače
 * je port jednog vlasnika. Sudar se odbija pri spremanju, a pri iscrtavanju (zapis gurnut mimo kontrolera) prednost
 * imaju servisi abecedno, pa rute abecedno; ostali se izostavljaju s razlogom.
 */
public final class L4Ports {

    /** Portovi koje L4 nikad ne smije zauzeti: SSH, HTTP(S) Caddyja, Caddy admin API, WireGuard. */
    public static final Set<Integer> RESERVED = Set.of(22, 80, 443, 2019, 51820);
    static final String RESERVED_TEXT = "22, 80, 443, 2019, 51820";
    /** Prefiks vlasnika L4 rute u {@code excluded} (kao {@code ChangeChecks.ROUTE_OWNER}). */
    static final String ROUTE = "route:";

    private L4Ports() {}

    /**
     * Slušatelj na edgeu. {@code owner}: {@code route:<ime>} ili {@code <servis>/<redni broj>}; {@code target}: cilj
     * za {@code proxy} ({@code tcp/<host>:<port>}).
     */
    public record Listener(String owner, int port, String protocol, String tls, String sni, String target) {

        /** {@code 636/tcp}, zapis u {@code firewallAllow}. */
        public String key() {
            return port + "/" + protocol;
        }

        /** {@code 636:636/tcp}, objava u compose datoteci Caddyja. */
        public String publish() {
            return port + ":" + port + "/" + protocol;
        }

        /** Usmjerava li se po SNI-ju (pa smije dijeliti port s drugim SNI-jem). */
        public boolean bySni() {
            return sni != null && !ExternalRoute.TLS_NONE.equals(tls);
        }

        /** Ime matchera u Caddyfileu: {@code l4_r_<ruta>} ili {@code l4_s_<servis>_<i>}. */
        public String matcher() {
            return owner.startsWith(ROUTE) ? "l4_r_" + owner.substring(ROUTE.length())
                    : "l4_s_" + owner.replace('/', '_');
        }
    }

    /** {@code tls} null znači {@code none}. */
    static String tlsOf(String tls) {
        return tls == null ? ExternalRoute.TLS_NONE : tls;
    }

    /**
     * Kršenja jednog L4 zapisa koja ne ovise o repou. {@code where} je kontejner ili null (polje {@code Violation}).
     */
    public static List<Violation> entryViolations(int port, String protocol, String tls, String sni, String where) {
        List<Violation> v = new ArrayList<>();
        if (port < 1 || port > 65535) {
            v.add(new Violation("L4_PORT_INVALID", where, "Port na gatewayu mora biti 1–65535: " + port));
        } else if (RESERVED.contains(port)) {
            v.add(new Violation("L4_PORT_RESERVED", where, "Port " + port + " je rezerviran (" + RESERVED_TEXT
                    + ": SSH, HTTP(S), Caddy admin, WireGuard)"));
        }
        if (!ExternalRoute.TCP.equals(protocol) && !ExternalRoute.UDP.equals(protocol)) {
            v.add(new Violation("L4_PROTOCOL_INVALID", where, "Protokol mora biti tcp ili udp: " + protocol));
            return v;
        }
        String t = tlsOf(tls);
        if (!t.equals(ExternalRoute.TLS_NONE) && !t.equals(ExternalRoute.TLS_TERMINATE)
                && !t.equals(ExternalRoute.TLS_PASSTHROUGH)) {
            v.add(new Violation("L4_TLS_INVALID", where, "TLS mora biti none, terminate ili passthrough: " + tls));
            return v;
        }
        if (ExternalRoute.UDP.equals(protocol) && !t.equals(ExternalRoute.TLS_NONE)) {
            v.add(new Violation("L4_TLS_UDP", where, "UDP ide samo bez TLS-a (tls: none)"));
            return v;
        }
        if (sni != null && !ComposeValidator.isValidDomain(sni)) {
            v.add(new Violation("L4_SNI_INVALID", where, "SNI nije ispravno ime hosta (mala slova, brojke, crtice i "
                    + "točke): " + sni));
        } else if (t.equals(ExternalRoute.TLS_TERMINATE) && sni == null) {
            v.add(new Violation("L4_SNI_REQUIRED", where, "Za terminate treba SNI (ime za koje Caddy drži certifikat)"));
        } else if (t.equals(ExternalRoute.TLS_NONE) && sni != null) {
            v.add(new Violation("L4_SNI_WITHOUT_TLS", where, "SNI vrijedi samo uz terminate ili passthrough"));
        }
        return v;
    }

    /** Kršenja koja ovise o edgeu: sshd port edgea. */
    public static List<Violation> edgeViolations(int port, NodeConfig edge) {
        int ssh = edge == null || edge.sshPort() == 0 ? 22 : edge.sshPort();
        if (port == ssh && !RESERVED.contains(port)) {
            return List.of(new Violation("L4_PORT_RESERVED", null, "Port " + port + " je SSH port gatewaya"));
        }
        return List.of();
    }

    /**
     * Razlog zašto Caddy nema certifikat za {@code sni} ({@code terminate}) ili null: certifikat imaju jedna oznaka
     * ispod bazne domene (wildcard) i domene HTTP ruta servisa i vanjskih ruta.
     */
    public static String certificateProblem(String sni, ClusterConfig c, List<ServiceSpec> services,
            List<ExternalRoute> routes) {
        if (sni == null) return "nema SNI-ja";
        String d = sni.toLowerCase(Locale.ROOT);
        if (ComposeValidator.isWildcardDomain(d, c)) return null;
        // samo vlasnici koji stvarno dobivaju HTTP stranicu (pa Caddy drži certifikat)
        boolean http = services.stream().anyMatch(s -> s.isRouted() && s.expose() != null
                        && d.equalsIgnoreCase(String.valueOf(s.domain())))
                || routes.stream().anyMatch(r -> !r.isL4() && r.violations().isEmpty()
                        && d.equalsIgnoreCase(String.valueOf(r.domain())));
        return http ? null : "Caddy nema certifikat za " + sni + ": za terminate SNI mora biti pod *."
                + c.baseDomain() + " ili domena HTTP rute servisa ili vanjske rute";
    }

    /** Sudar dvaju slušatelja (isti port i protokol, a ne dijele ga po različitom SNI-ju) ili null. */
    public static String clash(Listener a, Listener b) {
        if (a.port() != b.port() || !a.protocol().equals(b.protocol())) return null;
        if (a.bySni() && b.bySni() && !a.sni().equalsIgnoreCase(b.sni())) return null;
        String who = b.owner().startsWith(ROUTE) ? "vanjska ruta " + b.owner().substring(ROUTE.length())
                : "servis " + b.owner().substring(0, b.owner().indexOf('/'));
        return a.bySni() && b.bySni()
                ? "port " + a.key() + " sa SNI " + a.sni() + " već koristi " + who
                : "port " + a.key() + " već koristi " + who + " (isti port dijele samo rute s različitim SNI-jem)";
    }

    /**
     * Slušatelji koji ulaze u Caddyfile, po portu pa protokolu pa vlasniku. {@code services} su servisi koji ulaze u
     * Caddyfile (ispravni); neispravni ili sudareni zapisi idu u {@code excluded}: {@code route:<ime>} ili ime
     * servisa → razlog.
     */
    public static List<Listener> listeners(ClusterConfig c, List<ServiceSpec> services, List<ExternalRoute> routes,
            Map<String, NodeConfig> nodes, Map<String, String> excluded) {
        return listeners(c, services, routes, nodes, excluded, Map.of());
    }

    /**
     * Kao {@link #listeners(ClusterConfig, List, List, Map, Map)}; ključevi iz {@code blocked} ({@code 636/tcp} →
     * razlog, {@link #blocked}) se ne iscrtavaju.
     */
    public static List<Listener> listeners(ClusterConfig c, List<ServiceSpec> services, List<ExternalRoute> routes,
            Map<String, NodeConfig> nodes, Map<String, String> excluded, Map<String, String> blocked) {
        NodeConfig edge = nodes.get(c.edgeNode());
        List<Listener> out = new ArrayList<>();
        for (ServiceSpec s : services.stream().sorted(Comparator.comparing(ServiceSpec::name)).toList()) {
            List<ServiceSpec.L4> entries = s.l4Entries();
            for (int i = 0; i < entries.size(); i++) {
                ServiceSpec.L4 e = entries.get(i);
                String reason = serviceProblem(s, e, c, nodes, services, routes);
                Listener l = reason == null ? new Listener(s.name() + "/" + i, e.port(), e.protocol(), tlsOf(e.tls()),
                        lower(e.sni()), e.protocol() + "/" + target(s, e, c, nodes.get(s.node()))) : null;
                add(out, l, s.name(), reason, edge, excluded, blocked);
            }
        }
        for (ExternalRoute r : routes.stream().filter(ExternalRoute::isL4)
                .sorted(Comparator.comparing(ExternalRoute::name)).toList()) {
            String reason = routeProblem(r, c, services, routes);
            Listener l = null;
            if (reason == null) {
                ExternalRoute.Upstream u = r.parsed();
                l = new Listener(ROUTE + r.name(), r.listen(), r.kind(), tlsOf(r.tls()), lower(r.sni()),
                        u.l4Target(r.resolved()));
            }
            add(out, l, ROUTE + r.name(), reason, edge, excluded, blocked);
        }
        out.sort(Comparator.comparingInt(Listener::port).thenComparing(Listener::protocol)
                .thenComparing(Listener::owner));
        return out;
    }

    private static void add(List<Listener> out, Listener l, String key, String reason, NodeConfig edge,
            Map<String, String> excluded, Map<String, String> blocked) {
        if (reason == null) {
            List<Violation> e = edgeViolations(l.port(), edge);
            if (!e.isEmpty()) reason = e.get(0).message();
        }
        if (reason == null && blocked.containsKey(l.key())) {
            reason = "port " + l.key() + ": " + blocked.get(l.key());
        }
        if (reason == null) {
            for (Listener o : out) {
                reason = clash(l, o);
                if (reason != null) break;
            }
        }
        if (reason != null) {
            excluded.merge(key, reason, (a, b) -> a + "; " + b);
            return;
        }
        out.add(l);
    }

    private static String serviceProblem(ServiceSpec s, ServiceSpec.L4 e, ClusterConfig c,
            Map<String, NodeConfig> nodes, List<ServiceSpec> services, List<ExternalRoute> routes) {
        List<Violation> v = entryViolations(e.port(), e.protocol(), e.tls(), e.sni(), e.container());
        if (!v.isEmpty()) return v.get(0).message();
        if (!ServiceName.isValid(s.name()) || !ComposeValidator.isValidContainerName(e.container())) {
            return "neispravno ime kontejnera: " + e.container();
        }
        if (e.containerPort() < 1 || e.containerPort() > 65535) {
            return "port kontejnera mora biti 1–65535: " + e.containerPort();
        }
        NodeConfig node = nodes.get(s.node());
        if (node == null) return "node ne postoji: " + s.node();
        if (ComposeValidator.isRemote(c, node) && (node.wgIp() == null || e.hostPort() == null)) {
            return "L4 port " + e.port() + " servisa na nodeu " + node.name()
                    + " treba wg IP noda i hostPort u app.yml";
        }
        if (ExternalRoute.TLS_TERMINATE.equals(e.tls())) return certificateProblem(e.sni(), c, services, routes);
        return null;
    }

    private static String routeProblem(ExternalRoute r, ClusterConfig c, List<ServiceSpec> services,
            List<ExternalRoute> routes) {
        List<Violation> v = r.violations();
        if (!v.isEmpty()) return String.join("; ", v.stream().map(Violation::message).toList());
        if (ExternalRoute.TLS_TERMINATE.equals(r.tls())) return certificateProblem(r.sni(), c, services, routes);
        return null;
    }

    /** Upstream servisa kao za HTTP ({@link Upstreams}): kontejner preko mreže edge ili wg IP i host port. */
    private static String target(ServiceSpec s, ServiceSpec.L4 e, ClusterConfig c, NodeConfig node) {
        if (!ComposeValidator.isRemote(c, node)) {
            return s.name() + "-" + e.container() + "-1:" + e.containerPort();
        }
        return node.wgIp() + ":" + e.hostPort();
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    /**
     * L4 ključevi koji se ne smiju iscrtati: portovi s kojima ručni dio Caddyfilea ({@code existing}) ima vlastite
     * stranice ({@code :8080}, {@code a.hr:8443}) i portovi koje Docker na edgeu nije mogao objaviti
     * ({@link EdgeCaddyState#unbindable}).
     */
    public static Map<String, String> blocked(byte[] existingCaddyfile) {
        Map<String, String> out = new java.util.TreeMap<>();
        for (int p : CaddyfileRenderer.manualPorts(existingCaddyfile)) {
            out.put(p + "/tcp", "ručni dio Caddyfilea ima stranicu na tom portu");
        }
        EdgeCaddyState.unbindable().forEach((k, r) -> out.putIfAbsent(k, "Docker ga na gatewayu nije mogao objaviti ("
                + r + ")"));
        return out;
    }

    /** Objave u compose datoteci Caddyja ({@code 636:636/tcp}), bez ponavljanja, redom slušatelja. */
    public static List<String> publishes(List<Listener> listeners) {
        return List.copyOf(new LinkedHashSet<>(listeners.stream().map(Listener::publish).toList()));
    }

    /** Ključevi za vatrozid ({@code 636/tcp}), bez ponavljanja, redom slušatelja. */
    public static Set<String> keys(List<Listener> listeners) {
        return new LinkedHashSet<>(listeners.stream().map(Listener::key).toList());
    }

    /**
     * Novi {@code firewallAllow} edgea: ključevi koji su bili L4 ({@code before}) a više nisu se miču, novi L4 ključevi
     * se dodaju na kraj, ostali zapisi (portovi postojećih servisa iz revizije) ostaju. Null kad ništa ne ostaje.
     */
    public static List<String> firewallAllow(List<String> current, Set<String> before, Set<String> after) {
        List<String> out = new ArrayList<>();
        for (String a : current == null ? List.<String>of() : current) {
            if (!before.contains(a) || after.contains(a)) out.add(a);
        }
        for (String a : after) {
            if (!out.contains(a)) out.add(a);
        }
        return out.isEmpty() ? null : List.copyOf(out);
    }
}
