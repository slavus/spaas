package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.DiscoveryReport;
import net.slavus.spaas.adopt.HostKeyProber;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.api.dto.NodeSummary;
import net.slavus.spaas.api.dto.ProbeRequest;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupTargetService;

@Path("/api/nodes")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class NodeResource {

    @Inject
    NodeService nodes;

    @Inject
    HostKeyProber prober;

    @Inject
    BackupTargetService backup;

    @Inject
    BackupInstaller installer;

    @GET
    public List<NodeSummary> list() {
        return nodes.list();
    }

    @POST
    @Path("/probe")
    public Response probe(ProbeRequest req) {
        if (req == null || req.address() == null || req.address().isBlank()) {
            throw new IllegalArgumentException("Nedostaje adresa");
        }
        int port = req.port() == null ? 22 : req.port();
        try {
            return Response.ok(Map.of("fingerprint", prober.probe(req.address(), port))).build();
        } catch (RuntimeException e) {
            return Response.status(502)
                    .entity(Map.of("error", "Povezivanje na " + req.address() + ":" + port + " nije uspjelo: "
                            + e.getMessage()))
                    .build();
        }
    }

    @POST
    public Response add(AddNodeRequest req, @Context ContainerRequestContext ctx) {
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        String commit = nodes.add(req, author);
        return Response.ok(Map.of("commit", commit)).build();
    }

    public record BasePathRequest(String basePath) {}

    /** Promjena osnovne putanje noda; 422 dok na nodeu ima upravljanih servisa. */
    @PATCH
    @Path("/{name}")
    public Response update(@PathParam("name") String name, BasePathRequest req, @Context ContainerRequestContext ctx) {
        if (req == null || req.basePath() == null) {
            throw new IllegalArgumentException("Nedostaje osnovna putanja");
        }
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Response.ok(Map.of("commit", nodes.updateBasePath(name, req.basePath(), author))).build();
    }

    /** Uklanjanje noda: {@code {commit}}, uz {@code warning} ako peer nije maknut s edgea; 422 za edge i servise. */
    @DELETE
    @Path("/{name}")
    public Map<String, String> remove(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        NodeService.RemoveResult r = nodes.remove(name, author);
        return r.warning() == null ? Map.of("commit", r.commit())
                : Map.of("commit", r.commit(), "warning", r.warning());
    }

    @GET
    @Path("/{name}/discovery")
    public DiscoveryReport discovery(@PathParam("name") String name) {
        return nodes.discover(name);
    }

    /** Samo imena ključeva vjerodajnica backup cilja za node; vrijednosti se nikad ne vraćaju. */
    @GET
    @Path("/{name}/backup-credentials")
    public Map<String, List<String>> nodeCredentials(@PathParam("name") String name) {
        return Map.of("keys", backup.nodeCredentialKeys(name));
    }

    @PUT
    @Path("/{name}/backup-credentials")
    public Map<String, Object> putNodeCredentials(@PathParam("name") String name, BackupResource.CredentialsRequest req,
            @Context ContainerRequestContext ctx) {
        String commit = backup.putNodeCredentials(name, req == null ? null : req.env(),
                String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY)));
        // nove vjerodajnice u /etc/spaas/restic/node.env; greške instalacije bilježi instalater
        installer.installNode(name);
        return Map.of("commit", commit, "keys", backup.nodeCredentialKeys(name));
    }
}
