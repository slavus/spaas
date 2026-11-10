package net.slavus.spaas.api.dto;

import java.math.BigDecimal;

/**
 * {@code backup}: strategija iz labele {@code spaas.backup} (ili prepoznata kad labele nema); {@code detected}:
 * strategija prepoznata po imageu i volumenima, za oznaku „prepoznato“ u GUI-ju. {@code cpus} i {@code memoryMb} su
 * {@code deploy.resources.limits} iz composea (null kad ih nema ili se ne mogu pročitati), za klizače u Postavkama.
 */
public record ContainerInfo(String name, String image, String backup, String detected, BigDecimal cpus,
        Long memoryMb) {}
