package net.slavus.spaas.api;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import net.slavus.spaas.secrets.AgeKeys;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.URIish;

/**
 * Priprema bare repo kao remote (cluster.yml, nodes/edge.yml, primatelji), svjež state dir (radna kopija) i
 * age ključ za svako pokretanje testa.
 */
public class ApiTestResource implements QuarkusTestResourceLifecycleManager {

    private static final Path ROOT = Path.of("target", "api-test").toAbsolutePath();

    @Override
    public Map<String, String> start() {
        try {
            delete(ROOT);
            forgetRbacBootstrap();
            Path bare = ROOT.resolve("remote.git");
            Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
            AgeKeys.KeyPair age = AgeKeys.generate();
            Path keys = ROOT.resolve("keys");
            AgeKeys.save(keys.resolve("age.key"), age.identity());
            seed(bare, age.recipient());
            return Map.of(
                    "spaas.repo-url", bare.toUri().toString(),
                    "spaas.state-dir", ROOT.resolve("state").toString(),
                    "spaas.keys-dir", keys.toString(),
                    // promjena git remotea (ClusterSettingsResourceTest) ne smije zaustaviti testnu aplikaciju
                    "spaas.exit-on-remote-change", "false");
        } catch (Exception e) {
            throw new IllegalStateException("Priprema testnog repoa nije uspjela", e);
        }
    }

    /**
     * Novi repo nema {@code rbac.yml}: zajednička testna baza (ostaje između pokretanja) ne smije pamtiti da je
     * {@code rbac.yml} nekad postojao, inače {@code RbacBootstrap} pri pokretanju ne bi zapisao početni (s ulogom
     * {@code admin} za korisnika {@code admin}), nego bi nestala datoteka značila neispravan rbac.yml.
     */
    private static void forgetRbacBootstrap() {
        Path db = Path.of("target", "test-spaas.db");
        if (!Files.exists(db)) return;
        org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + db);
        try (var c = ds.getConnection(); var ps = c.prepareStatement("DELETE FROM auth_flag WHERE name = ?")) {
            ps.setString(1, net.slavus.spaas.auth.AuthFlags.RBAC_BOOTSTRAPPED);
            ps.executeUpdate();
        } catch (java.sql.SQLException e) {
            // baza bez tablice auth_flag (prije migracije): nema što zaboraviti
        }
    }

    private static void seed(Path bare, String recipient) throws Exception {
        Path dir = ROOT.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new URIish(bare.toUri().toString())).call();
            write(dir, "cluster.yml", """
                    name: test
                    baseDomain: test.local
                    acmeEmail: admin@test.local
                    tlsMode: internal
                    edgeNode: edge
                    allowServicesOnEdge: true
                    """);
            write(dir, "nodes/edge.yml", """
                    name: edge
                    address: 127.0.0.1
                    hostKey: SHA256:x
                    """);
            write(dir, "cluster/recipients.txt", "# primatelji\n\n" + recipient + "\n");
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("seed").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    private static void write(Path dir, String file, String content) throws IOException {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private static void delete(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    @Override
    public void stop() {}
}
