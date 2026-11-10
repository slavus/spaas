package net.slavus.spaas.caddy;

/**
 * {@code caddy validate} na edgeu nije izvršen (Caddy nije preuzet ili ne radi, greška edgea ili Dockera), pa se
 * izmjena Caddy konfiguracije ne sprema: 503 {@code {code: CADDY_VALIDATE_UNAVAILABLE, error}}. Za razliku od
 * odbijene konfiguracije (422 {@code CADDYFILE_INVALID}) ovo nije greška u tekstu, nego stanje edgea.
 */
public class CaddyValidateUnavailableException extends RuntimeException {

    public static final String CODE = "CADDY_VALIDATE_UNAVAILABLE";

    public CaddyValidateUnavailableException(String message) {
        super(message);
    }
}
