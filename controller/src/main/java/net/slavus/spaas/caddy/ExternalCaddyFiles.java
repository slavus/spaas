package net.slavus.spaas.caddy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Čitanje spaasovih datoteka uz korisnikov Caddy ({@code caddy.mode: external}), za provjere koje ništa ne mijenjaju
 * (drift, tajna proxyja). Korisnikove datoteke se ne čitaju.
 */
public final class ExternalCaddyFiles {

    public static final String SITES = ExternalCaddyApplier.SITES;
    public static final String GLOBAL = ExternalCaddyApplier.GLOBAL;
    /** Prefiks imena u driftu, npr. {@code spaas/sites.caddy}. */
    public static final String PREFIX = SpaasDir.NAME + "/";

    private ExternalCaddyFiles() {}

    /**
     * {@value #SITES} i {@value #GLOBAL} s gatewaya (null: datoteka nedostaje).
     *
     * @throws RuntimeException kontejner ne postoji, nema montiran direktorij ili se datoteka ne može pročitati
     */
    public static Map<String, byte[]> read(NodeExecutor ex, CaddyTarget target) {
        String conf = conf(ex, target);
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (String name : List.of(SITES, GLOBAL)) out.put(name, SpaasDir.read(ex, conf, name).orElse(null));
        return out;
    }

    /** Što bi primjena zapisala za iscrtane stranice {@code rendered}: bez domena koje ima korisnikov Caddyfile. */
    public static Map<String, byte[]> expected(byte[] rendered) {
        byte[] sites = rendered;
        for (String d : EdgeCaddyState.userDomains()) {
            if (CaddyfileRenderer.siteDomains(sites).contains(d)) sites = CaddyfileRenderer.withoutSite(sites, d);
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        out.put(SITES, sites);
        out.put(GLOBAL, CaddyfileRenderer.emptyExternal());
        return out;
    }

    static Optional<byte[]> secret(NodeExecutor ex, CaddyTarget target) {
        return SpaasDir.read(ex, conf(ex, target), ExternalCaddyApplier.SECRET);
    }

    private static String conf(NodeExecutor ex, CaddyTarget target) {
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, target.container());
        if (!f.confIsDirectory()) {
            throw new IllegalStateException("Kontejner " + f.container()
                    + " nema direktorij s gatewaya montiran na /etc/caddy");
        }
        return f.confHostDir();
    }
}
