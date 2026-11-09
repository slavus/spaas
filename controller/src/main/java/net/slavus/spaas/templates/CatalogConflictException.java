package net.slavus.spaas.templates;

/**
 * Katalog se ne može koristiti u ovom trenutku (409): {@code CATALOG_BUSY} (osvježavanje u tijeku) ili
 * {@code CATALOG_CHANGED} (katalog je dohvaćen ponovno nakon što je korisnik pregledao diff).
 */
public class CatalogConflictException extends RuntimeException {

    private final String code;

    public CatalogConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
