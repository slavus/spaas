package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AdoptImportTest {

    static final byte[] BASE = "services:\r\n  web:\r\n    image: alpine\r\n".getBytes(StandardCharsets.UTF_8);
    static final byte[] OVERRIDE = "services:\n  web:\n    ports: ['8080:80']  # komentar\n"
            .getBytes(StandardCharsets.UTF_8);

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    AgeKeys.KeyPair age;
    List<String> audits;
    FileExecutor node;
    String lsJson;
    boolean lsRegistered;

    /** Executor koji servira datoteke iz mape i sve ostalo prosljeđuje bilježniku. */
    static final class FileExecutor implements NodeExecutor {
        final RecordingExecutor rec = new RecordingExecutor();
        final Map<String, byte[]> files = new HashMap<>();
        final List<String> reads = new ArrayList<>();

        @Override
        public ExecResult exec(String command, Duration timeout) {
            return rec.exec(command, timeout);
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, Duration timeout) {
            return rec.exec(command, stdin, timeout);
        }

        @Override
        public void write(String path, byte[] content, String mode) {
            rec.write(path, content, mode);
        }

        @Override
        public Optional<byte[]> read(String path) {
            reads.add(path);
            return Optional.ofNullable(files.get(path));
        }

        @Override
        public void close() {}
    }

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        remoteCommit(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        """,
                "nodes/edge.yml", """
                        name: edge
                        address: 127.0.0.1
                        hostKey: SHA256:x
                        """,
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        audits = new ArrayList<>();
        node = new FileExecutor();
        lsProject("My_App", "/apps/my_app/compose.yml,/apps/my_app/compose.override.yml");
        node.files.put("/apps/my_app/compose.yml", BASE);
        node.files.put("/apps/my_app/compose.override.yml", OVERRIDE);
    }

    private void lsProject(String name, String configFiles) {
        lsJson = "[{\"Name\":\"" + name + "\",\"Status\":\"running(1)\",\"ConfigFiles\":\"" + configFiles
                + "\"}]";
        if (!lsRegistered) {
            lsRegistered = true;
            node.rec.when(c -> c.contains("docker compose ls"), () -> new ExecResult(0, lsJson, ""));
        }
    }

    private AdoptService service() {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        return new AdoptService(store, n -> node, audit, new JaggedAgeCrypto());
    }

    private void remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("other");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check"), remoteUrl, null);
    }

    @Test
    void importsAllComposeFilesVerbatimAndEnvEncrypted() {
        node.files.put("/apps/my_app/.env", "DB_PASSWORD=tajna123\nA=1\n".getBytes(StandardCharsets.UTF_8));

        AdoptService.ImportResult r = service().importProject("edge", "My_App", null, "ana");

        JGitStore remote = remote();
        assertEquals(r.commit(), remote.head());
        assertArrayEquals(BASE, remote.read("services/my-app/source/compose.yml").orElseThrow());
        assertArrayEquals(OVERRIDE, remote.read("services/my-app/source/compose.override.yml").orElseThrow());
        assertTrue(remote.read("services/my-app/source/.env").isEmpty());
        assertTrue(remote.read("services/my-app/.env").isEmpty());
        byte[] cipher = remote.read("services/my-app/source/.env.age").orElseThrow();
        assertFalse(new String(cipher, StandardCharsets.ISO_8859_1).contains("tajna123"));
        EnvFile env = EnvFile.parse(new JaggedAgeCrypto().decrypt(cipher, age.identity()));
        assertEquals(2, env.entries().size());

        ServiceSpec spec = RepoYaml.read(remote.read("services/my-app/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals("edge", spec.node());
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, spec.adoption().state());
        assertEquals("/apps/my_app", spec.adoption().sourceDir());
        assertEquals("My_App", spec.adoption().project());
        assertEquals(List.of("compose.yml", "compose.override.yml"), spec.adoption().composeFiles());
        assertEquals(List.of(), spec.adoption().originalPorts());
        assertEquals(null, spec.domain());
        assertEquals(null, spec.expose());

        assertEquals("my-app: preuzet s edge (nije usklađen)", remote.log(1, null).get(0).message());
        assertEquals("ana", remote.log(1, null).get(0).author());
        assertEquals(List.of("ana|servis preuzet|my-app"), audits);
    }

    @Test
    void importGeneratesResticPasswordInSameCommit() {
        AdoptService.ImportResult r = service().importProject("edge", "My_App", null, "ana");

        JGitStore remote = remote();
        byte[] cipher = remote.read("secrets/restic/my-app.age").orElseThrow();
        assertEquals(43, new JaggedAgeCrypto().decrypt(cipher, age.identity()).length);
        assertEquals(r.commit(), remote.head());
        assertEquals(1, remote.log(5, null).stream().filter(c -> c.message().startsWith("my-app:")).count());
    }

    @Test
    void composeWithLiteralSecretsIsStoredEncrypted() {
        byte[] secret = """
                x-common: &common
                  environment:
                    API_TOKEN: abcdef123
                services:
                  web:
                    <<: *common
                    image: alpine
                    environment:
                      - DB_PASSWORD=hunter22
                      - SHORT_KEY=abc
                      - PG_PASSWORD=${PG_PASS}
                """.getBytes(StandardCharsets.UTF_8);
        node.files.put("/apps/my_app/compose.yml", secret);

        AdoptService.ImportResult r = service().importProject("edge", "My_App", null, "ana");

        JGitStore remote = remote();
        assertTrue(remote.read("services/my-app/source/compose.yml").isEmpty(), "bez tajni u gitu kao tekst");
        byte[] cipher = remote.read("services/my-app/source/compose.yml.age").orElseThrow();
        assertFalse(new String(cipher, StandardCharsets.ISO_8859_1).contains("hunter22"));
        assertArrayEquals(secret, new JaggedAgeCrypto().decrypt(cipher, age.identity()));
        // datoteka bez tajni ostaje čitljiva
        assertArrayEquals(OVERRIDE, remote.read("services/my-app/source/compose.override.yml").orElseThrow());
        assertTrue(remote.read("services/my-app/source/compose.override.yml.age").isEmpty());
        String notes = String.join("\n", r.notes());
        assertTrue(notes.contains("compose.yml") && notes.contains("API_TOKEN") && notes.contains("DB_PASSWORD"),
                notes);
        assertFalse(notes.contains("SHORT_KEY") || notes.contains("PG_PASSWORD"), notes);
        assertFalse(notes.contains("hunter22") || notes.contains("abcdef123"), notes);
        // stanje iz repoa vraća dešifrirani sadržaj
        assertArrayEquals(secret, net.slavus.spaas.change.ClusterState.load(remote)
                .adoptedSource("my-app", "compose.yml", new JaggedAgeCrypto(), age.identity()));
    }

    @Test
    void missingEnvIsFine() {
        AdoptService.ImportResult r = service().importProject("edge", "My_App", null, "ana");

        assertTrue(remote().read("services/my-app/source/.env.age").isEmpty());
        assertTrue(r.notes().isEmpty(), r.notes().toString());
    }

    @Test
    void serviceNameDerivedAndValidated() {
        assertEquals("my-app", AdoptService.deriveName("My_App"));
        assertEquals("a-b-c", AdoptService.deriveName("a.b_c"));
        assertEquals("app", AdoptService.deriveName("-app!-"));

        service().importProject("edge", "My_App", null, "ana");
        assertTrue(remote().read("services/my-app/app.yml").isPresent());

        ValidationException bad = assertThrows(ValidationException.class,
                () -> service().importProject("edge", "My_App", "Neispravno Ime", "ana"));
        assertEquals("SERVICE_NAME_INVALID", bad.violations().get(0).code());
    }

    @Test
    void reservedNamesRejectedExplicitAndDerived() {
        for (String name : List.of("spaas", "caddy")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> service().importProject("edge", "My_App", name, "ana"));
            assertEquals("SERVICE_NAME_RESERVED", e.violations().get(0).code());
        }
        lsProject("spaas_", "/apps/my_app/compose.yml");
        ValidationException derived = assertThrows(ValidationException.class,
                () -> service().importProject("edge", "spaas_", null, "ana"));
        assertEquals("SERVICE_NAME_RESERVED", derived.violations().get(0).code());
        assertTrue(remote().read("services/spaas/app.yml").isEmpty());
    }

    @Test
    void explicitServiceNameIsUsed() {
        service().importProject("edge", "My_App", "moja-app", "ana");

        assertTrue(remote().read("services/moja-app/app.yml").isPresent());
    }

    @Test
    void existingServiceRejected() {
        service().importProject("edge", "My_App", null, "ana");

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().importProject("edge", "My_App", null, "ana"));
        assertEquals("SERVICE_EXISTS", e.violations().get(0).code());
    }

    @Test
    void unknownProjectRejected() {
        ValidationException e = assertThrows(ValidationException.class,
                () -> service().importProject("edge", "nema", null, "ana"));
        assertEquals("PROJECT_NOT_FOUND", e.violations().get(0).code());
    }

    @Test
    void lenientEnvKeepsExportLines() {
        node.files.put("/apps/my_app/.env",
                "export A=1\nB='x'y\nnot a line\nC=\"tri\"\n".getBytes(StandardCharsets.UTF_8));

        AdoptService.ImportResult r = service().importProject("edge", "My_App", null, "ana");

        byte[] cipher = remote().read("services/my-app/source/.env.age").orElseThrow();
        EnvFile env = EnvFile.parse(new JaggedAgeCrypto().decrypt(cipher, age.identity()));
        assertEquals(List.of("A", "C"), env.entries().stream().map(e -> e.key()).toList());
        assertEquals(2, r.notes().size(), r.notes().toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("B")), r.notes().toString());
        assertFalse(r.notes().toString().contains("x'y"));
    }

    @Test
    void composeFileOutsideProjectDirRejected() {
        lsProject("My_App", "/apps/my_app/compose.yml,/etc/other/compose.yml");
        node.files.put("/etc/other/compose.yml", OVERRIDE);

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().importProject("edge", "My_App", null, "ana"));
        assertEquals("COMPOSE_OUTSIDE_PROJECT", e.violations().get(0).code());
        assertTrue(remote().read("services/my-app/app.yml").isEmpty());
    }

    @Test
    void subdirectoryComposeKeepsRelativePath() {
        node.rec.when("docker ps -a", new ExecResult(0, "{\"ID\":\"abc123\"}\n", ""));
        node.rec.when("docker inspect", new ExecResult(0, "[{\"Id\":\"abc123\",\"Name\":\"/my_app-web-1\","
                + "\"Config\":{\"Image\":\"alpine\",\"Labels\":{\"com.docker.compose.project\":\"My_App\","
                + "\"com.docker.compose.service\":\"web\","
                + "\"com.docker.compose.project.working_dir\":\"/apps/my_app\","
                + "\"com.docker.compose.project.config_files\":\"/apps/my_app/deploy/compose.yml\"}},"
                + "\"State\":{\"Status\":\"running\"}}]", ""));
        node.files.put("/apps/my_app/deploy/compose.yml", BASE);

        service().importProject("edge", "My_App", null, "ana");

        JGitStore remote = remote();
        assertArrayEquals(BASE, remote.read("services/my-app/source/deploy/compose.yml").orElseThrow());
        ServiceSpec spec = RepoYaml.read(remote.read("services/my-app/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(List.of("deploy/compose.yml"), spec.adoption().composeFiles());
        assertEquals("/apps/my_app", spec.adoption().sourceDir());
    }

    @Test
    void nodeIsNotModified() {
        node.files.put("/apps/my_app/.env", "A=1\n".getBytes(StandardCharsets.UTF_8));

        service().importProject("edge", "My_App", null, "ana");

        assertTrue(node.rec.writes().isEmpty(), node.rec.writes().toString());
        for (String c : node.rec.commands()) {
            assertTrue(c.startsWith("docker ps") || c.startsWith("docker inspect") || c.startsWith("docker compose ls")
                    || c.startsWith("docker version") || c.startsWith("docker volume ls")
                    || c.startsWith("cat ") || c.startsWith("df ") || c.startsWith("sshd -T")
                    || c.startsWith("ufw status"), c);
        }
        assertTrue(node.reads.contains("/apps/my_app/compose.yml"));
    }
}
