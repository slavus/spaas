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
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Skripte koje čuvaju podatke ({@link PostgresMajorUpgrade#preflight}, {@link PostgresMajorUpgrade#move},
 * {@link PostgresMajorUpgrade#swap}, {@link KeptDirs#removeScript}) izvode se pravim {@code sh} nad privremenim
 * direktorijima (bez Dockera; {@code docker} je lažna skripta na PATH-u).
 */
class PgMajorShellTest {

    static final String TS = "20261110-093000";

    @TempDir Path tmp;
    Path base;
    Path data;
    Path old;
    Path failed;
    Path bin;
    PostgresMajorUpgrade.Context c;

    record Result(int exit, String out, String err) {}

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "nema /bin/sh");
        base = tmp.resolve("services");
        data = base.resolve("app/_data/pg");
        Files.createDirectories(data);
        Files.writeString(data.resolve("PG_VERSION"), "15\n");
        old = base.resolve("app/_old/pg.15-" + TS);
        failed = base.resolve("app/_old/pg.16-failed-" + TS);
        bin = Files.createDirectories(tmp.resolve("bin"));
        Path docker = bin.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\nif [ \"$1\" = ps ]; then echo c1; else printf '%s\\n' \"$FAKE_MOUNT\"; fi\n");
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwxr-xr-x"));
        c = new PostgresMajorUpgrade.Context(null, null, base.toString(), "app", "db", "pg", "15-alpine", "16-alpine",
                new byte[0], new byte[0], "edge", TS);
    }

    private Result sh(String script) throws Exception {
        return sh(script, "");
    }

    private Result sh(String script, String fakeMount) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
        Map<String, String> env = pb.environment();
        env.put("PATH", bin + ":" + env.getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("FAKE_MOUNT", fakeMount);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(p.waitFor(), out, err);
    }

    private String preflight() {
        return PostgresMajorUpgrade.preflight(c).replace("/backups/app/", tmp + "/backups/app/");
    }

    private static String inode(Path p) throws IOException {
        return Files.getAttribute(p, "unix:dev", LinkOption.NOFOLLOW_LINKS) + ":"
                + Files.getAttribute(p, "unix:ino", LinkOption.NOFOLLOW_LINKS);
    }

    // ---- preflight ----

    @Test
    void preflightPrintsFreeSpaceAndInode() throws Exception {
        Files.createDirectories(tmp.resolve("backups/app"));
        Result r = sh(preflight());

        assertEquals(0, r.exit(), r.err());
        String[] f = r.out().strip().split(" ");
        assertEquals(4, f.length, r.out());
        assertTrue(Long.parseLong(f[0]) > 0 && Long.parseLong(f[1]) > 0, r.out());
        assertEquals("1", f[2]);
        assertEquals(inode(data), f[3]);
        assertTrue(Files.isDirectory(base.resolve("app/_old")));
        assertTrue(Files.isDirectory(tmp.resolve("backups/app/upgrade-" + TS)));
    }

    @Test
    void preflightRefusesSymlinksMissingDataAndExistingTarget() throws Exception {
        Files.createDirectories(tmp.resolve("backups/app"));
        // simbolička veza na mjestu direktorija podataka
        Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere/pg"));
        Path moved = tmp.resolve("real-pg");
        Files.move(data, moved);
        Files.createSymbolicLink(data, elsewhere);
        assertEquals(5, sh(preflight()).exit());

        // simbolička veza u dijelu putanje (_data)
        Files.delete(data);
        Path dataParent = base.resolve("app/_data");
        Files.delete(dataParent);
        Path realData = Files.createDirectories(tmp.resolve("realdata"));
        Files.move(moved, realData.resolve("pg"));
        Files.createSymbolicLink(dataParent, realData);
        assertEquals(5, sh(preflight()).exit());

        // nema direktorija podataka
        Files.delete(dataParent);
        Files.createDirectories(dataParent);
        assertEquals(5, sh(preflight()).exit());

        // cilj u _old već postoji
        Files.createDirectories(data);
        Files.createDirectories(old);
        assertEquals(4, sh(preflight()).exit());
    }

    // ---- premještanje ----

    @Test
    void moveRenamesKeepingInodeAndCreatesEmptyDir() throws Exception {
        Files.createDirectories(old.getParent());
        String ino = inode(data);

        Result r = sh(PostgresMajorUpgrade.move(c, null, ino));

        assertEquals(0, r.exit(), r.err());
        assertEquals(ino, inode(old));
        assertTrue(Files.exists(old.resolve("PG_VERSION")));
        assertTrue(Files.isDirectory(data));
        try (var s = Files.list(data)) {
            assertEquals(0, s.count());
        }
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(data)));
    }

    @Test
    void moveRefusesOtherInodeOrExistingTarget() throws Exception {
        Files.createDirectories(old.getParent());
        // provjere prije preimenovanja: izlaz „sigurno ništa nije premješteno“
        Result r = sh(PostgresMajorUpgrade.move(c, null, "1:2"));
        assertEquals(PostgresMajorUpgrade.NOT_MOVED_EXIT, r.exit(), r.err());
        assertTrue(Files.exists(data.resolve("PG_VERSION")));
        assertFalse(Files.exists(old));

        Files.createDirectories(old);
        assertEquals(PostgresMajorUpgrade.NOT_MOVED_EXIT, sh(PostgresMajorUpgrade.move(c, null, inode(data))).exit());
        assertTrue(Files.exists(data.resolve("PG_VERSION")));
    }

    @Test
    void preflightRefusesCrossMountFromMountinfo() throws Exception {
        Files.createDirectories(tmp.resolve("backups/app"));
        // _data/pg je zaseban bind mount istog uređaja: df bi ga u BusyBoxu prijavio kao isti mount
        Path info = tmp.resolve("mountinfo");
        Files.writeString(info, "1 0 8:1 / / rw - ext4 /dev/sda1 rw\n"
                + "7 1 8:1 /pg " + data.toRealPath() + " rw - ext4 /dev/sda1 rw\n");

        Result r = sh("SPAAS_MOUNTINFO=" + info + "; export SPAAS_MOUNTINFO; " + preflight());

        assertEquals(DataDirShell.CROSS_MOUNT_EXIT, r.exit(), r.out() + r.err());
        assertFalse(Files.exists(old));
    }

    // ---- povratak ----

    @Test
    void swapRestoresOriginalAndRerunIsSafe() throws Exception {
        Files.createDirectories(old.getParent());
        String ino = inode(data);
        assertEquals(0, sh(PostgresMajorUpgrade.move(c, null, ino)).exit());
        Files.writeString(data.resolve("PG_VERSION"), "16\n");

        Result r = sh(PostgresMajorUpgrade.swap(c, ino));

        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().contains("FAILED_KEPT"), r.out());
        assertEquals(ino, inode(data));
        assertEquals("15\n", Files.readString(data.resolve("PG_VERSION")));
        assertEquals("16\n", Files.readString(failed.resolve("PG_VERSION")));
        assertFalse(Files.exists(old));

        // ponovni povratak (npr. nakon prekinute veze) ništa ne mijenja
        r = sh(PostgresMajorUpgrade.swap(c, ino));
        assertEquals(0, r.exit(), r.err());
        assertTrue(r.out().contains("FAILED_KEPT"));
        assertEquals(ino, inode(data));
        assertEquals("16\n", Files.readString(failed.resolve("PG_VERSION")));
    }

    @Test
    void swapWhenNothingMovedTouchesNothing() throws Exception {
        String ino = inode(data);

        Result r = sh(PostgresMajorUpgrade.swap(c, ino));

        assertEquals(0, r.exit(), r.err());
        assertFalse(r.out().contains("FAILED_KEPT"));
        assertEquals(ino, inode(data));
        assertFalse(Files.exists(failed));
    }

    @Test
    void swapRefusesForeignDirectory() throws Exception {
        Files.createDirectories(old.getParent());
        String ino = inode(data);
        assertEquals(0, sh(PostgresMajorUpgrade.move(c, null, ino)).exit());
        // u _old je kopija (drugi inode), ne izvorni direktorij
        Path copy = tmp.resolve("copy");
        Files.move(old, copy);
        Files.createDirectories(old);
        Files.writeString(old.resolve("PG_VERSION"), "kopija\n");

        Result r = sh(PostgresMajorUpgrade.swap(c, ino));

        assertEquals(PostgresMajorUpgrade.INODE_MISMATCH_EXIT, r.exit(), r.out() + r.err());
        // novi direktorij ostaje na mjestu, ništa nije u -failed-
        assertTrue(Files.isDirectory(data));
        assertFalse(Files.exists(failed));
        assertEquals("kopija\n", Files.readString(old.resolve("PG_VERSION")));
    }

    @Test
    void swapRefusesWhenOldDirMissing() throws Exception {
        String ino = inode(data);
        Files.move(data, tmp.resolve("gone"));
        Files.createDirectories(data);

        Result r = sh(PostgresMajorUpgrade.swap(c, ino));

        assertEquals(7, r.exit(), r.err());
        assertFalse(Files.exists(failed));
    }

    // ---- čišćenje ----

    private String remove(Path p) {
        return KeptDirs.removeScript(base.toString(), p.toString(), base + "/app/_data");
    }

    @Test
    void removeScriptDeletesOnlyRealUnusedDirs() throws Exception {
        Files.createDirectories(old.resolve("base/1"));
        Files.writeString(old.resolve("base/1/f"), "x");

        // nepostojeća putanja nije greška
        assertEquals(0, sh(remove(failed)).exit());

        // simbolička veza na mjestu putanje
        Path target = Files.createDirectories(tmp.resolve("precious"));
        Files.writeString(target.resolve("keep"), "x");
        Files.createSymbolicLink(failed, target);
        assertEquals(KeptDirs.SYMLINK_EXIT, sh(remove(failed)).exit());
        assertTrue(Files.exists(target.resolve("keep")));
        Files.delete(failed);

        // simbolička veza u dijelu putanje ispod korijena
        Path oldParent = base.resolve("app/_old");
        Path realOld = tmp.resolve("real-old");
        Files.move(oldParent, realOld);
        Files.createSymbolicLink(oldParent, realOld);
        assertEquals(KeptDirs.SYMLINK_EXIT, sh(remove(old)).exit());
        assertTrue(Files.exists(realOld.resolve("pg.15-" + TS + "/base/1/f")));
        Files.delete(oldParent);
        Files.move(realOld, oldParent);

        // u upotrebi: simbolička veza iz _data pokazuje u nju
        Path link = base.resolve("app/_data/pg2");
        Files.createSymbolicLink(link, old);
        assertEquals(KeptDirs.IN_USE_EXIT, sh(remove(old)).exit());
        Files.delete(link);

        // u upotrebi: kontejner je montira
        assertEquals(KeptDirs.IN_USE_EXIT, sh(remove(old), old + "/base").exit());
        assertTrue(Files.exists(old.resolve("base/1/f")));

        // ispravna, neupotrebljena putanja se briše
        Result r = sh(remove(old), "/elsewhere");
        assertEquals(0, r.exit(), r.err());
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(data.resolve("PG_VERSION")));
        assertTrue(Files.exists(target.resolve("keep")));
    }

    @Test
    void removeScriptFailsClosedAndHonoursCompose() throws Exception {
        Files.createDirectories(old);
        // compose.yml servisa montira stari direktorij
        Files.writeString(base.resolve("app/compose.yml"), "services:\n  db:\n    volumes: [\"./_old/pg.15-" + TS
                + ":/var/lib/postgresql/data\"]\n");
        assertEquals(KeptDirs.IN_USE_EXIT, sh(remove(old)).exit());
        assertTrue(Files.exists(old));
        Files.writeString(base.resolve("app/compose.yml"), "services: {}\n");

        // docker ne radi: ništa se ne briše
        Files.writeString(bin.resolve("docker"), "#!/bin/sh\nexit 1\n");
        Result r = sh(remove(old));
        assertEquals(1, r.exit(), r.err());
        assertTrue(Files.exists(old));
    }

    @Test
    void scriptsUseOnlyPortableTools() {
        // BusyBox: bez mv -T, df -B, stat %m i rm --one-file-system bez provjere
        for (String s : List.of(PostgresMajorUpgrade.preflight(c), PostgresMajorUpgrade.move(c, null, "1:2"),
                PostgresMajorUpgrade.swap(c, "1:2"), KeptDirs.removeScript(base.toString(), old.toString(),
                        base + "/app/_data"))) {
            assertFalse(s.contains("df -PB1") || s.contains("%m"), s);
            assertFalse(s.replace("mv --no-copy -T", "").contains("mv -T"), s);
        }
    }
}
