package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgeIdentityTest {

    @TempDir
    Path keys;

    private final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @Test
    void allIncludesRetiredNewestFirst() {
        AgeKeys.KeyPair current = AgeKeys.generate();
        AgeKeys.KeyPair next = AgeKeys.generate();
        AgeKeys.KeyPair older = AgeKeys.generate();
        AgeKeys.KeyPair newer = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), current.identity());
        AgeKeys.save(keys.resolve("retired/20250101-120000.key"), older.identity());
        AgeKeys.save(keys.resolve("retired/20260301-080000.key"), newer.identity());

        AgeIdentity id = new AgeIdentity(keys);
        assertEquals(current.identity(), id.current());
        assertEquals(current.recipient(), id.recipient());
        assertEquals(List.of(current.identity(), newer.identity(), older.identity()), id.all());

        // age.key.next (nedovršena rotacija) ide odmah iza trenutnog
        AgeKeys.save(keys.resolve("age.key.next"), next.identity());
        assertEquals(List.of(current.identity(), next.identity(), newer.identity(), older.identity()), id.all());
    }

    @Test
    void allIgnoresOtherFilesInRetired() throws Exception {
        AgeKeys.KeyPair current = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), current.identity());
        Files.createDirectories(keys.resolve("retired"));
        Files.writeString(keys.resolve("retired/README"), "nije ključ");

        assertEquals(List.of(current.identity()), new AgeIdentity(keys).all());
    }

    @Test
    void reloadPicksUpNewKey() {
        AgeKeys.KeyPair a = AgeKeys.generate();
        AgeKeys.KeyPair b = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), a.identity());
        AgeIdentity id = new AgeIdentity(keys);
        assertEquals(a.recipient(), id.recipient());

        AgeKeys.save(keys.resolve("age.key"), b.identity());
        // do reloada vrijedi učitani ključ
        assertEquals(a.identity(), id.current());
        id.reload();
        assertEquals(b.identity(), id.current());
        assertEquals(b.recipient(), id.recipient());
    }

    @Test
    void missingKeyFailsWithoutCaching() {
        AgeIdentity id = new AgeIdentity(keys);
        assertThrows(IllegalStateException.class, id::current);
        AgeKeys.KeyPair a = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), a.identity());
        assertEquals(a.identity(), id.current());
    }

    @Test
    void decryptAnyTriesAll() {
        AgeKeys.KeyPair a = AgeKeys.generate();
        AgeKeys.KeyPair b = AgeKeys.generate();
        AgeKeys.KeyPair c = AgeKeys.generate();
        byte[] plain = "TAJNA=1\n".getBytes(StandardCharsets.UTF_8);
        byte[] cipher = crypto.encrypt(plain, List.of(b.recipient()));

        // ključ koji dešifrira nije prvi
        assertArrayEquals(plain, crypto.decryptAny(cipher, List.of(a.identity(), b.identity(), c.identity())));
        // ni jedan ključ ne odgovara
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> crypto.decryptAny(cipher, List.of(a.identity(), c.identity())));
        assertFalse(e.getMessage().contains(a.identity()));
        assertThrows(IllegalArgumentException.class, () -> crypto.decryptAny(cipher, List.of()));
    }

    @Test
    void decryptAnyDefaultMatchesJagged() {
        AgeKeys.KeyPair a = AgeKeys.generate();
        AgeKeys.KeyPair b = AgeKeys.generate();
        byte[] plain = "X=y\n".getBytes(StandardCharsets.UTF_8);
        byte[] cipher = crypto.encrypt(plain, List.of(b.recipient()));
        // zadana implementacija sučelja (lažni AgeCrypto u testovima) isprobava ključeve redom
        AgeCrypto plainIface = new AgeCrypto() {
            public byte[] encrypt(byte[] p, List<String> r) {
                return crypto.encrypt(p, r);
            }

            public byte[] decrypt(byte[] c, String identity) {
                return crypto.decrypt(c, identity);
            }
        };
        assertArrayEquals(plain, plainIface.decryptAny(cipher, List.of(a.identity(), b.identity())));
        assertTrue(assertThrows(IllegalStateException.class,
                () -> plainIface.decryptAny(cipher, List.of(a.identity()))).getMessage().contains("dešifriranje"));
    }
}
