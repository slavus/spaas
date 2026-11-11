package net.slavus.spaas.rbac;

import java.util.List;

/**
 * LDAP postavke iz {@code cluster/rbac.yml ldap:} (bind lozinka je u {@code secrets/ldap.age}, nikad ovdje).
 * {@code syncMinutes} je 15, 60 ili 0 (samo pri prijavi). LDAP je uvijek vanjski (postojeći LDAP ili AD), na adresi
 * {@code url} ({@code ldaps://} ili {@code ldap://} sa StartTLS-om).
 */
public record LdapSettings(
        boolean enabled,
        String url,
        boolean startTls,
        String bindDn,
        String userBase,
        String userFilter,
        String uidAttr,
        String mailAttr,
        String nameAttr,
        String groupBase,
        String memberAttr,
        int syncMinutes,
        String caCertPem,
        List<GroupMapping> groups) {

    public static final String DEFAULT_USER_FILTER = "(objectClass=inetOrgPerson)";
    public static final String DEFAULT_UID_ATTR = "uid";
    public static final String DEFAULT_MAIL_ATTR = "mail";
    public static final String DEFAULT_NAME_ATTR = "displayName";
    public static final String DEFAULT_MEMBER_ATTR = "memberOf";
    public static final int DEFAULT_SYNC_MINUTES = 15;

    public LdapSettings {
        groups = groups == null ? List.of() : List.copyOf(groups);
    }

    /** Isključen LDAP sa zadanim atributima (nema sekcije {@code ldap:} u datoteci). */
    public static LdapSettings defaults() {
        return new LdapSettings(false, null, false, null, null, DEFAULT_USER_FILTER, DEFAULT_UID_ATTR,
                DEFAULT_MAIL_ATTR, DEFAULT_NAME_ATTR, null, DEFAULT_MEMBER_ATTR, DEFAULT_SYNC_MINUTES, null,
                List.of());
    }

    public LdapSettings withEnabled(boolean on) {
        return new LdapSettings(on, url, startTls, bindDn, userBase, userFilter, uidAttr, mailAttr, nameAttr,
                groupBase, memberAttr, syncMinutes, caCertPem, groups);
    }

    /** Iste postavke s drugom adresom. */
    public LdapSettings withUrl(String u) {
        return new LdapSettings(enabled, u, startTls, bindDn, userBase, userFilter, uidAttr, mailAttr, nameAttr,
                groupBase, memberAttr, syncMinutes, caCertPem, groups);
    }

    public LdapSettings withGroups(List<GroupMapping> g) {
        return new LdapSettings(enabled, url, startTls, bindDn, userBase, userFilter, uidAttr, mailAttr, nameAttr,
                groupBase, memberAttr, syncMinutes, caCertPem, g);
    }
}
