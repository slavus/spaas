package net.slavus.spaas.deploy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Image spaasa ({@code spaas-node}, {@code spaas-caddy}) na nodeu: lokalni image ako postoji, inače
 * {@code docker pull} iz registryja (rok 5 min), a kad ni to ne uspije (nema registryja, nema izlaza na internet,
 * izdanje još nije objavljeno) build iz konteksta ugrađenog u kontroler, s istim (registry) imenom. Skripte na nodeu
 * image pokreću s {@code --pull never}, pa nakon ovoga image uvijek postoji lokalno.
 */
public final class ImageEnsure {

    /** Kako je image došao na node. */
    public enum Outcome { PRESENT, PULLED, BUILT }

    /** Direktorij build konteksta na nodeu, po repozitoriju imagea. */
    static final String BUILD_ROOT = "/etc/spaas/image-build";
    static final int PULL_SECONDS = 300;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** Rok SSH-a malo iza roka naredbe {@code timeout} na nodeu, da pull završi s izlazom 124, a ne visećom vezom. */
    private static final Duration PULL_TIMEOUT = Duration.ofSeconds(PULL_SECONDS + 15);
    static final Duration BUILD_TIMEOUT = Duration.ofMinutes(30);
    /** {@code [registry[:port]/]putanja:tag}, mala slova (ide u shell naredbu, pa se svejedno navodi). */
    private static final Pattern IMAGE = Pattern.compile(
            "[a-z0-9]+(?:[._-][a-z0-9]+)*(?::[0-9]{1,5})?(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)+:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Logger LOG = Logger.getLogger(ImageEnsure.class);
    private static final Pattern CONTEXT_FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private ImageEnsure() {}

    /** Ishod i razlog (za detalj koraka posla): npr. „izgrađen iz ugrađenog konteksta (docker pull: denied)“. */
    public record Result(Outcome outcome, String detail) {}

    /** Kao {@link #ensure(NodeExecutor, String, String, Supplier, Consumer)} bez provjere sha konteksta. */
    public static Outcome ensure(NodeExecutor ex, String image, Supplier<Map<String, byte[]>> context,
            Consumer<String> log) {
        return ensure(ex, image, null, context, log).outcome();
    }

    /**
     * Image {@code image} na nodeu: {@link Outcome#PRESENT}, {@link Outcome#PULLED} ili {@link Outcome#BUILT}.
     * {@code context} (datoteke build konteksta, ključ je ime datoteke) se čita samo kad build treba. Uz
     * {@code contextSha} povučeni image mora imati labelu {@value SpaasImages#CONTEXT_LABEL} s tom vrijednošću (tag u
     * registryju izgrađen iz istog konteksta kao ugrađeni); inače se ne koristi, nego se gradi iz ugrađenog konteksta,
     * a build dobiva istu labelu. Neuspjeli pull i drugačija labela idu u WARN log.
     *
     * @throws IllegalStateException ni pull ni build nisu uspjeli; poruka nosi greške svih koraka redom
     * @throws IllegalArgumentException neispravno ime imagea ili sha
     */
    public static Result ensure(NodeExecutor ex, String image, String contextSha,
            Supplier<Map<String, byte[]>> context, Consumer<String> log) {
        if (image == null || !IMAGE.matcher(image).matches()) {
            throw new IllegalArgumentException("Neispravno ime imagea: " + image);
        }
        if (contextSha != null && !SHA.matcher(contextSha).matches()) {
            throw new IllegalArgumentException("Neispravan sha konteksta: " + contextSha);
        }
        String q = quote(image);
        List<String> errors = new ArrayList<>();
        ExecResult inspect = ex.exec("docker image inspect " + q + " >/dev/null", TIMEOUT);
        if (inspect.ok()) return new Result(Outcome.PRESENT, "već postoji");
        errors.add("nema ga lokalno (" + output(inspect) + ")");

        String reason;
        try {
            ExecResult pull = ex.exec("timeout " + PULL_SECONDS + " docker pull -q " + q, PULL_TIMEOUT);
            if (pull.ok()) {
                String label = contextSha == null ? null : contextLabel(ex, q);
                if (contextSha == null || contextSha.equals(label)) {
                    log.accept("Image " + image + " povučen iz registryja");
                    return new Result(Outcome.PULLED, "povučen iz registryja");
                }
                // povučeni image ne smije ostati pod tagom: kad build ne uspije, sljedeći ensure bi ga vidio kao PRESENT
                ex.exec("docker image rm " + q, TIMEOUT);
                reason = "povučeni image ima drugi sha konteksta (" + (label == null || label.isEmpty() ? "bez labele"
                        : abbrev(label)) + ", ugrađeni " + abbrev(contextSha) + ")";
            } else {
                reason = "docker pull: " + (pull.exitCode() == 124 ? "nije završio u " + PULL_SECONDS / 60 + " min"
                        : output(pull));
            }
        } catch (RuntimeException e) {
            reason = "docker pull: " + message(e);
        }
        errors.add(reason);
        LOG.warnf("Image %s nije iz registryja (%s); gradi se iz konteksta ugrađenog u kontroler", image, reason);
        log.accept("Image " + image + " nije iz registryja (" + reason + "); gradi se iz konteksta ugrađenog u kontroler");

        String dir = buildDir(image);
        try {
            ExecResult mkdir = ex.exec("mkdir -p " + quote(dir), TIMEOUT);
            if (!mkdir.ok()) throw new IllegalStateException("mkdir " + dir + ": " + output(mkdir));
            for (Map.Entry<String, byte[]> f : new TreeMap<>(context.get()).entrySet()) {
                if (!CONTEXT_FILE.matcher(f.getKey()).matches()) {
                    throw new IllegalArgumentException("Neispravno ime datoteke konteksta: " + f.getKey());
                }
                ex.write(dir + "/" + f.getKey(), f.getValue(), f.getKey().equals("Dockerfile") ? "644" : "755");
            }
            String label = contextSha == null ? "" : "--label " + quote(SpaasImages.CONTEXT_LABEL + "=" + contextSha) + " ";
            ExecResult build = ex.exec("docker build " + label + "-t " + q + " " + quote(dir), BUILD_TIMEOUT);
            log.accept(tail(build.stdout() + build.stderr()));
            if (build.ok()) return new Result(Outcome.BUILT, "izgrađen iz ugrađenog konteksta (" + reason + ")");
            errors.add("docker build (izlaz " + build.exitCode() + "): " + tail(output(build)));
        } catch (RuntimeException e) {
            errors.add("docker build: " + message(e));
        }
        throw new IllegalStateException("Image " + image + " nije na nodeu: " + String.join("; ", errors));
    }

    /** Labela sha konteksta lokalnog imagea ({@code <no value>} ili greška: prazno). */
    private static String contextLabel(NodeExecutor ex, String quotedImage) {
        ExecResult r = ex.exec("docker image inspect -f '{{index .Config.Labels \"" + SpaasImages.CONTEXT_LABEL
                + "\"}}' " + quotedImage, TIMEOUT);
        String v = r.ok() ? r.stdout().strip() : "";
        return v.equals("<no value>") ? "" : v;
    }

    private static String abbrev(String sha) {
        return sha.length() > 12 ? sha.substring(0, 12) : sha;
    }

    /** {@value #BUILD_ROOT}{@code /<repozitorij>} (npr. {@code spaas-node}). */
    public static String buildDir(String image) {
        String repo = image;
        int colon = repo.lastIndexOf(':');
        if (colon > repo.lastIndexOf('/')) repo = repo.substring(0, colon);
        return BUILD_ROOT + "/" + repo.substring(repo.lastIndexOf('/') + 1);
    }

    private static String output(ExecResult r) {
        String s = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        return s.isEmpty() ? "izlaz " + r.exitCode() : s;
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static String tail(String s) {
        String t = s.strip();
        return t.length() <= 2000 ? t : "…" + t.substring(t.length() - 2000);
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
