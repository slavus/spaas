package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.testsupport.RecordingSshServer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Proba SSH remotea bez Quarkusa (u Quarkus testu bi MINA ključevi globalno registrirali EdDSA provider iz drugog
 * classloadera); ostatak Postavki → Klaster je u {@code ClusterSettingsResourceTest}.
 */
class ClusterSettingsServiceTest {

    @TempDir Path tmp;

    @Test
    void gitProbeReturnsFingerprint() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path state = tmp.resolve("state");
        Path keys = tmp.resolve("keys");
        Files.createDirectories(keys);
        SshKeys.save(keys.resolve("id_ed25519"), SshKeys.generateEd25519());
        JGitStore git = new JGitStore(state.resolve("repo"), bare.toUri().toString(), null);
        git.commit(Map.of("cluster.yml", "name: t\n".getBytes(StandardCharsets.UTF_8)), Set.of(), "init", "t");
        ClusterSettingsService s = new ClusterSettingsService(git, null, null, null, new NodeOps(), null, null,
                state.toString(), keys.toString(), false);

        try (var server = new RecordingSshServer(1)) {
            var p = s.probeRemote("ssh://git@127.0.0.1:" + server.port() + "/klaster.git");
            assertEquals(SshNodeExecutor.fingerprint(server.hostPublicKey()), p.fingerprint());
            assertTrue(p.hostKey().startsWith(KeyUtils.getKeyType(server.hostPublicKey()) + " "), p.hostKey());
            // poslužitelj nema git: prijava s ključem iz probe prođe, dohvat ne uspije
            assertFalse(p.reachable());
            assertNotNull(p.error());
            assertFalse(server.offeredKeys().isEmpty(), "provjera je koristila upravo viđeni host ključ");
        }
        // ništa nije zapamćeno
        assertFalse(Files.exists(keys.resolve("known_hosts")));
        assertFalse(Files.exists(state.resolve("repo-url")));
    }
}
