package net.slavus.spaas.ldap;

import net.slavus.spaas.auth.AuthUnavailableException;

/**
 * LDAP nije dostupan: mrežna greška, timeout, TLS koji ne prolazi provjeru ili neuspio servisni bind. Poruka je za
 * korisnika i nikad ne sadrži lozinku. Prijava ga vidi kao {@link AuthUnavailableException} (503).
 * {@link #connection()} razlikuje grešku veze (poslužitelj ne odgovara, timeout, prekid) od greške postavki.
 */
public class LdapUnavailableException extends AuthUnavailableException {

    private final boolean connection;

    public LdapUnavailableException(String message) {
        this(message, null, false);
    }

    public LdapUnavailableException(String message, Throwable cause) {
        this(message, cause, cause instanceof LdapUnavailableException l && l.connection());
    }

    public LdapUnavailableException(String message, Throwable cause, boolean connection) {
        super(message, cause);
        this.connection = connection;
    }

    /** Greška veze (a ne postavki, npr. pogrešnog bind DN-a ili filtra). */
    public boolean connection() {
        return connection;
    }
}
