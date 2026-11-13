package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** {@code PUT /api/nodes/{n}/mode}: način rada noda (SSH ili agent), jedan commit i posao na nodeu. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class NodeModeResourceTest {

    static final String EDGE_YML = "nodes/edge.yml";
    static final String W1 = "nodes/w1.yml";
    static final String W2 = "nodes/w2.yml";
    static final String W1_KEY = "secrets/agent/w1.age";

    @InjectMock
    NodeExecutors executors;

    @Inject
    GitStore git;

    @Inject
    AgeIdentity identity;

    @Inject
    JobService jobs;

    @Inject
    UserStore users;

    static final String PROBE_401 = "wget: server returned error: HTTP/1.1 401 Unauthorized\n";

    String token;
    byte[] edgeBefore;
    RecordingExecutor w1;

    @BeforeEach
    void setUp() {
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
        w1 = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such container"))
                .when("docker exec spaas-metrics", new ExecResult(1, PROBE_401, ""));
        Mockito.when(executors.forNode("w1")).thenReturn(w1);
        edgeBefore = git.read(EDGE_YML).orElseThrow();
        edge("deny");
        startPushing();
    }

    @Inject
    net.slavus.spaas.metrics.MetricsCollector collector;

    /** Lažni agent noda w1: push uzorka svakih 100 ms (posao nakon provjere dosega čeka prvi push). */
    volatile Thread pusher;

    void startPushing() {
        pusher = Thread.ofVirtual().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                long ts = java.time.Instant.now().getEpochSecond();
                collector.ingest("w1", new java.io.BufferedReader(new java.io.StringReader(
                        "@sample " + ts + " 1\n@end\n")), net.slavus.spaas.metrics.MetricsCollector.SOURCE_AGENT);
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    void stopPushing() throws InterruptedException {
        pusher.interrupt();
        pusher.join(5000);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        stopPushing();
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            Set<String> deletes = new java.util.TreeSet<>();
            for (String p : List.of(W1, W2, W1_KEY)) {
                if (git.read(p).isPresent()) deletes.add(p);
            }
            CommitPush.run(git, git.head(), Map.of(EDGE_YML, edgeBefore), deletes, "test: čišćenje", "test");
        });
    }

    /** Edge s wg IP-om i zadanom politikom vatrozida (null: preuzeti server, deferred) te node w1 s wg IP-om. */
    void edge(String firewallPolicy) {
        String edge = "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n"
                + (firewallPolicy == null ? "" : "firewallPolicy: " + firewallPolicy + "\n");
        Map<String, byte[]> writes = new HashMap<>();
        writes.put(EDGE_YML, edge.getBytes(StandardCharsets.UTF_8));
        writes.put(W1, "name: w1\naddress: 10.0.0.21\nhostKey: SHA256:w\nwgIp: 10.10.0.2\nbasePath: /apps\n"
                .getBytes(StandardCharsets.UTF_8));
        writes.put(W2, "name: w2\naddress: 10.0.0.22\nhostKey: SHA256:v\nbasePath: /apps\n"
                .getBytes(StandardCharsets.UTF_8));
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            CommitPush.run(git, git.head(), writes, Set.of(), "test: edge i w1", "test");
        });
    }

    RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    String yml(String path) {
        return git.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    void await(String jobId) {
        assertTrue(jobs.get(jobId).orElseThrow().await(Duration.ofSeconds(30)), "posao nije završio");
    }

    io.restassured.response.ExtractableResponse<io.restassured.response.Response> mode(String node, String mode) {
        return api().body(Map.of("mode", mode, "expectedHead", git.head())).put("/api/nodes/" + node + "/mode")
                .then().statusCode(200).extract();
    }

    String writtenText(String path) {
        return w1.writes().stream().filter(e -> path.equals(e.path())).reduce((a, b) -> b)
                .map(e -> new String(e.content(), StandardCharsets.UTF_8)).orElse(null);
    }

    @Test
    void modeSwitchOneCommitWithEncryptedKey() {
        String before = git.head();
        // HEAD se pomaknuo od učitanog: 409, bez commita
        api().body(Map.of("mode", "agent", "expectedHead", "0".repeat(40))).put("/api/nodes/w1/mode")
                .then().statusCode(409);
        api().body(Map.of("mode", "nesto", "expectedHead", before)).put("/api/nodes/w1/mode").then().statusCode(422);
        api().body(Map.of("mode", "agent", "expectedHead", before)).put("/api/nodes/nema/mode").then().statusCode(404);
        assertEquals(before, git.head());

        var r = mode("w1", "agent");
        String commit = r.path("commit");
        assertEquals(git.head(), commit);
        assertEquals(List.of(), r.path("warnings"));
        assertEquals(List.of(W1, W1_KEY), git.changedPaths(commit).stream().sorted().toList());
        assertTrue(yml(W1).contains("mode: agent"), yml(W1));
        byte[] cipher = git.read(W1_KEY).orElseThrow();
        assertTrue(new String(cipher, StandardCharsets.ISO_8859_1).startsWith("age-encryption.org/v1"));
        String key = new String(new JaggedAgeCrypto().decrypt(cipher, identity.current()), StandardCharsets.UTF_8);
        assertTrue(key.matches("[A-Za-z0-9+/]{43}="), "32 nasumična bajta, base64");

        await(r.path("jobId"));
        var job = jobs.get(r.path("jobId")).orElseThrow().snapshot();
        assertEquals("ok", job.status(), job.log());
        // zadnji korak: node doseže slušatelj edgea (401 bez potpisa znači da port radi)
        assertTrue(w1.commands().stream().anyMatch(c -> c.startsWith("docker exec spaas-metrics")
                && c.contains("http://10.10.0.1:7080/agent/v1/events")), w1.commands().toString());
        RecordingExecutor.Event keyWrite = w1.writes().stream()
                .filter(e -> "/etc/spaas/agent/key".equals(e.path())).findFirst().orElseThrow();
        assertEquals("600", keyWrite.mode());
        assertEquals(key, new String(keyWrite.content(), StandardCharsets.UTF_8));
        String env = writtenText("/etc/spaas/node/.env");
        assertTrue(env.contains("SPAAS_AGENT_URL=http://10.10.0.1:7080\n"), env);
        assertTrue(env.contains("SPAAS_NODE=w1\n"), env);
        assertTrue(env.contains("SPAAS_METRICS_INTERVAL=5\n"), env);
        assertTrue(w1.commands().stream().anyMatch(c -> c.endsWith(" up -d metrics")), w1.commands().toString());
        // ključ nikad u naredbi (samo stdin zapisa)
        assertFalse(w1.commands().stream().anyMatch(c -> c.contains(key)));
        // popis nodeova pokazuje način
        api().get("/api/nodes").then().statusCode(200)
                .body("find { it.name == 'w1' }.mode", equalTo("agent"))
                .body("find { it.name == 'edge' }.mode", equalTo("ssh"));
    }

    @Test
    void edgeRefused422() {
        String before = git.head();
        api().body(Map.of("mode", "agent", "expectedHead", before)).put("/api/nodes/edge/mode")
                .then().statusCode(422).body("violations[0].code", equalTo("AGENT_NOT_ON_EDGE"));
        api().body(Map.of("mode", "agent", "expectedHead", before)).put("/api/nodes/w2/mode")
                .then().statusCode(422).body("violations[0].code", equalTo("NO_WG_IP"));
        assertEquals(before, git.head());
        assertFalse(git.read("secrets/agent/edge.age").isPresent());
        // postojeći node (bez čarobnjaka) još nema wg IP: agent tek naknadno
        api().body(Map.of("name", "w3", "address", "10.0.0.23", "hostKey", "SHA256:u", "basePath", "/apps",
                "nodeMode", "agent")).post("/api/nodes").then().statusCode(422)
                .body("violations[0].code", equalTo("NO_WG_IP"));
        assertEquals(before, git.head());
    }

    @Test
    void switchBackRemovesSecretAndKeyFile() {
        await(mode("w1", "agent").path("jobId"));
        w1.events().clear();
        var r = mode("w1", "ssh");
        assertEquals(List.of(W1, W1_KEY), git.changedPaths(r.path("commit")).stream().sorted().toList());
        assertFalse(git.read(W1_KEY).isPresent());
        assertFalse(yml(W1).contains("agent"), yml(W1));
        await(r.path("jobId"));
        assertTrue(w1.commands().stream().anyMatch(c -> c.contains("rm -f /etc/spaas/agent/key")),
                w1.commands().toString());
        String env = writtenText("/etc/spaas/node/.env");
        assertFalse(env.contains("SPAAS_AGENT_URL"), env);
        assertTrue(env.contains("SPAAS_METRICS_INTERVAL=15\n"), env);
        // isti način još jednom: bez commita, posao ponovno usklađuje node
        String head = git.head();
        var again = mode("w1", "ssh");
        assertEquals(head, again.path("commit"));
        await(again.path("jobId"));
    }

    /** Uklanjanje noda briše i ključ agenta (u istom commitu). */
    @Test
    void removeNodeDeletesAgentKey() {
        await(mode("w1", "agent").path("jobId"));
        assertTrue(git.read(W1_KEY).isPresent());
        String commit = api().delete("/api/nodes/w1").then().statusCode(200).extract().path("commit");
        assertTrue(git.changedPaths(commit).contains(W1_KEY), git.changedPaths(commit).toString());
        assertFalse(git.read(W1_KEY).isPresent());
        assertFalse(git.read(W1).isPresent());
    }

    /** Node ne doseže port agenta na edgeu: posao javlja AGENT_UNREACHABLE s razlogom, node ostaje na SSH čitanju. */
    @Test
    void agentUnreachableWarned() {
        // pravila RecordingExecutora: prvo pobjeđuje, pa novi izvršitelj
        w1 = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such container"))
                .when("docker exec spaas-metrics", new ExecResult(1,
                        "wget: can't connect to remote host (10.10.0.1): Connection refused\n", ""));
        Mockito.when(executors.forNode("w1")).thenReturn(w1);
        var r = mode("w1", "agent");
        await(r.path("jobId"));
        var job = jobs.get(r.path("jobId")).orElseThrow().snapshot();
        assertEquals("AGENT_UNREACHABLE", job.code());
        assertTrue(job.steps().stream().anyMatch(st -> st.status().equals("failed")
                && st.detail().contains("Connection refused")), job.steps().toString());
        assertTrue(yml(W1).contains("mode: agent"));
    }

    /**
     * Port odgovara (npr. drugi servis na tom portu), ali push agenta ne stiže u roku (krivi izvor nakon NAT-a,
     * pomaknut sat): AGENT_UNREACHABLE s razlogom.
     */
    @Test
    void noPushAfterProbeIsUnreachable() throws Exception {
        stopPushing();
        Thread.sleep(200);
        var r = mode("w1", "agent");
        await(r.path("jobId"));
        var job = jobs.get(r.path("jobId")).orElseThrow().snapshot();
        assertEquals("AGENT_UNREACHABLE", job.code(), job.log());
        assertTrue(job.steps().stream().anyMatch(st -> st.status().equals("failed")
                && st.detail().contains("push")), job.steps().toString());
    }

    /** wg IP edgea ide u naredbu provjere na nodeu: mora biti IPv4. */
    @Test
    void invalidEdgeWgIpRefused() {
        Map<String, byte[]> writes = Map.of(EDGE_YML, ("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"
                + "wgIp: \"10.10.0.1'; touch /tmp/x; '\"\nfirewallPolicy: deny\n").getBytes(StandardCharsets.UTF_8));
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            CommitPush.run(git, git.head(), writes, Set.of(), "test: loš wg IP edgea", "test");
        });
        String before = git.head();
        api().body(Map.of("mode", "agent", "expectedHead", before)).put("/api/nodes/w1/mode")
                .then().statusCode(422).body("violations[0].code", equalTo("NO_WG_IP"));
        assertEquals(before, git.head());
    }

    /**
     * Agent mijenja samo kontejner spaas-metrics: spaas-node koji radi s istim composeom (i varijablama noda) ostaje,
     * pokreće se samo {@code up -d metrics}.
     */
    @Test
    void runningSpaasNodeLeftAlone() throws Exception {
        byte[] compose;
        try (var in = net.slavus.spaas.backup.BackupInstaller.class.getResourceAsStream("/deploy/node/compose.yml")) {
            compose = in.readAllBytes();
        }
        RecordingExecutor running = new RecordingExecutor()
                .when("docker inspect --type container", new ExecResult(0, "true spaas-node\n", ""))
                .when("docker exec spaas-metrics", new ExecResult(1, PROBE_401, ""))
                .seed("/etc/spaas/node/compose.yml", compose)
                .seed("/etc/spaas/node/.env", ("SPAAS_BASE=/apps\nSPAAS_NODE_IMAGE=" + net.slavus.spaas.SpaasImages.node()
                        + "\nSPAAS_METRICS_INTERVAL=15\nSPAAS_METRICS_DU_INTERVAL=1800\n").getBytes(StandardCharsets.UTF_8));
        Mockito.when(executors.forNode("w1")).thenReturn(running);
        await(mode("w1", "agent").path("jobId"));
        List<String> c = running.commands();
        assertTrue(c.stream().anyMatch(x -> x.endsWith(" up -d metrics")), c.toString());
        assertFalse(c.stream().anyMatch(x -> x.contains(" up -d node") || x.contains("docker build")
                || x.contains(" rm -fs node") || x.contains("docker stop")), c.toString());
    }

    @Test
    void viewAs403() {
        RbacFixture.ensure(users, git);
        try {
            String admin = RbacFixture.login("admin", RbacFixture.ADMIN_PASSWORD);
            RbacFixture.as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
            String before = git.head();
            RbacFixture.as(admin).body(Map.of("mode", "agent", "expectedHead", before)).put("/api/nodes/w1/mode")
                    .then().statusCode(403).body("code", equalTo("VIEW_AS_READ_ONLY"));
            RbacFixture.as(admin).delete("/api/auth/view-as").then().statusCode(204);
            assertEquals(before, git.head());
            // bez node.manage: 403
            String viewer = RbacFixture.login("viewer");
            RbacFixture.as(viewer).body(Map.of("mode", "agent", "expectedHead", before)).put("/api/nodes/w1/mode")
                    .then().statusCode(403);
        } finally {
            RbacFixture.resetRbac(git);
        }
    }

    @Test
    void deferredEdgeWarnsPublicPort() {
        edge(null);
        var r = mode("w1", "agent");
        assertEquals("AGENT_PORT_PUBLIC", r.path("warnings[0].code"));
        await(r.path("jobId"));
    }
}
