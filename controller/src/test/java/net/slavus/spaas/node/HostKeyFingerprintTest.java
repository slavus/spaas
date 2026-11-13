package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.init.InitOptions;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * install.sh šalje kontroleru otiske host ključeva iz {@code ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub}, a kontroler
 * ih uspoređuje s otiskom koji MINA izračuna za ključ koji edge ponudi: oba moraju biti isti niz za svaku vrstu ključa.
 */
class HostKeyFingerprintTest {

    @TempDir Path tmp;

    static boolean hasSshKeygen() {
        for (String dir : List.of("/usr/bin", "/bin", "/usr/local/bin")) {
            if (Files.isExecutable(Path.of(dir, "ssh-keygen"))) return true;
        }
        return false;
    }

    static String run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(
                ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    @ParameterizedTest
    @ValueSource(strings = {"ed25519", "ecdsa", "rsa"})
    void minaFingerprintEqualsSshKeygen(String type) throws Exception {
        assumeTrue(hasSshKeygen(), "ssh-keygen nije instaliran");
        Path key = tmp.resolve("ssh_host_" + type + "_key");
        run("ssh-keygen", "-q", "-t", type, "-N", "", "-f", key.toString());

        String expected = run("ssh-keygen", "-lf", key + ".pub").split("\\s+")[1];
        String line = Files.readString(key.resolveSibling(key.getFileName() + ".pub")).strip();

        assertTrue(expected.startsWith("SHA256:"), expected);
        assertEquals(expected, SshNodeExecutor.fingerprint(InitOptions.parseHostKey(line)));
    }
}
