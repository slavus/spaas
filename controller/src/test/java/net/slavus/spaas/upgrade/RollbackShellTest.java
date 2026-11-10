package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Skripte povratka koje premještaju podatke ({@link UpgradeRollback#preflight}, {@link UpgradeRollback#putAside},
 * {@link UpgradeRollback#bringIn}, {@link UpgradeRollback#undoKept}, {@link UpgradeRollback#undoLayout}) izvode se
 * pravim {@code sh} nad privremenim direktorijima.
 */
class RollbackShellTest {

    @TempDir Path tmp;
    Path svc;
    Path data;
    Path kept;
    Path aside;
    Path failed;

    record Result(int exit, String out, String err) {}

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "nema /bin/sh");
        svc = tmp.resolve("services/app");
        data = Files.createDirectories(svc.resolve("_data/db"));
        Files.writeString(data.resolve("PG_VERSION"), "16\n");
        kept = Files.createDirectories(svc.resolve("_old/db.15-20261110-090000"));
        Files.writeString(kept.resolve("PG_VERSION"), "15\n");
        aside = svc.resolve("_old/db.16-rollback-20261110-120000");
        failed = svc.resolve("_old/db.15-failed-rollback-20261110-120000");
    }

    private static Result sh(String script) throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", script).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(p.waitFor(), out, err);
    }

    private static String inode(Path p) throws IOException {
        return Files.getAttribute(p, "unix:dev", LinkOption.NOFOLLOW_LINKS) + ":"
                + Files.getAttribute(p, "unix:ino", LinkOption.NOFOLLOW_LINKS);
    }

    private static String version(Path dir) throws IOException {
        return Files.readString(dir.resolve("PG_VERSION")).strip();
    }

    @Test
    void preflightPrintsInodesAndRefusesUnsafeLayout() throws Exception {
        Result r = sh(UpgradeRollback.preflight(svc.toString(), "db", aside.toString(), kept.toString()));
        assertEquals(0, r.exit(), r.err());
        assertEquals(inode(data) + " " + inode(kept), r.out().strip());

        r = sh(UpgradeRollback.preflight(svc.toString(), "db", aside.toString(), null));
        assertEquals(inode(data), r.out().strip());

        // cilj već postoji
        Files.createDirectories(aside);
        assertEquals(4, sh(UpgradeRollback.preflight(svc.toString(), "db", aside.toString(), null)).exit());
        Files.delete(aside);

        // stari direktorij ne postoji
        Path missing = svc.resolve("_old/db.15-20261101-000000");
        assertEquals(7, sh(UpgradeRollback.preflight(svc.toString(), "db", aside.toString(), missing.toString()))
                .exit());

        // podaci su simbolička veza
        Path real = Files.createDirectories(tmp.resolve("drugdje"));
        Path linked = svc.resolve("_data/link");
        Files.createSymbolicLink(linked, real);
        assertEquals(5, sh(UpgradeRollback.preflight(svc.toString(), "link", aside.toString(), null)).exit());
    }

    @Test
    void keptDirSwapAndUndoAreRenamesAndRepeatable() throws Exception {
        String cur = inode(data);
        String old = inode(kept);

        Result r = sh(UpgradeRollback.putAside(data.toString(), aside.toString(), cur));
        assertEquals(0, r.exit(), r.err());
        r = sh(UpgradeRollback.bringIn(kept.toString(), data.toString(), old));
        assertEquals(0, r.exit(), r.err());
        assertEquals(old, inode(data));
        assertEquals("15", version(data));
        assertEquals(cur, inode(aside));
        assertFalse(Files.exists(kept));

        String undo = UpgradeRollback.undoKept(data.toString(), aside.toString(), cur, kept.toString(), old);
        r = sh(undo);
        assertEquals(0, r.exit(), r.err());
        assertEquals(cur, inode(data));
        assertEquals(old, inode(kept));
        assertFalse(Files.exists(aside));
        // ponovljeni povratak ne radi ništa
        assertEquals(0, sh(undo).exit());
        assertEquals(cur, inode(data));
    }

    @Test
    void undoKeptAfterOnlyFirstMove() throws Exception {
        String cur = inode(data);
        String old = inode(kept);
        assertEquals(0, sh(UpgradeRollback.putAside(data.toString(), aside.toString(), cur)).exit());

        Result r = sh(UpgradeRollback.undoKept(data.toString(), aside.toString(), cur, kept.toString(), old));

        assertEquals(0, r.exit(), r.err());
        assertEquals(cur, inode(data));
        assertEquals(old, inode(kept));
    }

    @Test
    void wrongInodeMovesNothing() throws Exception {
        Result r = sh(UpgradeRollback.bringIn(kept.toString(), svc.resolve("_data/novi").toString(), "1:1"));
        assertEquals(UpgradeRollback.INODE_MISMATCH_EXIT, r.exit());
        assertTrue(Files.isDirectory(kept));

        r = sh(UpgradeRollback.putAside(data.toString(), aside.toString(), "1:1"));
        assertEquals(UpgradeRollback.INODE_MISMATCH_EXIT, r.exit());
        assertTrue(Files.isDirectory(data));
        assertFalse(Files.exists(aside));

        // u _data je nepoznat direktorij: povratak ga ne dira
        String cur = inode(data);
        r = sh(UpgradeRollback.undoKept(data.toString(), aside.toString(), "1:2", kept.toString(), "1:3"));
        assertEquals(UpgradeRollback.INODE_MISMATCH_EXIT, r.exit());
        assertEquals(cur, inode(data));
    }

    @Test
    void layoutEmptyDirAndUndoKeepsPartialRestore() throws Exception {
        String cur = inode(data);
        Result r = sh(UpgradeRollback.putAside(data.toString(), aside.toString(), cur) + "; "
                + UpgradeRollback.mkEmpty(data.toString(), null, aside.toString()));
        assertEquals(0, r.exit(), r.err());
        assertTrue(Files.isDirectory(data));
        try (var list = Files.list(data)) {
            assertEquals(0, list.count(), "prazni direktorij");
        }
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(data)));
        Files.writeString(data.resolve("PG_VERSION"), "15\n");

        String undo = UpgradeRollback.undoLayout(data.toString(), aside.toString(), cur, failed.toString());
        r = sh(undo);
        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().contains("FAILED_KEPT"), r.out());
        assertEquals(cur, inode(data));
        assertEquals("16", version(data));
        assertEquals("15", version(failed));
        r = sh(undo);
        assertEquals(0, r.exit(), r.err());
        assertEquals(cur, inode(data));
    }
}
