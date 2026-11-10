package net.slavus.spaas.templates;

import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.nio.file.Path;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.GitStore;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Katalog s testnom kukom za {@code file:} izvore (lokalni git repo u testu, bez mreže i HTTPS-a). Uključuje ga samo
 * profil {@code ServiceLifecycleE2EIT} ({@code getEnabledAlternatives}); bez toga je neaktivna alternativa.
 */
@Alternative
@Singleton // bez proxyja: CatalogService nema konstruktor bez argumenata
public class FileCatalogService extends CatalogService {

    @Inject
    public FileCatalogService(GitStore git, Audit audit, JobService jobs,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        super(git, audit, jobs, Path.of(stateDir), Limits.DEFAULT, true);
    }
}
