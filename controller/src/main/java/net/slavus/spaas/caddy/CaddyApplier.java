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

    /**
     * @param dir direktorij spaas Caddyja ({@code ClusterConfig#caddyDir()})
     * @param confFiles datoteke iz {@code caddy/conf/} repoa po relativnom imenu ({@code ClusterState#caddyConfFiles()})
     */
    public DeployResult apply(NodeExecutor edge, String basePath, String dir, byte[] caddyfile,
            Map<String, byte[]> confFiles) {
        String root = basePath + "/" + dir;
        String conf = root + "/conf";
        String next = conf + "/Caddyfile.new";
        String current = conf + "/Caddyfile";
        String compose = "docker compose -f " + quote(root + "/compose.yml") + " exec -T caddy caddy ";
        StringBuilder log = new StringBuilder();

        // korisnikov Caddy (npr. /apps/caddy prije preuzimanja) se nikad ne dira
        String composeFile = root + "/compose.yml";
        try {
            boolean spaas = edge.read(composeFile)
                    .map(b -> SPAAS_IMAGE.matcher(new String(b, StandardCharsets.UTF_8)).find()).orElse(false);
            if (!spaas) {
                return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile
                        + " ne pokreće spaas/caddy; Caddyfile se primjenjuje nakon preuzimanja postojećeg Caddyja");
            }
        } catch (RuntimeException e) {
            return new DeployResult(false, log.toString(), NOT_TAKEN_OVER + ": " + composeFile + " nije čitljiv: "
                    + e.getMessage());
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
        ExecResult r = ex.exec(cmd, TIMEOUT);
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
