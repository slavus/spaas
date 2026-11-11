package net.slavus.spaas.ldap;

import net.slavus.spaas.auth.AuthUnavailableException;

/**
 * LDAP nije dostupan: mrežna greška, timeout, TLS koji ne prolazi provjeru ili neuspio servisni bind. Poruka je za
 * korisnika i nikad ne sadrži lozinku. Prijava ga vidi kao {@link AuthUnavailableException} (503).
 */
public class LdapUnavailableException extends AuthUnavailableException {

    public LdapUnavailableException(String message) {
        super(message);
    }

    public LdapUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
