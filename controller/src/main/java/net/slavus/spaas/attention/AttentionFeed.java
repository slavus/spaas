package net.slavus.spaas.attention;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import net.slavus.spaas.api.ApplyStatus;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.ldap.LdapSync;
import net.slavus.spaas.metrics.MetricsAttention;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.provision.UserSshKeys;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.ClusterKeyRotation;
import net.slavus.spaas.sync.RepoWatcher;
import net.slavus.spaas.upgrade.UpgradeCheckService;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Jedan popis „treba pažnju“ iz svih izvora, na poslužitelju (za {@code GET /api/attention} i obavijesti):
 * <ul>
 *   <li>{@code drift}: drift servisa, Caddyja i noda ({@link DriftService});</li>
 *   <li>{@code apply}: neuspjela ili nedovršena primjena servisa (kao stanje {@code apply-failed} u popisu servisa);</li>
 *   <li>{@code service}: pažnja servisa ({@link ServiceAttention});</li>
 *   <li>{@code node}: pažnja nodeova ({@link NodeAttention}, s pragovima iz metrika), bez {@code profile-drift} kad
 *       drift noda već postoji;</li>
 *   <li>{@code cluster}: breakglass, LDAP, ključevi korisnika i rotacija ključa klastera te {@code monitoring-invalid}
 *       i {@code metrics-cardinality} ({@link MetricsAttention});</li>
 *   <li>{@code upgrade}: jedna informativna stavka s brojem servisa s novijom verzijom.</li>
 * </ul>
 * {@link #all()} je sustavni pogled bez filtra, u predmemoriji {@code spaas.attention.cache-seconds}. Izvor koji
 * baci iznimku zadržava stavke iz prethodnog čitanja (nedostupan repo ne briše pažnju i ne šalje „riješeno“).
 * {@code since} je u heapu: kad je ključ prvi put viđen.
 */
@ApplicationScoped
public class AttentionFeed {

    private static final Logger LOG = Logger.getLogger(AttentionFeed.class);
    private static final List<String> SOURCES = List.of(AttentionItem.DRIFT, AttentionItem.APPLY,
            AttentionItem.SERVICE, AttentionItem.NODE, AttentionItem.CLUSTER, AttentionItem.UPGRADE);
    private static final List<String> SEVERITIES = List.of("error", "warn", "info");
    /** Pažnja klastera koja traži {@code cluster.settings} (postavke nadzora i obavijesti). */
    static final Set<String> SETTINGS_KINDS = Set.of("notify-failed", "monitoring-invalid");
    /** Pažnja klastera koju vidi {@code node.view} (stanje nadzora, ne korisnika). */
    static final Set<String> NODE_VIEW_KINDS = Set.of("metrics-cardinality");

    @Inject
    GitStore git;

    @Inject
    DriftService drift;

    @Inject
    ApplyStatus applyStatus;

    @Inject
    RepoWatcher watcher;

    @Inject
    ApplyState applyState;

    @Inject
    ServiceAttention services;

    @Inject
    NodeAttention nodes;

    @Inject
    Breakglass breakglass;

    @Inject
    LdapSync ldapSync;

    @Inject
    UserSshKeys userSshKeys;

    @Inject
    ClusterKeyRotation keyRotation;

    @Inject
    UpgradeCheckService upgrades;

    @Inject
    MetricsAttention metrics;

    @ConfigProperty(name = "spaas.attention.cache-seconds", defaultValue = "15")
    long cacheSeconds;

    Clock clock = Clock.systemUTC();

    private Instant cachedAt;
    private List<AttentionItem> cached = List.of();
    private Map<String, List<AttentionItem>> lastBySource = Map.of();
    private final Map<String, Instant> since = new HashMap<>();

    /** Pažnja klastera za zaglavlje GUI-ja ({@code /api/status}): breakglass, LDAP, ključevi, rotacija. */
    public List<Attention> clusterAttention() {
        List<Attention> out = new ArrayList<>(breakglass.attention());
        out.addAll(ldapSync.attention());
        out.addAll(userSshKeys.clusterAttention());
        out.addAll(keyRotation.attention());
        return out;
    }

    /** Sve stavke bez filtra po pravima (obavijesti), poredane: težina, izvor, predmet. */
    public synchronized List<AttentionItem> all() {
        Instant now = clock.instant();
        if (cachedAt != null && now.isBefore(cachedAt.plusSeconds(cacheSeconds))) return cached;
        ClusterState state;
        try {
            state = ClusterState.load(git);
        } catch (RuntimeException e) {
            LOG.debugf("Popis pažnje: repo se ne može pročitati (%s)", e.getMessage());
            state = null;
        }
        ClusterState s = state;
        Map<String, List<AttentionItem>> bySource = new LinkedHashMap<>();
        List<Drift> list;
        try {
            list = drift.list();
        } catch (RuntimeException e) {
            list = null;
        }
        List<Drift> drifts = list;
        source(bySource, AttentionItem.DRIFT, () -> drift(require(drifts)));
        source(bySource, AttentionItem.APPLY, () -> apply(require(s), require(drifts)));
        source(bySource, AttentionItem.SERVICE, () -> service(require(s)));
        source(bySource, AttentionItem.NODE, () -> node(drifts == null ? List.of() : drifts));
        source(bySource, AttentionItem.CLUSTER, this::cluster);
        source(bySource, AttentionItem.UPGRADE, () -> upgrade(require(s)));

        List<AttentionItem> items = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (String src : SOURCES) {
            for (AttentionItem i : bySource.getOrDefault(src, List.of())) {
                // ista vrsta na istom predmetu bez ref-a: redni broj
                String key = i.key();
                for (int n = 2; !keys.add(key); n++) key = i.key() + ":" + n;
                Instant first = since.computeIfAbsent(key, k -> now);
                items.add(new AttentionItem(key, i.source(), i.kind(), i.severity(), i.subject(), i.node(),
                        i.driftKind(), i.message(), first));
            }
        }
        since.keySet().retainAll(keys);
        items.sort(Comparator.comparingInt((AttentionItem i) -> rank(SEVERITIES, i.severity()))
                .thenComparingInt(i -> rank(SOURCES, i.source()))
                .thenComparing(i -> i.subject() == null ? "" : i.subject()));
        lastBySource = bySource;
        cached = List.copyOf(items);
        cachedAt = now;
        return cached;
    }

    /** Stavke koje korisnik smije vidjeti (u načinu „prikaži kao“ po pravima gledanog korisnika). */
    public List<AttentionItem> visible(Access a) {
        Map<Perm, Boolean> cluster = new HashMap<>();
        Map<String, Boolean> view = new HashMap<>();
        Function<Perm, Boolean> can = p -> cluster.computeIfAbsent(p, k -> safe(() -> a.canCluster(k)));
        Function<String, Boolean> sees = svc -> view.computeIfAbsent(svc, k -> safe(() -> a.canView(k)));
        return all().stream().filter(i -> switch (i.source()) {
            case AttentionItem.DRIFT -> Drift.SERVICE.equals(i.driftKind()) ? sees.apply(i.subject())
                    : can.apply(Perm.NODE_VIEW);
            case AttentionItem.APPLY, AttentionItem.SERVICE -> sees.apply(i.subject());
            case AttentionItem.NODE, AttentionItem.UPGRADE -> can.apply(Perm.NODE_VIEW);
            case AttentionItem.CLUSTER -> SETTINGS_KINDS.contains(i.kind()) ? can.apply(Perm.CLUSTER_SETTINGS)
                    : NODE_VIEW_KINDS.contains(i.kind()) ? can.apply(Perm.NODE_VIEW) : can.apply(Perm.USERS_MANAGE);
            default -> false;
        }).toList();
    }

    /** Neispravan rbac.yml i slično: bez prava. */
    private static boolean safe(Supplier<Boolean> check) {
        try {
            return check.get();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int rank(List<String> order, String v) {
        int i = order.indexOf(v);
        return i < 0 ? order.size() : i;
    }

    /** Stavke izvora; kad izvor baci iznimku, ostaju stavke iz prethodnog čitanja. */
    private void source(Map<String, List<AttentionItem>> out, String src, Supplier<List<AttentionItem>> read) {
        try {
            out.put(src, read.get());
        } catch (RuntimeException e) {
            LOG.debugf("Popis pažnje: izvor %s nije dostupan (%s)", src, e.getMessage());
            out.put(src, lastBySource.getOrDefault(src, List.of()));
        }
    }

    /** Ulaz koji nije pročitan (repo, drift): izvor koji ga treba zadržava prethodne stavke. */
    private static <T> T require(T v) {
        if (v == null) throw new IllegalStateException("ulaz popisa pažnje nije dostupan");
        return v;
    }

    private static AttentionItem item(String source, String kind, String severity, String subject, String node,
            String driftKind, String ref, String message) {
        String key = source + ":" + kind + ":" + (subject == null ? "" : subject)
                + (driftKind != null ? ":" + driftKind : "") + (ref != null ? ":" + ref : "");
        return new AttentionItem(key, source, kind, severity, subject == null ? "" : subject, node, driftKind,
                message, null);
    }

    private static List<AttentionItem> drift(List<Drift> drifts) {
        List<AttentionItem> out = new ArrayList<>();
        for (Drift d : drifts) {
            String subject = Drift.CADDY.equals(d.kind()) && d.node() != null ? d.node() : d.subject();
            String message = switch (d.kind()) {
                case Drift.SERVICE -> "servis " + d.subject() + (d.node() == null ? "" : " na nodeu " + d.node())
                        + " se razlikuje od gita";
                case Drift.CADDY -> "Caddyfile na edgeu " + subject + " se razlikuje od gita";
                default -> "node " + d.subject() + " odstupa od profila";
            };
            out.add(item(AttentionItem.DRIFT, "drift", "warn", subject, d.node(), d.kind(), null, message));
        }
        return out;
    }

    /** Kao stanje {@code apply-failed} u popisu servisa: „samo commitaj“ i drift imaju prednost. */
    private List<AttentionItem> apply(ClusterState state, List<Drift> drifts) {
        Set<String> drifted = new HashSet<>();
        drifts.forEach(d -> {
            if (d.service() != null) drifted.add(d.service());
        });
        Set<String> pending = watcher.pendingServices();
        Set<String> commitOnly = applyState.commitOnlyServices();
        List<AttentionItem> out = new ArrayList<>();
        state.services().forEach((name, spec) -> {
            if (commitOnly.contains(name) || drifted.contains(name)) return;
            if (applyStatus.failed(name) || pending.contains(name)) {
                out.add(item(AttentionItem.APPLY, "apply-failed", "error", name, spec.node(), null, null,
                        "primjena servisa " + name + " nije uspjela"));
            }
        });
        return out;
    }

    private List<AttentionItem> service(ClusterState state) {
        List<AttentionItem> out = new ArrayList<>();
        for (Map.Entry<String, ServiceSpec> e : state.services().entrySet()) {
            for (Attention a : services.issues(e.getKey(), e.getValue())) {
                out.add(item(AttentionItem.SERVICE, a.kind(), severity(a.severity()), e.getKey(),
                        e.getValue().node(), null, null, a.message()));
            }
        }
        return out;
    }

    private List<AttentionItem> node(List<Drift> drifts) {
        Set<String> nodeDrifts = new HashSet<>();
        drifts.forEach(d -> {
            if (Drift.NODE.equals(d.kind())) nodeDrifts.add(d.subject());
        });
        List<AttentionItem> out = new ArrayList<>();
        new java.util.TreeMap<>(nodes.all()).forEach((node, issues) -> {
            for (NodeAttention.Issue i : issues) {
                if ("profile-drift".equals(i.kind()) && nodeDrifts.contains(node)) continue;
                out.add(item(AttentionItem.NODE, i.kind(), severity(i.severity()), node, node, null, i.ref(),
                        i.message()));
            }
        });
        return out;
    }

    private List<AttentionItem> cluster() {
        List<Attention> all = new ArrayList<>(clusterAttention());
        all.addAll(metrics.clusterIssues());
        return all.stream().map(a -> item(AttentionItem.CLUSTER, a.kind(), severity(a.severity()), null, null, null,
                null, a.message())).toList();
    }

    private List<AttentionItem> upgrade(ClusterState state) {
        int n = upgrades.hints(state).size();
        if (n == 0) return List.of();
        return List.of(item(AttentionItem.UPGRADE, "upgrade-available", "info", null, null, null, null,
                servicesWithUpgrade(n)));
    }

    /** „1 servis ima“, „2 servisa imaju“, „5 servisa ima“ noviju verziju. */
    static String servicesWithUpgrade(int n) {
        int mod10 = n % 10;
        int mod100 = n % 100;
        if (mod10 == 1 && mod100 != 11) return n + " servis ima noviju verziju";
        if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return n + " servisa imaju noviju verziju";
        return n + " servisa ima noviju verziju";
    }

    private static String severity(String s) {
        return "error".equals(s) || "warn".equals(s) ? s : "info";
    }
}
