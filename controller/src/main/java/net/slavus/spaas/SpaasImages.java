package net.slavus.spaas;

import java.util.regex.Pattern;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Imageovi spaasa u registryju: {@code <prefiks>/spaas-node:<NODE_TAG>}, {@code <prefiks>/spaas-caddy:<CADDY_TAG>} i
 * {@code <prefiks>/spaas-controller}. Prefiks je {@code spaas.images.prefix} (zadano {@value #DEFAULT_PREFIX}). Nodeovi
 * i edge image najprije povlače iz registryja, a kad to ne uspije grade ga iz build konteksta ugrađenog u kontroler
 * ({@code deploy.ImageEnsure}). Tagove čitaju i skripte izdanja ({@code dev/release/release-images.sh}, {@code release.yml})
 * grepom, pa konstanta taga ostaje u jednom retku (ime, {@code =}, string) i nigdje drugdje se ne ponavlja u tom
 * obliku.
 */
public final class SpaasImages {

    /** Zadani prefiks registryja (GitHub Container Registry, repo github.com/slavus/spaas). */
    public static final String DEFAULT_PREFIX = "ghcr.io/slavus";
    public static final String NODE_REPO = "spaas-node";
    public static final String CADDY_REPO = "spaas-caddy";
    /** Repozitorij kontrolera ispod prefiksa (tag je verzija spaasa; nadogradnja spaasa čita popis tagova). */
    public static final String CONTROLLER_REPO = "spaas-controller";

    /** Tag imagea na nodeu (scheduler, skripte backupa, kolektor metrika, pomoćni sqlite3). */
    public static final String NODE_TAG = "0.6.0";

    /**
     * sha256 build konteksta {@code images/node} za koji vrijedi {@link #NODE_TAG} (provjerava ga SpaasImagesTest).
     * Nodeovi povlače ili grade image samo kad taga nema, pa svaka izmjena u {@code images/node} traži novi tag i novi
     * hash.
     */
    public static final String NODE_CONTEXT_SHA256 =
            "3152a164e0a5fd91d34dc1e21c6e6eb92ae010497433a28e1f7937aed113053e";

    /**
     * Tag Caddyja na edgeu s DNS pluginovima i L4 modulom ({@code images/caddy}). Stariji edge ima lokalno ime
     * {@code spaas/caddy[:tag]}; nadogradnja Caddyja ({@code caddy.CaddyImageUpgrade}) ga prebacuje na {@link #caddy()}.
     */
    public static final String CADDY_TAG = "0.6.0";

    /** sha256 build konteksta {@code images/caddy} za koji vrijedi {@link #CADDY_TAG} (provjerava ga SpaasImagesTest). */
    public static final String CADDY_CONTEXT_SHA256 =
            "66323701821a7a6e846cb10102296a976d2a47f181e6eacc0c489f8b5899202e";

    /** Labela imagea spaas-node / spaas-caddy: sha build konteksta ({@code *_CONTEXT_SHA256}) iz kojeg je izgrađen. */
    public static final String CONTEXT_LABEL = "net.slavus.spaas.context-sha256";

    static final String PREFIX_KEY = "spaas.images.prefix";
    /** Registry (host[:port]) i putanja, mala slova; ide u shell naredbe i compose, pa ništa drugo. */
    private static final Pattern PREFIX = Pattern.compile(
            "[a-z0-9]+(?:[._-][a-z0-9]+)*(?::[0-9]{1,5})?(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)*");

    private SpaasImages() {}

    /**
     * Provjera pri startu kontrolera ({@code ImagePrefixCheck}): neispravan {@code spaas.images.prefix} ruši start, a
     * ne tek prvu instalaciju na nodeu.
     */
    static String validateAtStartup(Config config) {
        return prefix(config);
    }

    /** {@code <prefiks>/spaas-node:<NODE_TAG>}. */
    public static String node() {
        return prefix() + "/" + NODE_REPO + ":" + NODE_TAG;
    }

    /** {@code <prefiks>/spaas-caddy:<CADDY_TAG>}. */
    public static String caddy() {
        return prefix() + "/" + CADDY_REPO + ":" + CADDY_TAG;
    }

    /** {@code <prefiks>/spaas-controller} (bez taga). */
    public static String controllerRepo() {
        return prefix() + "/" + CONTROLLER_REPO;
    }

    /** Prefiks iz konfiguracije (čita se pri svakom pozivu, pa vrijedi i u native imageu tek u runtimeu). */
    public static String prefix() {
        Config config;
        try {
            config = ConfigProvider.getConfig();
        } catch (RuntimeException e) {
            return DEFAULT_PREFIX; // bez konfiguracije (alati izvan kontrolera)
        }
        return prefix(config);
    }

    /**
     * Prefiks iz {@code config}: bez završne kose crte; prazan ili bez ključa daje {@value #DEFAULT_PREFIX}.
     *
     * @throws IllegalStateException neispravan prefiks (velika slova, razmaci, znakovi ljuske…)
     */
    static String prefix(Config config) {
        String p = config.getOptionalValue(PREFIX_KEY, String.class).map(String::strip).orElse("");
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) return DEFAULT_PREFIX;
        if (!PREFIX.matcher(p).matches()) {
            throw new IllegalStateException(PREFIX_KEY + " nije ispravan prefiks registryja: " + p);
        }
        return p;
    }
}
