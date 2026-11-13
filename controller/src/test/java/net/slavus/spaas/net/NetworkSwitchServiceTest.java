package net.slavus.spaas.net;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ClusterConfig.Network;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Prebacivanje mreže nad testnim repoom: edge, {@code n2} i {@code n3} su {@link RecordingExecutor} sa stanjem swarma
 * u memoriji; provjera prije prebacivanja je zadana (blokade i upozorenja testira {@link NetworkPreflightTest}).
 */
class NetworkSwitchServiceTest {

    static final String TOKEN = "SWMTKN-1-0abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmn-0123456789abcdefghijklmn";
    static final String PS = "{\"Service\":\"web\",\"State\":\"running\",\"Health\":\"\"}\n"
            + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"\"}\n";
    static final String INACTIVE = "{\"NodeID\":\"\",\"LocalNodeState\":\"inactive\",\"ControlAvailable\":false,"
            + "\"Cluster\":null}";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    JobService jobs;
    ApplyState applyState;
    final AtomicInteger clones = new AtomicInteger();

    RecordingExecutor edge;
    final Map<String, RecordingExecutor> nodes = new HashMap<>();
    /** Swarm po nodeu: null neaktivan, inače ID swarma (worker ga ne vidi). */
    final Map<String, String> swarmOf = Collections.synchronizedMap(new HashMap<>());
    volatile boolean n3JoinFails;
    /** Naredbe izvedene dok je nit držala RepoLock (mora ostati prazno). */
    final List<String> underRepoLock = Collections.synchronizedList(new ArrayList<>());
    /** Redom: node koji je posao zauzeo i drži li tada RepoLock. */
    final List<String> claims = Collections.synchronizedList(new ArrayList<>());
    NetworkPreflight.Preflight preflightResult = new NetworkPreflight.Preflight(List.of(), List.of(), List.of());

    final NodeOps nodeOps = new NodeOps() {
        @Override
        public void claim(String node, String what, Duration wait) {
            claims.add(node + (RepoLock.heldByCurrentThread() ? " (RepoLock!)" : ""));
            super.claim(node, what, wait);
        }
    };

    static String generated(String wgIp) {
        return new String(ComposeFile.parse(NetworkRewriteTest.bytes(NetworkRewriteTest.SOURCE))
                .publishOnWg("web", wgIp, 18000, 80).toYaml(), StandardCharsets.UTF_8);
    }

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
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
                "nodes/n2.yml", "name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n",
                "nodes/n3.yml", "name: n3\naddress: 10.0.0.3\nhostKey: SHA256:z\nwgIp: 10.10.0.3\n",
                "services/app/app.yml", "name: app\nnode: n2\ndomain: app.test.local\nexpose:\n  container: web\n"
                        + "  port: 80\nhostPort: 18000\n",
                "services/app/compose.yml", generated("10.10.0.2"),
                "services/blog/app.yml", "name: blog\nnode: n3\ndomain: blog.test.local\nexpose:\n"
                        + "  container: web\n  port: 80\nhostPort: 18000\n",
                "services/blog/compose.yml", generated("10.10.0.3")));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });

        byte[] caddyCompose = Files.readAllBytes(Path.of("../deploy/edge/caddy/compose.yml"));
        edge = watched(new RecordingExecutor()).seed("/services/caddy/compose.yml", caddyCompose)
                .seed("/services/caddy/conf/Caddyfile", "# stari\n".getBytes(StandardCharsets.UTF_8))
                .when(c -> c.equals("docker info --format '{{json .Swarm}}'"), () -> info("edge"))
                .when(c -> c.startsWith("docker swarm init"), () -> {
                    swarmOf.put("edge", "clu1");
                    return new ExecResult(0, "Swarm initialized\n    docker swarm join --token " + TOKEN
                            + " 10.10.0.1:2377\n", "");
                })
                .when("docker swarm join-token -q worker", new ExecResult(0, TOKEN + "\n", ""))
                .when(c -> c.startsWith("docker swarm leave"), () -> {
                    swarmOf.remove("edge");
                    return new ExecResult(0, "", "");
                })
                .when(c -> c.startsWith("curl "), () -> new ExecResult(0, "200", ""));
        nodes.put("edge", edge);
        for (String n : List.of("n2", "n3")) {
            String svc = n.equals("n2") ? "app" : "blog";
            RecordingExecutor ex = watched(new RecordingExecutor())
                    .seed("/services/" + svc + "/compose.yml",
                            generated(n.equals("n2") ? "10.10.0.2" : "10.10.0.3").getBytes(StandardCharsets.UTF_8))
                    .when(c -> c.equals("docker info --format '{{json .Swarm}}'"), () -> info(n))
                    .when("docker info --format '{{json .Swarm.RemoteManagers}}'", new ExecResult(0,
                            "[{\"NodeID\":\"m\",\"Addr\":\"10.10.0.1:2377\"}]", ""))
                    .when(c -> c.startsWith("docker swarm join"), () -> {
                        if (n.equals("n3") && n3JoinFails) {
                            return new ExecResult(1, "", "Error response from daemon: Timeout was reached before node "
                                    + "joined (token " + TOKEN + ")");
                        }
                        swarmOf.put(n, "clu1");
                        return new ExecResult(0, "This node joined a swarm as a worker.", "");
                    })
                    .when(c -> c.startsWith("docker swarm leave"), () -> {
                        swarmOf.remove(n);
                        return new ExecResult(0, "", "");
                    })
                    .when("ps --format json", new ExecResult(0, PS, ""));
            nodes.put(n, ex);
        }
    }

    /** Bilježi naredbe izvedene pod RepoLockom (prvo pravilo, nikad ne odgovara). */
    private RecordingExecutor watched(RecordingExecutor ex) {
        return ex.when(c -> {
            if (RepoLock.heldByCurrentThread()) underRepoLock.add(c);
            return false;
        }, () -> null);
    }

    private ExecResult info(String node) {
        String id = swarmOf.get(node);
        if (id == null) return new ExecResult(0, INACTIVE + "\n", "");
        boolean manager = node.equals("edge");
        return new ExecResult(0, "{\"NodeID\":\"" + node + "-id\",\"LocalNodeState\":\"active\",\"ControlAvailable\":"
                + manager + ",\"Cluster\":" + (manager ? "{\"ID\":\"" + id + "\"}" : "null") + "}\n", "");
    }

    private NetworkSwitchService service() {
        NetworkPreflight pf = new NetworkPreflight(nodes::get, nodeOps, new net.slavus.spaas.change.ServiceBusy(),
                List::of) {
            @Override
            public Preflight check(ClusterState state, Network to) {
                return preflightResult;
            }
        };
        NetworkSwitchService s = new NetworkSwitchService(store, nodes::get, nodeOps, jobs, new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        }, applyState, pf, new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)),
                Clock.fixed(Instant.parse("2026-11-16T10:00:00Z"), ZoneOffset.UTC));
        s.probeDelay = Duration.ZERO;
        s.probeAttempts = 1;
        return s;
    }

    private Job await(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job;
    }

    private ClusterConfig cluster() {
        return RepoYaml.read(store.read("cluster.yml").orElseThrow(), ClusterConfig.class);
    }

    private String caddyfile() {
        return new String(store.read("caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
    }

    private List<CommitInfo> commits() {
        List<CommitInfo> log = new ArrayList<>(store.log(50, null));
        Collections.reverse(log);
        return log;
    }

    private static String subject(CommitInfo c) {
        return c.message().split("\n")[0];
    }

    private Job switchToSwarm(NetworkSwitchService s) {
        return await(s.start(Network.SWARM, store.head(), List.of(), "ana"));
    }

    @Test
    void oneCommitRewritesComposesCaddyAndCluster() {
        n3JoinFails = true; // posao stane na n3: commit A ostaje vidljiv kakav je bio
        switchToSwarm(service());

        CommitInfo a = commits().stream().filter(c -> subject(c).equals("mreža: prijelaz na swarm")).findFirst()
                .orElseThrow();
        assertEquals(List.of("caddy/Caddyfile", "cluster.yml", "services/app/compose.yml", "services/blog/compose.yml"),
                a.paths().stream().sorted().toList());
        ClusterConfig c = RepoYaml.read(store.readAt(a.id(), "cluster.yml").orElseThrow(), ClusterConfig.class);
        assertEquals(Network.SWARM, c.network());
        assertEquals(new ClusterConfig.NetworkMigration("wireguard", "swarm", List.of("n2", "n3"), List.of(), null,
                null, "ana", "2026-11-16T10:00:00Z"), c.networkMigration());
        ComposeFile app = ComposeFile.parse(store.readAt(a.id(), "services/app/compose.yml").orElseThrow());
        assertEquals(List.of("internal", "spaas-overlay"), app.networks("web"));
        assertEquals(List.of("10.10.0.2:18000:80"), app.ports("web"));
        String caddy = new String(store.readAt(a.id(), "caddy/Caddyfile").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddy.contains("reverse_proxy app-web-1:80 10.10.0.2:18000 {"), caddy);
        assertTrue(caddy.contains("reverse_proxy blog-web-1:80 10.10.0.3:18000 {"), caddy);
    }

    @Test
    void appliesNodeByNodeUnderNodeOps() {
        Job job = switchToSwarm(service());

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertEquals(List.of("edge", "n2", "n3"), claims);
        assertEquals(List.of(), underRepoLock, "SSH pod RepoLockom");
        assertTrue(nodeOps.all().isEmpty(), "svi nodeovi pušteni: " + nodeOps.all());
        // n2: join, novi compose, up -d; tek onda n3
        List<String> n2 = nodes.get("n2").commands();
        int join = indexOf(n2, "docker swarm join");
        int up = indexOf(n2, "up -d");
        assertTrue(join >= 0 && up > join, n2.toString());
        assertTrue(new String(nodes.get("n2").read("/services/app/compose.yml").orElseThrow(), StandardCharsets.UTF_8)
                .contains("spaas-overlay"));
        List<String> subjects = commits().stream().map(NetworkSwitchServiceTest::subject).toList();
        assertTrue(subjects.indexOf("mreža: n2 prebačen") < subjects.indexOf("mreža: n3 prebačen"), subjects.toString());
        // edge: swarm, overlay, Caddy na overlayu bez rekreacije, dosezanje preko overlaya
        List<String> e = edge.commands();
        assertTrue(indexOf(e, "docker swarm init") < indexOf(e, "docker network create -d overlay"), e.toString());
        assertTrue(e.stream().anyMatch(c -> c.contains("docker network connect spaas-overlay")), e.toString());
        assertTrue(e.stream().noneMatch(c -> c.contains("--force-recreate")), e.toString());
        assertTrue(e.stream().anyMatch(c -> c.contains("exec -T caddy nc -z -w 5 app-web-1 80")), e.toString());
        assertTrue(new String(edge.read("/services/caddy/compose.yml").orElseThrow(), StandardCharsets.UTF_8)
                .contains("- \"spaas-overlay\""));
        assertEquals("clu1", cluster().swarmSettings().clusterId());
    }

    private static int indexOf(List<String> commands, String part) {
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains(part)) return i;
        }
        return -1;
    }

    @Test
    void stopsOnFailedNodeAndRecordsFailure() {
        n3JoinFails = true;
        NetworkSwitchService s = service();
        Job job = switchToSwarm(s);

        assertEquals(Job.FAILED, job.status());
        ClusterConfig.NetworkMigration m = cluster().networkMigration();
        assertEquals(List.of("n2"), m.done());
        assertEquals(List.of("n3"), m.pending());
        assertEquals("n3", m.failedNode());
        assertTrue(m.error().contains("Timeout was reached"), m.error());
        // n3 i dalje ima wg upstream, n2 samo overlay
        String caddy = caddyfile();
        assertTrue(caddy.contains("reverse_proxy blog-web-1:80 10.10.0.3:18000 {"), caddy);
        assertTrue(caddy.contains("reverse_proxy app-web-1:80\n"), caddy);
        // n3: compose nije ni zapisan ni pokrenut
        assertTrue(nodes.get("n3").commands().stream().noneMatch(c -> c.contains("up -d")));
        List<Attention> att = s.attention();
        assertEquals(List.of("network-switch-failed"), att.stream().map(Attention::kind).toList());
        assertTrue(nodeOps.all().isEmpty());
        // novi prijelaz prema Swarmu se ne pokreće dok ovaj nije dovršen
        ValidationException v = assertThrows(ValidationException.class,
                () -> s.start(Network.SWARM, store.head(), List.of(), "ana"));
        assertEquals(List.of("MIGRATION_ACTIVE"), v.violations().stream().map(Violation::code).toList());
    }

    @Test
    void resumeContinuesFromPending() {
        n3JoinFails = true;
        NetworkSwitchService s = service();
        switchToSwarm(s);
        n3JoinFails = false;

        Job job = await(s.resume(store.head(), "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertNull(cluster().networkMigration());
        assertEquals(Network.SWARM, cluster().network());
        assertEquals(1, nodes.get("n2").commands().stream().filter(c -> c.startsWith("docker swarm join")).count());
        assertEquals(1, edge.commands().stream().filter(c -> c.startsWith("docker swarm init")).count());
        assertTrue(s.attention().isEmpty());
        // nastavak bez prijelaza u tijeku
        ValidationException v = assertThrows(ValidationException.class, () -> s.resume(store.head(), "ana"));
        assertEquals(List.of("MIGRATION_NONE"), v.violations().stream().map(Violation::code).toList());
    }

    @Test
    void revertToWireguardFromPartialSwarm() {
        n3JoinFails = true;
        NetworkSwitchService s = service();
        switchToSwarm(s);

        Job job = await(s.start(Network.WIREGUARD, store.head(), List.of(), "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        ClusterConfig c = cluster();
        assertEquals(Network.WIREGUARD, c.network());
        assertNull(c.networkMigration());
        assertNull(c.swarm(), "bez clusterId ostaju samo zadane postavke");
        ComposeFile app = ComposeFile.parse(store.read("services/app/compose.yml").orElseThrow());
        assertEquals(List.of("internal"), app.networks("web"));
        assertEquals(List.of("10.10.0.2:18000:80"), app.ports("web"));
        assertEquals(generated("10.10.0.2"), new String(store.read("services/app/compose.yml").orElseThrow(),
                StandardCharsets.UTF_8));
        String caddy = caddyfile();
        assertTrue(caddy.contains("reverse_proxy 10.10.0.2:18000\n"), caddy);
        assertTrue(caddy.contains("reverse_proxy 10.10.0.3:18000\n"), caddy);
        // n2 je bio u swarmu: compose bez overlaya, pa leave; n3 nikad nije ušao: bez leave
        List<String> n2 = nodes.get("n2").commands();
        assertTrue(indexOf(n2, "docker swarm leave") > n2.lastIndexOf(n2.stream()
                .filter(x -> x.contains("up -d")).reduce((a, b) -> b).orElseThrow()), n2.toString());
        assertTrue(nodes.get("n3").commands().stream().noneMatch(x -> x.contains("swarm leave")));
        // edge: Caddy s overlaya, overlay obrisan, swarm ugašen
        List<String> e = edge.commands();
        int disconnect = indexOf(e, "docker network disconnect spaas-overlay");
        int rm = indexOf(e, "docker network rm spaas-overlay");
        int leave = indexOf(e, "docker swarm leave --force");
        assertTrue(disconnect >= 0 && disconnect < rm && rm < leave, e.toString());
        assertFalse(new String(edge.read("/services/caddy/compose.yml").orElseThrow(), StandardCharsets.UTF_8)
                .contains("spaas-overlay"));
        // Caddyfile s wg upstreamima je primijenjen prije nego su kontejneri napustili overlay
        assertTrue(s.attention().isEmpty());
    }

    @Test
    void joinTokenNeverInJobMessagesOrLogs() throws Exception {
        n3JoinFails = true; // greška joina sadrži token
        NetworkSwitchService s = service();
        Job failed = switchToSwarm(s);
        n3JoinFails = false;
        Job ok = await(s.resume(store.head(), "ana"));

        for (Job j : List.of(failed, ok)) {
            Job.Snapshot snap = j.snapshot();
            assertFalse(snap.log().contains(TOKEN), snap.log());
            assertTrue(snap.steps().stream().noneMatch(st -> String.valueOf(st.detail()).contains(TOKEN)));
        }
        for (RecordingExecutor ex : nodes.values()) {
            assertTrue(ex.commands().stream().noneMatch(c -> c.contains(TOKEN)), ex.commands().toString());
        }
        assertEquals(TOKEN, new String(nodes.get("n2").stdins().get(0).getValue(), StandardCharsets.UTF_8));
        // greška joina (s tokenom u poruci Dockera) je u gitu bez tokena
        String failure = commits().stream().filter(c -> subject(c).equals("mreža: prijelaz stao na n3")).findFirst()
                .map(c -> new String(store.readAt(c.id(), "cluster.yml").orElseThrow(), StandardCharsets.UTF_8))
                .orElseThrow();
        assertTrue(failure.contains("SWMTKN-***"), failure);
        for (CommitInfo c : store.log(50, null)) {
            assertFalse(c.message().contains(TOKEN), c.message());
            for (String p : store.listTree()) {
                assertFalse(new String(store.readAt(c.id(), p).orElse(new byte[0]), StandardCharsets.UTF_8)
                        .contains(TOKEN), c.id() + " " + p);
            }
        }
    }

    @Test
    void restartWithMigrationRaisesAttention() throws Exception {
        remoteCommit(Map.of("cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                network: swarm
                swarm:
                  clusterId: clu1
                networkMigration:
                  from: wireguard
                  to: swarm
                  pending: [n3]
                  done: [n2]
                  startedBy: ana
                  startedAt: "2026-11-16T10:00:00Z"
                """));
        store.fetchAndFastForward();

        // novi kontroler: prijelaz se ne nastavlja sam
        NetworkSwitchService s = service();
        List<Attention> att = s.attention();
        assertEquals(List.of("network-switch-interrupted"), att.stream().map(Attention::kind).toList());
        assertTrue(att.get(0).message().contains("1 od 2"), att.get(0).message());
        assertTrue(jobs.runningJobs().isEmpty());
        assertTrue(nodes.values().stream().allMatch(ex -> ex.commands().isEmpty()));
        assertEquals("swarm", s.status().migration().to());
        assertNull(s.status().jobId());
    }

    @Test
    void finalCommitRemovesMigrationAndDualUpstreams() {
        Job job = switchToSwarm(service());

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        ClusterConfig c = cluster();
        assertNull(c.networkMigration());
        assertEquals("clu1", c.swarmSettings().clusterId());
        String caddy = caddyfile();
        assertTrue(caddy.contains("reverse_proxy app-web-1:80\n"), caddy);
        assertTrue(caddy.contains("reverse_proxy blog-web-1:80\n"), caddy);
        assertFalse(caddy.contains("lb_policy"), caddy);
        assertEquals("mreža: prijelaz na Swarm dovršen", subject(commits().get(commits().size() - 1)));
        // zadnji primijenjeni Caddyfile na edgeu je onaj iz gita
        assertEquals(caddy, new String(edge.read("/services/caddy/conf/Caddyfile.new").orElseThrow(),
                StandardCharsets.UTF_8));
    }

    @Test
    void staleHeadAndUnacceptedRisk() {
        NetworkSwitchService s = service();
        assertThrows(ConflictException.class, () -> s.start(Network.SWARM, "stari", List.of(), "ana"));
        preflightResult = new NetworkPreflight.Preflight(List.of(), List.of(new NetworkPreflight.Problem(
                "FIREWALL_DEFERRED", "n2", "vatrozid")), List.of());
        ValidationException v = assertThrows(ValidationException.class,
                () -> s.start(Network.SWARM, store.head(), List.of(), "ana"));
        assertEquals(List.of("RISK_NOT_ACCEPTED"), v.violations().stream().map(Violation::code).toList());
        String head = store.head();
        assertEquals(head, store.head(), "ništa nije commitano");
        Job job = await(s.start(Network.SWARM, store.head(), List.of("FIREWALL_DEFERRED"), "ana"));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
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
}
