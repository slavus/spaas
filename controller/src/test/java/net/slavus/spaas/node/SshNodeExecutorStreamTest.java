package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;
import net.slavus.spaas.repo.NodeConfig;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.shell.InvertedShellWrapper;
import org.apache.sshd.server.shell.ProcessShell;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tok naredbe preko pravog SSH-a (MINA sshd u testu) i prave ljuske: naredba se izvodi kao {@code /bin/sh -c}, kao
 * kod sshd-a na nodeu. Provjerava se da zatvaranje toka ugasi udaljeni proces i kad ne ispisuje ništa.
 */
class SshNodeExecutorStreamTest {

    SshServer server;
    KeyPair hostKey;
    NodeConfig node;

    @BeforeEach
    void setUp() throws IOException {
        hostKey = SshKeys.generateEd25519();
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
        server.setPublickeyAuthenticator((user, key, session) -> true);
        server.setPasswordAuthenticator(null);
        server.setKeyboardInteractiveAuthenticator(null);
        server.setCommandFactory((channel, command) -> new InvertedShellWrapper(new OpenSshLikeShell(command)));
        server.start();
        node = new NodeConfig("n1", "127.0.0.1", server.getPort(), "spaas",
                SshNodeExecutor.fingerprint(hostKey.getPublic()), null, Map.of(), List.of(), NodeConfig.Mode.SSH,
                "/services");
    }

    /**
     * Kao OpenSSH sshd bez pty-ja: zatvaranje kanala ili veze ne šalje signal procesu, nego samo zatvara njegove
     * cijevi (MINA bi inače ubila proces sama, pa test ne bi provjeravao ništa).
     */
    static final class OpenSshLikeShell extends ProcessShell {
        OpenSshLikeShell(String command) {
            super("/bin/sh", "-c", command);
        }

        @Override
        public void destroy(org.apache.sshd.server.channel.ChannelSession channel) {
            for (java.io.Closeable c : new java.io.Closeable[] {getInputStream(), getOutputStream(), getErrorStream()}) {
                try {
                    if (c != null) {
                        c.close();
                    }
                } catch (IOException e) {
                    // ništa
                }
            }
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        server.stop(true);
    }

    /** Broj procesa čiji je cmdline točno {@code sleep <n>} (iz /proc, bez pgrepa). */
    static long sleeping(long n) throws IOException {
        String want = "sleep\0" + n + "\0";
        try (Stream<Path> procs = Files.list(Path.of("/proc"))) {
            return procs.filter(p -> p.getFileName().toString().chars().allMatch(Character::isDigit)).filter(p -> {
                try {
                    return new String(Files.readAllBytes(p.resolve("cmdline")), StandardCharsets.UTF_8).equals(want);
                } catch (IOException e) {
                    return false;
                }
            }).count();
        }
    }

    static void awaitGone(long marker) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (sleeping(marker) > 0) {
            if (System.nanoTime() > end) {
                throw new AssertionError("udaljeni proces sleep " + marker + " još radi");
            }
            Thread.sleep(50);
        }
    }

    static long marker() {
        return 600_000 + ThreadLocalRandom.current().nextLong(99_999);
    }

    @Test
    void readerGetsLinesBeforeExit() throws Exception {
        try (var ex = new SshNodeExecutor(node, SshKeys.generateEd25519());
                var s = ex.stream("echo prvi; echo drugi >&2; echo 'treći s razmakom'; exit 3")) {
            assertEquals("prvi", s.reader().readLine());
            assertEquals("drugi", s.reader().readLine());
            assertEquals("treći s razmakom", s.reader().readLine());
            assertNull(s.reader().readLine());
            assertTrue(s.exitedNormally());
        }
    }

    /** Naredba koja ignorira TERM: nakon roka dobiva KILL. */
    @Test
    void termIgnoringChildKilled() throws Exception {
        long m = marker();
        try (var ex = new SshNodeExecutor(node, SshKeys.generateEd25519())) {
            var s = ex.stream("trap '' TERM; echo spreman; exec sleep " + m);
            assertEquals("spreman", s.reader().readLine());
            awaitRunning(m);
            s.close();
            awaitGone(m);
        }
    }

    /**
     * Potomak u vlastitoj grupi procesa (kao plugin {@code docker compose}, kojeg docker CLI pokreće sa setpgid):
     * gasi se cijela sesija naredbe, ne samo grupa.
     */
    @Test
    void grandchildInOtherProcessGroupKilled() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/python3")) || Files.isExecutable(
                Path.of("/usr/bin/python3")), "treba python3 za setpgid");
        long m = marker();
        try (var ex = new SshNodeExecutor(node, SshKeys.generateEd25519())) {
            var s = ex.stream("echo spreman; python3 -c 'import os; os.setpgid(0, 0); "
                    + "os.execvp(\"sleep\", [\"sleep\", \"" + m + "\"])' & wait");
            assertEquals("spreman", s.reader().readLine());
            awaitRunning(m);
            s.close();
            awaitGone(m);
        }
    }

    /** Veza s nodeom pukne: EOF bez izlaznog koda nije „naredba je završila“. */
    @Test
    void droppedConnectionIsNotNormalExit() throws Exception {
        long m = marker();
        var ex = new SshNodeExecutor(node, SshKeys.generateEd25519());
        try {
            var s = ex.stream("echo spreman; exec timeout 60 sleep " + m);
            assertEquals("spreman", s.reader().readLine());
            server.stop(true);
            try {
                assertNull(s.reader().readLine());
                assertFalse(s.exitedNormally());
            } catch (IOException e) {
                // i greška čitanja je ispravan ishod (LogStreams daje node-unavailable)
            }
        } finally {
            ex.close();
        }
        awaitGone(m);
    }

    static void awaitRunning(long m) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (sleeping(m) == 0 && System.nanoTime() < end) {
            Thread.sleep(20);
        }
        assertEquals(1, sleeping(m), "proces radi dok tok traje");
    }

    @Test
    void remoteProcessKilledOnCancel() throws Exception {
        long m = marker();
        try (var ex = new SshNodeExecutor(node, SshKeys.generateEd25519())) {
            var s = ex.stream("echo spreman; exec timeout 60 sleep " + m);
            assertEquals("spreman", s.reader().readLine());
            long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (sleeping(m) == 0 && System.nanoTime() < end) {
                Thread.sleep(20);
            }
            assertEquals(1, sleeping(m), "proces radi dok tok traje");
            s.close();
            awaitGone(m);
            // izvršitelj i dalje radi za druge naredbe
            assertTrue(ex.exec("true", Duration.ofSeconds(10)).ok());
        }
    }

    @Test
    void remoteProcessKilledWhenConnectionCloses() throws Exception {
        long m = marker();
        var ex = new SshNodeExecutor(node, SshKeys.generateEd25519());
        var s = ex.stream("echo spreman; exec timeout 60 sleep " + m);
        assertEquals("spreman", s.reader().readLine());
        ex.close();
        awaitGone(m);
    }

    @Test
    void streamScriptKeepsQuotingAndExitCode() throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-c", SshNodeExecutor.streamScript("echo 'a  b'; exit 7"))
                .redirectErrorStream(true).start();
        // stdin ostaje otvoren (kao kanal dok tok traje): naredba završi sama, a ljuska izlazi s njezinim kodom
        assertEquals("a  b\n", new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(7, p.waitFor());
        p.getOutputStream().close();
    }
}
