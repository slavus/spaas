package net.slavus.spaas.change;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Host portovi izloženih kontejnera na ne-edge nodeovima (spec 8): kontejner objavljuje
 * {@code <wgIp>:<hostPort>:<port>}, a {@code hostPort} se zapisuje u {@code app.yml}. Portovi su jedinstveni po nodeu,
 * a na različitim nodeovima se smiju ponavljati.
 */
public final class HostPorts {

    /** Gornja granica: iznad su Linuxovi efemerni portovi (zadano od 32768). */
    public static final int MAX = 32767;

    private HostPorts() {}

    /**
     * Najmanji port od {@code cluster.yml hostPortStart} koji ne koristi nijedan servis na nodeu.
     *
     * @throws ValidationException HOST_PORTS_EXHAUSTED
     */
    public static int allocate(ClusterState s, String node) {
        return allocate(s.cluster(), s.services().values(), node);
    }

    static int allocate(ClusterConfig c, Collection<ServiceSpec> services, String node) {
        Set<Integer> used = new HashSet<>();
        for (ServiceSpec spec : services) {
            if (node.equals(spec.node()) && spec.hostPort() != null) {
                used.add(spec.hostPort());
            }
        }
        for (int p = c.hostPortStart(); p <= MAX; p++) {
            if (!used.contains(p)) {
                return p;
            }
        }
        throw new ValidationException(List.of(new Violation("HOST_PORTS_EXHAUSTED", null,
                "Na nodeu " + node + " nema slobodnog host porta između " + c.hostPortStart() + " i " + MAX)));
    }
}
