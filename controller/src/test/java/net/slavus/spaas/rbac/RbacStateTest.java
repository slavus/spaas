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
        int commits;

        void put(String path, String content) {
            if (content == null) {
                files.remove(path);
            } else {
                files.put(path, content.getBytes(StandardCharsets.UTF_8));
            }
            commits++;
        }

        @Override
        public String head() {
            return commits == 0 ? null : "c" + commits;
        }

        @Override
        public Optional<byte[]> read(String path) {
            return Optional.ofNullable(files.get(path));
        }

        @Override
        public Optional<byte[]> readAt(String commit, String path) {
            return read(path);
        }

        @Override
        public List<String> list(String dir) {
            List<String> out = new ArrayList<>();
            for (String p : files.keySet()) {
                if (p.startsWith(dir + "/")) {
                    out.add(p.substring(dir.length() + 1).split("/")[0]);
                }
            }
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

    @Test
    void externalBreakglassNameHasNoRights() {
        git.put(RepoPaths.rbacYml(), "assignments:\n- {user: BreakGlass, role: admin, scope: cluster}\n");
        for (String name : new String[] {"breakglass", "BreakGlass", "BREAKGLASS"}) {
            assertFalse(state.grants(name, Principal.LDAP, Set.of()).any(), name);
        }
    }
}
