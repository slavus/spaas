package net.slavus.spaas.metrics;

import java.util.List;

/** Serija u jednakim koracima: {@code values[i]} je za {@code from + i*step} (sekunde); null je praznina. */
public record Points(long from, long step, List<Double> values) {}
