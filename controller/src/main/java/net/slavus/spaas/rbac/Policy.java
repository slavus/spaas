package net.slavus.spaas.rbac;

import java.util.List;

/**
 * Pravilo pristupa jedne metode resursa, kako ga zadaju {@link Public}, {@link AnyUser} ili {@link Requires}; u
 * {@link EndpointPolicies} bez refleksije u vrijeme izvođenja.
 */
public record Policy(Kind kind, List<Perm> perms, Requires.Target scope, String param) {

    public enum Kind { PUBLIC, ANY_USER, REQUIRES }

    public Policy {
        perms = perms == null ? List.of() : List.copyOf(perms);
    }

    public static Policy open() {
        return new Policy(Kind.PUBLIC, List.of(), null, null);
    }

    public static Policy anyUser() {
        return new Policy(Kind.ANY_USER, List.of(), null, null);
    }

    public static Policy requires(Requires.Target scope, String param, Perm... perms) {
        if (perms.length == 0) {
            throw new IllegalArgumentException("@Requires bez prava");
        }
        return new Policy(Kind.REQUIRES, List.of(perms), scope, param);
    }
}
