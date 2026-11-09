package net.slavus.spaas.node;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zajednička brava dugih operacija na nodeu (priprema čarobnjakom, postupno ojačavanje, a kasnije i ažuriranja OS-a i
 * provjera odstupanja): na jednom nodeu radi najviše jedna takva operacija. {@link #claim} se zove prije provjera
 * koje ovise o stanju, a {@link #release} kad posao završi.
 */
@ApplicationScoped
public class NodeOps {

    private final Map<String, String> busy = new ConcurrentHashMap<>();

    /**
     * Zauzima node za operaciju {@code what} (opis za poruku, npr. "priprema noda").
     *
     * @throws IllegalArgumentException ako na nodeu već radi druga operacija (poruka je kaže)
     */
    public void claim(String node, String what) {
        String current = busy.putIfAbsent(node, what);
        if (current != null) {
            throw new IllegalArgumentException("Na nodeu " + node + " već radi: " + current);
        }
    }

    public void release(String node) {
        busy.remove(node);
    }

    /** Operacija koja trenutno radi na nodeu. */
    public Optional<String> busy(String node) {
        return Optional.ofNullable(busy.get(node));
    }
}
