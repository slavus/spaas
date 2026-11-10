package net.slavus.spaas.caddy;

/**
 * Ručni blok Caddyfilea na tom indeksu više nije onaj koji je korisnik uređivao (409 {@value #CODE}): drugi blok bi
 * bio prepisan ili pretvoren. GUI ponovno učitava ručni dio.
 */
public class BlockChangedException extends RuntimeException {

    public static final String CODE = "BLOCK_CHANGED";

    public BlockChangedException(int index) {
        super("Ručni blok " + (index + 1) + " se promijenio otkad je otvoren (ili više nije na tom mjestu); ništa nije"
                + " spremljeno. Učitaj ručni dio ponovno.");
    }
}
