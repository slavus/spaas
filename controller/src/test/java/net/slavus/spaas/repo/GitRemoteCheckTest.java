package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitRemoteCheckTest {

    @TempDir Path tmp;

    @AfterEach
    void resetLimit() {
        GitRemoteCheck.fetchMaxBytes = GitRemoteCheck.FETCH_MAX_BYTES;
    }

    /**
     * Kopija trenutnog repoa (velika povijest) prolazi provjeru i uz malo ograničenje: radna kopija je alternates
     * privremenog repoa, pa se postojeći objekti ne prenose ponovno.
     */
    @Test
    void copyOfCurrentRepoDoesNotRefetchHistory() throws Exception {
        Path origin = tmp.resolve("origin.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(origin.toFile()).call().close();
        JGitStore store = new JGitStore(tmp.resolve("work"), origin.toUri().toString(), null);
        byte[] big = new byte[400_000];
        new Random(1).nextBytes(big);
        store.commit(Map.of("velika.bin", big), Set.of(), "velika", "t");
        String head = store.commit(Map.of("mala.txt", "x".getBytes()), Set.of(), "mala", "t");

        Path copy = tmp.resolve("kopija.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(copy.toFile()).call().close();
        try (Git g = Git.open(tmp.resolve("work").toFile())) {
            g.push().setRemote(copy.toUri().toString()).add(head + ":refs/heads/main").call();
        }
        GitRemoteCheck.fetchMaxBytes = 100_000;
        var r = GitRemoteCheck.inspect(tmp.resolve("work"), copy.toUri().toString(), null, null, null, head, true);
        assertTrue(r.reachable(), String.valueOf(r.error()));
        assertTrue(r.containsHead());
    }
}
