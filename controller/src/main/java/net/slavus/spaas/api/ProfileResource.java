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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.provision.ProfileDriftService;
import net.slavus.spaas.provision.ProfileService;

/**
 * Profili nodeova (Postavke → Profili). Pisanje je zasad za svakog prijavljenog korisnika uz zapis u audit; u planu 7
 * (RBAC) postaje samo za admina, jer je profil root kod na svakom nodeu.
 */
@Path("/api/profiles")
@Produces(MediaType.APPLICATION_JSON)
public class ProfileResource {

    @Inject
    ProfileService profiles;

    @Inject
    ProfileDriftService drift;

    @GET
    public List<ProfileService.ProfileInfo> list() {
        return profiles.list();
    }

    /** YAML profila (iz repoa ili ugrađeni). */
    @GET
    @Path("/{name}")
    @Produces({"application/yaml", MediaType.TEXT_PLAIN})
    public String yaml(@PathParam("name") String name) {
        return new String(profiles.yaml(name), StandardCharsets.UTF_8);
    }

    /**
     * Zapis profila (tijelo je YAML). Stroga provjera; isti commit regenerira {@code bootstrap/<n>.sh} svih nodeova
     * koji ga koriste: {@code {commit}}, ili 422 s {@code violations}.
     */
    @PUT
    @Path("/{name}")
    @Consumes({"application/yaml", "text/yaml", MediaType.TEXT_PLAIN})
    public Map<String, String> put(@PathParam("name") String name, String yaml, @Context ContainerRequestContext ctx) {
        return Map.of("commit", profiles.putProfile(name, yaml == null ? null : yaml.getBytes(StandardCharsets.UTF_8),
                user(ctx)));
    }

    /** Brisanje profila iz repoa; base i profil koji neki node koristi se ne brišu. */
    @DELETE
    @Path("/{name}")
    public Map<String, String> delete(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("commit", profiles.deleteProfile(name, user(ctx)));
    }

    /** Suha proba profila na svim nodeovima: {@code {jobId}}. */
    @POST
    @Path("/check-all")
    public Map<String, String> checkAll(@Context ContainerRequestContext ctx) {
        return Map.of("jobId", drift.startCheckAll(user(ctx)));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
