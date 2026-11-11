package net.slavus.spaas.rbac;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import net.slavus.spaas.repo.ServiceSpec;

/** Izračun efektivnih prava korisnika iz {@code rbac.yml}, LDAP grupa i {@code app.yml admins}. */
public final class Rbac {

    public static final String BREAKGLASS = RbacYaml.BREAKGLASS;
    public static final String ORIGIN_DIRECT = "izravno";
    public static final String ORIGIN_APP_YML = "app.yml";
    public static final String ORIGIN_LDAP = "LDAP ";
    /** Izvor ugrađene uloge računa breakglass (nije u rbac.yml i ne može se oduzeti). */
    public static final String ORIGIN_BUILTIN = "ugrađeno";

    private static final Grants BREAKGLASS_GRANTS = new Grants(List.of(new Grants.Resolved(
            new Grants.Grant(Role.ADMIN, Scope.CLUSTER, ORIGIN_BUILTIN), Role.builtin(Role.ADMIN).orElseThrow())),
            List.of());

    private Rbac() {}

    /** Admin klastera na cijelom klasteru, neovisno o rbac.yml i LDAP-u. */
    public static Grants breakglass() {
        return BREAKGLASS_GRANTS;
    }

    /**
     * Prava korisnika: izravne dodjele, mapiranja LDAP grupa (samo kad je LDAP uključen; DN se uspoređuje bez
     * obzira na velika i mala slova i razmake oko {@code ,} i {@code =}) i {@code admins} iz {@code app.yml} kao
     * {@code owner} na tom servisu. Za {@code breakglass} uvijek {@link #breakglass()}.
     */
    public static Grants grants(String user, Set<String> ldapGroups, RbacConfig cfg, Map<String, ServiceSpec> services) {
        if (BREAKGLASS.equals(user)) {
            return breakglass();
        }
        if (user != null && BREAKGLASS.equals(user.toLowerCase(java.util.Locale.ROOT))) {
            // samo točno ime je breakglass; inačica slovima (npr. BreakGlass) nema nikakvih prava
            return new Grants(List.of(), List.of());
        }
        List<Grants.Resolved> out = new ArrayList<>();
        for (Assignment a : cfg.assignments()) {
            if (a.user().equals(user)) {
                add(out, cfg, new Grants.Grant(a.role(), a.scope(), ORIGIN_DIRECT));
            }
        }
        if (cfg.ldap().enabled() && ldapGroups != null && !ldapGroups.isEmpty()) {
            Set<String> mine = ldapGroups.stream().map(Rbac::normalizeDn).collect(Collectors.toSet());
            for (GroupMapping m : cfg.ldap().groups()) {
                if (mine.contains(normalizeDn(m.group()))) {
                    add(out, cfg, new Grants.Grant(m.role(), m.scope(), ORIGIN_LDAP + m.group()));
                }
            }
        }
        List<ServiceRef> refs = new ArrayList<>();
        if (services != null) {
            services.values().stream().sorted(java.util.Comparator.comparing(ServiceSpec::name)).forEach(s -> {
                refs.add(ServiceRef.of(s));
                if (s.admins() != null && s.admins().contains(user)) {
                    add(out, cfg, new Grants.Grant(Role.OWNER, new Scope.Service(s.name()), ORIGIN_APP_YML));
                }
            });
        }
        LdapSettings.InternalLdap ldap = cfg.ldap().service();
        return new Grants(out, refs, ldap == null ? null : ldap.service());
    }

    private static void add(List<Grants.Resolved> out, RbacConfig cfg, Grants.Grant g) {
        Optional<Role> r = cfg.role(g.role());
        if (r.isEmpty() && Role.OWNER.equals(g.role())) {
            r = Role.builtin(Role.OWNER);
        }
        r.ifPresent(role -> out.add(new Grants.Resolved(g, role)));
    }

    /**
     * DN za usporedbu: normalizacija UnboundID SDK-a (RFC 4514: mala slova imena i vrijednosti, razmaci, escape kao
     * {@code \\,} i {@code \\2c}). Neispravan DN (ne bi smio proći provjeru rbac.yml) uspoređuje se po starom pravilu:
     * mala slova, bez razmaka oko {@code ,} i {@code =} i na rubovima.
     */
    public static String normalizeDn(String dn) {
        if (dn == null) {
            return "";
        }
        try {
            return new com.unboundid.ldap.sdk.DN(dn.trim()).toNormalizedString();
        } catch (com.unboundid.ldap.sdk.LDAPException e) {
            return dn.trim().toLowerCase(Locale.ROOT).replaceAll("\\s*([,=])\\s*", "$1");
        }
    }
}
