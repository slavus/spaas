package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    @Test
    void hashHasPhcPrefixAndVerifies() {
        String hash = PasswordHasher.hash("tajna-lozinka".toCharArray());
        assertTrue(hash.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"), hash);
        assertTrue(PasswordHasher.verify("tajna-lozinka".toCharArray(), hash));
    }

    @Test
    void wrongPasswordFails() {
        String hash = PasswordHasher.hash("tajna-lozinka".toCharArray());
        assertFalse(PasswordHasher.verify("kriva-lozinka".toCharArray(), hash));
        assertFalse(PasswordHasher.verify("tajna-lozinka".toCharArray(), "smece"));
    }

    @Test
    void saltIsRandom() {
        assertNotEquals(PasswordHasher.hash("a".toCharArray()), PasswordHasher.hash("a".toCharArray()));
    }
}
