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
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.net.NetworkPreflight;
import net.slavus.spaas.net.NetworkSwitchService;
import net.slavus.spaas.net.NetworkSwitchService.ResumeRequest;
import net.slavus.spaas.net.NetworkSwitchService.Started;
import net.slavus.spaas.net.NetworkSwitchService.Status;
import net.slavus.spaas.net.NetworkSwitchService.SwitchRequest;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;

/**
 * Postavke → Klaster → Mreža: prebacivanje WireGuard ↔ Swarm overlay ({@link NetworkSwitchService}). Join token swarma
 * se nikad ne vraća.
 */
@Path("/api/cluster/network")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class NetworkResource {

    @Inject
    NetworkSwitchService network;

    /** Mreža iz gita, prijelaz u tijeku i posao koji ga provodi. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public Status status() {
        return network.status();
    }

    /** Provjera prije prebacivanja (SSH na nodeove, ništa se ne mijenja): blokade, upozorenja i plan po nodeu. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/preflight")
    public NetworkPreflight.Preflight preflight(@QueryParam("to") String to) {
        return network.preflight(NetworkSwitchService.parse(to));
    }

    /** {@code {jobId}}; 409 zastarjeli HEAD, 422 blokade, neprihvaćen rizik ({@code RISK_NOT_ACCEPTED}). */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    public Started start(SwitchRequest req, @Context ContainerRequestContext ctx) {
        if (req == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        return new Started(network.start(NetworkSwitchService.parse(req.to()), req.expectedHead(), req.acceptRisks(),
                user(ctx)));
    }

    /** Nastavak prijelaza iz {@code networkMigration}; {@code {jobId}}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/resume")
    public Started resume(ResumeRequest req, @Context ContainerRequestContext ctx) {
        return new Started(network.resume(req == null ? null : req.expectedHead(),
                req == null ? null : req.acceptRisks(), user(ctx)));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
