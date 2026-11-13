package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.Locale;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.dns.DnsCheck;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;

/** Provjera DNS-a domene prema javnoj adresi edge noda, za upozorenje u Postavkama i čarobnjaku (ne blokira ništa). */
@Path("/api/dns")
@Produces(MediaType.APPLICATION_JSON)
public class DnsResource {

    @Inject
    GitStore git;

    private final DnsCheck dns = new DnsCheck(DnsCheck.SYSTEM, DnsCheck.TIMEOUT);

    /** 422 za neispravno ime hosta; inače 200 i kad domena ne postoji (razlog je u {@code error}). */
    @net.slavus.spaas.rbac.Requires(value = {net.slavus.spaas.rbac.Perm.SVC_CREATE,
            net.slavus.spaas.rbac.Perm.SVC_DEPLOY}, scope = net.slavus.spaas.rbac.Requires.Target.ANY_SERVICE)
    @GET
    @Path("/check")
    public DnsCheck.Result check(@QueryParam("domain") String domain) {
        String d = domain == null ? "" : domain.strip().toLowerCase(Locale.ROOT);
        if (!ComposeValidator.isValidDomain(d)) {
            throw new IllegalArgumentException("Domena nije ispravno ime hosta: " + domain);
        }
        ClusterState state = ClusterState.load(git);
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        return dns.check(d, edge == null ? null : edge.publicEndpoint());
    }
}
