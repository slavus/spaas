package net.slavus.spaas.metrics;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.NodeRemoved;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.provision.NodeAttention.Issue;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Pažnja noda iz metrika ({@link NodeAttention} je dodaje svojim stavkama) i pažnja klastera iz
 * {@code cluster/monitoring.yml}:
 * <ul>
 *   <li>{@code node-cpu} (warn): prosjek zadnjih {@code cpuWindowMinutes} iznad praga (jedan skok ne smeta);</li>
 *   <li>{@code node-mem} (warn): zadnja dva uzorka iznad praga;</li>
 *   <li>{@code node-disk}: warn iznad {@code disk}, error iznad {@code diskCritical}, po datotečnom sustavu (isti
 *       sustav pod više mountova je jedna stavka);</li>
 *   <li>histereza: stavka praga (i razina error diska) nestaje tek kad vrijednost padne ispod {@code prag − 5};</li>
 *   <li>pragovi se računaju samo iz uzorka mlađeg od {@value #FRESH_MINUTES} min (zastario uzorak pokrivaju
 *       {@code node-unreachable} i {@code metrics-unavailable});</li>
 *   <li>{@code node-unreachable} (error; ne dok je node zauzet, npr. planirani restart), {@code metrics-unavailable}
 *       (info), {@code clock-skew} (warn) i {@code metrics-caddy} (warn; samo kad spaas upravlja Caddyjem) iz
 *       {@link MetricsCollector#health()};</li>
 *   <li>{@code cert-expiring} samo na edgeu, za domene konfigurirane u Caddyju: warn ispod 14 dana, error ispod 3.</li>
 * </ul>
 * Stanje histereze je u heapu (po nodeu, vrsti i mountu); restart kontrolera ga briše.
 */
@ApplicationScoped
public class MetricsAttention implements NodeRemoved {

    static final long FRESH_MINUTES = 5;
    static final Duration FRESH = Duration.ofMinutes(FRESH_MINUTES);
    static final int HYSTERESIS = 5;
    static final int CERT_WARN_DAYS = 14;
    static final int CERT_ERROR_DAYS = 3;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d.M.yyyy. HH:mm")
            .withZone(ZoneId.systemDefault());

    /** Snimka repoa po HEAD-u: monitoring.yml, edge i upravlja li spaas Caddyjem. */
    private record Repo(String head, MonitoringYaml.Loaded monitoring, String edge, boolean caddyManaged) {}

    private final GitStore git;
    private final LatestMetrics latest;
    private final MetricsStore store;
    private final MetricsCollector collector;
    private final CertExpiry certs;
    private final NodeOps ops;
    private final Supplier<Set<String>> domains;
    Clock clock = Clock.systemUTC();
    private volatile Repo repo;
    /** {@code node|vrsta|ref} → razina (1 warn, 2 error); bez unosa nema stavke */
    private final Map<String, Integer> levels = new ConcurrentHashMap<>();

    @Inject
    public MetricsAttention(GitStore git, LatestMetrics latest, MetricsStore store, MetricsCollector collector,
            CertExpiry certs, NodeOps ops, ConfiguredHosts hosts) {
        this(git, latest, store, collector, certs, ops, hosts::domains);
    }

    public MetricsAttention(GitStore git, LatestMetrics latest, MetricsStore store, MetricsCollector collector,
            CertExpiry certs, NodeOps ops, Supplier<Set<String>> domains) {
        this.git = git;
        this.latest = latest;
        this.store = store;
        this.collector = collector;
        this.certs = certs;
        this.ops = ops;
        this.domains = domains;
    }

    /** Greška pokretanja kolektora pri instalaciji noda ({@code BackupInstaller.metricsError}). */
    java.util.function.Function<String, java.util.Optional<String>> installError = n -> java.util.Optional.empty();

    @Inject
    void setInstallError(jakarta.enterprise.inject.Instance<net.slavus.spaas.backup.BackupInstaller> installer) {
        this.installError = n -> installer.isResolvable() ? installer.get().metricsError(n)
                : java.util.Optional.empty();
    }

    /** Neuspjelo uvođenje kolektora ({@link CollectorRollout#problems()}) po nodeu. */
    java.util.function.Function<String, String> rolloutProblem = n -> null;

    @Inject
    void setRollout(jakarta.enterprise.inject.Instance<CollectorRollout> rollout) {
        this.rolloutProblem = n -> rollout.isResolvable() ? rollout.get().problems().get(n) : null;
    }

    /** Važeća konfiguracija nadzora (zadana kad datoteke nema ili nije ispravna). */
    public MonitoringConfig config() {
        return repo().monitoring().config();
    }

    /** Greška {@code cluster/monitoring.yml}, ili null. */
    public String configError() {
        return repo().monitoring().error();
    }

    /** Pažnja klastera: {@code monitoring-invalid} (warn) i {@code metrics-cardinality} (info). */
    public List<Attention> clusterIssues() {
        List<Attention> out = new ArrayList<>();
        String error = configError();
        if (error != null) {
            out.add(new Attention("monitoring-invalid", "warn", error + "; vrijede zadani pragovi"));
        }
        String disk = collector.diskLow();
        if (disk != null) {
            out.add(new Attention("metrics-disk-low", "warn", disk));
        }
        long dropped = collector.droppedSeries();
        if (dropped > 0) {
            out.add(new Attention("metrics-cardinality", "info", "granica serija metrika je dosegnuta: " + dropped
                    + " novih serija u zadnjem satu nije spremljeno"));
        }
        return out;
    }

    public List<Issue> issues(String node) {
        return issues(node, node.equals(repo().edge()));
    }

    /** Stavke noda; {@code edge} je je li node edge (certifikati, Caddy). */
    public List<Issue> issues(String node, boolean edge) {
        Repo r = repo();
        List<Issue> out = new ArrayList<>();
        MetricsCollector.NodeHealth h = collector.health().get(node);
        boolean unreachable = h != null && "unreachable".equals(h.state());
        if (unreachable) {
            // planirani restart ili ažuriranje OS-a: node namjerno ne odgovara
            if (ops.busy(node).isEmpty()) {
                out.add(new Issue("node-unreachable", "error", "node ne odgovara na SSH od "
                        + (h.lastOk() == null ? "pokretanja kontrolera" : TIME.format(h.lastOk()))));
            }
        } else if (h != null) {
            if ("no-collector".equals(h.state()) || "stale".equals(h.state())) {
                // razlog iz instalacije (kolektor se nije pokrenuo) je korisniji od „No such container“
                String why = installError.apply(node).orElse(collector.collectorError(node));
                out.add(new Issue("metrics-unavailable", "info", "metrike nisu dostupne (spaas-metrics ne radi)"
                        + (why == null ? "" : ": " + why)));
                String rollout = rolloutProblem.apply(node);
                if (rollout != null) out.add(new Issue("metrics-rollout-failed", "warn", rollout));
            }
            if (h.skewSeconds() != null) {
                out.add(new Issue("clock-skew", "warn", "sat noda odstupa " + h.skewSeconds() + " s"));
            }
            // tuđi Caddy (nije preuzet): kolektor ga namjerno ne čita, pa promet ni nije očekivan
            if (h.caddy() != null && edge && r.caddyManaged()) {
                out.add(new Issue("metrics-caddy", "warn", "promet se ne mjeri: " + h.caddy()));
            }
        }
        thresholds(node, r.monitoring().config().forNode(node), out);
        if (edge) certificates(out);
        return out;
    }

    private void thresholds(String node, Thresholds t, List<Issue> out) {
        long now = clock.instant().getEpochSecond();
        LatestMetrics.NodeNow n = latest.node(node).orElse(null);
        if (n == null || n.receivedAt() < now - FRESH.toSeconds()) {
            forget(node);
            return;
        }
        double cpu = latest.cpuAvg(node, Duration.ofMinutes(t.cpuWindowMinutes()));
        int cpuLevel = level(node + "|node-cpu|", Double.isNaN(cpu) ? 0 : cpu > t.cpu() ? 1 : 0,
                keep(node + "|node-cpu|", cpu, t.cpu(), Integer.MAX_VALUE));
        if (cpuLevel > 0) {
            out.add(new Issue("node-cpu", "warn", "CPU " + Math.round(cpu) + " % (prosjek " + t.cpuWindowMinutes()
                    + " min, prag " + t.cpu() + " %)"));
        }
        List<Double> mem = store.lastMemPct(node, now - FRESH.toSeconds(), 2);
        double memNow = mem.isEmpty() ? Double.NaN : mem.get(0);
        int memRaise = mem.size() == 2 && mem.get(0) > t.mem() && mem.get(1) > t.mem() ? 1 : 0;
        if (level(node + "|node-mem|", memRaise, keep(node + "|node-mem|", memNow, t.mem(), Integer.MAX_VALUE)) > 0) {
            out.add(new Issue("node-mem", "warn", "RAM " + Math.round(memNow) + " % (prag " + t.mem() + " %)"));
        }
        Set<String> seen = new HashSet<>();
        Set<String> mounts = new HashSet<>();
        // najkraći mount prvi: ista stavka (i ref) bez obzira na redoslijed u uzorku
        List<Sample.Fs> byMount = n.fs().stream().sorted(java.util.Comparator.comparingInt((Sample.Fs f) ->
                f.mount().length()).thenComparing(Sample.Fs::mount)).toList();
        for (Sample.Fs f : byMount) {
            // isti datotečni sustav pod više mountova (npr. / i /apps/spaas): jedna stavka
            if (f.size() <= 0 || !seen.add(f.total() + "/" + f.used() + "/" + f.avail())) continue;
            String mount = displayMount(f.mount());
            mounts.add(mount);
            String key = node + "|node-disk|" + mount;
            // kao df: used/(used+avail), bez stupca slobodno used/total
            double pct = f.pct();
            int raise = pct > t.diskCritical() ? 2 : pct > t.disk() ? 1 : 0;
            int lvl = level(key, raise, keep(key, pct, t.disk(), t.diskCritical()));
            if (lvl > 0) {
                out.add(new Issue("node-disk", lvl == 2 ? "error" : "warn", "disk " + mount + " " + Math.round(pct)
                        + " % (prag " + (lvl == 2 ? t.diskCritical() : t.disk()) + " %)", mount));
            }
        }
        // mount kojeg više nema u uzorku
        levels.keySet().removeIf(k -> k.startsWith(node + "|node-disk|")
                && !mounts.contains(k.substring((node + "|node-disk|").length())));
    }

    /** Razina koja ostaje zbog histereze: prethodna razina dok je vrijednost barem {@code prag − 5}. */
    private int keep(String key, double v, int warnAt, int errorAt) {
        if (Double.isNaN(v)) return 0;
        int prev = levels.getOrDefault(key, 0);
        if (prev >= 2 && v >= errorAt - HYSTERESIS) return 2;
        if (prev >= 1 && v >= warnAt - HYSTERESIS) return 1;
        return 0;
    }

    private int level(String key, int raise, int keep) {
        int lvl = Math.max(raise, keep);
        if (lvl == 0) levels.remove(key);
        else levels.put(key, lvl);
        return lvl;
    }

    private void certificates(List<Issue> out) {
        for (String domain : new TreeSet<>(domains.get())) {
            OptionalLong days = certs.daysLeft(domain);
            if (days.isEmpty() || days.getAsLong() >= CERT_WARN_DAYS) continue;
            long d = days.getAsLong();
            out.add(new Issue("cert-expiring", d < CERT_ERROR_DAYS ? "error" : "warn", d < 0
                    ? "certifikat " + domain + " je istekao prije " + -d + " dana"
                    : "certifikat " + domain + " istječe za " + d + " dana", domain));
        }
    }

    /** Mount u kontejneru kolektora ({@code /host...}) kao putanja na nodeu. */
    public static String displayMount(String mount) {
        if (mount.equals("/host")) return "/";
        return mount.startsWith("/host/") ? mount.substring("/host".length()) : mount;
    }

    private Repo repo() {
        String head = git.head();
        Repo r = repo;
        if (r != null && Objects.equals(r.head(), head)) return r;
        MonitoringYaml.Loaded monitoring = MonitoringYaml.load(git.read(RepoPaths.monitoringYml()));
        String edge = null;
        boolean managed = true;
        try {
            ClusterConfig c = git.read(RepoPaths.clusterYml()).map(b -> RepoYaml.read(b, ClusterConfig.class))
                    .orElse(null);
            if (c != null) {
                edge = c.edgeNode();
                managed = c.caddy() == null || c.caddy().takenOver();
            }
        } catch (RuntimeException e) {
            // neispravan cluster.yml: bez edgea (certifikati i Caddy se ne provjeravaju)
        }
        r = new Repo(head, monitoring, edge, managed);
        repo = r;
        return r;
    }

    /** Uklonjeni node (ili bez svježeg uzorka): stanje histereze se briše. */
    @Override
    public void forget(String node) {
        levels.keySet().removeIf(k -> k.startsWith(node + "|"));
    }
}
