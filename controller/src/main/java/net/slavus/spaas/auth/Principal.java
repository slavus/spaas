package net.slavus.spaas.auth;

import java.util.Set;

/**
 * Prijavljeni korisnik u sesiji: {@code source} je {@value #LOCAL} ili {@value #LDAP}, {@code groups} su LDAP grupe
 * iz prijave, {@code viewAs} korisnik u načinu „prikaži kao“ (Task 5) ili null.
 */
public record Principal(String username, String source, Set<String> groups, String viewAs) {

    public static final String LOCAL = "local";
    public static final String LDAP = "ldap";
    /** Svojstvo zahtjeva ({@code ContainerRequestContext}) u koje {@link SessionFilter} stavlja principal. */
    public static final String PROPERTY = "spaas.principal";

    public Principal {
        groups = groups == null ? Set.of() : Set.copyOf(groups);
    }

    public boolean local() {
        return LOCAL.equals(source);
    }
}
