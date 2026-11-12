package net.slavus.spaas.auth;

import java.util.Optional;
import java.util.Set;

/** Prijava računom izvan baze kontrolera (LDAP, Task 7). Prazno znači pogrešno ime ili lozinku. */
public interface ExternalAuthenticator {

    record ExternalUser(String username, String displayName, Set<String> groups) {
        public ExternalUser {
            groups = groups == null ? Set.of() : Set.copyOf(groups);
        }
    }

    Optional<ExternalUser> authenticate(String username, char[] password) throws AuthUnavailableException;

    /**
     * Poruka kad je izvor računa upravo nedostupan (prazno kad radi). Tada i neuspjela lokalna prijava dobiva isti
     * odgovor (503) kao vanjski račun, da odgovor ne otkriva je li ime lokalno.
     */
    default Optional<String> outage() {
        return Optional.empty();
    }

    /**
     * Otisak trenutnih postavki izvora (adresa, povjerenje); prijava ga uzima prije provjere lozinke i uspoređuje
     * nakon upisa sesije, pa promjena postavki usred prijave ne ostavlja sesiju sa starog poslužitelja.
     */
    default String stateToken() {
        return "";
    }
}
