package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.metrics.Points;

/**
 * Promet ({@code GET /api/metrics/traffic}): ukupno ({@code rps}, {@code e5pct}), rute (servisi s domenom koje
 * korisnik vidi, vanjske rute, ručne stranice Caddyfilea uz {@code cluster.settings} i {@code _other}), dani do isteka
 * certifikata po domeni i edge node. Ukupno je preko svih domena samo kad korisnik vidi sve; inače zbroj ruta koje
 * vidi.
 */
public record TrafficView(Map<String, Points> totals, List<RouteRow> routes, Map<String, Long> certDays, String edge) {

    /** Vrste rute: servis s domenom, vanjska ruta, ručna stranica Caddyfilea i sve ostalo ({@code _other}). */
    public static final String SERVICE = "service";
    public static final String ROUTE = "route";
    public static final String MANUAL = "manual";
    public static final String OTHER = "other";

    /**
     * Ruta ({@code kind}: {@link #SERVICE}, {@link #ROUTE}, {@link #MANUAL} ili {@link #OTHER}): {@code service} je
     * null osim za servis. {@code rps}, {@code p95Ms} i {@code e5pct} su iz zadnje minute (null bez prometa ili
     * podataka); {@code spark} su zahtjevi u sekundi zadnjih 60 min. {@code upstreamHealthy} je null dok Caddy ne
     * javlja zdravlje upstreama.
     */
    public record RouteRow(String domain, String kind, String service, String container, String upstream,
            Boolean upstreamHealthy, Double rps, Double p95Ms, Double e5pct, List<Double> spark) {}
}
