package net.slavus.spaas.sync;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** Prati remote: fast-forward, pa primjenjuje servise (i Caddy) čije su datoteke promijenjene. */
@ApplicationScoped
public class RepoWatcher {

    static final String DIVERGED = "lokalna i udaljena grana su se razišle";
    private static final String SERVICES = "services/";
    private static final Logger LOG = Logger.getLogger(RepoWatcher.class);

    private final GitStore git;
    private final NodeExecutors executors;
    private final ServiceDeployer deployer;
    private final CaddyApplier caddy;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final boolean enabled;
    private final ApplyState applyState;
    /** Null: bez instalacije backupa (testovi koji je ne trebaju). */
    private final BackupInstaller backupInstaller;
    private final ServiceBusy busy;
    private final NodeOps nodeOps;
    private volatile String lastError;
    /** Null: bez WireGuarda (testovi koji ga ne trebaju). */
    private volatile WireguardService wireguard;
    /**
     * {@code wireguard/external/} se promijenio s remotea (ili kontroler je upravo krenuo): edge treba
     * {@code syncEdge} nakon otpuštanja RepoLocka. Ostaje postavljen dok sinkronizacija ne uspije.
     */
    private final AtomicBoolean wgDirty = new AtomicBoolean(true);
    /** Krug iz rasporeda ili {@link #syncNow()} upravo radi. */
    private final AtomicBoolean running = new AtomicBoolean();
    /** Traženo je još jedno usklađivanje (spaja se u jedan krug). */
    private final AtomicBoolean again = new AtomicBoolean();
    /** {@link #syncSoon()} je već zakazao odgođeni krug. */
    private final AtomicBoolean soonScheduled = new AtomicBoolean();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile Executor async = r -> Thread.ofVirtual().name("spaas-sync-now").start(r);
    private volatile Consumer<Duration> sleeper = RepoWatcher::sleep;

    /** Odgoda kruga za ograničeni poziv webhooka (jednako prozoru ograničenja). */
    static final Duration SOON_DELAY = Duration.ofSeconds(1);

    @Inject
    public RepoWatcher(GitStore git, NodeExecutors executors,
            ApplyState applyState, BackupInstaller backupInstaller, ServiceBusy busy, NodeOps nodeOps,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl) {
        this(git, executors, new ServiceDeployer(), new CaddyApplier(nodeOps), new JaggedAgeCrypto(),
                () -> AgeKeys.load(Path.of(keysDir, "age.key")), applyState, backupInstaller, busy, nodeOps,
                repoUrl.filter(u -> !u.isBlank()).isPresent());
    }

    public RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity, ApplyState applyState) {
        this(git, executors, deployer, caddy, crypto, identity, applyState, null, new ServiceBusy(), new NodeOps(),
                true);
    }

    public RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity, ApplyState applyState, BackupInstaller backupInstaller) {
        this(git, executors, deployer, caddy, crypto, identity, applyState, backupInstaller, new ServiceBusy(),
                new NodeOps(), true);
    }

    /** {@code busy}: zauzeti servisi (vraćanje backupa) čija se primjena odgađa. */
    public RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity, ApplyState applyState, BackupInstaller backupInstaller,
            ServiceBusy busy) {
        this(git, executors, deployer, caddy, crypto, identity, applyState, backupInstaller, busy, new NodeOps(),
                true);
    }

    /** {@code nodeOps}: primjena na zauzetom nodeu (npr. restart, ojačavanje) se odgađa. */
    public RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity, ApplyState applyState, BackupInstaller backupInstaller,
            ServiceBusy busy, NodeOps nodeOps) {
        this(git, executors, deployer, caddy, crypto, identity, applyState, backupInstaller, busy, nodeOps, true);
    }

    /** Za testove spajanja krugova (krug je nadjačan): bez repoa i noda. */
    RepoWatcher(boolean enabled) {
        this(null, null, null, null, null, null, null, null, new ServiceBusy(), new NodeOps(), enabled);
    }

    private RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity, ApplyState applyState, BackupInstaller backupInstaller,
            ServiceBusy busy, NodeOps nodeOps, boolean enabled) {
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.applyState = applyState;
        this.backupInstaller = backupInstaller;
        this.git = git;
        this.executors = executors;
        this.deployer = deployer;
        this.caddy = caddy;
        this.crypto = crypto;
        this.identity = identity;
        this.enabled = enabled;
    }

    /** Vanjski WireGuard peerovi gurnuti u git stižu na edge kroz {@link WireguardService#syncEdge}. */
    @Inject
    public void setWireguard(WireguardService wireguard) {
        this.wireguard = wireguard;
    }

    /** Zadnja greška (hrvatski tekst) ili null kad je zadnje usklađivanje prošlo bez greške. */
    public String lastError() {
        return lastError;
    }

    /** Servisi čija primjena s remotea još nije uspjela (trajno u bazi, preživljava restart). */
    public Set<String> pendingServices() {
        return applyState.pendingServices();
    }

    @Scheduled(every = "60s", delayed = "30s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledSync() {
        if (enabled) {
            again.set(true);
            if (running.compareAndSet(false, true)) {
                drain(); // na dretvi rasporeda
            }
        }
    }

    /** Prati li kontroler remote (bez {@code spaas.repo-url} nema usklađivanja ni webhooka). */
    public boolean isEnabled() {
        return enabled;
    }

    /** Poziva se nakon svakog kruga iz rasporeda ili {@link #syncNow()} (npr. osvježavanje tajne webhooka). */
    public void onSynced(Runnable listener) {
        listeners.add(listener);
    }

    /**
     * Sinkronizacija izvan rasporeda (webhook): krug se pokreće u pozadini i poziv se odmah vraća. Ako krug (iz
     * rasporeda ili webhooka) već radi, samo se označi da nakon njega treba još jedan; više takvih poziva daje
     * jedan krug, a dva kruga nikad ne rade paralelno.
     */
    public void syncNow() {
        if (!enabled) {
            return;
        }
        again.set(true);
        if (running.compareAndSet(false, true)) {
            async.execute(this::drain);
        }
    }

    /**
     * Kao {@link #syncNow()}, ali bez trenutnog pokretanja: ako krug radi, zahtjev se spaja s njim; inače se jedan
     * krug pokreće nakon {@link #SOON_DELAY} (ograničeni pozivi webhooka se tako ne gube).
     */
    public void syncSoon() {
        if (!enabled) {
            return;
        }
        again.set(true);
        if (running.get() || !soonScheduled.compareAndSet(false, true)) {
            return; // krug koji radi ponovno provjerava zahtjev prije otpuštanja; odgođeni je već zakazan
        }
        async.execute(() -> {
            try {
                sleeper.accept(SOON_DELAY);
            } finally {
                soonScheduled.set(false);
            }
            if (again.get() && running.compareAndSet(false, true)) {
                drain();
            }
        });
    }

    /** Za testove: pozadinski zadaci i čekanje odgode bez stvarnih dretvi. */
    void async(Executor executor, Consumer<Duration> sleep) {
        this.async = executor;
        this.sleeper = sleep;
    }

    /** Pozivatelj drži {@link #running}; vrti krugove dok ima zahtjeva, pa ga otpušta. */
    private void drain() {
        do {
            try {
                while (again.getAndSet(false)) {
                    sync();
                    notifyListeners();
                }
            } finally {
                running.set(false);
            }
            // zahtjev stigao između zadnje provjere i otpuštanja: preuzmi ga, osim ako ga je preuzeo netko drugi
        } while (again.get() && running.compareAndSet(false, true));
    }

    private void notifyListeners() {
        for (Runnable l : listeners) {
            try {
                l.run();
            } catch (RuntimeException e) {
                LOG.warn("Slušatelj nakon usklađivanja nije uspio", e);
            }
        }
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Vatrozid edgea koji čeka (L4 portovi, {@code l4Allow}), kad je Caddy primijenjen: izvan RepoLocka, uz edge
     * {@link NodeOps} bez čekanja (zauzet edge: idući krug). Skripta je ona iz gita u trenutku primjene.
     */
    private void drainEdgeFirewall() {
        if (applyState == null || !applyState.edgeFirewallPending() || applyState.caddyPending() || git == null) return;
        String edge;
        try {
            edge = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        } catch (RuntimeException e) {
            return;
        }
        if (edge == null || !nodeOps.tryClaim(edge, "vatrozid edgea (L4 portovi)")) return;
        try (NodeExecutor ex = executors.forNode(edge)) {
            String err = net.slavus.spaas.caddy.EdgeFirewall.applyPending(git, ex, edge);
            if (err == null) {
                applyState.setEdgeFirewallPending(false);
            } else {
                lastError = lastError == null ? err : lastError + "; " + err;
            }
        } catch (RuntimeException e) {
            String err = "Vatrozid edgea nije primijenjen: " + e.getMessage();
            lastError = lastError == null ? err : lastError + "; " + err;
        } finally {
            nodeOps.release(edge);
        }
    }

    /** Jedan krug: nikad ne baca; greške se bilježe u {@link #lastError()}, a neuspjeli servisi ponavljaju. */
    public void sync() {
        List<String> applied = new ArrayList<>();
        RepoLock.run(() -> {
            try {
                lastError = doSync(applied);
            } catch (RuntimeException e) {
                lastError = "Praćenje remotea nije uspjelo: " + e.getMessage();
                LOG.warn(lastError, e);
            }
        });
        WireguardService wg = wireguard;
        if (wg != null && wgDirty.getAndSet(false)) {
            // izvan RepoLocka (redoslijed brava edgeLock pa RepoLock); greška ide u lastError i pažnju edgea
            try {
                wg.syncEdge();
            } catch (RuntimeException e) {
                wgDirty.set(true);
                String err = "WireGuard vanjskih peerova nije sinkroniziran: " + e.getMessage();
                LOG.warn(err, e);
                lastError = lastError == null ? err : lastError + "; " + err;
            }
        }
        drainEdgeFirewall();
        if (backupInstaller != null) {
            // nakon otpuštanja RepoLocka: lozinka ako nedostaje (servis iz git pusha), skripta i raspored prate
            // primijenjeni app.yml; greška ne ruši primjenu (bilježi je instalater)
            applied.forEach(backupInstaller::installAfterApply);
        }
    }

    /** {@code applied} dobiva uspješno primijenjene servise. */
    private String doSync(List<String> applied) {
        SyncResult r = git.fetchAndFastForward();
        if (r.diverged()) {
            return DIVERGED;
        }
        // promjene s remotea (i one koje je dohvatio netko drugi: spremanje, drift) trajno postaju naše za primjenu;
        // nakon restarta se primjenjuje samo ono što je ovdje zabilježeno, nikad nepoznat drift
        Set<String> drained = new TreeSet<>();
        Set<String> appYmlChanged = new TreeSet<>();
        boolean caddyFile = false;
        for (String p : git.drainRemoteChanges()) {
            if (p.startsWith(RepoPaths.wgExternalDir() + "/")) {
                wgDirty.set(true);
            } else if (p.equals(RepoPaths.caddyfile()) || p.startsWith(RepoPaths.caddyConfDir() + "/")
                    || p.startsWith(RepoPaths.routesDir() + "/")) {
                caddyFile = true;
            } else if (p.startsWith(SERVICES)) {
                String rest = p.substring(SERVICES.length());
                int slash = rest.indexOf('/');
                if (slash > 0) {
                    drained.add(rest.substring(0, slash));
                    if (rest.substring(slash + 1).equals("app.yml")) {
                        appYmlChanged.add(rest.substring(0, slash));
                        caddyFile = true;
                    }
                }
            }
        }
        applyState.addPending(drained, caddyFile);

        Set<String> toApply = new TreeSet<>(applyState.pendingServices());
        boolean caddyChanged = applyState.caddyPending();
        if (toApply.isEmpty() && !caddyChanged) {
            return null;
        }
        ChangeChecks.DomainOwnership ownership = new ChangeChecks.DomainOwnership(applyState.domainOwners(),
                appYmlChanged);

        ClusterState state = ClusterState.load(git);
        List<String> errors = new ArrayList<>();
        for (String svc : toApply) {
            ServiceSpec spec = state.services().get(svc);
            byte[] compose = state.compose(svc);
            if (spec == null || !spec.isManaged() || compose == null) {
                applyState.removePending(svc); // obrisan, preuzet ili nepotpun servis, nema što primijeniti
                continue;
            }
            if (busy.reason(svc).isPresent()) {
                // npr. vraćanje backupa: primjena ostaje na čekanju i ponavlja se kad posao završi
                LOG.infof("Primjena servisa %s odgođena: %s", svc, busy.reason(svc).orElse(""));
                continue;
            }
            // s remotea vrijede ista pravila kao za spremanje iz GUI-ja; neispravan servis čeka ispravak
            String err = ChangeChecks.violations(svc, spec, compose, state, state.services(), ownership);
            if (err == null) {
                // pod RepoLockom: node se samo pokuša zauzeti (bez čekanja); zauzet node (restart, ažuriranje,
                // ojačavanje) odgađa primjenu do sljedećeg kruga
                if (!nodeOps.tryClaim(spec.node(), "primjena servisa " + svc + " s remotea")) {
                    LOG.infof("Primjena servisa %s odgođena: na nodeu %s radi %s", svc, spec.node(),
                            nodeOps.busy(spec.node()).orElse("druga operacija"));
                    continue;
                }
                try {
                    err = applyService(state, svc, spec, compose);
                } finally {
                    nodeOps.release(spec.node());
                }
            }
            if (err != null) {
                errors.add(svc + ": " + err);
            } else {
                applyState.removePending(svc);
                applyState.clearCommitOnly(svc);
                applied.add(svc);
            }
        }
        if (caddyChanged) {
            String err = applyCaddy(state, toApply, errors, ownership);
            applyState.setCaddyPending(err != null);
            if (err != null) {
                errors.add("Caddy: " + err);
            }
        }
        if (errors.isEmpty()) {
            return null;
        }
        String joined = String.join("; ", errors);
        LOG.warn("Primjena promjena s remotea: " + joined);
        return joined;
    }

    private String applyService(ClusterState state, String svc, ServiceSpec spec, byte[] compose) {
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            return "node ne postoji u nodes/: " + spec.node();
        }
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            DeployResult r = deployer.deploy(ex, node.basePath(), spec, compose, state.appYml(svc),
                    state.env(svc, crypto, identity.get()));
            return r.ok() ? null : r.error();
        } catch (RuntimeException e) {
            return "primjena na " + node.name() + " nije uspjela: " + e.getMessage();
        }
    }

    /**
     * Caddyfile se rendera samo od ispravnih servisa, da jedan neispravan app.yml ne sruši rute svih ostalih.
     * Izostavljeni servis koji nije u {@code reported} dodaje se u {@code errors}.
     */
    private String applyCaddy(ClusterState state, Set<String> reported, List<String> errors,
            ChangeChecks.DomainOwnership ownership) {
        String edgeName = state.cluster().edgeNode();
        NodeConfig edge = state.nodes().get(edgeName);
        if (edge == null) {
            return "edge node ne postoji u nodes/: " + edgeName;
        }
        // render kao u ChangeService: app.yml mogao se promijeniti mimo kontrolera; rezultat se samo primjenjuje
        byte[] existing = git.read(RepoPaths.caddyfile()).orElse(null);
        Map<String, String> excluded = new TreeMap<>();
        List<ServiceSpec> valid = ChangeChecks.renderable(state, state.services(), state::compose, ownership,
                excluded, existing);
        excluded.forEach((svc, err) -> {
            if (!reported.contains(svc)) {
                errors.add(svc + ": izostavljen iz Caddyfilea: " + err);
            }
        });
        Map<String, String> excludedRoutes = new TreeMap<>();
        var routes = ChangeChecks.renderableRoutes(state, valid, existing, ownership.recorded(), excludedRoutes);
        excludedRoutes.forEach((route, err) -> errors.add(route + ": izostavljena iz Caddyfilea: " + err));
        WireguardService wg = wireguard;
        if (wg != null) {
            // ruta gurnuta mimo kontrolera koja ne prolazi provjere (npr. adresa u Docker mreži) je pažnja edgea
            net.slavus.spaas.routes.ExternalRouteService.recordExcluded(wg.edgeProblems(), excludedRoutes);
        }
        // L4 zapis gurnut mimo kontrolera koji se sudara s drugim (ili traži rezerviran port) se izostavlja
        ChangeChecks.l4Excluded(state, valid, routes, existing).forEach((owner, err) ->
                errors.add(owner + ": L4 izostavljen iz Caddyfilea: " + err));
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), valid, routes, state.nodes(), existing);
        if (NodeConfig.FIREWALL_DENY.equals(edge.effectiveFirewallPolicy())) {
            // push mimo kontrolera ne mijenja firewallAllow edgea (to bi bio novi commit); vatrozid ide kroz GUI
            var drift = net.slavus.spaas.caddy.EdgeFirewall.drift(edge, caddyfile);
            if (!drift.missing().isEmpty()) {
                errors.add("L4 portovi " + String.join(", ", drift.missing()) + " nisu u l4Allow edge noda (promjena "
                        + "pushom); spremi L4 rutu iz GUI-ja ili ih dodaj u l4Allow u nodes/" + edge.name() + ".yml");
            }
            if (!drift.extra().isEmpty()) {
                errors.add("l4Allow edge noda drži portove " + String.join(", ", drift.extra()) + " bez L4 rute "
                        + "(promjena pushom): vatrozid ih i dalje propušta; makni ih iz nodes/" + edge.name() + ".yml");
            }
        }
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            // automatski pokušaj: neuspjela promjena L4 portova (rekreacija Caddyja) se ne ponavlja svakim krugom
            DeployResult r = caddy.apply(ex, edge.name(), edge.basePath(), state.cluster().caddyDir(), caddyfile,
                    state.caddyConfFiles(), false);
            if (r.ok()) {
                applyState.replaceDomainOwners(ChangeChecks.routeOwners(valid, routes));
                return null;
            }
            return r.error();
        } catch (RuntimeException e) {
            return "primjena na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
    }
}
