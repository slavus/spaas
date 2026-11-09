package net.slavus.spaas.provision;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;

/**
 * Klaster za testove Taska 8: edge (preuzeti, bez {@code origin} i bez distribucije u repou), {@code n1} (Ubuntu,
 * profil tools) i {@code n2} (Rocky, profil db), oba iz čarobnjaka; svaki node ima WG javni ključ u gitu. Skripte
 * {@code bootstrap/<n>.sh} commita {@link #commitScripts}. Izvršitelji nisu strogi (naredba bez pravila vraća 0).
 */
final class NodesFixture {

    static final String KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBW5I581370J6j72P9Xbkt4E/wyCszJjPehbJYEye2hT spaas-control";
    static final String EDGE_PUB = "E".repeat(43) + "=";
    static final String N1_PUB = "A".repeat(43) + "=";
    static final String N2_PUB = "B".repeat(43) + "=";

    final JGitStore store;
    final DataSource ds;
    final Audit audit;
    final JobService jobs;
    final NodeOps ops = new NodeOps();
    final Map<String, RecordingExecutor> nodes = new ConcurrentHashMap<>();
    /** Nodeovi na koje se ne može spojiti (forNode baca, kao SSH bez veze). */
    final Set<String> unreachable = ConcurrentHashMap.newKeySet();
    final NodeExecutors executors = this::executor;

    NodesFixture(Path tmp) throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        Map<String, String> files = new LinkedHashMap<>();
        files.put("cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: admin@test.local\n"
                + "tlsMode: internal\nedgeNode: edge\n");
        files.put("nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:e\nwgIp: 10.10.0.1\n");
        files.put("nodes/n1.yml", "name: n1\naddress: 203.0.113.2\nhostKey: SHA256:a\nwgIp: 10.10.0.2\n"
                + "origin: spaas\nprofiles: [tools]\nos: {id: ubuntu, version: \"24.04\", family: debian}\n");
        files.put("nodes/n2.yml", "name: n2\naddress: 203.0.113.3\nhostKey: SHA256:b\nwgIp: 10.10.0.3\n"
                + "origin: spaas\nprofiles: [db]\nos: {id: rocky, version: \"9.4\", family: rhel}\n");
        files.put("wireguard/peers/edge.pub", EDGE_PUB + "\n");
        files.put("wireguard/peers/n1.pub", N1_PUB + "\n");
        files.put("wireguard/peers/n2.pub", N2_PUB + "\n");
        for (var e : files.entrySet()) {
            Path f = dir.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
        }
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("seed").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.fetchAndFastForward();
        ds = TestDb.create(tmp.resolve("state.db"));
        audit = TestAudit.of(ds);
        jobs = new JobService(audit);
        for (String n : List.of("edge", "n1", "n2")) nodes.put(n, new RecordingExecutor());
    }

    private NodeExecutor executor(String name) {
        if (unreachable.contains(name)) throw new IllegalStateException("Povezivanje na " + name + " nije uspjelo");
        RecordingExecutor ex = nodes.get(name);
        if (ex == null) throw new IllegalStateException("nepoznat node " + name);
        return ex;
    }

    RecordingExecutor node(String name) {
        return nodes.get(name);
    }

    /** Datoteke u repou jednim commitom. */
    void commit(Map<String, String> files) {
        RepoLock.run(() -> {
            Map<String, byte[]> writes = new LinkedHashMap<>();
            files.forEach((k, v) -> writes.put(k, v.getBytes(StandardCharsets.UTF_8)));
            CommitPush.run(store, store.head(), writes, Set.of(), "test", "test");
        });
    }

    /** {@code bootstrap/<n>.sh} iz trenutnog repoa (ključ kontrolera i ključevi klastera). */
    void commitScripts(String... names) {
        RepoLock.run(() -> {
            ClusterState state = ClusterState.load(store);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            List<String> keys = ClusterKeys.authorizedKeys(store, KEY);
            for (String n : names) {
                NodeConfig node = state.nodes().get(n);
                writes.put("bootstrap/" + n + ".sh", BootstrapRenderer.forNode(state, node, Distro.family(node), keys,
                        true).getBytes(StandardCharsets.UTF_8));
            }
            CommitPush.run(store, store.head(), writes, Set.of(), "skripte", "test");
        });
    }

    String repo(String path) {
        return store.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    int commits() {
        return store.log(1000, null).size();
    }

    static String sha256(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Job await(JobService jobs, String id) {
        Job job = jobs.get(id).orElseThrow();
        if (!job.await(java.time.Duration.ofSeconds(30))) throw new AssertionError("posao nije završio");
        return job;
    }

    static ExecResult ok(String out) {
        return new ExecResult(0, out, "");
    }

    static ExecResult exit(int code, String out) {
        return new ExecResult(code, out, "");
    }
}
