package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.function.Supplier;
import net.slavus.spaas.backup.NodeTempDir;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;

/**
 * {@code <cmd> pull <kontejner>} na nodeu. Za privatni registry vjerodajnice idu samo u {@code config.json} (0600) u
 * privremenom direktoriju ({@link NodeTempDir}, po mogućnosti {@code /dev/shm}) koji vrijedi za tu jednu naredbu
 * ({@code DOCKER_CONFIG=<dir>}) i briše se u {@code finally}, i kad pull ne uspije. Lozinka nije ni u naredbi ni u
 * poruci koraka; na nodeu ne ostaje nakon posla.
 */
public final class RegistryPull {

    static final Duration TIMEOUT = Duration.ofMinutes(30);
    /** Zaostali direktoriji vjerodajnica (pad kontrolera ili SSH-a usred pulla) stariji od ovoga se brišu. */
    static final int STALE_MINUTES = 60;
    /** Ključ Docker Huba u {@code auths} (kako ga piše {@code docker login}). */
    static final String DOCKER_HUB_AUTH = "https://index.docker.io/v1/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(RegistryPull.class);

    private RegistryPull() {}

    /**
     * Pull kontejnera {@code container} iz composea koji je već na nodeu ({@code cmd} je {@code ComposeCmd.of}).
     * Završava {@code step}: uspjeh s imageom, neuspjeh s porukom (i baca {@link IllegalStateException}).
     */
    public static void pull(NodeExecutor ex, String cmd, String container, ImageRef ref, Optional<Creds> creds,
            JobStep step) {
        pull(ex, cmd, container, ref, creds, step, () -> NodeTempDir.randomName("registry"));
    }

    static void pull(NodeExecutor ex, String cmd, String container, ImageRef ref, Optional<Creds> creds,
            JobStep step, Supplier<String> names) {
        String pull = cmd + " pull " + quote(container);
        String error;
        if (creds.isEmpty()) {
            error = run(ex, bounded(TIMEOUT, pull), null);
        } else {
            String name = names.get();
            String where = "nodeu (pull " + container + ")";
            String secret = auth(creds.get());
            try {
                sweepStale(ex);
                String dir = NodeTempDir.create(ex, name, where);
                ex.write(dir + "/config.json", config(ref, secret), "600");
                error = run(ex, bounded(TIMEOUT, "DOCKER_CONFIG=" + quote(dir) + " ", pull), secret);
            } catch (RuntimeException e) {
                error = redact(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), secret,
                        creds.get().password());
            } finally {
                NodeTempDir.remove(ex, name, where);
            }
        }
        if (error != null) {
            String msg = "Dohvat imagea za " + container + " nije uspio: " + error;
            step.fail(msg);
            throw new IllegalStateException(msg);
        }
        step.ok(ref.name() + (ref.tag() == null ? "" : ":" + ref.tag()));
    }

    /**
     * Naredba koju node sam prekida nakon {@code limit} ({@code timeout -k 30}), da istek čekanja na kontroleru ne
     * ostavi naredbu da radi dalje dok posao već vraća staro stanje. {@code timeout} iz coreutilsa i BusyBoxa
     * (1.37 na E2E nodeovima) razumije {@code -k}; gdje ga nema ili ne razumije {@code -k}, naredba se izvodi bez
     * njega (rok i dalje drži kontroler).
     */
    public static String bounded(Duration limit, String command) {
        return bounded(limit, "", command);
    }

    /** Kao {@link #bounded(Duration, String)}, s varijablama okoline ({@code envPrefix}, npr. {@code A=b }). */
    public static String bounded(Duration limit, String envPrefix, String command) {
        return "if timeout -k 1 1 true >/dev/null 2>&1; then " + envPrefix + "timeout -k 30 " + limit.toSeconds()
                + " " + command + "; else " + envPrefix + command + "; fi";
    }

    /**
     * Nakon pada kontrolera usred nadogradnje: briše sve {@code spaas-registry.*} direktorije na nodeu, bez obzira na
     * starost (nijedan pull ovog kontrolera više ne radi). Ne baca.
     */
    static void sweepAfterRestart(NodeExecutor ex) {
        try {
            ExecResult r = ex.exec("find /dev/shm /tmp -maxdepth 1 -type d -name 'spaas-registry.*' -exec rm -rf -- {} +",
                    Duration.ofSeconds(60));
            if (!r.ok()) LOG.warnf("Zaostale vjerodajnice registryja nisu obrisane: %s", r.stderr().strip());
        } catch (RuntimeException e) {
            LOG.warnf("Zaostale vjerodajnice registryja nisu obrisane: %s", e.getMessage());
        }
    }

    /** Briše zaostale {@code spaas-registry.*} direktorije (samo strogi uzorak imena, bez simboličkih veza). */
    static void sweepStale(NodeExecutor ex) {
        try {
            ExecResult r = ex.exec("find /dev/shm /tmp -maxdepth 1 -type d -name 'spaas-registry.*' -mmin +"
                    + STALE_MINUTES + " -exec rm -rf -- {} +", Duration.ofSeconds(60));
            if (!r.ok()) LOG.debugf("Čišćenje zaostalih vjerodajnica registryja: %s", r.stderr().strip());
        } catch (RuntimeException e) {
            LOG.debugf("Čišćenje zaostalih vjerodajnica registryja nije uspjelo: %s", e.getMessage());
        }
    }

    /** Null kad je naredba uspjela, inače zadnji redak izlaza. */
    private static String run(NodeExecutor ex, String command, String secret) {
        ExecResult r = ex.exec(command, TIMEOUT.plusMinutes(1));
        if (r.ok()) return null;
        String out = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        String[] lines = out.isEmpty() ? new String[] {"izlaz " + r.exitCode()} : out.split("\n");
        String last = lines[lines.length - 1].strip();
        return redact(last.length() <= 300 ? last : last.substring(0, 300) + "…", secret, null);
    }

    private static String auth(Creds c) {
        return Base64.getEncoder().encodeToString((c.username() + ":" + c.password())
                .getBytes(StandardCharsets.UTF_8));
    }

    static byte[] config(ImageRef ref, String auth) {
        String host = ImageRef.DOCKER_HUB.equals(ref.registry()) ? DOCKER_HUB_AUTH : ref.registry();
        ObjectNode root = JSON.createObjectNode();
        root.putObject("auths").putObject(host).put("auth", auth);
        try {
            return JSON.writeValueAsBytes(root);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("config.json nije napravljen", e);
        }
    }

    private static String redact(String s, String secret, String password) {
        String out = s;
        if (secret != null && !secret.isEmpty()) out = out.replace(secret, "***");
        if (password != null && !password.isEmpty()) out = out.replace(password, "***");
        return out;
    }
}
