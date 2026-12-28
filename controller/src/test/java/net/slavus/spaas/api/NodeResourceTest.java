package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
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
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.HostKeyProber;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.GitLog;
import net.slavus.spaas.testsupport.Jobs;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class NodeResourceTest {

    @InjectMock
    NodeExecutors executors;

    @InjectMock
    HostKeyProber prober;

    @Inject
    GitStore git;

    String token;

    @BeforeEach
    void login() {
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    private static Map<String, Object> node(String name) {
        return Map.of("name", name, "address", "10.0.0.5", "hostKey", "SHA256:abc", "basePath", "/apps");
    }

    @Test
    void probeReturnsFingerprint() {
        Mockito.when(prober.probe("10.0.0.5", 2222)).thenReturn("SHA256:zzz");
        api().body(Map.of("address", "10.0.0.5", "port", 2222)).post("/api/nodes/probe")
                .then().statusCode(200).body("fingerprint", equalTo("SHA256:zzz"));
    }

    @Test
    void probeConnectionErrorIs502() {
        Mockito.when(prober.probe(Mockito.anyString(), Mockito.anyInt())).thenThrow(new IllegalStateException("odbijeno"));
        api().body(Map.of("address", "10.0.0.6", "port", 22)).post("/api/nodes/probe")
                .then().statusCode(502).body("error", containsString("odbijeno"));
    }

    @Test
    void addNodeCommitsYml() {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);

        var added = api().body(node("worker-1")).post("/api/nodes").then().statusCode(200).extract();
        String commit = added.path("commit");
        Jobs.await(jobService, added.path("jobId"));

        assertEquals(commit, git.head());
        assertEquals(1, ex.commands().size());
        assertTrue(ex.commands().get(0).startsWith("docker version"));
        String yml = new String(git.read("nodes/worker-1.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(yml.contains("address: 10.0.0.5"), yml);
        assertTrue(yml.contains("sshPort: 22"), yml);
        assertTrue(yml.contains("sshUser: root"), yml);
        assertTrue(yml.contains("hostKey: SHA256:abc"), yml);
        assertTrue(yml.contains("basePath: /apps"), yml);

        ArgumentCaptor<net.slavus.spaas.repo.NodeConfig> cfg = ArgumentCaptor.forClass(net.slavus.spaas.repo.NodeConfig.class);
        Mockito.verify(executors).forConfig(cfg.capture());
        assertEquals("SHA256:abc", cfg.getValue().hostKey());

        api().get("/api/nodes").then().statusCode(200)
                .body("name", hasItem("worker-1"))
                .body("find { it.name == 'worker-1' }.edge", equalTo(false))
                .body("find { it.name == 'edge' }.edge", equalTo(true));
    }

    @Inject
    net.slavus.spaas.jobs.JobService jobService;

    /**
     * Dodavanje postojećeg noda vraća {@code {commit, jobId}} odmah: image {@code spaas-node} (povlačenje iz registryja,
     * a kad ne uspije build iz ugrađenog konteksta, minute) dolazi u poslu, ne u HTTP zahtjevu.
     */
    @Test
    void addNodeDoesNotBuildInRequest() throws Exception {
        RecordingExecutor check = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(check);
        var started = new java.util.concurrent.CountDownLatch(1);
        var gate = new java.util.concurrent.CountDownLatch(1);
        RecordingExecutor node = new RecordingExecutor()
                .when(c -> c.startsWith("docker image inspect"), () -> new ExecResult(1, "", "No such image"))
                .when(c -> c.contains("docker pull"), () -> new ExecResult(1, "", "manifest unknown"))
                .when(c -> c.startsWith("docker build"), () -> {
                    started.countDown();
                    try {
                        gate.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new ExecResult(0, "", "");
                });
        Mockito.when(executors.forNode("w-img")).thenReturn(node);
        try {
            var res = api().body(node("w-img")).post("/api/nodes").then().statusCode(200).extract();
            String jobId = res.path("jobId");
            assertEquals(git.head(), res.path("commit"));
            assertTrue(started.await(20, java.util.concurrent.TimeUnit.SECONDS), "build počinje u poslu");
            api().get("/api/jobs/" + jobId).then().statusCode(200).body("status", equalTo("running"));
            gate.countDown();
            assertTrue(jobService.get(jobId).orElseThrow().await(java.time.Duration.ofSeconds(30)));
            api().get("/api/jobs/" + jobId).then().statusCode(200).body("status", equalTo("ok"));
            List<String> cmds = node.commands();
            int pull = indexOf(cmds, "docker pull -q '" + net.slavus.spaas.SpaasImages.node() + "'");
            int build = indexOf(cmds, "-t '" + net.slavus.spaas.SpaasImages.node() + "'");
            assertTrue(pull >= 0 && build > pull, "najprije registry, pa build: " + cmds);
            // node je postojeći (preuzeti) server: bez origin i bez pripreme
            String yml = new String(git.read("nodes/w-img.yml").orElseThrow(), StandardCharsets.UTF_8);
            assertFalse(yml.contains("origin"), yml);
            assertFalse(yml.contains("provisioning"), yml);
        } finally {
            gate.countDown();
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                    Map.of(), java.util.Set.of("nodes/w-img.yml"), "test: čišćenje", "test"));
        }
    }

    private static int indexOf(List<String> cmds, String part) {
        for (int i = 0; i < cmds.size(); i++) {
            if (cmds.get(i).contains(part)) return i;
        }
        return -1;
    }

    @Test
    void provisionModeRejectsNonRootBeforeJob() {
        String before = git.head();
        api().body(Map.of("name", "w-prov", "address", "10.0.0.7", "hostKey", "SHA256:abc", "mode", "provision",
                "user", "ubuntu", "password", "Tajna-Lozinka-987!")).post("/api/nodes")
                .then().statusCode(422).body("error", containsString("root"))
                .body("error", org.hamcrest.Matchers.not(containsString("Tajna-Lozinka-987!")));
        api().body(Map.of("name", "w-prov", "address", "10.0.0.7", "hostKey", "SHA256:abc", "mode", "nesto"))
                .post("/api/nodes").then().statusCode(422);
        assertEquals(before, git.head());
    }

    /**
     * Uspješan pregled (skripta) je u {@code ProvisionServiceTest}: treba ključ kontrolera, a ApiTestResource ga
     * namjerno nema (pravi SshNodeExecutors bi ga učitao kroz MINA u Quarkusovu classloaderu, pa bi kasniji obični
     * testovi u istom JVM-u pali na EdDSA ClassCastException).
     */
    @Test
    void previewValidatesProfiles() {
        api().body(Map.of("name", "w-prev", "profiles", java.util.List.of("nema-ga"))).post("/api/nodes/preview")
                .then().statusCode(422).body("error", containsString("nema-ga"));
        api().body(Map.of("name", "Loše", "profiles", java.util.List.of())).post("/api/nodes/preview")
                .then().statusCode(422);
    }

    @Test
    void probeWithConfirmedHostKeyReturnsDistroAndHardware() {
        Mockito.when(prober.probe("10.0.0.8", 22)).thenReturn("SHA256:zzz");
        RecordingExecutor ex = new RecordingExecutor()
                .when("cat /etc/os-release", new ExecResult(0, "ID=rocky\nVERSION_ID=\"9.4\"\n", ""))
                .when("nproc", new ExecResult(0, "8\n", ""))
                .when("cat /proc/meminfo", new ExecResult(0, "MemTotal: 16384000 kB\n", ""))
                .when("df -Pk", new ExecResult(0, "Filesystem 1024-blocks\n/dev/sda 167772160 1 1 1% /\n", ""))
                .when("docker version", new ExecResult(0, "27.3.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        api().body(Map.of("address", "10.0.0.8", "hostKey", "SHA256:zzz")).post("/api/nodes/probe")
                .then().statusCode(200).body("fingerprint", equalTo("SHA256:zzz")).body("access", equalTo(true))
                .body("os", equalTo("rocky")).body("version", equalTo("9.4")).body("family", equalTo("rhel"))
                .body("supported", equalTo(true)).body("cpu", equalTo(8)).body("memMb", equalTo(16000))
                .body("diskGb", equalTo(160)).body("dockerVersion", equalTo("27.3.1"));
        ArgumentCaptor<net.slavus.spaas.repo.NodeConfig> cfg = ArgumentCaptor.forClass(
                net.slavus.spaas.repo.NodeConfig.class);
        Mockito.verify(executors).forConfig(cfg.capture());
        assertEquals("SHA256:zzz", cfg.getValue().hostKey(), "prijava strogo prema potvrđenom otisku");
        // drugi otisak od potvrđenog: 422, bez prijave
        api().body(Map.of("address", "10.0.0.8", "hostKey", "SHA256:drugi")).post("/api/nodes/probe")
                .then().statusCode(422);
        // bez otiska samo otisak (kao prije)
        api().body(Map.of("address", "10.0.0.8")).post("/api/nodes/probe").then().statusCode(200)
                .body("os", org.hamcrest.Matchers.nullValue());
    }

    @Test
    void addNodeRejectsWhenDockerMissing() {
        String before = git.head();
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(127, "", "docker: not found"));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);

        api().body(node("worker-2")).post("/api/nodes")
                .then().statusCode(422).body("error", containsString("Docker"));
        assertEquals(before, git.head());
        assertTrue(git.read("nodes/worker-2.yml").isEmpty());
    }

    @Test
    void addNodeRejectsHostKeyMismatch() {
        Mockito.when(executors.forConfig(Mockito.any())).thenThrow(new HostKeyMismatchException("SHA256:abc", "SHA256:other"));
        api().body(node("worker-3")).post("/api/nodes")
                .then().statusCode(422).body("error", containsString("SHA256:other"));
        assertTrue(git.read("nodes/worker-3.yml").isEmpty());
    }

    @Test
    void invalidNodeName422() {
        api().body(node("Loše Ime")).post("/api/nodes").then().statusCode(422);
    }

    @Test
    void invalidBasePath422() {
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(new RecordingExecutor());
        api().body(Map.of("name", "w-rel", "address", "10.0.0.5", "hostKey", "SHA256:abc", "basePath", "apps"))
                .post("/api/nodes").then().statusCode(422);
        api().body(Map.of("name", "w-dots", "address", "10.0.0.5", "hostKey", "SHA256:abc", "basePath", "/apps/../etc"))
                .post("/api/nodes").then().statusCode(422);
        api().body(Map.of("name", "w-none", "address", "10.0.0.5", "hostKey", "SHA256:abc"))
                .post("/api/nodes").then().statusCode(422);
    }

    @Test
    void duplicateNode422() {
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(new RecordingExecutor());
        api().body(node("edge")).post("/api/nodes").then().statusCode(422);
    }

    private void commitService(String name, net.slavus.spaas.repo.ServiceSpec.Adoption adoption) {
        var spec = new net.slavus.spaas.repo.ServiceSpec(name, "w-base", null, null, null, null, null, null, adoption);
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                Map.of("services/" + name + "/app.yml", net.slavus.spaas.repo.RepoYaml.write(spec)),
                java.util.Set.of(), "test", "test"));
    }

    @Test
    void basePathChangesOnlyWithoutManagedServices() {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        // svaki 200 pokreće instalaciju backupa na nodeu (posao), a ona servisu bez restic lozinke lozinku commita:
        // posao koji još radi kad se dolje doda managed-x pomaknuo bi HEAD usred provjere
        Jobs.await(jobService, api().body(node("w-base")).post("/api/nodes").then().statusCode(200)
                .extract().path("jobId"));

        Jobs.await(jobService, api().body(Map.of("basePath", "/srv/apps/")).patch("/api/nodes/w-base").then()
                .statusCode(200).extract().path("jobId"));
        String yml = new String(git.read("nodes/w-base.yml").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(yml.contains("basePath: /srv/apps\n"), yml);
        api().body(Map.of("basePath", "apps")).patch("/api/nodes/w-base").then().statusCode(422);
        api().body(Map.of("basePath", "/apps")).patch("/api/nodes/nema").then().statusCode(404);

        try {
            // nepreuzet servis ostaje u svom izvornom direktoriju: promjena je dopuštena
            commitService("legacy-x", new net.slavus.spaas.repo.ServiceSpec.Adoption(
                    net.slavus.spaas.repo.ServiceSpec.Adoption.State.UNMANAGED, "/opt/x", "x", java.util.List.of("compose.yml"),
                    java.util.List.of()));
            Jobs.await(jobService, api().body(Map.of("basePath", "/apps")).patch("/api/nodes/w-base").then()
                    .statusCode(200).extract().path("jobId"));

            commitService("managed-x", null);
            String before = git.head();
            api().body(Map.of("basePath", "/srv")).patch("/api/nodes/w-base").then().statusCode(422)
                    .body("violations[0].code", equalTo("NODE_HAS_SERVICES"))
                    .body("violations[0].message", containsString("managed-x"));
            assertEquals(before, git.head(), "odbijena promjena ne commita: " + GitLog.recent(git));
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(),
                    java.util.Set.of("services/legacy-x/app.yml", "services/managed-x/app.yml", "nodes/w-base.yml"),
                    "test: čišćenje", "test"));
        }
    }

    @Test
    void removeNodeDeletesYmlPeerAndBackupCredentials() {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        Jobs.await(jobService, api().body(node("w-del")).post("/api/nodes").then().statusCode(200)
                .extract().path("jobId"));
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(
                "wireguard/peers/w-del.pub", ("B".repeat(43) + "=\n").getBytes(StandardCharsets.UTF_8),
                "secrets/backup/w-del.age", new byte[] {1, 2, 3}), java.util.Set.of(), "test", "test"));
        String before = git.head();

        String commit = api().delete("/api/nodes/w-del").then().statusCode(200).extract().path("commit");

        assertEquals(commit, git.head());
        assertTrue(git.read("nodes/w-del.yml").isEmpty());
        assertTrue(git.read("wireguard/peers/w-del.pub").isEmpty());
        assertTrue(git.read("secrets/backup/w-del.age").isEmpty());
        // jedan commit
        var log = git.log(2, null);
        assertEquals("nodeovi: uklonjen w-del", log.get(0).message());
        assertEquals(before, log.get(1).id());
        api().delete("/api/nodes/w-del").then().statusCode(404);
    }

    /** Swarm: uklonjeni node napušta swarm, manager ga briše, a {@code swarm.members} ga gubi u istom commitu. */
    @Test
    void removeNodeLeavesSwarm() {
        byte[] cluster = git.read("cluster.yml").orElseThrow();
        String swarmCluster = new String(cluster, StandardCharsets.UTF_8) + "network: swarm\nswarm:\n  clusterId: clu1\n"
                + "  members: [w-sw]\n";
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(
                "nodes/w-sw.yml", "name: w-sw\naddress: 10.0.0.7\nhostKey: SHA256:w\nwgIp: 10.10.0.7\n"
                        .getBytes(StandardCharsets.UTF_8),
                "cluster.yml", swarmCluster.getBytes(StandardCharsets.UTF_8)), java.util.Set.of(), "test", "test"));
        RecordingExecutor worker = new RecordingExecutor().when("docker info --format '{{json .Swarm}}'",
                new ExecResult(0, "{\"NodeID\":\"w\",\"LocalNodeState\":\"active\",\"ControlAvailable\":false,"
                        + "\"Cluster\":{\"ID\":\"clu1\"}}", ""));
        RecordingExecutor edge = new RecordingExecutor();
        Mockito.when(executors.forNode("w-sw")).thenReturn(worker);
        Mockito.when(executors.forNode("edge")).thenReturn(edge);
        try {
            api().delete("/api/nodes/w-sw").then().statusCode(200);

            assertTrue(worker.commands().contains("docker swarm leave"), worker.commands().toString());
            assertTrue(edge.commands().stream().anyMatch(c -> c.contains("docker node rm --force")
                    && c.contains("10.10.0.7")), edge.commands().toString());
            assertFalse(new String(git.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8).contains("w-sw"));
            assertTrue(git.log(1, null).get(0).paths().contains("cluster.yml"));
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                    Map.of("cluster.yml", cluster), java.util.Set.of(), "test: čišćenje", "test"));
        }
    }

    /** Usred prebacivanja mreže node se ne uklanja (zaustavio bi i nastavak i povratak): 409 NODE_BUSY. */
    @Test
    void removeNodeRefusedDuringNetworkMigration() {
        byte[] cluster = git.read("cluster.yml").orElseThrow();
        String migrating = new String(cluster, StandardCharsets.UTF_8) + "network: swarm\nnetworkMigration:\n"
                + "  from: wireguard\n  to: swarm\n  pending: [w-mig]\n  startedBy: ana\n  startedAt: x\n";
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(
                "nodes/w-mig.yml", "name: w-mig\naddress: 10.0.0.8\nhostKey: SHA256:m\n".getBytes(StandardCharsets.UTF_8),
                "cluster.yml", migrating.getBytes(StandardCharsets.UTF_8)), java.util.Set.of(), "test", "test"));
        try {
            api().delete("/api/nodes/w-mig").then().statusCode(409).body("code", equalTo("NODE_BUSY"));
            assertTrue(git.read("nodes/w-mig.yml").isPresent());
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                    Map.of("cluster.yml", cluster), java.util.Set.of("nodes/w-mig.yml"), "test: čišćenje", "test"));
        }
    }

    @Inject
    javax.sql.DataSource ds;

    @Test
    void removeNodeReportsFailedEdgeSync() throws Exception {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        Jobs.await(jobService, api().body(node("w-warn")).post("/api/nodes").then().statusCode(200)
                .extract().path("jobId"));
        // edge ima WireGuard (ključ u gitu), ali sinkronizacija na edgeu ne uspije
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(
                "wireguard/peers/edge.pub", ("E".repeat(43) + "=\n").getBytes(StandardCharsets.UTF_8)),
                java.util.Set.of(), "test", "test"));
        RecordingExecutor edge = new RecordingExecutor().when("mkdir", new ExecResult(1, "", "disk pun"));
        Mockito.when(executors.forNode("edge")).thenReturn(edge);
        try {
            String commit = api().delete("/api/nodes/w-warn").then().statusCode(200)
                    .body("warning", containsString("disk pun")).extract().path("commit");
            assertEquals(commit, git.head());
            assertTrue(git.read("nodes/w-warn.yml").isEmpty());
            try (var c = ds.getConnection(); var st = c.createStatement();
                    var rs = st.executeQuery("SELECT action, object FROM audit ORDER BY rowid DESC LIMIT 1")) {
                assertTrue(rs.next());
                assertEquals("WireGuard gateway nije sinkroniziran", rs.getString(1));
                assertTrue(rs.getString(2).startsWith("w-warn: "), rs.getString(2));
            }
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(),
                    java.util.Set.of("wireguard/peers/edge.pub"), "test: čišćenje", "test"));
        }
    }

    private long count(String sql, String node) throws Exception {
        try (var c = ds.getConnection(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, node);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void exec(String sql) throws Exception {
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    @Test
    void removeNodeForgetsStateAndReaddedNodeStartsClean() throws Exception {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        api().body(node("w-readd")).post("/api/nodes").then().statusCode(200);
        String t = "2026-11-09T10:00:00Z";
        for (String table : List.of("node_hardening", "node_profile_drift", "node_os_status")) {
            exec("DELETE FROM " + table + " WHERE node = 'w-readd'");
        }
        exec("DELETE FROM os_reboot_plans WHERE window_start = '2099-01-04T03:00:00Z'");
        exec("INSERT INTO node_hardening(node, step, state, updated_at) VALUES ('w-readd', 'keys', 'done', '" + t
                + "')");
        exec("INSERT INTO node_profile_drift(node, checked_at, state, items_json) VALUES ('w-readd', '" + t
                + "', 'drift', '[]')");
        exec("INSERT INTO node_os_status(node, checked_at, error, error_at) VALUES ('w-readd', '" + t
                + "', 'staro', '" + t + "')");
        String window = "'2099-01-04T03:00:00Z', '2099-01-04T05:00:00Z'";
        exec("INSERT INTO os_reboot_plans(batches_json, window_start, window_end, user_name, state, progress_json, "
                + "created_at) VALUES ('[[\"w-readd\"],[\"edge\"]]', " + window + ", 'ana', 'pending', "
                + "'{\"done\":[],\"baselines\":{}}', '" + t + "')");
        exec("INSERT INTO os_reboot_plans(batches_json, window_start, window_end, user_name, state, progress_json, "
                + "created_at) VALUES ('[[\"edge\"]]', " + window + ", 'ana', 'pending', "
                + "'{\"done\":[],\"baselines\":{}}', '" + t + "')");
        try {
            // node u radu se ne uklanja
            nodeOps.requestWait = java.time.Duration.ofMillis(50);
            nodeOps.claim("w-readd", "ažuriranje OS-a");
            String before = git.head();
            api().delete("/api/nodes/w-readd").then().statusCode(409).body("code", equalTo("NODE_BUSY"))
                    .body("holder", equalTo("ažuriranje OS-a"));
            assertEquals(before, git.head());
            nodeOps.release("w-readd");

            api().delete("/api/nodes/w-readd").then().statusCode(200);

            assertTrue(nodeOps.busy("w-readd").isEmpty());
            for (String table : List.of("node_hardening", "node_profile_drift", "node_os_status")) {
                assertEquals(0, count("SELECT COUNT(*) FROM " + table + " WHERE node = ?", "w-readd"), table);
            }
            assertEquals(1, count("SELECT COUNT(*) FROM os_reboot_plans WHERE state = 'cancelled' AND message LIKE "
                    + "'%node uklonjen%' AND batches_json LIKE '%' || ? || '%'", "w-readd"));
            assertEquals(1, count("SELECT COUNT(*) FROM os_reboot_plans WHERE state = 'pending' AND batches_json = "
                    + "?", "[[\"edge\"]]"));

            // isto ime ponovno: bez starog stanja
            api().body(node("w-readd")).post("/api/nodes").then().statusCode(200);
            api().get("/api/nodes").then().statusCode(200)
                    .body("find { it.name == 'w-readd' }.profileState", equalTo("unknown"))
                    .body("find { it.name == 'w-readd' }.updates", org.hamcrest.Matchers.nullValue())
                    .body("find { it.name == 'w-readd' }.busy", org.hamcrest.Matchers.nullValue());
            assertEquals(0, count("SELECT COUNT(*) FROM node_hardening WHERE node = ?", "w-readd"));
        } finally {
            nodeOps.requestWait = net.slavus.spaas.node.NodeOps.REQUEST_WAIT;
            nodeOps.release("w-readd");
            exec("DELETE FROM os_reboot_plans WHERE window_start = '2099-01-04T03:00:00Z'");
            api().delete("/api/nodes/w-readd");
        }
    }

    @Test
    void removeNodeRefusedWithServices() {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        api().body(node("w-svc")).post("/api/nodes").then().statusCode(200);
        var spec = new net.slavus.spaas.repo.ServiceSpec("legacy-svc", "w-svc", null, null, null, null, null, null,
                new net.slavus.spaas.repo.ServiceSpec.Adoption(
                        net.slavus.spaas.repo.ServiceSpec.Adoption.State.UNMANAGED, "/opt/x", "x",
                        java.util.List.of("compose.yml"), java.util.List.of()));
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                Map.of("services/legacy-svc/app.yml", net.slavus.spaas.repo.RepoYaml.write(spec)),
                java.util.Set.of(), "test", "test"));
        try {
            String before = git.head();
            // i nepreuzet servis blokira uklanjanje
            api().delete("/api/nodes/w-svc").then().statusCode(422)
                    .body("violations[0].code", equalTo("NODE_HAS_SERVICES"))
                    .body("violations[0].message", containsString("legacy-svc"));
            assertEquals(before, git.head());
            assertTrue(git.read("nodes/w-svc.yml").isPresent());
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(),
                    java.util.Set.of("services/legacy-svc/app.yml"), "test: čišćenje", "test"));
        }
        api().delete("/api/nodes/w-svc").then().statusCode(200);
    }

    @Test
    void removeEdgeRefused() {
        String before = git.head();
        api().delete("/api/nodes/edge").then().statusCode(422)
                .body("violations[0].code", equalTo("NODE_IS_EDGE"));
        assertEquals(before, git.head());
        assertTrue(git.read("nodes/edge.yml").isPresent());
    }

    @Test
    void discoveryReturnsReport() {
        RecordingExecutor ex = new RecordingExecutor()
                .when("docker version", new ExecResult(0, "{\"Server\":{\"Version\":\"27.0.1\"}}", ""));
        Mockito.when(executors.forNode("edge")).thenReturn(ex);
        api().get("/api/nodes/edge/discovery").then().statusCode(200)
                .body("dockerVersion", equalTo("27.0.1"))
                .body("projects", org.hamcrest.Matchers.notNullValue());
    }

    @Test
    void listExposesNodeDetailsForGui() {
        String yml = """
                name: gui-1
                address: 198.51.100.40
                sshPort: 2222
                sshUser: root
                hostKey: SHA256:gui
                wgIp: 10.10.0.40
                labels:
                  zone: fsn
                  db: ""
                profiles: [tools]
                extraPackages: [nvtop]
                hook: profiles/hooks/gui.sh
                updates: {window: "Sun 03:00-05:00"}
                basePath: /services
                os: {id: rocky, version: "9.4", family: rhel}
                origin: spaas
                hw: {cores: 4, memMb: 16000, diskGb: 160}
                dockerVersion: 27.3.1
                provisioning: failed
                provisioningStep: sshd
                backupSshKey: ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGui spaas-backup@gui-1
                """;
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                Map.of("nodes/gui-1.yml", yml.getBytes(StandardCharsets.UTF_8)), java.util.Set.of(), "test: gui-1",
                "test"));
        try {
            api().get("/api/nodes").then().statusCode(200)
                    .body("find { it.name == 'gui-1' }.sshPort", equalTo(2222))
                    .body("find { it.name == 'gui-1' }.sshUser", equalTo("root"))
                    .body("find { it.name == 'gui-1' }.wgIp", equalTo("10.10.0.40"))
                    .body("find { it.name == 'gui-1' }.labels.zone", equalTo("fsn"))
                    .body("find { it.name == 'gui-1' }.profiles", equalTo(java.util.List.of("tools")))
                    .body("find { it.name == 'gui-1' }.extraPackages", equalTo(java.util.List.of("nvtop")))
                    .body("find { it.name == 'gui-1' }.hook", equalTo("profiles/hooks/gui.sh"))
                    .body("find { it.name == 'gui-1' }.updateWindow", equalTo("Sun 03:00-05:00"))
                    .body("find { it.name == 'gui-1' }.os.id", equalTo("rocky"))
                    .body("find { it.name == 'gui-1' }.os.family", equalTo("rhel"))
                    .body("find { it.name == 'gui-1' }.hw.cores", equalTo(4))
                    .body("find { it.name == 'gui-1' }.hw.diskGb", equalTo(160))
                    .body("find { it.name == 'gui-1' }.dockerVersion", equalTo("27.3.1"))
                    .body("find { it.name == 'gui-1' }.origin", equalTo("spaas"))
                    .body("find { it.name == 'gui-1' }.provisioning", equalTo("failed"))
                    .body("find { it.name == 'gui-1' }.provisioningStep", equalTo("sshd"))
                    .body("find { it.name == 'gui-1' }.backupSshKey", containsString("spaas-backup@gui-1"))
                    // bez provjere profila i ažuriranja: stanje nepoznato, ažuriranja null
                    .body("find { it.name == 'gui-1' }.profileState", equalTo("unknown"))
                    .body("find { it.name == 'gui-1' }.updates", org.hamcrest.Matchers.nullValue());
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                    Map.of(), java.util.Set.of("nodes/gui-1.yml"), "test: čišćenje", "test"));
        }
    }

    @Test
    void cordonedNodeNotRecommended() throws Exception {
        RecordingExecutor ex = new RecordingExecutor().when("docker version", new ExecResult(0, "27.0.1\n", ""));
        Mockito.when(executors.forConfig(Mockito.any())).thenReturn(ex);
        api().body(node("w-cordon")).post("/api/nodes").then().statusCode(200);
        try {
            // zadano: node prima nove servise, a yml ne nosi ključ
            api().get("/api/nodes").then().body("find { it.name == 'w-cordon' }.schedulable", equalTo(true));
            assertFalse(new String(git.read("nodes/w-cordon.yml").orElseThrow(), StandardCharsets.UTF_8)
                    .contains("schedulable"));

            String commit = api().body(Map.of("value", false)).put("/api/nodes/w-cordon/schedulable").then()
                    .statusCode(200).extract().path("commit");
            assertEquals(commit, git.head());
            assertTrue(new String(git.read("nodes/w-cordon.yml").orElseThrow(), StandardCharsets.UTF_8)
                    .contains("schedulable: false\n"));
            api().get("/api/nodes").then().body("find { it.name == 'w-cordon' }.schedulable", equalTo(false));
            try (var c = ds.getConnection(); var st = c.createStatement();
                    var rs = st.executeQuery("SELECT action, object FROM audit ORDER BY rowid DESC LIMIT 1")) {
                assertTrue(rs.next());
                assertEquals("node: smještaj novih servisa isključen", rs.getString(1));
                assertEquals("w-cordon", rs.getString(2));
            }

            // povratak na zadano: ključ nestaje iz yml-a
            api().body(Map.of("value", true)).put("/api/nodes/w-cordon/schedulable").then().statusCode(200);
            assertFalse(new String(git.read("nodes/w-cordon.yml").orElseThrow(), StandardCharsets.UTF_8)
                    .contains("schedulable"));
            api().get("/api/nodes").then().body("find { it.name == 'w-cordon' }.schedulable", equalTo(true));

            api().body(Map.of("value", false)).put("/api/nodes/nema/schedulable").then().statusCode(404);
            api().body(Map.of()).put("/api/nodes/w-cordon/schedulable").then().statusCode(422);
        } finally {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(),
                    java.util.Set.of("nodes/w-cordon.yml"), "test: čišćenje", "test"));
        }
    }

    @Inject
    net.slavus.spaas.node.NodeOps nodeOps;

    @Test
    void busyNodeShowsHolderInListAndActionsAre409() {
        nodeOps.claim("edge", "restart noda");
        try {
            api().get("/api/nodes").then().statusCode(200)
                    .body("find { it.name == 'edge' }.busy", equalTo("restart noda"));
            nodeOps.requestWait = java.time.Duration.ofMillis(50);
            api().post("/api/nodes/edge/reboot").then().statusCode(409)
                    .body("code", equalTo("NODE_BUSY"))
                    .body("holder", equalTo("restart noda"))
                    .body("error", containsString("restart noda"));
        } finally {
            nodeOps.requestWait = net.slavus.spaas.node.NodeOps.REQUEST_WAIT;
            nodeOps.release("edge");
        }
        api().get("/api/nodes").then().statusCode(200)
                .body("find { it.name == 'edge' }.busy", org.hamcrest.Matchers.nullValue());
    }

    @Test
    void updatesSummaryFromOsStatus() {
        var s = new net.slavus.spaas.osupdate.OsUpdateStatus("n", 12, 3, true, "6.1", java.time.Instant.EPOCH,
                java.util.List.of(), java.time.Instant.parse("2026-11-09T10:00:00Z"), java.util.List.of(), false);
        var u = net.slavus.spaas.api.dto.NodeSummary.Updates.of(s);
        assertEquals(12, u.available());
        assertEquals(3, u.security());
        assertTrue(u.rebootRequired());
        assertEquals("2026-11-09T10:00:00Z", u.checkedAt());
        assertEquals(null, net.slavus.spaas.api.dto.NodeSummary.Updates.of(null));
    }

    @Test
    void statusTellsGuiEdgeAndPlacementPolicy() {
        api().get("/api/status").then().statusCode(200)
                .body("edgeNode", equalTo("edge"))
                .body("gatewayNode", equalTo("edge"))
                // klaster bez zapisa: stara zadana bazna putanja i mreža gatewaya
                .body("basePath", equalTo("/services"))
                .body("gatewayNetwork", equalTo("edge"))
                .body("allowServicesOnEdge", equalTo(true));
    }

    @Test
    void handshakesEndpointWithoutPeersDoesNotTouchEdge() {
        // testni repo nema wireguard/peers/*.pub: prazan odgovor bez SSH-a na edge
        // (greška edgea u tijelu odgovora pokrivena je u NodeAttentionTest)
        api().get("/api/attention/handshakes").then().statusCode(200)
                .body("ages.size()", equalTo(0))
                .body("error", org.hamcrest.Matchers.nullValue());
        Mockito.verify(executors, Mockito.never()).forNode("edge");
    }

    @Test
    void discoveryUnknownNode404() {
        api().get("/api/nodes/nema/discovery").then().statusCode(404);
    }

    @Test
    void unauthenticated401() {
        given().get("/api/nodes").then().statusCode(401);
        given().get("/api/nodes/edge/discovery").then().statusCode(401);
        given().contentType(ContentType.JSON).body("{}").post("/api/nodes").then().statusCode(401);
        given().contentType(ContentType.JSON).body("{}").post("/api/nodes/probe").then().statusCode(401);
        given().delete("/api/nodes/edge").then().statusCode(401);
    }

    @Test
    void installStartsJobForKnownIdleNode() {
        nodeOps.requestWait = java.time.Duration.ofMillis(50);
        try {
            api().post("/api/nodes/nema/install").then().statusCode(404);
            nodeOps.claim("edge", "restart noda");
            try {
                api().post("/api/nodes/edge/install").then().statusCode(409)
                        .body("code", equalTo("NODE_BUSY"))
                        .body("holder", equalTo("restart noda"));
            } finally {
                nodeOps.release("edge");
            }
            String jobId = api().post("/api/nodes/edge/install").then().statusCode(200)
                    .extract().path("jobId");
            assertTrue(jobId != null && !jobId.isBlank());
            api().queryParam("action", NodeResource.AUDIT_INSTALL).get("/api/audit").then().statusCode(200)
                    .body("entries.object", hasItem("edge"));
        } finally {
            nodeOps.requestWait = net.slavus.spaas.node.NodeOps.REQUEST_WAIT;
        }
    }

    /**
     * GUI šalje POST bez tijela i bez Content-Typea ({@code request('POST', path)}): akcije noda bez tijela ne smiju dati
     * 415 zbog {@code @Consumes(JSON)} klase (gumb „Ponovi instalaciju spaas-node“ je zato padao).
     */
    @Test
    void bodylessNodeActionsAcceptRequestWithoutContentType() {
        for (String action : java.util.List.of("install", "provision", "profile/check", "profile/apply",
                "os-updates/check", "reboot")) {
            int code = given().cookie("spaas_session", token).post("/api/nodes/nema/" + action).statusCode();
            assertTrue(code != 415, action + ": " + code);
        }
        // i brisanja bez tijela (ostale akcije pokriva BodylessActionConsumesTest)
        for (String path : java.util.List.of("/api/nodes/nema", "/api/cluster/ssh-keys/nema",
                "/api/templates/catalogs/nema")) {
            int code = given().cookie("spaas_session", token).delete(path).statusCode();
            assertTrue(code != 415, path + ": " + code);
        }
    }
}
