package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.provision.ClusterKeys;

/** SSH ključevi klastera ({@code cluster/ssh-keys/<ime>.pub}); promjena pokreće posao upisa na nodeove. */
@Path("/api/cluster")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ClusterResource {

    @Inject
    ClusterKeys keys;

    @GET
    @Path("/ssh-keys")
    public List<ClusterKeys.Key> list() {
        return keys.list();
    }

    @GET
    @Path("/ssh-keys/{name}")
    public ClusterKeys.Key get(@PathParam("name") String name) {
        return keys.get(name);
    }

    public record KeyRequest(String key) {}

    /**
     * Dodaje ili zamjenjuje ključ: {@code {commit, jobId, warnings}} (jobId nema ako se ništa nije promijenilo;
     * warnings: nodeovi čija skripta nije iscrtana).
     */
    @PUT
    @Path("/ssh-keys/{name}")
    public Map<String, Object> put(@PathParam("name") String name, KeyRequest req,
            @Context ContainerRequestContext ctx) {
        return result(keys.put(name, req == null ? null : req.key(), user(ctx)));
    }

    /** Uklanja ključ ({@value ClusterKeys#CONTROL} se ne može ukloniti): {@code {commit, jobId}}. */
    @DELETE
    @Path("/ssh-keys/{name}")
    public Map<String, Object> delete(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return result(keys.remove(name, user(ctx)));
    }

    private static Map<String, Object> result(ClusterKeys.Change c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commit", c.commit());
        if (c.jobId() != null) out.put("jobId", c.jobId());
        if (!c.warnings().isEmpty()) out.put("warnings", c.warnings());
        return out;
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
