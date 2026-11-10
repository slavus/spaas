package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupSecrets;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.repo.SyncResult;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Tok promjene servisa: provjera → commit → push → (primjena). Pozivi se serijaliziraju jer dijele radnu kopiju.
 * Brisanje servisa nije dio plana 1.
 */
@ApplicationScoped
public class ChangeService {

    static final String AUDIT_ACTION = "servis spremljen";
    public static final String AUDIT_DISCARDED = "lokalni commit odbačen";
    /** Sufiks projekta kopije tjedne provjere vraćanja ({@code backup.VerifyService}): {@code <svc>-verify}. */
    static final String VERIFY_SUFFIX = "-verify";
    private static final Logger LOG = Logger.getLogger(ChangeService.class);

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final CaddyApplier caddy;
    private final ApplyState applyState;
    private final BackupSecrets backupSecrets;
    private final BackupInstaller backupInstaller;
    private final ServiceBusy busy;
    private final NodeOps nodeOps;

    @Inject
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            BackupInstaller backupInstaller, ServiceBusy busy, NodeOps nodeOps,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, audit, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")),
                new ServiceDeployer(), new CaddyApplier(), applyState, backupInstaller, busy, nodeOps);
    }

    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy, ApplyState applyState) {
        this(git, executors, audit, crypto, identity, deployer, caddy, applyState, null);
    }

    /** {@code backupInstaller == null}: bez instalacije backupa nakon primjene. */
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy, ApplyState applyState,
            BackupInstaller backupInstaller) {
        this(git, executors, audit, crypto, identity, deployer, caddy, applyState, backupInstaller, new ServiceBusy());
    }

    /** {@code busy}: zauzeti servisi (vraćanje backupa) čije se spremanje odbija. */
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy, ApplyState applyState,
            BackupInstaller backupInstaller, ServiceBusy busy) {
        this(git, executors, audit, crypto, identity, deployer, caddy, applyState, backupInstaller, busy,
                new NodeOps());
    }

    /** {@code nodeOps}: brava noda; spremanje s primjenom drži node servisa (vidi {@link #save}). */
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy, ApplyState applyState,
            BackupInstaller backupInstaller, ServiceBusy busy, NodeOps nodeOps) {
        this.nodeOps = nodeOps;
        this.busy = busy;
        this.applyState = applyState;
        this.backupInstaller = backupInstaller;
        this.backupSecrets = new BackupSecrets(git, crypto);
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
        this.caddy = caddy;
    }

    /**
     * Spremanje s primjenom drži node servisa ({@link NodeOps}, prije RepoLocka) cijelo vrijeme, pa se ne preklapa s
     * restartom, ažuriranjem ili ojačavanjem noda; posao koji node već drži (npr. vraćanje backupa) ga ne čeka.
     *
     * @throws ServiceBusyException dok je servis zauzet (npr. vraćanje backupa), osim za posao koji ga je zauzeo
     * @throws net.slavus.spaas.node.NodeBusyException dok na nodeu radi druga operacija (409 NODE_BUSY)
     */
    public ChangeResult save(ChangeRequest r) {
        busy.checkFree(r.service());
        String node = r.apply() && r.spec() != null ? r.spec().node() : null;
        ChangeResult result = node == null ? RepoLock.run(() -> doSave(r))
                : nodeOps.hold(node, "primjena servisa " + r.service(), () -> RepoLock.run(() -> doSave(r)));
        if (result.applied() && backupInstaller != null) {
            // nakon otpuštanja RepoLocka: lozinka ako nedostaje, skripta i raspored prate spremljeni app.yml;
            // greška ne ruši spremanje
            backupInstaller.installAfterApply(r.service());
        }
        return result;
    }

    private ChangeResult doSave(ChangeRequest r) {
        // 1. ime prije ičega što dira disk, pa sinkronizacija s remoteom
        String svc = r.service();
        ServiceName.validate(svc);
        // ponovno pod RepoLockom: servis je mogao biti zauzet dok je ovo spremanje čekalo bravu
        busy.checkFree(svc);
        if (r.spec() == null || r.compose() == null) {
            throw new IllegalArgumentException("Nedostaje app.yml ili compose.yml za servis " + svc);
        }
        SyncResult sync = git.fetchAndFastForward();
        if (sync.diverged()) {
            // lokalni commitovi koje remote nema (npr. push pukao nakon commita) blokirali bi svako spremanje
            SyncResult reset = git.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
            audit.record(r.author(), AUDIT_DISCARDED, reset.oldHead());
        }

        // 2. konflikt
        String oldHead = git.head();
        if (oldHead == null ? r.expectedHead() != null : !oldHead.equals(r.expectedHead())) {
            throw new ConflictException(oldHead);
        }

        ClusterState state = ClusterState.load(git);
        if (r.create() && git.read(RepoPaths.appYml(svc)).isPresent()) {
            throw new ValidationException(List.of(new Violation("SERVICE_EXISTS", null,
                    "Servis već postoji: " + svc + ". Uredi ga na njegovoj stranici ili odaberi drugo ime.")));
        }
        if (r.create() && svc.endsWith(VERIFY_SUFFIX)
                && state.services().containsKey(svc.substring(0, svc.length() - VERIFY_SUFFIX.length()))) {
            throw new ValidationException(List.of(new Violation("SERVICE_NAME_RESERVED", null,
                    "Ime " + svc + " rezervirano je za kopiju tjedne provjere vraćanja servisa "
                            + svc.substring(0, svc.length() - VERIFY_SUFFIX.length()) + ". Odaberi drugo ime.")));
        }
        ServiceSpec requested = r.spec();
        ServiceSpec existing = state.services().get(svc);
        if (!requested.isManaged() || (existing != null && !existing.isManaged())) {
            throw new ValidationException(List.of(new Violation("SERVICE_UNMANAGED", null,
                    "Servis je preuzet i nije usklađen. Najprije ga uskladi.")));
        }
        // hostPort i compose za ciljni node prije provjera, da provjere vide ono što se commita
        NodeConfig target = requested.node() == null ? null : state.nodes().get(requested.node());
        Placed placed = target == null ? new Placed(requested, r.compose())
                : placeOnNode(requested, r.compose(), existing, state, target, r.create() && r.publishWithoutDomain());
        ServiceSpec spec = placed.spec();
        byte[] compose = placed.compose();
        NodeConfig node = ChangeChecks.preCheck(svc, spec, state);

        // 3. env
        EnvFile oldEnv = state.envCipher(svc) == null
                ? new EnvFile(List.of())
                : state.env(svc, crypto, identity.get());
        EnvFile env = mergeEnv(oldEnv, r.env(), r.envFooter());

        // 4. pravila
        ChangeChecks.validateCompose(compose, spec, state, node);

        // 5. datoteke
        byte[] appYml = RepoYaml.write(spec);
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put(RepoPaths.composeYml(svc), compose);
        writes.put(RepoPaths.appYml(svc), appYml);
        // i promjena samo komentara ili oznake tajne mijenja .env.age
        if (state.envCipher(svc) == null || !java.util.Arrays.equals(env.serialize(), oldEnv.serialize())) {
            writes.put(RepoPaths.envAge(svc), crypto.encrypt(env.serialize(), recipients()));
        }
        if (r.create()) {
            writes.putAll(backupSecrets.passwordWrites(svc));
        }
        Map<String, ServiceSpec> services = new HashMap<>(state.services());
        services.put(svc, spec);
        // spremljeni servis je 'changed' i već je prošao provjere; ostali ulaze u rute samo ako su potpuno ispravni
        List<ServiceSpec> routable = ChangeChecks.renderable(state, services,
                name -> name.equals(svc) ? compose : state.compose(name),
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(svc)), new HashMap<>());
        byte[] existingCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
        List<ExternalRoute> routes = ChangeChecks.renderableRoutes(state, routable, existingCaddyfile,
                applyState.domainOwners(), new HashMap<>());
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(),
                existingCaddyfile);
        writes.put(RepoPaths.caddyfile(), caddyfile);

        // 6. commit i push; kod odbijanja lokalni commit se poništava
        String message = r.message() == null || r.message().isBlank() ? svc + ": izmjena" : r.message();
        String commit = CommitPush.run(CommitSource.GUI, git, oldHead, writes, Set.of(), message, r.author());

        // 7. primjena
        boolean applied = false;
        String applyError = null;
        if (r.apply()) {
            applyError = apply(spec, node, state, compose, appYml, env, caddyfile);
            if (applyError == null) {
                applyState.replaceDomainOwners(ChangeChecks.routeOwners(routable, routes));
            }
            applied = applyError == null;
            if (applied) {
                applyState.clearCommitOnly(svc);
            }
        } else {
            // „Samo commitaj“: razlika prema nodeu je namjerna, ne ručna izmjena na nodeu
            applyState.markCommitOnly(svc, commit);
        }

        // 8. audit
        audit.record(r.author(), AUDIT_ACTION, svc);
        return new ChangeResult(commit, applied, applyError, ComposeValidator.warnings(spec, state.cluster()));
    }

    /** Spec i compose kakvi se commitaju. */
    record Placed(ServiceSpec spec, byte[] compose) {}

    /**
     * Ne-edge node u WireGuard načinu (spec 8): servis s domenom dobiva {@code hostPort} (pri kreiranju iz
     * {@link HostPorts}, poslije zadržava onaj iz {@code app.yml}), a izloženi kontejner objavljuje
     * {@code <wgIp>:<hostPort>:<port>} umjesto mreže {@code edge}, koje na tom nodeu nema. Servis bez domene samo gubi
     * mrežu {@code edge}. Compose koji već odgovara ostaje bajt po bajt isti. Na edge nodeu (i u Swarm načinu) compose
     * se ne mijenja, a {@code hostPort} se briše (Caddy ide preko mreže edge).
     */
    static Placed placeOnNode(ServiceSpec spec, byte[] compose, ServiceSpec existing, ClusterState state,
            NodeConfig node, boolean publishWithoutDomain) {
        if (!ComposeValidator.isRemoteWg(state.cluster(), node)) {
            return new Placed(withHostPort(spec, null), compose);
        }
        Integer kept = existing != null && node.name().equals(existing.node()) ? existing.hostPort() : null;
        // hostPort iz zahtjeva se nikad ne uzima (dodjeljuje ga HostPorts pod RepoLockom); bez domene se objavljuje
        // samo na izričit interni zahtjev (kopija vraćanja na ne-edge nodeu, ChangeRequest#publishWithoutDomain)
        boolean publish = (spec.domain() != null || publishWithoutDomain) && spec.expose() != null
                && node.wgIp() != null;
        Integer hostPort = publish && kept == null ? Integer.valueOf(HostPorts.allocate(state, node.name())) : kept;
        ServiceSpec placed = withHostPort(spec, hostPort);
        ComposeFile parsed;
        ComposeFile normalized;
        try {
            parsed = ComposeFile.parse(compose);
            normalized = publish && parsed.containers().contains(spec.expose().container())
                    ? parsed.publishOnWg(spec.expose().container(), node.wgIp(), hostPort, spec.expose().port())
                    : parsed.withoutEdgeNetwork();
        } catch (RuntimeException e) {
            return new Placed(placed, compose); // neispravan compose prijavljuje validateCompose
        }
        byte[] out = normalized.toYaml();
        return new Placed(placed, java.util.Arrays.equals(out, parsed.toYaml()) ? compose : out);
    }

    private static ServiceSpec withHostPort(ServiceSpec s, Integer hostPort) {
        return new ServiceSpec(s.name(), s.node(), s.labels(), s.domain(), s.expose(), hostPort, s.backup(), s.admins(),
                s.adoption());
    }

    /**
     * Novi .env iz zahtjeva: {@code value == null} zadržava staru vrijednost, oznaka tajne je ručna (iz zahtjeva), a
     * komentari se vraćaju iz maske ({@link EnvFile#unmaskComment}). Postojeća tajna postaje obična varijabla samo uz
     * novu vrijednost, inače bi skidanje oznake otkrilo staru vrijednost. Dupli ključ se odbija, ne spaja tiho.
     */
    private static EnvFile mergeEnv(EnvFile old, List<EnvEntry> requested, String footer) {
        if (requested == null) return old;
        Map<String, String> oldValues = new HashMap<>();
        old.entries().forEach(e -> oldValues.put(e.key(), e.value()));
        List<EnvEntry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (EnvEntry e : requested) {
            if (!seen.add(e.key())) {
                throw new ValidationException(List.of(new Violation("ENV_DUPLICATE_KEY", null,
                        "Varijabla " + e.key() + " navedena je više puta")));
            }
            String value = e.value();
            if (value == null) {
                value = oldValues.get(e.key());
                if (value == null) {
                    throw new ValidationException(List.of(new Violation("ENV_VALUE_MISSING", null,
                            "Varijabla " + e.key() + " nema vrijednost ni staru vrijednost")));
                }
                if (!e.secret() && old.isSecret(e.key())) {
                    throw new ValidationException(List.of(new Violation("ENV_SECRET_NEEDS_VALUE", null,
                            "Tajna " + e.key() + " može postati obična varijabla samo s novom vrijednošću")));
                }
            }
            out.add(new EnvEntry(e.key(), value, e.secret(), EnvFile.unmaskComment(e.comment(), old)));
        }
        try {
            return new EnvFile(out, EnvFile.unmaskComment(footer, old));
        } catch (EnvFile.InvalidEntryException ex) {
            throw ValidationException.envInvalid(ex);
        }
    }

    private List<String> recipients() {
        return Recipients.read(git);
    }

    /** Vraća null kad je sve primijenjeno, inače poruku greške. */
    private String apply(ServiceSpec spec, NodeConfig node, ClusterState state, byte[] compose, byte[] appYml,
            EnvFile env, byte[] caddyfile) {
        DeployResult deployed;
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            deployed = deployer.deploy(ex, node.basePath(), spec, compose, appYml, env);
        } catch (RuntimeException e) {
            return "Primjena na " + node.name() + " nije uspjela: " + e.getMessage();
        }
        if (!deployed.ok()) {
            return deployed.error();
        }

        ClusterConfig c = state.cluster();
        NodeConfig edge = state.nodes().get(c.edgeNode());
        if (edge == null) {
            return "Edge node ne postoji u nodes/: " + c.edgeNode();
        }
        DeployResult reloaded;
        try (NodeExecutor ex = executors.forNode(c.edgeNode())) {
            reloaded = caddy.apply(ex, edge.basePath(), c.caddyDir(), caddyfile, state.caddyConfFiles());
        } catch (RuntimeException e) {
            applyState.setCaddyPending(true);
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
        if (!reloaded.ok()) {
            // commit je već pushan; watcher ponavlja primjenu Caddyja (npr. kad Caddy bude preuzet)
            applyState.setCaddyPending(true);
            return reloaded.error();
        }
        return null;
    }
}
