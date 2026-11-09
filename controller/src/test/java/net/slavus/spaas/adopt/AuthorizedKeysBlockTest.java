package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Blok spaas u authorized_keys: dodavanje bez brisanja tuđih ključeva i povratak samo bloka. */
class AuthorizedKeysBlockTest {

    static final String KEY = NodeHardeningTest.KEY;
    static final String ADMIN = NodeHardeningTest.ADMIN_KEY;
    static final String A = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQDstari1 a@x";
    static final String B = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGRlcGxveS1rZXktZm9yLWNpLXN5c3RlbQ b@ci";
    static final String BLOCK = "# >>> spaas\n# Ključevi klastera: blok održava spaas, ostale linije se ne diraju\n"
            + KEY + "\n" + ADMIN + "\n# <<< spaas\n";

    @Test
    void appendsBlockAndKeepsOldBlockKeysOutside() {
        assertEquals(A + "\n" + BLOCK, AuthorizedKeysBlock.merge(A, List.of(KEY, ADMIN)).content());
        var m = AuthorizedKeysBlock.merge(A + "\n# >>> spaas\n" + B + "\n# <<< spaas\nC x\n", List.of(KEY, ADMIN));
        assertEquals(A + "\n" + B + "\n" + BLOCK + "C x\n", m.content());
        assertEquals(List.of(B), m.kept());
        assertThrows(IllegalStateException.class, () -> AuthorizedKeysBlock.merge("# >>> spaas\n" + A + "\n",
                List.of(KEY)));
    }

    @Test
    void revertRemovesOnlyTheBlockAndKeepsLinesAddedLater() {
        // izvorno bez bloka: blok se miče, ključ dodan nakon koraka ostaje
        String now = A + "\n" + BLOCK + "ssh-ed25519 AAAAC3Nza novi@kasnije\n";
        assertEquals(A + "\nssh-ed25519 AAAAC3Nza novi@kasnije\n",
                AuthorizedKeysBlock.revert(now, A + "\n", List.of()));
        // izvorno s blokom: vraća se izvorni blok, a premješteni ključ se vraća u njega (ne udvostručuje se)
        String original = A + "\n# >>> spaas\n" + B + "\n# <<< spaas\nC x\n";
        String merged = AuthorizedKeysBlock.merge(original, List.of(KEY, ADMIN)).content();
        assertEquals(original, AuthorizedKeysBlock.revert(merged, original, List.of(B)));
        // bez bloka u trenutnoj datoteci: ništa
        assertEquals(A + "\n", AuthorizedKeysBlock.revert(A + "\n", A + "\n", List.of()));
    }
}
