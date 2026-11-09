package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.NodeConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

class SshNodeExecutorIT {

    private static final Duration T = Duration.ofSeconds(20);
    private static GenericContainer<?> sshd;
    private static KeyPair key;
    private static String fingerprint;

    @BeforeAll
    static void start() throws Exception {
        key = SshKeys.generateEd25519();
        sshd = new GenericContainer<>(DockerImageName.parse("lscr.io/linuxserver/openssh-server"))
                .withEnv("PUBLIC_KEY", SshKeys.publicOpenSsh(key))
                .withEnv("USER_NAME", "spaas")
                .withEnv("PASSWORD_ACCESS", "false")
                .withExposedPorts(2222)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(3)));
        sshd.start();
        fingerprint = SshNodeExecutor.probeHostKey(sshd.getHost(), sshd.getMappedPort(2222));
    }

    @AfterAll
    static void stop() {
        if (sshd != null) {
            sshd.stop();
        }
    }

    private NodeConfig node(String hostKey) {
        return new NodeConfig("n1", sshd.getHost(), sshd.getMappedPort(2222), "spaas", hostKey, null,
                Map.of(), List.of(), NodeConfig.Mode.SSH, "/config");
    }

    @Test
    void execReturnsExitCodeAndStreams() throws Exception {
        try (var ex = new SshNodeExecutor(node(fingerprint), key)) {
            ExecResult r = ex.exec("sh -c 'echo out; echo err >&2; exit 3'", T);
            assertEquals(3, r.exitCode());
            assertFalse(r.ok());
            assertEquals("out", r.stdout().trim());
            assertEquals("err", r.stderr().trim());
        }
    }

    /** Naredba ide kroz /bin/sh -c s prenosivim navodnicima: navodnici, obrnute kose crte, blokovi i if/fi. */
    @Test
    void execRunsCommandThroughShWithQuotesIntact() throws Exception {
        try (var ex = new SshNodeExecutor(node(fingerprint), key)) {
            ExecResult r = ex.exec("x=it\\'s; { printf '%s|%s\\n' \"$x\" 'a\\b'; }; "
                    + "if [ -e /nema ]; then echo da; else echo ne; fi", T);
            assertTrue(r.ok(), r.stderr());
            assertEquals("it's|a\\b\nne\n", r.stdout());
        }
    }

    @Test
    void execPassesStdin() throws Exception {
        try (var ex = new SshNodeExecutor(node(fingerprint), key)) {
            ExecResult r = ex.exec("cat", "ulaz".getBytes(StandardCharsets.UTF_8), T);
            assertTrue(r.ok());
            assertEquals("ulaz", r.stdout());
        }
    }

    @Test
    void writeIsAtomicAndSetsMode() throws Exception {
        try (var ex = new SshNodeExecutor(node(fingerprint), key)) {
            byte[] content = "tajna s 'navodnicima'\n".getBytes(StandardCharsets.UTF_8);
            ex.write("/config/dir with space's.txt", content, "600");
            assertEquals("600", ex.exec("stat -c %a '/config/dir with space'\\''s.txt'", T).stdout().trim());
            assertArrayEquals(content, ex.read("/config/dir with space's.txt").orElseThrow());
            assertTrue(ex.exec("ls /config | grep spaas-tmp", T).stdout().isBlank());
        }
    }

    @Test
    void writeRejectsBadMode() throws Exception {
        try (var ex = new SshNodeExecutor(node(fingerprint), key)) {
            assertThrows(IllegalArgumentException.class, () -> ex.write("/config/x", new byte[0], "600; id"));
        }
    }

    @Test
    void readMissingFileIsEmpty() throws Exception {
        try (var ex = new SshNodeExecutor(node(fingerprint), key)) {
            assertTrue(ex.read("/config/ne-postoji").isEmpty());
        }
    }

    @Test
    void refusesChangedHostKey() {
        assertThrows(HostKeyMismatchException.class, () -> new SshNodeExecutor(node("SHA256:krivi"), key));
    }

    @Test
    void refusesMissingHostKey() {
        assertThrows(HostKeyMismatchException.class, () -> new SshNodeExecutor(node(null), key));
    }

    @Test
    void probeReturnsFingerprint() {
        assertTrue(fingerprint.matches("^SHA256:[A-Za-z0-9+/]{43}$"), fingerprint);
    }

    @Test
    void keysRoundTrip(@TempDir Path dir) throws Exception {
        Path p = dir.resolve("id_ed25519");
        SshKeys.save(p, key);
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p)));
        assertEquals(SshKeys.publicOpenSsh(key), SshKeys.publicOpenSsh(SshKeys.load(p)));
    }
}
