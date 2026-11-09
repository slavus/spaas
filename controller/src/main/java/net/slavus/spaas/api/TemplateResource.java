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

    @GET
    public List<TemplateStore.Info> list() {
        return store.list();
    }

    /** Cijeli predložak: metapodaci, {@code env} s referencama na tajne i {@code compose}; nikad generirane tajne. */
    @GET
    @Path("/{id}")
    public Template get(@PathParam("id") String id) {
        return store.get(id);
    }

    /** Izvori kataloga s lokalno dohvaćenim unosima (bez mreže). */
    @GET
    @Path("/catalogs")
    public List<CatalogService.SourceView> catalogs() {
        return catalogs.list();
    }

    public record SourceRequest(String url, String ref) {}

    /** Dodaje ili mijenja izvor: commit {@code cluster.yml} uz audit; {@code {commit}}. */
    @PUT
    @Path("/catalogs/{name}")
    public Map<String, String> putSource(@PathParam("name") String name, SourceRequest req,
            @Context ContainerRequestContext ctx) {
        return Map.of("commit", catalogs.putSource(new CatalogSource(name, req == null ? null : req.url(),
                req == null ? null : req.ref()), user(ctx)));
    }

    @DELETE
    @Path("/catalogs/{name}")
    public Map<String, String> removeSource(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("commit", catalogs.removeSource(name, user(ctx)));
    }

    /** Dohvaća sve izvore (mreža); greške su uz izvor u odgovoru. */
    @POST
    @Path("/catalogs/refresh")
    public List<CatalogService.SourceView> refreshAll() {
        return catalogs.refreshAll();
    }

    @POST
    @Path("/catalogs/{name}/refresh")
    public CatalogService.SourceView refresh(@PathParam("name") String name) {
        return catalogs.refresh(name);
    }

    @GET
    @Path("/catalogs/{name}/entries/{id}/diff")
    public CatalogService.Diff diff(@PathParam("name") String name, @PathParam("id") String id) {
        return catalogs.diff(name, id);
    }

    /** {@code allowDraft}: izričito „koristi nacrt“; {@code expectedHead}: potvrda (HEAD iz diffa). */
    public record VendorRequest(boolean allowDraft, String expectedHead) {}

    /** Vendora predložak u {@code templates/<id>/} (prvi put ili nadogradnja): {@code {commit}}; 409 bez potvrde. */
    @POST
    @Path("/catalogs/{name}/entries/{id}/vendor")
    public Map<String, String> vendor(@PathParam("name") String name, @PathParam("id") String id,
            VendorRequest req, @Context ContainerRequestContext ctx) {
        return Map.of("commit", catalogs.vendor(name, id, req != null && req.allowDraft(),
                req == null ? null : req.expectedHead(), user(ctx)));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
