package net.slavus.spaas.metrics;

/** {@code cluster/monitoring.yml} nije ispravan; poruka je na hrvatskom i ne sadrži tajne (u datoteci ih nema). */
public class MonitoringInvalidException extends RuntimeException {

    public static final String CODE = "MONITORING_INVALID";

    public MonitoringInvalidException(String message) {
        super(message);
    }
}
