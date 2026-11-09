package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import net.slavus.spaas.templates.Template;
import net.slavus.spaas.templates.TemplateStore;

/** Predlošci servisa za čarobnjak Novi servis (ugrađeni i iz repoa). */
@Path("/api/templates")
@Produces(MediaType.APPLICATION_JSON)
public class TemplateResource {

    @Inject
    TemplateStore store;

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
}
