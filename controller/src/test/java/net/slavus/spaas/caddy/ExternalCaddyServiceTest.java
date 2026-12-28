package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.AdoptService;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.testsupport.BareRemote;
import net.slavus.spaas.testsupport.FakeUserCaddy;
import net.slavus.spaas.testsupport.Jobs;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Uključivanje i isključivanje korisnikova Caddyja nad pravim gitom i lažnim Caddyjem. */
class ExternalCaddyServiceTest {

    static final String CLUSTER = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            allowServicesOnEdge: true
            """;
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
    static final String USER_COMPOSE = "/srv/proxy/compose.yml";

    @TempDir Path tmp;
    BareRemote remote;
    JGitStore store;
    ApplyState applyState;
    FakeUserCaddy user;
    ExternalCaddyService service;
    final JobService jobs = new JobService(silent());

    @BeforeEach
    void setUp() throws Exception {
        EdgeCaddyState.reset();
        applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        remote = new BareRemote(tmp);
        push(Map.of("cluster.yml", CLUSTER, "nodes/edge.yml",
                "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\n",
                "caddy/Caddyfile", "{\n}\n\n" + CaddyfileRenderer.MARKER + "\n", "caddy/conf/staro.caddy", "# staro\n"));
        store = new JGitStore(tmp.resolve("work"), remote.url(), null);
        store.fetchAndFastForward();
        user = new FakeUserCaddy(new RecordingExecutor()).enabled();
        // korisnik je dodao import i učitao ga, a spaas/ još ne postoji
        user.ex.remove(FakeUserCaddy.CONF + "/spaas/sites.caddy").remove(FakeUserCaddy.CONF + "/spaas/global.caddy");
        user.labels = "{\"com.docker.compose.project\":\"proxy\",\"com.docker.compose.project.config_files\":\""
                + USER_COMPOSE + "\"}";
        user.ex.seed(USER_COMPOSE, bytes("services:\n  caddy:\n    networks: [default, edge]\nnetworks:\n  edge:\n"
                + "    external: true\n"));
        service = new ExternalCaddyService(store, n -> user.ex, silent(), applyState, new NodeOps(), jobs);
    }

    @AfterEach
    void tearDown() {
        EdgeCaddyState.reset();
    }

    private static Audit silent() {
        return new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private void push(Map<String, String> files) throws Exception {
        Map<String, byte[]> b = new LinkedHashMap<>();
        files.forEach((k, v) -> b.put(k, bytes(v)));
        remote.push(b, "test");
    }

    private void pushed(Map<String, String> files) throws Exception {
        push(files);
        store.fetchAndFastForward();
    }

    private static Map<String, String> service(String name, String domain, String compose) {
        return Map.of("services/" + name + "/app.yml", "name: " + name + "\nnode: edge\ndomain: " + domain
                + "\nexpose: {container: web, port: 80}\n", "services/" + name + "/compose.yml", compose);
    }

    private List<String> failing() {
        return service.check(FakeUserCaddy.NAME).conditions().stream().filter(c -> !c.ok())
                .map(ExternalCaddyService.Condition::id).toList();
    }

    private Job.Snapshot enable() {
        return Jobs.await(jobs, service.enable(FakeUserCaddy.NAME, "ana")).snapshot();
    }

    private long reloads() {
        return user.ex.commands().stream().filter(c -> c.contains("caddy reload")).count();
    }

    @Test
    void checkNeverReloads() {
        ExternalCaddyService.Check c = service.check(FakeUserCaddy.NAME);
        assertTrue(c.ready(), c.toString());
        assertEquals(0, reloads());
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), user.file("sites.caddy"));
        assertArrayEquals(CaddyfileRenderer.emptyExternal(), user.file("global.caddy"));
        user.ex.writes().forEach(w -> assertTrue(w.path().startsWith(FakeUserCaddy.CONF + "/spaas/"), w.path()));
    }

    @Test
    void probeIsRemovedAfterCheckAndAfterFailure() {
        service.check(FakeUserCaddy.NAME);
        assertEquals(List.of(), user.spaasDomains());
        int[] calls = {0};
        user.beforeAdapt = () -> {
            if (++calls[0] == 2) throw new IllegalStateException("veza prekinuta");
        };
        assertFalse(service.check(FakeUserCaddy.NAME).ready());
        assertTrue(user.ex.writes().stream().anyMatch(w -> new String(w.content(), StandardCharsets.UTF_8)
                .contains("spaas-probe.invalid")));
        assertEquals(List.of(), user.spaasDomains());
    }

    @ParameterizedTest
    @ValueSource(strings = {"running", "conf-directory", "network", "admin", "import-sites"})
    void eachConditionFails(String id) {
        switch (id) {
            case "running" -> user.running = false;
            case "conf-directory" -> user.mounts = "[]";
            case "network" -> user.networks = List.of("druga");
            case "admin" -> user.adminUp = false;
            default -> user.imports = false;
        }
        assertTrue(failing().contains(id), failing().toString());
        ValidationException e = assertThrows(ValidationException.class,
                () -> service.enable(FakeUserCaddy.NAME, "ana"));
        assertEquals("CADDY_NOT_READY", e.violations().get(0).code());
        assertEquals(0, reloads());
    }

    @Test
    void unsavedReloadFailsAdminCondition() {
        service.check(FakeUserCaddy.NAME);
        user.sites.add("nova.example.hr"); // spremljeno u Caddyfile, a nije učitano
        assertTrue(failing().contains("admin"), failing().toString());
    }

    /** Redak za uvoz koji već postoji ne traži se ponovno: dvostruki uvoz bi srušio provjeru. */
    @Test
    void importIsCheckedIndependentlyOfAdmin() {
        user.adminUp = false;
        assertEquals(List.of("admin"), failing());
    }

    @Test
    void networkSnippetAlsoJoinsTheService() {
        user.networks = List.of("druga");
        String snippet = service.check(FakeUserCaddy.NAME).conditions().stream().filter(c -> c.id().equals("network"))
                .findFirst().orElseThrow().snippet();
        assertTrue(snippet.startsWith("services:\n") && snippet.contains("      - edge\n")
                && snippet.contains("networks:\n  edge:\n    external: true"), snippet);
    }

    @Test
    void networkOnlyAtRuntimeFails() {
        user.ex.seed(USER_COMPOSE, bytes("services:\n  caddy: {}\n"));
        assertEquals(List.of("network"), failing());
        user.ex.seed(USER_COMPOSE, bytes("services:\n  caddy: {}\nnetworks:\n  proxy:\n    name: edge\n"
                + "    external: true\n"));
        assertEquals(List.of(), failing());
    }

    @Test
    void enableCommitsModeAndFiles() throws Exception {
        pushed(service("shop", "shop.test.local", COMPOSE));
        Job.Snapshot s = enable();
        assertEquals(Job.OK, s.status(), s.steps() + s.log());
        ClusterState st = ClusterState.load(store);
        assertTrue(st.cluster().externalCaddy());
        assertEquals(FakeUserCaddy.NAME, st.cluster().caddyTarget().container());
        assertEquals(remote.head(), store.head());
        assertArrayEquals(user.file("sites.caddy"), store.read("caddy/external/sites.caddy").orElseThrow());
        assertTrue(user.spaasDomains().contains("shop.test.local"), user.spaasDomains().toString());
        assertTrue(store.read("caddy/external/global.caddy").isPresent());
        assertTrue(store.read("caddy/Caddyfile").isEmpty());
        assertTrue(store.read("caddy/conf/staro.caddy").isEmpty());
        assertEquals("shop", applyState.domainOwners().get("shop.test.local"));
        assertFalse(applyState.caddyPending());
        assertFalse((s.log() + s.steps()).contains(FakeUserCaddy.SECRET));

        ExternalCaddyService.View v = service.view();
        assertTrue(v.enabled() && v.sites().contains("shop.test.local"));
        assertThrows(CaddyExternalException.class, () -> service.enable(FakeUserCaddy.NAME, "ana"));
        assertTrue(service.check(FakeUserCaddy.NAME).ready());
    }

    @Test
    void failedEnableLeavesGitUntouchedAndFilesEmpty() throws Exception {
        String head = store.head();
        user.reloadFails = true;
        assertEquals(Job.FAILED, enable().status());
        assertEquals(head, remote.head());
        assertEquals(List.of(), user.spaasDomains());
        user.reloadFails = false;

        // commit pada: netko je u međuvremenu dodao L4 rutu
        user.beforeValidate = () -> {
            user.beforeValidate = () -> {};
            try {
                push(Map.of("routes/ldap.yml", "name: ldap\nkind: tcp\nlisten: 636\nupstream: 198.51.100.7:636\n"
                        + "via: direct\n"));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        Job.Snapshot s = enable();
        assertEquals(Job.FAILED, s.status(), s.steps().toString());
        assertEquals(List.of(), user.spaasDomains());
        assertFalse(user.loaded.contains("test.local"), "Caddy opet radi samo s korisnikovim stranicama");
        assertFalse(ClusterState.load(store).cluster().externalCaddy());
        assertEquals(java.util.Set.of(), EdgeCaddyState.userDomains());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CADDY_MANAGED", "L4_ROUTES", "TLS_DELIVERY", "DOMAIN_IN_USER_CADDY", "CADDY_IS_SERVICE",
            "SWARM", "MANUAL_PART"})
    void eachBlockerRefuses(String code) throws Exception {
        switch (code) {
            case "CADDY_MANAGED" -> pushed(Map.of("cluster.yml", CLUSTER + "caddy:\n  takenOver: true\n"));
            case "L4_ROUTES" -> pushed(Map.of("routes/ldap.yml", "name: ldap\nkind: tcp\nlisten: 636\n"
                    + "upstream: 198.51.100.7:636\nvia: direct\n"));
            case "TLS_DELIVERY" -> pushed(service("mail", "mail.test.local", COMPOSE.replace(
                    "      spaas.backup: none\n", "      spaas.backup: none\n      spaas.tls.name: mail.test.local\n")));
            case "DOMAIN_IN_USER_CADDY" -> pushed(service("shop", "moja.example.hr", COMPOSE));
            case "CADDY_IS_SERVICE" -> pushed(Map.of("services/ulaz/app.yml", "name: ulaz\nnode: edge\nadoption:\n"
                    + "  state: unmanaged\n  sourceDir: /srv/proxy\n  project: proxy\n  composeFiles: [compose.yml]\n"));
            case "SWARM" -> pushed(Map.of("cluster.yml", CLUSTER + "network: swarm\n"));
            default -> pushed(Map.of("caddy/Caddyfile", "{\n}\n\n" + CaddyfileRenderer.MARKER
                    + "\nrucno.example.hr {\n\trespond ok\n}\n"));
        }
        String head = store.head();
        ExternalCaddyService.Check c = service.check(FakeUserCaddy.NAME);
        assertEquals(List.of(code), c.blockers().stream().map(ExternalCaddyService.Blocker::code).toList());
        assertFalse(c.ready());
        ValidationException e = assertThrows(ValidationException.class,
                () -> service.enable(FakeUserCaddy.NAME, "ana"));
        assertEquals(List.of(code), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, remote.head());
        assertEquals(0, reloads());
    }

    @Test
    void runningManagedCaddyIsABlocker() {
        user.ex.spaasCaddy("/services/caddy").when(c -> c.contains("ps -q --status running"),
                () -> new ExecResult(0, "abc\n", ""));
        assertEquals("CADDY_MANAGED", service.check(FakeUserCaddy.NAME).blockers().get(0).code());
    }

    @Test
    void disableEmptiesFilesAndRemovesMode() throws Exception {
        assertEquals(Job.OK, enable().status());
        assertTrue(user.loaded.contains("spaas.test.local"));
        pushed(service("shop", "shop.test.local", COMPOSE));
        ValidationException e = assertThrows(ValidationException.class, () -> service.disable("ana"));
        assertEquals("ROUTES_EXIST", e.violations().get(0).code());

        pushed(Map.of("services/shop/app.yml", "name: shop\nnode: edge\n"));
        Job.Snapshot s = Jobs.await(jobs, service.disable("ana")).snapshot();
        assertEquals(Job.OK, s.status(), s.steps() + s.log());
        assertEquals(List.of(), user.spaasDomains());
        assertFalse(user.loaded.contains("spaas.test.local"));
        assertFalse(ClusterState.load(store).cluster().externalCaddy());
        assertTrue(store.read("caddy/external/sites.caddy").isEmpty());
        assertTrue(store.read("caddy/Caddyfile").isPresent());
        assertEquals(java.util.Set.of(), EdgeCaddyState.userDomains());
        assertThrows(ValidationException.class, () -> service.disable("ana"));
    }

    @Test
    void failedDisableKeepsRoutes() {
        assertEquals(Job.OK, enable().status());
        user.reloadFails = true;
        assertEquals(Job.FAILED, Jobs.await(jobs, service.disable("ana")).snapshot().status());
        assertTrue(ClusterState.load(store).cluster().externalCaddy());
        assertEquals(List.of("spaas.test.local"), user.spaasDomains());
    }

    @Test
    void invalidContainerNameNeverReachesTheShell() {
        List<String> before = new ArrayList<>(user.ex.commands());
        for (String bad : new String[] {null, "", "a b", "-v", "x;id", "a\nb"}) {
            assertThrows(ValidationException.class, () -> service.check(bad));
            assertThrows(ValidationException.class, () -> service.enable(bad, "ana"));
        }
        assertEquals(before, user.ex.commands());
    }

    @Test
    void viewHidesPasswordHashes() throws Exception {
        assertEquals(Job.OK, enable().status());
        pushed(Map.of("caddy/external/sites.caddy", "x {\n\tbasic_auth {\n\t\tana $2a$14$" + "a".repeat(53)
                + "\n\t}\n}\n"));
        assertFalse(service.view().sites().contains("$2a$"), service.view().sites());
    }

    @Test
    void l4AndCertificatesAreRefusedInExternalMode() throws Exception {
        assertEquals(Job.OK, enable().status());
        ClusterState st = ClusterState.load(store);
        var l4 = net.slavus.spaas.routes.ExternalRoute.l4("ldap", "tcp", 636, "198.51.100.7:636", null, null,
                net.slavus.spaas.routes.ExternalRoute.Via.DIRECT, null, false);
        assertTrue(net.slavus.spaas.routes.ExternalRouteService.violations(l4, st).stream()
                .anyMatch(v -> v.code().equals("CADDY_EXTERNAL_UNSUPPORTED")));
        var spec = new net.slavus.spaas.repo.ServiceSpec("mail", "edge", null, "mail.test.local",
                new net.slavus.spaas.repo.ServiceSpec.Expose("web", 80), null, null, null);
        String tls = COMPOSE.replace("      spaas.backup: none\n",
                "      spaas.backup: none\n      spaas.tls.name: mail.test.local\n");
        assertTrue(net.slavus.spaas.compose.ComposeValidator.validate(net.slavus.spaas.compose.ComposeFile.parse(
                bytes(tls)), spec, st.cluster(), st.nodes().get("edge")).stream()
                .anyMatch(v -> v.code().equals("CADDY_EXTERNAL_UNSUPPORTED")));
    }

    @Test
    void projectOfTheUserCaddyIsNotAdopted() {
        var c = new net.slavus.spaas.adopt.ContainerInfo("1", FakeUserCaddy.NAME, "caddy", "moj/caddy:1", "running",
                List.of(), List.of(), List.of());
        var p = new net.slavus.spaas.adopt.ComposeProjectInfo("proxy", "/srv/proxy", List.of(USER_COMPOSE),
                List.of(c));
        ClusterState st = ClusterState.load(store);
        AdoptService.requireNotUserCaddy(st.cluster(), "edge", p);
        assertEquals(Job.OK, enable().status());
        ClusterState on = ClusterState.load(store);
        ValidationException e = assertThrows(ValidationException.class,
                () -> AdoptService.requireNotUserCaddy(on.cluster(), "edge", p));
        assertEquals("CADDY_IS_SERVICE", e.violations().get(0).code());
        AdoptService.requireNotUserCaddy(on.cluster(), "radnik", p);
    }

    /** Veza pukne usred probe, pa ni vraćanje ne uspije: sljedeća provjera makne ostatak i prolazi. */
    @Test
    void leftoverProbeIsRemovedByTheNextCheck() {
        service.check(FakeUserCaddy.NAME);
        int[] calls = {0};
        user.beforeAdapt = () -> {
            if (++calls[0] == 2) {
                user.dropWrites = true;
                throw new IllegalStateException("veza prekinuta");
            }
        };
        assertFalse(service.check(FakeUserCaddy.NAME).ready());
        assertEquals(List.of("http://spaas-probe.invalid"), user.spaasDomains());
        user.beforeAdapt = () -> {};
        user.dropWrites = false;
        assertTrue(service.check(FakeUserCaddy.NAME).ready());
        assertEquals(List.of(), user.spaasDomains());
    }

    /** Druga primjena (watcher, uklanjanje servisa) usred isključivanja ili nakon njega ne vraća rute. */
    @Test
    void lateApplyDoesNotRefillADisabledCaddy() {
        assertEquals(Job.OK, enable().status());
        ClusterState on = ClusterState.load(store);
        byte[] sites = user.file("sites.caddy");
        Runnable late = () -> new CaddyApplier().apply(user.ex, "edge", on.nodes().get("edge").basePath(),
                on.cluster().caddyTarget(), sites, Map.of(), true);
        // usred posla: nakon što su datoteke ispražnjene, a prije commita
        user.afterReload = () -> {
            user.afterReload = () -> {};
            Thread t = Thread.ofVirtual().start(late);
            lateApply = t;
        };
        assertEquals(Job.OK, Jobs.await(jobs, service.disable("ana")).snapshot().status());
        join(lateApply);
        assertEquals(List.of(), user.spaasDomains());
        late.run();
        assertEquals(List.of(), user.spaasDomains());
        // ponovno uključivanje opet smije pisati
        assertEquals(Job.OK, enable().status());
        assertEquals(List.of("spaas.test.local"), user.spaasDomains());
    }

    /** Kontroler je stao (ili gateway nije dostupan) između primjene i commita: rute se poslije uklanjaju. */
    @Test
    void interruptedEnableIsCleanedUpLater() {
        user.beforeValidate = () -> {
            user.beforeValidate = () -> {};
            // commit neće uspjeti, a ni povratak: gateway nestaje nakon ove primjene
            user.afterReload = () -> user.dropWrites = true;
            pushL4();
        };
        assertEquals(Job.FAILED, enable().status());
        assertEquals(List.of("spaas.test.local"), user.spaasDomains());
        assertTrue(EdgeCaddyState.attention().containsKey("caddy-external"), "neuspjeli povratak ostaje u pažnji");

        service.recover();
        assertEquals(List.of("spaas.test.local"), user.spaasDomains(), "gateway još nije dostupan");
        user.dropWrites = false;
        EdgeCaddyState.reset(); // novi proces kontrolera
        service.recover();
        assertEquals(List.of(), user.spaasDomains());
        assertFalse(user.loaded.contains("test.local"));
        assertFalse(EdgeCaddyState.attention().containsKey("caddy-external"));
        int before = user.ex.commands().size();
        service.recover();
        assertEquals(before, user.ex.commands().size(), "nakon čišćenja nema više posla");
    }

    @Test
    void failedDisableIsRetried() {
        assertEquals(Job.OK, enable().status());
        user.userError = "/etc/caddy/Caddyfile:7";
        assertEquals(Job.FAILED, Jobs.await(jobs, service.disable("ana")).snapshot().status());
        assertTrue(applyState.caddyPending());
    }

    /** Kontejnera više nema: isključivanje ne traži nemoguće. */
    @Test
    void disableWorksWhenTheContainerIsGone() {
        assertEquals(Job.OK, enable().status());
        user.exists = false;
        Job.Snapshot s = Jobs.await(jobs, service.disable("ana")).snapshot();
        assertEquals(Job.OK, s.status(), s.steps().toString());
        assertFalse(ClusterState.load(store).cluster().externalCaddy());
    }

    @Test
    void containerIdIsNotAName() {
        ExternalCaddyException e = assertThrows(ExternalCaddyException.class,
                () -> ExternalCaddy.inspect(user.ex, "0123456789ab"));
        assertNotNull(e.getMessage());
        assertTrue(!service.check("0123456789ab").ready());
    }

    /** Uz uključen način import se i dalje provjerava, i kad su datoteke prazne. */
    @Test
    void missingImportIsReportedWhileEnabled() {
        assertEquals(Job.OK, enable().status());
        user.ex.seed(FakeUserCaddy.CONF + "/spaas/sites.caddy", CaddyfileRenderer.emptyExternal());
        user.imports = false;
        user.loaded = user.adapted();
        assertEquals(List.of("import-sites"), failing());
    }

    volatile Thread lateApply;

    private static void join(Thread t) {
        try {
            t.join();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private void pushL4() {
        try {
            push(Map.of("routes/ldap.yml", "name: ldap\nkind: tcp\nlisten: 636\nupstream: 198.51.100.7:636\n"
                    + "via: direct\n"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
