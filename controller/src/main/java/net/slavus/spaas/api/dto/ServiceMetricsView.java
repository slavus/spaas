package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.metrics.LatestMetrics;
import net.slavus.spaas.metrics.Points;

/**
 * Kartica Pregled servisa ({@code GET /api/metrics/services/{name}}): serije {@code cpu} i {@code mem} (zbroj, te
 * {@code cpu:<kontejner>}/{@code mem:<kontejner>}), za izloženi servis i {@code rps} i {@code p95}; kontejneri s
 * limitima iz composea, {@code _data} i lokalne kopije backupa (bajtovi) s vremenom mjerenja ({@code duTs}, epoch s),
 * domena i promet zadnje minute.
 */
public record ServiceMetricsView(Map<String, Points> series, List<ContainerNow> containers, Long dataBytes,
        Long backupBytes, Long duTs, String domain, LatestMetrics.HostNow traffic) {

    /**
     * Kontejner: compose servis ({@code container}), ime Docker kontejnera ({@code name}; null dok nema uzorka),
     * stanje, CPU (% jedne jezgre) i RAM (bajtovi), limiti iz composea (jezgre i bajtovi; null bez limita).
     */
    public record ContainerNow(String container, String name, String state, Double cpu, Long mem, Double cpuLimit,
            Long memLimit) {}
}
