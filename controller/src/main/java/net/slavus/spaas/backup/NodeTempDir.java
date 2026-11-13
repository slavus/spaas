package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import org.jboss.logging.Logger;

/**
 * Privatni privremeni direktorij (0700) na hostu noda za tajne koje restic treba samo za jedno pokretanje
 * (administratorske vjerodajnice, lozinka repozitorija): po mogućnosti u RAM-u ({@code /dev/shm}), inače
 * {@code /tmp}. Ime je nasumično s kontrolera ({@code spaas-<vrsta>.<hex>}), pa {@code mkdir} (bez {@code -p}) ne
 * može preuzeti postojeći direktorij, a brisanje zna putanju i kad stvaranje nije uspjelo. Dijele ga održavanje
 * restica ({@link ResticMaintenance}) i vraćanje kopije na drugi node ({@link RestoreService}).
 */
public final class NodeTempDir {

    static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** Mogući roditelji privremenog direktorija, redom (RAM pa disk). */
    static final List<String> PARENTS = List.of("/dev/shm", "/tmp");
    private static final Pattern NAME = Pattern.compile("^spaas-[a-z]+\\.[a-z0-9]+$");
    private static final Logger LOG = Logger.getLogger(NodeTempDir.class);

    private NodeTempDir() {}

    /** {@code spaas-<kind>.<32 hex>}. */
    public static String randomName(String kind) {
        byte[] b = new byte[16];
        // bez statičkog SecureRandom: native image inicijalizira klasu pri buildu (zapečeno sjeme)
        new SecureRandom().nextBytes(b);
        return "spaas-" + kind + "." + HexFormat.of().formatHex(b);
    }

    public static void validate(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalStateException("Neispravno ime privremenog direktorija: " + name);
        }
    }

    /** Stvara direktorij ({@code umask 077}, {@code mkdir -m 700}) i vraća njegovu putanju. */
    public static String create(NodeExecutor ex, String name, String where) {
        validate(name);
        ExecResult r = ex.exec("umask 077 && for b in " + String.join(" ", PARENTS) + "; do"
                + " if mkdir -m 700 \"$b\"/" + name + " 2>/dev/null; then echo \"$b\"/" + name + "; exit 0; fi;"
                + " done; exit 1", TIMEOUT);
        String dir = r.stdout().strip();
        if (!r.ok() || PARENTS.stream().noneMatch(p -> dir.equals(p + "/" + name))) {
            throw new IllegalStateException("Privremeni direktorij na " + where + " nije napravljen"
                    + (r.stderr().isBlank() ? "" : ": " + r.stderr().strip()));
        }
        return dir;
    }

    /** Briše direktorij pod svim mogućim roditeljima; neuspjeh se samo logira. Ne baca. */
    public static void remove(NodeExecutor ex, String name, String where) {
        if (name == null || !NAME.matcher(name).matches()) {
            return;
        }
        String paths = String.join(" ", PARENTS.stream().map(p -> quote(p + "/" + name)).toList());
        try {
            ExecResult r = ex.exec("rm -rf -- " + paths, TIMEOUT);
            if (!r.ok()) {
                LOG.errorf("Brisanje privremenog direktorija %s na %s nije uspjelo: %s", name, where,
                        r.stderr().strip());
            }
        } catch (RuntimeException e) {
            LOG.errorf("Brisanje privremenog direktorija %s na %s nije uspjelo: %s", name, where, e.getMessage());
        }
    }
}
