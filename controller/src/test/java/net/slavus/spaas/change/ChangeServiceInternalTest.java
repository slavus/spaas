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
import net.slavus.spaas.repo.NodeConfig;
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
    void internalServiceNotReferencedStaysOnItsOwnNetwork() {
        for (String node : List.of("n2", "edge")) {
            String svc = "ldap-" + node;
            ServiceSpec spec = new ServiceSpec(svc, node, null, null, new ServiceSpec.Expose("ldap", 389), null, null,
                    null).withInternal(true);
            ChangeResult r = service().save(new ChangeRequest(svc, COMPOSE.getBytes(StandardCharsets.UTF_8), spec,
                    List.of(new EnvEntry("LDAP_ADMIN_PASSWORD", "x", true)), svc + ": nov", true, store.head(), "ana",
                    true));
            assertTrue(r.applied(), r.applyError());
            JGitStore remote = remote();
            ServiceSpec saved = RepoYaml.read(remote.read("services/" + svc + "/app.yml").orElseThrow(),
                    ServiceSpec.class);
            assertTrue(saved.internalOnly());
            assertNull(saved.hostPort(), node);
            ComposeFile compose = ComposeFile.parse(remote.read("services/" + svc + "/compose.yml").orElseThrow());
            // ni wg IP ni mreža edge ni spaas-ldap: interni servis bez ldap.service je samo na svojoj mreži
            assertEquals(List.of(), compose.ports("ldap"), node);
            assertEquals(List.of("internal"), compose.networks("ldap"), node);
            String caddy = new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
            assertFalse(caddy.contains(svc), caddy);
        }
    }

    @Test
    void referencedInternalServiceJoinsOnlySpaasLdap() throws Exception {
        remoteCommit(Map.of("cluster/rbac.yml", RBAC_LDAP));
        store.fetchAndFastForward();

        ChangeResult r = service().save(create(internal("edge", null)));

        assertTrue(r.applied(), r.applyError());
        ComposeFile compose = ComposeFile.parse(remote().read("services/ldap/compose.yml").orElseThrow());
        assertEquals(List.of("internal", "spaas-ldap"), compose.networks("ldap"));
        assertEquals(Map.of("external", true), compose.definitions("networks").get("spaas-ldap"));
        assertFalse(compose.definitions("networks").containsKey("edge"));
        assertEquals(List.of(), compose.ports("ldap"));
        // primjena stvara internu mrežu i spaja kontroler
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("docker network create --internal spaas-ldap")),
                edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("docker network connect spaas-ldap"
                + " spaas-controller-1")), edge.commands().toString());
        // na mreži ostaju samo kontroler i ovaj kontejner (bivši cilj se odspaja)
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("spaas-controller-1|ldap-ldap-1)")),
                edge.commands().toString());

        // na drugom nodeu (nema kontrolera ni mreže) mreža spaas-ldap nestaje; LdapEndpoint takav servis odbija
        byte[] withLdap = remote().read("services/ldap/compose.yml").orElseThrow();
        service().save(new ChangeRequest("ldap", withLdap, internal("n2", null), null, "ldap: n2", false,
                store.head(), "ana"));
        assertEquals(List.of("internal"), ComposeFile.parse(remote().read("services/ldap/compose.yml").orElseThrow())
                .networks("ldap"));
    }

    @Test
    void networkIdentityOnSharedNetworksRefused() {
        String head = store.head();
        for (String[] c : new String[][] {
                {"networks:\n      internal: {}\n      edge: {aliases: [spaas-controller-1]}", "NETWORK_ALIAS_FORBIDDEN"},
                {"networks: [internal, edge]\n    hostname: spaas-controller-1", "NETWORK_IDENTITY_FORBIDDEN"}}) {
            String compose = WEB.replace("networks: [internal, edge]", c[0]);
            ServiceSpec spec = new ServiceSpec("web", "edge", null, "web.test.local", new ServiceSpec.Expose("web", 80),
                    null, null, null);
            String body = compose;
            ValidationException e = assertThrows(ValidationException.class, () -> service().save(new ChangeRequest(
                    "web", body.getBytes(StandardCharsets.UTF_8), spec, List.of(), "web: nov", false, store.head(),
                    "ana", true)), c[1]);
            assertTrue(codes(e).contains(c[1]), c[1] + " " + codes(e));
        }
        assertEquals(head, store.head());

        // servis koji nije ldap.service ne dolazi na spaas-ldap: spremanje mu mrežu uklanja
        String withLdap = WEB.replace("networks: [internal, edge]", "networks: [internal, edge, spaas-ldap]")
                + "  spaas-ldap:\n    external: true\n";
        ServiceSpec spec = new ServiceSpec("web", "edge", null, "web.test.local", new ServiceSpec.Expose("web", 80),
                null, null, null);
        service().save(new ChangeRequest("web", withLdap.getBytes(StandardCharsets.UTF_8), spec, List.of(),
                "web: nov", false, store.head(), "ana", true));
        ComposeFile saved = ComposeFile.parse(remote().read("services/web/compose.yml").orElseThrow());
        assertEquals(List.of("internal", "edge"), saved.networks("web"));
        assertFalse(saved.definitions("networks").containsKey("spaas-ldap"));
        // pravilo validatora za ostale putove (npr. premještanje)
        ServiceSpec internalWeb = spec;
        assertEquals(List.of("LDAP_NETWORK_FORBIDDEN"), net.slavus.spaas.compose.ComposeValidator.networkIdentity(
                ComposeFile.parse(withLdap.getBytes(StandardCharsets.UTF_8)), internalWeb,
                net.slavus.spaas.change.ClusterState.load(store).cluster(),
                net.slavus.spaas.change.ClusterState.load(store).nodes().get("edge"), false).stream()
                .map(Violation::code).toList());
    }

    @Test
    void serviceKeysThatShadowContainerNamesRefused() {
        ClusterState st = ClusterState.load(store);
        NodeConfig edgeNode = st.nodes().get("edge");
        for (String key : List.of("spaas-controller-1", "caddy", "gitea-web-1", "Spaas")) {
            String compose = WEB.replace("  web:\n", "  " + key + ":\n");
            ServiceSpec spec = new ServiceSpec("web", "edge", null, "web.test.local",
                    new ServiceSpec.Expose(key, 80), null, null, null);
            List<String> codes = net.slavus.spaas.compose.ComposeValidator.networkIdentity(
                    ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8)), spec, st.cluster(), edgeNode, false)
                    .stream().map(Violation::code).toList();
            assertTrue(codes.contains("SERVICE_KEY_RESERVED"), key + " " + codes);
            // i primjena s remotea (git push) provjerava isto
            String err = ChangeChecks.violationsForApply("web", spec, compose.getBytes(StandardCharsets.UTF_8), st,
                    Map.of("web", spec), new ChangeChecks.DomainOwnership(Map.of(), java.util.Set.of("web")), null);
            assertTrue(err != null && err.contains(key), key + ": " + err);
        }
        // obična imena (i s jednom crticom) prolaze; isto ime samo na internoj mreži ne smeta
        for (String key : List.of("web", "worker-2", "app")) {
            String compose = WEB.replace("  web:\n", "  " + key + ":\n");
            ServiceSpec spec = new ServiceSpec("web", "edge", null, "web.test.local",
                    new ServiceSpec.Expose(key, 80), null, null, null);
            assertEquals(List.of(), net.slavus.spaas.compose.ComposeValidator.networkIdentity(
                    ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8)), spec, st.cluster(), edgeNode, false),
                    key);
        }
        assertEquals(List.of(), net.slavus.spaas.compose.ComposeValidator.networkIdentity(ComposeFile.parse(
                COMPOSE.replace("  ldap:\n", "  other-svc-1:\n").getBytes(StandardCharsets.UTF_8)),
                internal("edge", null), st.cluster(), edgeNode, false));
    }

    @Test
    void ldapNetworkCommandsCheckInternalAndKeepOnlyTarget() {
        assertTrue(net.slavus.spaas.deploy.ServiceDeployer.LDAP_NETWORK_CREATE.contains("{{.Internal}}"));
        String cleanup = net.slavus.spaas.deploy.ServiceDeployer.ldapNetworkCleanup("ldap-ldap-1");
        assertTrue(cleanup.contains("spaas-controller-1|ldap-ldap-1)"), cleanup);
        assertTrue(cleanup.contains("docker network disconnect -f spaas-ldap"), cleanup);
        // bez cilja ostaje samo kontroler
        assertTrue(net.slavus.spaas.deploy.ServiceDeployer.ldapNetworkCleanup(null)
                .contains("in spaas-controller-1)"));
    }

    static final String RBAC_LDAP = """
            ldap:
              enabled: true
              bindDn: cn=admin,dc=x
              userBase: dc=x
              service: {service: ldap, container: ldap, port: 389}
            """;

    static final String WEB = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                volumes: ["./_data/web:/data"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "0.5", memory: 64M}
            networks:
              internal: {}
              edge:
                external: true
            """;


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
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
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
