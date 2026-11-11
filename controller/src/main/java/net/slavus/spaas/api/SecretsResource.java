package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.secrets.RecipientsFile;
import net.slavus.spaas.secrets.SecretsInventory;

/**
 * Postavke → Tajne: popis {@code *.age} datoteka u repou i age primatelji s oznakama. Vrijednosti tajni se nikad ne
 * vraćaju, samo putanja, za koga je šifrirano i gdje se koristi.
 */
@Path("/api/secrets")
@Produces(MediaType.APPLICATION_JSON)
public class SecretsResource {

    public record Overview(List<SecretsInventory.SecretFile> files, List<RecipientsFile.Entry> recipients) {}

    @Inject
    SecretsInventory inventory;

    @Inject
    GitStore git;

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public Overview overview() {
        return new Overview(inventory.list(), RecipientsFile.read(git));
    }
}
