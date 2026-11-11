package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RbacBootstrapTest {

    @TempDir
    Path tmp;
    String remoteUrl;
    JGitStore git;
    AuthFlags flags;
    UserStore users;
    Audit audit;
    final List<RbacChanged> events = new ArrayList<>();
    RbacBootstrap bootstrap;

    void setUp(Map<String, String> files) throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        remoteCommit(files);
        git = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        DataSource ds = TestDb.create(tmp.resolve("t.db"));
        flags = new AuthFlags(ds);
        users = new UserStore(ds);
        audit = TestAudit.of(ds);
        RbacService service = new RbacService(git, flags, events::add);
        bootstrap = new RbacBootstrap(users, flags, service, audit);
    }

    @Test
    void bootstrapCommitsAdminsForExistingUsers() throws Exception {
        setUp(Map.of("cluster.yml", "name: test\n"));
        users.create("admin", "lozinka-dugacka-1".toCharArray());
        users.create("ivo", "lozinka-dugacka-2".toCharArray());
        users.create("breakglass", "lozinka-dugacka-3".toCharArray());
        String before = git.head();

        assertEquals(RbacBootstrap.Outcome.WRITTEN, bootstrap.bootstrap());

        RbacConfig cfg = RbacYaml.parse(git.read(RepoPaths.rbacYml()).orElseThrow());
        assertEquals(Set.of(new Assignment("admin", Role.ADMIN, Scope.CLUSTER),
                new Assignment("ivo", Role.ADMIN, Scope.CLUSTER)), Set.copyOf(cfg.assignments()));
        CommitInfo c = git.log(1, null).get(0);
        assertEquals(CommitSource.JOB, c.source());
        assertEquals(RbacBootstrap.MESSAGE, c.message());
        assertEquals(List.of(RepoPaths.rbacYml()), c.paths());
        assertTrue(!before.equals(git.head()));
        assertTrue(flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isPresent());
        assertEquals(List.of(new RbacChanged(git.head())), events);
        assertEquals(1, audit.query(null, RbacBootstrap.AUDIT_ACTION, null, null, 10).entries().size());

        // drugi put: datoteka postoji, ništa se ne commita
        assertEquals(RbacBootstrap.Outcome.EXISTS, bootstrap.bootstrap());
        assertEquals(c.id(), git.head());
    }

    @Test
    void bootstrapSkipsWhenFileExists() throws Exception {
        setUp(Map.of("cluster.yml", "name: test\n", RepoPaths.rbacYml(),
                "assignments:\n- {user: ana, role: viewer, scope: cluster}\n"));
        users.create("ivo", "lozinka-dugacka-2".toCharArray());
        String head = git.head();

        assertEquals(RbacBootstrap.Outcome.EXISTS, bootstrap.bootstrap());

        assertEquals(head, git.head());
        assertTrue(events.isEmpty());
        // datoteka je viđena: njezin kasniji nestanak je neispravan rbac.yml, ne nova instalacija
        assertTrue(flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isPresent());
    }

    @Test
    void bootstrapDoesNotRecreateRemovedFile() throws Exception {
        setUp(Map.of("cluster.yml", "name: test\n"));
        users.create("ivo", "lozinka-dugacka-2".toCharArray());
        flags.set(AuthFlags.RBAC_BOOTSTRAPPED, "stari");
        String head = git.head();

        // rbac.yml je postojao pa nestao (ručni push): ne vraća se s adminima za sve lokalne korisnike
        assertEquals(RbacBootstrap.Outcome.MISSING, bootstrap.bootstrap());

        assertEquals(head, git.head());
        assertFalse(git.read(RepoPaths.rbacYml()).isPresent());
        assertTrue(events.isEmpty());
    }

    private void remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("seed").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }
}
