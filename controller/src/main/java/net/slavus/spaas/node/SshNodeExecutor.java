package net.slavus.spaas.node;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.NodeConfig;
import org.apache.sshd.client.SshClient;
import java.util.function.Consumer;
import org.apache.sshd.client.auth.UserAuthFactory;
import org.apache.sshd.client.auth.keyboard.UserAuthKeyboardInteractiveFactory;
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;

public class SshNodeExecutor implements NodeExecutor {

    private static final Pattern MODE = Pattern.compile("^[0-7]{3,4}$");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    /** Izlazni kod koji {@link #read} koristi za "datoteka ne postoji". */
    private static final int MISSING = 44;

    private final SshClient client;
    private final ClientSession session;

    public SshNodeExecutor(NodeConfig node, KeyPair key) {
        this(node, List.of(UserAuthPublicKeyFactory.INSTANCE), s -> s.addPublicKeyIdentity(key), s -> {});
    }

    /**
     * Jednokratna prijava lozinkom (čarobnjak za novi node: samo za upis ključa {@code spaas-control}). Host ključ
     * se strogo provjerava prema {@code node.hostKey()} prije slanja lozinke; nudi se samo lozinka (i
     * keyboard-interactive s istom lozinkom), nikad ključevi. MINA traži lozinku kao {@code String}: on postoji
     * samo za vrijeme prijave i nakon nje se miče iz sesije; {@code password} briše pozivatelj. Lozinka nije ni u
     * jednoj poruci greške.
     */
    public static SshNodeExecutor withPassword(NodeConfig node, char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("Nedostaje lozinka");
        }
        String[] held = {new String(password)};
        return new SshNodeExecutor(node,
                List.of(UserAuthPasswordFactory.INSTANCE, UserAuthKeyboardInteractiveFactory.INSTANCE),
                s -> s.addPasswordIdentity(held[0]),
                s -> {
                    s.removePasswordIdentity(held[0]);
                    held[0] = null;
                });
    }

    private SshNodeExecutor(NodeConfig node, List<UserAuthFactory> auth, Consumer<ClientSession> identity,
            Consumer<ClientSession> afterAuth) {
        int port = node.sshPort() == 0 ? 22 : node.sshPort();
        String user = node.sshUser() == null ? "root" : node.sshUser();
        String expected = node.hostKey();
        var seen = new AtomicReference<String>();
        var rejected = new AtomicReference<Boolean>(false);

        client = isolatedClient();
        client.setUserAuthFactories(auth);
        client.setServerKeyVerifier((s, addr, serverKey) -> {
            String actual = fingerprint(serverKey);
            seen.set(actual);
            boolean ok = expected != null && expected.equals(actual);
            if (!ok) {
                rejected.set(true);
            }
            return ok;
        });
        client.start();
        ClientSession opened = null;
        try {
            opened = client.connect(user, node.address(), port)
                    .verify(CONNECT_TIMEOUT)
                    .getSession();
            identity.accept(opened);
            try {
                opened.auth().verify(CONNECT_TIMEOUT);
            } finally {
                afterAuth.accept(opened);
            }
            session = opened;
        } catch (IOException | RuntimeException e) {
            client.stop();
            if (rejected.get()) {
                throw new HostKeyMismatchException(String.valueOf(expected), seen.get());
            }
            throw new IllegalStateException(
                    "SSH povezivanje na " + node.name() + " (" + node.address() + ":" + port + ") nije uspjelo", e);
        }
    }

    /**
     * Klijent koji nudi samo identitete dodane izravno sesiji: ne čita {@code ~/.ssh/config} ni
     * {@code ~/.ssh/id_*}, ne koristi ssh-agent i pokušava samo prijavu javnim ključem.
     */
    private static SshClient isolatedClient() {
        SshClient c = SshClient.setUpDefaultClient();
        c.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        c.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        c.setAgentFactory(null);
        c.setUserAuthFactories(List.of(UserAuthPublicKeyFactory.INSTANCE));
        return c;
    }

    /** Vraća otisak host ključa bez prijave (ne šalje nikakve vjerodajnice). */
    public static String probeHostKey(String address, int port) {
        return fingerprint(probeHostPublicKey(address, port));
    }

    /** Vraća host ključ poslužitelja bez prijave (ne šalje nikakve vjerodajnice). */
    public static PublicKey probeHostPublicKey(String address, int port) {
        var seen = new AtomicReference<PublicKey>();
        try (SshClient c = isolatedClient()) {
            c.setServerKeyVerifier((s, addr, serverKey) -> {
                seen.set(serverKey);
                return true;
            });
            c.start();
            try {
                var session = c.connect("probe", address, port).verify(CONNECT_TIMEOUT).getSession();
                // Razmjena ključeva završava prije autentikacije; autentikaciju namjerno ne pokrećemo.
                long deadline = System.nanoTime() + CONNECT_TIMEOUT.toNanos();
                while (seen.get() == null && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                session.close(true);
            } finally {
                c.stop();
            }
        } catch (IOException e) {
            throw new IllegalStateException("Dohvat host ključa s " + address + ":" + port + " nije uspio", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dohvat host ključa prekinut", e);
        }
        if (seen.get() == null) {
            throw new IllegalStateException("Poslužitelj " + address + ":" + port + " nije predstavio host ključ");
        }
        return seen.get();
    }

    /** Otisak u formatu {@code SHA256:...}, kao u {@code nodes/<n>.yml}. */
    public static String fingerprint(PublicKey key) {
        return KeyUtils.getFingerPrint(BuiltinDigests.sha256, key);
    }

    @Override
    public ExecResult exec(String command, Duration timeout) {
        return exec(command, new byte[0], timeout);
    }

    @Override
    public ExecResult exec(String command, byte[] stdin, Duration timeout) {
        return run(command, stdin, timeout, new ByteArrayOutputStream());
    }

    @Override
    public ExecResult exec(String command, Duration timeout, long maxOutput) {
        LimitedOutputStream out = new LimitedOutputStream(maxOutput);
        try {
            return run(command, new byte[0], timeout, out);
        } catch (RuntimeException e) {
            if (out.exceeded()) throw new OutputTooLargeException(maxOutput);
            throw e;
        }
    }

    /**
     * Izlaz koji prestaje primati podatke iznad granice: pisanje baca {@link IOException}, a MINA tada zatvara kanal
     * (udaljena naredba dobiva SIGPIPE), pa se ostatak ne čita u heap.
     */
    static final class LimitedOutputStream extends ByteArrayOutputStream {
        private final long limit;
        private volatile boolean exceeded;
        /** Zatvara kanal čim granica prijeđe (bez čekanja roka naredbe). */
        volatile Runnable onExceeded = () -> {};

        LimitedOutputStream(long limit) {
            this.limit = limit;
        }

        boolean exceeded() {
            return exceeded;
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            if (exceeded || size() + (long) len > limit) {
                if (!exceeded) {
                    exceeded = true;
                    onExceeded.run();
                }
                throw new java.io.UncheckedIOException(new IOException("izlaz veći od " + limit + " bajtova"));
            }
            super.write(b, off, len);
        }

        @Override
        public synchronized void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }
    }

    private ExecResult run(String command, byte[] stdin, Duration timeout, ByteArrayOutputStream out) {
        var err = new ByteArrayOutputStream();
        try (ChannelExec ch = session.createExecChannel(wrap(command))) {
            ch.setOut(out);
            ch.setErr(err);
            ch.setIn(new ByteArrayInputStream(stdin == null ? new byte[0] : stdin));
            if (out instanceof LimitedOutputStream l) l.onExceeded = () -> ch.close(true);
            ch.open().verify(timeout);
            var events = ch.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), timeout);
            if (out instanceof LimitedOutputStream l && l.exceeded()) {
                ch.close(true);
                throw new OutputTooLargeException(l.limit);
            }
            if (events.contains(ClientChannelEvent.TIMEOUT)) {
                throw new IllegalStateException("Naredba nije završila u roku od " + timeout + ": " + command);
            }
            Integer code = ch.getExitStatus();
            return new ExecResult(
                    code == null ? -1 : code,
                    out.toString(StandardCharsets.UTF_8),
                    err.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Izvršavanje naredbe nije uspjelo: " + command, e);
        }
    }

    @Override
    public void write(String path, byte[] content, String mode) {
        if (mode == null || !MODE.matcher(mode).matches()) {
            throw new IllegalArgumentException("Neispravan mod datoteke (očekuje se oktalno, npr. 600): " + mode);
        }
        String tmp = quote(path + ".spaas-tmp");
        String dst = quote(path);
        // umask 077: privremena datoteka nikad nije čitljiva drugima, ni prije chmod-a.
        String cmd = "umask 077; { cat > " + tmp + " && chmod " + mode + " " + tmp + " && mv " + tmp + " " + dst
                + "; } || { rm -f " + tmp + "; exit 1; }";
        ExecResult r = exec(cmd, content, Duration.ofSeconds(60));
        if (!r.ok()) {
            throw new IllegalStateException("Zapis datoteke " + path + " nije uspio: " + r.stderr().trim());
        }
    }

    @Override
    public Optional<byte[]> read(String path) {
        String p = quote(path);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try (ChannelExec ch = session.createExecChannel(wrap("if [ -e " + p + " ]; then cat " + p + "; else exit "
                + MISSING + "; fi"))) {
            ch.setOut(out);
            ch.setErr(err);
            ch.setIn(new ByteArrayInputStream(new byte[0]));
            ch.open().verify(Duration.ofSeconds(30));
            var events = ch.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), Duration.ofSeconds(60));
            if (events.contains(ClientChannelEvent.TIMEOUT)) {
                throw new IllegalStateException("Čitanje datoteke " + path + " nije završilo u roku");
            }
            Integer code = ch.getExitStatus();
            if (code != null && code == MISSING) {
                return Optional.empty();
            }
            if (code == null || code != 0) {
                throw new IllegalStateException(
                        "Čitanje datoteke " + path + " nije uspjelo: " + err.toString(StandardCharsets.UTF_8).trim());
            }
            return Optional.of(out.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("Čitanje datoteke " + path + " nije uspjelo", e);
        }
    }

    /**
     * Naredba za kanal exec: sshd je predaje login shellu korisnika ({@code <shell> -c <niz>}), a to može biti i
     * fish (ne POSIX). Zato se svaka naredba izvodi kao {@code /bin/sh -c '<naredba>'}, s navodnicima koji vrijede u
     * sh, bashu i fishu ({@link #portableQuote}).
     */
    static String wrap(String command) {
        return "/bin/sh -c " + portableQuote(command);
    }

    /**
     * Jednostruki navodnici koji su jednaki u sh, bashu i fishu: {@code '} postaje {@code '"'"'}, a {@code \} postaje
     * {@code '"\\"'} (fish u jednostrukim navodnicima tumači {@code \'} i {@code \\}; izvan njih, u dvostrukim
     * navodnicima, {@code "\\"} je u svima jedna obrnuta kosa crta).
     */
    static String portableQuote(String s) {
        StringBuilder b = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') {
                b.append("'\"'\"'");
            } else if (c == '\\') {
                b.append("'\"\\\\\"'");
            } else {
                b.append(c);
            }
        }
        return b.append('\'').toString();
    }

    static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    @Override
    public void close() {
        try {
            session.close(true);
        } finally {
            client.stop();
        }
    }
}
