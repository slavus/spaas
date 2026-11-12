package net.slavus.spaas.node;

import java.io.BufferedReader;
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

    /** Lokalni SSH prozor kanala toka: toliko neočitanog izlaza najviše čeka u heapu, dalje udaljena strana čeka. */
    static final long STREAM_WINDOW = 256 * 1024;
    private static final Duration STREAM_OPEN_TIMEOUT = Duration.ofSeconds(30);
    /** Koliko se nakon EOF-a toka čeka izlazni kod. */
    private static final Duration EXIT_WAIT = Duration.ofSeconds(5);

    @Override
    public LineStream stream(String command) {
        ChannelExec ch = null;
        try {
            ch = session.createExecChannel(wrap(streamScript(command)));
            org.apache.sshd.core.CoreModuleProperties.WINDOW_SIZE.set(ch, STREAM_WINDOW);
            // greške same skripte se odbacuju (naredba ih sama preusmjeri u stdout); nečitan stderr bi trošio prozor
            ch.setErr(java.io.OutputStream.nullOutputStream());
            ch.open().verify(STREAM_OPEN_TIMEOUT);
            return new SshLineStream(ch);
        } catch (IOException | RuntimeException e) {
            if (ch != null) {
                ch.close(true);
            }
            throw new IllegalStateException("Pokretanje toka naredbe nije uspjelo: " + command, e);
        }
    }

    /** Koliko sekundi stražar čeka nakon TERM-a prije KILL-a. */
    static final int STREAM_KILL_GRACE = 5;

    /**
     * Skripta oko naredbe toka koja jamči da je udaljeni proces ugašen kad tok završi (OpenSSH pri zatvaranju kanala
     * bez pty-ja procesu ne šalje signal):
     * <ul>
     *   <li>naredba radi u pozadini u vlastitoj sesiji ({@code setsid}, kad postoji), stdout i stderr zajedno;
     *   <li>stražar čita stdin kanala (preko kopije na fd 3, jer pozadinski proces u sh dobiva {@code /dev/null});
     *       EOF ili zatvaranje kanala, kao i signal ljusci, gase <b>cijelu sesiju naredbe</b>: TERM svima, do
     *       {@value #STREAM_KILL_GRACE} s čekanja, zatim KILL svima koji su ostali. Članovi sesije se nalaze u
     *       {@code /proc/<pid>/stat} (sid), pa se gase i potomci u drugoj grupi procesa (npr. plugin
     *       {@code docker compose}) i oni koji ignoriraju TERM;
     *   <li>kad naredba završi (sama ili na TERM), ljuska ugasi ostatak njezine sesije (stražar može biti prekinut
     *       prije KILL-a) i stražara te izlazi s kodom naredbe.
     * </ul>
     */
    static String streamScript(String command) {
        return "exec 3<&0\n"
                + "S=\n"
                + "command -v setsid >/dev/null 2>&1 && S=setsid\n"
                + "$S /bin/sh -c " + quote(command) + " </dev/null 3<&- 2>&1 &\n"
                + "p=$!\n"
                // članovi sesije $p (bez zombija); comm može sadržavati razmake, pa se reže do zadnje ')'. Čita se
                // kroz cat: gawk prekida rad kad datoteka iz popisa nestane (proces je završio u međuvremenu)
                + "sess() { cat /proc/[0-9]*/stat 2>/dev/null | awk -v s=\"$p\" '{ l = $0; sub(/^.*[)] /, \"\", l);"
                + " split(l, a, \" \"); if (a[4] == s && a[1] != \"Z\") print $1 }'; }\n"
                // $p još radi (nije zombi ni nestao): signal samo tada, da ne pogodi tuđi proces s istim PID-om
                + "d=\n"
                + "alive() { [ -z \"$d\" ] || return 1\n"
                + "  case \"$(sed 's/^.*[)] //' /proc/$p/stat 2>/dev/null)\" in ''|Z*) return 1;; esac; }\n"
                + "k() {\n"
                + "  alive && kill -TERM $p 2>/dev/null; for q in $(sess); do kill -TERM $q 2>/dev/null; done\n"
                + "  i=0\n"
                + "  while [ $i -lt " + STREAM_KILL_GRACE + " ] && { alive || [ -n \"$(sess)\" ]; }; do\n"
                + "    sleep 1; i=$((i+1))\n"
                + "  done\n"
                + "  alive && kill -KILL $p 2>/dev/null; for q in $(sess); do kill -KILL $q 2>/dev/null; done\n"
                + "}\n"
                + "w=\n"
                + "trap 'k; [ -n \"$w\" ] && kill $w 2>/dev/null; exit 143' HUP INT TERM\n"
                + "{ cat <&3 >/dev/null 2>&1; k; } >/dev/null 2>&1 &\n"
                + "w=$!\n"
                + "exec 3<&-\n"
                + "wait $p\n"
                + "s=$?\n"
                // naredba je završila (sama ili na TERM stražara): ostatak sesije (npr. potomak u drugoj grupi)
                // gasi i glavna ljuska, jer stražar može biti prekinut prije KILL-a
                + "d=1\n"
                + "k\n"
                + "kill $w 2>/dev/null\n"
                + "exit $s\n";
    }

    private static final class SshLineStream implements LineStream {
        private final ChannelExec ch;
        private final BufferedReader reader;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

        SshLineStream(ChannelExec ch) {
            this.ch = ch;
            this.reader = new BufferedReader(new java.io.InputStreamReader(ch.getInvertedOut(), StandardCharsets.UTF_8));
        }

        @Override
        public BufferedReader reader() {
            return reader;
        }

        /** Nakon EOF-a: poslužitelj je javio izlazni kod ili signal (inače je veza pukla). */
        @Override
        public boolean exitedNormally() {
            ch.waitFor(EnumSet.of(ClientChannelEvent.EXIT_STATUS, ClientChannelEvent.EXIT_SIGNAL,
                    ClientChannelEvent.CLOSED), EXIT_WAIT);
            return ch.getExitStatus() != null || ch.getExitSignal() != null;
        }

        /** Signal TERM sesiji, EOF na stdin (stražar gasi naredbu) i zatvaranje kanala; ne blokira. */
        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                if (ch.isOpen()) {
                    org.apache.sshd.common.util.buffer.Buffer buf = ch.getSession().createBuffer(
                            org.apache.sshd.common.SshConstants.SSH_MSG_CHANNEL_REQUEST, 32);
                    buf.putUInt(ch.getRecipient());
                    buf.putString("signal");
                    buf.putBoolean(false);
                    buf.putString("TERM");
                    ch.writePacket(buf);
                }
            } catch (IOException | RuntimeException e) {
                // poslužitelj ne mora podržavati signale; EOF i zatvaranje kanala ga ionako gase
            }
            try {
                ch.getInvertedIn().close();
            } catch (IOException | RuntimeException e) {
                // kanal je već zatvoren
            }
            ch.close(false);
            try {
                reader.close();
            } catch (IOException e) {
                // ništa
            }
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
