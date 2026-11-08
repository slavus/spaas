package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgeCryptoTest {

    private final AgeCrypto crypto = new JaggedAgeCrypto();

    @Test
    void encryptsForTwoRecipientsEitherCanDecrypt() {
        AgeKeys.KeyPair a = AgeKeys.generate();
        AgeKeys.KeyPair b = AgeKeys.generate();
        assertTrue(a.identity().startsWith("AGE-SECRET-KEY-1"));
        assertTrue(a.recipient().startsWith("age1"));
        byte[] plain = "DB_PASSWORD=tajna\n".getBytes(StandardCharsets.UTF_8);

        byte[] cipher = crypto.encrypt(plain, List.of(a.recipient(), b.recipient()));

        assertArrayEquals(plain, crypto.decrypt(cipher, a.identity()));
        assertArrayEquals(plain, crypto.decrypt(cipher, b.identity()));
    }

    @Test
    void wrongIdentityFails() {
        AgeKeys.KeyPair a = AgeKeys.generate();
        AgeKeys.KeyPair other = AgeKeys.generate();
        byte[] cipher = crypto.encrypt("x".getBytes(StandardCharsets.UTF_8), List.of(a.recipient()));
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(cipher, other.identity()));
    }

    @Test
    void savesAndLoadsIdentityWithOwnerOnlyPerms(@TempDir Path dir) throws IOException {
        AgeKeys.KeyPair k = AgeKeys.generate();
        Path p = dir.resolve("sub/age.key");
        AgeKeys.save(p, k.identity());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(p)));
        assertEquals(k.identity(), AgeKeys.load(p));
    }
}
