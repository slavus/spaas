package net.slavus.spaas.adopt;

/** Rizik pronađen na nodeu; {@code level} je {@code info}, {@code warn} ili {@code danger}. */
public record Risk(String level, String message) {}
