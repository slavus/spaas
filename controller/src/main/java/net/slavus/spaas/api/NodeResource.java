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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.DiscoveryReport;
import net.slavus.spaas.adopt.HostKeyProber;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.api.dto.NodeSummary;
import net.slavus.spaas.api.dto.ProbeRequest;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupInstallJobs;
import net.slavus.spaas.backup.BackupTargetService;
import net.slavus.spaas.provision.DistroProbe;
import net.slavus.spaas.provision.ProvisionService;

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
    BackupInstallJobs installJobs;

    @Inject
    ProvisionService provision;

    @GET
    public List<NodeSummary> list() {
        return nodes.list();
    }

    /**
     * Otisak host ključa (bez prijave). Uz potvrđeni otisak ({@code hostKey}) i prijava ključem spaas-control:
     * {@code access}, a kad je pristup moguć i {@code os, version, family, supported, cpu, memMb, diskGb,
     * dockerVersion} (i {@code message} za nepodržanu distribuciju).
     */
    @POST
    @Path("/probe")
    public Response probe(ProbeRequest req) {
        if (req == null || req.address() == null || req.address().isBlank()) {
            throw new IllegalArgumentException("Nedostaje adresa");
        }
        int port = req.port() == null ? 22 : req.port();
        String fingerprint;
        try {
            fingerprint = prober.probe(req.address(), port);
        } catch (RuntimeException e) {
            return Response.status(502)
                    .entity(Map.of("error", "Povezivanje na " + req.address() + ":" + port + " nije uspjelo: "
                            + e.getMessage()))
                    .build();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fingerprint", fingerprint);
        if (req.hostKey() != null && !req.hostKey().isBlank()) {
            if (!req.hostKey().strip().equals(fingerprint)) {
                throw new IllegalArgumentException("Otisak host ključa ne odgovara: očekivano " + req.hostKey()
                        + ", dobiveno " + fingerprint);
            }
            ProvisionService.ProbeInfo info = provision.probe(req.address(), port, fingerprint, req.basePath());
            out.put("access", info.access());
            if (info.accessError() != null) out.put("accessError", info.accessError());
            DistroProbe.Result p = info.probe();
            if (p != null) {
                out.put("os", p.os());
                out.put("version", p.version());
                out.put("family", p.family());
                out.put("supported", p.supported());
                if (p.message() != null) out.put("message", p.message());
                out.put("cpu", p.cpu());
                out.put("memMb", p.memMb());
                out.put("diskGb", p.diskGb());
                out.put("dockerVersion", p.dockerVersion());
            }
        }
        return Response.ok(out).build();
    }

    /**
     * Dodavanje noda. {@code mode: provision}: čarobnjak za novi node, odmah vraća {@code {jobId}} posla pripreme.
     * Inače ({@code existing}, zadano): već pripremljen node, {@code {commit, jobId}} gdje je posao instalacija
     * {@code spaas-node}.
     */
    @POST
    public Response add(AddNodeRequest req, @Context ContainerRequestContext ctx) {
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        if (req != null && req.provision()) {
            return Response.ok(Map.of("jobId", provision.start(req, author))).build();
        }
        if (req != null) req.clearPassword(); // postojeći node: lozinka se ne koristi
        String commit = nodes.add(req, author);
        return Response.ok(Map.of("commit", commit, "jobId", installJobs.node(req.name(), author))).build();
    }

    /** Generirana skripta pripreme za odabrane profile: {@code {script}}. */
    @POST
    @Path("/preview")
    public Map<String, String> preview(ProvisionService.PreviewRequest req) {
        return Map.of("script", provision.preview(req));
    }

    /** Nastavak neuspjele pripreme od zapisanog koraka: {@code {jobId}}. */
    @POST
    @Path("/{name}/provision")
    public Map<String, String> resume(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", provision.resume(name, String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY))));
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
        String commit = nodes.updateBasePath(name, req.basePath(), author);
        // SPAAS_BASE u .env spaas-nodea prati novu osnovnu putanju
        return Response.ok(Map.of("commit", commit, "jobId", installJobs.node(name, author))).build();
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
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        String commit = backup.putNodeCredentials(name, req == null ? null : req.env(), author);
        // nove vjerodajnice u /etc/spaas/restic/node.env, u poslu
        return Map.of("commit", commit, "keys", backup.nodeCredentialKeys(name), "jobId", installJobs.node(name, author));
    }
}
