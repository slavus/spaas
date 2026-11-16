package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import net.slavus.spaas.secrets.SecretsInventory.SecretFile;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecretsInventoryTest {

    @TempDir
    Path tmp;

    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AgeKeys.KeyPair cluster = AgeKeys.generate();
    final AgeKeys.KeyPair recovery = AgeKeys.generate();
    JGitStore git;
    SecretsInventory inventory;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        git = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        inventory = new SecretsInventory(git, crypto, cluster::identity);
    }

    private byte[] enc(String plain, String... recipients) {
        return crypto.encrypt(plain.getBytes(StandardCharsets.UTF_8), List.of(recipients));
    }

    private void commitRepo(Map<String, byte[]> extra) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put(Recipients.PATH, RecipientsFile.write(List.of(
                new Entry("cluster", cluster.recipient(), Kind.CLUSTER),
                new Entry("papir", recovery.recipient(), Kind.RECOVERY))));
        files.put("cluster/cluster.yml", "name: test\n".getBytes(StandardCharsets.UTF_8));
        files.putAll(extra);
        git.commit(files, Set.of(), "init", "test");
    }

    @Test
    void inventoryListsEveryAgeFile() {
        String c = cluster.recipient();
        String r = recovery.recipient();
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("services/n8n/.env.age", enc("A=1", c, r));
        files.put("services/n8n/compose.yml", "services: {}".getBytes(StandardCharsets.UTF_8));
        files.put("services/legacy/source/.env.age", enc("B=2", c, r));
        files.put("services/legacy/source/docker-compose.yml.age", enc("x", c, r));
        files.put("secrets/restic/n8n.age", enc("pw", c, r));
        files.put("secrets/restic/_controller.age", enc("pw", c, r));
        files.put("secrets/backup/edge.age", enc("K=1", c, r));
        files.put("secrets/backup-reader.age", enc("K=1", c, r));
        files.put("secrets/backup-admin.age", enc("K=1", c, r));
        files.put("secrets/ldap.age", enc("BIND_PASSWORD=x", c, r));
        files.put("secrets/registry/ghcr.io.age", enc("USERNAME=a", c, r));
        files.put("secrets/webhook.age", enc("s", c, r));
        files.put("secrets/caddy.age", enc("s", c, r));
        files.put("secrets/notify.age", enc("s", c, r));
        files.put("secrets/agent/n1.age", enc("k", c, r));
        commitRepo(files);

        Map<String, SecretFile> byPath = inventory.list().stream()
                .collect(Collectors.toMap(SecretFile::path, f -> f));
        assertEquals(Set.of("services/n8n/.env.age", "services/legacy/source/.env.age",
                "services/legacy/source/docker-compose.yml.age", "secrets/restic/n8n.age", "secrets/restic/_controller.age",
                "secrets/backup/edge.age", "secrets/backup-reader.age", "secrets/backup-admin.age", "secrets/ldap.age",
                "secrets/registry/ghcr.io.age", "secrets/webhook.age", "secrets/caddy.age", "secrets/notify.age",
                "secrets/agent/n1.age"), byPath.keySet());

        assertEquals(List.of("env", "service-node"), kindWhere(byPath, "services/n8n/.env.age"));
        assertEquals(List.of("adopted", "adopted-service"), kindWhere(byPath, "services/legacy/source/.env.age"));
        assertEquals(List.of("adopted", "adopted-service"),
                kindWhere(byPath, "services/legacy/source/docker-compose.yml.age"));
        assertEquals(List.of("restic", "service-node"), kindWhere(byPath, "secrets/restic/n8n.age"));
        assertEquals(List.of("restic-controller", "controller"),
                kindWhere(byPath, "secrets/restic/_controller.age"));
        assertEquals(List.of("backup-node", "node-own-prefixes"), kindWhere(byPath, "secrets/backup/edge.age"));
        assertEquals(List.of("backup-reader", "target-node-copy"), kindWhere(byPath, "secrets/backup-reader.age"));
        assertEquals(List.of("backup-admin", "controller"), kindWhere(byPath, "secrets/backup-admin.age"));
        assertEquals(List.of("ldap", "controller"), kindWhere(byPath, "secrets/ldap.age"));
        assertEquals(List.of("registry", "controller-and-node-pull"),
                kindWhere(byPath, "secrets/registry/ghcr.io.age"));
        assertEquals(List.of("webhook", "controller"), kindWhere(byPath, "secrets/webhook.age"));
        assertEquals(List.of("other", "unknown"), kindWhere(byPath, "secrets/caddy.age"));
        assertEquals(List.of("notify", "controller"), kindWhere(byPath, "secrets/notify.age"));
        assertEquals(List.of("agent", "controller-and-own-node"), kindWhere(byPath, "secrets/agent/n1.age"));

        for (SecretFile f : byPath.values()) {
            assertEquals(2, f.stanzas(), f.path());
            assertEquals(2, f.expected(), f.path());
            assertTrue(f.decryptable(), f.path());
        }
        // redoslijed je stabilan (po putanji)
        List<String> paths = inventory.list().stream().map(SecretFile::path).toList();
        assertEquals(paths.stream().sorted().toList(), paths);
    }

    @Test
    void inventoryFlagsStanzaMismatch() {
        AgeKeys.KeyPair other = AgeKeys.generate();
        commitRepo(Map.of(
                // šifrirano prije dodavanja recovery ključa
                "services/old/.env.age", enc("A=1", cluster.recipient()),
                // šifrirano za ključ koji kontroler nema (npr. nakon rotacije bez ponovnog šifriranja)
                "secrets/webhook.age", enc("s", other.recipient(), recovery.recipient()),
                // nije age datoteka
                "secrets/ldap.age", "nije age".getBytes(StandardCharsets.UTF_8)));

        Map<String, SecretFile> byPath = inventory.list().stream()
                .collect(Collectors.toMap(SecretFile::path, f -> f));
        SecretFile old = byPath.get("services/old/.env.age");
        assertEquals(1, old.stanzas());
        assertEquals(2, old.expected());
        assertTrue(old.needsReencrypt());
        assertTrue(old.decryptable());

        SecretFile webhook = byPath.get("secrets/webhook.age");
        assertEquals(2, webhook.stanzas());
        // trenutni ključ je ne dešifrira: treba je ponovno šifrirati (ako je ijedan ključ čita)
        assertTrue(webhook.needsReencrypt());
        assertFalse(webhook.decryptable());

        SecretFile broken = byPath.get("secrets/ldap.age");
        assertEquals(0, broken.stanzas());
        assertFalse(broken.decryptable());
    }

    @Test
    void stanzaCountReadsOnlyX25519HeaderLines() {
        byte[] cipher = enc("x", cluster.recipient(), recovery.recipient(), AgeKeys.generate().recipient());
        assertEquals(3, SecretsInventory.x25519Stanzas(cipher));
        assertEquals(0, SecretsInventory.x25519Stanzas(new byte[0]));
    }

    private static List<String> kindWhere(Map<String, SecretFile> byPath, String path) {
        SecretFile f = byPath.get(path);
        return List.of(f.kind(), f.usedWhere());
    }

    @Test
    void replacedRecoveryKeyFlaggedByMarker() {
        // svi su šifrirani za cluster + papir i marker to potvrđuje
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("secrets/webhook.age", enc("s", cluster.recipient(), recovery.recipient()));
        files.put(RecipientsFile.MARKER, (RecipientsFile.fingerprint(List.of(cluster.recipient(),
                recovery.recipient())) + "\n").getBytes(StandardCharsets.UTF_8));
        commitRepo(files);
        assertEquals(SecretsInventory.RecipientsState.CURRENT, inventory.recipientsState());
        assertFalse(inventory.list().getFirst().needsReencrypt());

        // recovery ključ ručno zamijenjen (isti broj primatelja): broj stanza to ne vidi, marker vidi
        AgeKeys.KeyPair replaced = AgeKeys.generate();
        git.commit(Map.of(Recipients.PATH, RecipientsFile.write(List.of(
                new Entry("cluster", cluster.recipient(), Kind.CLUSTER),
                new Entry("novi", replaced.recipient(), Kind.RECOVERY)))), Set.of(), "ručno", "test");
        assertEquals(SecretsInventory.RecipientsState.STALE, inventory.recipientsState());
        SecretFile f = inventory.list().getFirst();
        assertEquals(f.expected(), f.stanzas());
        assertFalse(f.current());
        assertTrue(f.needsReencrypt());

        // bez markera (repo prije ponovnog šifriranja): ne zna se, odlučuje broj stanza
        git.commit(Map.of(), Set.of(RecipientsFile.MARKER), "bez markera", "test");
        assertEquals(SecretsInventory.RecipientsState.UNKNOWN, inventory.recipientsState());
        assertFalse(inventory.list().getFirst().needsReencrypt());
    }

    @Test
    void retiredOnlyFileIsDecryptableButNeedsReencrypt() {
        AgeKeys.KeyPair old = AgeKeys.generate();
        SecretsInventory withHistory = new SecretsInventory(git, crypto, cluster::identity,
                () -> List.of(cluster.identity(), old.identity()));
        commitRepo(Map.of("secrets/webhook.age", enc("s", old.recipient(), recovery.recipient())));

        SecretFile f = withHistory.list().getFirst();
        assertTrue(f.decryptable(), "umirovljeni ključ je čita");
        assertFalse(f.current());
        assertTrue(f.needsReencrypt());
    }
}
