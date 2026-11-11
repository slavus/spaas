package net.slavus.spaas.rbac;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Efektivna prava jednog korisnika: dodjele (uloga, opseg, izvor) s razriješenim ulogama. Pravo iz
 * {@link Perm#clusterOnly()} vrijedi samo kroz opseg {@link Scope.Cluster}.
 */
public final class Grants {

    /** Izvor prava: uloga, opseg i porijeklo ({@code izravno}, {@code LDAP <grupa>}, {@code app.yml}). */
    public record Grant(String role, Scope scope, String origin) {}

    record Resolved(Grant grant, Role role) {}

    private final List<Resolved> resolved;
    private final List<ServiceRef> services;
    /** Interni LDAP servis ({@code ldap.service}): na njemu sve osim pregleda i logova traži {@code users.manage}. */
    private final String ldapService;

    Grants(List<Resolved> resolved, Collection<ServiceRef> services) {
        this(resolved, services, null);
    }

    Grants(List<Resolved> resolved, Collection<ServiceRef> services, String ldapService) {
        this.resolved = List.copyOf(resolved);
        this.services = List.copyOf(services);
        this.ldapService = ldapService;
    }

    /**
     * LDAP servis klastera daje prijavu i grupe svim LDAP korisnicima: tko ga mijenja (compose, .env, vraćanje,
     * brisanje …) mijenja i tko je admin, pa sve osim pregleda i logova traži {@code users.manage} na klasteru.
     */
    private boolean ldapGuarded(Perm p, ServiceRef s) {
        return ldapService != null && s != null && ldapService.equals(s.name()) && p != Perm.SVC_VIEW
                && p != Perm.SVC_LOGS && !canCluster(Perm.USERS_MANAGE);
    }

    /** Je li {@code service} interni LDAP servis klastera ({@code ldap.service}). */
    public boolean isLdapService(String service) {
        return ldapService != null && ldapService.equals(service);
    }

    public boolean can(Perm p, ServiceRef s) {
        return !ldapGuarded(p, s) && resolved.stream().anyMatch(r -> applies(r, p) && r.grant().scope().covers(s));
    }

    /**
     * Pravo na servisu samo kroz opseg cijeli klaster ili oznaku (ne kroz opseg imena servisa): za stvaranje servisa i
     * promjenu oznaka, gdje dodjela na ime budućeg servisa ne smije biti dovoljna.
     */
    public boolean canByClusterOrLabel(Perm p, ServiceRef s) {
        return !ldapGuarded(p, s) && resolved.stream().anyMatch(r -> applies(r, p)
                && !(r.grant().scope() instanceof Scope.Service) && r.grant().scope().covers(s));
    }

    public boolean canCluster(Perm p) {
        return resolved.stream().anyMatch(r -> r.grant().scope() instanceof Scope.Cluster && r.role().perms()
                .contains(p));
    }

    /**
     * Ima li pravo na cijelom klasteru, na opsegu oznake (i kad oznaku još nema nijedan servis, npr. za stvaranje
     * prvog servisa tima) ili na barem jednom poznatom servisu.
     */
    public boolean canAnyService(Perm p) {
        if (canCluster(p)) {
            return true;
        }
        if (p.clusterOnly()) {
            return false;
        }
        return resolved.stream().anyMatch(r -> applies(r, p) && r.grant().scope() instanceof Scope.Label)
                || services.stream().anyMatch(s -> can(p, s));
    }

    public Set<Perm> on(ServiceRef s) {
        EnumSet<Perm> out = EnumSet.noneOf(Perm.class);
        for (Resolved r : resolved) {
            if (r.grant().scope().covers(s)) {
                r.role().perms().stream().filter(p -> applies(r, p) && !ldapGuarded(p, s)).forEach(out::add);
            }
        }
        return Collections.unmodifiableSet(out);
    }

    public Set<Perm> cluster() {
        EnumSet<Perm> out = EnumSet.noneOf(Perm.class);
        resolved.stream().filter(r -> r.grant().scope() instanceof Scope.Cluster)
                .forEach(r -> out.addAll(r.role().perms()));
        return Collections.unmodifiableSet(out);
    }

    /**
     * Vrijednosti oznake {@code key} iz opsega oznake na kojima korisnik ima {@code p} (npr. timovi u kojima smije
     * kreirati servis), abecedno.
     */
    public List<String> labelValues(Perm p, String key) {
        return resolved.stream().filter(r -> applies(r, p) && r.grant().scope() instanceof Scope.Label l
                && l.key().equals(key)).map(r -> ((Scope.Label) r.grant().scope()).value()).distinct().sorted()
                .toList();
    }

    public List<Grant> sources() {
        return resolved.stream().map(Resolved::grant).toList();
    }

    /** Ima li korisnik ijednu ulogu (bez nje se ne može prijaviti). */
    public boolean any() {
        return !resolved.isEmpty();
    }

    private static boolean applies(Resolved r, Perm p) {
        return r.role().perms().contains(p) && (!p.clusterOnly() || r.grant().scope() instanceof Scope.Cluster);
    }
}
