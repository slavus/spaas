package net.slavus.spaas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code dev/release/image-state.sh <ref> <sha>} (release.yml i dev/release/release-images.sh): je li tag spaas-node/spaas-caddy već
 * objavljen i iz kojeg konteksta. Samo jasno „nema ga“ je {@code absent}; svaka druga greška registryja ruši izdanje
 * (fail closed), da se nepromjenjiv tag nikad ne prepiše.
 */
class ReleaseScriptsTest {

    static final Path SCRIPT = Path.of("..", "dev", "release", "image-state.sh").toAbsolutePath();
    static final String SHA = "a".repeat(64);

    @TempDir
    Path tmp;

    record Out(int code, String stdout, String stderr) {}

    /** Lažni docker: {@code imagetools inspect} ispiše {@code out} (stdout ili stderr) i izađe s {@code code}. */
    private Out run(String dockerBody, String... args) throws Exception {
        Path docker = tmp.resolve("docker");
        Files.writeString(docker, "#!/bin/sh\n" + dockerBody);
        docker.toFile().setExecutable(true);
        String[] cmd = new String[args.length + 2];
        cmd[0] = "sh";
        cmd[1] = SCRIPT.toString();
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("PATH", tmp + ":" + System.getenv("PATH"));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Out(p.waitFor(), out.strip(), err);
    }

    private static String index(String label) {
        String l = label == null ? "{}" : "{\"net.slavus.spaas.context-sha256\":\"" + label + "\"}";
        return "cat <<'EOF'\n{\"linux/amd64\":{\"config\":{\"Labels\":" + l + "}},"
                + "\"linux/arm64\":{\"config\":{\"Labels\":" + l + "}}}\nEOF\n";
    }

    @Test
    void sameContextLabelIsSame() throws Exception {
        Out o = run(index(SHA), "ghcr.io/slavus/spaas-node:0.6.0", SHA);
        assertEquals(new Out(0, "same", ""), o);
    }

    @Test
    void otherOrMissingLabelIsDifferent() throws Exception {
        assertEquals("different", run(index("b".repeat(64)), "x/spaas-node:1", SHA).stdout());
        assertEquals("different", run(index(null), "x/spaas-node:1", SHA).stdout());
        // jedna arhitektura s drugim sha
        String mixed = "cat <<'EOF'\n{\"linux/amd64\":{\"config\":{\"Labels\":{\"net.slavus.spaas.context-sha256\":\""
                + SHA + "\"}}},\"linux/arm64\":{\"config\":{\"Labels\":{}}}}\nEOF\n";
        assertEquals("different", run(mixed, "x/spaas-node:1", SHA).stdout());
        // image s jednom arhitekturom (bez indeksa)
        String single = "echo '{\"config\":{\"Labels\":{\"net.slavus.spaas.context-sha256\":\"" + SHA + "\"}}}'\n";
        assertEquals("same", run(single, "x/spaas-node:1", SHA).stdout());
    }

    @Test
    void onlyClearNotFoundIsAbsent() throws Exception {
        for (String msg : new String[] {"ERROR: x/spaas-node:1: not found",
                "ERROR: MANIFEST_UNKNOWN: manifest unknown"}) {
            assertEquals(new Out(0, "absent", ""), run("echo '" + msg + "' >&2; exit 1\n", "x/spaas-node:1", SHA));
        }
        // "not found" mora biti o tom imageu, ne npr. o samom dockeru
        for (String msg : new String[] {"ERROR: 503 Service Unavailable", "dial tcp: i/o timeout",
                "ERROR: failed to authorize: 403 Forbidden", "sh: docker: not found",
                "ERROR: x/other:1: not found"}) {
            Out o = run("echo '" + msg + "' >&2; exit 1\n", "x/spaas-node:1", SHA);
            assertEquals(1, o.code(), msg);
            assertEquals("", o.stdout(), msg);
            assertTrue(o.stderr().contains(msg), o.stderr());
        }
        // prvo izdanje (paket još ne postoji, GHCR odgovara 403/denied): samo uz izričitu zastavicu
        assertEquals("absent", run("echo 'ERROR: failed to authorize: 403 Forbidden' >&2; exit 1\n",
                "--first-release", "x/spaas-node:1", SHA).stdout());
        // i tada samo prava greška ovlasti, ne bilo koji broj 403 u tekstu
        assertEquals(1, run("echo 'ERROR: dial tcp 10.0.0.1:4030: i/o timeout' >&2; exit 1\n",
                "--first-release", "x/spaas-node:1", SHA).code());
    }

    @Test
    void invalidArgumentsRefused() throws Exception {
        assertEquals(2, run("exit 0\n", "x/spaas-node:1", "nije-sha").code());
        assertEquals(2, run("exit 0\n", "x/spaas-node:1; rm -rf /", SHA).code());
    }
}
