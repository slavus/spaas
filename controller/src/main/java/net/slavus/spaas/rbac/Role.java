package net.slavus.spaas.rbac;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Uloga: skup prava. Ugrađene su iz mockupa {@code ROLES}; {@code admin} je zaključana i nije u {@code rbac.yml}. */
public record Role(String id, String name, Set<Perm> perms, boolean builtin, boolean locked) {

    public static final String ADMIN = "admin";
    public static final String OWNER = "owner";
    public static final String OPERATOR = "operator";
    /** Ugrađene uloge koje se dodjeljuju samo s opsegom cijeli klaster. */
    public static final Set<String> CLUSTER_ONLY_ROLES = Set.of(ADMIN, OPERATOR);

    public Role {
        perms = perms(perms);
    }

    private static final List<Role> BUILTINS = List.of(
            new Role(ADMIN, "Admin klastera", EnumSet.allOf(Perm.class), true, true),
            new Role(OPERATOR, "Operater", EnumSet.complementOf(
                    EnumSet.of(Perm.USERS_MANAGE, Perm.CLUSTER_SETTINGS, Perm.SVC_ACCESS)), true, false),
            new Role(OWNER, "Vlasnik servisa", EnumSet.of(Perm.SVC_VIEW, Perm.SVC_LOGS, Perm.SVC_CONTROL,
                    Perm.SVC_DEPLOY, Perm.SVC_UPGRADE, Perm.SVC_ENV, Perm.SVC_SECRETS, Perm.SVC_BACKUP,
                    Perm.SVC_RESTORE, Perm.SVC_DELETE, Perm.SVC_ACCESS), true, false),
            new Role("dev", "Developer", EnumSet.of(Perm.SVC_VIEW, Perm.SVC_LOGS, Perm.SVC_CONTROL, Perm.SVC_DEPLOY,
                    Perm.SVC_UPGRADE, Perm.SVC_ENV, Perm.SVC_BACKUP), true, false),
            new Role("viewer", "Čitač", EnumSet.of(Perm.SVC_VIEW, Perm.SVC_LOGS, Perm.NODE_VIEW), true, false));

    /** Točno pet ugrađenih uloga, redom iz mockupa; prva je {@code admin}. */
    public static List<Role> builtins() {
        return BUILTINS;
    }

    public static Optional<Role> builtin(String id) {
        return BUILTINS.stream().filter(r -> r.id.equals(id)).findFirst();
    }

    /** Ista uloga s drugim imenom i pravima. */
    public Role with(String newName, Set<Perm> newPerms) {
        return new Role(id, newName, newPerms, builtin, locked);
    }

    /** Nepromjenjiv skup u redoslijedu enuma (stabilan za ispis). */
    private static Set<Perm> perms(Collection<Perm> perms) {
        EnumSet<Perm> s = EnumSet.noneOf(Perm.class);
        if (perms != null) {
            s.addAll(perms);
        }
        return Collections.unmodifiableSet(s);
    }
}
