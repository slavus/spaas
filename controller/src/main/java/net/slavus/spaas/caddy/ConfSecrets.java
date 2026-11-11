package net.slavus.spaas.caddy;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Datoteke ispod {@code caddy/conf/} koje ne smiju u git ni u prikaz drifta: privatni ključ (PEM) i, za datoteku koja
 * postoji samo na edgeu, ime koje ne izgleda kao Caddy konfiguracija (npr. {@code tls/site.key}, {@code creds.txt}).
 * Takvoj datoteci drift prikazuje samo sažetak i veličinu, a prihvaćanje i spremanje je odbija ({@value #CODE}).
 */
public final class ConfSecrets {

    public static final String CODE = "CADDY_CONF_SECRET";
    private static final Pattern PRIVATE_KEY = Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----");

    private ConfSecrets() {}

    /** Sadrži li datoteka privatni ključ u PEM obliku. */
    public static boolean hasPrivateKey(byte[] content) {
        return content != null && PRIVATE_KEY.matcher(new String(content, StandardCharsets.ISO_8859_1)).find();
    }

    /**
     * Izgleda li ime kao Caddy konfiguracija: zadnji dio završava s {@code .caddy}, {@code .caddyfile} ili
     * {@code .conf}, ili počinje s {@code Caddyfile}.
     */
    public static boolean caddyLike(String rel) {
        String last = rel.substring(rel.lastIndexOf('/') + 1);
        String lower = last.toLowerCase(Locale.ROOT);
        return lower.endsWith(".caddy") || lower.endsWith(".caddyfile") || lower.endsWith(".conf")
                || last.startsWith("Caddyfile");
    }
}
