package net.slavus.spaas.rbac;

import java.util.List;
import java.util.Optional;

/**
 * Sadržaj {@code cluster/rbac.yml}. {@code roles} su sve uloge osim {@code admin}: ugrađene (zadana prava ako ih
 * datoteka ne mijenja) i vlastite. {@code ldap} nikad nije null.
 */
public record RbacConfig(List<Role> roles, List<Assignment> assignments, LdapSettings ldap) {

    public RbacConfig {
        roles = roles == null ? List.of() : List.copyOf(roles);
        assignments = assignments == null ? List.of() : List.copyOf(assignments);
        ldap = ldap == null ? LdapSettings.defaults() : ldap;
    }

    /** Nema datoteke: samo ugrađene uloge, bez dodjela, LDAP isključen. */
    public static RbacConfig empty() {
        return new RbacConfig(Role.builtins().stream().filter(r -> !r.id().equals(Role.ADMIN)).toList(), List.of(),
                LdapSettings.defaults());
    }

    /** Uloga po id-u, uključujući zaključanu {@code admin}. */
    public Optional<Role> role(String id) {
        if (Role.ADMIN.equals(id)) {
            return Role.builtin(Role.ADMIN);
        }
        return roles.stream().filter(r -> r.id().equals(id)).findFirst();
    }
}
