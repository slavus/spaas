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
}
