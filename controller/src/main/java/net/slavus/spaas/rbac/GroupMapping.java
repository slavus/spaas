package net.slavus.spaas.rbac;

/** LDAP grupa (DN) mapirana na ulogu s opsegom ({@code cluster/rbac.yml ldap.groups}). */
public record GroupMapping(String group, String role, Scope scope) {}
