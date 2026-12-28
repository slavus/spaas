package net.slavus.spaas.caddy;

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

    private ExternalCaddyApplier() {}

    static DeployResult apply(NodeExecutor ex, String root, CaddyTarget target, byte[] sites) {
        if (EdgeCaddyState.retired(target.container())
                && !java.util.Arrays.equals(sites, CaddyfileRenderer.emptyExternal())) {
            return new DeployResult(true, "vlastiti Caddy je isključen; rute se ne primjenjuju\n", "");
        }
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
        return f.confHostDir() + "/" + SpaasDir.NAME;
    }

    private static DeployResult applyChecked(NodeExecutor ex, CaddyTarget target, byte[] sites, Set<String> omitted,
            StringBuilder log) {
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, target.container());
        log.append("Caddy ").append(f.container()).append(", datoteke u ").append(directory(f, target.network()))
                .append('\n');
        byte[] oldSites = previous(ex, f, SITES);
        byte[] oldGlobal = previous(ex, f, GLOBAL);
        byte[] global = CaddyfileRenderer.emptyExternal();
        byte[] rendered = sites;
        for (String d : EdgeCaddyState.userDomains()) {
            if (CaddyfileRenderer.siteDomains(rendered).contains(d)) {
                rendered = CaddyfileRenderer.withoutSite(rendered, d);
                omitted.add(d);
            }
            oldSites = without(oldSites, d);
        }
        Set<String> fresh = new TreeSet<>();
        try {
            Optional<byte[]> secret = ProxySecret.forCaddy();
            if (secret.isPresent()) SpaasDir.write(ex, f.confHostDir(), SECRET, secret.get(), "0600", f.uid());
            write(ex, f, GLOBAL, global);
            write(ex, f, SITES, rendered);
            while (true) {
                try {
                    ExternalCaddy.validate(ex, f);
                    break;
                } catch (ExternalCaddyException e) {
                    String d = e.ambiguousDomain();
                    if (d == null || !CaddyfileRenderer.siteDomains(rendered).contains(d)) throw e;
                    fresh.add(d);
                    rendered = CaddyfileRenderer.withoutSite(rendered, d);
                    oldSites = without(oldSites, d);
                    write(ex, f, SITES, rendered);
                    log.append("domenu ").append(d).append(" već ima korisnikov Caddyfile; izostavljena\n");
                }
            }
            // tek ispravna konfiguracija potvrđuje da je sukob bio s korisnikovom stranicom
            fresh.forEach(EdgeCaddyState::addUserDomain);
            omitted.addAll(fresh);
            log.append("caddy validate: u redu\n");
            ExternalCaddy.reload(ex, f);
            log.append("caddy reload: u redu\n");
        } catch (RuntimeException e) {
            log.append(message(e)).append('\n');
            return new DeployResult(false, log.toString(), restore(ex, f, oldSites, oldGlobal, e, log));
        }
        String notice = fresh.isEmpty() ? "" : "Tvoj Caddyfile već ima stranicu za " + String.join(", ", fresh)
                + ", pa spaas za nju ne primjenjuje rutu; ostale rute su primijenjene";
        return new DeployResult(true, log.toString(), notice, Map.of(SITES, CaddyApplier.sha256(rendered), GLOBAL,
                CaddyApplier.sha256(global)));
    }

    /**
     * Prijašnja datoteka za povratak. Bez nje korisnikov import pada, pa je najmanje što ostaje prazna datoteka; sadržaj
     * bez spaasova zaglavlja nije naš i ne vraća se.
     */
    private static byte[] previous(NodeExecutor ex, ExternalCaddy.Facts f, String name) {
        byte[] empty = CaddyfileRenderer.emptyExternal();
        try {
            return SpaasDir.read(ex, f.confHostDir(), name).filter(CaddyfileRenderer::isExternal).orElse(empty);
        } catch (IllegalStateException e) {
            return empty; // npr. simbolička veza: zapis je zamjenjuje
        }
    }

    private static byte[] without(byte[] sites, String domain) {
        return CaddyfileRenderer.siteDomains(sites).contains(domain) ? CaddyfileRenderer.withoutSite(sites, domain)
                : sites;
    }

    private static void write(NodeExecutor ex, ExternalCaddy.Facts f, String name, byte[] content) {
        SpaasDir.write(ex, f.confHostDir(), name, content, "0644", null);
    }

    /**
     * Vraća prijašnje datoteke (bez stranica koje već ima korisnik) i provjerava da korisnikov Caddy s njima može krenuti.
     * Poruka razlikuje grešku u korisnikovu Caddyfileu od greške u spaasovoj promjeni.
     */
    private static String restore(NodeExecutor ex, ExternalCaddy.Facts f, byte[] oldSites, byte[] oldGlobal,
            RuntimeException cause, StringBuilder log) {
        try {
            byte[] sites = oldSites;
            write(ex, f, SITES, sites);
            write(ex, f, GLOBAL, oldGlobal);
            log.append("vraćene prijašnje datoteke\n");
            while (true) {
                try {
                    ExternalCaddy.validate(ex, f);
                    return message(cause);
                } catch (ExternalCaddyException old) {
                    String d = old.ambiguousDomain();
                    if (d != null && CaddyfileRenderer.siteDomains(sites).contains(d)) {
                        sites = CaddyfileRenderer.withoutSite(sites, d);
                        write(ex, f, SITES, sites);
                        continue;
                    }
                    if (old.file() == null || !old.file().startsWith(SpaasDir.NAME + "/")) {
                        return USER_ERROR + ": " + message(old);
                    }
                    // ni prijašnje datoteke nisu ispravne: s praznima korisnikov Caddy barem može ponovno krenuti
                    write(ex, f, SITES, CaddyfileRenderer.emptyExternal());
                    write(ex, f, GLOBAL, CaddyfileRenderer.emptyExternal());
                    log.append("ni prijašnje datoteke nisu ispravne; upisane su prazne\n");
                    return message(cause);
                }
            }
        } catch (RuntimeException e) {
            return message(cause) + "; vraćanje prijašnjih datoteka nije uspjelo: " + message(e);
        }
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
