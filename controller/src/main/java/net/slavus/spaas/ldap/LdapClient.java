package net.slavus.spaas.ldap;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.rbac.LdapSettings;

/**
 * LDAP operacije nad postavkama iz {@code cluster/rbac.yml}. {@code s.url()} je adresa na koju se spaja (za interni
 * servis je razrješava {@link LdapEndpoint}). Svaka metoda otvara vlastitu vezu (bez bazena): prijave su rijetke, a
 * promjena postavki tako vrijedi odmah.
 *
 * <p>Mrežna greška, timeout, TLS koji ne prolazi provjeru i neuspio servisni bind daju
 * {@link LdapUnavailableException}.
 */
public interface LdapClient {

    /** Korisnik iz LDAP-a; {@code username} je malim slovima, {@code groups} su DN-ovi grupa. */
    record LdapUser(String dn, String username, String displayName, String mail, Set<String> groups) {
        public LdapUser {
            groups = groups == null ? Set.of() : Set.copyOf(groups);
        }
    }

    /** Prijava: prazno za pogrešnu lozinku, nepoznato ime, praznu lozinku ili više korisnika s istim imenom. */
    Optional<LdapUser> authenticate(LdapSettings s, String bindPassword, String username, char[] password)
            throws LdapUnavailableException;

    /** Korisnik i njegove grupe bez prijave korisnika (servisnim računom). */
    Optional<LdapUser> lookup(LdapSettings s, String bindPassword, String username) throws LdapUnavailableException;

    /** Korisnici koje LDAP još poznaje, jednom vezom; nepronađeni se izostavljaju. */
    List<LdapUser> lookupAll(LdapSettings s, String bindPassword, Collection<String> usernames)
            throws LdapUnavailableException;

    /**
     * Potvrda nestanka pri sinkronizaciji: od korisnika (ime → zapamćeni DN) koje pretraga po imenu nije našla vraća
     * one kojih zapisa više nema ili više ne odgovaraju {@code userFilter}. Svaka druga greška je
     * {@link LdapUnavailableException}.
     */
    java.util.Set<String> confirmMissing(LdapSettings s, String bindPassword, java.util.Map<String, String> dnByUser)
            throws LdapUnavailableException;

    /**
     * Test veze kao u Postavkama → LDAP: retci {@code ok …}, {@code ! …} (upozorenje) i {@code greška …}. Ne baca
     * iznimku: neuspjeh je zadnji redak.
     */
    List<String> testConnection(LdapSettings s, String bindPassword);
}
