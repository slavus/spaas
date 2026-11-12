package net.slavus.spaas.api.dto;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.metrics.Points;
import net.slavus.spaas.metrics.Sample;
import net.slavus.spaas.metrics.Thresholds;

/**
 * Detalj noda ({@code GET /api/metrics/nodes/{name}}): zadnje očitanje, serije {@code cpu}, {@code mem},
 * {@code disk} (%), {@code rx}, {@code tx} (B/s), datotečni sustavi (putanje na nodeu), RAM, zadnja brzina mreže i
 * servisi na nodeu koje korisnik vidi, te pragovi noda iz {@code monitoring.yml} (samo za čitanje).
 */
public record NodeMetricsView(OverviewMetrics.NodeLoad now, Map<String, Points> series, List<Sample.Fs> fs,
        Long memTotal, Double rxBps, Double txBps, List<ServiceOnNode> services, Thresholds thresholds) {

    /**
     * Servis na nodeu: CPU (% jedne jezgre) i RAM (bajtovi) zbrojeni po kontejnerima, limiti iz composea (jezgre i
     * bajtovi; null bez limita), {@code _data} i lokalne kopije backupa u bajtovima (null dok nisu izmjereni) i
     * vrijeme zadnjeg mjerenja ({@code duTs}, epoch s; null dok nije izmjereno).
     */
    public record ServiceOnNode(String service, Double cpu, Long mem, Double cpuLimit, Long memLimit, Long dataBytes,
            Long backupBytes, Long duTs) {}

    /**
     * Popis nodeova i topologija ({@code GET /api/metrics/nodes}): opterećenje, sparkovi zadnjih 60 min i pragovi
     * po nodeu (iz {@code monitoring.yml}, samo za čitanje).
     */
    public record All(Map<String, OverviewMetrics.NodeLoad> nodes, Map<String, List<Double>> cpu,
            Map<String, List<Double>> mem, Map<String, List<Double>> disk, Map<String, Thresholds> thresholds) {}
}
