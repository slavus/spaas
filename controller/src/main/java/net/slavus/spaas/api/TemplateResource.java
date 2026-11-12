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
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.templates.CatalogService;
import net.slavus.spaas.templates.CatalogSource;
import net.slavus.spaas.templates.Template;
import net.slavus.spaas.templates.TemplateStore;

/**
 * Predlošci servisa za čarobnjak Novi servis (ugrađeni i iz repoa) i katalozi predložaka s interneta
 * ({@code /catalogs}): izvori, osvježavanje, diff i vendoranje u repo klastera.
 */
@Path("/api/templates")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class TemplateResource {

    @Inject
    TemplateStore store;

    @Inject
    CatalogService catalogs;

    @Requires(value = Perm.SVC_CREATE, scope = Requires.Target.ANY_SERVICE)
    @GET
    public List<TemplateStore.Info> list() {
        return store.list();
    }

    /** Cijeli predložak: metapodaci, {@code env} s referencama na tajne i {@code compose}; nikad generirane tajne. */
    @Requires(value = Perm.SVC_CREATE, scope = Requires.Target.ANY_SERVICE)
    @GET
    @Path("/{id}")
    public Template get(@PathParam("id") String id) {
        return store.get(id);
    }

    /** Izvori kataloga s lokalno dohvaćenim unosima (bez mreže). */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/catalogs")
    public List<CatalogService.SourceView> catalogs() {
        return catalogs.list();
    }

    public record SourceRequest(String url, String ref) {}

    /** Dodaje ili mijenja izvor: commit {@code cluster.yml} uz audit; {@code {commit}}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/catalogs/{name}")
    public Map<String, String> putSource(@PathParam("name") String name, SourceRequest req,
            @Context ContainerRequestContext ctx) {
        return Map.of("commit", catalogs.putSource(new CatalogSource(name, req == null ? null : req.url(),
                req == null ? null : req.ref()), user(ctx)));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/catalogs/{name}")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> removeSource(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("commit", catalogs.removeSource(name, user(ctx)));
    }

    /** Dohvaća sve izvore kao posao: {@code {jobId}}; 409 CATALOG_BUSY kad dohvat već traje. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/catalogs/refresh")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> refreshAll(@Context ContainerRequestContext ctx) {
        return Map.of("jobId", catalogs.refreshJob(null, user(ctx)));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/catalogs/{name}/refresh")
    @Consumes(MediaType.WILDCARD)
    public Map<String, String> refresh(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", catalogs.refreshJob(name, user(ctx)));
    }

    public record PinRequest(String commit) {}

    /** Izričito prihvaća novi commit taga kao pin (commit cluster.yml uz audit): {@code {commit}}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/catalogs/{name}/pin")
    public Map<String, String> repin(@PathParam("name") String name, PinRequest req,
            @Context ContainerRequestContext ctx) {
        return Map.of("commit", catalogs.repin(name, req == null ? null : req.commit(), user(ctx)));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/catalogs/{name}/entries/{id}/diff")
    public CatalogService.Diff diff(@PathParam("name") String name, @PathParam("id") String id) {
        return catalogs.diff(name, id);
    }

    /**
     * {@code allowDraft}: izričito „koristi nacrt“; {@code expectedHead} i {@code expectedCatalogCommit}: potvrda
     * (HEAD i commit kataloga iz diffa); {@code replaceCatalog}: izričita zamjena predloška iz drugog kataloga.
     */
    public record VendorRequest(boolean allowDraft, String expectedHead, String expectedCatalogCommit,
            boolean replaceCatalog) {}

    /** Vendora predložak u {@code templates/<id>/} (prvi put ili nadogradnja): {@code {commit}}; 409 bez potvrde. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/catalogs/{name}/entries/{id}/vendor")
    public Map<String, String> vendor(@PathParam("name") String name, @PathParam("id") String id,
            VendorRequest req, @Context ContainerRequestContext ctx) {
        VendorRequest r = req == null ? new VendorRequest(false, null, null, false) : req;
        return Map.of("commit", catalogs.vendor(name, id, r.allowDraft(), r.expectedHead(),
                r.expectedCatalogCommit(), r.replaceCatalog(), user(ctx)));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
