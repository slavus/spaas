package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.SyncResult;
import org.junit.jupiter.api.Test;

class ConfiguredHostsTest {

    /** HEAD i Caddyfile po commitu; broji čitanja. */
    static final class FakeGit implements GitStore {
        String head;
        final Map<String, String> caddyfileAt = new HashMap<>();
        int reads;

        @Override
        public String head() {
            return head;
        }

        @Override
        public Optional<byte[]> readAt(String commit, String path) {
            reads++;
            return RepoPaths.caddyfile().equals(path)
                    ? Optional.ofNullable(caddyfileAt.get(commit)).map(s -> s.getBytes(StandardCharsets.UTF_8))
                    : Optional.empty();
        }

        @Override
        public Optional<byte[]> read(String path) {
            return readAt(head, path);
        }

        @Override
        public List<String> list(String dir) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> listTree() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String commit(Map<String, byte[]> writes, Set<String> deletes, String message, String author) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void push() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SyncResult fetchAndFastForward() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SyncResult resetToRemote() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> drainRemoteChanges() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void resetHard(String commit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<CommitInfo> log(int limit, String pathPrefix) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String diff(String commit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> changedPaths(String commit) {
            throw new UnsupportedOperationException();
        }
    }

    static final String CADDYFILE = """
            {
            \tadmin localhost:2019
            \tmetrics {
            \t\tper_host
            \t}
            }

            shop.example.com, www.shop.example.com {
            \treverse_proxy shop-web-1:8080
            }

            *.wild.example.com {
            \trespond "x"
            }

            # --- ručno ---
            Blog.Example.com:443 {
            \trespond "blog"
            }
            """;

    @Test
    void domainsFromCaddyfileAtHead() {
        FakeGit git = new FakeGit();
        git.head = "c1";
        git.caddyfileAt.put("c1", CADDYFILE);
        ConfiguredHosts hosts = new ConfiguredHosts(git);
        assertEquals(Set.of("shop.example.com", "www.shop.example.com", "blog.example.com"), hosts.domains());
        assertTrue(hosts.test("SHOP.example.com:443"));
        assertFalse(hosts.test("scanner.evil"));
        assertFalse(hosts.test("a.wild.example.com"), "wildcard se ne širi (poddomene su _other)");
        assertFalse(hosts.test("_other"));
    }

    @Test
    void recomputedOnlyWhenHeadChanges() {
        FakeGit git = new FakeGit();
        git.head = "c1";
        git.caddyfileAt.put("c1", CADDYFILE);
        ConfiguredHosts hosts = new ConfiguredHosts(git);
        hosts.domains();
        hosts.test("a");
        hosts.test("b");
        assertEquals(1, git.reads);
        git.head = "c2";
        git.caddyfileAt.put("c2", "new.example.com {\n\trespond \"x\"\n}\n");
        assertEquals(Set.of("new.example.com"), hosts.domains());
        assertEquals(2, git.reads);
    }

    @Test
    void invalidCaddyfileKeepsLastKnownAndEmptyRepoIsEmpty() {
        FakeGit git = new FakeGit();
        ConfiguredHosts hosts = new ConfiguredHosts(git);
        assertEquals(Set.of(), hosts.domains(), "bez commita");
        git.head = "c1";
        git.caddyfileAt.put("c1", CADDYFILE);
        assertEquals(3, hosts.domains().size());
        git.head = "c2";
        git.caddyfileAt.put("c2", "shop.example.com {\n\trespond \"x\"\n");
        assertEquals(3, hosts.domains().size(), "neispravan Caddyfile: zadnji poznati skup");
    }
}
