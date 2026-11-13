package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.system.SelfUpgradeService;

/**
 * Nadogradnja samog spaasa (Postavke → Klaster → Verzija spaasa), sve uz {@code cluster.settings}. Tagovi se čitaju
 * samo iz predmemorije; osvježavanje ide u pozadini.
 */
@Path("/api/system/upgrade")
@Produces(MediaType.APPLICATION_JSON)
public class SystemResource {

    @Inject
    SelfUpgradeService upgrades;

    /** Tijelo pokretanja nadogradnje. */
    public record SelfUpgradeRequest(String tag, String expectedHead) {}

    /** {@code {current, options, marker, head}}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public SelfUpgradeService.Overview overview() {
        return upgrades.overview();
    }

    /** Koraci i blokade za {@code tag}, bez promjene. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/plan")
    public SelfUpgradeService.Plan plan(@QueryParam("tag") String tag) {
        return upgrades.plan(tag);
    }

    /**
     * Pokreće posao: {@code {jobId}}. 409 kod pomaknutog HEAD-a, zauzetog edgea ili blokade koja je posao u tijeku
     * ({@code JOBS_RUNNING}, {@code SERVICE_BUSY}, {@code NETWORK_MIGRATION_ACTIVE}, {@code SELF_UPGRADE_RUNNING}); 422
     * za ostale blokade ({@code NOT_NEWER}, {@code DISK_LOW}, {@code SELF_IMAGE_UNKNOWN}).
     */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> start(SelfUpgradeRequest req, @Context ContainerRequestContext ctx) {
        SelfUpgradeRequest r = req == null ? new SelfUpgradeRequest(null, null) : req;
        return Map.of("jobId", upgrades.start(r.tag(), r.expectedHead(),
                String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY))));
    }

    /** Dohvat tagova u pozadini: 202; prečesto 429 {@code REFRESH_TOO_SOON}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/refresh")
    public Response refresh() {
        upgrades.refresh();
        return Response.accepted(Map.of("refreshing", true)).type(MediaType.APPLICATION_JSON).build();
    }
}
