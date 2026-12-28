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
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRouteService;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.sync.RepoWatcher;
import net.slavus.spaas.testsupport.FakeUserCaddy;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Sukob domena s korisnikovim Caddyfileom: pri spremanju se odbija, a kasniji sukob izostavlja samo tu rutu. */
class UserDomainChecksTest {

    static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    FakeUserCaddy user;
    volatile boolean unreachable;
    /** Naredbe nad gatewayom izvršene pod RepoLockom. */
    final List<String> underLock = new ArrayList<>();
    final AtomicInteger clones = new AtomicInteger();
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeEach
    void setUp() throws Exception {
        EdgeCaddyState.reset();
        ExternalRouteService.forgetEdgeFacts();
        applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        push(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        caddy:
                          mode: external
                          container: moj-caddy
                        """,
                "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\n",
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        RecordingExecutor ex = new RecordingExecutor().when(c -> {
            if (RepoLock.heldByCurrentThread()) underLock.add(c);
            return false;
        }, () -> null).when("ps --format json", new ExecResult(0,
                "{\"Service\":\"web\",\"State\":\"running\",\"Health\":\"\"}\n", ""));
        user = new FakeUserCaddy(ex).enabled();
        user.sites.add("Shop.test.local");
        user.sites.add("*.test.local");
    }

    @AfterEach
    void tearDown() {
        EdgeCaddyState.reset();
    }

    private String push(Map<String, String> files) throws Exception {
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
                Files.createDirectories(f.getParent());
                // .env.age je binaran
                Files.writeString(f, e.getValue(), e.getKey().endsWith(".age") ? StandardCharsets.ISO_8859_1
                        : StandardCharsets.UTF_8);
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return g.getRepository().resolve("HEAD").name();
        }
    }

    private void pushService(String name, String domain) throws Exception {
        push(Map.of("services/" + name + "/app.yml", "name: " + name + "\nnode: edge\ndomain: " + domain
                        + "\nexpose: {container: web, port: 80}\n",
                "services/" + name + "/compose.yml", COMPOSE));
        Path envFile = tmp.resolve("env-" + clones.incrementAndGet());
        Files.write(envFile, crypto.encrypt(new EnvFile(List.of()).with("A", "1").serialize(),
                List.of(age.recipient())));
        push(Map.of("services/" + name + "/.env.age", Files.readString(envFile, StandardCharsets.ISO_8859_1)));
    }

    private NodeExecutors executors() {
        return n -> {
            if (unreachable) throw new IllegalStateException("gateway nije dostupan");
            return user.ex;
        };
    }

    private static Audit audit() {
        return new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
    }

    private ServiceDeployer deployer() {
        return new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
    }

    private ChangeService changes() {
        return new ChangeService(store, executors(), audit(), crypto, age::identity, deployer(), new CaddyApplier(),
                applyState);
    }

    private ExternalRouteService routes() {
        return new ExternalRouteService(store, executors(), audit(), applyState, new CaddyApplier(), new NodeOps(),
                new WireguardService(store, executors(), audit()));
    }

    private RepoWatcher watcher() {
        return new RepoWatcher(store, executors(), deployer(), new CaddyApplier(), crypto, age::identity, applyState);
    }

    private ChangeRequest request(String name, String domain, boolean apply) {
        return new ChangeRequest(name, COMPOSE.getBytes(StandardCharsets.UTF_8), new ServiceSpec(name, "edge", null,
                domain, new ServiceSpec.Expose("web", 80), null, null, null), List.of(), "test", apply, store.head(),
                "ana", true);
    }

    private static List<String> codes(ValidationException e) {
        return e.violations().stream().map(Violation::code).toList();
    }

    @Test
    void savingDomainUserHasIsRefused() {
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> changes().save(request("trgovina", "shop.test.local", true)));
        assertEquals(List.of("DOMAIN_IN_USER_CADDY"), codes(e));
        ValidationException r = assertThrows(ValidationException.class, () -> routes().save("nas",
                new ExternalRouteService.RouteRequest("shop.test.local", "http://198.51.100.7:80", false, "direct",
                        null, null, null, false, head), "ana"));
        assertEquals(List.of("DOMAIN_IN_USER_CADDY"), codes(r));
        assertEquals(head, store.head());
    }

    @Test
    void wildcardDoesNotConflict() {
        ChangeResult r = changes().save(request("aplikacija", "app.test.local", true));
        assertTrue(r.applied(), r.applyError());
        assertEquals(List.of("spaas.test.local", "app.test.local"), user.spaasDomains());
        assertTrue(user.loaded.contains("app.test.local"));
        String git = new String(store.read("caddy/external/sites.caddy").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(git.contains("app.test.local {"), git);
        assertTrue(store.read("caddy/Caddyfile").isEmpty());
        assertEquals("aplikacija", applyState.domainOwners().get("app.test.local"));
    }

    @Test
    void routeIsServedByUserCaddy() {
        user.ex.when("hash-password", new ExecResult(0, "$2a$14$" + "a".repeat(53) + "\n", ""));
        user.ex.when("getent", new ExecResult(0, "198.51.100.20   STREAM vps.example.org\n", ""));
        var r = routes().save("vps", new ExternalRouteService.RouteRequest("vps.test.local",
                "http://vps.example.org:80", false, "direct", null, null,
                new ExternalRouteService.BasicAuthRequest("ana", "duga-lozinka-1"), false, store.head()), "ana");
        assertTrue(r.applied(), r.applyError());
        assertEquals(List.of("spaas.test.local", "vps.test.local"), user.spaasDomains());
        // samo naredba caddy u korisnikovu kontejneru; getent iz spaasova imagea u njegovoj mreži
        assertTrue(user.ex.commands().contains("docker exec -i moj-caddy caddy hash-password --algorithm bcrypt"));
        assertTrue(user.ex.commands().stream().anyMatch(c -> c.startsWith("docker run --rm --pull never --network "
                + "container:moj-caddy --entrypoint getent ")), user.ex.commands().toString());
        assertTrue(user.ex.commands().stream().noneMatch(c -> c.contains("exec -T caddy")));
    }

    @Test
    void unreachableGatewayDoesNotBlockSave() {
        unreachable = true;
        ChangeResult r = changes().save(request("aplikacija", "app.test.local", false));
        assertNotNull(r.commit());
        assertFalse(r.applied());
    }

    @Test
    void excludedRouteIsReported() throws Exception {
        pushService("trgovina", "shop.test.local");
        push(Map.of("routes/nas.yml", "name: nas\ndomain: shop.test.local\nupstream: http://198.51.100.7:80\n"
                + "via: direct\n"));
        store.fetchAndFastForward();
        EdgeCaddyState.setUserDomains(Set.of("shop.test.local"));
        ClusterState state = ClusterState.load(store);
        Map<String, String> excluded = new TreeMap<>();
        assertEquals(List.of(), ChangeChecks.renderable(state, state.services(), state::compose,
                new ChangeChecks.DomainOwnership(Map.of(), Set.of()), excluded, null));
        assertEquals(List.of(), ChangeChecks.renderableRoutes(state, List.of(), null, Map.of(), excluded));
        assertTrue(excluded.get("trgovina").contains("tvoj Caddyfile"), excluded.toString());
        assertTrue(excluded.get("route:nas").contains("tvoj Caddyfile"), excluded.toString());
    }

    @Test
    void refreshRunsOutsideRepoLock() throws Exception {
        changes().save(request("aplikacija", "app.test.local", true));
        routes().save("nas", new ExternalRouteService.RouteRequest("nas.test.local", "http://198.51.100.7:80", false,
                "direct", null, null, null, false, store.head()), "ana");
        watcher().sync();
        assertTrue(user.ex.commands().stream().anyMatch(c -> c.contains("caddy adapt")));
        assertTrue(underLock.stream().noneMatch(c -> c.contains("caddy adapt")), underLock.toString());
    }

    @Test
    void routeReturnsWhenUserRemovesSite() throws Exception {
        pushService("trgovina", "shop.test.local");
        pushService("aplikacija", "app.test.local");
        RepoWatcher w = watcher();
        w.sync();
        assertEquals(List.of("spaas.test.local", "app.test.local"), user.spaasDomains());

        user.sites.remove("Shop.test.local");
        w.sync();
        assertEquals(List.of("spaas.test.local", "app.test.local", "shop.test.local"), user.spaasDomains());
        assertNull(w.lastError());

        // korisnik poslije doda blok za domenu koju spaas već poslužuje: sljedeći krug je sam makne
        user.sites.add("app.test.local");
        w.sync();
        assertEquals(List.of("spaas.test.local", "shop.test.local"), user.spaasDomains());

        // bez promjene nema novog učitavanja
        user.ex.events().clear();
        w.sync();
        assertTrue(user.ex.commands().stream().noneMatch(c -> c.contains("caddy reload")),
                user.ex.commands().toString());
    }

    @Test
    void missingRouteReturnsAfterControllerRestart() throws Exception {
        pushService("trgovina", "shop.test.local");
        watcher().sync();
        assertEquals(List.of("spaas.test.local"), user.spaasDomains());
        // korisnik makne blok dok kontroler ne radi
        EdgeCaddyState.reset();
        user.sites.remove("Shop.test.local");
        watcher().sync();
        assertEquals(List.of("spaas.test.local", "shop.test.local"), user.spaasDomains());
    }

    @Test
    void refusedSaveDoesNotHideTheConflict() throws Exception {
        pushService("aplikacija", "app.test.local");
        watcher().sync();
        assertEquals(List.of("spaas.test.local", "app.test.local"), user.spaasDomains());
        user.sites.add("app.test.local");
        assertThrows(ValidationException.class, () -> changes().save(request("trgovina", "shop.test.local", true)));
        watcher().sync();
        assertEquals(List.of("spaas.test.local"), user.spaasDomains());

        // isto za vraćanje rute: spremanje bez primjene ne smije potrošiti promjenu
        user.sites.remove("app.test.local");
        changes().save(request("druga", "druga.test.local", false));
        watcher().sync();
        assertTrue(user.spaasDomains().contains("app.test.local"), user.spaasDomains().toString());
    }

    @Test
    void applyDuringRefreshDoesNotTurnOwnDomainIntoUsers() {
        ClusterState state = ClusterState.load(store);
        user.beforeAdapt = () -> {
            user.beforeAdapt = () -> {};
            byte[] next = (new String(user.file("sites.caddy"), StandardCharsets.UTF_8)
                    + "\nnova.test.local {\n\treverse_proxy x-web-1:80\n}\n").getBytes(StandardCharsets.UTF_8);
            assertTrue(new CaddyApplier().apply(user.ex, "edge", state.nodes().get("edge").basePath(),
                    state.cluster().caddyTarget(), next, Map.of(), true).ok());
        };
        net.slavus.spaas.caddy.ExternalCaddyDomains.refresh(store, executors(), applyState);
        assertFalse(EdgeCaddyState.userDomains().contains("nova.test.local"));
        net.slavus.spaas.caddy.ExternalCaddyDomains.refresh(store, executors(), applyState);
        assertTrue(EdgeCaddyState.userDomains().contains("shop.test.local"));
        assertFalse(EdgeCaddyState.userDomains().contains("nova.test.local"));
    }

    @Test
    void conflictOfAnotherServiceIsNotThisServicesError() throws Exception {
        pushService("prva", "prva.test.local");
        pushService("druga", "druga.test.local");
        watcher().sync();
        user.sites.addAll(List.of("prva.test.local", "druga.test.local"));
        ChangeResult r = changes().save(request("aplikacija", "app.test.local", true));
        assertTrue(r.applied(), r.applyError());
        assertEquals(List.of("spaas.test.local", "app.test.local"), user.spaasDomains());
    }
}
