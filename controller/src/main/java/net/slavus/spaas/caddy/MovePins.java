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

    /** Prikvačena ruta: {@code spec} i {@code upstream} smještaja prije premještanja (null kad nisu poznati). */
    public record Pin(String service, String domain, ServiceSpec spec, String upstream) {}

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
            out.add(p != null && p.spec() != null ? p.spec() : s);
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
            if (upstream == null) continue; // servis nema rutu: promet ne ide na cilj
            if (p.upstream() == null || !p.upstream().equals(upstream)) {
                return "Caddyfile čeka razrješenje premještanja servisa " + p.service() + ": ruta bi išla na "
                        + upstream + (p.upstream() == null ? "" : " umjesto na " + p.upstream()) + " (stanje commita"
                        + " premještanja nije poznato; primjena se ponavlja automatski)";
            }
        }
        return null;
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
        return text.substring(rp + "reverse_proxy ".length(), end < 0 ? text.length() : end).strip();
    }
}
