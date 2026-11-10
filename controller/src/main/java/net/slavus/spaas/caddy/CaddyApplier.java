package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Primjenjuje Caddyfile na edge nodeu: prvo zapisuje dodatne datoteke iz {@code caddy/conf/} repoa, validira novu
 * datoteku, pa tek onda zamjenjuje staru i reloada. Sve je ispod {@code <basePath>/<dir>/}, a ništa se ne dira dok
 * {@code <basePath>/<dir>/compose.yml} ne pokreće image {@code spaas/caddy} (greška {@value #NOT_TAKEN_OVER}).
 */
public final class CaddyApplier {

    /** Početak greške kad {@code <basePath>/<dir>} ne drži spaas Caddy (npr. korisnikov Caddy prije preuzimanja). */
    public static final String NOT_TAKEN_OVER = "Caddy nije preuzet";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** {@code image: [registry/...]spaas/caddy[:tag]} u compose datoteci. */
    private static final Pattern SPAAS_IMAGE = Pattern.compile(
            "(?m)^\\s*image:\\s*[\"']?([^\\s\"'#]*/)?spaas/caddy([:@][^\\s\"'#]*)?[\"']?\\s*(#.*)?$");

    /** Početak greške kad Caddyfile traži L4, a edge pokreće stari image bez modula {@code layer4}. */
    public static final String IMAGE_OUTDATED = "Caddy na edgeu nema L4 modul";
    /** Koliko {@code docker compose up --wait} čeka da rekreirani Caddy postane zdrav. */
    static final int WAIT_SECONDS = 60;
    private static final Duration UP_TIMEOUT = Duration.ofSeconds(WAIT_SECONDS + 60);
    /**
     * Neuspjele promjene L4 portova: direktorij Caddyja → sha256 Caddyfilea. Automatski pokušaj (watcher) istu
     * promjenu ne ponavlja, jer svaki pokušaj rekreira Caddy (kratak prekid i za HTTP); spremanje iz GUI-ja pokušava.
     */
    private static final Map<String, String> FAILED_PORT_CHANGES = new java.util.concurrent.ConcurrentHashMap<>();

    /** Kao {@link #apply(NodeExecutor, String, String, byte[], Map, boolean)}, uz pokušaj koji je pokrenuo korisnik. */
    public DeployResult apply(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles) {
        return apply(edge, basePath, dir, caddyfile, confFiles, true);
    }

    /**
     * Kad Caddyfile traži drugi skup L4 portova nego što ih compose objavljuje, compose se mijenja i Caddy rekreira
     * ({@code up -d --wait}: kratak prekid i za HTTP); ako u {@value #WAIT_SECONDS} s ne postane zdrav, vraćaju se
     * prethodni compose i Caddyfile i stari Caddy se ponovno pokreće. Inače samo validacija i reload.
     *
     * @param dir direktorij spaas Caddyja ({@code ClusterConfig#caddyDir()})
     * @param confFiles datoteke iz {@code caddy/conf/} repoa po relativnom imenu ({@code ClusterState#caddyConfFiles()})
     * @param userInitiated false za automatski pokušaj (watcher): neuspjela promjena portova se ne ponavlja
     */
    public DeployResult apply(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles, boolean userInitiated) {
        String root = basePath + "/" + dir;
        String conf = root + "/conf";
        String next = conf + "/Caddyfile.new";
        String current = conf + "/Caddyfile";
        String compose = "docker compose -f " + quote(root + "/compose.yml") + " exec -T caddy caddy ";
        StringBuilder log = new StringBuilder();

        // korisnikov Caddy (npr. /apps/caddy prije preuzimanja) se nikad ne dira
        String composeFile = root + "/compose.yml";
        byte[] composeBytes;
        try {
            composeBytes = edge.read(composeFile).orElse(null);
            boolean spaas = composeBytes != null
                    && SPAAS_IMAGE.matcher(new String(composeBytes, StandardCharsets.UTF_8)).find();
            if (!spaas) {
                return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile
                        + " ne pokreće spaas/caddy; Caddyfile se primjenjuje nakon preuzimanja postojećeg Caddyja");
            }
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile + " nije čitljiv: "
                    + e.getMessage());
        }
        String composeText = new String(composeBytes, StandardCharsets.UTF_8);
        List<String> wantedPorts = new java.util.ArrayList<>(CaddyfileRenderer.l4Publishes(caddyfile));
        wantedPorts.sort(java.util.Comparator.<String>comparingInt(p -> Integer.parseInt(p.substring(0, p.indexOf(':'))))
                .thenComparing(p -> p));
        List<String> publishedPorts = CaddyCompose.l4Ports(composeText);
        if (!wantedPorts.isEmpty() && !CaddyCompose.currentImage(composeText)) {
            return new DeployResult(false, log.toString(), IMAGE_OUTDATED + " (" + CaddyCompose.image(composeText)
                    + ", treba " + net.slavus.spaas.SpaasImages.CADDY + "): pokreni nadogradnju Caddyja na stranici "
                    + "Rute, pa se L4 rute primjenjuju");
        }
        boolean portChange = !new java.util.HashSet<>(wantedPorts).equals(new java.util.HashSet<>(publishedPorts));
        String attempt = portChange ? sha256(caddyfile) : null;
        if (portChange && !userInitiated && attempt.equals(FAILED_PORT_CHANGES.get(root))) {
            return new DeployResult(false, log.toString(), "Promjena L4 portova Caddyja (" + String.join(", ",
                    wantedPorts) + ") nije uspjela pri zadnjem pokušaju i ne ponavlja se automatski (svaki pokušaj "
                    + "rekreira Caddy); oslobodi port pa spremi rutu ponovno");
        }
        String newCompose = null;
        if (portChange) {
            try {
                newCompose = CaddyCompose.withL4Ports(composeText, wantedPorts);
            } catch (IllegalArgumentException e) {
                return new DeployResult(false, log.toString(), e.getMessage());
            }
        }

        // prijašnji sadržaj conf datoteka (prazno: nije postojala), da neispravna konfiguracija ne ostane na nodeu
        Map<String, Optional<byte[]>> previous = new LinkedHashMap<>();
        try {
            Set<String> dirs = new LinkedHashSet<>();
            for (String rel : confFiles.keySet()) {
                if (!isSafeRelative(rel)) {
                    return new DeployResult(false, log.toString(), "Neispravno ime datoteke u caddy/conf: " + rel);
                }
                String parent = Path.of(conf, rel).getParent().toString();
                if (!parent.equals(conf)) dirs.add(parent);
            }
            if (!dirs.isEmpty()) {
                ExecResult mk = run(edge, "mkdir -p " + String.join(" ", dirs.stream().map(d -> quote(d)).toList()),
                        log);
                if (!mk.ok()) {
                    return new DeployResult(false, log.toString(), output(mk));
                }
            }
            for (var e : confFiles.entrySet()) {
                String path = conf + "/" + e.getKey();
                Optional<byte[]> before = edge.read(path);
                if (before.isPresent() && java.util.Arrays.equals(before.get(), e.getValue())) continue;
                previous.put(path, before);
                edge.write(path, e.getValue(), "0644");
            }
            edge.write(next, caddyfile, "0644");
        } catch (RuntimeException e) {
            restore(edge, previous, log);
            return new DeployResult(false, log.toString(), e.getMessage());
        }

        String validate = compose + "validate --config /etc/caddy/Caddyfile.new --adapter caddyfile";
        ExecResult v = run(edge, validate, log);
        if (!v.ok()) {
            run(edge, "rm -f " + quote(next), log);
            restore(edge, previous, log);
            return new DeployResult(false, log.toString(), "Caddyfile nije valjan: " + output(v));
        }

        if (portChange) {
            return recreate(edge, root, composeFile, composeBytes, newCompose, next, current, attempt, log);
        }
        ExecResult mv = run(edge, "mv " + quote(next) + " " + quote(current), log);
        if (!mv.ok()) {
            return new DeployResult(false, log.toString(), output(mv));
        }
        ExecResult reload = run(edge, compose + "reload --config /etc/caddy/Caddyfile --adapter caddyfile", log);
        if (!reload.ok()) {
            return new DeployResult(false, log.toString(), "Caddy reload nije uspio: " + output(reload));
        }
        return new DeployResult(true, log.toString(), "");
    }

    /**
     * Novi skup L4 portova: novi Caddyfile i compose, {@code up -d --pull never --wait} (rekreira Caddy, koji pri
     * pokretanju čita novi Caddyfile; image se nikad ne povlači s registryja). Neuspjeh vraća stari compose i
     * Caddyfile i ponovno pokreće stari Caddy.
     */
    private DeployResult recreate(NodeExecutor edge, String root, String composeFile, byte[] oldCompose,
            String newCompose, String next, String current, String attempt, StringBuilder log) {
        byte[] oldCaddyfile;
        try {
            oldCaddyfile = edge.read(current).orElse(null);
        } catch (RuntimeException e) {
            run(edge, "rm -f " + quote(next), log);
            return new DeployResult(false, log.toString(), "Trenutni Caddyfile nije čitljiv: " + e.getMessage());
        }
        String up = "docker compose -f " + quote(composeFile) + " up -d --pull never --wait --wait-timeout "
                + WAIT_SECONDS + " caddy";
        String error;
        try {
            ExecResult mv = run(edge, "mv " + quote(next) + " " + quote(current), log);
            if (!mv.ok()) {
                return new DeployResult(false, log.toString(), output(mv));
            }
            edge.write(composeFile, newCompose.getBytes(StandardCharsets.UTF_8), "0644");
            ExecResult u = run(edge, up, log, UP_TIMEOUT);
            if (u.ok()) {
                FAILED_PORT_CHANGES.remove(root);
                return new DeployResult(true, log.toString(), "");
            }
            error = output(u);
        } catch (RuntimeException e) {
            error = e.getMessage();
        }
        FAILED_PORT_CHANGES.put(root, attempt);
        String rollback;
        try {
            edge.write(composeFile, oldCompose, "0644");
            if (oldCaddyfile != null) edge.write(current, oldCaddyfile, "0644");
            ExecResult u = run(edge, up, log, UP_TIMEOUT);
            rollback = u.ok() ? "vraćen prethodni compose i Caddyfile, stari Caddy radi"
                    : "vraćen prethodni compose i Caddyfile, ali stari Caddy se nije pokrenuo: " + output(u)
                            + " (HTTP ne radi; provjeri na edgeu: docker compose -f " + composeFile + " ps)";
        } catch (RuntimeException e) {
            rollback = "vraćanje prethodnog stanja nije uspjelo: " + e.getMessage();
        }
        return new DeployResult(false, log.toString(), "Caddy s novim L4 portovima nije postao zdrav u "
                + WAIT_SECONDS + " s: " + error + "; " + rollback);
    }

    private static String sha256(byte[] b) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Vraća conf datoteke na sadržaj prije ove primjene; nove se brišu. */
    private static void restore(NodeExecutor edge, Map<String, Optional<byte[]>> previous, StringBuilder log) {
        previous.forEach((path, before) -> {
            try {
                if (before.isPresent()) {
                    edge.write(path, before.get(), "0644");
                } else {
                    run(edge, "rm -f " + quote(path), log);
                }
            } catch (RuntimeException e) {
                log.append("vraćanje ").append(path).append(" nije uspjelo: ").append(e.getMessage()).append('\n');
            }
        });
    }

    /** Relativno ime bez {@code ..}, koje ne smije zamijeniti sam Caddyfile. */
    private static boolean isSafeRelative(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\\")) return false;
        List<String> parts = List.of(rel.split("/"));
        return !parts.contains("..") && !parts.contains(".") && !parts.contains("")
                && !rel.equals("Caddyfile") && !rel.equals("Caddyfile.new");
    }

    private static ExecResult run(NodeExecutor ex, String cmd, StringBuilder log) {
        return run(ex, cmd, log, TIMEOUT);
    }

    private static ExecResult run(NodeExecutor ex, String cmd, StringBuilder log, Duration timeout) {
        ExecResult r = ex.exec(cmd, timeout);
        log.append("$ ").append(cmd).append('\n').append(r.stdout()).append(r.stderr());
        if (!log.isEmpty() && log.charAt(log.length() - 1) != '\n') {
            log.append('\n');
        }
        return r;
    }

    private static String output(ExecResult r) {
        String err = r.stderr().trim();
        return err.isEmpty() ? r.stdout().trim() : err;
    }
}
