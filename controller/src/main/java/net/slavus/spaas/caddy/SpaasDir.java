package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Datoteke u {@code <host /etc/caddy>/spaas/}. Taj direktorij može mijenjati i korisnikov kontejner, a spaas u njemu
 * radi kao root na gatewayu, pa opći {@link NodeExecutor#read} i {@link NodeExecutor#write} nisu sigurni: slijede
 * simboličke veze. Ovdje naredba uđe u direktorij, provjeri gdje je i dalje koristi samo relativna imena; čita samo
 * običnu datoteku, a piše u novu datoteku nepredvidiva imena koju zatim preimenuje.
 */
final class SpaasDir {

    static final String NAME = "spaas";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final long MAX_FILE = 4L * 1024 * 1024;
    private static final int MISSING = 44;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String ENTER = "cd -P -- \"$conf\" && p=$(pwd -P) && [ ! -L " + NAME + " ] && "
            + "{ [ -d " + NAME + " ] || mkdir -m 0755 " + NAME + "; } && cd -P " + NAME
            + " && [ \"$(pwd -P)\" = \"${p%/}/" + NAME + "\" ] || exit 45; ";
    /** Čitanje ne stvara direktorij. */
    private static final String EXISTS = "cd -P -- \"$conf\" || exit 45; [ -e " + NAME + " ] || [ -L " + NAME
            + " ] || exit " + MISSING + "; ";
    /** Otvorena datoteka mora biti baš ta (veza podmetnuta nakon provjere vodi na drugu putanju). */
    private static final String READ = "[ -e \"$name\" ] || [ -L \"$name\" ] || exit " + MISSING + "; "
            + "[ -f \"$name\" ] && [ ! -L \"$name\" ] || exit 45; exec 3<\"$name\" || exit 45; "
            + "[ \"$(readlink /proc/self/fd/3)\" = \"$(pwd -P)/$name\" ] || exit 45; cat <&3";
    private static final String WRITE = "umask 077; set -C; exec 4>\"$tmp\" || exit 45; "
            + "cat >&4 && chmod \"$mode\" /proc/self/fd/4 && { [ -z \"$uid\" ] || chown \"$uid\" /proc/self/fd/4; } && "
            + "mv -f -T -- \"$tmp\" \"$name\" || { rm -f -- \"$tmp\"; exit 45; }";

    private SpaasDir() {}

    /** Sadržaj datoteke; prazno kad je nema. Simbolička veza i sve što nije obična datoteka je greška. */
    static Optional<byte[]> read(NodeExecutor ex, String conf, String name) {
        ExecResult r = ex.exec("op=read conf=" + quote(conf) + " name=" + quote(name) + "; " + EXISTS + ENTER + READ,
                TIMEOUT, MAX_FILE);
        if (r.exitCode() == MISSING) return Optional.empty();
        if (!r.ok()) throw failure("nije moguće pročitati", conf, name);
        return Optional.of(r.stdout().getBytes(StandardCharsets.UTF_8));
    }

    /** Zapisuje datoteku ({@code uid}: vlasnik, null: korisnik veze); direktorij stvara ako ga nema. */
    static void write(NodeExecutor ex, String conf, String name, byte[] content, String mode, Integer uid) {
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        ExecResult r = ex.exec("op=write conf=" + quote(conf) + " name=" + quote(name) + " mode=" + quote(mode)
                + " uid=" + (uid == null ? "" : uid) + " tmp=.spaas-" + HexFormat.of().formatHex(random) + "; "
                + ENTER + WRITE, content, TIMEOUT);
        if (!r.ok()) throw failure("nije moguće zapisati", conf, name);
    }

    private static IllegalStateException failure(String what, String conf, String name) {
        return new IllegalStateException("Datoteku " + conf + "/" + NAME + "/" + name + " " + what + " (provjeri da "
                + NAME + " nije simbolička veza i da korisnik spaasa ima prava)");
    }
}
