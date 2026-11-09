package net.slavus.spaas.api.dto;

/**
 * {@code backup}: strategija iz labele {@code spaas.backup} (ili prepoznata kad labele nema); {@code detected}:
 * strategija prepoznata po imageu i volumenima, za oznaku „prepoznato“ u GUI-ju.
 */
public record ContainerInfo(String name, String image, String backup, String detected) {}
