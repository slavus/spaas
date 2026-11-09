package net.slavus.spaas.dev;

import io.quarkus.arc.profile.IfBuildProfile;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.secrets.AgeKeys;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Samo za {@code quarkus:dev}: ako ne postoji, stvara lokalni bare repo na {@code spaas.repo-url} s
 * {@code cluster.yml}, jednim nodeom i primateljem, te age ključ u {@code spaas.keys-dir} (uz SSH ključ kontrolera
 * ako ga nema). Radna kopija se tada
 * briše da se klonira iz novog remotea. GitStore klonira lijeno, pa ovo stigne prije prve upotrebe.
 */
@IfBuildProfile("dev")
@ApplicationScoped
public class DevRemote {

    private static final Logger LOG = Logger.getLogger(DevRemote.class);

    @ConfigProperty(name = "spaas.repo-url")
    String repoUrl;

    @ConfigProperty(name = "spaas.state-dir")
    String stateDir;

    @ConfigProperty(name = "spaas.keys-dir")
    String keysDir;

    void onStart(@Observes StartupEvent ev) throws Exception {
        Path bare = Path.of(repoUrl).toAbsolutePath();
        Path ageKey = Path.of(keysDir, "age.key");
        Path sshKey = Path.of(keysDir, "id_ed25519");
        if (!Files.exists(sshKey)) {
            // ključ spaas-control: čarobnjak za novi node ga stavlja u skriptu pripreme
            Files.createDirectories(sshKey.getParent());
            SshKeys.save(sshKey, SshKeys.generateEd25519());
        }
        if (Files.isDirectory(bare) && Files.exists(ageKey)) {
            return;
        }
        delete(bare);
        delete(Path.of(stateDir, "repo"));
        Files.createDirectories(bare.getParent());
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        AgeKeys.KeyPair age = AgeKeys.generate();
        AgeKeys.save(ageKey, age.identity());
        seed(bare, age.recipient());
        LOG.infof("Dev remote stvoren: %s", bare);
    }

    private static void seed(Path bare, String recipient) throws Exception {
        Path dir = bare.resolveSibling("seed");
        delete(dir);
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new URIish(bare.toUri().toString())).call();
            write(dir, "cluster.yml", """
                    name: dev
                    baseDomain: dev.local
                    acmeEmail: admin@dev.local
                    tlsMode: internal
                    edgeNode: edge
                    allowServicesOnEdge: true
                    """);
            write(dir, "nodes/edge.yml", """
                    name: edge
                    address: 127.0.0.1
                    hostKey: SHA256:dev
                    """);
            write(dir, "cluster/recipients.txt", "# primatelji\n\n" + recipient + "\n");
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("dev", "dev@spaas.local");
            g.commit().setMessage("klaster: početna konfiguracija (dev)").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        delete(dir);
    }

    private static void write(Path dir, String file, String content) throws IOException {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private static void delete(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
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
}
