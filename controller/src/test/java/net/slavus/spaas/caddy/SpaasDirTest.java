package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Naredbe {@link SpaasDir} u pravoj ljusci. Direktorij može mijenjati korisnikov kontejner, pa simbolička veza ne smije
 * odvesti čitanje ni pisanje izvan njega.
 */
class SpaasDirTest {

    @TempDir Path tmp;
    Path conf;
    Path outside;
    final NodeExecutor sh = new Shell();

    @BeforeEach
    void setUp() throws IOException {
        // razmak i navodnik u putanji: naredba mora biti ispravno navedena
        conf = Files.createDirectory(tmp.resolve("moj 'conf"));
        outside = Files.writeString(tmp.resolve("shadow"), "tajna gatewaya\n");
    }

    private void write(String name, String text) {
        SpaasDir.write(sh, conf.toString(), name, text.getBytes(StandardCharsets.UTF_8), "0644", null);
    }

    private Optional<String> read(String name) {
        return SpaasDir.read(sh, conf.toString(), name).map(b -> new String(b, StandardCharsets.UTF_8));
    }

    @Test
    void writesReadsAndReplaces() throws IOException {
        assertEquals(Optional.empty(), read("sites.caddy"));
        assertFalse(Files.exists(conf.resolve("spaas")), "čitanje ništa ne stvara");
        write("sites.caddy", "prvi č\n");
        write("sites.caddy", "drugi č\n");
        assertEquals(Optional.of("drugi č\n"), read("sites.caddy"));
        assertEquals("rw-r--r--", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(conf.resolve("spaas/sites.caddy"))));
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(conf.resolve("spaas"))));
        try (var files = Files.list(conf.resolve("spaas"))) {
            assertEquals(1, files.count(), "nema privremenih datoteka");
        }
    }

    @Test
    void ownerAndModeOfTheSecret() throws IOException {
        int uid = (Integer) Files.getAttribute(conf, "unix:uid");
        SpaasDir.write(sh, conf.toString(), "proxy.secret", new byte[] {'x'}, "0600", uid);
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(conf.resolve("spaas/proxy.secret"))));
    }

    @Test
    void symlinkedFileIsNeverRead() throws IOException {
        Files.createDirectory(conf.resolve("spaas"));
        Files.createSymbolicLink(conf.resolve("spaas/sites.caddy"), outside);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> read("sites.caddy"));
        assertFalse(e.getMessage().contains("tajna"), e.getMessage());
    }

    @Test
    void symlinkedFileIsReplacedNotFollowed() throws IOException {
        Files.createDirectory(conf.resolve("spaas"));
        Path dir = Files.createDirectory(tmp.resolve("drugi"));
        Files.createSymbolicLink(conf.resolve("spaas/sites.caddy"), outside);
        Files.createSymbolicLink(conf.resolve("spaas/global.caddy"), dir);
        // predvidivo ime privremene datoteke iz općeg zapisa
        Files.createSymbolicLink(conf.resolve("spaas/sites.caddy.spaas-tmp"), outside);
        write("sites.caddy", "novo\n");
        write("global.caddy", "novo\n");
        assertEquals("tajna gatewaya\n", Files.readString(outside));
        assertFalse(Files.isSymbolicLink(conf.resolve("spaas/sites.caddy")));
        assertEquals(Optional.of("novo\n"), read("sites.caddy"));
        assertEquals(Optional.of("novo\n"), read("global.caddy"));
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void symlinkedDirectoryIsRefused() throws IOException {
        Path target = Files.createDirectory(tmp.resolve("etc"));
        Files.writeString(target.resolve("sites.caddy"), "tuđe\n");
        Files.createSymbolicLink(conf.resolve("spaas"), target);
        assertThrows(IllegalStateException.class, () -> write("sites.caddy", "x\n"));
        assertThrows(IllegalStateException.class, () -> read("sites.caddy"));
        assertEquals("tuđe\n", Files.readString(target.resolve("sites.caddy")));
    }

    @Test
    void symlinkedParentIsFine() throws IOException {
        Path link = Files.createSymbolicLink(tmp.resolve("veza"), conf);
        SpaasDir.write(sh, link.toString(), "sites.caddy", "x\n".getBytes(StandardCharsets.UTF_8), "0644", null);
        assertEquals(Optional.of("x\n"), read("sites.caddy"));
    }

    @Test
    void nonRegularFileIsRefused() throws IOException {
        Files.createDirectories(conf.resolve("spaas/sites.caddy"));
        assertThrows(IllegalStateException.class, () -> read("sites.caddy"));
        assertThrows(IllegalStateException.class, () -> write("sites.caddy", "x\n"));
    }

    /** Izvršava naredbu kao node: {@code /bin/sh -c}. */
    private static final class Shell implements NodeExecutor {
        @Override
        public ExecResult exec(String command, Duration timeout) {
            return exec(command, new byte[0], timeout);
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, Duration timeout) {
            try {
                Process p = new ProcessBuilder("/bin/sh", "-c", command).start();
                try (var in = p.getOutputStream()) {
                    in.write(stdin);
                } catch (IOException e) {
                    // naredba je odbila posao prije čitanja ulaza
                }
                if (!p.waitFor(20, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    throw new AssertionError("naredba visi: " + command);
                }
                return new ExecResult(p.exitValue(), new String(p.getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8), new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void write(String path, byte[] content, String mode) {
            throw new AssertionError("opći zapis slijedi simboličke veze: " + path);
        }

        @Override
        public Optional<byte[]> read(String path) {
            throw new AssertionError("opće čitanje slijedi simboličke veze: " + path);
        }

        @Override
        public void close() {}
    }
}
