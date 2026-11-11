package net.slavus.spaas.ldap;

import java.util.Set;

/**
 * CDI događaj: korisnicima su se promijenila prava izvana (LDAP sinkronizacija: nove grupe ili korisnik više ne
 * postoji). Slušatelji (npr. SSH ključevi na nodeovima, Task 12) ponovno računaju svoje stanje. Šalje se izvan
 * RepoLocka.
 */
public record UserAccessChanged(Set<String> usernames) {
    public UserAccessChanged {
        usernames = Set.copyOf(usernames);
    }
}
