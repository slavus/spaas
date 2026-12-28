package net.slavus.spaas.sync;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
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
import net.slavus.spaas.rbac.RbacChanged;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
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
    private volatile java.time.Instant lastSyncAt;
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
    /** Slušatelji promjene {@code cluster/rbac.yml} s remotea (CDI {@link RbacChanged}). */
    private final List<Consumer<RbacChanged>> rbacListeners = new CopyOnWriteArrayList<>();
    /** {@code cluster/rbac.yml} je stigao s remotea u ovom krugu; događaj ide nakon otpuštanja RepoLocka. */
    private final AtomicBoolean rbacDirty = new AtomicBoolean();
    private final AtomicBoolean userKeysDirty = new AtomicBoolean();
    private final List<Runnable> userKeysListeners = new CopyOnWriteArrayList<>();
    private volatile Executor async = r -> Thread.ofVirtual().name("spaas-sync-now").start(r);
    private volatile Consumer<Duration> sleeper = RepoWatcher::sleep;

    /** Odgoda kruga za ograničeni poziv webhooka (jednako prozoru ograničenja). */
    static final Duration SOON_DELAY = Duration.ofSeconds(1);

    @Inject
    public RepoWatcher(GitStore git, NodeExecutors executors,
            ApplyState applyState, BackupInstaller backupInstaller, ServiceBusy busy, NodeOps nodeOps,
            AgeIdentity identity, @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, executors, new ServiceDeployer(), new CaddyApplier(nodeOps), new net.slavus.spaas.secrets.KeyringAgeCrypto(identity),
                identity::current, applyState, backupInstaller, busy, nodeOps,
                net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
        this.controlKey = () -> net.slavus.spaas.node.SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " "
                + net.slavus.spaas.provision.ClusterKeys.CONTROL;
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

    /** Null: bez migracija formata repoa (testovi koji ih ne trebaju). */
    private volatile net.slavus.spaas.repo.RepoMigrator migrator;
    /**
     * Repo je nakon zadnjeg dohvata u novijem formatu od podržanog: kontroler samo čita, ništa se ne primjenjuje (ni
     * WireGuard, rbac, ključevi, vatrozid), a promjene s remotea se trajno bilježe u {@link ApplyState} i primjenjuju
     * kad ih kontroler smije primijeniti (i nakon nadogradnje, s novom radnom kopijom).
     */
    private volatile boolean newerFormat;

    private volatile net.slavus.spaas.change.ControllerRestart restart;
    private volatile jakarta.enterprise.inject.Instance<net.slavus.spaas.change.ClusterSettingsService> settings;
    /** Zadnji krug nije primjenjivao jer kontroler čeka restart (promjene ostaju u radnoj kopiji). */
    private volatile boolean restartPaused;

    /**
     * Dok kontroler čeka restart (nadogradnja spaasa, {@link net.slavus.spaas.change.ControllerRestart}; novi git remote,
     * {@code ClusterSettingsService.restartPending()}), krug dohvaća, ali ništa ne primjenjuje: restart bi primjenu
     * prekinuo usred SSH-a. Dohvat ipak pomiče HEAD, pa se promijenjene putanje odmah trajno bilježe u {@link ApplyState}
     * (servisi, Caddy, rbac, ključevi korisnika, vanjski WireGuard) i primjenjuju se nakon restarta ili kad čekanje
     * prestane.
     */
    @Inject
    public void setRestart(net.slavus.spaas.change.ControllerRestart restart) {
        this.restart = restart;
    }

    @Inject
    void setSettings(jakarta.enterprise.inject.Instance<net.slavus.spaas.change.ClusterSettingsService> settings) {
        this.settings = settings;
    }

    /** Pažnja {@code git-remote-behind}: poruka je diže, null je gasi. */
    private volatile Consumer<String> remoteBehind = m -> {
        var s = settings;
        try {
            if (s != null && s.isResolvable()) {
                if (m == null) s.get().remoteCaughtUp();
                else s.get().remoteBehind(m);
            }
        } catch (RuntimeException e) {
            LOG.warn("Pažnja git-remote-behind nije ažurirana", e);
        }
    };

    /** Samo za testove: odredište pažnje „remote zaostaje“. */
    void setRemoteBehind(Consumer<String> sink) {
        this.remoteBehind = sink;
    }

    /** Razlog čekanja restarta ili null. */
    private String restartReason() {
        net.slavus.spaas.change.ControllerRestart r = restart;
        if (r != null) {
            var reason = r.reason();
            if (reason.isPresent()) return reason.get();
        }
        var s = settings;
        try {
            if (s != null && s.isResolvable() && s.get().restartPending()) return "novi git remote";
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    /** Repo starijeg formata migrira se nakon svakog uspješnog dohvata ({@link net.slavus.spaas.repo.RepoMigrator}). */
    @Inject
    public void setMigrator(net.slavus.spaas.repo.RepoMigrator migrator) {
        this.migrator = migrator;
    }

    /** Vanjski WireGuard peerovi gurnuti u git stižu na edge kroz {@link WireguardService#syncEdge}. */
    @Inject
    public void setWireguard(WireguardService wireguard) {
        this.wireguard = wireguard;
    }

    /** Promjena {@code cluster/rbac.yml} pushana mimo kontrolera javlja se kao CDI {@link RbacChanged}. */
    @Inject
    public void setRbacEvents(Event<RbacChanged> events) {
        onRbacChanged(events::fire);
    }

    /** Slušatelj promjene {@code cluster/rbac.yml} s remotea; poziva se izvan RepoLocka. */
    public void onRbacChanged(Consumer<RbacChanged> listener) {
        rbacListeners.add(listener);
    }

    /** Ključ korisnika ({@code cluster/user-keys/}) pushan mimo kontrolera: usklađivanje nakon RepoLocka. */
    @Inject
    void setUserKeys(jakarta.enterprise.inject.Instance<net.slavus.spaas.provision.UserSshKeys> keys) {
        onUserKeysChanged(() -> {
            if (keys.isResolvable()) keys.get().safeReconcile("promjena cluster/user-keys/ u gitu");
        });
    }

    /** Slušatelj promjene {@code cluster/user-keys/} s remotea; poziva se izvan RepoLocka. */
    public void onUserKeysChanged(Runnable listener) {
        userKeysListeners.add(listener);
    }

    /** Zadnja greška (hrvatski tekst) ili null kad je zadnje usklađivanje prošlo bez greške. */
    public String lastError() {
        return lastError;
    }

    /**
     * Zadnji uspješni dohvat remotea u krugu watchera (fetch bez greške i bez razilaženja grana); prazno do prvog.
     * Primjena servisa nakon dohvata na to ne utječe.
     */
    public Optional<java.time.Instant> lastSyncAt() {
        return Optional.ofNullable(lastSyncAt);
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

    /** Izvan RepoLocka: slušatelji (npr. SSH ključevi korisnika) smiju čekati NodeOps i sami uzeti RepoLock. */
    private void fireRbacChanged() {
        String head;
        try {
            head = git.head();
        } catch (RuntimeException e) {
            head = null;
        }
        RbacChanged event = new RbacChanged(head);
        for (Consumer<RbacChanged> l : rbacListeners) {
            try {
                l.accept(event);
            } catch (RuntimeException e) {
                LOG.warn("Slušatelj promjene rbac.yml nije uspio", e);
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
        // „Samo commitaj“: vatrozid čeka i sljedeću primjenu Caddyja (edgeFirewallReady)
        if (applyState == null || !applyState.edgeFirewallReady() || git == null) return;
        String edge;
        try {
            edge = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        } catch (RuntimeException e) {
            return;
        }
        if (edge == null || !nodeOps.tryClaim(edge, "vatrozid gatewaya (L4 portovi)")) return;
        try (NodeExecutor ex = executors.forNode(edge)) {
            String err = net.slavus.spaas.caddy.EdgeFirewall.applyPending(git, ex, edge);
            if (err == null) {
                applyState.setEdgeFirewallPending(false);
            } else {
                lastError = lastError == null ? err : lastError + "; " + err;
            }
        } catch (RuntimeException e) {
            String err = "Vatrozid gatewaya nije primijenjen: " + e.getMessage();
            lastError = lastError == null ? err : lastError + "; " + err;
        } finally {
            nodeOps.release(edge);
        }
    }

    /** Prije svakog kruga, pod RepoLockom (usklađivanje nedovršene rotacije ključa klastera); nikad ne baca. */
    private volatile Runnable beforeSync = () -> {};

    @Inject
    void setKeyRotation(jakarta.enterprise.inject.Instance<net.slavus.spaas.secrets.ClusterKeyRotation> rotation) {
        beforeSync(() -> {
            if (rotation.isResolvable()) rotation.get().reconcileIfPending();
        });
    }

    public void beforeSync(Runnable hook) {
        this.beforeSync = hook;
    }

    /** Jedan krug: nikad ne baca; greške se bilježe u {@link #lastError()}, a neuspjeli servisi ponavljaju. */
    public void sync() {
        List<String> applied = new ArrayList<>();
        // prije RepoLocka: korisnikov Caddyfile se mijenja mimo gita, pa sukob domena nastaje i nestaje bez promjene ovdje
        net.slavus.spaas.caddy.ExternalCaddyDomains.refresh(git, executors, applyState);
        RepoLock.run(() -> {
            try {
                beforeSync.run();
            } catch (RuntimeException e) {
                LOG.warn("Usklađivanje prije praćenja remotea nije uspjelo", e);
            }
            try {
                lastError = doSync(applied);
            } catch (RuntimeException e) {
                lastError = "Praćenje remotea nije uspjelo: " + e.getMessage();
                LOG.warn(lastError, e);
            }
        });
        if (newerFormat || restartPaused) {
            return; // noviji format repoa (RepoFormatGuard) ili restart na čekanju: servisi koji rade se ne diraju
        }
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
        if (rbacDirty.getAndSet(false)) {
            fireRbacChanged();
        }
        if (userKeysDirty.getAndSet(false)) {
            for (Runnable l : userKeysListeners) {
                try {
                    l.run();
                } catch (RuntimeException e) {
                    LOG.warn("Slušatelj promjene ključeva korisnika nije uspio", e);
                }
            }
        }
        fixL4Allow();
        drainEdgeFirewall();
        if (backupInstaller != null) {
            // nakon otpuštanja RepoLocka: lozinka ako nedostaje (servis iz git pusha), skripta i raspored prate
            // primijenjeni app.yml; greška ne ruši primjenu (bilježi je instalater)
            applied.forEach(backupInstaller::installAfterApply);
            // promjena edgea, direktorija ili preuzimanja Caddyja (git push ili preuzimanje): kolektor metrika na
            // starom i novom edgeu dobiva novi .env (SPAAS_CADDY_COMPOSE), u pozadini
            backupInstaller.refreshCollectorTarget();
        }
    }

    /**
     * {@code services/<svc>/.env.age} čiji je dešifrirani sadržaj isti kao u osnovi (commit prije prve neprimijenjene
     * promjene). Nepoznata osnova, nova ili obrisana datoteka i greška dešifriranja znače „promijenjeno“.
     */
    private boolean envUnchanged(String path, String base) {
        if (base == null || !path.startsWith(SERVICES) || !path.endsWith("/.env.age")) return false;
        try {
            byte[] before = git.readAt(base, path).orElse(null);
            byte[] now = git.read(path).orElse(null);
            if (before == null || now == null) return false;
            byte[] a = crypto.decrypt(before, identity.get());
            byte[] b = crypto.decrypt(now, identity.get());
            boolean same = java.util.Arrays.equals(a, b);
            java.util.Arrays.fill(a, (byte) 0);
            java.util.Arrays.fill(b, (byte) 0);
            return same;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Format repoa nakon dohvata (pod RepoLockom): noviji od podržanog daje grešku kruga (ništa se ne primjenjuje, a
     * promjene s remotea ostaju neprimijenjene u radnoj kopiji); stariji se migrira (greška migracije ima vlastitu
     * pažnju, a repo starijeg formata se i dalje primjenjuje). Pokvaren {@code formatVersion} prepušta grešku
     * učitavanju klastera.
     */
    private String checkFormat() {
        java.util.OptionalInt f;
        try {
            f = net.slavus.spaas.repo.RepoFormat.at(git);
        } catch (IllegalArgumentException e) {
            newerFormat = false;
            return null;
        }
        int current = net.slavus.spaas.repo.RepoFormat.CURRENT;
        if (f.isPresent() && f.getAsInt() > current) {
            newerFormat = true;
            return "Repo je u formatu " + f.getAsInt() + ", a ovaj kontroler podržava najviše format " + current
                    + ": promjene s remotea se ne primjenjuju dok se spaas ne nadogradi";
        }
        newerFormat = false;
        net.slavus.spaas.repo.RepoMigrator m = migrator;
        // dok kontroler čeka restart commitovi su zamrznuti (CommitPush.freeze): migracija čeka sljedeći proces
        if (f.isPresent() && f.getAsInt() < current && m != null && restartReason() == null) {
            m.migrate();
        }
        return null;
    }

    /**
     * Pod RepoLockom, nakon dohvata, bez restarta na čekanju i u podržanom formatu: lokalni commitovi kojih remote nema
     * (push prekinut izlazom procesa, npr. {@code rbac: početne uloge} odmah nakon postavljanja) šalju se običnim
     * fast-forward pushom (nikad force; razišle grane ostaju greška). Neuspjeh diže pažnju {@code git-remote-behind},
     * uspjeh je gasi. Vraća grešku pusha ili null; krug se nastavlja i kad push ne uspije.
     */
    private String pushAhead() {
        if (!git.aheadOfRemote()) return null;
        String head = git.head();
        try {
            git.push();
            LOG.infof("Lokalni commitovi do %s poslani na remote (prethodni push nije završio)", head);
            remoteBehind.accept(null);
            return null;
        } catch (net.slavus.spaas.repo.PushRejectedException | RuntimeException e) {
            String err = "Remote nema lokalne commitove (do " + head + "), push nije uspio: " + e.getMessage();
            LOG.warn(err);
            remoteBehind.accept(err);
            return err;
        }
    }

    /** {@code applied} dobiva uspješno primijenjene servise. */
    private String doSync(List<String> applied) {
        restartPaused = false;
        SyncResult r = git.fetchAndFastForward();
        if (r.diverged()) {
            return DIVERGED;
        }
        lastSyncAt = java.time.Instant.now();
        String format = checkFormat();
        if (format != null) {
            drainRemoteChanges(true);
            return format;
        }
        String pending = restartReason();
        restartPaused = pending != null;
        if (pending != null) {
            drainRemoteChanges(true);
            return "Kontroler se ponovno pokreće (" + pending + "): promjene s remotea se primjenjuju nakon restarta";
        }
        // neuspjeli push lokalnih commitova (pažnja git-remote-behind) ne zaustavlja krug: odgođeni posao i
        // primjene na čekanju idu dalje, greška pusha ostaje greška kruga
        String ahead = pushAhead();
        // promjene koje nisu servisi, a stigle su dok se nije smjelo primjenjivati (i prije restarta)
        for (ApplyState.Deferred d : applyState.takeDeferred()) {
            switch (d) {
                case RBAC -> rbacDirty.set(true);
                case USER_KEYS -> userKeysDirty.set(true);
                case WG_EXTERNAL -> wgDirty.set(true);
            }
        }
        Set<String> appYmlChanged = drainRemoteChanges(false);

        Set<String> toApply = new TreeSet<>(applyState.pendingServices());
        boolean caddyChanged = applyState.caddyPending();
        ChangeChecks.DomainOwnership ownership = new ChangeChecks.DomainOwnership(applyState.domainOwners(),
                appYmlChanged);
        if (toApply.isEmpty() && !caddyChanged) {
            refreshProblems(ownership);
            return ahead;
        }

        ClusterState state = ClusterState.load(git);
        List<String> errors = new ArrayList<>();
        if (ahead != null) errors.add(ahead);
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
            String err = ChangeChecks.violationsForApply(svc, spec, compose, state, state.services(), ownership);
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
        if (ahead == null || errors.size() > 1) LOG.warn("Primjena promjena s remotea: " + joined);
        return joined;
    }

    /**
     * Promjene s remotea (i one koje je dohvatio netko drugi: spremanje, drift) trajno postaju naše za primjenu; nakon
     * restarta se primjenjuje samo ono što je ovdje zabilježeno, nikad nepoznat drift. {@code paused}: krug ne smije
     * primjenjivati, pa i promjene koje nisu servisi idu u {@link ApplyState} (preživljavaju restart).
     *
     * @return servisi s promijenjenim {@code app.yml}
     */
    private Set<String> drainRemoteChanges(boolean paused) {
        Set<String> drained = new TreeSet<>();
        Set<String> appYmlChanged = new TreeSet<>();
        boolean caddyFile = false;
        boolean clusterYml = false;
        for (var change : git.drainRemoteChangesWithBase().entrySet()) {
            String p = change.getKey();
            if (envUnchanged(p, change.getValue())) {
                // ponovno šifriranje (recovery ključ, rotacija): drugi šifrat, isti .env; servis se ne primjenjuje
                continue;
            }
            if (p.equals(RepoPaths.clusterYml())) clusterYml = true;
            if (p.equals(RepoPaths.rbacYml())) {
                deferOrMark(paused, ApplyState.Deferred.RBAC, rbacDirty);
            } else if (p.startsWith(net.slavus.spaas.provision.UserSshKeys.DIR + "/")) {
                deferOrMark(paused, ApplyState.Deferred.USER_KEYS, userKeysDirty);
            } else if (p.startsWith(RepoPaths.wgExternalDir() + "/")) {
                deferOrMark(paused, ApplyState.Deferred.WG_EXTERNAL, wgDirty);
            } else if (p.equals(RepoPaths.caddyfile()) || p.startsWith(RepoPaths.caddyConfDir() + "/")
                    || p.startsWith(RepoPaths.caddyExternalDir() + "/")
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
        if (clusterYml) {
            net.slavus.spaas.caddy.EdgeCaddyState.clearRetired();
            caddyFile |= externalCaddy();
        }
        applyState.addPending(drained, caddyFile);
        return appYmlChanged;
    }

    /** Ručno promijenjen {@code caddy.container} (ili uključen način): rute idu na taj kontejner. */
    private boolean externalCaddy() {
        try {
            return ClusterState.load(git).cluster().externalCaddy();
        } catch (RuntimeException e) {
            return false; // neispravan cluster.yml javlja krug primjene
        }
    }

    private void deferOrMark(boolean paused, ApplyState.Deferred kind, AtomicBoolean dirty) {
        if (paused) {
            applyState.addDeferred(kind);
        } else {
            dirty.set(true);
        }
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

    /** Ključevi pažnje edgea koje watcher drži prema zadnjem iscrtavanju (brišu se i postavljaju svakim). */
    static final String PROBLEM_SVC_EXCLUDED = "svc-excluded:";
    static final String PROBLEM_L4 = "l4:";
    static final String PROBLEM_L4_DRIFT = "l4-drift";
    static final String PROBLEM_MANUAL = "caddyfile-manual";

    /**
     * Iscrtavanje Caddyfilea iz gita: servisi i rute koji ulaze, razlozi izostavljanja (servisi, rute, L4 zapisi),
     * razlike {@code l4Allow} edgea (deny) i greška ručnog dijela (null kad se može raščlaniti).
     */
    private record Render(byte[] caddyfile, List<ServiceSpec> valid, List<net.slavus.spaas.routes.ExternalRoute> routes,
            Map<String, String> excluded, Map<String, String> excludedRoutes, Map<String, String> l4Excluded,
            List<String> drift, String manualProblem) {}

    /** Render kao u ChangeService: app.yml mogao se promijeniti mimo kontrolera; rezultat se samo primjenjuje. */
    private Render render(ClusterState state, NodeConfig edge, ChangeChecks.DomainOwnership ownership) {
        byte[] existing = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
        Map<String, String> excluded = new TreeMap<>();
        List<ServiceSpec> valid = ChangeChecks.renderable(state, state.services(), state::compose, ownership,
                excluded, existing);
        Map<String, String> excludedRoutes = new TreeMap<>();
        var routes = ChangeChecks.renderableRoutes(state, valid, existing, ownership.recorded(), excludedRoutes);
        // L4 zapis gurnut mimo kontrolera koji se sudara s drugim (ili traži rezerviran port) se izostavlja
        Map<String, String> l4 = ChangeChecks.l4Excluded(state, valid, routes, existing);
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), valid, routes, state.nodes(), existing,
                state::compose);
        List<String> drift = new ArrayList<>();
        if (edge != null && NodeConfig.FIREWALL_DENY.equals(edge.effectiveFirewallPolicy())) {
            // push mimo kontrolera ne mijenja l4Allow edgea; nakon primjene ga watcher ispravlja commitom (fixL4Allow)
            var d = net.slavus.spaas.caddy.EdgeFirewall.drift(edge, caddyfile);
            if (!d.missing().isEmpty()) {
                drift.add("L4 portovi " + String.join(", ", d.missing()) + " nisu u l4Allow gatewaya (promjena "
                        + "pushom); kontroler ih upisuje nakon primjene Caddyja, ili spremi L4 rutu iz GUI-ja");
            }
            if (!d.extra().isEmpty()) {
                drift.add("l4Allow gatewaya drži portove " + String.join(", ", d.extra()) + " bez L4 rute "
                        + "(promjena pushom): vatrozid ih i dalje propušta dok ih kontroler ne makne iz nodes/"
                        + edge.name() + ".yml");
            }
        }
        return new Render(caddyfile, valid, routes, excluded, excludedRoutes, l4, drift,
                ChangeChecks.manualProblem(existing));
    }

    /**
     * Razlozi iscrtavanja kao pažnja edgea (GUI): rute ({@code route:}), servisi ({@value #PROBLEM_SVC_EXCLUDED}), L4
     * zapisi ({@value #PROBLEM_L4}), {@value #PROBLEM_L4_DRIFT} i {@value #PROBLEM_MANUAL}; prethodne se brišu.
     */
    private void record(Render r) {
        l4Drift = !r.drift().isEmpty();
        WireguardService wg = wireguard;
        if (wg == null) return;
        net.slavus.spaas.wg.EdgeProblems p = wg.edgeProblems();
        // ruta gurnuta mimo kontrolera koja ne prolazi provjere (npr. adresa u Docker mreži) je pažnja edgea
        net.slavus.spaas.routes.ExternalRouteService.recordExcluded(p, r.excludedRoutes());
        p.clearPrefix(PROBLEM_SVC_EXCLUDED);
        r.excluded().forEach((svc, err) -> p.set(PROBLEM_SVC_EXCLUDED + svc, "Servis " + svc
                + " je izostavljen iz Caddyfilea: " + err));
        p.clearPrefix(PROBLEM_L4);
        r.l4Excluded().forEach((owner, err) -> p.set(PROBLEM_L4 + owner, (owner.startsWith(ChangeChecks.ROUTE_OWNER)
                ? "L4 ruta " + owner.substring(ChangeChecks.ROUTE_OWNER.length()) : "L4 zapis servisa " + owner)
                + " nije u Caddyfileu: " + err));
        if (r.drift().isEmpty()) p.clear(PROBLEM_L4_DRIFT);
        else p.set(PROBLEM_L4_DRIFT, String.join("; ", r.drift()));
        if (r.manualProblem() == null) p.clear(PROBLEM_MANUAL);
        else p.set(PROBLEM_MANUAL, r.manualProblem() + "; Caddyfile se ne primjenjuje dok se ručni dio ne ispravi "
                + "(Postavke → Caddy)");
    }

    /** Generacija primjena Caddyfilea ({@link net.slavus.spaas.caddy.EdgeCaddyState#generation}) zadnje pažnje. */
    private volatile long problemsAt = -1;
    /** Zadnje iscrtavanje je imalo razliku {@code l4Allow} edgea ({@link #fixL4Allow}). */
    private volatile boolean l4Drift;

    /**
     * Krug bez primjene: pažnja iscrtavanja se ponovno izračuna kad je Caddyfile od tada primijenjen (npr. spremanje iz
     * GUI-ja ispravilo izostavljen servis), da ne ostane zastarjela.
     */
    private void refreshProblems(ChangeChecks.DomainOwnership ownership) {
        long g = net.slavus.spaas.caddy.EdgeCaddyState.generation();
        if (wireguard == null || g == problemsAt) return;
        ClusterState state = ClusterState.load(git);
        record(render(state, state.nodes().get(state.cluster().edgeNode()), ownership));
        problemsAt = g;
    }

    /**
     * Caddyfile se rendera samo od ispravnih servisa, da jedan neispravan app.yml ne sruši rute svih ostalih.
     * Izostavljeni servis koji nije u {@code reported} dodaje se u {@code errors}. Ručni dio koji se ne može
     * raščlaniti: ništa se ne primjenjuje (Caddyfile bi ostao bez vanjskih ruta).
     */
    private String applyCaddy(ClusterState state, Set<String> reported, List<String> errors,
            ChangeChecks.DomainOwnership ownership) {
        String edgeName = state.cluster().edgeNode();
        NodeConfig edge = state.nodes().get(edgeName);
        if (edge == null) {
            return "gateway ne postoji u nodes/: " + edgeName;
        }
        Render rr;
        try {
            rr = render(state, edge, ownership);
        } catch (IllegalArgumentException e) {
            // neispravan cluster.yml (CaddyfileRenderer.clusterViolations): Caddy ostaje na zadnjem primijenjenom
            return e.getMessage();
        }
        record(rr);
        rr.excluded().forEach((svc, err) -> {
            if (!reported.contains(svc)) {
                errors.add(svc + ": izostavljen iz Caddyfilea: " + err);
            }
        });
        rr.excludedRoutes().forEach((route, err) -> errors.add(route + ": izostavljena iz Caddyfilea: " + err));
        rr.l4Excluded().forEach((owner, err) -> errors.add(owner + ": L4 izostavljen iz Caddyfilea: " + err));
        errors.addAll(rr.drift());
        if (rr.manualProblem() != null) {
            return rr.manualProblem() + "; Caddyfile nije primijenjen (bio bi bez vanjskih ruta)";
        }
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            // automatski pokušaj: neuspjela promjena L4 portova (rekreacija Caddyja) se ne ponavlja svakim krugom
            DeployResult r = caddy.apply(ex, edge.name(), edge.basePath(), state.cluster().caddyTarget(), rr.caddyfile(),
                    state.caddyConfFiles(), false);
            problemsAt = net.slavus.spaas.caddy.EdgeCaddyState.generation();
            if (r.ok()) {
                applyState.caddyApplied(ChangeChecks.routeOwners(rr.valid(), rr.routes()));
                applyState.setCaddyAppliedSha(r.applied());
                if (!r.error().isEmpty()) errors.add(r.error());
                return null;
            }
            return r.error();
        } catch (RuntimeException e) {
            return "primjena na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
    }

    /** Javni ključ kontrolera za skriptu edgea (commit {@code l4Allow}, {@link #fixL4Allow}). */
    private volatile Supplier<String> controlKey = () -> "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJzZXN0ZXN0ZXN0ZXN0"
            + "ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0 " + net.slavus.spaas.provision.ClusterKeys.CONTROL;

    void setControlKey(Supplier<String> key) {
        this.controlKey = key;
    }

    static final String L4_ALLOW_MESSAGE = "gateway: l4Allow prema L4 rutama iz pusha";

    /**
     * Push mimo kontrolera promijenio je skup L4 slušatelja, a edge ima {@code firewallPolicy: deny}: kad je
     * Caddyfile iz gita primijenjen (isti sha256), kontroler commita {@code l4Allow} i skriptu edgea (izvor GUI, kao
     * spremanje L4 rute) i primjenjuje vatrozid. Izvan RepoLocka, uz edge {@link NodeOps} bez čekanja (zauzet edge:
     * idući krug); pod RepoLockom se ne čeka ni na što.
     */
    private void fixL4Allow() {
        if (!l4Drift || applyState == null || git == null || applyState.caddyPending()) return;
        String edge;
        try {
            edge = RepoLock.run(() -> {
                ClusterState s = ClusterState.load(git);
                NodeConfig n = s.nodes().get(s.cluster().edgeNode());
                if (n == null || !NodeConfig.FIREWALL_DENY.equals(n.effectiveFirewallPolicy())) return null;
                Render r = render(s, n, new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of()));
                return r.drift().isEmpty() || r.manualProblem() != null ? null : n.name();
            });
        } catch (RuntimeException e) {
            return;
        }
        if (edge == null || !nodeOps.tryClaim(edge, "l4Allow gatewaya nakon pusha")) return;
        try {
            boolean committed = RepoLock.run(() -> {
                SyncResult s = git.fetchAndFastForward();
                if (s.diverged()) return false;
                ClusterState state = ClusterState.load(git);
                NodeConfig n = state.nodes().get(edge);
                if (n == null || !edge.equals(state.cluster().edgeNode())) return false;
                Render r = render(state, n, new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of()));
                // samo za Caddyfile koji Caddy stvarno poslužuje (novi push: idući krug ga najprije primjenjuje)
                if (r.drift().isEmpty() || !net.slavus.spaas.caddy.EdgeCaddyState.lastApplied(sha256(r.caddyfile()))) {
                    return false;
                }
                byte[] gitCaddyfile = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
                Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
                if (!java.util.Arrays.equals(gitCaddyfile, r.caddyfile())) writes.put(RepoPaths.caddyfile(state.cluster()), r.caddyfile());
                var fw = net.slavus.spaas.caddy.EdgeFirewall.plan(git, state, gitCaddyfile, r.caddyfile(),
                        () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes);
                if (!fw.changed()) {
                    if (fw.note() != null) LOG.warn("l4Allow gatewaya nije ispravljen: " + fw.note());
                    return false;
                }
                net.slavus.spaas.change.CommitPush.run(net.slavus.spaas.repo.CommitSource.GUI, git, git.head(), writes,
                        Set.of(), L4_ALLOW_MESSAGE, "spaas");
                applyState.setEdgeFirewallPending(true);
                return true;
            });
            if (!committed) return;
            try (NodeExecutor ex = executors.forNode(edge)) {
                String err = net.slavus.spaas.caddy.EdgeFirewall.applyPending(git, ex, edge);
                if (err == null) applyState.setEdgeFirewallPending(false);
                else lastError = lastError == null ? err : lastError + "; " + err;
            }
            problemsAt = -1; // l4-drift nestaje idućim krugom
        } catch (RuntimeException e) {
            String err = "l4Allow gatewaya nije ispravljen: " + e.getMessage();
            LOG.warn(err, e);
            lastError = lastError == null ? err : lastError + "; " + err;
        } finally {
            nodeOps.release(edge);
        }
    }

    private static String sha256(byte[] b) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
