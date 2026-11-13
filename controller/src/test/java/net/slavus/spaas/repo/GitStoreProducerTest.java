package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitStoreProducerTest {

    @TempDir Path state;

    /** {@code <state-dir>/repo-url} (promjena remotea iz GUI-ja) ima prednost pred {@code spaas.repo-url}. */
    @Test
    void stateUrlOverridesConfig() throws Exception {
        Optional<String> configured = Optional.of("git@stari.example.hr:infra/klaster.git");
        assertEquals("git@stari.example.hr:infra/klaster.git", GitStoreProducer.repoUrl(configured, state));

        Files.writeString(state.resolve(GitStoreProducer.REPO_URL_FILE), "ssh://git@novi.example.hr/klaster.git\n");
        assertEquals("ssh://git@novi.example.hr/klaster.git", GitStoreProducer.repoUrl(configured, state));
        assertEquals("ssh://git@novi.example.hr/klaster.git", GitStoreProducer.repoUrl(Optional.empty(), state));

        // prazna datoteka ne vrijedi
        Files.writeString(state.resolve(GitStoreProducer.REPO_URL_FILE), "  \n");
        assertEquals("git@stari.example.hr:infra/klaster.git", GitStoreProducer.repoUrl(configured, state));
        assertThrows(IllegalStateException.class, () -> GitStoreProducer.repoUrl(Optional.of(" "), state));
    }
}
