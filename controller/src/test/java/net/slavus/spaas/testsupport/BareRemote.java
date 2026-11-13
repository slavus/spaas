package net.slavus.spaas.testsupport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.URIish;

/** Bare git repo kao remote u testu i commitovi „izvana“ (kao da je netko drugi pushao). */
public final class BareRemote {

    private final Path tmp;
    private final String url;
    private final AtomicInteger clones = new AtomicInteger();

    public BareRemote(Path tmp) throws Exception {
        this.tmp = tmp;
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        this.url = bare.toUri().toString();
    }

    public String url() {
        return url;
    }

    /** Commit s datotekama {@code files} na vrh {@code main} remotea; vraća id commita. */
    public String push(Map<String, byte[]> files, String message) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new URIish(url)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            String id = g.commit().setMessage(message).setAuthor(r).setCommitter(r).call().name();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return id;
        }
    }

    /** Commit na remoteu {@code main} (bez dohvata u radnu kopiju kontrolera). */
    public String head() throws Exception {
        try (Git g = Git.open(tmp.resolve("remote.git").toFile())) {
            var id = g.getRepository().resolve("refs/heads/main");
            return id == null ? null : id.name();
        }
    }
}
