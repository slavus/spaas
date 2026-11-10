package net.slavus.spaas.caddy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;

/**
 * Čuvar L4 slušatelja za svako spremanje iz GUI-ja: slušatelj koji je sada u Caddyfileu, a vlasnik mu nije ono što se
 * upravo mijenja, ne smije tiho nestati (npr. nova ručna stranica {@code :7000 {} zauzme port L4 rute, ili promjena
 * domene servisa makne certifikat za SNI tuđeg {@code terminate}). Takvo spremanje se odbija s {@value #CODE}, uz
 * vlasnika i razlog; nestanak vlastitog slušatelja (brisanje ili izmjena vlasnika) je dopušten.
 */
public final class L4ListenerGuard {

    public static final String CODE = "L4_LISTENER_LOST";

    private L4ListenerGuard() {}

    /**
     * L4 slušatelji iscrtavanja i razlozi izostavljanja po vlasniku (ime servisa ili {@code route:<ime>}): servisi i
     * rute koji ne ulaze u Caddyfile i L4 zapisi koji se izostavljaju ({@link L4Ports#listeners}).
     */
    public record Snapshot(List<L4Ports.Listener> listeners, Map<String, String> reasons) {}

    /**
     * Slušatelji za {@code routable} servise i {@code routes} rute uz ručni dio iz {@code existing}; {@code excluded}
     * su razlozi koje je iscrtavanje već dalo (servisi i rute koji ne ulaze).
     */
    public static Snapshot of(ClusterState state, List<ServiceSpec> routable, List<ExternalRoute> routes,
            byte[] existing, Map<String, String> excluded) {
        Map<String, String> reasons = new TreeMap<>(excluded);
        Map<String, String> l4 = new TreeMap<>();
        List<L4Ports.Listener> ls = L4Ports.listeners(state.cluster(), routable, routes, state.nodes(), l4,
                L4Ports.blocked(existing));
        l4.forEach((k, v) -> reasons.merge(k, v, (a, b) -> a + "; " + b));
        return new Snapshot(ls, reasons);
    }

    /** Slušatelji stanja repoa {@code state} s Caddyfileom {@code existing} (kao svako iscrtavanje). */
    public static Snapshot current(ClusterState state, byte[] existing, Map<String, String> owners) {
        Map<String, String> excluded = new HashMap<>();
        List<ServiceSpec> routable = ChangeChecks.renderable(state, state.services(), state::compose,
                new ChangeChecks.DomainOwnership(owners, Set.of()), excluded, existing);
        List<ExternalRoute> routes = ChangeChecks.renderableRoutes(state, routable, existing, owners, excluded);
        return of(state, routable, routes, existing, excluded);
    }

    /** Vlasnik slušatelja: ime servisa ({@code <servis>/<i>}) ili {@code route:<ime>}. */
    static String entity(L4Ports.Listener l) {
        String o = l.owner();
        return o.startsWith(L4Ports.ROUTE) ? o : o.substring(0, o.indexOf('/'));
    }

    /**
     * Slušatelji iz {@code before} kojih u {@code after} nema, a vlasnik im nije u {@code edited} (imena servisa i
     * {@code route:<ime>} koji se upravo mijenjaju ili brišu).
     */
    public static List<Violation> lost(Snapshot before, Snapshot after, Set<String> edited) {
        Set<String> kept = new java.util.HashSet<>();
        after.listeners().forEach(l -> kept.add(l.owner() + "@" + l.key()));
        List<Violation> v = new ArrayList<>();
        for (L4Ports.Listener l : before.listeners()) {
            String owner = entity(l);
            if (edited.contains(owner) || kept.contains(l.owner() + "@" + l.key())) continue;
            String who = owner.startsWith(L4Ports.ROUTE) ? "L4 rute " + owner.substring(L4Ports.ROUTE.length())
                    : "servisa " + owner;
            String reason = after.reasons().getOrDefault(owner, "ne bi ušao u Caddyfile");
            v.add(new Violation(CODE, null, "L4 slušatelj " + l.key() + " " + who + " bi nestao iz Caddyfilea: "
                    + reason + "; ništa nije spremljeno (najprije promijeni ili ukloni taj L4 zapis)"));
        }
        return v;
    }

    /** Kao {@link #lost}, ali baca {@link ValidationException} (422) kad bi slušatelj nestao. */
    public static void check(Snapshot before, Snapshot after, Set<String> edited) {
        List<Violation> v = lost(before, after, edited);
        if (!v.isEmpty()) throw new ValidationException(v);
    }
}
