package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupSecretsTest {

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    BackupSecrets secrets;
    int clones;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        Path dir = tmp.resolve("other");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            Files.createDirectories(dir.resolve("cluster"));
            Files.writeString(dir.resolve("cluster/recipients.txt"), age.recipient() + "\n");
            g.add().addFilepattern(".").call();
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        secrets = new BackupSecrets(store, crypto);
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones++), remoteUrl, null);
    }

    @Test
    void passwordGeneratedOnceAndEncrypted() {
        assertTrue(secrets.ensurePassword("app"));
        String head = store.head();
        byte[] cipher = remote().read("secrets/restic/app.age").orElseThrow();
        String password = new String(crypto.decrypt(cipher, age.identity()), StandardCharsets.UTF_8);
        assertTrue(password.matches("[A-Za-z0-9_-]{43}"), password);
        assertFalse(new String(cipher, StandardCharsets.ISO_8859_1).contains(password));
        assertEquals("app: restic lozinka", remote().log(1, null).get(0).message());

        // drugi poziv ne mijenja ništa: ni lozinku ni commit
        assertFalse(secrets.ensurePassword("app"));
        assertEquals(head, store.head());
        assertEquals(head, remote().head());
        assertEquals(password, new String(crypto.decrypt(
                remote().read("secrets/restic/app.age").orElseThrow(), age.identity()), StandardCharsets.UTF_8));

        // svaki servis ima vlastitu lozinku
        assertTrue(secrets.ensurePassword("other"));
        String other = new String(crypto.decrypt(
                remote().read("secrets/restic/other.age").orElseThrow(), age.identity()), StandardCharsets.UTF_8);
        assertNotEquals(password, other);
    }

    @Test
    void passwordWritesIsEmptyWhenPasswordExists() {
        assertEquals(List.of("secrets/restic/app.age"), List.copyOf(secrets.passwordWrites("app").keySet()));
        secrets.ensurePassword("app");
        assertTrue(secrets.passwordWrites("app").isEmpty());
    }

    @Test
    void credentialsAreValidatedAndEncryptedAsEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("AWS_ACCESS_KEY_ID", "AKIA123");
        env.put("AWS_SECRET_ACCESS_KEY", "s3cr3t/abc+def");
        byte[] cipher = secrets.encryptEnv(env, List.of(age.recipient()));
        EnvFile back = EnvFile.parse(crypto.decrypt(cipher, age.identity()));
        assertEquals(List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"),
                back.entries().stream().map(e -> e.key()).toList());
        assertEquals("s3cr3t/abc+def", back.entries().get(1).value());

        for (String bad : List.of("aws_key", "1KEY", "A-B", "")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> secrets.encryptEnv(Map.of(bad, "v"), List.of(age.recipient())), bad);
            assertEquals("BACKUP_CREDENTIALS_INVALID", e.violations().get(0).code());
        }
        ValidationException nl = assertThrows(ValidationException.class,
                () -> secrets.encryptEnv(Map.of("KEY_A", "a\nb"), List.of(age.recipient())));
        assertFalse(nl.getMessage().contains("a\nb"));
        assertThrows(ValidationException.class, () -> secrets.encryptEnv(Map.of(), List.of(age.recipient())));
    }
}
