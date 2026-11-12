package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.metrics.Points;

/**
 * Promet ({@code GET /api/metrics/traffic}): ukupno preko svih domena ({@code rps}, {@code e5pct}), rute (servisi s
 * domenom koje korisnik vidi, vanjske rute i {@code _other}), dani do isteka certifikata po domeni i edge node.
 */
public record TrafficView(Map<String, Points> totals, List<RouteRow> routes, Map<String, Long> certDays, String edge) {

    /**
     * Ruta: {@code service} je null za vanjsku rutu i {@code _other}. {@code rps}, {@code p95Ms} i {@code e5pct} su iz
     * zadnje minute (null bez prometa ili podataka); {@code spark} su zahtjevi u sekundi zadnjih 60 min.
     * {@code upstreamHealthy} je null dok Caddy ne javlja zdravlje upstreama.
     */
    public record RouteRow(String domain, String service, String container, String upstream, Boolean upstreamHealthy,
            Double rps, Double p95Ms, Double e5pct, List<Double> spark) {}
}
