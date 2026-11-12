package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;

/**
 * Pregled ({@code GET /api/metrics/overview}): zahtjevi u sekundi i udio 5xx (%) u zadnjoj minuti preko svih domena,
 * 6 najopterećenijih nodeova (po najvećem od CPU-a, RAM-a i diska), 5 najprometnijih domena u zadnjih 60 min, dani do
 * isteka certifikata, opterećenje svih nodeova i njihovi pragovi (iz {@code monitoring.yml}, samo za čitanje). Kad nema podataka, vrijednosti su null (ne nula).
 */
public record OverviewMetrics(Double rps, Double e5pct, List<NodeLoad> busiest, List<TrafficView.RouteRow> top5,
        Map<String, Long> certDays, Map<String, NodeLoad> nodes, long ts,
        Map<String, net.slavus.spaas.metrics.Thresholds> thresholds) {

    /**
     * Zadnje očitanje noda: CPU, RAM i najpuniji disk u %, null bez svježeg uzorka. {@code state} je stanje čitanja
     * metrika ({@code ok}, {@code no-collector}, {@code stale}, {@code unreachable}), null dok ga kontroler nije čitao.
     */
    public record NodeLoad(String node, Double cpu, Double mem, Double disk, String state) {}
}
