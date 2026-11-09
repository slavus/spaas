package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.testsupport.ShellCommands;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Prvi pristup lozinkom preko pravog SSH-a (ugrađeni MINA poslužitelj) i skripta upisa ključa u pravom bashu. */
class PasswordBootstrapTest {

    static final String PASSWORD = "Tajna-Lozinka-987!";
    /** Stalan ključ (SshKeys.publicOpenSsh generiranog ključa ne radi u istom JVM-u nakon Quarkus testa). */
    static final String KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBW5I581370J6j72P9Xbkt4E/wyCszJjPehbJYEye2hT spaas-control";
    static final String UBUNTU = "ID=ubuntu\nVERSION_ID=\"24.04\"\n";

    @TempDir Path tmp;

    /** SSH poslužitelj s prijavom lozinkom: bilježi pokušaje, naredbe i stdin, odgovara po naredbi. */
    static final class PasswordServer implements AutoCloseable {
        final SshServer server = SshServer.setUpDefaultServer();
        final KeyPair hostKey = SshKeys.generateEd25519();
        final List<String> passwords = new CopyOnWriteArrayList<>();
        final AtomicInteger publicKeyAttempts = new AtomicInteger();
        final List<String> commands = new CopyOnWriteArrayList<>();
        final Map<String, String> stdin = new java.util.concurrent.ConcurrentHashMap<>();
        volatile String uid = "0\n";
        volatile String osRelease = UBUNTU;
        volatile String listeners = "tcp LISTEN 0 128 0.0.0.0:22 0.0.0.0:*\n";

        PasswordServer() throws IOException {
            server.setHost("127.0.0.1");
            server.setPort(0);
            server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
            server.setPasswordAuthenticator((user, password, session) -> {
                passwords.add(user + ":" + password);
                return user.equals("root") && password.equals(PASSWORD);
            });
            server.setPublickeyAuthenticator((user, key, session) -> {
                publicKeyAttempts.incrementAndGet();
                return false;
            });
            server.setKeyboardInteractiveAuthenticator(null);
            server.setCommandFactory((channel, command) -> new Scripted(ShellCommands.unwrap(command)));
            server.start();
        }

        String fingerprint() {
            return SshNodeExecutor.fingerprint(hostKey.getPublic());
        }

        NodeConfig node() {
            return new NodeConfig("n4", "127.0.0.1", server.getPort(), "ubuntu", fingerprint(), null, null, null,
                    NodeConfig.Mode.SSH, "/srv/apps");
        }

        String respond(String command) {
            return switch (command) {
                case "id -u" -> uid;
                case "cat /etc/os-release" -> osRelease;
                case "nproc" -> "2\n";
                case "cat /proc/meminfo" -> "MemTotal:  4038000 kB\n";
                default -> command.startsWith("ss -H -lntu") ? listeners
                        : command.startsWith("sshd -T") ? "22\n"
                        : command.contains("df -Pk")
                        ? "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/sda1 40960000 1 1 1% /\n"
                        : "";
            };
        }

        @Override
        public void close() throws IOException {
            server.stop(true);
        }

        private final class Scripted implements Command {
            private final String command;
            private InputStream in;
            private OutputStream out;
            private ExitCallback exit;

            Scripted(String command) {
                this.command = command;
            }

            @Override
            public void setExitCallback(ExitCallback callback) {
                this.exit = callback;
            }

            @Override
            public void setInputStream(InputStream in) {
                this.in = in;
            }

            @Override
            public void setOutputStream(OutputStream out) {
                this.out = out;
            }

            @Override
            public void setErrorStream(OutputStream err) {}

            @Override
            public void start(ChannelSession channel, Environment env) {
                Thread.ofVirtual().start(() -> {
                    try {
                        commands.add(command);
                        if (command.equals("bash -s")) {
                            var buf = new ByteArrayOutputStream();
                            in.transferTo(buf);
                            stdin.put(command, buf.toString(StandardCharsets.UTF_8));
                        }
                        out.write(respond(command).getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        // Docker nije instaliran: "command -v docker && docker version" ne uspije
                        exit.onExit(command.contains("docker version") ? 127 : 0);
                    } catch (IOException e) {
                        exit.onExit(1);
                    }
                });
            }

            @Override
            public void destroy(ChannelSession channel) {}
        }
    }

    @Test
    void passwordUsedOnceForKeyInstallWithStrictHostKey() throws Exception {
        try (var srv = new PasswordServer()) {
            char[] password = PASSWORD.toCharArray();
            DistroProbe.Result probe = new PasswordBootstrap().installKey(srv.node(), password, KEY);

            // jedna prijava, kao root (korisnik iz zahtjeva se ne koristi), samo lozinkom
            assertEquals(List.of("root:" + PASSWORD), srv.passwords);
            assertEquals(0, srv.publicKeyAttempts.get(), "prijava lozinkom ne nudi ključeve");
            assertArrayEquals(new char[PASSWORD.length()], password, "lozinka se briše nakon prijave");
            // prvo čitanje (root, distribucija, hardver), pa jedan upis
            assertEquals("id -u", srv.commands.get(0));
            assertEquals("bash -s", srv.commands.get(srv.commands.size() - 1));
            assertEquals(1, srv.commands.stream().filter("bash -s"::equals).count());
            String script = srv.stdin.get("bash -s");
            assertTrue(script.contains(PasswordBootstrap.AUTHORIZED_KEYS), script);
            assertFalse(script.contains(PASSWORD), "lozinka nije u skripti");
            assertEquals("ubuntu", probe.os());
            assertEquals("debian", probe.family());
            assertEquals(2, probe.cpu());
            assertEquals(3943L, probe.memMb());
            assertEquals(39L, probe.diskGb());
            assertEquals(null, probe.dockerVersion());
        }
    }

    @Test
    void keyboardInteractiveFallbackUsesSamePasswordOnce() throws Exception {
        try (var srv = new PasswordServer()) {
            // poslužitelj nudi samo keyboard-interactive (npr. PasswordAuthentication no, KbdInteractive yes)
            srv.server.setUserAuthFactories(List.of(
                    new org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractiveFactory()));
            srv.server.setKeyboardInteractiveAuthenticator(
                    new org.apache.sshd.server.auth.keyboard.DefaultKeyboardInteractiveAuthenticator());
            char[] password = PASSWORD.toCharArray();
            DistroProbe.Result probe = new PasswordBootstrap().installKey(srv.node(), password, KEY);
            assertEquals("ubuntu", probe.os());
            assertEquals(List.of("root:" + PASSWORD), srv.passwords, "odgovor na upit lozinke, jednom");
            assertEquals(0, srv.publicKeyAttempts.get());
            assertTrue(srv.commands.contains("bash -s"));
            assertArrayEquals(new char[PASSWORD.length()], password);
        }
    }

    @Test
    void hostWithServicesRejectedBeforeKeyInstall() throws Exception {
        try (var srv = new PasswordServer()) {
            srv.listeners = "tcp LISTEN 0 511 0.0.0.0:443 0.0.0.0:*\n";
            var e = assertThrows(IllegalArgumentException.class,
                    () -> new PasswordBootstrap().installKey(srv.node(), PASSWORD.toCharArray(), KEY));
            assertTrue(e.getMessage().contains("443/tcp"), e.getMessage());
            assertFalse(srv.commands.contains("bash -s"), "ključ se ne upisuje na server s postojećim servisima");
        }
    }

    @Test
    void wrongHostKeyNeverSendsPassword() throws Exception {
        try (var srv = new PasswordServer()) {
            NodeConfig n = srv.node();
            NodeConfig wrong = new NodeConfig(n.name(), n.address(), n.sshPort(), "root", "SHA256:drugi", null, null,
                    null, NodeConfig.Mode.SSH, n.basePath());
            char[] password = PASSWORD.toCharArray();
            var e = assertThrows(HostKeyMismatchException.class,
                    () -> new PasswordBootstrap().installKey(wrong, password, KEY));
            assertTrue(srv.passwords.isEmpty(), "lozinka se ne šalje poslužitelju s nepotvrđenim host ključem");
            assertTrue(srv.commands.isEmpty());
            assertArrayEquals(new char[PASSWORD.length()], password);
            assertFalse(String.valueOf(e.getMessage()).contains(PASSWORD));
        }
    }

    @Test
    void wrongPasswordFailsWithoutLeakingIt() throws Exception {
        try (var srv = new PasswordServer()) {
            char[] password = "kriva-lozinka-555".toCharArray();
            var e = assertThrows(RuntimeException.class, () -> new PasswordBootstrap().installKey(srv.node(),
                    password, KEY));
            for (Throwable t = e; t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains("kriva-lozinka-555"), t.toString());
            }
            assertTrue(srv.commands.isEmpty());
            assertArrayEquals(new char["kriva-lozinka-555".length()], password);
        }
    }

    @Test
    void nonRootUserRejected() throws Exception {
        try (var srv = new PasswordServer()) {
            srv.uid = "1000\n";
            var e = assertThrows(IllegalArgumentException.class,
                    () -> new PasswordBootstrap().installKey(srv.node(), PASSWORD.toCharArray(), KEY));
            assertTrue(e.getMessage().contains("root"), e.getMessage());
            assertFalse(srv.commands.contains("bash -s"), "ništa se ne mijenja");
        }
    }

    @Test
    void unsupportedDistroRejectedBeforeChanges() throws Exception {
        try (var srv = new PasswordServer()) {
            srv.osRelease = "ID=centos\nVERSION_ID=\"7\"\n";
            var e = assertThrows(Distro.UnsupportedDistroException.class,
                    () -> new PasswordBootstrap().installKey(srv.node(), PASSWORD.toCharArray(), KEY));
            assertTrue(e.getMessage().contains("centos 7"), e.getMessage());
            assertFalse(srv.commands.contains("bash -s"), "ključ se ne upisuje na nepodržanu distribuciju");
        }
    }

    // ---- skripta upisa u pravom bashu ----

    private String runAppend(Path file) throws Exception {
        Process p = new ProcessBuilder("bash", "-s").redirectErrorStream(true).start();
        p.getOutputStream().write(PasswordBootstrap.appendScript(file.toString(), KEY)
                .getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return p.waitFor() + ":" + out;
    }

    @Test
    void appendScriptWritesSameBlockAsKeysStepAndKeepsForeignLines() throws Exception {
        String block = BootstrapRenderer.authorizedKeysBlock(List.of(KEY));
        // bez datoteke (i bez direktorija): samo blok, isti kakav piše korak KEYS (pa je KEYS poslije bez promjene)
        Path fresh = tmp.resolve("a/.ssh/authorized_keys");
        assertEquals("0:", runAppend(fresh));
        assertEquals(block, Files.readString(fresh));
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(fresh)));
        assertEquals("0:", runAppend(fresh));
        assertEquals(block, Files.readString(fresh), "drugi upis ne mijenja ništa");

        // tuđe linije ostaju, blok ide na kraj (i bez završnog prijeloma retka)
        Path foreign = tmp.resolve("b");
        Files.writeString(foreign, "ssh-ed25519 AAAAtudji admin@laptop");
        assertEquals("0:", runAppend(foreign));
        assertEquals("ssh-ed25519 AAAAtudji admin@laptop\n" + block, Files.readString(foreign));

        // postojeći spaas blok bez ključa: ključ ide prije završne oznake, ostalo ostaje
        Path existing = tmp.resolve("c");
        String before = "ssh-rsa AAAAprvi x\n# >>> spaas\nssh-ed25519 AAAAdrugi admin\n# <<< spaas\nssh-rsa AAAAzadnji y\n";
        Files.writeString(existing, before);
        assertEquals("0:", runAppend(existing));
        assertEquals("ssh-rsa AAAAprvi x\n# >>> spaas\nssh-ed25519 AAAAdrugi admin\n" + KEY
                + "\n# <<< spaas\nssh-rsa AAAAzadnji y\n", Files.readString(existing));

        // neispravan blok: izlaz 3, datoteka netaknuta
        Path broken = tmp.resolve("d");
        String bad = "# >>> spaas\nssh-ed25519 AAAA x\n";
        Files.writeString(broken, bad);
        assertTrue(runAppend(broken).startsWith(PasswordBootstrap.MALFORMED_BLOCK_EXIT + ":"));
        assertEquals(bad, Files.readString(broken));
    }
}
