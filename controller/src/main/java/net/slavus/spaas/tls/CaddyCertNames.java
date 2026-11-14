package net.slavus.spaas.tls;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Imena za koja Caddy mora dohvaćati certifikat: unija dopuštenih imena iz labela {@code spaas.tls.name} svih servisa
 * s rutom. Ime koje dijeli više servisa ostaje dok ga treba barem jedan; ime koje servis ne smije tražiti
 * ({@link TlsRequests#check}, npr. push mimo kontrolera) se preskače.
 */
public final class CaddyCertNames {

    private CaddyCertNames() {}

    /** Svi servisi iz repoa. */
    public static SortedSet<String> required(ClusterState s) {
        return required(s.cluster(), List.copyOf(s.services().values()), s::compose);
    }

    /** {@code compose}: {@code compose.yml} servisa po imenu (null: nema). */
    public static SortedSet<String> required(ClusterConfig c, List<ServiceSpec> services,
            Function<String, byte[]> compose) {
        boolean dns = c.dnsProvider() != null && !c.dnsProvider().isBlank();
        SortedSet<String> out = new TreeSet<>();
        for (ServiceSpec spec : services) {
            if (!spec.isRouted()) continue;
            byte[] yaml = compose.apply(spec.name());
            if (yaml == null) continue;
            List<TlsRequest> requests;
            try {
                requests = TlsRequests.parse(ComposeFile.parse(yaml));
            } catch (RuntimeException e) {
                continue;
            }
            Set<String> l4 = spec.l4Entries().stream().map(ServiceSpec.L4::sni)
                    .filter(n -> n != null && !n.isBlank()).map(n -> n.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toSet());
            for (TlsRequest r : requests) {
                for (String n : r.names()) {
                    if (TlsRequests.nameProblem(n, spec.domain(), l4, dns) == null) out.add(n);
                }
            }
        }
        return out;
    }
}
