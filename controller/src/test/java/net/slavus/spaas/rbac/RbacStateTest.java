package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RbacStateTest {

    /** Repo u memoriji: datoteke HEAD-a, svaki {@link #put} je novi commit. */
    static final class MemGit implements GitStore {
        final Map<String, byte[]> files = new HashMap<>();
        /** Datoteke po commitu ({@code c<n>}), za {@link #readAt} i {@link #listAt}. */
        final Map<String, Map<String, byte[]>> history = new HashMap<>();
        int commits;
        /** Poziva se pri svakom čitanju popisa HEAD-a (drugi tok commita usred čitanja). */
        Runnable onList = () -> {};

        void put(String path, String content) {
            if (content == null) {
                files.remove(path);
            } else {
                files.put(path, content.getBytes(StandardCharsets.UTF_8));
            }
            commits++;
            history.put(head(), new HashMap<>(files));
        }

        @Override
        public String head() {
            return commits == 0 ? null : "c" + commits;
        }

        @Override
        public Optional<byte[]> read(String path) {
            return Optional.ofNullable(files.get(path));
        }

        /** Toliko sljedećih {@link #readAt} baca (prolazna greška repoa). */
        int failReads;

        @Override
        public Optional<byte[]> readAt(String commit, String path) {
            if (failReads > 0) {
                failReads--;
                throw new IllegalStateException("repo trenutno nečitljiv");
            }
            Map<String, byte[]> at = history.get(commit);
            return at == null ? read(path) : Optional.ofNullable(at.get(path));
        }

        @Override
        public List<String> list(String dir) {
            onList.run();
            return names(files, dir);
        }

        @Override
        public List<String> listAt(String commit, String dir) {
            Map<String, byte[]> at = history.get(commit);
            if (at == null) throw new IllegalArgumentException("nema commita " + commit);
            return names(at, dir);
        }

        private static List<String> names(Map<String, byte[]> files, String dir) {
            List<String> out = new ArrayList<>();
            for (String p : files.keySet()) {
                if (p.startsWith(dir + "/")) {
                    out.add(p.substring(dir.length() + 1).split("/")[0]);
                }
            }
            return out;
        }

        @Override
        public List<String> listTree() {
            return files.keySet().stream().sorted().toList();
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
            return List.of();
        }

        @Override
        public void resetHard(String commit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<CommitInfo> log(int limit, String pathPrefix) {
            return List.of();
        }

        @Override
        public String diff(String commit) {
            return "";
        }

        @Override
        public List<String> changedPaths(String commit) {
            return List.of();
        }
    }

    private static final String RBAC = "assignments:\n- {user: ana, role: admin, scope: cluster}\n";

    @TempDir
    Path tmp;

    MemGit git;
    AuthFlags flags;
    RbacState state;

    @BeforeEach
    void setUp() {
        git = new MemGit();
        git.put("cluster.yml", "name: x\n");
        flags = new AuthFlags(TestDb.create(tmp.resolve("rbac.db")));
        state = new RbacState() {
            @Override
            GitStore gitStore() {
                return RbacStateTest.this.git;
            }
        };
        state.flags = flags;
    }

    @Test
    void withoutRbacYetNobodyHasDirectGrants() {
        // prije nego RbacBootstrap zapiše početni rbac.yml nema prijelaznog „svi lokalni su admini“
        assertFalse(state.grants("ivo", Principal.LOCAL, Set.of()).any());
        assertFalse(state.grants("ivo", Principal.LDAP, Set.of()).any());
        assertTrue(flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isEmpty());
        assertTrue(state.invalid().isEmpty());
    }

    @Test
    void missingRbacAfterBootstrapOnlyBreakglass() {
        git.put(RepoPaths.rbacYml(), RBAC);
        assertTrue(state.grants("ana", Principal.LOCAL, Set.of()).canCluster(Perm.USERS_MANAGE));
        assertFalse(state.grants("ivo", Principal.LOCAL, Set.of()).any());
        assertTrue(flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isPresent());

        // datoteka nestane (ručni push, sukob spajanja): nitko ne dobiva prijelazno pravilo
        git.put(RepoPaths.rbacYml(), null);
        assertThrows(RbacInvalidException.class, () -> state.grants("ivo", Principal.LOCAL, Set.of()));
        assertThrows(RbacInvalidException.class, () -> state.grants("ana", Principal.LOCAL, Set.of()));
        assertEquals(Optional.of(RbacState.MISSING), state.invalid());

        // i novo pokretanje (nova predmemorija) pamti zastavicu iz baze
        RbacState restarted = new RbacState() {
            @Override
            GitStore gitStore() {
                return RbacStateTest.this.git;
            }
        };
        restarted.flags = flags;
        assertTrue(restarted.invalid().isPresent());
    }

    @Test
    void directoryInsteadOfFileAlwaysInvalid() {
        git.put(RepoPaths.rbacYml() + "/x.yml", RBAC);
        assertThrows(RbacInvalidException.class, () -> state.grants("ivo", Principal.LOCAL, Set.of()));
        assertEquals(Optional.of(RbacState.NOT_A_FILE), state.invalid());
    }

    /**
     * Drugi tok commita usred računanja prava (npr. niz commitova restic lozinki ili ključeva backupa): HEAD se pomiče
     * pri svakom čitanju popisa. Prava se i dalje računaju, i to dosljedno iz jednog commita (rbac.yml i app.yml istog
     * commita), a ne „rbac.yml nije ispravan“ za prijavu.
     */
    @Test
    void headMovingDuringReadStillGivesConsistentGrants() {
        git.put(RepoPaths.rbacYml(), "assignments:\n- {user: ana, role: viewer, scope: service:crm}\n");
        git.put("services/crm/app.yml", "name: crm\nnode: edge\n");
        int[] moves = {0};
        git.onList = () -> {
            moves[0]++;
            // kasniji commit: ana više nema dodjelu, a crm dobiva oznaku
            git.files.put("services/crm/app.yml", ("name: crm\nnode: edge\nlabels: {tim: x" + moves[0] + "}\n")
                    .getBytes(StandardCharsets.UTF_8));
            git.commits++;
            git.history.put(git.head(), new HashMap<>(git.files));
        };
        Grants g = state.grants("ana", Principal.LOCAL, Set.of());
        assertTrue(g.can(Perm.SVC_VIEW, new ServiceRef("crm", Map.of())));
        // servisi su iz istog commita kao rbac.yml (bez oznake iz kasnijih commitova)
        assertEquals(Map.of(), state.service("crm").orElseThrow().labels());
    }

    @Test
    void transientReadErrorIsNotCached() {
        git.put(RepoPaths.rbacYml(), RBAC);
        git.failReads = 1;
        // ista HEAD: prolazna greška se ne pamti do sljedećeg commita
        assertThrows(RbacInvalidException.class, () -> state.grants("ana", Principal.LOCAL, Set.of()));
        assertTrue(state.grants("ana", Principal.LOCAL, Set.of()).canCluster(Perm.USERS_MANAGE));
    }

    @Test
    void roleUnknownWhileRbacInvalid() {
        git.put(RepoPaths.rbacYml(), RBAC);
        assertTrue(state.role(Role.OWNER).isPresent());
        git.put(RepoPaths.rbacYml(), "assignments: 7\n");
        assertTrue(state.role(Role.OWNER).isEmpty());
        assertTrue(state.role(Role.ADMIN).isEmpty());
    }

    @Test
    void conflictMessagesHideInvisibleServices() {
        git.put("services/javni/app.yml", "name: javni\nnode: edge\n");
        git.put("services/tajni-crm/app.yml", "name: tajni-crm\nnode: edge\n");
        git.put(RepoPaths.rbacYml(), "assignments:\n- {user: ivo, role: dev, scope: 'service:javni'}\n");
        Access a = new Access();
        a.rbac = state;
        a.init(new Principal("ivo", Principal.LOCAL, Set.of(), null), "PUT", "/api/services/javni", "");
        assertEquals("Domenu x.hr već koristi drugi servis",
                a.hideInvisibleServices("Domenu x.hr već koristi servis tajni-crm"));
        assertEquals("Host port 80 na nodeu edge već koristi drugi servis, javni",
                a.hideInvisibleServices("Host port 80 na nodeu edge već koristi servis tajni-crm, javni"));
        assertEquals("traže istu domenu: javni, (drugi servis)",
                a.hideInvisibleServices("traže istu domenu: javni, tajni-crm"));
        assertEquals("servis javni", a.hideInvisibleServices("servis javni"));
    }

    @Test
    void externalBreakglassNameHasNoRights() {
        git.put(RepoPaths.rbacYml(), "assignments:\n- {user: BreakGlass, role: admin, scope: cluster}\n");
        for (String name : new String[] {"breakglass", "BreakGlass", "BREAKGLASS"}) {
            assertFalse(state.grants(name, Principal.LDAP, Set.of()).any(), name);
        }
    }
}
