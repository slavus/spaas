package net.slavus.spaas.metrics;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Predicate;
import net.slavus.spaas.api.dto.NodeMetricsView;
import net.slavus.spaas.api.dto.OverviewMetrics;
import net.slavus.spaas.api.dto.OverviewMetrics.NodeLoad;
import net.slavus.spaas.api.dto.ServiceMetricsView;
import net.slavus.spaas.api.dto.TrafficView;
import net.slavus.spaas.api.dto.TrafficView.RouteRow;
import net.slavus.spaas.caddy.Upstreams;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;

/**
 * Odgovori API-ja metrika iz pohrane ({@link MetricsStore}), zadnjeg očitanja ({@link LatestMetrics}), certifikata
 * ({@link CertExpiry}) i stanja čitanja ({@link MetricsCollector#health()}). Kad nema podataka, vrijednost je null (ne
 * nula); očitanje noda starije od {@value #STALE_MINUTES} min se ne prikazuje kao trenutno.
 *
 * <p>Vidljivost: rute, top domene, certifikati i servisi na nodeu su samo za servise koje korisnik vidi
 * ({@code canView}); vanjske rute i {@code _other} vidi svatko s {@code node.view} (kao popis ruta). Ukupni promet
 * (zbroj svih domena) je razina klastera, kao promet mreže noda, pa se ne filtrira.
 */
@ApplicationScoped
public class MetricsViews {

    static final int BUSIEST = 6;
    static final int TOP = 5;
    static final long STALE_MINUTES = 5;
    private static final long MIB = 1024L * 1024;

    @Inject
    GitStore git;

    @Inject
    MetricsStore store;

    @Inject
    LatestMetrics latest;

    @Inject
    CertExpiry certs;

    @Inject
    MetricsCollector collector;

    @Inject
    ConfiguredHosts configuredHosts;

    @Inject
    MetricsAttention attention;

    /** Pragovi noda iz {@code monitoring.yml} (nadjačani ili globalni); neispravna datoteka daje zadane. */
    private Thresholds thresholds(String node) {
        try {
            return attention.config().forNode(node);
        } catch (RuntimeException e) {
            return Thresholds.DEFAULTS;
        }
    }

    private Map<String, Thresholds> thresholds(java.util.Collection<String> nodes) {
        Map<String, Thresholds> out = new TreeMap<>();
        for (String n : nodes) out.put(n, thresholds(n));
        return out;
    }

    Clock clock = Clock.systemUTC();

    private long now() {
        return clock.instant().getEpochSecond();
    }

    // ---------------------------------------------------------------- Pregled

    /**
     * Tko gleda: servisi koje vidi i ima li {@code cluster.settings} (ručne stranice Caddyfilea). Ukupni promet je
     * preko svih domena samo kad vidi sve servise i ručne stranice; inače je zbroj ruta koje vidi.
     */
    public record Viewer(Predicate<String> canView, boolean settings) {

        boolean seesAll(ClusterState state) {
            return settings && state.services().keySet().stream().allMatch(canView);
        }
    }

    public OverviewMetrics overview(Viewer viewer) {
        ClusterState state = ClusterState.load(git);
        Map<String, NodeLoad> nodes = loads(state);
        Map<String, LatestMetrics.HostNow> hosts = latest.hosts();
        List<RouteRow> routes = routes(state, viewer, hosts);
        java.util.Collection<LatestMetrics.HostNow> counted = viewer.seesAll(state) ? hosts.values()
                : routes.stream().map(r -> hosts.get(r.domain())).filter(Objects::nonNull).toList();
        Double rps = null;
        Double e5pct = null;
        if (!counted.isEmpty()) {
            double total = counted.stream().mapToDouble(LatestMetrics.HostNow::rps).sum();
            double errors = counted.stream().mapToDouble(LatestMetrics.HostNow::e5).sum();
            rps = total;
            e5pct = total > 0 ? errors * 100.0 / total : null;
        }
        List<RouteRow> top = routes.stream()
                .filter(r -> !CaddyCounters.OTHER.equals(r.domain()) && mean(r.spark()) != null)
                .sorted(Comparator.comparing((RouteRow r) -> mean(r.spark())).reversed()).limit(TOP).toList();
        return new OverviewMetrics(rps, e5pct, busiest(nodes.values()), top, certDays(routes), nodes, now(),
                thresholds(nodes.keySet()));
    }

    /** {@value #BUSIEST} nodeova po najvećem od CPU-a, RAM-a i diska; nodeovi bez podataka na kraju. */
    public static List<NodeLoad> busiest(Collection<NodeLoad> all) {
        return all.stream().sorted(Comparator.comparing(MetricsViews::maxOfThree,
                Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(NodeLoad::node))
                .limit(BUSIEST).toList();
    }

    private static Double maxOfThree(NodeLoad l) {
        Double m = null;
        for (Double v : new Double[] {l.cpu(), l.mem(), l.disk()}) {
            if (v != null && (m == null || v > m)) m = v;
        }
        return m;
    }

    private static Double mean(List<Double> values) {
        double sum = 0;
        int n = 0;
        for (Double v : values) {
            if (v != null) {
                sum += v;
                n++;
            }
        }
        return n == 0 ? null : sum / n;
    }

    // ---------------------------------------------------------------- nodeovi

    public NodeMetricsView.All nodes() {
        ClusterState state = ClusterState.load(git);
        Map<String, NodeLoad> loads = loads(state);
        long now = now();
        return new NodeMetricsView.All(loads, store.sparks("node:cpu", loads.keySet(), now),
                store.sparks("node:mem", loads.keySet(), now), store.sparks("node:disk", loads.keySet(), now),
                thresholds(loads.keySet()));
    }

    private Map<String, NodeLoad> loads(ClusterState state) {
        Map<String, MetricsCollector.NodeHealth> health = collector.health();
        Map<String, NodeLoad> out = new TreeMap<>();
        for (String n : state.nodes().keySet()) out.put(n, load(n, health.get(n)));
        return out;
    }

    private NodeLoad load(String node, MetricsCollector.NodeHealth h) {
        String state = h == null ? null : h.state();
        LatestMetrics.NodeNow n = fresh(node);
        if (n == null) return new NodeLoad(node, null, null, null, state);
        return new NodeLoad(node, num(n.cpu()), num(n.memPct()), num(n.diskPct()), state);
    }

    private LatestMetrics.NodeNow fresh(String node) {
        LatestMetrics.NodeNow n = latest.node(node).orElse(null);
        return n == null || n.receivedAt() < now() - STALE_MINUTES * 60 ? null : n;
    }

    private static Double num(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
    }

    public NodeMetricsView node(String name, Range r, Predicate<String> canView) {
        ClusterState state = ClusterState.load(git);
        if (!state.nodes().containsKey(name)) throw new NotFoundException("Node ne postoji: " + name);
        long now = now();
        Map<String, Points> series = store.node(name, r, now);
        LatestMetrics.NodeNow n = fresh(name);
        List<Sample.Fs> fs = n == null ? List.of() : n.fs().stream()
                .map(f -> new Sample.Fs(MetricsAttention.displayMount(f.mount()), f.total(), f.used(), f.avail()))
                .toList();
        Long memTotal = n == null || n.memTotal() < 0 ? null : n.memTotal();
        Map<String, Long> data = store.du(name, "data");
        Map<String, Long> backups = store.du(name, "backups");
        Map<String, Long> duTs = duTs(name);
        List<NodeMetricsView.ServiceOnNode> services = new ArrayList<>();
        state.services().forEach((svc, spec) -> {
            if (!name.equals(spec.node()) || !canView.test(svc)) return;
            Map<String, LatestMetrics.CtrNow> ctrs = latest.containers(svc);
            // zbroj poznatih očitanja; null kad nijedno nije poznato (npr. @err stats)
            Double cpu = ctrs.values().stream().map(LatestMetrics.CtrNow::cpu).filter(Objects::nonNull)
                    .reduce(Double::sum).orElse(null);
            Long mem = ctrs.values().stream().map(LatestMetrics.CtrNow::mem).filter(Objects::nonNull)
                    .reduce(Long::sum).orElse(null);
            Limits l = limits(state.compose(svc));
            services.add(new NodeMetricsView.ServiceOnNode(svc, cpu, mem, l.cpuTotal(), l.memTotal(), data.get(svc),
                    backups.get(svc), duTs.get(svc)));
        });
        return new NodeMetricsView(load(name, collector.health().get(name)), series, fs, memTotal,
                last(series.get("rx")), last(series.get("tx")), services, thresholds(name));
    }

    /** Zadnje mjerenje du po servisu: novije od {@code _data} i backupa (epoch s). */
    private Map<String, Long> duTs(String node) {
        Map<String, Long> out = new java.util.HashMap<>(store.duTs(node, "data"));
        store.duTs(node, "backups").forEach((k, v) -> out.merge(k, v, Math::max));
        return out;
    }

    private static Double last(Points p) {
        if (p == null) return null;
        for (int i = p.values().size() - 1; i >= 0; i--) {
            if (p.values().get(i) != null) return p.values().get(i);
        }
        return null;
    }

    /** Limiti po compose servisu (jezgre, bajtovi) i zbroj (null kad nijedan kontejner nema limit). */
    private record Limits(Map<String, Double> cpu, Map<String, Long> mem) {
        Double cpuTotal() {
            return cpu.isEmpty() ? null : cpu.values().stream().mapToDouble(Double::doubleValue).sum();
        }

        Long memTotal() {
            return mem.isEmpty() ? null : mem.values().stream().mapToLong(Long::longValue).sum();
        }
    }

    private static Limits limits(byte[] compose) {
        Map<String, Double> cpu = new LinkedHashMap<>();
        Map<String, Long> mem = new LinkedHashMap<>();
        if (compose != null) {
            try {
                ComposeFile f = ComposeFile.parse(compose);
                for (String c : f.containers()) {
                    BigDecimal cores = f.cpusLimit(c);
                    if (cores != null) cpu.put(c, cores.doubleValue());
                    Long mb = f.memoryLimitMb(c);
                    if (mb != null) mem.put(c, mb * MIB);
                }
            } catch (RuntimeException e) {
                // neispravan compose: bez limita
            }
        }
        return new Limits(cpu, mem);
    }

    private static List<String> composeContainers(byte[] compose) {
        if (compose == null) return List.of();
        try {
            return ComposeFile.parse(compose).containers();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    // ---------------------------------------------------------------- servis

    public ServiceMetricsView service(String name, Range r) {
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(name);
        if (spec == null) throw new NotFoundException();
        long now = now();
        Map<String, Points> series = new LinkedHashMap<>(store.containers(name, r, now));
        String domain = spec.domain() == null ? null : CaddyCounters.normalize(spec.domain());
        if (domain != null) {
            Map<String, Points> host = store.host(domain, r, now);
            series.put("rps", host.get("rps"));
            series.put("p95", host.get("p95"));
        }
        byte[] compose = state.compose(name);
        Limits l = limits(compose);
        Map<String, LatestMetrics.CtrNow> now0 = latest.containers(name);
        List<ServiceMetricsView.ContainerNow> containers = new ArrayList<>();
        List<String> names = new ArrayList<>(composeContainers(compose));
        now0.values().forEach(c -> {
            if (c.container() != null && !names.contains(c.container())) names.add(c.container());
        });
        for (String c : names) {
            boolean any = false;
            for (Map.Entry<String, LatestMetrics.CtrNow> e : now0.entrySet()) {
                if (!Objects.equals(e.getValue().container(), c)) continue;
                any = true;
                LatestMetrics.CtrNow v = e.getValue();
                containers.add(new ServiceMetricsView.ContainerNow(c, e.getKey(), v.state(), v.cpu(), v.mem(),
                        l.cpu().get(c), l.mem().get(c)));
            }
            if (!any) {
                containers.add(new ServiceMetricsView.ContainerNow(c, null, null, null, null, l.cpu().get(c),
                        l.mem().get(c)));
            }
        }
        String node = spec.node();
        return new ServiceMetricsView(series, containers, node == null ? null : store.du(node, "data").get(name),
                node == null ? null : store.du(node, "backups").get(name), node == null ? null : duTs(node).get(name),
                spec.domain(),
                domain == null ? null : latest.hosts().get(domain));
    }

    // ---------------------------------------------------------------- Promet

    public TrafficView traffic(Range r, Viewer viewer) {
        ClusterState state = ClusterState.load(git);
        List<RouteRow> routes = routes(state, viewer, latest.hosts());
        Map<String, Points> totals = viewer.seesAll(state) ? store.hostsTotal(r, now())
                : store.hostsTotal(r, now(), routes.stream().map(RouteRow::domain).distinct().toList());
        return new TrafficView(totals, routes, certDays(routes), state.cluster().edgeNode());
    }

    /**
     * Servisi s domenom koje korisnik vidi, vanjske HTTP rute, ručne stranice Caddyfilea (uz {@code cluster.settings};
     * bez wildcarda) i {@code _other}, sa sparkovima zadnjih 60 min.
     */
    private List<RouteRow> routes(ClusterState state, Viewer viewer, Map<String, LatestMetrics.HostNow> hosts) {
        record Route(String domain, String kind, String service, String container, String upstream) {}
        Predicate<String> canView = viewer.canView();
        List<Route> rows = new ArrayList<>();
        java.util.Set<String> owned = new java.util.HashSet<>();
        state.services().forEach((svc, spec) -> {
            if (spec.domain() == null || spec.domain().isBlank()) return;
            owned.add(CaddyCounters.normalize(spec.domain()));
            if (!canView.test(svc)) return;
            String upstream = null;
            if (spec.expose() != null) {
                try {
                    upstream = Upstreams.text(spec, state.cluster(), state.nodes().get(spec.node()));
                } catch (RuntimeException e) {
                    // node nije u repou: bez upstreama
                }
            }
            rows.add(new Route(CaddyCounters.normalize(spec.domain()), TrafficView.SERVICE, svc,
                    spec.expose() == null ? null : spec.expose().container(), upstream));
        });
        for (ExternalRoute er : state.routes().values()) {
            if (er.domain() == null || er.domain().isBlank()) continue;
            String d = CaddyCounters.normalize(er.domain());
            owned.add(d);
            rows.add(new Route(d, TrafficView.ROUTE, null, null, er.upstream()));
        }
        if (viewer.settings()) {
            new java.util.TreeSet<>(configuredHosts.domains()).forEach(d -> {
                if (!d.startsWith("*.") && !owned.contains(d)) rows.add(new Route(d, TrafficView.MANUAL, null, null,
                        null));
            });
        }
        rows.add(new Route(CaddyCounters.OTHER, TrafficView.OTHER, null, null, null));
        Map<String, List<Double>> sparks = store.sparks("host:rps", rows.stream().map(Route::domain).distinct()
                .toList(), now());
        List<RouteRow> out = new ArrayList<>();
        for (Route row : rows) {
            LatestMetrics.HostNow h = hosts.get(row.domain());
            out.add(new RouteRow(row.domain(), row.kind(), row.service(), row.container(), row.upstream(), null,
                    h == null ? null : h.rps(), h == null ? null : h.p95Ms(),
                    h == null || h.rps() <= 0 ? null : h.e5() * 100.0 / h.rps(), sparks.get(row.domain())));
        }
        return out;
    }

    /** Dani do isteka certifikata domena ruta (bez {@code _other}); domena bez certifikata nema unos. */
    private Map<String, Long> certDays(List<RouteRow> routes) {
        Map<String, Long> out = new TreeMap<>();
        for (RouteRow r : routes) {
            if (CaddyCounters.OTHER.equals(r.domain())) continue;
            certs.daysLeft(r.domain()).ifPresent(d -> out.put(r.domain(), d));
        }
        return out;
    }
}
