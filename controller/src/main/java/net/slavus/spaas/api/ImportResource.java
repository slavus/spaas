package net.slavus.spaas.api;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import net.slavus.spaas.api.dto.ImportRequest;
import net.slavus.spaas.api.dto.ImportResponse;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeImporter;
import net.slavus.spaas.compose.ImportResult;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.secrets.EnvFile;

/** Pregled uvoza zalijepljenog composea; ništa se ne zapisuje ni commita. */
@Path("/api/import")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ImportResource {

    @POST
    public ImportResponse preview(ImportRequest req) {
        if (req == null || req.name() == null || req.compose() == null) {
            throw new IllegalArgumentException("Nedostaje ime ili compose");
        }
        ServiceName.validate(req.name());
        ImportResult r;
        try {
            r = ComposeImporter.importCompose(req.compose().getBytes(StandardCharsets.UTF_8), req.name());
        } catch (EnvFile.InvalidEntryException e) {
            throw ValidationException.envInvalid(e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Compose nije ispravan: " + e.getMessage(), e);
        }
        return new ImportResponse(new String(r.compose(), StandardCharsets.UTF_8), r.env().entries(),
                r.exposedContainer(), r.exposedPort(), r.notes());
    }
}
