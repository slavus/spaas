package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import net.slavus.spaas.testsupport.TestKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SshKeysTest {

    @TempDir Path tmp;

    @Test
    void publicKeyLineReadFromPrivateKeyFile() throws Exception {
        Path priv = tmp.resolve("id_ed25519");
        Files.writeString(priv, TestKeys.PRIVATE);
        assertEquals(TestKeys.PUBLIC, SshKeys.publicOpenSsh(priv), "isto kao ssh-keygen -y");

        Path bad = tmp.resolve("bad");
        Files.writeString(bad, "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----\n");
        assertThrows(IllegalStateException.class, () -> SshKeys.publicOpenSsh(bad));
    }
}
