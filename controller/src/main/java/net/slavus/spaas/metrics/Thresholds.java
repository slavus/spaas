package net.slavus.spaas.metrics;

/**
 * Pragovi pažnje noda u postocima (1–100): CPU (prosjek zadnjih {@code cpuWindowMinutes} minuta), RAM i disk
 * (upozorenje iznad {@code disk}, greška iznad {@code diskCritical}; {@code diskCritical >= disk}).
 */
public record Thresholds(int cpu, int mem, int disk, int diskCritical, int cpuWindowMinutes) {

    public static final Thresholds DEFAULTS = new Thresholds(75, 75, 75, 90, 5);
}
