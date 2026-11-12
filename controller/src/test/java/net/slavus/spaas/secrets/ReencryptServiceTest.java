package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.NotFoundException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ReencryptService}: recovery ključevi i ponovno šifriranje svih {@code *.age} u jednom commitu. */
class ReencryptServiceTest {

    @TempDir
    Path tmp;

    KeyTestRepo repo;
    ReencryptService service;

    @BeforeEach
    void setUp() throws Exception {
        repo = new KeyTestRepo(tmp);
        service = new ReencryptService(repo.git, repo.crypto, repo.identity, repo.auditLog);
    }

    private static String code(ValidationException e) {
        return e.violations().getFirst().code();
    }

    @Test
    void addRecoveryReencryptsEverythingInOneCommit() {
        String oldHead = repo.git.head();
        AgeKeys.KeyPair safe = AgeKeys.generate();

        String commit = service.addRecovery("sef u uredu", safe.recipient(), "ana").commit();

        JGitStore remote = repo.remote();
        assertEquals(commit, remote.head());
        assertEquals(oldHead, remote.log(2, null).get(1).id(), "HEAD~1 je stari HEAD: jedan commit");
        assertEquals(CommitSource.GUI, remote.log(1, null).getFirst().source());
        Set<String> changed = new HashSet<>(remote.changedPaths(commit));
        for (var e : KeyTestRepo.PLAIN.entrySet()) {
            byte[] cipher = remote.read(e.getKey()).orElseThrow();
            assertEquals(e.getValue(), repo.text(repo.crypto.decrypt(cipher, safe.identity())), e.getKey());
            assertEquals(e.getValue(), repo.text(repo.crypto.decrypt(cipher, repo.cluster.identity())), e.getKey());
            assertEquals(e.getValue(), repo.text(repo.crypto.decrypt(cipher, repo.paper.identity())), e.getKey());
            assertEquals(3, SecretsInventory.x25519Stanzas(cipher), e.getKey());
            assertTrue(changed.contains(e.getKey()), e.getKey());
        }
        assertEquals(List.of(
                new Entry("cluster", repo.cluster.recipient(), Kind.CLUSTER),
                new Entry("papir", repo.paper.recipient(), Kind.RECOVERY),
                new Entry("sef u uredu", safe.recipient(), Kind.RECOVERY)), RecipientsFile.read(remote));
        assertEquals(RecipientsFile.fingerprint(Recipients.read(remote)),
                repo.text(remote.read(RecipientsFile.MARKER).orElseThrow()).strip());
        assertTrue(repo.audit.contains("ana|" + ReencryptService.AUDIT_ADDED + "|sef u uredu " + safe.recipient()),
                repo.audit.toString());
    }

    @Test
    void undecryptableFileAbortsWithoutCommit() {
        AgeKeys.KeyPair stranger = AgeKeys.generate();
        repo.remoteCommit(Map.of("secrets/registry/strano.io.age",
                repo.crypto.encrypt(KeyTestRepo.bytes("x"), List.of(stranger.recipient()))));
        String remoteHead = repo.remote().head();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service.addRecovery("sef", AgeKeys.generate().recipient(), "ana"));

        assertEquals(ReencryptService.UNDECRYPTABLE, code(e));
        assertTrue(e.violations().stream().anyMatch(v -> v.message().contains("secrets/registry/strano.io.age")),
                e.violations().toString());
        assertEquals(remoteHead, repo.remote().head(), "ništa nije commitano");
        assertEquals(remoteHead, repo.git.head());
        assertEquals(2, RecipientsFile.read(repo.git).size());
        assertTrue(repo.audit.stream().noneMatch(a -> a.contains(ReencryptService.AUDIT_ADDED)));
    }

    @Test
    void pluginRecipientRejected() {
        String head = repo.git.head();
        ValidationException plugin = assertThrows(ValidationException.class, () -> service.addRecovery("yubi",
                "age1yubikey1qwt50d05nh5vutpdzmlg5wn80xq5negm4uj9ghv0snvdd3yysf5yw3rhl3t", "ana"));
        assertEquals(ReencryptService.PLUGIN_UNSUPPORTED, code(plugin));
        assertTrue(plugin.getMessage().contains("age-plugin"), plugin.getMessage());

        for (String bad : List.of("age1abc", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA", "",
                // ispravan oblik, pogrešan kontrolni zbroj
                repo.paper.recipient().substring(0, 61) + (repo.paper.recipient().endsWith("q") ? "p" : "q"),
                "AGE1" + repo.paper.recipient().substring(4, 30) + repo.paper.recipient().substring(30).toUpperCase())) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> service.addRecovery("x", bad, "ana"), bad);
            assertEquals(ReencryptService.RECIPIENT_INVALID, code(e), bad);
        }
        ValidationException dup = assertThrows(ValidationException.class,
                () -> service.addRecovery("opet", repo.paper.recipient(), "ana"));
        assertEquals(ReencryptService.RECIPIENT_DUPLICATE, code(dup));
        ValidationException dupCluster = assertThrows(ValidationException.class,
                () -> service.addRecovery("opet", repo.cluster.recipient(), "ana"));
        assertEquals(ReencryptService.RECIPIENT_DUPLICATE, code(dupCluster));
        for (String label : List.of("", "   ", "a\nb", "x".repeat(65))) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> service.addRecovery(label, AgeKeys.generate().recipient(), "ana"));
            assertEquals(ReencryptService.LABEL_INVALID, code(e));
        }
        assertEquals(head, repo.git.head());
    }

    @Test
    void uppercaseRecipientNormalized() {
        AgeKeys.KeyPair safe = AgeKeys.generate();
        service.addRecovery("sef", safe.recipient().toUpperCase(java.util.Locale.ROOT), "ana");
        assertEquals(safe.recipient(), RecipientsFile.read(repo.remote()).get(2).recipient());
    }

    @Test
    void clusterRecipientNotRemovable() {
        String head = repo.git.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> service.removeRecovery(repo.cluster.recipient(), "ana"));
        assertEquals(ReencryptService.CLUSTER_NOT_REMOVABLE, code(e));
        assertThrows(NotFoundException.class, () -> service.removeRecovery(AgeKeys.generate().recipient(), "ana"));
        assertEquals(head, repo.git.head());

        service.removeRecovery(repo.paper.recipient(), "ana");

        JGitStore remote = repo.remote();
        assertEquals(List.of(new Entry("cluster", repo.cluster.recipient(), Kind.CLUSTER)),
                RecipientsFile.read(remote));
        for (var f : KeyTestRepo.PLAIN.entrySet()) {
            byte[] cipher = remote.read(f.getKey()).orElseThrow();
            assertEquals(f.getValue(), repo.text(repo.crypto.decrypt(cipher, repo.cluster.identity())));
            assertThrows(IllegalStateException.class, () -> repo.crypto.decrypt(cipher, repo.paper.identity()));
        }
        assertTrue(repo.audit.contains("ana|" + ReencryptService.AUDIT_REMOVED + "|papir " + repo.paper.recipient()),
                repo.audit.toString());
    }

    @Test
    void pushRejectedLeavesEverythingAsBefore() {
        String head = repo.git.head();
        repo.git.rejectPush = true;
        assertThrows(ConflictException.class,
                () -> service.addRecovery("sef", AgeKeys.generate().recipient(), "ana"));
        assertEquals(head, repo.git.head());
        assertEquals(head, repo.remote().head());
        assertEquals(2, RecipientsFile.read(repo.git).size());
    }

    @Test
    void nextMustHaveExactlyOneClusterKeyMatchingVerifier() {
        Entry paper = new Entry("papir", repo.paper.recipient(), Kind.RECOVERY);
        Entry other = new Entry("cluster", AgeKeys.generate().recipient(), Kind.CLUSTER);
        String head = repo.git.head();
        assertThrows(IllegalArgumentException.class,
                () -> service.reencryptAll(List.of(paper), "x", "ana", CommitSource.GUI));
        // primatelj klastera mora biti trenutni ključ (inače bi kontroler izgubio pristup)
        assertThrows(IllegalArgumentException.class,
                () -> service.reencryptAll(List.of(other, paper), "x", "ana", CommitSource.GUI));
        assertEquals(head, repo.git.head());
    }

    @Test
    void historyEncryptedToRetiredKeyIsReencrypted() throws Exception {
        // datoteka iz vremena prije rotacije (samo umirovljeni ključ) postaje čitljiva trenutnim ključem
        AgeKeys.KeyPair old = AgeKeys.generate();
        AgeKeys.save(repo.keys.resolve("retired/20250101-000000.key"), old.identity());
        repo.remoteCommit(Map.of("secrets/staro.age",
                repo.crypto.encrypt(KeyTestRepo.bytes("staro"), List.of(old.recipient()))));

        service.addRecovery("sef", AgeKeys.generate().recipient(), "ana");

        byte[] cipher = repo.remote().read("secrets/staro.age").orElseThrow();
        assertEquals("staro", repo.text(repo.crypto.decrypt(cipher, repo.cluster.identity())));
        assertFalse(repo.audit.isEmpty());
    }

    @Test
    void unknownNonSecretAgeFilesAreSkippedNotBlocking() {
        // izvor preuzetog projekta s imenom *.age koji nije age, i tuđa age datoteka izvan poznatih vrsta tajni
        byte[] notAge = KeyTestRepo.bytes("samo tekst\n");
        byte[] foreign = repo.crypto.encrypt(KeyTestRepo.bytes("x"), List.of(AgeKeys.generate().recipient()));
        repo.remoteCommit(Map.of("services/legacy/source/notes.age", notAge, "docs/tude.age", foreign));

        ReencryptService.Result r = service.addRecovery("sef", AgeKeys.generate().recipient(), "ana");

        assertEquals(List.of("docs/tude.age", "services/legacy/source/notes.age"), r.skipped());
        JGitStore remote = repo.remote();
        assertEquals(r.commit(), remote.head());
        assertTrue(java.util.Arrays.equals(notAge, remote.read("services/legacy/source/notes.age").orElseThrow()));
        assertTrue(java.util.Arrays.equals(foreign, remote.read("docs/tude.age").orElseThrow()));
        assertEquals(3, SecretsInventory.x25519Stanzas(remote.read("secrets/ldap.age").orElseThrow()));
    }

    @Test
    void auditFailureAfterCommitStillSucceeds() {
        net.slavus.spaas.auth.Audit failing = new net.slavus.spaas.auth.Audit() {
            @Override
            public void record(String user, String action, String object) {
                throw new IllegalStateException("SQLITE_BUSY");
            }
        };
        ReencryptService s = new ReencryptService(repo.git, repo.crypto, repo.identity, failing);
        AgeKeys.KeyPair safe = AgeKeys.generate();

        ReencryptService.Result r = s.addRecovery("sef", safe.recipient(), "ana");

        assertEquals(r.commit(), repo.remote().head());
        assertEquals(3, RecipientsFile.read(repo.remote()).size());
    }
}
