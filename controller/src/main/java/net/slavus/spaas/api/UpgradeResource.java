package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.upgrade.RegistryCredentials;
import net.slavus.spaas.upgrade.UpgradeCheckService;

/**
 * Nove verzije imageova servisa (samo iz predmemorije; osvježavanje ide u pozadini) i registryji s vjerodajnicama.
 * Lozinka registryja se samo upisuje, nikad ne vraća.
 */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
public class UpgradeResource {

    @Inject
    UpgradeCheckService checks;

    @Inject
    RegistryCredentials registries;

    /** Tijelo {@code PUT /api/registries/{host}}: prazna lozinka zadržava postojeću. */
    public record RegistryRequest(String username, String password, boolean insecure) {
        @Override
        public String toString() {
            return "RegistryRequest[username=" + username + ", password=***, insecure=" + insecure + "]";
        }
    }

    @GET
    @Path("/services/{name}/upgrades")
    public UpgradeCheckService.Options options(@PathParam("name") String name) {
        return checks.options(name);
    }

    /** Pokreće dohvat tagova u pozadini: 202; prečesto 429 {@code REFRESH_TOO_SOON}. */
    @POST
    @Path("/services/{name}/upgrades/refresh")
    public Response refresh(@PathParam("name") String name) {
        checks.refreshService(name);
        return Response.accepted(Map.of("refreshing", true)).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/registries")
    public List<RegistryCredentials.RegistryView> list() {
        return registries.list();
    }

    @PUT
    @Path("/registries/{host}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> put(@PathParam("host") String host, RegistryRequest req,
            @Context ContainerRequestContext ctx) {
        RegistryRequest r = req == null ? new RegistryRequest(null, null, false) : req;
        String commit = registries.put(host, new RegistryCredentials.Creds(r.username(), r.password()), r.insecure(),
                user(ctx));
        return Map.of("commit", commit);
    }

    @DELETE
    @Path("/registries/{host}")
    public Map<String, String> delete(@PathParam("host") String host, @Context ContainerRequestContext ctx) {
        return Map.of("commit", registries.delete(host, user(ctx)));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
