package net.slavus.spaas.rbac;

/** Izravna dodjela uloge korisniku s opsegom ({@code cluster/rbac.yml assignments}). */
public record Assignment(String user, String role, Scope scope) {}
