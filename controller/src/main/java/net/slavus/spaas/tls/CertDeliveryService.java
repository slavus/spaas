package net.slavus.spaas.tls;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.slavus.spaas.api.ApplyStatus;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeBusyException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import org.jboss.logging.Logger;

/**
 * Isporuka certifikata iz Caddyja aplikacijama ({@code spaas.tls.*}):
 * <ul>
 *   <li>prije starta ({@link ServiceDeployer.CertGate}, svaka primjena, premještanje i vraćanje): certifikat koji
 *       Caddy već ima isporučuje se odmah; kontejneri za čija imena ga još nema se ne pokreću, nego ih zaseban posao
 *       nakon otpuštanja brava (NodeOps noda, bez RepoLocka) čeka najviše {@link #WAIT}, isporuči i pokrene, a nakon
 *       isteka označi primjenu neuspjelom s razlogom;</li>
 *   <li>svakih 10 min ({@link #check()}): obnova, drift datoteka na nodeu i nestale labele; reload ({@code
 *       spaas.tls.reload}) ili restart kontejnera samo kad se par koji aplikacija koristi promijenio (sažetak u
 *       bazi, pa restart kontrolera ne restarta aplikacije);</li>
 *   <li>{@link #onRemoved}: brisanje direktorija certifikata i stanja obrisanog servisa;</li>
 *   <li>pažnja servisa: {@code cert-expiring} (< 14 dana), {@code cert-delivery-failed}, {@code cert-reload-failed}.</li>
 * </ul>
 * Certifikat se čita za prvo ime zahtjeva (njegov direktorij); Caddy svako ime iz {@code tls_automate_names} vodi kao
 * zaseban certifikat. Brave: NodeOps → RepoLock; repo se čita kratko pod RepoLockom, SSH uvijek izvan njega (osim
 * kuke deploya, koja radi tamo gdje i sam deploy; tamo je čitanje edgea ograničeno na {@link #HOOK_EDGE_TIMEOUT}).
 * Čekanja prvog certifikata su u {@code cert_wait} i nastavljaju se nakon restarta kontrolera ({@link
 * #resumePending}).
 */
@ApplicationScoped
public class CertDeliveryService implements ServiceDeployer.CertGate {

    private static final Logger LOG = Logger.getLogger(CertDeliveryService.class);

    public static final String KIND_EXPIRING = "cert-expiring";
    public static final String KIND_DELIVERY_FAILED = "cert-delivery-failed";
    public static final String KIND_RELOAD_FAILED = "cert-reload-failed";
    public static final String P12_PASSWORD = "TLS_P12_PASSWORD";

    static final Duration WAIT = Duration.ofMinutes(10);
    static final Duration POLL = Duration.ofSeconds(15);
    static final Duration CLAIM_WAIT = Duration.ofMinutes(30);
    static final Duration EXPIRING = Duration.ofDays(14);
    static final Duration CMD_TIMEOUT = Duration.ofMinutes(2);
    /** Najdulje čitanje s edgea u kuki deploya (može biti pod RepoLockom), umjesto {@link CaddyCertSource#TIMEOUT}. */
    static final Duration HOOK_EDGE_TIMEOUT = Duration.ofSeconds(10);
    /** {@link #HOOK_EDGE_TIMEOUT}; testovi ga skraćuju. */
    Duration hookEdgeTimeout = HOOK_EDGE_TIMEOUT;

    /** Caddyjev storage na edgeu. */
    public record Edge(String node, String certificatesDir, boolean internal) {}

    /** Servis na nodeu: compose i lozinka PKCS12 (null kad je nema). */
    public record Target(String service, String node, String basePath, byte[] compose, String p12Password) {}

    /** Edge i servisi s composeom (repo pročitan pod RepoLockom). */
    public record Snapshot(Edge edge, Map<String, Target> targets) {}

    /** Čitanje repoa; poziva se pod RepoLockom. */
    public interface Loader {
        Snapshot load();

        Edge edge();
    }

    /** Čitanje para iz Caddyjevog storagea ({@link CaddyCertSource}). */
    @FunctionalInterface
    public interface Source {
        Optional<CertPair> read(NodeExecutor edge, Edge e, String name);
    }

    private final CertDeliveryStore store;
    private final NodeExecutors executors;
    private final NodeOps nodeOps;
    private final ApplyStatus applyStatus;
    private final Loader loader;
    private final Source source;
    private final CertDelivery delivery;
    private final ServiceDeployer.Sleeper sleeper;
    private final Clock clock;
    /** Korak posla čekanja (isti naziv u uputama, docs/guide/tls-delivery.md). */
    public static final String WAIT_STEP = "Waiting for certificate";

    /** Pokreće posao čekanja; {@code work} vraća null ili razlog neuspjeha. */
    @FunctionalInterface
    public interface Waiter {
        void start(String service, java.util.function.Supplier<String> work);
    }

    /** U aplikaciji posao (JobService) s korakom {@link #WAIT_STEP}; bez njega vlastita virtualna nit. */
    Waiter async = (service, work) -> Thread.ofVirtual().name("cert-wait").start(work::get);

    @Inject
    public CertDeliveryService(CertDeliveryStore store, NodeExecutors executors, NodeOps nodeOps,
            ApplyStatus applyStatus, GitStore git, AgeIdentity identity, net.slavus.spaas.jobs.JobService jobs) {
        this(store, executors, nodeOps, applyStatus, new RepoLoader(git,
                new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity), CertDeliveryService::readCaddy,
                new CertDelivery(), CertDeliveryService::sleep, Clock.systemUTC());
        this.async = (service, work) -> jobs.start("Čekam certifikat " + service, "spaas", service, job -> {
            net.slavus.spaas.jobs.JobStep step = job.step(WAIT_STEP);
            String error = work.get();
            if (error == null) step.ok("certifikat isporučen, kontejneri pokrenuti");
            else step.fail(error);
        });
    }

    public CertDeliveryService(CertDeliveryStore store, NodeExecutors executors, NodeOps nodeOps,
            ApplyStatus applyStatus, Loader loader, Source source, CertDelivery delivery,
            ServiceDeployer.Sleeper sleeper, Clock clock) {
        this.store = store;
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.applyStatus = applyStatus;
        this.loader = loader;
        this.source = source;
        this.delivery = delivery;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    void register(@Observes StartupEvent ev) {
        ServiceDeployer.useCertGate(this);
        Thread.ofVirtual().name("cert-wait-resume").start(() -> {
            try {
                resumePending();
            } catch (RuntimeException e) {
                LOG.infof("Nastavak čekanja certifikata pri startu nije uspio (ponavlja provjera): %s", e.getMessage());
            }
        });
    }

    /** Čekanje prvog certifikata: zadnji cilj (compose, lozinka p12), unija kontejnera i rok. */
    record Pending(Target target, Set<String> containers, Instant deadline) {}

    /** Čekanja koja ovaj proces vodi (posao radi); red u {@code cert_wait} je njihova trajna kopija. */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    /**
     * Čekanja iz {@code cert_wait} za koja ovaj proces nema posao (restart kontrolera, posao koji je pukao): nastavljaju
     * se s istim rokom (početak + {@link #WAIT}; istekao rok daje još jedan pokušaj pa grešku). Čekanje obrisanog ili
     * premještenog servisa, ili servisa koji više ne traži certifikat, briše se. Poziva se pri startu i svakom
     * provjerom.
     */
    public void resumePending() {
        List<CertDeliveryStore.Wait> waits = store.waits().stream()
                .filter(w -> !pending.containsKey(w.service())).toList();
        if (waits.isEmpty()) return;
        Snapshot s = RepoLock.run(loader::load);
        for (CertDeliveryStore.Wait w : waits) {
            Target t = s.targets().get(w.service());
            synchronized (pending) {
                if (pending.containsKey(w.service())) continue;
                if (t == null || !t.node().equals(w.node()) || requests(t.compose()).isEmpty()) {
                    store.deleteWait(w.service());
                    continue;
                }
                Pending p = new Pending(t, new LinkedHashSet<>(w.containers()), w.startedAt().plus(WAIT));
                pending.put(t.service(), p);
                async.start(t.service(), () -> awaitAndStart(t.service(), p));
            }
        }
    }

    // ---------------------------------------------------------------- prije starta

    /**
     * Kuka deploya (nakon zapisa datoteka, prije {@code up}): isporučuje što Caddy već ima i vraća kontejnere koje
     * se ne smije pokrenuti; za njih pokreće (ili, dok čekanje već traje, dopunjuje) posao čekanja.
     */
    @Override
    public Set<String> beforeStart(NodeExecutor ex, String basePath, ServiceSpec spec, byte[] compose, EnvFile env,
            StringBuilder log) {
        List<TlsRequest> requests = requests(compose);
        if (requests.isEmpty()) return Set.of();
        Target t = new Target(spec.name(), spec.node(), basePath, compose, p12(env));
        String noPassword = p12Problem(t, requests);
        if (noPassword != null) throw new IllegalStateException(noPassword);
        Edge e = RepoLock.run(loader::edge);
        Set<String> missing;
        // Kuka radi tamo gdje deploy (ChangeService primjenjuje pod RepoLockom, kao i ostale SSH naredbe deploya).
        // Premještanje čitanja izvan brave značilo bi odgodu svakog TLS kontejnera do posla čekanja i na redeployu,
        // pa cijelo čitanje edgea (otvaranje SSH sesije, naredbe i čitanje datoteka) ima jedan rok
        // HOOK_EDGE_TIMEOUT; nedostupan ili spor edge daje odgodu (posao čekanja čita izvan RepoLocka s punim rokom),
        // osim kad na nodeu već leži važeći isporučeni par.
        try (NodeExecutor edgeEx = openBounded(e.node(), hookEdgeTimeout)) {
            removeStale(ex, t, requests);
            missing = sync(ex, edgeEx, e, t, requests, false);
        } catch (RuntimeException err) {
            LOG.infof("Certifikati servisa %s nisu isporučeni prije starta: %s", t.service(), err.getMessage());
            missing = new LinkedHashSet<>();
            for (TlsRequest r : requests) {
                if (!deliveredValid(ex, t, r)) missing.add(r.container());
            }
        }
        if (!missing.isEmpty()) {
            log.append("# čekam certifikat za kontejnere ").append(String.join(", ", missing))
                    .append(" (najviše ").append(WAIT.toMinutes()).append(" min, nakon primjene)\n");
            missing = withDependents(compose, missing);
            await(t, missing);
        }
        return missing;
    }

    /** Novo čekanje, ili dopuna čekanja koje već traje (zadnji cilj, unija kontejnera, isti rok). */
    private void await(Target t, Set<String> containers) {
        synchronized (pending) {
            Pending old = pending.get(t.service());
            if (old != null && old.target().node().equals(t.node())) {
                Set<String> all = new LinkedHashSet<>(old.containers());
                all.addAll(containers);
                pending.put(t.service(), new Pending(t, all, old.deadline()));
                store.putWait(new CertDeliveryStore.Wait(t.service(), t.node(), List.copyOf(all),
                        old.deadline().minus(WAIT)));
                return;
            }
            Instant now = clock.instant();
            Pending p = new Pending(t, new LinkedHashSet<>(containers), now.plus(WAIT));
            pending.put(t.service(), p);
            store.putWait(new CertDeliveryStore.Wait(t.service(), t.node(), List.copyOf(containers), now));
            async.start(t.service(), () -> awaitAndStart(t.service(), p));
        }
    }

    /** Deploy nakon kuke nije uspio: čekanje se otkazuje (posao ne pokreće kontejnere neuspjele primjene). */
    @Override
    public void deployFailed(String service) {
        synchronized (pending) {
            if (pending.remove(service) != null) store.deleteWait(service);
        }
    }

    /**
     * Posao „Čekam certifikat“: zauzima node (čeka da ga primjena pusti; nikad pod RepoLockom), do roka čeka par u
     * Caddyju, isporuči ga i pokrene kontejnere. Svaki krug čita zadnje stanje čekanja (redeploy ga dopunjuje). Nakon
     * isteka ili bilo koje greške: greška na imenu (razlog) i neuspjela primjena servisa; kontejneri ostaju
     * zaustavljeni. Red u {@code cert_wait} briše se kad posao završi, a ostaje kad je prekinut gašenjem kontrolera
     * (nastavlja ga start ili provjera).
     */
    String awaitAndStart(String service, Pending start) {
        String node = start.target().node();
        try {
            nodeOps.claim(node, "čekam certifikat za " + service, CLAIM_WAIT);
            try {
                return nodeOps.asOwner(node, () -> waitLoop(service, node));
            } finally {
                nodeOps.release(node);
            }
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                synchronized (pending) {
                    Pending cur = pending.get(service);
                    if (cur != null && cur.target().node().equals(node)) pending.remove(service);
                }
                throw e; // gašenje: red ostaje, čekanje se nastavlja
            }
            Pending cur = pending.get(service);
            Pending p = cur != null && cur.target().node().equals(node) ? cur : start;
            String reason = failAll(p.target(), requests(p.target().compose()), p.containers(),
                    "Certifikat nije isporučen: " + e.getMessage());
            finish(service, node);
            return reason;
        }
    }

    /** Kraj čekanja na {@code node} (ne dira novije čekanje istog servisa na drugom nodeu). */
    private void finish(String service, String node) {
        synchronized (pending) {
            Pending cur = pending.get(service);
            if (cur != null && cur.target().node().equals(node)) {
                pending.remove(service);
                store.deleteWait(service);
            }
        }
    }

    private String waitLoop(String service, String node) {
        try (NodeExecutor n = executors.forNode(node)) {
            while (true) {
                Pending p = pending.get(service);
                if (p == null) return "Čekanje certifikata otkazano: primjena servisa nije uspjela";
                if (!p.target().node().equals(node)) return null; // novo čekanje na drugom nodeu
                Target t = p.target();
                List<TlsRequest> requests = requests(t.compose());
                Set<String> containers = p.containers();
                Set<String> missing;
                try {
                    Edge e = RepoLock.run(loader::edge);
                    try (NodeExecutor edgeEx = executors.forNode(e.node())) {
                        missing = sync(n, edgeEx, e, t, requests, false);
                    }
                } catch (RuntimeException err) {
                    if (Thread.currentThread().isInterrupted()) throw err;
                    LOG.infof("Čekanje certifikata za %s: %s", t.service(), err.getMessage());
                    missing = new LinkedHashSet<>(containers);
                }
                missing.retainAll(containers);
                if (missing.isEmpty()) {
                    String cmd = ComposeCmd.of(t.basePath(), t.service()) + " up -d "
                            + String.join(" ", containers.stream().map(ComposeCmd::quote).toList());
                    ExecResult r = n.exec(cmd, CMD_TIMEOUT);
                    if (!r.ok()) {
                        String reason = failAll(t, requests, containers, "Certifikat je isporučen, ali pokretanje"
                                + " nije uspjelo: " + tail(r));
                        finish(service, node);
                        return reason;
                    }
                    synchronized (pending) {
                        Pending cur = pending.get(service);
                        // redeploy je u međuvremenu dodao kontejnere: još jedan krug
                        if (cur == null || !cur.target().node().equals(node) || containers.containsAll(cur.containers())) {
                            finish(service, node);
                            return null;
                        }
                    }
                    continue;
                }
                if (!clock.instant().isBefore(p.deadline())) {
                    String reason = failAll(t, requests, missing, "Certifikat nije stigao u " + WAIT.toMinutes()
                            + " min; servis nije pokrenut. Provjeri da DNS imena pokazuje na gateway (HTTP-01), postavke"
                            + " DNS providera i ACME ograničenja (rate limit)");
                    finish(service, node);
                    return reason;
                }
                sleeper.sleep(POLL);
            }
        }
    }

    private String failAll(Target t, List<TlsRequest> requests, Set<String> containers, String reason) {
        for (TlsRequest r : requests) {
            if (!containers.contains(r.container())) continue;
            String name = r.names().get(0);
            Optional<CertDeliveryStore.Row> row = store.get(t.service(), name);
            store.put(new CertDeliveryStore.Row(t.service(), name, t.node(), row.map(CertDeliveryStore.Row::hash)
                    .orElse(null), row.map(CertDeliveryStore.Row::notAfter).orElse(null),
                    row.map(CertDeliveryStore.Row::issuer).orElse(null),
                    row.map(CertDeliveryStore.Row::deliveredAt).orElse(null), reason + " (" + name + ")",
                    row.map(CertDeliveryStore.Row::reloadError).orElse(null)));
        }
        applyStatus.record(t.service(), false);
        return reason;
    }

    /**
     * Isporuka odmah (API „isporuči sada“): kao provjera obnove, samo za {@code service}, uz čekanje zauzetog noda do
     * {@link NodeOps#requestWait}. Vraća po ime što je isporučeno ili zašto nije.
     *
     * @throws IllegalArgumentException servis ne postoji ili ne traži certifikat
     * @throws IllegalStateException nijedan certifikat nije isporučen (poruka navodi razloge)
     */
    public List<String> deliverNow(String service) {
        Snapshot s = RepoLock.run(loader::load);
        Target t = s.targets().get(service);
        List<TlsRequest> requests = t == null ? List.of() : requests(t.compose());
        if (requests.isEmpty()) {
            throw new IllegalArgumentException("Servis " + service + " ne traži certifikat (spaas.tls.name)");
        }
        nodeOps.hold(t.node(), "isporuka certifikata " + service, () -> {
            try (NodeExecutor n = executors.forNode(t.node());
                    NodeExecutor edge = executors.forNode(s.edge().node())) {
                removeStale(n, t, requests);
                sync(n, edge, s.edge(), t, requests, true);
            }
            return null;
        });
        List<String> report = new ArrayList<>();
        int delivered = 0;
        for (TlsRequest r : requests) {
            String name = r.names().get(0);
            CertDeliveryStore.Row row = store.get(service, name).orElse(null);
            if (row == null || row.error() != null) {
                report.add(name + ": nije isporučen (" + (row == null ? "nema stanja" : row.error()) + ")");
                continue;
            }
            delivered++;
            report.add(name + ": isporučen na " + row.node() + ", istječe " + row.notAfter()
                    + (row.reloadError() != null ? "; " + row.reloadError() : ""));
        }
        if (delivered == 0) throw new IllegalStateException(String.join("; ", report));
        return report;
    }

    // ---------------------------------------------------------------- obnova

    /** Provjera obnove, drifta i nestalih labela; node zauzet drugom operacijom preskače se do sljedeće provjere. */
    @Scheduled(every = "10m", delayed = "2m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void check() {
        try {
            resumePending();
        } catch (RuntimeException e) {
            LOG.infof("Nastavak čekanja certifikata nije uspio: %s", e.getMessage());
        }
        Snapshot s = RepoLock.run(loader::load);
        for (CertDeliveryStore.Row r : store.all()) {
            if (!s.targets().containsKey(r.service())) store.delete(r.service(), r.name());
        }
        NodeExecutor edgeEx = null;
        try {
            for (Target t : s.targets().values()) {
                List<TlsRequest> requests = requests(t.compose());
                if (requests.isEmpty() && store.forService(t.service()).isEmpty()) continue;
                if (pending.containsKey(t.service())) continue;
                if (!nodeOps.tryClaim(t.node(), "provjera certifikata " + t.service())) continue;
                try {
                    if (edgeEx == null && !requests.isEmpty()) edgeEx = executors.forNode(s.edge().node());
                    NodeExecutor edge = edgeEx;
                    nodeOps.asOwner(t.node(), () -> {
                        try (NodeExecutor n = executors.forNode(t.node())) {
                            removeStale(n, t, requests);
                            if (!requests.isEmpty()) sync(n, edge, s.edge(), t, requests, true);
                        }
                    });
                } catch (RuntimeException e) {
                    LOG.infof("Provjera certifikata servisa %s nije uspjela: %s", t.service(), e.getMessage());
                } finally {
                    nodeOps.release(t.node());
                }
            }
        } finally {
            if (edgeEx != null) edgeEx.close();
        }
    }

    /**
     * Isporuka svih zahtjeva servisa; vraća kontejnere čiji par nije isporučen. {@code mayReload}: aplikacija radi pa
     * se nakon promjene para reloada/restarta; inače (prije starta) se novi sažetak bilježi tek kad ga aplikacija
     * sigurno koristi (novi node ili prvi put), a promjena na istom nodeu ostaje provjeri obnove.
     */
    Set<String> sync(NodeExecutor node, NodeExecutor edge, Edge e, Target t, List<TlsRequest> requests,
            boolean mayReload) {
        Set<String> missing = new LinkedHashSet<>();
        Path dir = Path.of(t.basePath(), t.service());
        for (TlsRequest r : requests) {
            String name = r.names().get(0);
            Optional<CertDeliveryStore.Row> row = store.get(t.service(), name);
            Optional<CertPair> pair;
            try {
                pair = source.read(edge, e, name);
            } catch (RuntimeException err) {
                if (!mayReload && deliveredValid(node, t, r)) continue; // važeći par već na nodeu: bez odgode
                error(t, name, row, "Čitanje certifikata s gatewaya nije uspjelo: " + err.getMessage());
                missing.add(r.container());
                continue;
            }
            if (r.format() == TlsRequest.Format.PKCS12 && t.p12Password() == null) {
                error(t, name, row, P12_HINT);
                missing.add(r.container());
                continue;
            }
            if (pair.isEmpty()) {
                if (mayReload) error(t, name, row, "Caddy nema važeći certifikat za " + name);
                missing.add(r.container());
                continue;
            }
            CertPair c = pair.get();
            try {
                if (!c.sha256().equals(delivery.deliveredHash(node, dir, r).orElse(null))) {
                    delivery.deliver(node, dir, r, c, Optional.ofNullable(t.p12Password()).map(String::toCharArray));
                }
            } catch (RuntimeException err) {
                error(t, name, row, "Isporuka certifikata nije uspjela: " + err.getMessage());
                missing.add(r.container());
                continue;
            }
            boolean sameNode = row.isPresent() && t.node().equals(row.get().node()) && row.get().hash() != null;
            boolean changed = sameNode && !c.sha256().equals(row.get().hash());
            String hash = c.sha256();
            String reloadError = row.map(CertDeliveryStore.Row::reloadError).orElse(null);
            if (changed && mayReload) {
                reloadError = reload(node, t, r);
                if (reloadError != null) hash = row.get().hash();
            } else if (changed) {
                hash = row.get().hash();
            } else if (!sameNode) {
                reloadError = null;
            }
            Instant at = row.isPresent() && c.sha256().equals(row.get().hash()) && row.get().deliveredAt() != null
                    ? row.get().deliveredAt() : clock.instant();
            store.put(new CertDeliveryStore.Row(t.service(), name, t.node(), hash, c.notAfter(), c.issuer(), at, null,
                    reloadError));
        }
        return missing;
    }

    /** Reload ili restart kontejnera koji radi; null kad je uspio ili kontejner ne radi (novi par čita pri startu). */
    private String reload(NodeExecutor node, Target t, TlsRequest r) {
        String cmd = ComposeCmd.of(t.basePath(), t.service());
        ExecResult ps = node.exec(cmd + " ps --format json", CMD_TIMEOUT);
        if (ps.ok() && !ServiceDeployer.running(ps.stdout()).contains(r.container())) return null;
        String run = r.reload() != null && !r.reload().isEmpty()
                ? cmd + " exec -T " + quote(r.container()) + " "
                        + String.join(" ", r.reload().stream().map(ComposeCmd::quote).toList())
                : cmd + " restart " + quote(r.container());
        ExecResult res = node.exec(run, CMD_TIMEOUT);
        if (res.ok()) return null;
        return (r.reload() != null && !r.reload().isEmpty() ? "Reload" : "Restart") + " kontejnera " + r.container()
                + " nakon obnove certifikata nije uspio: " + tail(res);
    }

    private void error(Target t, String name, Optional<CertDeliveryStore.Row> row, String message) {
        store.put(new CertDeliveryStore.Row(t.service(), name, t.node(), row.map(CertDeliveryStore.Row::hash)
                .orElse(null), row.map(CertDeliveryStore.Row::notAfter).orElse(null),
                row.map(CertDeliveryStore.Row::issuer).orElse(null),
                row.map(CertDeliveryStore.Row::deliveredAt).orElse(null), message,
                row.map(CertDeliveryStore.Row::reloadError).orElse(null)));
    }

    // ---------------------------------------------------------------- uklanjanje

    /** Imena koja servis više ne traži: brisanje njihovih direktorija na nodeu i stanja. */
    private void removeStale(NodeExecutor node, Target t, List<TlsRequest> requests) {
        Set<String> wanted = new LinkedHashSet<>();
        requests.forEach(r -> wanted.add(r.names().get(0)));
        for (CertDeliveryStore.Row row : store.forService(t.service())) {
            if (wanted.contains(row.name())) continue;
            String certs = t.basePath() + "/" + t.service() + "/_data/" + TlsRequests.CERTS_DIR + "/";
            String d = TlsRequests.dirName(row.name());
            rm(node, quote(certs + d) + " " + quote(certs + CertDelivery.STAGING + "/" + d));
            store.delete(t.service(), row.name());
        }
    }

    /**
     * Servis je obrisan: briše {@code _data/certs} na nodeu (ako je još tamo) i stanje. Ime ostaje u Caddyju dok ga
     * traži neki drugi servis ({@link CaddyCertNames}), a isporuka drugim servisima se ne dira.
     */
    public void onRemoved(String service, String node, String basePath) {
        try (NodeExecutor ex = executors.forNode(node)) {
            rm(ex, quote(basePath + "/" + service + "/_data/" + TlsRequests.CERTS_DIR));
        } catch (RuntimeException e) {
            LOG.infof("Direktorij certifikata obrisanog servisa %s nije obrisan: %s", service, e.getMessage());
        }
        store.deleteService(service);
    }

    private static void rm(NodeExecutor node, String quotedPaths) {
        ExecResult r = node.exec("rm -rf -- " + quotedPaths, CMD_TIMEOUT);
        if (!r.ok()) throw new IllegalStateException("Brisanje certifikata nije uspjelo: " + tail(r));
    }

    // ---------------------------------------------------------------- pažnja

    /** Pažnja servisa; greška baze se samo bilježi. */
    public List<Attention> issues(String service) {
        List<Attention> out = new ArrayList<>();
        try {
            Instant soon = clock.instant().plus(EXPIRING);
            for (CertDeliveryStore.Row r : store.forService(service)) {
                if (r.error() != null) {
                    out.add(new Attention(KIND_DELIVERY_FAILED, "error", r.error(), r.name()));
                }
                if (r.reloadError() != null) {
                    out.add(new Attention(KIND_RELOAD_FAILED, "error", r.reloadError(), r.name()));
                }
                if (r.notAfter() != null && r.notAfter().isBefore(soon)) {
                    boolean expired = !r.notAfter().isAfter(clock.instant());
                    out.add(new Attention(KIND_EXPIRING, expired ? "error" : "warn", "Certifikat za " + r.name()
                            + (expired ? " je istekao " : " istječe ") + r.notAfter() + " (Caddy ga nije obnovio)",
                            r.name()));
                }
            }
        } catch (RuntimeException e) {
            LOG.warnf("Čitanje cert_delivery za %s nije uspjelo: %s", service, e.getMessage());
        }
        return out;
    }

    // ---------------------------------------------------------------- pomoćno

    static List<TlsRequest> requests(byte[] compose) {
        if (compose == null) return List.of();
        try {
            return TlsRequests.parse(ComposeFile.parse(compose)).stream().filter(r -> !r.names().isEmpty()).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * {@code deferred} i svi kontejneri koji o njima ovise ({@code depends_on}, tranzitivno): {@code up} ovisnika bi
     * odgođeni kontejner podigao kao ovisnost, bez certifikata.
     */
    static Set<String> withDependents(byte[] compose, Set<String> deferred) {
        Set<String> out = new LinkedHashSet<>(deferred);
        ComposeFile cf;
        try {
            cf = ComposeFile.parse(compose);
        } catch (RuntimeException e) {
            return out;
        }
        boolean grew = true;
        while (grew) {
            grew = false;
            for (String c : cf.containers()) {
                if (out.contains(c)) continue;
                Object deps = cf.raw(c, "depends_on");
                java.util.Collection<?> names = deps instanceof Map<?, ?> m ? m.keySet()
                        : deps instanceof java.util.Collection<?> l ? l : List.of();
                if (names.stream().anyMatch(n -> out.contains(String.valueOf(n)))) {
                    out.add(c);
                    grew = true;
                }
            }
        }
        return out;
    }

    static final String P12_HINT = "spaas.tls.format pkcs12 traži tajnu " + P12_PASSWORD + " u .env servisa: dodaj"
            + " je (Tajne servisa) ili spremi servis kroz spaas, koji je generira";

    /** Servis traži pkcs12, a lozinke nema: poruka s uputom (deploy pada odmah, ne nakon 10 min čekanja). */
    static String p12Problem(Target t, List<TlsRequest> requests) {
        boolean p12 = requests.stream().anyMatch(r -> r.format() == TlsRequest.Format.PKCS12);
        return p12 && t.p12Password() == null ? "Servis " + t.service() + ": " + P12_HINT : null;
    }

    /** Na nodeu već leži isporučeni par koji nije istekao (zapis u bazi za taj node i datoteke na nodeu). */
    private boolean deliveredValid(NodeExecutor node, Target t, TlsRequest r) {
        try {
            Optional<CertDeliveryStore.Row> row = store.get(t.service(), r.names().get(0));
            return row.isPresent() && t.node().equals(row.get().node()) && row.get().hash() != null
                    && row.get().notAfter() != null && row.get().notAfter().isAfter(clock.instant())
                    && delivery.deliveredHash(node, Path.of(t.basePath(), t.service()), r).isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Izvršitelj edgea s jednim rokom {@code max} za sve: otvaranje SSH sesije (u zasebnoj niti), naredbe i čitanje
     * datoteka ({@code cat} kroz {@code exec} s preostalim vremenom).
     */
    NodeExecutor openBounded(String node, Duration max) {
        long deadline = System.nanoTime() + max.toNanos();
        java.util.concurrent.CompletableFuture<NodeExecutor> f = new java.util.concurrent.CompletableFuture<>();
        Thread.ofVirtual().name("cert-edge-open").start(() -> {
            try {
                f.complete(executors.forNode(node));
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
        });
        try {
            return bounded(f.get(max.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS), deadline);
        } catch (java.util.concurrent.TimeoutException e) {
            f.thenAccept(NodeExecutor::close);
            throw new IllegalStateException("Gateway " + node + " nije odgovorio u " + max.toSeconds() + " s");
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof RuntimeException re ? re
                    : new IllegalStateException("Spajanje na gateway " + node + " nije uspjelo", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            f.thenAccept(NodeExecutor::close);
            throw new IllegalStateException("Spajanje na gateway prekinuto", e);
        }
    }

    /**
     * Izvršitelj s rokom {@code deadline} ({@link System#nanoTime()}): svaka naredba dobiva pola preostalog vremena
     * (SSH čeka otvaranje kanala i izlaz zasebno), {@code read} ide kroz {@code cat}; nakon roka baca.
     */
    static NodeExecutor bounded(NodeExecutor ex, long deadline) {
        return new NodeExecutor() {
            private Duration left(Duration timeout) {
                long rest = deadline - System.nanoTime();
                if (rest <= 0) throw new IllegalStateException("Rok za čitanje s gatewaya je istekao");
                return min(timeout, Duration.ofNanos(Math.max(1, rest / 2)));
            }

            @Override
            public ExecResult exec(String command, Duration timeout) {
                return ex.exec(command, left(timeout));
            }

            @Override
            public ExecResult exec(String command, byte[] stdin, Duration timeout) {
                return ex.exec(command, stdin, left(timeout));
            }

            @Override
            public void write(String path, byte[] content, String mode) {
                throw new UnsupportedOperationException("gateway se u kuki samo čita");
            }

            @Override
            public Optional<byte[]> read(String path) {
                String q = quote(path);
                ExecResult r = ex.exec("[ -e " + q + " ] || exit 3; cat -- " + q, left(Duration.ofSeconds(60)));
                if (r.exitCode() == 3) return Optional.empty();
                if (!r.ok()) throw new IllegalStateException("Čitanje " + path + " nije uspjelo: " + r.stderr().strip());
                return Optional.of(r.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }

            @Override
            public void close() {
                ex.close();
            }
        };
    }

    private static Duration min(Duration a, Duration b) {
        return a == null || a.compareTo(b) > 0 ? b : a;
    }

    private static Set<String> containers(List<TlsRequest> requests) {
        Set<String> out = new LinkedHashSet<>();
        requests.forEach(r -> out.add(r.container()));
        return out;
    }

    /**
     * Servis traži {@code pkcs12}, a {@code env} nema lozinku: zadržava se ona iz {@code old} (zahtjev bez ključa ne
     * smije promijeniti lozinku već isporučenog p12), inače se generira nova (32 znaka, tajna).
     */
    public static EnvFile withP12Password(byte[] compose, EnvFile old, EnvFile env) {
        if (p12(env) != null) return env;
        if (requests(compose).stream().noneMatch(r -> r.format() == TlsRequest.Format.PKCS12)) return env;
        String kept = p12(old);
        return env.with(P12_PASSWORD, kept != null ? kept : randomPassword());
    }

    private static String randomPassword() {
        // SecureRandom po pozivu: native image ne smije zapeći sjeme u image heap
        byte[] raw = new byte[24];
        new java.security.SecureRandom().nextBytes(raw);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static String p12(EnvFile env) {
        if (env == null) return null;
        return env.entries().stream().filter(e -> P12_PASSWORD.equals(e.key())).map(EnvEntry::value)
                .filter(v -> v != null && !v.isEmpty()).findFirst().orElse(null);
    }

    private static String tail(ExecResult r) {
        String s = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        return s.length() > 300 ? s.substring(s.length() - 300) : s;
    }

    private static Optional<CertPair> readCaddy(NodeExecutor edge, Edge e, String name) {
        return new CaddyCertSource(e.certificatesDir(), e.internal()).read(edge, name);
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Čekanje certifikata prekinuto", e);
        }
    }

    /** Repo: edge, servisi s composeom; lozinka PKCS12 dešifrira se samo za servis koji traži pkcs12. */
    static final class RepoLoader implements Loader {
        private final GitStore git;
        private final net.slavus.spaas.secrets.AgeCrypto crypto;
        private final AgeIdentity identity;

        RepoLoader(GitStore git, net.slavus.spaas.secrets.AgeCrypto crypto, AgeIdentity identity) {
            this.git = git;
            this.crypto = crypto;
            this.identity = identity;
        }

        @Override
        public Snapshot load() {
            ClusterState st = ClusterState.load(git);
            // korisnikov Caddy: spaas ne čita njegove certifikate, pa nema ni ciljeva isporuke
            if (st.cluster().externalCaddy()) return new Snapshot(null, Map.of());
            Map<String, Target> targets = new LinkedHashMap<>();
            st.services().forEach((name, spec) -> {
                NodeConfig n = st.nodes().get(spec.node());
                byte[] compose = st.compose(name);
                if (n == null || compose == null) return;
                String p12 = null;
                if (requests(compose).stream().anyMatch(r -> r.format() == TlsRequest.Format.PKCS12)) {
                    try {
                        p12 = p12(st.env(name, crypto, identity.current()));
                    } catch (RuntimeException e) {
                        LOG.infof("Lozinka PKCS12 servisa %s nije pročitana: %s", name, e.getMessage());
                    }
                }
                targets.put(name, new Target(name, spec.node(), basePath(n, st.cluster()), compose, p12));
            });
            return new Snapshot(edge(st), targets);
        }

        @Override
        public Edge edge() {
            return edge(ClusterState.load(git));
        }

        private static Edge edge(ClusterState st) {
            ClusterConfig c = st.cluster();
            NodeConfig e = st.nodes().get(c.edgeNode());
            if (e == null) throw new IllegalStateException("Gateway node ne postoji u nodes/: " + c.edgeNode());
            net.slavus.spaas.caddy.CaddyExternalException.requireManaged(c, "Isporuka certifikata");
            return new Edge(e.name(), CaddyCertSource.certificatesDir(basePath(e, c), c.caddyDir()),
                    c.tlsMode() == ClusterConfig.TlsMode.INTERNAL);
        }

        private static String basePath(NodeConfig n, ClusterConfig c) {
            return n.basePath() != null && !n.basePath().isBlank() ? n.basePath() : c.basePath();
        }
    }
}
