package net.slavus.spaas.tls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * {@link NodeExecutor} nad lokalnim {@code sh}: naredbe se stvarno izvode u privremenom direktoriju testa, pa se
 * ponašanje simbolickih linkova, {@code mv -T} i prava provjerava na pravom datotečnom sustavu. {@link #write}
 * izvodi istu ljusku kao SSH izvršitelj. Bilježi sve naredbe i stdin.
 */
class LocalShellExecutor implements NodeExecutor {

    final List<String> commands = new ArrayList<>();
    final List<byte[]> stdins = new ArrayList<>();

    @Override
    public ExecResult exec(String command, Duration timeout) {
        return exec(command, new byte[0], timeout);
    }

    @Override
    public ExecResult exec(String command, byte[] stdin, Duration timeout) {
        commands.add(command);
        if (stdin != null && stdin.length > 0) stdins.add(stdin.clone());
        try {
            Process p = new ProcessBuilder("sh", "-c", command).start();
            p.getOutputStream().write(stdin == null ? new byte[0] : stdin);
            p.getOutputStream().close();
            byte[] out = p.getInputStream().readAllBytes();
            byte[] err = p.getErrorStream().readAllBytes();
            if (!p.waitFor(30, TimeUnit.SECONDS)) throw new IllegalStateException("istek");
            return new ExecResult(p.exitValue(), new String(out, StandardCharsets.UTF_8),
                    new String(err, StandardCharsets.UTF_8));
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Kao {@code SshNodeExecutor.write}. */
    @Override
    public void write(String path, byte[] content, String mode) {
        String tmp = "'" + path + ".spaas-tmp'";
        String cmd = "umask 077; { cat > " + tmp + " && chmod " + mode + " " + tmp + " && mv " + tmp + " '" + path
                + "'; } || { rm -f " + tmp + "; exit 1; }";
        ExecResult r = exec(cmd, content, Duration.ofSeconds(30));
        if (!r.ok()) throw new IllegalStateException("Zapis datoteke " + path + " nije uspio: " + r.stderr().strip());
    }

    @Override
    public Optional<byte[]> read(String path) {
        try {
            return Optional.of(Files.readAllBytes(Path.of(path)));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new IllegalStateException("Čitanje datoteke " + path + " nije uspjelo: " + e.getMessage());
        }
    }

    @Override
    public void close() {}
}
