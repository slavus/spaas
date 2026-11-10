package net.slavus.spaas.change;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Host portovi izloženih kontejnera na ne-edge nodeovima (spec 8): kontejner objavljuje
 * {@code <wgIp>:<hostPort>:<port>}, a {@code hostPort} se zapisuje u {@code app.yml}. Portovi su jedinstveni po nodeu,
 * a na različitim nodeovima se smiju ponavljati. Zauzeti su i portovi koje na nodeu još objavljuju preuzeti servisi
 * koji nisu usklađeni ({@code unmanaged}, {@code converting}).
 */
public final class HostPorts {

    /** Gornja granica: iznad su Linuxovi efemerni portovi (zadano od 32768). */
    public static final int MAX = 32767;

    private static final Pattern DEFAULTED = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*:?-([^}]*)}");

    private HostPorts() {}

    /**
     * Najmanji port od {@code cluster.yml hostPortStart} koji ne koristi nijedan servis na nodeu.
     *
     * @throws ValidationException HOST_PORTS_EXHAUSTED
     */
    public static int allocate(ClusterState s, String node) {
        return allocate(s, node, Set.of());
    }

    /** Kao {@link #allocate(ClusterState, String)}, uz dodatno zauzete portove {@code extra}. */
    public static int allocate(ClusterState s, String node, Set<Integer> extra) {
        Set<Integer> taken = new HashSet<>(extra);
        taken.addAll(adoptedSourcePorts(s, node));
        return allocate(s.cluster(), s.services().values(), node, taken);
    }

    static int allocate(ClusterConfig c, Collection<ServiceSpec> services, String node, Set<Integer> extra) {
        Set<Integer> used = used(services, node);
        used.addAll(extra);
        for (int p = c.hostPortStart(); p <= MAX; p++) {
            if (!used.contains(p)) {
                return p;
            }
        }
        throw new ValidationException(List.of(new Violation("HOST_PORTS_EXHAUSTED", null,
                "Na nodeu " + node + " nema slobodnog host porta između " + c.hostPortStart() + " i " + MAX)));
    }

    static int allocate(ClusterConfig c, Collection<ServiceSpec> services, String node) {
        return allocate(c, services, node, Set.of());
    }

    /**
     * Portovi servisa na nodeu: {@code hostPort}, host portovi L4 ruta ({@code l4[].hostPort}) i izvorni portovi
     * preuzetih servisa koji nisu usklađeni.
     */
    private static Set<Integer> used(Collection<ServiceSpec> services, String node) {
        Set<Integer> used = new HashSet<>();
        for (ServiceSpec spec : services) {
            if (!node.equals(spec.node())) {
                continue;
            }
            if (spec.hostPort() != null) {
                used.add(spec.hostPort());
            }
            for (ServiceSpec.L4 l : spec.l4Entries()) {
                if (l.hostPort() != null) used.add(l.hostPort());
            }
            if (publishesOriginalPorts(spec) && spec.adoption().originalPorts() != null) {
                spec.adoption().originalPorts().forEach(p -> used.addAll(hostPorts(p)));
            }
        }
        return used;
    }

    private static boolean publishesOriginalPorts(ServiceSpec spec) {
        return spec.adoption() != null && spec.adoption().state() != ServiceSpec.Adoption.State.MANAGED;
    }

    /** Portovi iz izvornih compose datoteka (kopije u repou) neusklađenih preuzetih servisa na nodeu. */
    private static Set<Integer> adoptedSourcePorts(ClusterState s, String node) {
        Set<Integer> out = new HashSet<>();
        s.services().forEach((svc, spec) -> {
            if (!node.equals(spec.node()) || !publishesOriginalPorts(spec) || spec.adoption().composeFiles() == null) {
                return;
            }
            for (String file : spec.adoption().composeFiles()) {
                byte[] b = s.adoptedFile(svc, file); // šifrirana kopija (doslovne tajne) se ne čita
                if (b == null) {
                    continue;
                }
                try {
                    ComposeFile f = ComposeFile.parse(b);
                    for (String c : f.containers()) {
                        f.rawPorts(c).forEach(p -> out.addAll(hostPorts(p)));
                    }
                } catch (RuntimeException e) {
                    // neispravna izvorna datoteka ne blokira dodjelu
                }
            }
        });
        return out;
    }

    /**
     * Host portovi jednog {@code ports} zapisa: kratka sintaksa ({@code [ip:]host[-host2]:container[/proto]},
     * {@code ${VAR:-zadano}} uzima zadanu vrijednost) ili duga ({@code published}). Bez stalnog host porta: prazno.
     */
    public static Set<Integer> hostPorts(Object entry) {
        if (entry instanceof Map<?, ?> m) {
            return entry(m.get("published") == null ? null : String.valueOf(m.get("published")));
        }
        String s = DEFAULTED.matcher(String.valueOf(entry).strip()).replaceAll(r -> Matcher.quoteReplacement(r.group(1)));
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        if (s.startsWith("[")) {
            int end = s.indexOf("]:");
            if (end < 0) {
                return Set.of();
            }
            s = s.substring(end + 2);
        }
        String[] parts = s.split(":");
        return parts.length < 2 ? Set.of() : entry(parts[parts.length - 2]);
    }

    private static Set<Integer> entry(String host) {
        if (host == null || host.isBlank()) {
            return Set.of();
        }
        try {
            int dash = host.indexOf('-');
            int from = Integer.parseInt(host.substring(0, dash < 0 ? host.length() : dash).strip());
            int to = dash < 0 ? from : Integer.parseInt(host.substring(dash + 1).strip());
            Set<Integer> out = new HashSet<>();
            for (int p = from; p <= to && p <= 65535; p++) {
                out.add(p);
            }
            return out;
        } catch (NumberFormatException e) {
            return Set.of(); // npr. nerazriješena varijabla
        }
    }
}
