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

    @Test
    void revokedKeyInOldBlockIsDroppedNotMovedOut() {
        // prvo preuzimanje: nepoznat redak bloka se premješta van, ali opozvani ključ se briše
        String current = A + "\n# >>> spaas\n" + B + "\n" + ADMIN + " stari-komentar\n# <<< spaas\n";
        var m = AuthorizedKeysBlock.merge(current, List.of(KEY), java.util.Set.of(
                net.slavus.spaas.provision.ClusterKeys.fingerprint(ADMIN)));
        assertEquals(A + "\n" + B + "\n" + AuthorizedKeysBlock.block(List.of(KEY)), m.content());
        assertEquals(List.of(B), m.kept());
    }

    @Test
    void userKeyInOldBlockIsDroppedNotMovedOut() {
        // ključ korisnika je spaasov: ne seli se van bloka (gdje ga uklanjanje pri gubitku uloge ne bi vidjelo)
        String user = net.slavus.spaas.provision.ClusterKeys.userLine(ADMIN, "op");
        String current = A + "\n# >>> spaas\n" + B + "\n" + user + "\n# <<< spaas\n";
        var m = AuthorizedKeysBlock.merge(current, List.of(KEY));
        assertEquals(A + "\n" + B + "\n" + AuthorizedKeysBlock.block(List.of(KEY)), m.content());
        assertEquals(List.of(B), m.kept());
        assertEquals(List.of(user), AuthorizedKeysBlock.userLines(current));
        assertEquals(List.of(), AuthorizedKeysBlock.userLines(A + "\n" + user + "\n"));
        assertEquals(List.of(), AuthorizedKeysBlock.userLines(null));
    }

    @Test
    void replaceTreatsBlockAsSpaasOwned() {
        String current = A + "\n# >>> spaas\n" + B + "\n" + ADMIN + "\n# <<< spaas\nC x\n";
        assertEquals(A + "\n" + AuthorizedKeysBlock.block(List.of(KEY)) + "C x\n",
                AuthorizedKeysBlock.replace(current, List.of(KEY)));
        // bez bloka se ništa ne dira
        assertEquals(null, AuthorizedKeysBlock.replace(A + "\n", List.of(KEY)));
    }
}
