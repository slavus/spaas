package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EnvHistoryTest {

    /** "šifriranje" u testu: obrnuti bajtovi, da se vidi da se povijest čita kroz dešifriranje */
    static final UnaryOperator<byte[]> REVERSE = b -> {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) out[i] = b[b.length - 1 - i];
        return out;
    };

    @TempDir Path tmp;
    JGitStore git;
    final List<byte[]> decrypted = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        git = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
    }

    private String commitEnv(String env, String author) {
        return git.commit(Map.of(RepoPaths.envAge("app"), REVERSE.apply(env.getBytes(StandardCharsets.UTF_8))),
                Set.of(), "env", author);
    }

    private EnvHistory history(int cap) {
        return new EnvHistory(git, cipher -> {
            byte[] plain = REVERSE.apply(cipher);
            decrypted.add(plain);
            return plain;
        }, cap);
    }

    private CommitInfo commit(String id) {
        return git.log(50, null).stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void envHistoryReturnsTimesNeverValues() {
        String c1 = commitEnv("A=1\nDB_PASSWORD=prva-tajna\nC=3\n", "ana");
        git.commit(Map.of("services/app/compose.yml", "x".getBytes(StandardCharsets.UTF_8)), Set.of(), "compose", "x");
        String c2 = commitEnv("A=1\nDB_PASSWORD=druga-tajna\nC=3\n", "ivo");
        String c3 = commitEnv("# komentar\nA=1\nDB_PASSWORD=druga-tajna\nC=4\n", "eva");
        // vrijednost se vratila na staru: promjena je i dalje zadnji commit koji ju je mijenjao
        String c4 = commitEnv("# komentar\nA=1\nDB_PASSWORD=druga-tajna\nC=3\n", "maja");

        Map<String, EnvHistory.KeyChange> h = history(200).forService("app");

        assertEquals(Set.of("A", "DB_PASSWORD", "C"), h.keySet());
        assertEquals(new EnvHistory.KeyChange(commit(c1).time(), "ana"), h.get("A"));
        assertEquals(new EnvHistory.KeyChange(commit(c2).time(), "ivo"), h.get("DB_PASSWORD"));
        assertEquals(new EnvHistory.KeyChange(commit(c4).time(), "maja"), h.get("C"));
        assertNotNull(c3);
        String all = h.toString();
        assertFalse(all.contains("tajna") || all.contains("=1") || all.contains("=3"), all);
        for (java.lang.reflect.RecordComponent rc : EnvHistory.KeyChange.class.getRecordComponents()) {
            assertTrue(Set.of("time", "author").contains(rc.getName()), "samo vrijeme i autor: " + rc.getName());
        }
    }

    @Test
    void keyAddedAfterDeletionAndRecreationCountsFromRecreation() {
        commitEnv("A=1\n", "ana");
        git.commit(Map.of(), Set.of(RepoPaths.envAge("app")), "brisanje", "x");
        String c3 = commitEnv("A=1\n", "ivo");

        assertEquals(new EnvHistory.KeyChange(commit(c3).time(), "ivo"), history(200).forService("app").get("A"));
    }

    @Test
    void capLeavesOlderKeysUnknown() {
        commitEnv("A=1\nB=1\n", "ana");
        commitEnv("A=1\nB=2\n", "ivo");
        String c3 = commitEnv("A=1\nB=3\n", "eva");

        Map<String, EnvHistory.KeyChange> h = history(2).forService("app");
        assertEquals(Set.of("B"), h.keySet(), "A se nije mijenjao u zadnja 2 commita, a starije se ne čita");
        assertEquals("eva", h.get("B").author());
        assertEquals(commit(c3).time(), h.get("B").time());
    }

    @Test
    void cachedByHead() {
        commitEnv("A=1\n", "ana");
        EnvHistory history = history(200);
        Map<String, EnvHistory.KeyChange> first = history.forService("app");
        int reads = decrypted.size();
        assertSame(first, history.forService("app"));
        assertEquals(reads, decrypted.size(), "isti HEAD: bez ponovnog dešifriranja");

        commitEnv("A=2\n", "ivo");
        assertEquals("ivo", history.forService("app").get("A").author());
    }

    /** Commit koji ne dira .env.age servisa (drugi servis, compose) ne poništava zapamćenu povijest. */
    @Test
    void cachedByLastCommitTouchingTheEnvNotByHead() {
        commitEnv("A=1\n", "ana");
        EnvHistory history = history(200);
        Map<String, EnvHistory.KeyChange> first = history.forService("app");
        int reads = decrypted.size();

        git.commit(Map.of("services/other/app.yml", "name: other\n".getBytes(StandardCharsets.UTF_8),
                "services/app/compose.yml", "services: {}\n".getBytes(StandardCharsets.UTF_8)), Set.of(), "x", "x");

        assertSame(first, history.forService("app"));
        assertEquals(reads, decrypted.size(), "HEAD se pomaknuo, a .env.age servisa nije: bez dešifriranja");
    }

    /** Ključ koji se ne može dešifrirati je greška, ne prazna povijest (GUI bi inače pisao „starije“). */
    @Test
    void decryptErrorIsAnErrorNotEmptyHistory() {
        commitEnv("A=1\n", "ana");
        EnvHistory broken = new EnvHistory(git, cipher -> {
            throw new IllegalStateException("age: no identity matched any of the recipients");
        }, 200);

        EnvHistory.UnreadableException e = org.junit.jupiter.api.Assertions.assertThrows(
                EnvHistory.UnreadableException.class, () -> broken.forService("app"));
        assertTrue(e.getMessage().contains("dešifrirati"), e.getMessage());
    }

    @Test
    void serviceWithoutEnvHasEmptyHistory() {
        git.commit(Map.of("README", "x".getBytes(StandardCharsets.UTF_8)), Set.of(), "x", "x");
        assertEquals(Map.of(), history(200).forService("app"));
    }

    @Test
    void reencryptionCommitsDoNotConsumeCap() {
        commitEnv("A=1\n", "ana");
        String c2 = commitEnv("A=2\n", "ivo");
        // ponovno šifriranje (recovery ključ, rotacija): drugi šifrat, isti sadržaj
        commitEnv("A=2\n\n", "sustav");
        commitEnv("A=2\n\n\n", "sustav");
        commitEnv("A=2\n\n\n\n", "sustav");

        assertEquals(new EnvHistory.KeyChange(commit(c2).time(), "ivo"), history(2).forService("app").get("A"));
    }
}
