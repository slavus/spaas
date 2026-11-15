package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChangeServiceTest {

    static final String COMPOSE = """
            services:
              n8n:
                image: n8nio/n8n:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                volumes: ["./_data/n8n:/home/node/.n8n"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
              db:
                image: postgres:16
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                labels:
                  spaas.backup: postgres
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    static final String PS = """
            {"Service":"n8n","State":"running","Health":""}
            {"Service":"db","State":"running","Health":""}
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    List<String> audits;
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
                "nodes/edge.yml", """
                        name: edge
                        address: 127.0.0.1
                        hostKey: SHA256:x
                        """,
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when("ps --format json", new ExecResult(0, PS, ""));
        audits = new ArrayList<>();
    }

    private ChangeService service(JGitStore git) {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ChangeService(git, node -> edge, audit, crypto, age::identity, deployer, new CaddyApplier(), applyState);
    }

    private static ServiceSpec spec() {
        return new ServiceSpec("n8n", "edge", null, "n8n.test.local", new ServiceSpec.Expose("n8n", 5678), null,
                null, null);
    }

    private static List<EnvEntry> env(String password) {
        return List.of(new EnvEntry("N8N_HOST", "n8n.test.local", false),
                new EnvEntry("POSTGRES_PASSWORD", password, true));
    }

    private ChangeRequest request(String compose, List<EnvEntry> env, boolean apply, String expectedHead) {
        return new ChangeRequest("n8n", compose.getBytes(StandardCharsets.UTF_8), spec(), env, "n8n: test", apply,
                expectedHead, "ana");
    }

    /** Commits and pushes files through an independent clone. */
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

    /** Fresh clone of the remote for checking what was pushed. */
    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }

    @Test
    void newServiceGetsResticPasswordInSameCommitAndEditKeepsIt() {
        ChangeRequest create = new ChangeRequest("n8n", COMPOSE.getBytes(StandardCharsets.UTF_8), spec(), env("a"),
                "n8n: nov", false, store.head(), "ana", true);
        ChangeResult r = service(store).save(create);

        JGitStore remote = remote();
        assertEquals(r.commit(), remote.head());
        byte[] cipher = remote.read("secrets/restic/n8n.age").orElseThrow();
        assertEquals(43, crypto.decrypt(cipher, age.identity()).length);
        assertTrue(remote.log(1, null).get(0).paths().contains("secrets/restic/n8n.age"));

        // izmjena (create=false) ne dira lozinku
        service(store).save(request(COMPOSE, env("b"), false, store.head()));
        assertArrayEquals(cipher, remote().read("secrets/restic/n8n.age").orElseThrow());
    }

    private ChangeService service(JGitStore git, net.slavus.spaas.node.NodeOps ops) {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        return new ChangeService(git, node -> edge, audit, crypto, age::identity, deployer, new CaddyApplier(),
                applyState, null, new ServiceBusy(), ops);
    }

    @Test
    void deployRefusedWhileNodeIsBeingHardened() throws Exception {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = Duration.ofMillis(100);
        ops.claim("edge", "ojačavanje noda (firewall-deny)");
        store.fetchAndFastForward();
        String head = store.head();

        net.slavus.spaas.node.NodeBusyException e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> service(store, ops).save(request(COMPOSE, env("tajna-1"), true, head)));

        assertEquals("ojačavanje noda (firewall-deny)", e.holder());
        assertEquals("edge", e.node());
        assertEquals(head, remote().head(), "ništa nije commitano");
        assertTrue(edge.commands().isEmpty(), edge.commands().toString());
        assertEquals(java.util.Optional.of("ojačavanje noda (firewall-deny)"), ops.busy("edge"));
    }

    @Test
    void applyHoldsNodeOnlyWhileDeploying() {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        java.util.List<String> seen = new java.util.ArrayList<>();
        edge.when(c -> c.contains("up -d"), () -> {
            seen.add(ops.busy("edge").orElse("slobodan"));
            return new ExecResult(0, "", "");
        });

        ChangeResult r = service(store, ops).save(request(COMPOSE, env("tajna-1"), true, store.head()));

        assertTrue(r.applied(), r.applyError());
        assertFalse(seen.isEmpty());
        assertTrue(seen.stream().allMatch("primjena servisa n8n"::equals), seen.toString());
        assertTrue(ops.busy("edge").isEmpty());
    }

    @Test
    void savesCommitsPushesAndApplies() {
        ChangeResult r = service(store).save(request(COMPOSE, env("tajna-1"), true, store.head()));

        assertTrue(r.applied(), r.applyError());
        assertNull(r.applyError());
        JGitStore remote = remote();
        assertEquals(r.commit(), remote.head());
        assertArrayEquals(COMPOSE.getBytes(StandardCharsets.UTF_8),
                remote.read("services/n8n/compose.yml").orElseThrow());
        assertTrue(remote.read("services/n8n/.env.age").isPresent());
        assertTrue(remote.read("services/n8n/.env").isEmpty());
        assertTrue(remote.read("services/n8n/app.yml").isPresent());
        String caddy = new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("n8n.test.local"), caddy);
        assertEquals("ana", remote.log(1, null).get(0).author());
        assertEquals("n8n: test", remote.log(1, null).get(0).message());

        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("up -d")), edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        assertEquals(List.of("ana|servis spremljen|n8n"), audits);
    }

    @Test
    void pkcs12RequestGeneratesP12PasswordSecretAndKeepsIt() {
        String compose = COMPOSE.replace("    labels:\n      spaas.backup: files\n", """
                    labels:
                      spaas.backup: files
                      spaas.tls.name: n8n.test.local
                      spaas.tls.format: pkcs12
                      spaas.tls.dir: /certs
                """).replace("volumes: [\"./_data/n8n:/home/node/.n8n\"]",
                "volumes: [\"./_data/n8n:/home/node/.n8n\", \"./_data/certs/n8n.test.local:/certs:ro\"]");
        assertTrue(compose.contains("spaas.tls.format"), compose);
        ChangeResult r = service(store).save(request(compose, env("tajna-1"), false, store.head()));
        assertNotNull(r.commit());
        EnvFile env = ClusterState.load(remote()).env("n8n", crypto, age.identity());
        EnvEntry p12 = env.entries().stream().filter(e -> e.key().equals("TLS_P12_PASSWORD")).findFirst()
                .orElseThrow(() -> new AssertionError("lozinka nije generirana: " + env.entries()));
        assertTrue(p12.secret());
        assertTrue(p12.value().length() >= 24, p12.value());
        assertFalse(new String(remote().read("services/n8n/compose.yml").orElseThrow(), StandardCharsets.UTF_8)
                .contains(p12.value()));

        // spremanje bez ključa u zahtjevu (npr. stari klijent) ne mijenja lozinku isporučenog p12
        service(store).save(request(compose, env("tajna-1"), false, store.head()));
        EnvFile again = ClusterState.load(remote()).env("n8n", crypto, age.identity());
        assertEquals(p12.value(), again.entries().stream().filter(e -> e.key().equals("TLS_P12_PASSWORD"))
                .findFirst().orElseThrow().value());
    }

    @Test
    void pemRequestDoesNotGenerateP12Password() {
        service(store).save(request(COMPOSE, env("tajna-1"), false, store.head()));
        EnvFile env = ClusterState.load(remote()).env("n8n", crypto, age.identity());
        assertTrue(env.entries().stream().noneMatch(e -> e.key().equals("TLS_P12_PASSWORD")));
    }

    @Test
    void unrelatedSaveKeepsRouteOfServiceInConversion() throws Exception {
        String convertingCompose = """
                services:
                  web:
                    image: nginx:1
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal, edge]
                    ports: ["8080:80"]
                    labels: {spaas.backup: none}
                    deploy: {resources: {limits: {cpus: "1", memory: 256M}}}
                networks:
                  internal: {}
                  edge: {external: true}
                """;
        ServiceSpec app = new ServiceSpec("app", "edge", null, "app.test.local", new ServiceSpec.Expose("web", 80),
                null, null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/opt/app",
                        "myapp", List.of("compose.yml"), List.of("8080:80")));
        String head = remoteCommit(Map.of("services/app/app.yml",
                new String(net.slavus.spaas.repo.RepoYaml.write(app), StandardCharsets.UTF_8),
                "services/app/compose.yml", convertingCompose));

        ChangeResult r = service(store).save(request(COMPOSE, env("x"), true, head));

        assertTrue(r.applied(), r.applyError());
        String caddy = new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("@app host app.test.local"), caddy);
        assertTrue(caddy.contains("reverse_proxy app-web-1:80"), caddy);
        String applied = edge.writes().stream().filter(e -> e.path().endsWith("Caddyfile.new")).reduce((a, b) -> b)
                .map(e -> new String(e.content(), StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(applied.contains("@app host app.test.local"), applied);
    }

    @Test
    void conflictWhenRemoteMovedAndNothingOverwritten() throws Exception {
        String expected = store.head();
        String theirs = remoteCommit(Map.of("README", "drugi klon"));

        ConflictException e = assertThrows(ConflictException.class,
                () -> service(store).save(request(COMPOSE, env("x"), true, expected)));

        assertEquals(theirs, e.currentHead());
        JGitStore remote = remote();
        assertEquals(theirs, remote.head());
        assertTrue(remote.read("services/n8n/compose.yml").isEmpty());
        assertTrue(edge.events().isEmpty());
    }

    @Test
    void invalidEnvEntriesAreViolationsNamingTheKey() {
        String head = store.head();
        record Case(String key, String value) {}
        for (Case c : List.of(new Case("N8N_HOST", "a\nINJECT=1"), new Case("LOŠ KLJUČ", "x"),
                new Case("N8N_HOST", "it's"))) {
            ValidationException e = assertThrows(ValidationException.class, () -> service(store).save(request(COMPOSE,
                    List.of(new EnvEntry(c.key(), c.value(), false)), false, head)));
            assertEquals(List.of("ENV_INVALID"), e.violations().stream().map(Violation::code).toList());
            assertTrue(e.violations().get(0).message().contains(c.key()), e.getMessage());
        }
        assertEquals(head, remote().head());
    }

    @Test
    void domainUsedByAnotherServiceIsRejected() {
        ChangeService svc = service(store);
        ChangeResult first = svc.save(request(COMPOSE, env("x"), false, store.head()));

        ServiceSpec other = new ServiceSpec("drugi", "edge", null, "n8n.test.local", new ServiceSpec.Expose("n8n", 5678),
                null, null, null);
        ValidationException e = assertThrows(ValidationException.class, () -> svc.save(new ChangeRequest("drugi",
                COMPOSE.getBytes(StandardCharsets.UTF_8), other, env("x"), "m", false, first.commit(), "ana")));

        assertEquals(List.of("DOMAIN_DUPLICATE"), e.violations().stream().map(Violation::code).toList());
        assertTrue(e.violations().get(0).message().contains("n8n"), e.getMessage());
        assertEquals(first.commit(), remote().head());
    }

    @Test
    void domainOfManualCaddyfileSiteIsRejected() throws Exception {
        remoteCommit(Map.of("caddy/Caddyfile", "# --- ručno ---\nN8N.test.local, b.example.org {\n\trespond ok\n}\n"));
        store.fetchAndFastForward();
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service(store).save(request(COMPOSE, env("x"), false, head)));

        assertEquals(List.of("DOMAIN_IN_MANUAL"), e.violations().stream().map(Violation::code).toList());
        assertTrue(e.violations().get(0).message().contains("ručn"), e.getMessage());
        assertEquals(head, remote().head());
    }

    @Test
    void caddyfileIsRenderedOnlyFromFullyValidServices() throws Exception {
        ServiceSpec good = new ServiceSpec("dobar", "edge", null, "dobar.test.local",
                new ServiceSpec.Expose("n8n", 5678), null, null, null);
        ServiceSpec bad = new ServiceSpec("los", "edge", null, "los.test.local",
                new ServiceSpec.Expose("n8n", 5678), null, null, null);
        String head = remoteCommit(Map.of(
                "services/dobar/app.yml", new String(RepoYaml.write(good), StandardCharsets.UTF_8),
                "services/dobar/compose.yml", COMPOSE,
                "services/los/app.yml", new String(RepoYaml.write(bad), StandardCharsets.UTF_8),
                "services/los/compose.yml", COMPOSE.replace("unless-stopped", "always")));

        service(store).save(request(COMPOSE, env("x"), false, head));

        String caddy = new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("n8n.test.local"), caddy);
        assertTrue(caddy.contains("dobar.test.local"), caddy);
        assertFalse(caddy.contains("los.test.local"), caddy);
    }

    @Test
    void savingUnrelatedServiceKeepsDomainOwnerRouteInCommittedCaddyfile() throws Exception {
        applyState.replaceDomainOwners(Map.of("x.test.local", "alfa"));
        ServiceSpec alfa = new ServiceSpec("alfa", "edge", null, "x.test.local",
                new ServiceSpec.Expose("n8n", 5678), null, null, null);
        ServiceSpec beta = new ServiceSpec("beta", "edge", null, "x.test.local",
                new ServiceSpec.Expose("n8n", 5678), null, null, null);
        String head = remoteCommit(Map.of(
                "services/alfa/app.yml", new String(RepoYaml.write(alfa), StandardCharsets.UTF_8),
                "services/alfa/compose.yml", COMPOSE,
                "services/beta/app.yml", new String(RepoYaml.write(beta), StandardCharsets.UTF_8),
                "services/beta/compose.yml", COMPOSE));

        service(store).save(request(COMPOSE, env("x"), false, head));

        String caddy = new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("@alfa host x.test.local"), caddy);
        assertFalse(caddy.contains("@beta"), caddy);
        assertTrue(caddy.contains("n8n.test.local"), caddy);
    }

    /** „Samo commitaj“ ostavlja trajnu oznaku „commitano, nije primijenjeno“; uspješna primjena je briše. */
    @Test
    void commitOnlyIsMarkedNotAppliedUntilApplied() {
        ChangeResult r = service(store).save(request(COMPOSE, env("x"), false, store.head()));

        assertEquals(java.util.Optional.of(r.commit()), applyState.commitOnly("n8n"));
        assertEquals(Set.of("n8n"), applyState.commitOnlyServices());

        service(store).save(request(COMPOSE, env("y"), true, store.head()));
        assertTrue(applyState.commitOnly("n8n").isEmpty());
    }

    @Test
    void successfulCaddyApplyRecordsDomainOwners() {
        service(store).save(request(COMPOSE, env("x"), true, store.head()));

        assertEquals(Map.of("n8n.test.local", "n8n"), applyState.domainOwners());
    }

    @Test
    void createRejectsExistingServiceAndCommitsNothing() {
        ChangeService svc = service(store);
        ChangeRequest create = new ChangeRequest("n8n", COMPOSE.getBytes(StandardCharsets.UTF_8), spec(), env("x"),
                "n8n: novi", false, store.head(), "ana", true);
        ChangeResult first = svc.save(create);

        ChangeRequest again = new ChangeRequest("n8n", COMPOSE.replace("1.0", "2.0").getBytes(StandardCharsets.UTF_8),
                spec(), env("y"), "n8n: novi", false, first.commit(), "ana", true);
        ValidationException e = assertThrows(ValidationException.class, () -> svc.save(again));

        assertEquals(List.of("SERVICE_EXISTS"), e.violations().stream().map(Violation::code).toList());
        assertTrue(e.violations().get(0).message().contains("Servis već postoji"), e.getMessage());
        assertEquals(first.commit(), remote().head());
        assertEquals(first.commit(), store.head());
    }

    @Test
    void createRejectsVerifyProjectNameOfExistingService() {
        ChangeService svc = service(store);
        ChangeResult first = svc.save(new ChangeRequest("n8n", COMPOSE.getBytes(StandardCharsets.UTF_8), spec(),
                env("x"), "n8n: novi", false, store.head(), "ana", true));
        ServiceSpec verify = new ServiceSpec("n8n-verify", "edge", null, null, null, null, null, null);

        ValidationException e = assertThrows(ValidationException.class, () -> svc.save(new ChangeRequest(
                "n8n-verify", COMPOSE.getBytes(StandardCharsets.UTF_8), verify, env("x"), "n8n-verify: novi", false,
                first.commit(), "ana", true)));

        assertEquals(List.of("SERVICE_NAME_RESERVED"), e.violations().stream().map(Violation::code).toList());
        assertTrue(e.violations().get(0).message().contains("n8n"), e.getMessage());
        assertEquals(first.commit(), remote().head());
    }

    /** Nova instalacija drži kontroler u /apps/spaas i Caddy u /apps/caddy, uz servise: ta imena su rezervirana. */
    @Test
    void createRejectsControllerAndCaddyDirNames() {
        ChangeService svc = service(store);
        for (String name : List.of("spaas", "caddy")) {
            ServiceSpec s = new ServiceSpec(name, "edge", null, null, null, null, null, null);
            ValidationException e = assertThrows(ValidationException.class, () -> svc.save(new ChangeRequest(
                    name, COMPOSE.getBytes(StandardCharsets.UTF_8), s, env("x"), name + ": novi", false,
                    store.head(), "ana", true)));
            assertEquals(List.of("SERVICE_NAME_RESERVED"), e.violations().stream().map(Violation::code).toList());
        }
    }

    @Test
    void divergedLocalCommitIsDiscardedAuditedAndSaveContinues() throws Exception {
        String stray = store.commit(Map.of("lokalno.txt", "x".getBytes(StandardCharsets.UTF_8)), java.util.Set.of(),
                "nepushan", "ana");
        String theirs = remoteCommit(Map.of("README", "drugi klon"));

        ChangeResult r = service(store).save(request(COMPOSE, env("x"), false, theirs));

        assertEquals(r.commit(), remote().head());
        assertEquals(theirs, remote().log(2, null).get(1).id());
        assertTrue(store.read("lokalno.txt").isEmpty(), "razišli lokalni commit je odbačen");
        assertEquals(List.of("ana|lokalni commit odbačen|" + stray, "ana|servis spremljen|n8n"), audits);
    }

    @Test
    void divergedWithStaleExpectedHeadIsConflictThenNextSaveSucceeds() throws Exception {
        String stray = store.commit(Map.of("lokalno.txt", "x".getBytes(StandardCharsets.UTF_8)), java.util.Set.of(),
                "nepushan", "ana");
        String theirs = remoteCommit(Map.of("README", "drugi klon"));

        ConflictException e = assertThrows(ConflictException.class,
                () -> service(store).save(request(COMPOSE, env("x"), false, stray)));
        assertEquals(theirs, e.currentHead());

        ChangeResult r = service(store).save(request(COMPOSE, env("x"), false, e.currentHead()));
        assertEquals(r.commit(), remote().head());
    }

    @Test
    void pushRejectedResetsLocalCommitAndConflicts() throws Exception {
        String[] theirs = new String[1];
        JGitStore racing = new JGitStore(tmp.resolve("racing"), remoteUrl, null) {
            @Override
            public synchronized void push() throws PushRejectedException {
                try {
                    theirs[0] = remoteCommit(Map.of("README", "utrka"));
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
                super.push();
            }
        };
        String before = racing.head();

        assertThrows(ConflictException.class,
                () -> service(racing).save(request(COMPOSE, env("x"), true, before)));

        assertEquals(theirs[0], remote().head());
        assertTrue(racing.read("services/n8n/compose.yml").isEmpty(), "lokalni commit mora biti poništen");
        assertFalse(Files.exists(tmp.resolve("racing/services/n8n/compose.yml")));
        assertTrue(edge.events().isEmpty());
        assertTrue(audits.isEmpty());
    }

    @Test
    void validationFailureMakesNoCommit() {
        String head = store.head();
        String bad = COMPOSE.replace("restart: unless-stopped\n    env_file: [.env]\n    networks: [internal, edge]",
                "restart: always\n    env_file: [.env]\n    networks: [internal, edge]");
        assertNotEquals(COMPOSE, bad);

        ValidationException e = assertThrows(ValidationException.class,
                () -> service(store).save(request(bad, env("x"), true, head)));

        assertTrue(e.violations().stream().anyMatch(v -> v.code().equals("RESTART_POLICY")), e.violations()::toString);
        assertEquals(head, store.head());
        assertEquals(head, remote().head());
        assertTrue(edge.events().isEmpty());
    }

    @Test
    void preChecksRejectBeforeValidation() {
        String head = store.head();
        ChangeService svc = service(store);
        byte[] compose = COMPOSE.getBytes(StandardCharsets.UTF_8);
        ServiceSpec base = spec();

        record Case(ServiceSpec spec, String code) {}
        List<Case> cases = List.of(
                new Case(new ServiceSpec("drugi", "edge", null, base.domain(), base.expose(), null, null, null),
                        "NAME_MISMATCH"),
                new Case(new ServiceSpec("n8n", "nema", null, base.domain(), base.expose(), null, null, null),
                        "NODE_NOT_FOUND"),
                new Case(new ServiceSpec("n8n", "edge", null, base.domain(), null, null, null, null),
                        "EXPOSE_MISSING"));
        for (Case c : cases) {
            ValidationException e = assertThrows(ValidationException.class, () -> svc.save(
                    new ChangeRequest("n8n", compose, c.spec(), env("x"), "", false, head, "ana")));
            assertEquals(List.of(c.code()), e.violations().stream().map(Violation::code).toList());
        }
        assertEquals(head, store.head());
    }

    @Test
    void saveRejectsUnmanagedService() throws Exception {
        remoteCommit(Map.of("services/n8n/app.yml", """
                name: n8n
                node: edge
                adoption: {state: unmanaged, sourceDir: /apps/n8n, project: n8n, composeFiles: [compose.yml]}
                """));
        store.fetchAndFastForward();
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> service(store).save(request(COMPOSE, env("x"), false, head)));
        assertEquals(List.of("SERVICE_UNMANAGED"), e.violations().stream().map(Violation::code).toList());
        assertEquals("Servis je preuzet i nije usklađen. Najprije ga uskladi.", e.violations().get(0).message());
        assertEquals(head, store.head());
    }

    // ---- servisi na ne-edge nodeu (WireGuard) ----

    private RecordingExecutor n2;

    private void addN2(String wgIp) throws Exception {
        remoteCommit(Map.of("nodes/n2.yml", """
                name: n2
                address: 127.0.0.2
                hostKey: SHA256:y
                """ + (wgIp == null ? "" : "wgIp: " + wgIp + "\n")));
        store.fetchAndFastForward();
        n2 = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""));
    }

    private ChangeService serviceWithN2() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ChangeService(store, node -> node.equals("n2") ? n2 : edge, new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                },
                crypto, age::identity, deployer, new CaddyApplier(), applyState);
    }

    private ChangeRequest onN2(String svc, String domain, Integer hostPort, boolean create) {
        ServiceSpec spec = new ServiceSpec(svc, "n2", null, domain, new ServiceSpec.Expose("n8n", 5678), hostPort,
                null, null);
        return new ChangeRequest(svc, COMPOSE.getBytes(StandardCharsets.UTF_8), spec, env("x"), svc + ": nov", true,
                store.head(), "ana", create);
    }

    @Test
    void serviceOnNonEdgeNodeGetsHostPortAndWgPublish() throws Exception {
        addN2("10.10.0.2");

        ChangeResult r = serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true));

        assertTrue(r.applied(), r.applyError());
        JGitStore remote = remote();
        ServiceSpec saved = RepoYaml.read(remote.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(18000, saved.hostPort());
        var compose = net.slavus.spaas.compose.ComposeFile.parse(remote.read("services/n8n/compose.yml").orElseThrow());
        assertEquals(List.of("10.10.0.2:18000:5678"), compose.ports("n8n"));
        assertEquals(List.of("internal"), compose.networks("n8n"));
        assertFalse(compose.definitions("networks").containsKey("edge"));
        // deploy na n2 (bez mreže edge), Caddy na edgeu
        assertTrue(n2.commands().stream().anyMatch(c -> c.contains("up -d")), n2.commands().toString());
        assertTrue(n2.commands().stream().noneMatch(c -> c.contains("network")), n2.commands().toString());
        assertTrue(n2.commands().stream().noneMatch(c -> c.contains("caddy")), n2.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("n8n")), edge.commands().toString());
        byte[] deployed = n2.writes().stream().filter(w -> w.path().equals("/services/n8n/compose.yml"))
                .findFirst().orElseThrow().content();
        assertArrayEquals(remote.read("services/n8n/compose.yml").orElseThrow(), deployed);

        // kasnije spremanje zadržava hostPort iz app.yml i ne mijenja compose
        byte[] committed = remote.read("services/n8n/compose.yml").orElseThrow();
        ChangeRequest edit = new ChangeRequest("n8n", committed, onN2("n8n", "n8n.test.local", null, false).spec(),
                null, "n8n: izmjena", false, store.head(), "ana");
        serviceWithN2().save(edit);
        JGitStore after = remote();
        assertEquals(18000, RepoYaml.read(after.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class)
                .hostPort());
        assertArrayEquals(committed, after.read("services/n8n/compose.yml").orElseThrow());

        // drugi servis na istom nodeu dobiva sljedeći port, a zahtjev ne može podmetnuti tuđi port
        serviceWithN2().save(onN2("n9n", "n9n.test.local", 18000, true));
        assertEquals(18001, RepoYaml.read(remote().read("services/n9n/app.yml").orElseThrow(), ServiceSpec.class)
                .hostPort());
    }

    @Test
    void caddyUpstreamUsesWgAddress() throws Exception {
        addN2("10.10.0.2");

        serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true));

        String caddy = new String(remote().read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("reverse_proxy 10.10.0.2:18000"), caddy);
    }

    @Test
    void nodeWithoutWgIpRejectedForDomain() throws Exception {
        addN2(null);
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class,
                () -> serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true)));

        assertEquals(List.of("NODE_NO_WG"), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, store.head());
        assertTrue(n2.events().isEmpty());
    }

    @Test
    void nodeInProvisioningRejectsManagedDeploy() throws Exception {
        addN2("10.10.0.2");
        for (String yml : List.of("provisioning: running\n", "provisioning: failed\nprovisioningStep: docker\n")) {
            remoteCommit(Map.of("nodes/n2.yml", "name: n2\naddress: 127.0.0.2\nhostKey: SHA256:y\n"
                    + "wgIp: 10.10.0.2\n" + yml));
            store.fetchAndFastForward();
            String head = store.head();

            ValidationException e = assertThrows(ValidationException.class,
                    () -> serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true)));

            assertEquals(List.of("NODE_PROVISIONING"), e.violations().stream().map(Violation::code).toList(), yml);
            assertTrue(e.violations().get(0).message().contains("n2"), e.violations().get(0).message());
            assertEquals(head, store.head());
            assertTrue(n2.events().isEmpty());
        }
    }

    @Test
    void serviceWithoutDomainOnNodeWithoutWgIsAllowedAndLeavesEdgeNetwork() throws Exception {
        addN2(null);

        ChangeResult r = serviceWithN2().save(onN2("n8n", null, null, true));

        assertTrue(r.applied(), r.applyError());
        JGitStore remote = remote();
        assertNull(RepoYaml.read(remote.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
        var compose = net.slavus.spaas.compose.ComposeFile.parse(remote.read("services/n8n/compose.yml").orElseThrow());
        assertEquals(List.of(), compose.ports("n8n"));
        assertEquals(List.of("internal"), compose.networks("n8n"));
        assertFalse(compose.definitions("networks").containsKey("edge"));
    }

    @Test
    void existingEdgeServicesUnchanged() throws Exception {
        addN2("10.10.0.2");
        ServiceSpec withPort = new ServiceSpec("n8n", "edge", null, "n8n.test.local",
                new ServiceSpec.Expose("n8n", 5678), null, null, null);

        ChangeResult r = serviceWithN2().save(new ChangeRequest("n8n", COMPOSE.getBytes(StandardCharsets.UTF_8),
                withPort, env("x"), "n8n: nov", true, store.head(), "ana", true));

        assertTrue(r.applied(), r.applyError());
        JGitStore remote = remote();
        assertArrayEquals(COMPOSE.getBytes(StandardCharsets.UTF_8), remote.read("services/n8n/compose.yml").orElseThrow());
        assertNull(RepoYaml.read(remote.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
        String caddy = new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("reverse_proxy n8n-n8n-1:5678"), caddy);
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("docker network create edge")),
                edge.commands().toString());
        assertTrue(n2.events().isEmpty());
    }

    @Test
    void duplicateHostPortOnNodeIsRejected() throws Exception {
        addN2("10.10.0.2");
        ServiceSpec a = new ServiceSpec("app-a", "n2", null, "a.test.local", new ServiceSpec.Expose("n8n", 5678), 18000,
                null, null);
        ServiceSpec b = new ServiceSpec("app-b", "n2", null, "b.test.local", new ServiceSpec.Expose("n8n", 5678), 18000,
                null, null);
        remoteCommit(Map.of("services/app-a/app.yml", new String(RepoYaml.write(a), StandardCharsets.UTF_8),
                "services/app-b/app.yml", new String(RepoYaml.write(b), StandardCharsets.UTF_8)));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> serviceWithN2().save(onN2("app-a", "a.test.local", null, false)));

        assertEquals(List.of("HOST_PORT_DUPLICATE"), e.violations().stream().map(Violation::code).toList());
    }

    @Test
    void hostPortReallocatedOnMoveToAnotherNode() throws Exception {
        addN2("10.10.0.2");
        remoteCommit(Map.of("nodes/n3.yml", """
                name: n3
                address: 127.0.0.3
                hostKey: SHA256:z
                wgIp: 10.10.0.3
                """));
        store.fetchAndFastForward();
        serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true));
        ServiceSpec x = new ServiceSpec("svc-x", "n3", null, "x.test.local", new ServiceSpec.Expose("n8n", 5678), null,
                null, null);
        serviceWithN2().save(new ChangeRequest("svc-x", COMPOSE.getBytes(StandardCharsets.UTF_8), x, env("x"), "x", false,
                store.head(), "ana", true));
        assertEquals(18000, RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class)
                .hostPort());

        ServiceSpec moved = new ServiceSpec("n8n", "n3", null, "n8n.test.local", new ServiceSpec.Expose("n8n", 5678),
                18000, null, null);
        serviceWithN2().save(new ChangeRequest("n8n", remote().read("services/n8n/compose.yml").orElseThrow(), moved,
                null, "n8n: n3", false, store.head(), "ana"));

        JGitStore r = remote();
        assertEquals(18001, RepoYaml.read(r.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
        assertEquals(List.of("10.10.0.3:18001:5678"),
                net.slavus.spaas.compose.ComposeFile.parse(r.read("services/n8n/compose.yml").orElseThrow())
                        .ports("n8n"));
    }

    /**
     * hostPort iz zahtjeva (API) se nikad ne uzima: servis bez domene ga ne dobiva, a servis s domenom dobiva
     * dodijeljeni iz HostPorts, ne traženi.
     */
    @Test
    void clientSuppliedHostPortIsIgnored() throws Exception {
        addN2("10.10.0.2");
        ServiceSpec noDomain = new ServiceSpec("n8n", "n2", null, null, new ServiceSpec.Expose("n8n", 5678), 18005,
                null, null);
        serviceWithN2().save(new ChangeRequest("n8n", COMPOSE.getBytes(StandardCharsets.UTF_8), noDomain, env("x"),
                "n8n", false, store.head(), "ana", true));
        JGitStore r = remote();
        assertNull(RepoYaml.read(r.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
        assertEquals(List.of(), net.slavus.spaas.compose.ComposeFile
                .parse(r.read("services/n8n/compose.yml").orElseThrow()).ports("n8n"));

        ServiceSpec withDomain = new ServiceSpec("svc-y", "n2", null, "y.test.local",
                new ServiceSpec.Expose("n8n", 5678), 9999, null, null);
        serviceWithN2().save(new ChangeRequest("svc-y", COMPOSE.getBytes(StandardCharsets.UTF_8), withDomain,
                env("x"), "y", false, store.head(), "ana", true));
        assertEquals(18000, RepoYaml.read(remote().read("services/svc-y/app.yml").orElseThrow(), ServiceSpec.class)
                .hostPort(), "dodijeljen iz hostPortStart, ne traženi 9999");
    }

    /**
     * Interni kanal (kopija vraćanja): novi servis bez domene dobiva hostPort iz HostPorts pod RepoLockom, u istom
     * koraku kao commit, i objavu samo na wg IP-u; traženi hostPort se i dalje ne uzima.
     */
    @Test
    void internalPublishWithoutDomainAllocatesUnderLock() throws Exception {
        addN2("10.10.0.2");
        serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true));
        ServiceSpec copy = new ServiceSpec("copy", "n2", null, null, new ServiceSpec.Expose("n8n", 5678), 18000,
                null, null);

        serviceWithN2().save(new ChangeRequest("copy", COMPOSE.getBytes(StandardCharsets.UTF_8), copy, env("x"),
                "copy", false, store.head(), "ana", true, true));

        JGitStore r = remote();
        assertEquals(18001, RepoYaml.read(r.read("services/copy/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
        assertEquals(List.of("10.10.0.2:18001:5678"), net.slavus.spaas.compose.ComposeFile
                .parse(r.read("services/copy/compose.yml").orElseThrow()).ports("n8n"));
    }

    @Test
    void longSyntaxPortsOfExposedContainerAreReplaced() throws Exception {
        addN2("10.10.0.2");
        String longSyntax = COMPOSE.replace("    networks: [internal, edge]\n",
                "    networks: [internal, edge]\n    ports:\n      - target: 5678\n        published: \"8080\"\n");

        ServiceSpec spec = onN2("n8n", "n8n.test.local", null, true).spec();
        serviceWithN2().save(new ChangeRequest("n8n", longSyntax.getBytes(StandardCharsets.UTF_8), spec, env("x"),
                "n8n", false, store.head(), "ana", true));

        assertEquals(List.of("10.10.0.2:18000:5678"), net.slavus.spaas.compose.ComposeFile
                .parse(remote().read("services/n8n/compose.yml").orElseThrow()).ports("n8n"));
    }

    @Test
    void portsPublishedByAdoptedSourceComposeAreNotAllocated() throws Exception {
        addN2("10.10.0.2");
        ServiceSpec old = new ServiceSpec("old", "n2", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/old", "old",
                        List.of("compose.yml"), List.of()));
        remoteCommit(Map.of("services/old/app.yml", new String(RepoYaml.write(old), StandardCharsets.UTF_8),
                "services/old/source/compose.yml", """
                        services:
                          web:
                            image: nginx:1.27
                            ports: ["18000:80", {target: 81, published: "18001"}]
                        """));
        store.fetchAndFastForward();

        serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true));

        assertEquals(18002, RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class)
                .hostPort());
    }

    @Test
    void edgeServiceHostPortIsCleared() throws Exception {
        ServiceSpec withPort = new ServiceSpec("n8n", "edge", null, "n8n.test.local",
                new ServiceSpec.Expose("n8n", 5678), 18005, null, null);

        service(store).save(new ChangeRequest("n8n", COMPOSE.getBytes(StandardCharsets.UTF_8), withPort, env("x"),
                "n8n", false, store.head(), "ana", true));

        assertNull(RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
    }

    @Test
    void newRemoteServiceInSwarmGetsOverlayAndHostPort() throws Exception {
        addN2("10.10.0.2");
        remoteCommit(Map.of("cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                network: swarm
                edgeNode: edge
                allowServicesOnEdge: true
                swarm:
                  clusterId: clu1
                  members: [n2]
                """));
        store.fetchAndFastForward();

        ChangeResult r = serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true));

        assertTrue(r.applied(), r.applyError());
        JGitStore remote = remote();
        ServiceSpec saved = RepoYaml.read(remote.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        // hostPort ostaje i u Swarm načinu (povratak na WireGuard bez gubitka)
        assertEquals(18000, saved.hostPort());
        var compose = net.slavus.spaas.compose.ComposeFile.parse(remote.read("services/n8n/compose.yml").orElseThrow());
        assertEquals(List.of("internal", "spaas-overlay"), compose.networks("n8n"));
        assertEquals(List.of("10.10.0.2:18000:5678"), compose.ports("n8n"));
        assertEquals(List.of("internal"), compose.networks("db"));
        assertFalse(compose.definitions("networks").containsKey("edge"));
        assertEquals(Map.of("external", true), compose.definitions("networks").get("spaas-overlay"));
        String caddy = new String(remote.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("reverse_proxy n8n-n8n-1:5678\n"), caddy);

        // kasnije spremanje ne mijenja compose
        byte[] committed = remote.read("services/n8n/compose.yml").orElseThrow();
        serviceWithN2().save(new ChangeRequest("n8n", committed, onN2("n8n", "n8n.test.local", null, false).spec(),
                null, "n8n: izmjena", false, store.head(), "ana"));
        assertArrayEquals(committed, remote().read("services/n8n/compose.yml").orElseThrow());
    }

    /** Swarm: servis s domenom na ne-edge nodeu koji još nije u swarmu se ne sprema (overlay tamo ne postoji). */
    @Test
    void nodeNotInSwarmRejected() throws Exception {
        addN2("10.10.0.2");
        remoteCommit(Map.of("cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                network: swarm
                edgeNode: edge
                allowServicesOnEdge: true
                swarm:
                  clusterId: clu1
                """));
        store.fetchAndFastForward();
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class,
                () -> serviceWithN2().save(onN2("n8n", "n8n.test.local", null, true)));

        assertEquals(List.of("NODE_NOT_IN_SWARM"), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, store.head());
        assertTrue(n2.commands().isEmpty());
    }

    @Test
    void edgeServicesDisabledIsRejected() throws Exception {
        remoteCommit(Map.of("cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                edgeNode: edge
                allowServicesOnEdge: false
                """));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service(store).save(request(COMPOSE, env("x"), false, store.head())));

        assertEquals(List.of("EDGE_SERVICES_DISABLED"), e.violations().stream().map(Violation::code).toList());
    }

    @Test
    void nullSecretKeepsOldValue() {
        ChangeService svc = service(store);
        ChangeResult first = svc.save(request(COMPOSE, env("stara-lozinka"), false, store.head()));

        ChangeResult second = svc.save(request(COMPOSE, List.of(
                new EnvEntry("N8N_HOST", "novi.test.local", false),
                new EnvEntry("POSTGRES_PASSWORD", null, true)), false, first.commit()));

        assertNotEquals(first.commit(), second.commit());
        JGitStore remote = remote();
        assertEquals(second.commit(), remote.head());
        byte[] cipher = remote.read("services/n8n/.env.age").orElseThrow();
        EnvFile env = EnvFile.parse(crypto.decrypt(cipher, age.identity()));
        assertEquals(List.of(new EnvEntry("N8N_HOST", "novi.test.local", false),
                new EnvEntry("POSTGRES_PASSWORD", "stara-lozinka", true)), env.entries());
        assertFalse(second.applied());
        assertNull(second.applyError());
        assertTrue(edge.events().isEmpty());
    }

    @Test
    void applyFailureKeepsCommitAndReportsError() {
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when(" pull", new ExecResult(1, "", "manifest unknown"));

        ChangeResult r = service(store).save(request(COMPOSE, env("x"), true, store.head()));

        assertFalse(r.applied());
        assertTrue(r.applyError().contains("manifest unknown"), r.applyError());
        assertEquals(r.commit(), remote().head());
        assertTrue(remote().read("services/n8n/compose.yml").isPresent());
        assertFalse(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), "Caddy se preskače");
        assertEquals(List.of("ana|servis spremljen|n8n"), audits);
    }

    @Test
    void saveBeforeCaddyTakeoverCommitsAndLeavesCaddyPending() {
        edge = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""));

        ChangeResult r = service(store).save(request(COMPOSE, env("x"), true, store.head()));

        assertFalse(r.applied());
        assertTrue(r.applyError().contains("Caddy nije preuzet"), r.applyError());
        assertEquals(r.commit(), remote().head(), "spremanje i dalje commita");
        assertTrue(applyState.caddyPending(), "watcher primjenjuje Caddy kad bude preuzet");
        assertFalse(edge.writes().stream().anyMatch(w -> w.path().contains("/caddy/")), edge.writes().toString());
    }

    @Test
    void failedCommitLeavesCleanWorkingCopyAndNextSaveSucceeds() throws Exception {
        Path work = tmp.resolve("failing");
        boolean[] fail = {true};
        JGitStore failing = new JGitStore(work, remoteUrl, null) {
            @Override
            public synchronized String commit(Map<String, byte[]> writes, java.util.Set<String> deletes,
                    String message, String author) {
                if (!fail[0]) return super.commit(writes, deletes, message, author);
                // zapiše i stagea prvu datoteku, pa pukne kao da je disk pun
                var first = writes.entrySet().iterator().next();
                try (Git g = Git.open(work.toFile())) {
                    Path f = work.resolve(first.getKey());
                    Files.createDirectories(f.getParent());
                    Files.write(f, first.getValue());
                    g.add().addFilepattern(first.getKey()).call();
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
                throw new IllegalStateException("disk pun");
            }
        };
        String head = failing.head();

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service(failing).save(request(COMPOSE, env("x"), true, head)));
        assertEquals("disk pun", e.getMessage());

        assertEquals(head, failing.head());
        try (Git g = Git.open(work.toFile())) {
            assertTrue(g.status().call().isClean(), "radna kopija mora biti čista");
        }
        assertFalse(Files.exists(work.resolve("services/n8n/compose.yml")));
        assertTrue(edge.events().isEmpty());
        assertTrue(audits.isEmpty());

        fail[0] = false;
        ChangeResult r = service(failing).save(request(COMPOSE, env("x"), false, head));
        assertEquals(r.commit(), remote().head());
        assertEquals("n8n: test", remote().log(1, null).get(0).message());
    }

    @Test
    void rejectsPathTraversalName() throws Exception {
        String head = store.head();
        ChangeRequest bad = new ChangeRequest("../x", COMPOSE.getBytes(StandardCharsets.UTF_8), spec(), env("x"), "m",
                true, head, "ana");

        assertThrows(IllegalArgumentException.class, () -> service(store).save(bad));

        assertEquals(head, store.head());
        assertFalse(Files.exists(tmp.resolve("x")));
        assertFalse(Files.exists(tmp.resolve("work/services")));
        try (Git g = Git.open(tmp.resolve("work").toFile())) {
            assertTrue(g.status().call().isClean());
        }
        assertTrue(edge.events().isEmpty());
        assertTrue(audits.isEmpty());
    }
}
