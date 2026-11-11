package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;
import net.slavus.spaas.upgrade.RegistryCredentials.RegistryView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegistryCredentialsTest {

    @TempDir Path tmp;
    UpgradeTestRepo repo;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    RegistryCredentials creds;

    @BeforeEach
    void setUp() throws Exception {
        repo = new UpgradeTestRepo(tmp, Map.of());
        creds = new RegistryCredentials(repo.store, crypto, () -> repo.age.identity(),
                TestAudit.of(TestDb.create(tmp.resolve("t.db"))));
    }

    @Test
    void credentialsEncryptedAndNeverReturned() throws Exception {
        creds.put("GHCR.io", new Creds("ana", "tajna-xyz-123"), false, "admin");

        var remote = repo.remote();
        byte[] cipher = remote.read("secrets/registry/ghcr.io.age").orElseThrow();
        assertFalse(new String(cipher, StandardCharsets.ISO_8859_1).contains("tajna-xyz-123"));
        EnvFile env = EnvFile.parse(crypto.decrypt(cipher, repo.age.identity()));
        assertEquals(List.of("USERNAME", "PASSWORD"), env.entries().stream().map(e -> e.key()).toList());
        assertEquals("tajna-xyz-123", env.entries().get(1).value());
        String cluster = new String(remote.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(cluster.contains("tajna"), cluster);
        assertFalse(cluster.contains("ana"), cluster);
        ClusterConfig cfg = RepoYaml.read(cluster.getBytes(StandardCharsets.UTF_8), ClusterConfig.class);
        assertEquals(List.of(new ClusterConfig.Registry("ghcr.io", false)), cfg.registries());
        assertTrue(remote.log(1, null).getFirst().message().startsWith("registry: ghcr.io"));

        assertEquals(Optional.of(new Creds("ana", "tajna-xyz-123")), creds.get("ghcr.io"));

        List<RegistryView> list = creds.list();
        assertEquals(List.of(new RegistryView("ghcr.io", false, true)), list);
        String json = new ObjectMapper().writeValueAsString(list);
        assertEquals("[{\"host\":\"ghcr.io\",\"insecure\":false,\"hasCredentials\":true}]", json);
    }

    @Test
    void insecureHostWithoutCredentials() {
        creds.put("localhost:5000", null, true, "admin");
        assertEquals("secrets/registry/localhost_5000.age", RepoPaths.registryCreds("localhost:5000"));
        assertTrue(repo.remote().read("secrets/registry/localhost_5000.age").isEmpty());
        assertEquals(List.of(new RegistryView("localhost:5000", true, false)), creds.list());
        assertTrue(creds.insecure("localhost:5000"));
        assertFalse(creds.insecure("docker.io"));
        assertEquals(Optional.empty(), creds.get("localhost:5000"));
    }

    @Test
    void emptyPasswordKeepsExistingCredentials() {
        creds.put("ghcr.io", new Creds("ana", "tajna"), false, "admin");
        creds.put("ghcr.io", new Creds("ana", ""), false, "admin");
        assertEquals(Optional.of(new Creds("ana", "tajna")), creds.get("ghcr.io"));
        assertEquals(List.of(new RegistryView("ghcr.io", false, true)), creds.list());
        creds.put("ghcr.io", new Creds("iva", null), false, "admin");
        assertEquals(Optional.of(new Creds("iva", "tajna")), creds.get("ghcr.io"));

        ValidationException e = assertThrows(ValidationException.class,
                () -> creds.put("quay.io", new Creds("ana", ""), false, "admin"));
        assertEquals("REGISTRY_INVALID", e.violations().getFirst().code());
    }

    /**
     * Vjerodajnice i insecure (HTTP) se isključuju: ni nove vjerodajnice uz insecure, ni insecure uz spremljene. Nakon
     * uklanjanja vjerodajnica (zapis ostaje) registry se smije označiti kao insecure.
     */
    @Test
    void insecureWithCredentialsRejected() {
        ValidationException e = assertThrows(ValidationException.class,
                () -> creds.put("reg.example.hr", new Creds("ana", "tajna"), true, "admin"));
        assertEquals("REGISTRY_INSECURE_CREDENTIALS", e.violations().getFirst().code());
        assertTrue(repo.remote().read("secrets/registry/reg.example.hr.age").isEmpty());

        creds.put("reg.example.hr", new Creds("ana", "tajna"), false, "admin");
        e = assertThrows(ValidationException.class, () -> creds.put("reg.example.hr", null, true, "admin"));
        assertEquals("REGISTRY_INSECURE_CREDENTIALS", e.violations().getFirst().code());
        assertFalse(creds.insecure("reg.example.hr"));

        creds.deleteCredentials("reg.example.hr", "admin");
        assertEquals(List.of(new RegistryView("reg.example.hr", false, false)), creds.list());
        creds.put("reg.example.hr", null, true, "admin");
        assertTrue(creds.insecure("REG.example.hr"));
    }

    @Test
    void deleteCredentialsKeepsEntry() {
        creds.put("ghcr.io", new Creds("ana", "tajna"), false, "admin");
        creds.deleteCredentials("ghcr.io", "admin");
        var remote = repo.remote();
        assertTrue(remote.read("secrets/registry/ghcr.io.age").isEmpty());
        assertEquals(List.of(new RegistryView("ghcr.io", false, false)), creds.list());
        assertEquals(Optional.empty(), creds.get("ghcr.io"));
        assertTrue(remote.log(1, null).getFirst().message().startsWith("registry: ghcr.io"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> creds.deleteCredentials("ghcr.io", "admin"));
    }

    @Test
    void deleteRemovesEntryAndSecret() {
        creds.put("ghcr.io", new Creds("ana", "tajna"), false, "admin");
        creds.delete("ghcr.io", "admin");
        var remote = repo.remote();
        assertTrue(remote.read("secrets/registry/ghcr.io.age").isEmpty());
        String cluster = new String(remote.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(cluster.contains("registries"), cluster);
        assertEquals(List.of(), creds.list());
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> creds.delete("ghcr.io", "admin"));
    }

    @Test
    void invalidHostsRejected() {
        for (String bad : List.of("../x", "a/b", "-x.io", "x..io", "", "host:99999x", "ex ample.io")) {
            assertThrows(ValidationException.class, () -> creds.put(bad, null, true, "admin"), bad);
        }
        assertEquals("docker.io", RegistryCredentials.normalizeHost("index.docker.io"));
        assertEquals("docker.io", RegistryCredentials.normalizeHost("registry-1.docker.io"));
    }
}
