package net.slavus.spaas.auth;

/** Vanjski izvor računa (LDAP) nije dostupan ili ne odgovara na vrijeme. Poruka je za korisnika, bez tajni. */
public class AuthUnavailableException extends Exception {

    public AuthUnavailableException(String message) {
        super(message);
    }

    public AuthUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
