package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommitTrailersTest {

    @TempDir Path tmp;

    static final String FULL = """
            app: nadogradnja app 1.0 → 1.1

            Spaas-Backup: 2026-11-10T03:03:00Z
            Spaas-Upgrade: app 1.0 1.1
            Spaas-Source: job""";

    @Test
    void trailerBlockParsedWithSource() {
        Map<String, String> t = CommitTrailers.parse(FULL);
        assertEquals(Map.of("Spaas-Backup", "2026-11-10T03:03:00Z", "Spaas-Upgrade", "app 1.0 1.1",
                "Spaas-Source", "job"), t);
        assertEquals("app: nadogradnja app 1.0 → 1.1", CommitTrailers.strip(FULL));
        assertEquals("2026-11-10T03:03:00Z", CommitTrailers.backupTs(t));
        assertEquals(new CommitInfo.UpgradeInfo("app", "1.0", "1.1", false), CommitTrailers.upgrade(t));
        assertEquals(new CommitInfo.UpgradeInfo("db", "15-alpine", "16-alpine", true),
                CommitTrailers.upgrade(Map.of("Spaas-Upgrade", "db 15-alpine 16-alpine pg-major")));
    }

    @Test
    void singleSourceTrailerStillParsed() {
        String old = "demo: izmjena\n\nSpaas-Source: gui";
        assertEquals(Map.of("Spaas-Source", "gui"), CommitTrailers.parse(old));
        assertEquals("demo: izmjena", CommitTrailers.strip(old));
        // tijelo s retkom "Ključ: vrijednost" bez spaas traileru nije blok traileru
        String push = "Fix: popravak\n\nCo-Authored-By: Ana <ana@x>";
        assertEquals(Map.of(), CommitTrailers.parse(push));
        assertEquals(push, CommitTrailers.strip(push));
        assertEquals(Map.of(), CommitTrailers.parse("Fix: jedan redak"));
        assertEquals("samo poruka", CommitTrailers.strip("samo poruka"));
    }

    @Test
    void forgedBackupTrailerIgnoredWhenMalformed() {
        for (String bad : java.util.List.of("../x", "2026-11-10", "2026-11-10T03:03:00Z; rm -rf /",
                "2026-13-40T03:03:00Z")) {
            assertNull(CommitTrailers.backupTs(Map.of("Spaas-Backup", bad)), bad);
        }
        for (String bad : java.util.List.of("app 1.0", "../app 1.0 1.1", "app 1.0 1.1 nesto", "app 1.0 1.1 pg-major x",
                "app a/b 1.1")) {
            assertNull(CommitTrailers.upgrade(Map.of("Spaas-Upgrade", bad)), bad);
        }
    }

    @Test
    void sourceTagWithExtraTrailers() {
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("Spaas-Backup", "2026-11-10T03:03:00Z");
        extra.put("Spaas-Upgrade", "app 1.0 1.1");
        assertEquals("app: nadogradnja\n\nSpaas-Backup: 2026-11-10T03:03:00Z\nSpaas-Upgrade: app 1.0 1.1\n"
                + "Spaas-Source: job", CommitSource.JOB.tag("app: nadogradnja\n", extra));
        assertEquals(CommitSource.GUI.tag("x"), CommitSource.GUI.tag("x", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> CommitSource.JOB.tag("x", Map.of("Spaas-Backup", "a\nSpaas-Source: gui")));
        assertThrows(IllegalArgumentException.class, () -> CommitSource.JOB.tag("x", Map.of("Spaas-Source", "gui")));
        assertThrows(IllegalArgumentException.class, () -> CommitSource.JOB.tag("x", Map.of("Bez prefiksa", "a")));
    }

    @Test
    void logCarriesBackupAndUpgrade() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path seed = tmp.resolve("seed");
        try (Git g = Git.init().setInitialBranch("main").setDirectory(seed.toFile()).call()) {
            java.nio.file.Files.writeString(seed.resolve("cluster.yml"), "name: t\n");
            g.add().addFilepattern(".").call();
            var who = new org.eclipse.jgit.lib.PersonIdent("s", "s@x");
            g.commit().setMessage("seed").setAuthor(who).setCommitter(who).call();
            g.push().setRemote(bare.toUri().toString()).add("HEAD:refs/heads/main").call();
        }
        JGitStore store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.commit(Map.of("services/app/compose.yml", "a".getBytes()), Set.of(), FULL, "spaas");
        store.commit(Map.of("services/app/compose.yml", "b".getBytes()), Set.of(),
                "app: x\n\nSpaas-Backup: ../x\nSpaas-Source: job", "spaas");
        store.commit(Map.of("services/app/compose.yml", "c".getBytes()), Set.of(), "ručno", "ana");
        var log = store.log(3, null);
        assertEquals("ručno", log.get(0).message());
        assertEquals(CommitSource.PUSH, log.get(0).source());
        assertNull(log.get(0).backupTs());
        assertNull(log.get(0).upgrade());
        assertEquals("app: x", log.get(1).message());
        assertNull(log.get(1).backupTs());
        assertEquals("app: nadogradnja app 1.0 → 1.1", log.get(2).message());
        assertEquals(CommitSource.JOB, log.get(2).source());
        assertEquals("2026-11-10T03:03:00Z", log.get(2).backupTs());
        assertEquals(new CommitInfo.UpgradeInfo("app", "1.0", "1.1", false), log.get(2).upgrade());
    }
}
