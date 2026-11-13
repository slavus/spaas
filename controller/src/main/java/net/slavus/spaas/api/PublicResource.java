package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import net.slavus.spaas.i18n.Languages;
import net.slavus.spaas.rbac.Public;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import org.jboss.logging.Logger;

/**
 * Podaci za stranicu prijave, bez sesije. Smije sadržavati samo ono što ne otkriva ništa o klasteru (ime, domena,
 * nodeovi, korisnici): zadani jezik sučelja i, od Taska 11, je li potrebno postavljanje.
 */
@Path("/api/public")
@Produces(MediaType.APPLICATION_JSON)
public class PublicResource {

    private static final Logger LOG = Logger.getLogger(PublicResource.class);

    /** {@code setupRequired}: kontroler je u načinu postavljanja (puni Task 11); zasad uvijek false. */
    public record PublicInfo(boolean setupRequired, String defaultLanguage) {}

    private final GitStore git;

    @Inject
    public PublicResource(GitStore git) {
        this.git = git;
    }

    /** Nikad ne baca: nedostupan repo ili neispravan {@code cluster.yml} daju zadani jezik {@code hr}. */
    @Public
    @GET
    public PublicInfo info() {
        String lang = Languages.DEFAULT;
        try {
            lang = git.read(RepoPaths.clusterYml()).map(b -> RepoYaml.read(b, ClusterConfig.class))
                    .map(ClusterConfig::defaultLanguage).filter(Languages::isSupported).orElse(Languages.DEFAULT);
        } catch (RuntimeException e) {
            LOG.debugf("javni podaci: cluster.yml nije čitljiv (%s), jezik %s", e.getMessage(), lang);
        }
        return new PublicInfo(false, lang);
    }
}
