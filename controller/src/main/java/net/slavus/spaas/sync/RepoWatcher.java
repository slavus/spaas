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
import java.util.function.Supplier;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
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
    private final Set<String> pendingServices = new java.util.concurrent.ConcurrentSkipListSet<>();
    /** Servisi čiji je app.yml stigao s remotea i još nije uspješno primijenjen; noviji u sporu oko domene. */
    private final Set<String> newerServices = new java.util.concurrent.ConcurrentSkipListSet<>();
    private boolean caddyPending;
    private boolean started;
    private volatile String lastError;

    @Inject
    public RepoWatcher(GitStore git, NodeExecutors executors,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl) {
        this(git, executors, new ServiceDeployer(), new CaddyApplier(), new JaggedAgeCrypto(),
                () -> AgeKeys.load(Path.of(keysDir, "age.key")), repoUrl.filter(u -> !u.isBlank()).isPresent());
    }

    public RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity) {
        this(git, executors, deployer, caddy, crypto, identity, true);
    }

    private RepoWatcher(GitStore git, NodeExecutors executors, ServiceDeployer deployer, CaddyApplier caddy,
            AgeCrypto crypto, Supplier<String> identity, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.deployer = deployer;
        this.caddy = caddy;
        this.crypto = crypto;
        this.identity = identity;
        this.enabled = enabled;
    }

    /** Zadnja greška (hrvatski tekst) ili null kad je zadnje usklađivanje prošlo bez greške. */
    public String lastError() {
        return lastError;
    }

    /** Servisi čija primjena s remotea još nije uspjela (kopija). */
    public Set<String> pendingServices() {
        return Set.copyOf(pendingServices);
    }

    @Scheduled(every = "60s", delayed = "30s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledSync() {
        if (enabled) {
            sync();
        }
    }

    /** Jedan krug: nikad ne baca; greške se bilježe u {@link #lastError()}, a neuspjeli servisi ponavljaju. */
    public void sync() {
        RepoLock.run(() -> {
            try {
                lastError = doSync();
            } catch (RuntimeException e) {
                lastError = "Praćenje remotea nije uspjelo: " + e.getMessage();
                LOG.warn(lastError, e);
            }
        });
    }

    private String doSync() {
        SyncResult r = git.fetchAndFastForward();
        if (r.diverged()) {
            return DIVERGED;
        }
        if (!started) {
            // set promjena živi samo u memoriji: nakon restarta se sve primjenjuje (deploy je idempotentan),
            // da neprimijenjena promjena ne ostane prikazana kao drift
            started = true;
            pendingServices.addAll(git.list("services"));
            caddyPending = true;
        }
        // sve promjene s remotea, i one koje je dohvatio netko drugi (spremanje, drift), odmah postaju naše
        for (String p : git.drainRemoteChanges()) {
            if (p.equals(RepoPaths.caddyfile())) {
                caddyPending = true;
            } else if (p.startsWith(SERVICES)) {
                String rest = p.substring(SERVICES.length());
                int slash = rest.indexOf('/');
                if (slash > 0) {
                    pendingServices.add(rest.substring(0, slash));
                    if (rest.substring(slash + 1).equals("app.yml")) {
                        newerServices.add(rest.substring(0, slash));
                        caddyPending = true;
                    }
                }
            }
        }

        Set<String> toApply = new TreeSet<>(pendingServices);
        boolean caddyChanged = caddyPending;
        if (toApply.isEmpty() && !caddyChanged) {
            return null;
        }

        ClusterState state = ClusterState.load(git);
        List<String> errors = new ArrayList<>();
        for (String svc : toApply) {
            ServiceSpec spec = state.services().get(svc);
            byte[] compose = state.compose(svc);
            if (spec == null || !spec.isManaged() || compose == null) {
                pendingServices.remove(svc); // obrisan, preuzet ili nepotpun servis, nema što primijeniti
                newerServices.remove(svc);
                continue;
            }
            // s remotea vrijede ista pravila kao za spremanje iz GUI-ja; neispravan servis čeka ispravak
            String err = ChangeChecks.violations(svc, spec, compose, state, state.services(), newerServices);
            if (err == null) {
                err = applyService(state, svc, spec, compose);
            }
            if (err != null) {
                pendingServices.add(svc);
                errors.add(svc + ": " + err);
            } else {
                pendingServices.remove(svc);
                newerServices.remove(svc);
            }
        }
        if (caddyChanged) {
            String err = applyCaddy(state, toApply, errors);
            caddyPending = err != null;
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
    private String applyCaddy(ClusterState state, Set<String> reported, List<String> errors) {
        String edgeName = state.cluster().edgeNode();
        NodeConfig edge = state.nodes().get(edgeName);
        if (edge == null) {
            return "edge node ne postoji u nodes/: " + edgeName;
        }
        Map<String, String> excluded = new TreeMap<>();
        List<ServiceSpec> valid = ChangeChecks.renderable(state, state.services(), state::compose, newerServices,
                excluded);
        excluded.forEach((svc, err) -> {
            if (!reported.contains(svc)) {
                errors.add(svc + ": izostavljen iz Caddyfilea: " + err);
            }
        });
        // render kao u ChangeService: app.yml mogao se promijeniti mimo kontrolera; rezultat se samo primjenjuje
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), valid, state.nodes(),
                git.read(RepoPaths.caddyfile()).orElse(null));
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            DeployResult r = caddy.apply(ex, edge.basePath(), caddyfile);
            return r.ok() ? null : r.error();
        } catch (RuntimeException e) {
            return "primjena na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
    }
}
