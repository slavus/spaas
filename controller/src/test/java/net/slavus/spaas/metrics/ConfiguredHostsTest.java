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
        /** Datoteke ispod caddy/conf/ (putanja → sadržaj), iste u svakom commitu. */
        final Map<String, String> conf = new java.util.TreeMap<>();
        int reads;

        @Override
        public String head() {
            return head;
        }

        @Override
        public Optional<byte[]> readAt(String commit, String path) {
            if (conf.containsKey(path)) {
                return Optional.of(conf.get(path).getBytes(StandardCharsets.UTF_8));
            }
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

        /** Djeca direktorija iz putanja conf (isto u svakom commitu). */
        @Override
        public List<String> listAt(String commit, String dir) {
            String prefix = dir + "/";
            return conf.keySet().stream().filter(p -> p.startsWith(prefix))
                    .map(p -> p.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        }

        @Override
        public List<String> listTree() {
            List<String> out = new java.util.ArrayList<>(conf.keySet());
            out.add(RepoPaths.caddyfile());
            java.util.Collections.sort(out);
            return out;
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
        assertEquals(Set.of("shop.example.com", "www.shop.example.com", "*.wild.example.com", "blog.example.com"),
                hosts.domains());
        assertTrue(hosts.test("SHOP.example.com:443"));
        assertFalse(hosts.test("scanner.evil"));
        assertTrue(hosts.test("a.wild.example.com"), "domena ispod wildcard stranice broji se kao ona sama");
        assertFalse(hosts.test("a.b.wild.example.com"), "wildcard pokriva točno jednu oznaku, kao Caddy");
        assertFalse(hosts.test("wild.example.com"));
        assertFalse(hosts.test("_other"));
    }

    /** Uvezene datoteke iz caddy/conf/ daju domene; ulomak koji nije Caddyfile se preskače. */
    @Test
    void confImportsAndNonDomainSitesIgnored() {
        FakeGit git = new FakeGit();
        git.head = "c1";
        git.caddyfileAt.put("c1", "import conf/*.caddy\n\nlocalhost, :8080, 10.0.0.1 {\n\trespond \"x\"\n}\n\n"
                + "http://Api.Example.com:8443/v1 {\n\trespond \"x\"\n}\n");
        git.conf.put("caddy/conf/sites.caddy", "*.apps.example.com, app.example.org {\n\trespond \"x\"\n}\n");
        git.conf.put("caddy/conf/broken.caddy", "reverse_proxy x:80 {\n");
        ConfiguredHosts hosts = new ConfiguredHosts(git);
        assertEquals(Set.of("api.example.com", "*.apps.example.com", "app.example.org"), hosts.domains());
        assertTrue(hosts.test("crm.apps.example.com"));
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
        assertEquals(4, hosts.domains().size());
        git.head = "c2";
        git.caddyfileAt.put("c2", "shop.example.com {\n\trespond \"x\"\n");
        assertEquals(4, hosts.domains().size(), "neispravan Caddyfile: zadnji poznati skup");
    }

    @Test
    void domainsFromExternalSites() {
        FakeGit git = new FakeGit();
        git.head = "c1";
        git.conf.put("caddy/external/sites.caddy", "shop.example.com {\n\treverse_proxy shop-web-1:80\n}\n");
        assertEquals(java.util.Set.of("shop.example.com"), new ConfiguredHosts(git).domains());
    }
}
