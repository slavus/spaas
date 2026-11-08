package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.testsupport.RecordingSshServer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.transport.SshTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SSH put JGitStorea prema ugrađenom SSH poslužitelju (bez gita: naredba uvijek padne, zanima nas samo
 * provjera host ključa i koji se ključ nudi).
 */
class JGitStoreSshTest {

    @TempDir Path keysDir;
    KeyPair key;
    Path keyFile;
    Path knownHosts;

    @BeforeEach
    void setUp() {
        key = SshKeys.generateEd25519();
        keyFile = keysDir.resolve("id_ed25519");
        SshKeys.save(keyFile, key);
        knownHosts = keysDir.resolve("known_hosts");
    }

    private void lsRemote(int port) throws Exception {
        try (var factory = JGitStore.sshFactory(keyFile)) {
            Git.lsRemoteRepository()
                    .setRemote("ssh://git@127.0.0.1:" + port + "/repo.git")
                    .setTransportConfigCallback(t -> ((SshTransport) t).setSshSessionFactory(factory))
                    .call();
        }
    }

    @Test
    void knownHostAuthenticatesWithOnlyTheGivenKey() throws Exception {
        try (var server = new RecordingSshServer(1)) {
            KnownHosts.add(knownHosts, "127.0.0.1", server.port(), server.hostPublicKey());

            // poslužitelj nema git, pa ls-remote padne tek nakon uspješne prijave
            assertThrows(TransportException.class, () -> lsRemote(server.port()));

            assertFalse(server.offeredKeys().isEmpty(), "prijava se nije ni dogodila");
            for (var offered : server.offeredKeys()) {
                assertTrue(KeyUtils.compareKeys(key.getPublic(), offered), "ponuđen je nepoznat ključ");
            }
            assertEquals(0, server.passwordAttempts());
        }
    }

    @Test
    void unknownHostIsRejectedAndNotRemembered() throws Exception {
        try (var server = new RecordingSshServer(1)) {
            assertThrows(TransportException.class, () -> lsRemote(server.port()));

            assertTrue(server.offeredKeys().isEmpty(), "ključ ne smije otići nepoznatom poslužitelju");
            assertFalse(Files.exists(knownHosts) && KnownHosts.contains(knownHosts, "127.0.0.1", server.port()));
        }
    }

    @Test
    void changedHostKeyIsRejected() throws Exception {
        try (var server = new RecordingSshServer(1)) {
            KnownHosts.add(knownHosts, "127.0.0.1", server.port(), SshKeys.generateEd25519().getPublic());

            assertThrows(TransportException.class, () -> lsRemote(server.port()));

            assertTrue(server.offeredKeys().isEmpty(), "ključ ne smije otići poslužitelju s promijenjenim ključem");
            assertEquals(1, Files.readAllLines(knownHosts).size());
        }
    }
}
