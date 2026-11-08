package net.slavus.spaas.repo;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import java.nio.file.Path;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * CDI bean za {@link GitStore}: radna kopija u {@code ${spaas.state-dir}/repo}. Bean je {@code ApplicationScoped},
 * pa se klon radi tek pri prvoj upotrebi (start aplikacije ne ovisi o dostupnosti remotea).
 */
@ApplicationScoped
public class GitStoreProducer {

    @Produces
    @ApplicationScoped
    GitStore gitStore(
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        String url = repoUrl.filter(u -> !u.isBlank())
                .orElseThrow(() -> new IllegalStateException("spaas.repo-url nije postavljen"));
        return new JGitStore(Path.of(stateDir, "repo"), url, Path.of(keysDir, "id_ed25519"));
    }
}
