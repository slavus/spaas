package net.slavus.spaas.repo;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * CDI bean za {@link GitStore}: radna kopija u {@code ${spaas.state-dir}/repo}. Bean je {@code ApplicationScoped},
 * pa se klon radi tek pri prvoj upotrebi (start aplikacije ne ovisi o dostupnosti remotea).
 */
@ApplicationScoped
public class GitStoreProducer {

    /**
     * Adresa remotea koju je postavio GUI (Postavke → Klaster → Git), u {@code <state-dir>}; ima prednost pred
     * {@code spaas.repo-url} (iz {@code .env} kontrolera, koji GUI ne mijenja).
     */
    public static final String REPO_URL_FILE = "repo-url";

    @Produces
    @ApplicationScoped
    GitStore gitStore(
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        return new JGitStore(Path.of(stateDir, "repo"), repoUrl(repoUrl, Path.of(stateDir)),
                Path.of(keysDir, "id_ed25519"));
    }

    /**
     * Ima li kontroler remote: neprazan {@code spaas.repo-url} ili neprazan {@value #REPO_URL_FILE} u {@code stateDir}
     * (nakon čarobnjaka postavljanja adresa je samo tamo). Bez njega nema usklađivanja, webhooka, drifta ni migracije.
     */
    public static boolean remoteConfigured(Optional<String> configured, String stateDir) {
        if (configured.filter(u -> !u.isBlank()).isPresent()) return true;
        Path f = Path.of(stateDir).resolve(REPO_URL_FILE);
        try {
            return Files.isRegularFile(f) && !Files.readString(f, StandardCharsets.UTF_8).isBlank();
        } catch (IOException e) {
            throw new UncheckedIOException("Čitanje " + f + " nije uspjelo", e);
        }
    }

    /** Adresa remotea: neprazan {@value #REPO_URL_FILE} u {@code stateDir}, inače {@code spaas.repo-url}. */
    public static String repoUrl(Optional<String> configured, Path stateDir) {
        Path f = stateDir.resolve(REPO_URL_FILE);
        if (Files.isRegularFile(f)) {
            try {
                String s = Files.readString(f, StandardCharsets.UTF_8).strip();
                if (!s.isEmpty()) return s;
            } catch (IOException e) {
                throw new UncheckedIOException("Čitanje " + f + " nije uspjelo", e);
            }
        }
        return configured.map(String::strip).filter(u -> !u.isEmpty())
                .orElseThrow(() -> new IllegalStateException("spaas.repo-url nije postavljen"));
    }
}
