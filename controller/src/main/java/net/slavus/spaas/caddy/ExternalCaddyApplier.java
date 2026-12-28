package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Primjena ruta na korisnikov Caddy ({@code caddy.mode: external}). Piše samo u {@code <host /etc/caddy>/spaas/}, a
 * kontejner nikad ne zaustavlja ni rekreira. Neuspjeh vraća prijašnje datoteke. Stranica koju korisnik već ima se
 * izostavlja (njegova ima prednost), a ostale se primjenjuju. Zovi pod bravom {@link EdgeCaddyState#lock}.
 */
final class ExternalCaddyApplier {

    static final String SITES = "sites.caddy";
    static final String GLOBAL = "global.caddy";
    static final String SECRET = "proxy.secret";
    static final String USER_ERROR = "Greška je u tvom Caddyfileu";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private ExternalCaddyApplier() {}

    static DeployResult apply(NodeExecutor ex, String root, CaddyTarget target, byte[] sites) {
        StringBuilder log = new StringBuilder();
        Set<String> omitted = new TreeSet<>();
        try {
            DeployResult r = applyChecked(ex, target, sites, omitted, log);
            if (r.ok()) EdgeCaddyState.externalApplied(root, omitted);
            else EdgeCaddyState.externalFailed(root, r.error());
            return r;
        } catch (RuntimeException e) {
            String error = message(e);
            EdgeCaddyState.externalFailed(root, error);
            return new DeployResult(false, log.toString(), error);
        }
    }

    /** Direktorij {@code spaas/} na gatewayu; kontejner koji ne ispunjava uvjete baca {@link IllegalStateException}. */
    static String directory(ExternalCaddy.Facts f, String network) {
        String who = "Kontejner " + f.container();
        if (!f.running()) throw new IllegalStateException(who + " ne radi; promjena čeka da ga pokreneš");
        if (!f.confIsDirectory()) {
            throw new IllegalStateException(who + " nema direktorij s gatewaya montiran na /etc/caddy (- ./conf:/etc/caddy)");
        }
        if (f.hostNetwork() || network != null && !f.networks().contains(network)) {
            throw new IllegalStateException(who + " nije na Docker mreži " + network + " (dodaj je u njegov compose)");
        }
        return f.confHostDir() + "/spaas";
    }

    private static DeployResult applyChecked(NodeExecutor ex, CaddyTarget target, byte[] sites, Set<String> omitted,
            StringBuilder log) {
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, target.container());
        String dir = directory(f, target.network());
        log.append("Caddy ").append(f.container()).append(", datoteke u ").append(dir).append('\n');
        makeDirectory(ex, dir);
        String sitesFile = dir + "/" + SITES;
        String globalFile = dir + "/" + GLOBAL;
        // import datoteke koje nema ruši korisnikov Caddy, pa je „prije“ u najmanju ruku prazna datoteka
        byte[] oldSites = ex.read(sitesFile).orElse(CaddyfileRenderer.emptyExternal());
        byte[] oldGlobal = ex.read(globalFile).orElse(CaddyfileRenderer.emptyExternal());
        byte[] global = CaddyfileRenderer.emptyExternal();
        byte[] next = sites;
        for (String d : CaddyfileRenderer.siteDomains(next)) {
            if (EdgeCaddyState.userDomains().contains(d)) {
                next = CaddyfileRenderer.withoutSite(next, d);
                omitted.add(d);
            }
        }
        Set<String> fresh = new TreeSet<>();
        try {
            writeSecret(ex, dir, f.uid(), ProxySecret.forCaddy());
            ex.write(globalFile, global, "0644");
            ex.write(sitesFile, next, "0644");
            while (true) {
                try {
                    ExternalCaddy.validate(ex, f);
                    break;
                } catch (ExternalCaddyException e) {
                    String d = e.ambiguousDomain();
                    if (d == null || !CaddyfileRenderer.siteDomains(next).contains(d)) throw e;
                    EdgeCaddyState.addUserDomain(d);
                    omitted.add(d);
                    fresh.add(d);
                    next = CaddyfileRenderer.withoutSite(next, d);
                    ex.write(sitesFile, next, "0644");
                    log.append("domenu ").append(d).append(" već ima korisnikov Caddyfile; izostavljena\n");
                }
            }
            log.append("caddy validate: u redu\n");
            ExternalCaddy.reload(ex, f);
            log.append("caddy reload: u redu\n");
        } catch (RuntimeException e) {
            log.append(message(e)).append('\n');
            return new DeployResult(false, log.toString(),
                    restore(ex, f, sitesFile, oldSites, globalFile, oldGlobal, e, log));
        }
        String notice = fresh.isEmpty() ? "" : "Tvoj Caddyfile već ima stranicu za " + String.join(", ", fresh)
                + ", pa spaas za nju ne primjenjuje rutu; ostale rute su primijenjene";
        return new DeployResult(true, log.toString(), notice, Map.of(SITES, CaddyApplier.sha256(next), GLOBAL,
                CaddyApplier.sha256(global)));
    }

    /** Vraća prijašnje datoteke; poruka razlikuje grešku u korisnikovu Caddyfileu od greške u spaasovoj promjeni. */
    private static String restore(NodeExecutor ex, ExternalCaddy.Facts f, String sitesFile, byte[] oldSites,
            String globalFile, byte[] oldGlobal, RuntimeException cause, StringBuilder log) {
        try {
            ex.write(sitesFile, oldSites, "0644");
            ex.write(globalFile, oldGlobal, "0644");
            log.append("vraćene prijašnje datoteke\n");
            boolean validation = cause instanceof ExternalCaddyException e
                    && e.step() == ExternalCaddyException.Step.VALIDATE;
            if (!validation) return message(cause);
            try {
                ExternalCaddy.validate(ex, f);
                return message(cause);
            } catch (ExternalCaddyException old) {
                boolean ours = old.ambiguousDomain() != null || old.file() != null && old.file().startsWith("spaas/");
                if (!ours) return USER_ERROR + ": " + message(old);
                // ni prijašnje datoteke nisu ispravne: s praznima korisnikov Caddy barem može ponovno krenuti
                ex.write(sitesFile, CaddyfileRenderer.emptyExternal(), "0644");
                ex.write(globalFile, CaddyfileRenderer.emptyExternal(), "0644");
                log.append("ni prijašnje datoteke nisu ispravne; upisane su prazne\n");
                return message(cause);
            }
        } catch (RuntimeException e) {
            return message(cause) + "; vraćanje prijašnjih datoteka nije uspjelo: " + message(e);
        }
    }

    /** Korisnikov kontejner može pisati u svoj direktorij: {@code spaas} kao simbolička veza vodila bi drugamo. */
    static void makeDirectory(NodeExecutor ex, String dir) {
        if (!ex.exec("[ ! -L " + quote(dir) + " ] && mkdir -p " + quote(dir), TIMEOUT).ok()) {
            throw new IllegalStateException("Direktorij " + dir + " nije moguće stvoriti ili je simbolička veza");
        }
    }

    /** Tajna proxyja čitljiva samo procesu Caddyja ({@code uid}). */
    static void writeSecret(NodeExecutor ex, String dir, int uid, Optional<byte[]> secret) {
        if (secret.isEmpty()) return;
        String path = dir + "/" + SECRET;
        Optional<byte[]> before = ex.read(path);
        if (before.isEmpty() || !Arrays.equals(before.get(), secret.get())) ex.write(path, secret.get(), "0600");
        if (!ex.exec("chown -h " + uid + " " + quote(path), TIMEOUT).ok()) {
            throw new IllegalStateException("Vlasnik datoteke " + path + " nije postavljen");
        }
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
