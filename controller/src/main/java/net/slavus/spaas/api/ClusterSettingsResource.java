package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.change.ClusterSettingsService;
import net.slavus.spaas.change.ClusterSettingsService.ClusterSettingsView;
import net.slavus.spaas.change.ClusterSettingsService.DnsRequest;
import net.slavus.spaas.change.ClusterSettingsService.DnsSaved;
import net.slavus.spaas.change.ClusterSettingsService.RemoteProbe;
import net.slavus.spaas.change.ClusterSettingsService.RemoteRequest;
import net.slavus.spaas.change.ClusterSettingsService.Saved;
import net.slavus.spaas.change.ClusterSettingsService.SettingsRequest;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;

/**
 * Postavke → Klaster: bazna domena, ACME e-mail, zadani jezik, DNS provider, git remote i runtime. Vrijednosti DNS
 * providera se nikad ne vraćaju ({@code dnsTokenSet}).
 */
@Path("/api/cluster")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ClusterSettingsResource {

    @Inject
    ClusterSettingsService settings;

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/settings")
    public ClusterSettingsView get() {
        return settings.view();
    }

    /** {@code {commit, warnings, applyError, notes}}; 409 zastarjeli HEAD, 422 neispravna polja. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/settings")
    public Saved put(SettingsRequest req, @Context ContainerRequestContext ctx) {
        return settings.put(req, user(ctx));
    }

    /** {@code {commit, jobId}}: posao rekreira Caddy s novom okolinom. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/settings/dns")
    public DnsSaved putDns(DnsRequest req, @Context ContainerRequestContext ctx) {
        return settings.putDns(req, user(ctx));
    }

    public record ProbeRequest(String url) {}

    /** Host ključ i stanje novog remotea, bez spremanja ičega. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/git-remote/probe")
    public RemoteProbe probe(ProbeRequest req) {
        return settings.probeRemote(req == null ? null : req.url());
    }

    /** 202 {@code {restart: true}}: kontroler se nakon odgovora zaustavlja, a Docker ga pokreće s novim remoteom. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/git-remote")
    public Response changeRemote(RemoteRequest req, @Context ContainerRequestContext ctx) {
        settings.changeRemote(req, user(ctx));
        settings.requestRestart();
        return Response.accepted(Map.of("restart", true)).build();
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
