package net.slavus.spaas.testsupport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.node.SshKeys;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;

/**
 * Ugrađeni SSH poslužitelj za testove: bilježi svaki javni ključ koji klijent ponudi i svaki pokušaj lozinkom.
 * Javni ključevi se prihvaćaju; svaka naredba ispiše "ok" i završi kodom {@link #exitCode}.
 */
public final class RecordingSshServer implements AutoCloseable {

    private final SshServer server;
    private final KeyPair hostKey;
    private final List<PublicKey> offeredKeys = new CopyOnWriteArrayList<>();
    private final AtomicInteger passwordAttempts = new AtomicInteger();
    private volatile int exitCode;

    public RecordingSshServer(int exitCode) throws IOException {
        this.exitCode = exitCode;
        this.hostKey = SshKeys.generateEd25519();
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(KeyPairProvider.wrap(hostKey));
        server.setPublickeyAuthenticator((user, key, session) -> {
            offeredKeys.add(key);
            return true;
        });
        server.setPasswordAuthenticator((user, password, session) -> {
            passwordAttempts.incrementAndGet();
            return false;
        });
        server.setKeyboardInteractiveAuthenticator(null);
        server.setCommandFactory((channel, command) -> new FixedCommand());
        server.start();
    }

    public int port() {
        return server.getPort();
    }

    public PublicKey hostPublicKey() {
        return hostKey.getPublic();
    }

    public List<PublicKey> offeredKeys() {
        return List.copyOf(offeredKeys);
    }

    public int passwordAttempts() {
        return passwordAttempts.get();
    }

    @Override
    public void close() throws IOException {
        server.stop(true);
    }

    private final class FixedCommand implements Command {
        private OutputStream out;
        private ExitCallback exit;

        @Override
        public void setExitCallback(ExitCallback callback) {
            this.exit = callback;
        }

        @Override
        public void setInputStream(InputStream in) {}

        @Override
        public void setOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void setErrorStream(OutputStream err) {}

        @Override
        public void start(ChannelSession channel, Environment env) throws IOException {
            out.write("ok\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            exit.onExit(exitCode);
        }

        @Override
        public void destroy(ChannelSession channel) {}
    }
}
