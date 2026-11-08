package net.slavus.spaas.compose;

/** Kršenje pravila; {@code container} je null kad se odnosi na cijeli servis. */
public record Violation(String code, String container, String message) {}
