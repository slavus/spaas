package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.CommitInfo;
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

/** Kartica Postavke: domena, izloženi kontejner i limiti kroz {@link ServiceSettings} i {@link ChangeService}. */
class ServiceSettingsTest {

    /** Compose s komentarima, limitima u jednom retku (n8n) i u bloku (db). */
    static final String COMPOSE = """
            # n8n s bazom
            services:
              n8n:
                image: n8nio/n8n:1.0  # glavna aplikacija
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                volumes: ["./_data/n8n:/home/node/.n8n"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}  # dovoljno za početak
              # baza
              db:
                image: postgres:16
                restart: unless-stopped
                env_file: [.env]
                networks:
                  - internal
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                labels:
                  spaas.backup: postgres
                deploy:
                  resources:
                    limits:
                      cpus: "0.5"   # pola jezgre
                      memory: 256M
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
    RecordingExecutor n2;
    ApplyState applyState;
    AgeKeys.KeyPair age;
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
                        hw: {cores: 4, memMb: 8192}
                        """,
                "nodes/n2.yml", """
                        name: n2
                        address: 127.0.0.2
                        hostKey: SHA256:y
                        wgIp: 10.10.0.2
                        """,
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when("ps --format json", new ExecResult(0, PS, ""));
        n2 = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""));
    }

    private ChangeService changes() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ChangeService(store, node -> node.equals("n2") ? n2 : edge, new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                },
                crypto, age::identity, deployer, new CaddyApplier(), applyState);
    }

    private ServiceSettings settings() {
        return new ServiceSettings(store, changes());
    }

    /** Servis kroz uobičajeno spremanje (s primjenom, da se zabilježi vlasnik domene). */
    private void create(String svc, String node, String domain, String compose) {
        ServiceSpec spec = new ServiceSpec(svc, node, null, domain, new ServiceSpec.Expose("n8n", 5678), null, null,
                null);
        ChangeResult r = changes().save(new ChangeRequest(svc, compose.getBytes(StandardCharsets.UTF_8), spec,
                List.of(new EnvEntry("A", "b", false)), svc + ": nov", true, store.head(), "ana", true));
        assertTrue(r.applied(), r.applyError());
    }

    private static ServiceSettings.Request request(String domain, String container, int port,
            Map<String, ServiceSettings.Limit> limits, String head) {
        return new ServiceSettings.Request(domain, new ServiceSpec.Expose(container, port), limits, head);
    }

    private static ServiceSettings.Limit limit(String cpus, long memoryMb) {
        return new ServiceSettings.Limit(new BigDecimal(cpus), memoryMb);
    }

    private String remoteText(String path) {
        return new String(remote().read(path).orElseThrow(), StandardCharsets.UTF_8);
    }

    private static ServiceSettings.Request teamRequest(String team, String head) {
        return new ServiceSettings.Request(null, null, Map.of(), head, null, team);
    }

    private ServiceSpec savedSpec() {
        return RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
    }

    @Test
    void teamSetAndCleared() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);

        ChangeResult set = settings().save("n8n", teamRequest(" web ", store.head()), "ana");
        assertTrue(set.applied(), set.applyError());
        assertEquals(Map.of("tim", "web"), savedSpec().labels());
        String msg = remote().log(1, null).get(0).message();
        assertTrue(msg.contains("tim"), msg);
        assertEquals("n8n.test.local", savedSpec().domain());

        // null ne mijenja tim (i bez ikakve promjene nema commita)
        ValidationException same = assertThrows(ValidationException.class,
                () -> settings().save("n8n", teamRequest(null, store.head()), "ana"));
        assertEquals("SETTINGS_UNCHANGED", same.violations().get(0).code());
        assertEquals(Map.of("tim", "web"), savedSpec().labels());

        ValidationException bad = assertThrows(ValidationException.class,
                () -> settings().save("n8n", teamRequest("ne valja/tim", store.head()), "ana"));
        assertEquals("TEAM_INVALID", bad.violations().get(0).code());

        // prazno uklanja labels.tim
        settings().save("n8n", teamRequest("", store.head()), "ana");
        ServiceSpec cleared = savedSpec();
        assertTrue(cleared.labels() == null || !cleared.labels().containsKey("tim"), String.valueOf(cleared.labels()));
    }

    @Test
    void changingDomainMovesCaddyRouteInOneCommit() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        String before = store.head();
        assertEquals(Map.of("n8n.test.local", "n8n"), applyState.domainOwners());

        ChangeResult r = settings().save("n8n", request("novi.test.local", "n8n", 5678, Map.of(), before), "ana");

        assertTrue(r.applied(), r.applyError());
        List<CommitInfo> log = remote().log(2, "");
        assertEquals(r.commit(), log.get(0).id());
        assertEquals(before, log.get(1).id(), "jedan commit nakon prethodnog HEAD-a");
        assertTrue(log.get(0).paths().containsAll(List.of("services/n8n/app.yml", "caddy/Caddyfile")),
                log.get(0).paths().toString());
        String caddy = remoteText("caddy/Caddyfile");
        assertTrue(caddy.contains("novi.test.local"), caddy);
        assertFalse(caddy.contains("n8n.test.local"), caddy);
        ServiceSpec saved = RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals("novi.test.local", saved.domain());
        assertEquals(Map.of("novi.test.local", "n8n"), applyState.domainOwners());
        // compose se ne dira kad se mijenja samo domena
        assertEquals(COMPOSE, remoteText("services/n8n/compose.yml"));
    }

    @Test
    void domainOwnedByOtherServiceRejected() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        create("drugi", "edge", "drugi.test.local", COMPOSE);
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> settings().save("drugi",
                request("n8n.test.local", "n8n", 5678, Map.of(), head), "ana"));

        assertEquals(List.of("DOMAIN_DUPLICATE"), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, remote().head());
        assertEquals("n8n", applyState.domainOwners().get("n8n.test.local"));
    }

    @Test
    void limitsWrittenToComposePreservingComments() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        Map<String, ServiceSettings.Limit> limits = new LinkedHashMap<>();
        limits.put("n8n", limit("1.5", 768));
        limits.put("db", limit("0.5", 1024)); // cpus isti, mijenja se samo memorija

        ChangeResult r = settings().save("n8n", request("n8n.test.local", "n8n", 5678, limits, store.head()), "ana");

        assertTrue(r.applied(), r.applyError());
        String expected = COMPOSE
                .replace("limits: {cpus: \"1\", memory: 512M}  # dovoljno", "limits: {cpus: \"1.5\", memory: 768M}  # dovoljno")
                .replace("      memory: 256M\n", "      memory: 1024M\n");
        assertEquals(expected, remoteText("services/n8n/compose.yml"));
    }

    @Test
    void limitsOutsideNodeResourcesRejected() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> settings().save("n8n",
                request("n8n.test.local", "n8n", 5678, Map.of("n8n", limit("6", 512), "db", limit("0.5", 32),
                        "nema", limit("1", 512)), head), "ana"));

        assertEquals(List.of("LIMITS_CONTAINER_MISSING", "LIMIT_OUT_OF_RANGE", "LIMIT_OUT_OF_RANGE"),
                e.violations().stream().map(Violation::code).sorted().toList());
        assertEquals(head, remote().head());
    }

    @Test
    void changingExposedContainerMovesEdgeNetworkPreservingComments() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        String before = store.head();

        ChangeResult r = settings().save("n8n", request("n8n.test.local", "db", 5432, Map.of(), before), "ana");

        assertTrue(r.applied(), r.applyError());
        String expected = COMPOSE
                .replace("networks: [internal, edge]", "networks: [internal]")
                .replace("      - internal\n", "      - internal\n      - edge\n");
        assertEquals(expected, remoteText("services/n8n/compose.yml"));
        ServiceSpec saved = RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(new ServiceSpec.Expose("db", 5432), saved.expose());
        assertTrue(remoteText("caddy/Caddyfile").contains("reverse_proxy n8n-db-1:5432"),
                remoteText("caddy/Caddyfile"));
    }

    @Test
    void changingExposedContainerOnNonEdgeNodeRepublishesOnWg() {
        create("n8n", "n2", "n8n.test.local", COMPOSE);
        ServiceSpec first = RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(18000, first.hostPort());

        ChangeResult r = settings().save("n8n", request("n8n.test.local", "db", 5432, Map.of(), store.head()), "ana");

        assertTrue(r.applied(), r.applyError());
        ComposeFile compose = ComposeFile.parse(remote().read("services/n8n/compose.yml").orElseThrow());
        assertEquals(List.of("10.10.0.2:18000:5432"), compose.ports("db"));
        assertEquals(List.of(), compose.ports("n8n"));
        ServiceSpec saved = RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(18000, saved.hostPort());
        assertTrue(remoteText("caddy/Caddyfile").contains("reverse_proxy 10.10.0.2:18000"),
                remoteText("caddy/Caddyfile"));
    }

    /** Usklađen servis na n2 kakav ga ChangeService ostavlja (objava na wg IP-u), s komentarima. */
    static final String WG_COMPOSE = """
            services:
              n8n:  # aplikacija
                image: n8nio/n8n:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                ports:
                  - "10.10.0.2:18000:5678"  # Caddy s edge noda
                volumes: ["./_data/n8n:/home/node/.n8n"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
              # baza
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
                    limits: {cpus: "0.5", memory: 256M}
            networks:
              internal: {}
            """;

    private void commitWgService() throws Exception {
        ServiceSpec spec = new ServiceSpec("n8n", "n2", null, "n8n.test.local", new ServiceSpec.Expose("n8n", 5678),
                18000, null, null);
        remoteCommit(Map.of("services/n8n/app.yml", new String(RepoYaml.write(spec), StandardCharsets.UTF_8),
                "services/n8n/compose.yml", WG_COMPOSE));
        store.fetchAndFastForward();
    }

    @Test
    void exposeChangeOnNonEdgeNodeKeepsComments() throws Exception {
        commitWgService();

        ChangeResult r = settings().save("n8n", request("n8n.test.local", "db", 5432, Map.of(), store.head()), "ana");

        assertTrue(r.applied(), r.applyError());
        String expected = WG_COMPOSE
                .replace("    ports:\n      - \"10.10.0.2:18000:5678\"  # Caddy s edge noda\n", "")
                .replace("        limits: {cpus: \"0.5\", memory: 256M}\n",
                        "        limits: {cpus: \"0.5\", memory: 256M}\n    ports: [\"10.10.0.2:18000:5432\"]\n");
        assertEquals(expected, remoteText("services/n8n/compose.yml"));
    }

    @Test
    void serverBoundsUseMeminfoWhenHwUnknown() throws Exception {
        commitWgService();
        ServiceSettings s = new ServiceSettings(store, changes(), node -> node.equals("n2") ? 2048L : null);

        ValidationException e = assertThrows(ValidationException.class, () -> s.save("n8n",
                request("n8n.test.local", "n8n", 5678, Map.of("db", limit("0.5", 4096)), store.head()), "ana"));
        assertEquals(List.of("LIMIT_OUT_OF_RANGE"), e.violations().stream().map(Violation::code).toList());
        assertTrue(e.violations().get(0).message().contains("2048"), e.getMessage());

        ChangeResult r = s.save("n8n", request("n8n.test.local", "n8n", 5678, Map.of("db", limit("0.5", 1024)),
                store.head()), "ana");
        assertTrue(r.applied(), r.applyError());
    }

    @Test
    void onlyChangedDimensionIsValidated() {
        // cpus iznad jezgri noda (4) ostaje kakav jest; mijenja se samo memorija
        create("n8n", "edge", "n8n.test.local", COMPOSE.replace("limits: {cpus: \"1\", memory: 512M}",
                "limits: {cpus: \"6\", memory: 512M}"));

        ChangeResult r = settings().save("n8n", request("n8n.test.local", "n8n", 5678,
                Map.of("n8n", limit("6", 1024)), store.head()), "ana");

        assertTrue(r.applied(), r.applyError());
        assertTrue(remoteText("services/n8n/compose.yml").contains("limits: {cpus: \"6\", memory: 1024M}"));
    }

    @Test
    void missingPortIsValidationNotBadRequest() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);

        ValidationException e = assertThrows(ValidationException.class, () -> settings().save("n8n",
                new ServiceSettings.Request("n8n.test.local", new ServiceSpec.Expose("n8n", 0), Map.of(),
                        store.head()), "ana"));

        assertEquals(List.of("EXPOSE_PORT_INVALID"), e.violations().stream().map(Violation::code).toList());
    }

    @Test
    void customDomainIsSavedWithDnsWarningAndOwnSiteBlock() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);

        ChangeResult r = settings().save("n8n", request("app.drugi.hr", "n8n", 5678, Map.of(), store.head()), "ana");

        assertTrue(r.applied(), r.applyError());
        assertEquals(List.of("DOMAIN_OUTSIDE_BASE"), r.warnings().stream().map(Violation::code).toList());
        String caddy = remoteText("caddy/Caddyfile");
        assertTrue(caddy.contains("app.drugi.hr {\n\ttls internal\n\treverse_proxy n8n-n8n-1:5678\n}"), caddy);
        assertFalse(caddy.contains("n8n.test.local"), caddy);
        assertEquals(Map.of("app.drugi.hr", "n8n"), applyState.domainOwners());
    }

    @Test
    void absentDomainIsKeptAndEmptyDomainRemovesIt() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);

        settings().save("n8n", request(null, "n8n", 5678, Map.of("db", limit("0.5", 1024)), store.head()), "ana");
        assertEquals("n8n.test.local", RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(),
                ServiceSpec.class).domain());

        settings().save("n8n", request("", "n8n", 5678, Map.of(), store.head()), "ana");
        assertNull(RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class).domain());
        assertFalse(remoteText("caddy/Caddyfile").contains("n8n.test.local"));
    }

    @Test
    void staleHeadIsConflict() {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        String head = store.head();

        assertThrows(ConflictException.class, () -> settings().save("n8n",
                request("novi.test.local", "n8n", 5678, Map.of(), "0000000"), "ana"));
        assertEquals(head, remote().head());
    }

    @Test
    void unmanagedServiceHasNoSettings() throws Exception {
        remoteCommit(Map.of("services/preuzet/app.yml", """
                name: preuzet
                node: edge
                adoption: {state: unmanaged, sourceDir: /apps/preuzet, project: preuzet, composeFiles: [compose.yml]}
                """));
        store.fetchAndFastForward();
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> settings().save("preuzet",
                request("preuzet.test.local", "web", 80, Map.of(), head), "ana"));

        assertEquals(List.of("SERVICE_UNMANAGED"), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, remote().head());
    }

    // ---- L4 (Task 11b)

    /** Spaas Caddy na edgeu s L4 modulom. */
    private void currentCaddy() {
        edge.seed("/services/caddy/compose.yml", net.slavus.spaas.caddy.CaddyCompose.withL4Ports(
                "name: caddy\nservices:\n  caddy:\n    image: " + net.slavus.spaas.SpaasImages.caddy()
                        + "\n    ports:\n      - \"80:80\"\n", List.of()).getBytes(StandardCharsets.UTF_8));
        edge.seed("/services/caddy/conf/Caddyfile", "{\n}\n".getBytes(StandardCharsets.UTF_8));
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    private static ServiceSettings.Request l4Request(String head, ServiceSpec.L4... l4) {
        return new ServiceSettings.Request(null, null, Map.of(), head, List.of(l4));
    }

    private static ServiceSpec.L4 l4(int port, String protocol, String container, int containerPort) {
        return new ServiceSpec.L4(port, protocol, container, containerPort, "none", null, null);
    }

    @Test
    void l4OnNonEdgeNodePublishedOnWgIpWithHostPort() {
        currentCaddy();
        create("n8n", "n2", "n8n.test.local", COMPOSE);

        ChangeResult r = settings().save("n8n", l4Request(store.head(), l4(5433, "tcp", "db", 5432),
                l4(5353, "udp", "db", 53)), "ana");

        assertTrue(r.applied(), r.applyError());
        ServiceSpec saved = RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(18000, saved.hostPort());
        assertEquals(List.of(18001, 18002), saved.l4Entries().stream().map(ServiceSpec.L4::hostPort).toList());
        ComposeFile compose = ComposeFile.parse(remote().read("services/n8n/compose.yml").orElseThrow());
        assertEquals(List.of("10.10.0.2:18001:5432", "10.10.0.2:18002:53/udp"), compose.ports("db"));
        assertEquals(List.of("10.10.0.2:18000:5678"), compose.ports("n8n"));
        String caddyfile = remoteText("caddy/Caddyfile");
        assertTrue(caddyfile.contains("\t\ttcp/:5433 {\n\t\t\troute {\n\t\t\t\tproxy tcp/10.10.0.2:18001\n"), caddyfile);
        assertTrue(caddyfile.contains("\t\tudp/:5353 {\n\t\t\troute {\n\t\t\t\tproxy udp/10.10.0.2:18002\n"), caddyfile);
        // edge objavljuje portove; preuzeti edge (vatrozid odgođen) dobiva samo napomenu
        assertEquals(List.of("5353:5353/udp", "5433:5433/tcp"), net.slavus.spaas.caddy.CaddyCompose.l4Ports(
                new String(edge.read("/services/caddy/compose.yml").orElseThrow(), StandardCharsets.UTF_8)));
        assertTrue(r.warnings().stream().anyMatch(w -> w.message().contains("odgođen")), r.warnings().toString());

        // novi host port drugog servisa na n2 ne uzima L4 host portove
        assertEquals(18003, HostPorts.allocate(ClusterState.load(store), "n2"));

        // bez L4: objave i slušatelji nestaju, HTTP ostaje
        ChangeResult off = settings().save("n8n", new ServiceSettings.Request(null, null, Map.of(), store.head(),
                List.of()), "ana");
        assertTrue(off.applied(), off.applyError());
        ComposeFile after = ComposeFile.parse(remote().read("services/n8n/compose.yml").orElseThrow());
        assertEquals(List.of(), after.ports("db"));
        assertEquals(List.of("10.10.0.2:18000:5678"), after.ports("n8n"));
        assertFalse(remoteText("caddy/Caddyfile").contains("layer4"), remoteText("caddy/Caddyfile"));
    }

    @Test
    void l4PortChangeWhileEdgeBusyLeavesCaddyPendingInsteadOfWaiting() throws Exception {
        currentCaddy();
        create("n8n", "n2", "n8n.test.local", COMPOSE);
        var ops = new net.slavus.spaas.node.NodeOps();
        var f = new java.util.concurrent.FutureTask<>(() -> ops.tryClaim("edge", "nadogradnja Caddyja"));
        Thread.ofPlatform().start(f);
        assertTrue(f.get());
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        ChangeService withOps = new ChangeService(store, node -> node.equals("n2") ? n2 : edge, new Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                },
                crypto, age::identity, deployer, new CaddyApplier(ops), applyState);

        ChangeResult r = new ServiceSettings(store, withOps).save("n8n", l4Request(store.head(),
                l4(5433, "tcp", "db", 5432)), "ana");

        assertFalse(r.applied());
        assertTrue(r.applyError().startsWith(CaddyApplier.BUSY), r.applyError());
        assertTrue(applyState.caddyPending(), "watcher ponavlja primjenu Caddyja");
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains(" up -d")), edge.commands().toString());
    }

    @Test
    void l4PortUsedOnEdgeRejectedForService() {
        currentCaddy();
        edge.when(c -> c.equals(net.slavus.spaas.adopt.FirewallAudit.LISTENERS), () -> new ExecResult(0,
                "tcp LISTEN 0 4096 0.0.0.0:5433 0.0.0.0:* users:((\"postgres\",pid=10,fd=3))\n", ""));
        create("n8n", "n2", "n8n.test.local", COMPOSE);
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> settings().save("n8n", l4Request(head, l4(5433, "tcp", "db", 5432)), "ana"));
        assertTrue(e.violations().stream().anyMatch(v -> v.code().equals("L4_PORT_IN_USE")), e.getMessage());
        assertEquals(head, store.head());
    }

    @Test
    void l4OnEdgeServiceReachedOverEdgeNetwork() {
        currentCaddy();
        create("n8n", "edge", "n8n.test.local", COMPOSE);

        ChangeResult r = settings().save("n8n", l4Request(store.head(), l4(5433, "tcp", "db", 5432)), "ana");

        assertTrue(r.applied(), r.applyError());
        ComposeFile compose = ComposeFile.parse(remote().read("services/n8n/compose.yml").orElseThrow());
        assertTrue(compose.networks("db").contains("edge"), compose.networks("db").toString());
        assertEquals(List.of(), compose.ports("db"));
        assertTrue(remoteText("caddy/Caddyfile").contains("proxy tcp/n8n-db-1:5432"), remoteText("caddy/Caddyfile"));
        ServiceSpec saved = RepoYaml.read(remote().read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class);
        assertNull(saved.l4Entries().get(0).hostPort());
    }

    @Test
    void l4ReservedPortsAndClashesRejected() {
        currentCaddy();
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        String head = store.head();
        for (int p : List.of(22, 80, 443, 2019, 51820)) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> settings().save("n8n", l4Request(head, l4(p, "tcp", "db", 5432)), "ana"));
            assertTrue(e.violations().stream().anyMatch(v -> v.code().equals("L4_PORT_RESERVED")), e.getMessage());
        }
        ValidationException missing = assertThrows(ValidationException.class,
                () -> settings().save("n8n", l4Request(head, l4(5433, "tcp", "nema", 5432)), "ana"));
        assertTrue(missing.violations().stream().anyMatch(v -> v.code().equals("L4_CONTAINER_MISSING")),
                missing.getMessage());
        assertEquals(head, store.head());

        settings().save("n8n", l4Request(head, l4(5433, "tcp", "db", 5432)), "ana");
        create("drugi", "edge", "drugi.test.local", COMPOSE);
        String h2 = store.head();
        ValidationException clash = assertThrows(ValidationException.class,
                () -> settings().save("drugi", l4Request(h2, l4(5433, "tcp", "db", 5432)), "ana"));
        assertTrue(clash.violations().stream().anyMatch(v -> v.code().equals("L4_PORT_TAKEN")), clash.getMessage());
        assertEquals(h2, store.head());
    }

    @Test
    void domainChangeRefusedWhenOtherServicesL4TerminateNeedsTheOldDomain() {
        currentCaddy();
        create("web", "edge", "web.drugi.hr", COMPOSE);
        create("ldap", "edge", "ldap.test.local", COMPOSE);
        ChangeResult l4 = settings().save("ldap", l4Request(store.head(),
                new ServiceSpec.L4(636, "tcp", "db", 389, "terminate", "web.drugi.hr", null)), "ana");
        assertTrue(l4.applied(), l4.applyError());
        assertTrue(remoteText("caddy/Caddyfile").contains("tls sni web.drugi.hr"), remoteText("caddy/Caddyfile"));
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> settings().save("web",
                request("web2.drugi.hr", "n8n", 5678, Map.of(), head), "ana"));

        assertEquals(List.of(net.slavus.spaas.caddy.L4ListenerGuard.CODE),
                e.violations().stream().map(Violation::code).toList());
        assertTrue(e.getMessage().contains("636/tcp servisa ldap"), e.getMessage());
        assertTrue(e.getMessage().contains("certifikat za web.drugi.hr"), e.getMessage());
        assertEquals(head, remote().head());
        // vlasnik može mijenjati vlastiti slušatelj (ovdje ga ukloniti), pa domena web servisa smije dalje
        assertTrue(settings().save("ldap", new ServiceSettings.Request(null, null, Map.of(), head, List.of()), "ana")
                .applied());
        assertTrue(settings().save("web", request("web2.drugi.hr", "n8n", 5678, Map.of(), store.head()), "ana")
                .applied());
    }

    @Test
    void commitOnlyWithL4LeavesEdgeFirewallWaitingForCaddy() throws Exception {
        currentCaddy();
        remoteCommit(Map.of("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\norigin: spaas\n"
                        + "os: {id: debian, version: \"12\", family: debian}\nhw: {cores: 4, memMb: 8192}\n",
                "bootstrap/edge.sh", "#!/usr/bin/env bash\n# stara skripta\n"));
        store.fetchAndFastForward();
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        ServiceSpec spec = RepoYaml.read(store.read("services/n8n/app.yml").orElseThrow(), ServiceSpec.class)
                .withL4(List.of(l4(5433, "tcp", "db", 5432)));
        edge.events().clear();

        ChangeResult r = changes().save(new ChangeRequest("n8n", store.read("services/n8n/compose.yml").orElseThrow(),
                spec, null, "n8n: L4", false, store.head(), "ana"));

        assertFalse(r.applied());
        assertTrue(remoteText("nodes/edge.yml").contains("l4Allow:\n- 5433/tcp"), remoteText("nodes/edge.yml"));
        // vatrozid čeka, ali tek nakon primjene Caddyja (Caddy još poslužuje stari skup portova)
        assertTrue(applyState.edgeFirewallPending());
        assertFalse(applyState.edgeFirewallReady());
        assertFalse(applyState.caddyPending(), "„Samo commitaj“ ne primjenjuje ni Caddy");
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("--step firewall") || c.contains("caddy ")),
                edge.commands().toString());
    }

    @Test
    void saveRefusedWhileManualCaddyfilePartIsUnparsable() throws Exception {
        create("n8n", "edge", "n8n.test.local", COMPOSE);
        remoteCommit(Map.of("caddy/Caddyfile", "# caddy\n" + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER
                + "\nnedovrsen.example.org {\n\trespond ok\n"));
        store.fetchAndFastForward();
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> settings().save("n8n",
                request("novi.test.local", "n8n", 5678, Map.of(), head), "ana"));

        assertEquals(List.of("CADDYFILE_MANUAL_INVALID"), e.violations().stream().map(Violation::code).toList());
        assertEquals(head, remote().head());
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

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }
}
