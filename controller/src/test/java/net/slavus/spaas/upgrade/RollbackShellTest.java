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
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Skripte povratka koje premještaju podatke ({@link DataDirShell#rollbackPreflight}, {@link DataDirShell#putAside},
 * {@link DataDirShell#bringIn}, {@link DataDirShell#undoKept}, {@link DataDirShell#restoreAside}) izvode se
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

    private static Result shWithPath(String script, Path bin) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
        pb.environment().put("PATH", bin.toString());
        Process p = pb.start();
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

    /** Premještanje servisa: cijeli {@code <base>/<svc>} preimenovanjem u {@code .spaas-moved/}, inode ostaje. */
    @Test
    void movePreflightAndPutAsideRenameServiceDir() throws Exception {
        Path moved = tmp.resolve("services/.spaas-moved/app-20261110-120000");
        Result r = sh(DataDirShell.movePreflight(svc.toString(), moved.toString()));
        assertEquals(0, r.exit(), r.err());
        String ino = inode(svc);
        assertEquals(ino, r.out().strip());
        assertTrue(Files.isDirectory(moved.getParent()), "roditelj cilja stvoren");

        r = sh(DataDirShell.putAside(svc.toString(), moved.toString(), ino));
        assertEquals(0, r.exit(), r.err());
        assertFalse(Files.exists(svc));
        assertEquals(ino, inode(moved));
        assertEquals("16", version(moved.resolve("_data/db")));

        // izvora više nema, a cilj postoji: ništa se ne mijenja
        assertEquals(5, sh(DataDirShell.movePreflight(svc.toString(), moved.toString())).exit());
        Files.createDirectories(svc);
        assertEquals(4, sh(DataDirShell.movePreflight(svc.toString(), moved.toString())).exit());
        // simbolička veza umjesto direktorija servisa
        Files.delete(svc);
        Files.createSymbolicLink(svc, moved);
        assertEquals(5, sh(DataDirShell.movePreflight(svc.toString(), tmp.resolve("services/.spaas-moved/x")
                .toString())).exit());
    }

    @Test
    void preflightPrintsInodesAndRefusesUnsafeLayout() throws Exception {
        Result r = sh(DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), kept.toString()));
        assertEquals(0, r.exit(), r.err());
        assertEquals(inode(data) + " " + inode(kept), r.out().strip());

        r = sh(DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), null));
        assertEquals(inode(data), r.out().strip());

        // cilj već postoji
        Files.createDirectories(aside);
        assertEquals(4, sh(DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), null)).exit());
        Files.delete(aside);

        // stari direktorij ne postoji
        Path missing = svc.resolve("_old/db.15-20261101-000000");
        assertEquals(7, sh(DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), missing.toString()))
                .exit());

        // podaci su simbolička veza
        Path real = Files.createDirectories(tmp.resolve("drugdje"));
        Path linked = svc.resolve("_data/link");
        Files.createSymbolicLink(linked, real);
        assertEquals(5, sh(DataDirShell.rollbackPreflight(svc.toString(), "link", aside.toString(), null)).exit());
    }

    @Test
    void keptDirSwapAndUndoAreRenamesAndRepeatable() throws Exception {
        String cur = inode(data);
        String old = inode(kept);

        Result r = sh(DataDirShell.putAside(data.toString(), aside.toString(), cur));
        assertEquals(0, r.exit(), r.err());
        r = sh(DataDirShell.bringIn(kept.toString(), data.toString(), old));
        assertEquals(0, r.exit(), r.err());
        assertEquals(old, inode(data));
        assertEquals("15", version(data));
        assertEquals(cur, inode(aside));
        assertFalse(Files.exists(kept));

        String undo = DataDirShell.undoKept(data.toString(), aside.toString(), cur, kept.toString(), old);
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
        assertEquals(0, sh(DataDirShell.putAside(data.toString(), aside.toString(), cur)).exit());

        Result r = sh(DataDirShell.undoKept(data.toString(), aside.toString(), cur, kept.toString(), old));

        assertEquals(0, r.exit(), r.err());
        assertEquals(cur, inode(data));
        assertEquals(old, inode(kept));
    }

    @Test
    void wrongInodeMovesNothing() throws Exception {
        Result r = sh(DataDirShell.bringIn(kept.toString(), svc.resolve("_data/novi").toString(), "1:1"));
        assertEquals(UpgradeRollback.INODE_MISMATCH_EXIT, r.exit());
        assertTrue(Files.isDirectory(kept));

        // provjera prije preimenovanja: sigurno ništa nije premješteno
        r = sh(DataDirShell.putAside(data.toString(), aside.toString(), "1:1"));
        assertEquals(DataDirShell.NOT_MOVED_EXIT, r.exit());
        assertTrue(Files.isDirectory(data));
        assertFalse(Files.exists(aside));

        // u _data je nepoznat direktorij: povratak ga ne dira
        String cur = inode(data);
        r = sh(DataDirShell.undoKept(data.toString(), aside.toString(), "1:2", kept.toString(), "1:3"));
        assertEquals(UpgradeRollback.INODE_MISMATCH_EXIT, r.exit());
        assertEquals(cur, inode(data));
    }

    @Test
    void layoutEmptyDirAndUndoKeepsPartialRestore() throws Exception {
        String cur = inode(data);
        Result r = sh(DataDirShell.putAside(data.toString(), aside.toString(), cur) + "; "
                + DataDirShell.mkEmpty(data.toString(), null, aside.toString()));
        assertEquals(0, r.exit(), r.err());
        assertTrue(Files.isDirectory(data));
        try (var list = Files.list(data)) {
            assertEquals(0, list.count(), "prazni direktorij");
        }
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(data)));
        Files.writeString(data.resolve("PG_VERSION"), "15\n");

        String undo = DataDirShell.restoreAside(data.toString(), aside.toString(), cur, failed.toString());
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

    /** Lažni {@code mv} koji kopira pa briše (kao BusyBox preko mountova), bez perla i pythona na PATH-u. */
    private Path copyingPath() throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin-copy"));
        for (String tool : List.of("sh", "stat", "readlink", "awk", "grep", "mkdir", "chown", "cat", "cp", "rm", "df",
                "printf", "test", "[", "touch")) {
            for (String dir : List.of("/usr/bin", "/bin")) {
                Path real = Path.of(dir, tool);
                if (Files.isExecutable(real) && !Files.exists(bin.resolve(tool))) {
                    Files.createSymbolicLink(bin.resolve(tool), real);
                }
            }
        }
        Path mv = bin.resolve("mv");
        Files.writeString(mv, "#!/bin/sh\n[ \"$1\" = --help ] && exit 0\n"
                + "touch " + tmp.resolve("mv-called") + "\nshift_to=\"\"; for a; do last=$a; done\n"
                + "src=\"\"; for a; do [ \"$a\" = -- ] && continue; [ -z \"$src\" ] && src=$a; done\n"
                + "cp -a \"$src\" \"$last\" && rm -rf \"$src\"\n");
        Files.setPosixFilePermissions(mv, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        return bin;
    }

    @Test
    void noRenameToolMeansNothingMovedNeverACopy() throws Exception {
        Path bin = copyingPath();
        String cur = inode(data);

        Result r = shWithPath(DataDirShell.putAside(data.toString(), aside.toString(), cur), bin);

        assertEquals(DataDirShell.RENAME_FAILED_EXIT, r.exit(), r.out() + r.err());
        assertTrue(r.err().contains("nema alata"), r.err());
        assertFalse(Files.exists(tmp.resolve("mv-called")), "mv se ne smije zvati za premještanje");
        assertEquals(cur, inode(data));
        assertFalse(Files.exists(aside));

        // ni povratak ne kopira
        assertEquals(0, sh(DataDirShell.putAside(data.toString(), aside.toString(), cur)).exit());
        r = shWithPath(DataDirShell.restoreAside(data.toString(), aside.toString(), cur, failed.toString()), bin);
        assertEquals(1, r.exit(), r.out() + r.err());
        assertFalse(Files.exists(tmp.resolve("mv-called")));
        assertEquals(cur, inode(aside));
    }

    @Test
    void crossMountIsRefusedBeforeAnything() throws Exception {
        // _data/db je zaseban mount (npr. bind mount istog uređaja): preimenovanje bi kopiralo
        Path info = tmp.resolve("mountinfo");
        Files.writeString(info, "1 0 8:1 / / rw - ext4 /dev/sda1 rw\n"
                + "2 1 8:1 /x " + data.toRealPath() + " rw - ext4 /dev/sda1 rw\n");
        Result r = sh("SPAAS_MOUNTINFO=" + info + "; export SPAAS_MOUNTINFO; "
                + DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), null));
        assertEquals(DataDirShell.CROSS_MOUNT_EXIT, r.exit(), r.out() + r.err());

        // mount iznad _data i _old (isti za oba): u redu
        Files.writeString(info, "1 0 8:1 / / rw - ext4 /dev/sda1 rw\n"
                + "2 1 8:1 /x " + svc.toRealPath() + " rw - ext4 /dev/sda1 rw\n");
        r = sh("SPAAS_MOUNTINFO=" + info + "; export SPAAS_MOUNTINFO; "
                + DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), null));
        assertEquals(0, r.exit(), r.out() + r.err());

        // _old je zaseban mount
        Files.writeString(info, "1 0 8:1 / / rw - ext4 /dev/sda1 rw\n"
                + "3 1 8:1 /y " + svc.resolve("_old").toRealPath() + " rw - ext4 /dev/sda1 rw\n");
        r = sh("SPAAS_MOUNTINFO=" + info + "; export SPAAS_MOUNTINFO; "
                + DataDirShell.rollbackPreflight(svc.toString(), "db", aside.toString(), null));
        assertEquals(DataDirShell.CROSS_MOUNT_EXIT, r.exit(), r.out() + r.err());
    }

    @Test
    void sourceLeftIsReportedWhenForeignDirSitsOnAsidePath() throws Exception {
        String cur = inode(data);
        // izvorni je na mjestu, a na putanji aside je nešto drugo (npr. ostatak kopije)
        Files.createDirectories(aside);
        Result r = sh(DataDirShell.restoreAside(data.toString(), aside.toString(), cur, failed.toString()));
        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().contains("SOURCE_LEFT"), r.out());
        assertEquals(cur, inode(data));
    }
}
