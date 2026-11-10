package net.slavus.spaas.upgrade;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.secrets.AgeKeys;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.URIish;

/** Testni repo za paket upgrade: bare remote s klasterom, nodeom edge i zadanim datotekama, plus radna kopija. */
final class UpgradeTestRepo {

    static final String CLUSTER = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            allowServicesOnEdge: true
            """;
    static final String NODE = """
            name: edge
            address: 127.0.0.1
            hostKey: SHA256:x
            """;

    final AgeKeys.KeyPair age = AgeKeys.generate();
    final String remoteUrl;
    final JGitStore store;
    private final Path tmp;
    private int clones;

    UpgradeTestRepo(Path tmp, Map<String, String> files) throws Exception {
        this.tmp = tmp;
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new URIish(remoteUrl)).call();
            write(dir, "cluster/recipients.txt", age.recipient() + "\n");
            write(dir, "nodes/edge.yml", NODE);
            if (!files.containsKey("cluster.yml")) write(dir, "cluster.yml", CLUSTER);
            for (var e : files.entrySet()) write(dir, e.getKey(), e.getValue());
            g.add().addFilepattern(".").call();
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("seed").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
    }

    JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones++), remoteUrl, null);
    }

    private static void write(Path dir, String path, String content) throws Exception {
        Path f = dir.resolve(path);
        Files.createDirectories(f.getParent() == null ? dir : f.getParent());
        Files.writeString(f, content, StandardCharsets.UTF_8);
    }
}
