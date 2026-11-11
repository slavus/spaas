package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuditEntry;

/** Pregled audit loga (samo čitanje; brisanja nema). Pravo {@code audit.view} dolazi s provjerom prava (Task 4). */
@Path("/api/audit")
@Produces(MediaType.APPLICATION_JSON)
public class AuditResource {

    /** Rezultat provjere lanca: {@code brokenAt} je id prvog pokvarenog reda ili null. */
    public record Verify(boolean ok, Long brokenAt) {}

    @Inject
    Audit audit;

    @GET
    public Audit.Page<AuditEntry> list(@QueryParam("user") String user, @QueryParam("action") String action,
            @QueryParam("q") String q, @QueryParam("before") Long before,
            @QueryParam("limit") @DefaultValue("50") int limit) {
        return audit.query(user, action, q, before, limit);
    }

    @GET
    @Path("/actions")
    public List<String> actions() {
        return audit.actions();
    }

    @GET
    @Path("/verify")
    public Verify verify() {
        var broken = audit.verifyChain();
        return new Verify(broken.isEmpty(), broken.isPresent() ? broken.getAsLong() : null);
    }
}
