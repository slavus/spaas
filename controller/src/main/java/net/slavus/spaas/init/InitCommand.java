package net.slavus.spaas.init;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.List;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.JGitConfigIsolation;

/**
 * Ulazna točka: {@code spaas init ...} inicijalizira klaster ({@link ClusterInit}, bez podizanja Quarkusa),
 * {@code spaas keygen} stvara SSH ključ kontrolera (install.sh), {@code spaas breakglass-reset} nova lozinka
 * breakglassa; bilo što drugo pokreće poslužitelj.
 *
 * <p>{@code init} je ponovljiv: postojeći SSH ključ se ponovno koristi (operater ga najprije mora dodati kao deploy
 * key), a ako repo već ima {@code cluster.yml}, ništa se ne mijenja.
 */
@QuarkusMain
public class InitCommand implements QuarkusApplication {

    static final String BREAKGLASS_RESET = "breakglass-reset";
    static final String KEYGEN = "keygen";

    /** Dohvat host ključa SSH poslužitelja (u testu zamjenjiv). */
    @FunctionalInterface
    public interface HostKeyProbe {
        PublicKey probe(String host, int port);
    }

    /** MINA SSHD bez BouncyCastle providera (vidi application.properties); BC ostaje samo za Argon2. */
    static final String SSHD_BC_ENABLED = "org.apache.sshd.security.provider.BC.enabled";

    public static void main(String... args) {
        if (System.getProperty(SSHD_BC_ENABLED) == null) System.setProperty(SSHD_BC_ENABLED, "false");
        // JGit bez ~/.gitconfig i ~/.config/jgit/config (u kontejneru HOME=/, nema se kamo spremiti)
        JGitConfigIsolation.install();
        if (args.length > 0 && "init".equals(args[0])) {
            Path keysDir = Path.of(setting("spaas.keys-dir", "SPAAS_KEYS_DIR", "/data/keys"));
            Path stateDir = Path.of(setting("spaas.state-dir", "SPAAS_STATE_DIR", "/data/state"));
            System.exit(init(Arrays.asList(args), keysDir, stateDir, SshNodeExecutor::probeHostPublicKey, System.out));
        }
        if (args.length > 0 && KEYGEN.equals(args[0])) {
            if (args.length > 1) {
                System.out.println("Upotreba: spaas " + KEYGEN);
                System.exit(2);
            }
            System.exit(keygen(Path.of(setting("spaas.keys-dir", "SPAAS_KEYS_DIR", "/data/keys")), System.out));
        }
        if (args.length > 0 && BREAKGLASS_RESET.equals(args[0])) {
            if (args.length > 1) {
                System.out.println("Upotreba: spaas " + BREAKGLASS_RESET);
                System.exit(2);
            }
            Path keysDir = Path.of(setting("spaas.keys-dir", "SPAAS_KEYS_DIR", "/data/keys"));
            Path stateDir = Path.of(setting("spaas.state-dir", "SPAAS_STATE_DIR", "/data/state"));
            System.exit(breakglassReset(stateDir, keysDir, System.out));
        }
        Quarkus.run(InitCommand.class, args);
    }

    @Override
    public int run(String... args) {
        Quarkus.waitForExit();
        return 0;
    }

    private static String setting(String property, String env, String fallback) {
        String v = System.getProperty(property);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? fallback : v;
    }

    /**
     * Izvodi {@code init} ({@link ClusterInit}); vraća izlazni kod (0 uspjeh, 2 neispravni argumenti, 3 repo nije
     * dostupan, 5 repo već ima tuđi klaster, 6 repo ima klaster koji je pushao ovaj kontroler, 7 host ključ git
     * poslužitelja ili edgea nije zadan, 1 ostalo). {@code args[0]} je {@code "init"}. Uz {@code --write-caddyfile}
     * početni Caddyfile ide i u tu datoteku (install.sh ga daje Caddyju).
     */
    public static int init(List<String> args, Path keysDir, Path stateDir, HostKeyProbe probe, PrintStream out) {
        InitOptions opts;
        try {
            opts = InitOptions.parse(args.subList(1, args.size()));
        } catch (IllegalArgumentException e) {
            out.println("Greška: " + e.getMessage());
            out.println(InitOptions.USAGE);
            return 2;
        }
        ClusterInit.Result r = ClusterInit.run(opts, keysDir, stateDir, probe, out);
        if (r.exit() == ClusterInit.EXIT_OK && opts.caddyfileOut() != null) {
            try {
                Path f = Path.of(opts.caddyfileOut());
                if (f.getParent() != null) Files.createDirectories(f.getParent());
                Files.writeString(f, r.caddyfile(), StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException e) {
                out.println("Greška: početni Caddyfile nije zapisan u " + opts.caddyfileOut() + ": " + e.getMessage());
                return 1;
            }
        }
        // 5 tuđi klaster, 6 klaster ovog kontrolera (install.sh nastavlja samo na 6), 7 host ključ nije zadan
        return r.exit();
    }

    /**
     * {@code spaas keygen}: SSH ključ kontrolera ({@code <keys-dir>/id_ed25519}, 0600) ako ga nema; na {@code out}
     * ide samo javni ključ u jednom retku (install.sh ga upisuje u {@code authorized_keys} roota).
     */
    public static int keygen(Path keysDir, PrintStream out) {
        try {
            Files.createDirectories(keysDir);
            out.println(ClusterInit.ensureSshKey(keysDir.resolve("id_ed25519"), null));
            return 0;
        } catch (IOException | RuntimeException e) {
            System.err.println("Greška: " + e.getMessage());
            return 1;
        }
    }

    /**
     * {@code spaas breakglass-reset}: bez Quarkusa, izravno nad {@code <state-dir>/spaas.db}. Nova lozinka računa
     * breakglass ispisuje se jednom na {@code out}; TOTP i sesije breakglassa se brišu, a audit dobiva
     * {@code breakglass resetiran}. Vraća izlazni kod (0 uspjeh).
     */
    public static int breakglassReset(Path stateDir, Path keysDir, PrintStream out) {
        Path db = stateDir.resolve("spaas.db");
        if (!Files.isRegularFile(db)) {
            out.println("Greška: baza " + db + " ne postoji (kontroler još nije pokrenut ili je SPAAS_STATE_DIR"
                    + " pogrešan).");
            return 1;
        }
        try {
            org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + db);
            // kontroler koji radi može držati bazu zaključanom: čekaj umjesto odmah SQLITE_BUSY
            ds.setBusyTimeout(10_000);
            String password = Breakglass.reset(ds, keysDir);
            out.println("Nova lozinka računa breakglass: " + password);
            out.println("Lozinka se ne sprema nigdje; zapiši je sada. TOTP i sesije breakglassa su obrisani.");
            return 0;
        } catch (RuntimeException e) {
            out.println("Greška: " + rootMessage(e));
            return 1;
        }
    }

    /** Apsolutna putanja bez {@code ..} i bez praznih ili {@code .} dijelova; sam {@code /} nije dopušten. */
    public static boolean isValidBasePath(String p) {
        return InitOptions.isValidBasePath(p);
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t == e ? String.valueOf(e.getMessage()) : e.getMessage() + " (" + t.getMessage() + ")";
    }
}
