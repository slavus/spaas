package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.testsupport.RecordingSshServer;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.junit.jupiter.api.Test;

/** SSH klijent prema nodeu nudi samo zadani ključ: bez ~/.ssh ključeva, ~/.ssh/config, agenta i lozinke. */
class SshNodeExecutorIdentityTest {

    @Test
    void offersOnlyTheGivenKey() throws Exception {
        KeyPair key = SshKeys.generateEd25519();
        try (var server = new RecordingSshServer(0)) {
            String fp = SshNodeExecutor.fingerprint(server.hostPublicKey());
            var node = new NodeConfig("n1", "127.0.0.1", server.port(), "spaas", fp, null, Map.of(), List.of(),
                    NodeConfig.Mode.SSH, "/services");
            try (var ex = new SshNodeExecutor(node, key)) {
                assertTrue(ex.exec("true", Duration.ofSeconds(10)).ok());
            }
            assertFalse(server.offeredKeys().isEmpty());
            for (var offered : server.offeredKeys()) {
                assertTrue(KeyUtils.compareKeys(key.getPublic(), offered), "ponuđen je nepoznat ključ: " + offered);
            }
            assertEquals(0, server.passwordAttempts());
        }
    }

    @Test
    void probeReturnsServerKey() throws Exception {
        try (var server = new RecordingSshServer(0)) {
            var probed = SshNodeExecutor.probeHostPublicKey("127.0.0.1", server.port());
            assertTrue(KeyUtils.compareKeys(server.hostPublicKey(), probed));
            assertEquals(SshNodeExecutor.fingerprint(server.hostPublicKey()),
                    SshNodeExecutor.probeHostKey("127.0.0.1", server.port()));
            assertTrue(server.offeredKeys().isEmpty(), "probe ne smije slati vjerodajnice");
        }
    }
}
