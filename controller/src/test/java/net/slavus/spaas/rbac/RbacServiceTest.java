package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RbacServiceTest {

    static final String RBAC = """
            roles:
            - id: deployer
              name: Samo primjena
              perms: [svc.view, svc.deploy]
            assignments:
            - {user: ana, role: admin, scope: cluster}
            - {user: ivo, role: dev, scope: "service:web"}
            - {user: ivo, role: viewer, scope: cluster}
            - {user: mara, role: deployer, scope: "label:tim=web"}
            """;

    @TempDir
    Path tmp;
    String remoteUrl;
    JGitStore git;
    AuthFlags flags;
    final List<RbacChanged> events = new ArrayList<>();
    RbacService service;
    int clones;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        remoteCommit(Map.of("cluster.yml", "name: test\n", RepoPaths.rbacYml(), RBAC));
        git = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        flags = new AuthFlags(TestDb.create(tmp.resolve("t.db")));
        service = new RbacService(git, flags, events::add);
    }

    @Test
    void addAssignmentGuardRunsOnCurrentConfigAndBlocksCommit() {
        String head = git.head();
        Assignment a = new Assignment("luka", "viewer", new Scope.Service("web"));
        java.util.List<RbacConfig> seen = new java.util.ArrayList<>();
        assertThrows(IllegalStateException.class, () -> service.addAssignment(a, cur -> {
            seen.add(cur);
            throw new IllegalStateException("nema više prava");
        }, "ana", "rbac: luka"));
        assertEquals(head, git.head(), "guard odbija: nema commita");
        assertTrue(events.isEmpty());
        assertEquals(1, seen.size());
        assertTrue(seen.get(0).assignments().stream().anyMatch(x -> x.user().equals("ivo")), "trenutni rbac.yml");
        assertThrows(IllegalStateException.class, () -> service.removeAssignment(
                new Assignment("ivo", "dev", new Scope.Service("web")), cur -> {
                    throw new IllegalStateException("ne");
                }, "ana", "rbac: ivo"));
        assertEquals(head, git.head());

        String commit = service.addAssignment(a, cur -> {}, "ana", "rbac: luka");
        assertEquals(commit, git.head());
        assertTrue(service.current().assignments().contains(a));
    }

    @Test
    void saveCommitsWithGuiSourceAndFiresEvent() throws Exception {
        RbacConfig cur = service.current();
        List<Assignment> next = new ArrayList<>(cur.assignments());
        next.add(new Assignment("luka", "viewer", Scope.CLUSTER));
        String head = git.head();

        String commit = service.save(new RbacConfig(cur.roles(), next, cur.ldap()), head, "ana", "rbac: luka");

        assertNotEquals(head, commit);
        assertEquals(commit, git.head());
        CommitInfo c = git.log(1, null).get(0);
        assertEquals(CommitSource.GUI, c.source());
        assertEquals("ana", c.author());
        assertTrue(c.message().startsWith("rbac: luka"), c.message());
        assertEquals(List.of(RepoPaths.rbacYml()), c.paths());
        assertEquals(List.of(new RbacChanged(commit)), events);
        assertTrue(service.current().assignments().contains(new Assignment("luka", "viewer", Scope.CLUSTER)));
        assertTrue(flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isPresent());
        // pushano na remote
        assertEquals(commit, remoteHead());
    }

    @Test
    void unchangedSaveMakesNoCommitAndNoEvent() {
        String head = git.head();
        assertEquals(head, service.save(service.current(), head, "ana", "rbac: ništa"));
        assertEquals(head, git.head());
        assertTrue(events.isEmpty());
    }

    @Test
    void staleHeadConflict() throws Exception {
        String loaded = git.head();
        String remote = remoteCommit(Map.of("cluster.yml", "name: drugi\n"));

        ConflictException e = assertThrows(ConflictException.class,
                () -> service.save(RbacConfig.empty(), loaded, "ana", "rbac: staro"));
        assertEquals(remote, e.currentHead());
        assertEquals(remote, git.head());
        assertTrue(events.isEmpty());
        assertEquals(4, service.current().assignments().size());
    }

    @Test
    void invalidConfigRejectedBeforeCommit() {
        String head = git.head();
        RbacConfig cur = service.current();
        // nepostojeća uloga i breakglass u bilo kojem obliku slova
        assertThrows(ValidationException.class, () -> service.save(new RbacConfig(cur.roles(),
                List.of(new Assignment("ana", "nema-je", Scope.CLUSTER)), cur.ldap()), head, "ana", "x"));
        assertThrows(ValidationException.class, () -> service.save(new RbacConfig(cur.roles(),
                List.of(new Assignment("BreakGlass", "viewer", Scope.CLUSTER)), cur.ldap()), head, "ana", "x"));
        assertEquals(head, git.head());
        assertTrue(events.isEmpty());
    }

    @Test
    void assignmentsReplaceOnlyThatUser() {
        String commit = service.replaceAssignments("ivo", List.of(new Assignment("ivo", "owner",
                new Scope.Service("api"))), "ana");

        List<Assignment> after = service.current().assignments();
        assertEquals(Set.of(new Assignment("ana", "admin", Scope.CLUSTER),
                new Assignment("ivo", "owner", new Scope.Service("api")),
                new Assignment("mara", "deployer", new Scope.Label("tim", "web"))), Set.copyOf(after));
        assertEquals(List.of(new RbacChanged(commit)), events);
        CommitInfo c = git.log(1, null).get(0);
        assertEquals(CommitSource.GUI, c.source());
        assertEquals("ana", c.author());
        // uloge i ostale dodjele ostaju; jedan commit
        assertTrue(service.current().role("deployer").isPresent());
        assertEquals(1, git.log(10, null).stream().filter(i -> i.paths().contains(RepoPaths.rbacYml()))
                .filter(i -> i.source() == CommitSource.GUI).count());

        // brisanje korisnika uklanja njegove izravne dodjele
        service.removeUser("mara", "ana");
        assertTrue(service.current().assignments().stream().noneMatch(a -> a.user().equals("mara")));
        // korisnik bez dodjela: nema commita
        String head = git.head();
        assertEquals(Optional.empty(), service.removeUser("nitko", "ana"));
        assertEquals(head, git.head());
    }

    @Test
    void rolesSaveCannotTouchAdmin() {
        RbacConfig cur = service.current();
        List<Role> roles = new ArrayList<>(cur.roles());
        roles.add(new Role(Role.ADMIN, "Lažni admin", Set.of(Perm.SVC_VIEW), false, false));
        roles.removeIf(r -> r.id().equals("deployer"));
        roles.add(new Role("deployer", "Primjena", Set.of(Perm.SVC_VIEW, Perm.SVC_DEPLOY, Perm.SVC_LOGS), false,
                false));

        service.saveRoles(roles, git.head(), "ana");

        RbacConfig after = service.current();
        assertEquals(java.util.EnumSet.allOf(Perm.class), after.role(Role.ADMIN).orElseThrow().perms());
        assertEquals(Set.of(Perm.SVC_VIEW, Perm.SVC_DEPLOY, Perm.SVC_LOGS), after.role("deployer").orElseThrow()
                .perms());
        assertTrue(after.roles().stream().noneMatch(r -> r.id().equals(Role.ADMIN)));
        String yaml = new String(git.read(RepoPaths.rbacYml()).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(!yaml.contains("Lažni admin"), yaml);
        // dodjele su netaknute
        assertEquals(4, after.assignments().size());
    }

    @Test
    void removingUsedRoleRejected() {
        String head = git.head();
        List<Role> roles = new ArrayList<>(service.current().roles());
        roles.removeIf(r -> r.id().equals("deployer"));
        assertThrows(ValidationException.class, () -> service.saveRoles(roles, head, "ana"));
        assertEquals(head, git.head());
    }

    private String remoteHead() throws Exception {
        try (Git g = Git.open(tmp.resolve("remote.git").toFile())) {
            return g.getRepository().resolve("refs/heads/main").name();
        }
    }

    private String remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("other-" + (++clones));
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent());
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
