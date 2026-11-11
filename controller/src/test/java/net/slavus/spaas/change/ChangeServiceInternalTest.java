package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Interni servis ({@code internal: true}, npr. openldap): objava samo na wg IP-u noda ili mreži edge, bez rute. */
class ChangeServiceInternalTest {

    static final String COMPOSE = """
            services:
              ldap:
                image: vegardit/openldap:2.6.10
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/var:/var/lib/ldap"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "0.5", memory: 256M}
            networks:
              internal: {}
            """;

    static final String PS = """
            {"Service":"ldap","State":"running","Health":""}
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    RecordingExecutor n2;
    AgeKeys.KeyPair age;
    ApplyState applyState;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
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
                "nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n",
                "nodes/n2.yml", "name: n2\naddress: 127.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n",
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when("ps --format json", new ExecResult(0, PS, ""));
        n2 = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""));
    }

    private ChangeService service() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ChangeService(store, node -> node.equals("n2") ? n2 : edge, new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                },
                crypto, age::identity, deployer, new CaddyApplier(), applyState);
    }

    private static ServiceSpec internal(String node, String domain) {
        return new ServiceSpec("ldap", node, null, domain, new ServiceSpec.Expose("ldap", 389), null, null, null)
                .withInternal(true);
    }

    private ChangeRequest create(ServiceSpec spec) {
        return new ChangeRequest("ldap", COMPOSE.getBytes(StandardCharsets.UTF_8), spec,
                List.of(new EnvEntry("LDAP_ADMIN_PASSWORD", "x", true)), "ldap: nov", true, store.head(), "ana", true);
    }

    @Test
    void internalExposePublishesOnWgOnly() {
        ChangeResult r = service().save(create(internal("n2", null)));

        assertTrue(r.applied(), r.applyError());
        JGitStore remote = remote();
        ServiceSpec saved = RepoYaml.read(remote.read("services/ldap/app.yml").orElseThrow(), ServiceSpec.class);
        assertTrue(saved.internalOnly());
        assertNull(saved.domain());
        assertEquals(18000, saved.hostPort());
        ComposeFile compose = ComposeFile.parse(remote.read("services/ldap/compose.yml").orElseThrow());
        assertEquals(List.of("10.10.0.2:18000:389"), compose.ports("ldap"));
        assertEquals(List.of("internal"), compose.networks("ldap"));
        String caddy = new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(caddy.contains("18000"), caddy);
        assertFalse(caddy.contains("ldap"), caddy);
        // app.yml zadržava internal pri izmjeni
        String yml = new String(remote.read("services/ldap/app.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(yml.contains("internal: true"), yml);
    }

    @Test
    void internalOnEdgeJoinsEdgeNetwork() {
        ChangeResult r = service().save(create(internal("edge", null)));

        assertTrue(r.applied(), r.applyError());
        JGitStore remote = remote();
        ServiceSpec saved = RepoYaml.read(remote.read("services/ldap/app.yml").orElseThrow(), ServiceSpec.class);
        assertNull(saved.hostPort());
        ComposeFile compose = ComposeFile.parse(remote.read("services/ldap/compose.yml").orElseThrow());
        assertEquals(List.of(), compose.ports("ldap"));
        assertEquals(List.of("internal", "edge"), compose.networks("ldap"));
        assertTrue(compose.definitions("networks").containsKey("edge"));
        String caddy = new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertFalse(caddy.contains("ldap"), caddy);
    }

    @Test
    void internalNeedsExposeAndNoDomainOrL4() {
        String head = store.head();
        ValidationException withDomain = assertThrows(ValidationException.class,
                () -> service().save(create(internal("edge", "ldap.test.local"))));
        assertTrue(codes(withDomain).contains("INTERNAL_WITH_DOMAIN"), codes(withDomain).toString());

        ServiceSpec noExpose = new ServiceSpec("ldap", "edge", null, null, null, null, null, null).withInternal(true);
        ValidationException e = assertThrows(ValidationException.class, () -> service().save(create(noExpose)));
        assertTrue(codes(e).contains("INTERNAL_NEEDS_EXPOSE"), codes(e).toString());

        ServiceSpec l4 = internal("edge", null).withL4(List.of(new ServiceSpec.L4(636, "tcp", "ldap", 389, "none",
                null, null)));
        ValidationException el4 = assertThrows(ValidationException.class, () -> service().save(create(l4)));
        assertTrue(codes(el4).contains("INTERNAL_WITH_L4"), codes(el4).toString());
        assertEquals(head, store.head());
    }

    private static List<String> codes(ValidationException e) {
        return e.violations().stream().map(Violation::code).toList();
    }

    private String remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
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
            String id = g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call().name();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return id;
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }
}
