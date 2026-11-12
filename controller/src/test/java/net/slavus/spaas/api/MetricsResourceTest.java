package net.slavus.spaas.api;

import static net.slavus.spaas.rbac.RbacFixture.X;
import static net.slavus.spaas.rbac.RbacFixture.Y;
import static net.slavus.spaas.rbac.RbacFixture.as;
import static net.slavus.spaas.rbac.RbacFixture.login;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.api.dto.OverviewMetrics.NodeLoad;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.metrics.CertExpiry;
import net.slavus.spaas.metrics.ConfiguredHosts;
import net.slavus.spaas.metrics.HostPoint;
import net.slavus.spaas.metrics.MetricsStore;
import net.slavus.spaas.metrics.LatestMetrics;
import net.slavus.spaas.metrics.MetricsCollector;
import net.slavus.spaas.metrics.MetricsViews;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mockito.Mockito;

/** {@code /api/metrics/*}: prava, 404 za nevidljiv servis, limiti iz composea, rute Prometa, null bez podataka. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MetricsResourceTest {

    static final String WEB = "mtr-web";
    static final String ROUTE = "mtr-stari";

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
                    limits: {cpus: "0.5", memory: 256m}
            networks:
              internal: {}
              edge: {external: true}
            """;

    @Inject
    UserStore users;

    @Inject
    GitStore git;

    @InjectMock
    LatestMetrics latest;

    @InjectMock
    MetricsCollector collector;

    @InjectMock
    CertExpiry certs;

    @InjectMock
    ConfiguredHosts configured;

    @Inject
    MetricsStore store;

    @BeforeEach
    void setUp() {
        RbacFixture.ensure(users, git);
        if (git.read(RepoPaths.appYml(WEB)).isEmpty()) {
            TestServices.create(Map.of(
                    "spec", Map.of("name", WEB, "node", "edge", "domain", "mtr.test.local",
                            "expose", Map.of("container", "web", "port", 80)),
                    "compose", COMPOSE, "env", RbacFixture.defaultEnv(), "message", WEB + ": test metrika",
                    "apply", false, "expectedHead", git.head()));
        }
        if (git.read(RepoPaths.route(ROUTE)).isEmpty()) {
            commit(Map.of(RepoPaths.route(ROUTE), "name: " + ROUTE + "\ndomain: stari.test.local\n"
                    + "upstream: 203.0.113.5:80\n"), Set.of());
        }
        Mockito.when(collector.health()).thenReturn(Map.of());
        Mockito.when(certs.daysLeft(Mockito.anyString())).thenReturn(java.util.OptionalLong.empty());
        Mockito.when(configured.domains()).thenReturn(Set.of("mtr.test.local", "stari.test.local",
                "rucno.test.local", "*.wild.test.local"));
    }

    private static final String NODE_ONLY_RBAC = RbacFixture.RBAC.replace("assignments:\n", """
            - id: nodeonly
              name: Samo nodeovi
              perms: [node.view]
            assignments:
            - {user: viewer-office, role: nodeonly, scope: cluster}
            """);

    private static double maxTotal(String token) {
        List<Float> values = as(token).get("/api/metrics/traffic?range=1h").then().statusCode(200).extract()
                .jsonPath().getList("totals.rps.values", Float.class);
        return values.stream().filter(java.util.Objects::nonNull).mapToDouble(Float::doubleValue).max().orElse(-1);
    }

    @Test
    void totalsFromVisibleRoutesUnlessUserSeesAll() {
        long ts = java.time.Instant.now().getEpochSecond() - 30;
        store.insert(List.of(), List.of(), List.of(new HostPoint("mtr.test.local", ts, 10, 0, null),
                new HostPoint("stari.test.local", ts, 1, 0, null), new HostPoint("rucno.test.local", ts, 100, 0,
                        null)));
        Mockito.when(latest.hosts()).thenReturn(Map.of("mtr.test.local", new LatestMetrics.HostNow(10, 0, null),
                "stari.test.local", new LatestMetrics.HostNow(1, 0, null)));
        String admin = admin();
        // admin vidi sve: ručna stranica je redak, a ukupno je preko svih domena
        as(admin).get("/api/metrics/traffic").then().statusCode(200)
                .body("routes.find { it.domain == 'rucno.test.local' }.kind", equalTo("manual"))
                .body("routes.find { it.domain == 'mtr.test.local' }.kind", equalTo("service"))
                .body("routes.find { it.domain == 'stari.test.local' }.kind", equalTo("route"))
                .body("routes.domain", not(hasItem("*.wild.test.local")));
        assertEquals(111.0, maxTotal(admin), 0.01);
        as(admin).get("/api/metrics/overview").then().statusCode(200).body("rps", equalTo(11.0f));
        RbacFixture.writeRbac(git, NODE_ONLY_RBAC);
        try {
            String nodeOnly = login("viewer-office");
            as(nodeOnly).get("/api/metrics/traffic").then().statusCode(200)
                    .body("routes.domain", not(hasItem("rucno.test.local")));
            // samo vanjska ruta (servis i ručna stranica se ne vide)
            assertEquals(1.0, maxTotal(nodeOnly), 0.01);
            as(nodeOnly).get("/api/metrics/overview").then().statusCode(200).body("rps", equalTo(1.0f));
        } finally {
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
    }

    @AfterAll
    void tearDown() {
        commit(Map.of(), Set.of(RepoPaths.route(ROUTE)));
        RbacFixture.resetRbac(git);
    }

    private void commit(Map<String, String> files, Set<String> deletes) {
        Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
        files.forEach((k, v) -> writes.put(k, v.getBytes(StandardCharsets.UTF_8)));
        RepoLock.run(() -> CommitPush.run(git, git.head(), writes, deletes, "test: metrike", "test"));
    }

    private static String admin() {
        return login("admin", RbacFixture.ADMIN_PASSWORD);
    }

    @Test
    void overviewNeedsNodeView() {
        String viewer = login("viewer");
        as(viewer).get("/api/metrics/overview").then().statusCode(403);
        as(viewer).get("/api/metrics/traffic").then().statusCode(403);
        as(viewer).get("/api/metrics/nodes").then().statusCode(403);
        as(viewer).get("/api/metrics/nodes/edge").then().statusCode(403);
        as(admin()).get("/api/metrics/overview").then().statusCode(200);
        as(admin()).get("/api/metrics/nodes").then().statusCode(200).body("nodes.edge.node", equalTo("edge"));
        as(admin()).get("/api/metrics/nodes/nema-ga").then().statusCode(404);
    }

    @Test
    void serviceMetricsHiddenServiceIs404() {
        String viewer = login("viewer");
        as(viewer).get("/api/metrics/services/" + X).then().statusCode(200);
        as(viewer).get("/api/metrics/services/" + Y).then().statusCode(404);
        as(admin()).get("/api/metrics/services/nema-ga").then().statusCode(404);
        // „prikaži kao“: prava gledanog korisnika
        String admin = admin();
        as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
        try {
            as(admin).get("/api/metrics/services/" + Y).then().statusCode(404);
            as(admin).get("/api/metrics/overview").then().statusCode(403);
        } finally {
            as(admin).delete("/api/auth/view-as").then().statusCode(204);
        }
    }

    @Test
    void serviceMetricsHasContainerLimits() {
        Mockito.when(latest.containers(WEB)).thenReturn(Map.of(WEB + "-web-1",
                new LatestMetrics.CtrNow("web", 1.5, 1000L, "running", 0)));
        Mockito.when(latest.hosts()).thenReturn(Map.of("mtr.test.local", new LatestMetrics.HostNow(2.0, 0.5, 120.0)));
        var r = as(admin()).get("/api/metrics/services/" + WEB + "?range=1h").then().statusCode(200);
        r.body("containers[0].container", equalTo("web"))
                .body("containers[0].name", equalTo(WEB + "-web-1"))
                .body("containers[0].cpuLimit", equalTo(0.5f))
                .body("containers[0].memLimit", equalTo(256 * 1024 * 1024))
                .body("containers[0].cpu", equalTo(1.5f))
                .body("domain", equalTo("mtr.test.local"))
                .body("traffic.rps", equalTo(2.0f))
                .body("series.keySet()", hasItems("cpu", "mem", "rps", "p95"));
        // servis bez domene nema seriju prometa
        as(admin()).get("/api/metrics/services/" + X).then().statusCode(200)
                .body("series.keySet()", not(hasItem("rps")));
    }

    @Test
    void trafficRoutesIncludeExternalRoutesAndOther() {
        as(admin()).get("/api/metrics/traffic?range=24h").then().statusCode(200)
                .body("routes.domain", hasItems("mtr.test.local", "stari.test.local", "_other"))
                .body("routes.find { it.domain == 'mtr.test.local' }.service", equalTo(WEB))
                .body("routes.find { it.domain == 'mtr.test.local' }.container", equalTo("web"))
                .body("routes.find { it.domain == 'stari.test.local' }.upstream", equalTo("203.0.113.5:80"))
                .body("routes.find { it.domain == 'stari.test.local' }.service", nullValue())
                .body("edge", equalTo("edge"))
                .body("totals.keySet()", hasItems("rps", "e5pct"));
        // node.view bez prava na servis: ruta servisa se ne vidi (ni u top 5), vanjska ruta i _other da
        RbacFixture.writeRbac(git, RbacFixture.RBAC.replace("assignments:\n", """
                - id: nodeonly
                  name: Samo nodeovi
                  perms: [node.view]
                assignments:
                - {user: viewer-office, role: nodeonly, scope: cluster}
                """));
        try {
            String nodeOnly = login("viewer-office");
            as(nodeOnly).get("/api/metrics/traffic").then().statusCode(200)
                    .body("routes.domain", not(hasItem("mtr.test.local")))
                    .body("routes.domain", hasItems("stari.test.local", "_other"));
            as(nodeOnly).get("/api/metrics/overview").then().statusCode(200)
                    .body("top5.domain", not(hasItem("mtr.test.local")));
            as(nodeOnly).get("/api/metrics/nodes/edge").then().statusCode(200)
                    .body("services.service", not(hasItem(WEB)));
        } finally {
            RbacFixture.writeRbac(git, RbacFixture.RBAC);
        }
    }

    @Test
    void busiestSortedByMaxOfThree() {
        List<NodeLoad> busiest = MetricsViews.busiest(List.of(
                new NodeLoad("a", 10.0, 20.0, 95.0, "ok"),
                new NodeLoad("b", 90.0, 10.0, 10.0, "ok"),
                new NodeLoad("c", null, null, null, null),
                new NodeLoad("d", 50.0, 60.0, 40.0, "ok"),
                new NodeLoad("e", 1.0, 1.0, 1.0, "ok"),
                new NodeLoad("f", 2.0, 2.0, 2.0, "ok"),
                new NodeLoad("g", 3.0, 3.0, 3.0, "ok")));
        assertEquals(List.of("a", "b", "d", "g", "f", "e"), busiest.stream().map(NodeLoad::node).toList());
    }

    @Test
    void rangeInvalidIs400() {
        as(admin()).get("/api/metrics/traffic?range=2h").then().statusCode(400).body("code", equalTo("RANGE_INVALID"));
        as(admin()).get("/api/metrics/nodes/edge?range=1y").then().statusCode(400);
        as(admin()).get("/api/metrics/services/" + X + "?range=24H").then().statusCode(400);
        // prazan parametar je zadani raspon (24 h)
        as(admin()).get("/api/metrics/services/" + X + "?range=").then().statusCode(200);
    }

    @Test
    void noDataIsNullNotZero() {
        Mockito.when(latest.node(Mockito.anyString())).thenReturn(Optional.empty());
        Mockito.when(latest.hosts()).thenReturn(Map.of());
        as(admin()).get("/api/metrics/overview").then().statusCode(200)
                .body("rps", nullValue()).body("e5pct", nullValue())
                .body("nodes.edge.cpu", nullValue()).body("nodes.edge.disk", nullValue());
        as(admin()).get("/api/metrics/nodes/edge").then().statusCode(200)
                .body("now.cpu", nullValue()).body("memTotal", nullValue()).body("rxBps", nullValue())
                .body("series.cpu.values[0]", nullValue());
        as(admin()).get("/api/metrics/services/" + WEB).then().statusCode(200)
                .body("containers[0].cpu", nullValue()).body("containers[0].state", nullValue())
                .body("dataBytes", nullValue()).body("traffic", nullValue());
        as(admin()).get("/api/metrics/traffic").then().statusCode(200)
                .body("routes.find { it.domain == 'mtr.test.local' }.rps", nullValue());
    }

    @Test
    void thresholdsAndDuTimeExposedReadOnly() {
        Mockito.when(latest.node(Mockito.anyString())).thenReturn(Optional.empty());
        Mockito.when(latest.hosts()).thenReturn(Map.of());
        commit(Map.of(RepoPaths.monitoringYml(), """
                thresholds: {cpu: 80, mem: 70, disk: 60, diskCritical: 95, cpuWindowMinutes: 5}
                nodes:
                  edge: {cpu: 90}
                """), Set.of());
        store.putDu("edge", "data", Map.of(WEB, 1000L), 1_700_000_000L);
        store.putDu("edge", "backups", Map.of(WEB, 500L), 1_700_000_100L);
        try {
            String admin = admin();
            as(admin).get("/api/metrics/nodes/edge").then().statusCode(200)
                    .body("thresholds.cpu", equalTo(90)).body("thresholds.disk", equalTo(60))
                    .body("services.find { it.service == '" + WEB + "' }.duTs", equalTo(1_700_000_100));
            as(admin).get("/api/metrics/nodes").then().statusCode(200)
                    .body("thresholds.edge.cpu", equalTo(90)).body("thresholds.edge.mem", equalTo(70));
            as(admin).get("/api/metrics/overview").then().statusCode(200)
                    .body("thresholds.edge.diskCritical", equalTo(95));
            as(admin).get("/api/metrics/services/" + WEB).then().statusCode(200)
                    .body("duTs", equalTo(1_700_000_100)).body("dataBytes", equalTo(1000));
        } finally {
            store.putDu("edge", "data", Map.of(), 0);
            store.putDu("edge", "backups", Map.of(), 0);
            commit(Map.of(), Set.of(RepoPaths.monitoringYml()));
        }
    }
}
