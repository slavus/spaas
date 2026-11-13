package net.slavus.spaas.caddy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Rute servisa čije stanje commita premještanja nije poznato ({@code change.ServiceMove}, čuvar
 * {@code MoveRuns.GUARD_REASON}): dok čuvar postoji, Caddy mora slati promet na izvor, iako git (commit premještanja
 * koji je možda stigao na remote) servis drži na cilju. Jedno mjesto za sve pisce Caddyfilea na edgeu:
 * <ul>
 *   <li>{@link CaddyfileRenderer#render} iscrtava servis iz prikvačenog speca (smještaj prije premještanja), pa
 *       promjene drugih servisa i ruta i dalje prolaze;</li>
 *   <li>{@link CaddyApplier#apply} odbija Caddyfile (i doslovne bajtove iz gita) u kojem ruta servisa ne ide na
 *       prikvačeni upstream; bez poznatog speca odbija svaki Caddyfile s rutom tog servisa.</li>
 * </ul>
 * Stanje je u memoriji kontrolera; nakon restarta ga obnavlja {@code MoveReconciler.guardUnknown} iz trajnog zapisa.
 */
public final class MovePins {

    /**
     * Prikvačena ruta: {@code spec} smještaja prije premještanja (null kad nije poznat), {@code upstream} HTTP rute
     * (null kad servis nema HTTP rutu ili spec nije poznat) i L4 slušatelji ({@code tcp/:636} → cilj {@code proxy}).
     * {@code known}: spec je poznat (bez njega se odbija svaki Caddyfile s rutom servisa).
     */
    public record Pin(String service, String domain, ServiceSpec spec, String upstream, List<L4Pin> l4) {
        public Pin {
            l4 = l4 == null ? List.of() : List.copyOf(l4);
        }

        public Pin(String service, String domain, ServiceSpec spec, String upstream) {
            this(service, domain, spec, upstream, List.of());
        }

        public boolean known() {
            return spec != null;
        }
    }

    /** L4 slušatelj prikvačenog servisa: adresa poslužitelja u {@code layer4} i cilj {@code proxy}. */
    public record L4Pin(String address, String target) {}

    private static final Map<String, Pin> PINS = new ConcurrentHashMap<>();
    private static final ThreadLocal<java.util.Set<String>> OWNED = ThreadLocal.withInitial(java.util.HashSet::new);

    private MovePins() {}

    public static void pin(Pin p) {
        PINS.put(p.service(), p);
    }

    public static void unpin(String service) {
        PINS.remove(service);
    }

    public static boolean pinned(String service) {
        return PINS.containsKey(service);
    }

    public static java.util.Optional<Pin> get(String service) {
        return java.util.Optional.ofNullable(PINS.get(service));
    }

    /**
     * Pin za servis iz speca prije premještanja ({@code original}); null spec daje pin koji odbija svaki Caddyfile s
     * rutom servisa. Upstream i L4 slušatelji se računaju kao u {@link CaddyfileRenderer}.
     */
    public static Pin of(String service, String domain, ServiceSpec original, net.slavus.spaas.repo.ClusterConfig c,
            Map<String, net.slavus.spaas.repo.NodeConfig> nodes) {
        if (original == null) return new Pin(service, domain, null, null);
        String upstream = null;
        net.slavus.spaas.repo.NodeConfig node = nodes.get(original.node());
        if (original.expose() != null && node != null) {
            try {
                upstream = Upstreams.text(original, c, node);
            } catch (RuntimeException e) {
                upstream = null;
            }
        }
        List<L4Pin> l4 = new ArrayList<>();
        try {
            for (L4Ports.Listener l : L4Ports.listeners(c, List.of(original), List.of(), nodes,
                    new java.util.HashMap<>())) {
                l4.add(new L4Pin(l.protocol() + "/:" + l.port(), l.target()));
            }
        } catch (RuntimeException e) {
            // bez L4 slušatelja
        }
        return new Pin(service, original.domain() != null ? original.domain() : domain, original, upstream, l4);
    }

    /**
     * {@code body} radi kao posao koji razrješava premještanje: za njega prikvačenje ne vrijedi (commit povratka
     * iscrtava i primjenjuje stvarni novi smještaj na izvoru, npr. novi host port).
     */
    public static <T> T asOwner(String service, java.util.function.Supplier<T> body) {
        boolean added = OWNED.get().add(service);
        try {
            return body.get();
        } finally {
            if (added) OWNED.get().remove(service);
        }
    }

    /** Za testove. */
    public static void clear() {
        PINS.clear();
    }

    /** Servisi s prikvačenim specom zamijenjeni njime (ostali nepromijenjeni). */
    static List<ServiceSpec> apply(List<ServiceSpec> services) {
        if (PINS.isEmpty()) return services;
        List<ServiceSpec> out = new ArrayList<>(services.size());
        for (ServiceSpec s : services) {
            Pin p = OWNED.get().contains(s.name()) ? null : PINS.get(s.name());
            out.add(p != null && p.known() ? p.spec() : s);
        }
        return out;
    }

    /** Null kad je Caddyfile u redu, inače razlog zašto se ne smije primijeniti. */
    static String check(byte[] caddyfile) {
        if (PINS.isEmpty() || caddyfile == null) return null;
        String text = new String(caddyfile, StandardCharsets.UTF_8);
        for (Pin p : PINS.values()) {
            if (OWNED.get().contains(p.service())) continue;
            String upstream = upstreamOf(text, p.service(), p.domain());
            // servis bez rute u Caddyfileu: promet ne ide na cilj
            if (upstream != null && (!p.known() || !upstream.equals(p.upstream()))) {
                return "Caddyfile čeka razrješenje premještanja servisa " + p.service() + ": ruta bi išla na "
                        + upstream + (p.upstream() == null ? "" : " umjesto na " + p.upstream()) + " (stanje commita"
                        + " premještanja nije poznato; primjena se ponavlja automatski)";
            }
            for (L4Pin l : p.l4()) {
                List<String> proxies = l4Proxies(text, l.address());
                if (proxies != null && !proxies.contains(l.target())) {
                    return "Caddyfile čeka razrješenje premještanja servisa " + p.service() + ": L4 slušatelj "
                            + l.address() + " ne ide na " + l.target() + " (stanje commita premještanja nije poznato;"
                            + " primjena se ponavlja automatski)";
                }
            }
        }
        return null;
    }

    /** Ciljevi {@code proxy} u poslužitelju {@code layer4} s adresom {@code address}; null kad ga nema. */
    static List<String> l4Proxies(String text, String address) {
        int at = text.indexOf("\t\t" + address + " {\n");
        if (at < 0) return null;
        int end = text.indexOf("\n\t\t}\n", at);
        String block = text.substring(at, end < 0 ? text.length() : end);
        List<String> out = new ArrayList<>();
        for (String line : block.split("\n")) {
            String l = line.strip();
            if (l.startsWith("proxy ")) out.add(l.substring("proxy ".length()).strip());
        }
        return out;
    }

    /** {@code reverse_proxy} u {@code handle @<svc>} ili u bloku domene; null kad servis nema rutu. */
    static String upstreamOf(String text, String svc, String domain) {
        int at = text.indexOf("handle @" + svc + " {\n");
        if (at < 0 && domain != null) {
            String site = "\n" + domain + " {\n";
            at = text.indexOf(site);
        }
        if (at < 0) return null;
        int rp = text.indexOf("reverse_proxy ", at);
        int close = text.indexOf("}", at);
        if (rp < 0 || (close >= 0 && rp > close)) return null;
        int end = text.indexOf('\n', rp);
        String args = text.substring(rp + "reverse_proxy ".length(), end < 0 ? text.length() : end).strip();
        // više upstreama: "a b {" (lb_policy u podbloku)
        return args.endsWith("{") ? args.substring(0, args.length() - 1).strip() : args;
    }
}
