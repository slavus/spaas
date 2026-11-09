package net.slavus.spaas.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Naredba s kontrolera ide kroz {@code /bin/sh -c '<naredba>'} bez obzira na login shell korisnika na nodeu: sshd je
 * predaje login shellu ({@code <shell> -c <niz>}), pa navodnici omota moraju vrijediti u sh, bashu i fishu. Test
 * glumi sshd: omot izvodi svakim od tih shellova i uspoređuje izlaz s izravnim {@code sh -c}.
 */
class ShellWrapTest {

    private static final List<String> COMMANDS = List.of(
            "echo 'jednostruki' \"dvostruki\" it's",
            "printf '%s\\n' 'a\\b' \"c\\\\d\" e\\\\f",
            "x=1; { echo \"u bloku $x\"; }; echo kraj",
            "if [ -e /nema ]; then echo da; else echo ne; fi",
            "for i in 1 2; do\n  echo \"red $i\"\ndone",
            "echo \"$HOME\" | wc -c >/dev/null && echo '$HOME ostaje doslovno'",
            "umask 077; { cat > /dev/null && echo ok; } || { echo greška; exit 1; }",
            "echo 'navodnik '\"'\"' u sredini' ; echo zadnji\\\\");

    @ParameterizedTest
    @ValueSource(strings = {"sh", "bash", "fish"})
    void wrappedCommandRunsTheSameUnderEveryLoginShell(String shell) throws Exception {
        assumeTrue(onPath(shell), shell + " nije dostupan");
        for (String c : COMMANDS) {
            String want = run(List.of("/bin/sh", "-c", c));
            assertEquals(want, run(List.of(shell, "-c", SshNodeExecutor.wrap(c))), shell + ": " + c);
        }
    }

    /** Testni SSH poslužitelji vraćaju izvornu naredbu iz omota. */
    @org.junit.jupiter.api.Test
    void unwrapReturnsOriginalCommand() {
        for (String c : COMMANDS) {
            assertEquals(c, net.slavus.spaas.testsupport.ShellCommands.unwrap(SshNodeExecutor.wrap(c)));
        }
    }

    private static String run(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(20, TimeUnit.SECONDS)) throw new AssertionError("istek: " + cmd);
        return p.exitValue() + ":" + out;
    }

    private static boolean onPath(String tool) {
        return Stream.of(System.getenv("PATH").split(":")).anyMatch(d -> Files.isExecutable(Path.of(d, tool)));
    }
}
