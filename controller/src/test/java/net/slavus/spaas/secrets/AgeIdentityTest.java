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

    @Test
    void allSkipsInvalidExtraKeys() throws Exception {
        AgeKeys.KeyPair current = AgeKeys.generate();
        AgeKeys.KeyPair older = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), current.identity());
        AgeKeys.save(keys.resolve("retired/20250101-120000.key"), older.identity());
        AgeKeys.save(keys.resolve("retired/20260101-120000.key"), "nije ključ");
        AgeKeys.save(keys.resolve("age.key.next"), "AGE-SECRET-KEY-1POKVAREN");
        Files.createDirectories(keys.resolve("retired/20270101-000000.key"));

        // pokvaren ili nečitljiv dodatni ključ ne ruši čitanje povijesti
        assertEquals(List.of(current.identity(), older.identity()), new AgeIdentity(keys).all());
        // trenutni ključ mora biti ispravan
        AgeKeys.save(keys.resolve("age.key"), "nije ključ");
        assertThrows(IllegalStateException.class, () -> new AgeIdentity(keys).all());
    }

    @Test
    void decryptAnySkipsInvalidIdentity() {
        AgeKeys.KeyPair a = AgeKeys.generate();
        byte[] plain = "X=1".getBytes(StandardCharsets.UTF_8);
        byte[] cipher = crypto.encrypt(plain, List.of(a.recipient()));
        assertArrayEquals(plain, crypto.decryptAny(cipher, List.of("AGE-SECRET-KEY-1LOS", a.identity())));
        assertThrows(IllegalStateException.class, () -> crypto.decryptAny(cipher, List.of("AGE-SECRET-KEY-1LOS")));
    }

    @Test
    void writeNextIsPrivateAndRefusesSecond() throws Exception {
        AgeKeys.KeyPair current = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), current.identity());
        AgeIdentity id = new AgeIdentity(keys);
        AgeKeys.KeyPair next = AgeKeys.generate();

        id.writeNext(next.identity());

        Path file = keys.resolve(AgeIdentity.NEXT);
        assertEquals(next.identity(), Files.readString(file).strip());
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(file)));
        assertEquals(next.identity(), id.next().orElseThrow());
        assertThrows(IllegalStateException.class, () -> id.writeNext(AgeKeys.generate().identity()));
    }

    @Test
    void promoteKeepsCurrentKeyPresentAndRetiresOld() throws Exception {
        AgeKeys.KeyPair current = AgeKeys.generate();
        AgeKeys.KeyPair next = AgeKeys.generate();
        AgeKeys.save(keys.resolve("age.key"), current.identity());
        AgeIdentity id = new AgeIdentity(keys);
        id.writeNext(next.identity());
        assertEquals(current.recipient(), id.recipient());

        id.promoteNext(java.time.Instant.parse("2026-11-11T10:00:00Z"));

        assertEquals(next.identity(), id.current());
        assertEquals(current.identity(), Files.readString(keys.resolve("retired/20261111-100000.key")).strip());
        assertFalse(Files.exists(keys.resolve(AgeIdentity.NEXT)));
        assertEquals(List.of(next.identity(), current.identity()), id.all());
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(keys.resolve("retired"))));

        // pad nakon kopije u retired, a prije zamjene: ponovljena zamjena ne gubi ni jedan ključ
        AgeKeys.KeyPair third = AgeKeys.generate();
        id.writeNext(third.identity());
        AgeKeys.save(keys.resolve("retired/20261111-110000.key"), next.identity());
        id.promoteNext(java.time.Instant.parse("2026-11-11T11:00:00Z"));
        assertEquals(third.identity(), id.current());
        assertTrue(id.all().containsAll(List.of(third.identity(), next.identity(), current.identity())));
    }

    @Test
    void loadWarnsButWorksWithLooseMode() throws Exception {
        AgeKeys.KeyPair current = AgeKeys.generate();
        Path file = keys.resolve("age.key");
        AgeKeys.save(file, current.identity());
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        AgeIdentity id = new AgeIdentity(keys);
        assertEquals(current.identity(), id.current());
        assertTrue(AgeIdentity.looseMode(file));
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        assertFalse(AgeIdentity.looseMode(file));
    }
}
