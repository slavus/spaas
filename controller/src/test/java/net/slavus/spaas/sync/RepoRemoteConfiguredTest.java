package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.GitStoreProducer;
import net.slavus.spaas.secrets.AgeIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Nakon čarobnjaka postavljanja adresa remotea je samo u {@code <state-dir>/repo-url} ({@code .env} nema
 * {@code SPAAS_REPO_URL}): usklađivanje mora biti uključeno (CDI konstruktor, kao u produkciji).
 */
class RepoRemoteConfiguredTest {

    @TempDir Path state;

    private RepoWatcher watcher(Optional<String> configured) {
        return new RepoWatcher(mock(GitStore.class), mock(NodeExecutors.class), mock(ApplyState.class),
                mock(BackupInstaller.class), mock(ServiceBusy.class), mock(NodeOps.class), mock(AgeIdentity.class),
                state.toString(), configured, state.toString());
    }

    @Test
    void watcherEnabledByStateRepoUrlOnly() throws Exception {
        assertFalse(watcher(Optional.empty()).isEnabled());

        Files.writeString(state.resolve(GitStoreProducer.REPO_URL_FILE), "ssh://git@git.example.hr/klaster.git\n");

        assertTrue(watcher(Optional.empty()).isEnabled());
    }
}
