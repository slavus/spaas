package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.function.Predicate;
import net.slavus.spaas.api.dto.NodeMetricsView;
import net.slavus.spaas.api.dto.OverviewMetrics;
import net.slavus.spaas.api.dto.ServiceMetricsView;
import net.slavus.spaas.api.dto.TrafficView;
import net.slavus.spaas.metrics.MetricsViews;
import net.slavus.spaas.metrics.Range;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.ServiceName;

/**
 * Metrike za Pregled, Nodeove, Promet ({@code node.view} na klasteru) i servis ({@code svc.view} na servisu;
 * nevidljiv servis je 404). Rute, top domene i servisi na nodeu su samo oni koje korisnik vidi (u načinu „prikaži
 * kao“ po pravima gledanog korisnika). Neispravan {@code range} je 400 {@code RANGE_INVALID}.
 */
@Path("/api/metrics")
@Produces(MediaType.APPLICATION_JSON)
public class MetricsResource {

    @Inject
    MetricsViews views;

    @Inject
    Access access;

    /** Servisi koje korisnik vidi; neispravan rbac.yml znači nijedan. */
    private Predicate<String> visible() {
        return svc -> {
            try {
                return access.canView(svc);
            } catch (RuntimeException e) {
                return false;
            }
        };
    }

    /** Vidljivi servisi i ručne stranice Caddyfilea ({@code cluster.settings}, kao Caddyfile u Postavkama). */
    private MetricsViews.Viewer viewer() {
        boolean settings;
        try {
            settings = access.canCluster(Perm.CLUSTER_SETTINGS);
        } catch (RuntimeException e) {
            settings = false;
        }
        return new MetricsViews.Viewer(visible(), settings);
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/overview")
    public OverviewMetrics overview() {
        return views.overview(viewer());
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/nodes")
    public NodeMetricsView.All nodes() {
        return views.nodes();
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/nodes/{name}")
    public NodeMetricsView node(@PathParam("name") String name,
            @QueryParam("range") @DefaultValue("24h") String range) {
        Range r = Range.parse(range);
        ServiceName.validate(name);
        return views.node(name, r, visible());
    }

    @Requires(value = Perm.SVC_VIEW, scope = Requires.Target.SERVICE)
    @GET
    @Path("/services/{name}")
    public ServiceMetricsView service(@PathParam("name") String name,
            @QueryParam("range") @DefaultValue("24h") String range) {
        Range r = Range.parse(range);
        ServiceName.validate(name);
        return views.service(name, r);
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/traffic")
    public TrafficView traffic(@QueryParam("range") @DefaultValue("24h") String range) {
        return views.traffic(Range.parse(range), viewer());
    }
}
