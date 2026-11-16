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
 *       i {@code metrics-cardinality} ({@link MetricsAttention}) te {@code notify-failed} (kanal obavijesti ne radi,
 *       {@link net.slavus.spaas.notify.NotifyState}) te {@code network-switch-failed} i
 *       {@code network-switch-interrupted} (prebacivanje mreže stalo, {@link net.slavus.spaas.net.NetworkSwitchService})
 *       te {@code repo-format-migration-failed} i {@code repo-format-newer} ({@link net.slavus.spaas.repo.RepoMigrator})
 *       te {@code controller-backup-*} ({@link net.slavus.spaas.backup.ControllerBackupService});</li>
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
    static final Set<String> SETTINGS_KINDS = Set.of("notify-failed", "monitoring-invalid", "network-switch-failed",
            "network-switch-interrupted", "network-switch-token", "git-remote-behind",
            net.slavus.spaas.repo.RepoMigrator.KIND_FAILED, net.slavus.spaas.repo.RepoMigrator.KIND_NEWER,
            net.slavus.spaas.system.SelfUpgradeMarker.KIND_ROLLED_BACK,
            net.slavus.spaas.system.SelfUpgradeMarker.KIND_DONE,
            net.slavus.spaas.system.SelfUpgradeMarker.KIND_FAILED,
            net.slavus.spaas.backup.ControllerBackupService.KIND_FAILED,
            net.slavus.spaas.backup.ControllerBackupService.KIND_STALE,
            net.slavus.spaas.backup.ControllerBackupService.KIND_NO_RECOVERY,
            net.slavus.spaas.backup.ControllerBackupService.KIND_UNSUPPORTED,
            net.slavus.spaas.backup.ControllerBackupService.KIND_MAINTENANCE_FAILED);
    /** Pažnja klastera koju vidi {@code node.view} (stanje nadzora, ne korisnika). */
    static final Set<String> NODE_VIEW_KINDS = Set.of("metrics-cardinality", "metrics-disk-low");

    @Inject
    GitStore git;

    @Inject
    DriftService drift;

    @Inject
    net.slavus.spaas.net.NetworkSwitchService networkSwitch;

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

    @Inject
    net.slavus.spaas.notify.NotifyState notifyState;

    @Inject
    net.slavus.spaas.change.ClusterSettingsService clusterSettings;

    @Inject
    net.slavus.spaas.repo.RepoMigrator repoFormat;

    @Inject
    net.slavus.spaas.system.SelfUpgradeMarker selfUpgrade;

    @Inject
    net.slavus.spaas.backup.ControllerBackupService controllerBackup;

    @ConfigProperty(name = "spaas.attention.cache-seconds", defaultValue = "15")
    long cacheSeconds;

    Clock clock = Clock.systemUTC();

    private volatile Snapshot snapshot;
    private final java.util.concurrent.locks.ReentrantLock refresh = new java.util.concurrent.locks.ReentrantLock();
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

    /**
     * Sve stavke bez filtra po pravima (obavijesti), poredane: težina, izvor, predmet. Osvježava jedna nit (izvori
     * mogu čitati edge preko SSH-a); ostale za to vrijeme dobiju zadnji popis, a čekaju samo prije prvog.
     */
    public List<AttentionItem> all() {
        Snapshot s = snapshot;
        if (s != null && clock.instant().isBefore(s.at().plusSeconds(cacheSeconds))) return s.items();
        if (s != null && !refresh.tryLock()) return s.items();
        if (s == null) refresh.lock();
        try {
            Snapshot again = snapshot;
            if (again != null && again != s && clock.instant().isBefore(again.at().plusSeconds(cacheSeconds))) {
                return again.items();
            }
            snapshot = compute(clock.instant());
            return snapshot.items();
        } finally {
            refresh.unlock();
        }
    }

    /** Popis s vlasnicima domena certifikata (za filtar); {@code at} je trenutak čitanja izvora. */
    private record Snapshot(Instant at, List<AttentionItem> items, Map<String, String> certOwners) {}

    private Snapshot compute(Instant now) {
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
                // zadnja mogućnost: ista vrsta na istom predmetu bez ref-a (izvor bez ref-a) dobije redni broj
                String key = i.key();
                for (int n = 2; !keys.add(key); n++) key = i.key() + ":" + n;
                Instant first = since.computeIfAbsent(key, k -> now);
                items.add(new AttentionItem(key, i.source(), i.kind(), i.severity(), i.subject(), i.node(),
                        i.driftKind(), i.ref(), i.message(), first));
            }
        }
        since.keySet().retainAll(keys);
        items.sort(Comparator.comparingInt((AttentionItem i) -> rank(SEVERITIES, i.severity()))
                .thenComparingInt(i -> rank(SOURCES, i.source()))
                .thenComparing(i -> i.subject() == null ? "" : i.subject()));
        lastBySource = bySource;
        Map<String, String> owners = s != null ? certOwners(s)
                : snapshot != null ? snapshot.certOwners() : Map.of();
        return new Snapshot(now, List.copyOf(items), owners);
    }

    /** Prava korisnika u jednom zahtjevu (svaka provjera jednom). */
    private static final class Rights {
        private final Map<Perm, Boolean> cluster = new HashMap<>();
        private final Map<String, Boolean> view = new HashMap<>();
        private final Access a;

        Rights(Access a) {
            this.a = a;
        }

        boolean can(Perm p) {
            return cluster.computeIfAbsent(p, k -> safe(() -> a.canCluster(k)));
        }

        boolean sees(String svc) {
            return view.computeIfAbsent(svc, k -> safe(() -> a.canView(k)));
        }
    }

    /** Stavke koje korisnik smije vidjeti (u načinu „prikaži kao“ po pravima gledanog korisnika). */
    public List<AttentionItem> visible(Access a) {
        all();
        Snapshot s = snapshot;
        Rights r = new Rights(a);
        return s.items().stream().filter(i -> switch (i.source()) {
            case AttentionItem.DRIFT -> Drift.SERVICE.equals(i.driftKind()) ? r.sees(i.subject())
                    : r.can(Perm.NODE_VIEW);
            case AttentionItem.APPLY, AttentionItem.SERVICE -> r.sees(i.subject());
            case AttentionItem.NODE -> r.can(Perm.NODE_VIEW) && (!CERT_KIND.equals(i.kind())
                    || certVisible(s.certOwners(), i.ref(), r));
            case AttentionItem.UPGRADE -> r.can(Perm.NODE_VIEW);
            case AttentionItem.CLUSTER -> SETTINGS_KINDS.contains(i.kind()) ? r.can(Perm.CLUSTER_SETTINGS)
                    : NODE_VIEW_KINDS.contains(i.kind()) ? r.can(Perm.NODE_VIEW) : r.can(Perm.USERS_MANAGE);
            default -> false;
        }).toList();
    }

    /**
     * Pažnja nodeova ({@code /api/attention/nodes}) bez certifikata domena koje korisnik ne smije vidjeti (isto
     * pravilo kao {@link #visible}).
     */
    public Map<String, List<NodeAttention.Issue>> visibleNodeIssues(Map<String, List<NodeAttention.Issue>> issues,
            Access a) {
        boolean anyCert = issues.values().stream().flatMap(List::stream).anyMatch(i -> CERT_KIND.equals(i.kind()));
        if (!anyCert) return issues;
        Map<String, String> owners = certOwners(ClusterState.load(git));
        Rights r = new Rights(a);
        Map<String, List<NodeAttention.Issue>> out = new LinkedHashMap<>();
        issues.forEach((node, list) -> out.put(node, list.stream()
                .filter(i -> !CERT_KIND.equals(i.kind()) || certVisible(owners, i.ref(), r)).toList()));
        return out;
    }

    static final String CERT_KIND = "cert-expiring";
    private static final String OWNER_SERVICE = "service:";
    private static final String OWNER_ROUTE = "route";
    private static final String OWNER_MANUAL = "manual";

    /**
     * Domena certifikata: servisa (vidi ga tko vidi servis), vanjske rute ({@code node.view}, kao popis ruta) ili
     * ručne stranice Caddyfilea ({@code cluster.settings}). Nepoznata domena je ručna.
     */
    private static boolean certVisible(Map<String, String> owners, String domain, Rights r) {
        String owner = domain == null ? OWNER_MANUAL : owners.getOrDefault(domain, OWNER_MANUAL);
        if (owner.startsWith(OWNER_SERVICE)) return r.sees(owner.substring(OWNER_SERVICE.length()));
        if (owner.equals(OWNER_ROUTE)) return r.can(Perm.NODE_VIEW);
        return r.can(Perm.CLUSTER_SETTINGS);
    }

    /** Domena (mala slova) → vlasnik: {@code service:<ime>} ili {@code route}; ostale su ručne. */
    static Map<String, String> certOwners(ClusterState state) {
        Map<String, String> out = new HashMap<>();
        state.routes().values().forEach(r -> {
            if (r.domain() != null) out.put(r.domain().toLowerCase(java.util.Locale.ROOT), OWNER_ROUTE);
        });
        state.services().forEach((name, spec) -> {
            if (spec.domain() != null) out.put(spec.domain().toLowerCase(java.util.Locale.ROOT), OWNER_SERVICE + name);
        });
        return out;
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
        return new AttentionItem(key, source, kind, severity, subject == null ? "" : subject, node, driftKind, ref,
                message, null);
    }

    private static List<AttentionItem> drift(List<Drift> drifts) {
        List<AttentionItem> out = new ArrayList<>();
        for (Drift d : drifts) {
            String subject = Drift.CADDY.equals(d.kind()) && d.node() != null ? d.node() : d.subject();
            String message = switch (d.kind()) {
                case Drift.SERVICE -> "servis " + d.subject() + (d.node() == null ? "" : " na nodeu " + d.node())
                        + " se razlikuje od gita";
                case Drift.CADDY -> "Caddyfile na gatewayu " + subject + " se razlikuje od gita";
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
                        e.getValue().node(), null, a.ref(), a.message()));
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
        all.addAll(notifyState.attention());
        if (networkSwitch != null) all.addAll(networkSwitch.attention());
        if (clusterSettings != null) all.addAll(clusterSettings.attention());
        if (repoFormat != null) all.addAll(repoFormat.attention());
        if (selfUpgrade != null) all.addAll(selfUpgrade.attention());
        if (controllerBackup != null) all.addAll(controllerBackup.attention());
        return all.stream().map(a -> item(AttentionItem.CLUSTER, a.kind(), severity(a.severity()), null, null, null,
                a.ref(), a.message())).toList();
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
