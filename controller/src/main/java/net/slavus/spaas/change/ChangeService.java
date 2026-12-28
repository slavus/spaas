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
import net.slavus.spaas.caddy.EdgeFirewall;
import net.slavus.spaas.caddy.ExternalCaddyDomains;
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
import net.slavus.spaas.secrets.AgeIdentity;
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

    /** Direktorij kontrolera nove instalacije ({@code /apps/spaas}, uz servise u {@code /apps/<ime>}). */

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
    private final Supplier<String> controlKey;

    @Inject
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            BackupInstaller backupInstaller, ServiceBusy busy, NodeOps nodeOps, AgeIdentity identity,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, audit, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity::current,
                new ServiceDeployer(), new CaddyApplier(nodeOps), applyState, backupInstaller, busy, nodeOps,
                () -> net.slavus.spaas.node.SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " "
                        + net.slavus.spaas.provision.ClusterKeys.CONTROL);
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
        this(git, executors, audit, crypto, identity, deployer, caddy, applyState, backupInstaller, busy, nodeOps,
                () -> "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEJzZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0 "
                        + net.slavus.spaas.provision.ClusterKeys.CONTROL);
    }

    /**
     * {@code controlKey}: javni ključ kontrolera ({@code spaas-control}) za skriptu edgea kad promjena L4 portova
     * mijenja vatrozid edgea ({@link EdgeFirewall}).
     */
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy, ApplyState applyState,
            BackupInstaller backupInstaller, ServiceBusy busy, NodeOps nodeOps, Supplier<String> controlKey) {
        this.controlKey = controlKey;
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
        return save(r, null);
    }

    /**
     * Kao {@link #save(ChangeRequest)}, uz izmjenu ručnog dijela Caddyfilea u istom commitu ({@code manualEdit}: stari
     * ručni dio → novi; null bez izmjene), npr. ručni blok koji servis preuzima ({@code ManualCaddyService}). Provjere
     * domene i iscrtavanje vide izmijenjeni ručni dio.
     */
    public ChangeResult save(ChangeRequest r, java.util.function.UnaryOperator<String> manualEdit) {
        busy.checkFree(r.service());
        if (r.apply() && r.spec() != null && !r.spec().l4Entries().isEmpty()) {
            // prije brava: novi L4 port ne smije biti zauzet na samom edgeu (Docker ga ne bi mogao objaviti)
            List<Violation> ports = edgePorts(r.spec());
            if (!ports.isEmpty()) throw new ValidationException(ports);
        }
        // prije RepoLocka: domene koje već ima korisnikov Caddyfile
        ExternalCaddyDomains.refreshQuietly(git, executors);
        String node = r.apply() && r.spec() != null ? r.spec().node() : null;
        Saved saved = node == null ? RepoLock.run(() -> doSave(r, manualEdit))
                : nodeOps.hold(node, "primjena servisa " + r.service(), () -> RepoLock.run(() -> doSave(r, manualEdit)));
        ChangeResult result = withFirewall(saved);
        if (result.applied() && backupInstaller != null) {
            // nakon otpuštanja RepoLocka: lozinka ako nedostaje, skripta i raspored prate spremljeni app.yml;
            // greška ne ruši spremanje
            backupInstaller.installAfterApply(r.service());
        }
        return result;
    }

    /**
     * Novi L4 portovi servisa (koje Caddy još ne objavljuje) na edgeu: {@link net.slavus.spaas.caddy.EdgePortCheck}.
     * Edge koji ne odgovori ne blokira spremanje (Caddy se tada pri zauzetom portu vraća na prethodno stanje).
     */
    private List<Violation> edgePorts(ServiceSpec spec) {
        record Edge(String name, int ssh, String compose, String caddy, Set<String> published) {}
        try {
            Edge e = RepoLock.run(() -> {
                ClusterState s = ClusterState.load(git);
                NodeConfig n = s.nodes().get(s.cluster().edgeNode());
                if (n == null) return null;
                return new Edge(n.name(), n.sshPort() == 0 ? 22 : n.sshPort(),
                        n.basePath() + "/" + s.cluster().caddyDir() + "/compose.yml", s.cluster().caddyDir() + "-caddy-1",
                        EdgeFirewall.keys(git.read(RepoPaths.caddyfile(s.cluster())).orElse(null)));
            });
            if (e == null) return List.of();
            List<String> fresh = spec.l4Entries().stream().map(l -> l.port() + "/" + l.protocol())
                    .filter(k -> !e.published().contains(k)).distinct().toList();
            if (fresh.isEmpty()) return List.of();
            try (NodeExecutor ex = executors.forNode(e.name())) {
                return net.slavus.spaas.caddy.EdgePortCheck.check(ex, e.ssh(), e.compose(), e.caddy(), fresh);
            }
        } catch (RuntimeException ex) {
            LOG.infof("Portovi gatewaya nisu pročitani za L4 servisa %s: %s", spec.name(), ex.getMessage());
            return List.of();
        }
    }

    /** Ishod spremanja pod bravama i vatrozid edgea koji se primjenjuje nakon njih (L4 portovi). */
    private record Saved(ChangeResult result, EdgeFirewall.Plan firewall, String edge) {}

    /**
     * Nakon otpuštanja RepoLocka i brave noda servisa: novi skup L4 portova u vatrozidu edgea (brava edgea), samo kad
     * je Caddy primijenjen. Greška ide u {@code applyError}.
     */
    private ChangeResult withFirewall(Saved s) {
        ChangeResult r = s.result();
        if (s.firewall() == null || !applyState.edgeFirewallPending()) return r;
        if (!r.applied()) {
            // watcher primjenjuje vatrozid kad Caddy bude primijenjen
            return r.applyError() == null ? r : new ChangeResult(r.commit(), false, r.applyError()
                    + "; vatrozid gatewaya čeka primjenu nakon Caddyja", r.warnings());
        }
        String err = EdgeFirewall.applyPendingHeld(git, executors, nodeOps, applyState, s.edge());
        return err == null ? r : new ChangeResult(r.commit(), false, err, r.warnings());
    }

    private Saved doSave(ChangeRequest r, java.util.function.UnaryOperator<String> manualEdit) {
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
        if (r.create()) ReservedNames.check(svc, state.cluster());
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
        ChangeChecks.requireSwarmMember(spec, state, node);
        // nova domena ne smije biti ona koju drži servis čija ruta čeka postInstall (još nije u gitu)
        if (spec.domain() != null && (existing == null || !spec.domain().equalsIgnoreCase(String.valueOf(
                existing.domain())))) {
            Violation w = ChangeChecks.waitingDomain(svc, spec.domain(), state, applyState.waitingDomains());
            if (w != null) {
                throw new ValidationException(List.of(w));
            }
        }

        // 3. env
        EnvFile oldEnv = state.envCipher(svc) == null
                ? new EnvFile(List.of())
                : state.env(svc, crypto, identity.get());
        EnvFile env = mergeEnv(oldEnv, r.env(), r.envFooter());
        // spaas.tls.format: pkcs12 → lozinka p12 kao tajna u .env.age (generira se jednom, nikad u gitu otvoreno)
        env = net.slavus.spaas.tls.CertDeliveryService.withP12Password(compose, oldEnv, env);

        // 4. pravila
        ChangeChecks.validateCompose(compose, spec, state, node);
        // identitet na mreži edge samo za servis koji se sprema: postojeći servisi s
        // aliasom ne gube rutu zbog tuđeg spremanja
        ChangeChecks.validateNetworkIdentity(compose, spec, state, node);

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
        byte[] gitCaddyfile = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
        byte[] existingCaddyfile = manualEdit == null ? gitCaddyfile
                : net.slavus.spaas.caddy.CaddyfileBlocks.withManual(manualEdit.apply(
                        net.slavus.spaas.caddy.CaddyfileBlocks.manualPart(gitCaddyfile)));
        Violation inManual = ChangeChecks.domainTaken(state.cluster(), spec, existing, existingCaddyfile);
        if (inManual != null) {
            throw new ValidationException(List.of(inManual));
        }
        ChangeChecks.requireManualParsable(existingCaddyfile);
        boolean l4Changed = existing == null || !spec.l4Entries().equals(existing.l4Entries());
        if (l4Changed && !spec.l4Entries().isEmpty()) {
            net.slavus.spaas.caddy.EdgeCaddyState.noL4Image().ifPresent(image -> {
                throw new ValidationException(List.of(ChangeChecks.l4ImageOutdated(image)));
            });
        }
        // korisnik mijenja L4 zapise: port koji Docker prije nije mogao objaviti pokušava se opet (vraća se ako se
        // spremanje odbije prije commita)
        Map<String, String> retried = l4Changed ? net.slavus.spaas.caddy.EdgeCaddyState.retry(
                new java.util.HashSet<>(spec.l4Entries().stream().map(l -> l.port() + "/" + l.protocol()).toList()))
                : Map.of();
        // ručni dio nakon izmjene: servis čiju (nepromijenjenu) domenu drži ručna stranica ne dobiva generiranu rutu
        Map<String, String> notRouted = new HashMap<>();
        List<ServiceSpec> routable;
        List<ExternalRoute> routes;
        byte[] caddyfile;
        try {
            routable = ChangeChecks.renderable(state, services,
                    name -> name.equals(svc) ? compose : state.compose(name),
                    new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(svc)), notRouted,
                    existingCaddyfile);
            Map<String, String> excluded = new HashMap<>(notRouted);
            routes = ChangeChecks.renderableRoutes(state, routable, existingCaddyfile, applyState.domainOwners(),
                    excluded);
            List<Violation> l4 = ChangeChecks.l4Conflicts(svc, spec, state, routable, routes, existingCaddyfile);
            if (!l4.isEmpty()) {
                throw new ValidationException(l4);
            }
            // L4 slušatelj drugog vlasnika (npr. terminate sa SNI-jem stare domene ovog servisa) ne nestaje tiho
            net.slavus.spaas.caddy.L4ListenerGuard.check(
                    net.slavus.spaas.caddy.L4ListenerGuard.current(state, gitCaddyfile, applyState.domainOwners()),
                    net.slavus.spaas.caddy.L4ListenerGuard.of(state, routable, routes, existingCaddyfile, excluded),
                    Set.of(svc));
            caddyfile = CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(), existingCaddyfile,
                    name -> name.equals(svc) ? compose : state.compose(name));
        } catch (RuntimeException e) {
            net.slavus.spaas.caddy.EdgeCaddyState.restore(retried);
            throw e;
        }
        writes.put(RepoPaths.caddyfile(state.cluster()), caddyfile);
        // L4 portovi edgea: firewallAllow i skripta edgea u istom commitu
        EdgeFirewall.Plan firewall = EdgeFirewall.plan(git, state, gitCaddyfile, caddyfile,
                () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes);
        List<Violation> warnings = new ArrayList<>(ComposeValidator.warnings(spec, state.cluster()));
        if (!firewall.added().isEmpty() || !firewall.removed().isEmpty()) {
            warnings.add(new Violation("L4_CADDY_RECREATED", null, "Skup L4 portova Caddyja se mijenja: Caddy se "
                    + "rekreira, pa je HTTP kratko nedostupan"));
        }
        if (firewall.note() != null) warnings.add(new Violation("L4_FIREWALL_DEFERRED", null, firewall.note()));
        if (notRouted.containsKey(svc)) {
            warnings.add(new Violation(state.cluster().externalCaddy() ? ChangeChecks.USER_DOMAIN
                    : "DOMAIN_IN_MANUAL", null, "Servis nema generiranu rutu: "
                    + notRouted.get(svc)));
        }

        // 6. commit i push; kod odbijanja lokalni commit se poništava
        String message = r.message() == null || r.message().isBlank() ? svc + ": izmjena" : r.message();
        String commit;
        try {
            commit = CommitPush.run(CommitSource.GUI, git, oldHead, writes, Set.of(), message, r.author(), r.trailers());
        } catch (RuntimeException e) {
            net.slavus.spaas.caddy.EdgeCaddyState.restore(retried);
            throw e;
        }
        if (firewall.changed()) {
            // „Samo commitaj“ ne primjenjuje Caddy: vatrozid čeka sljedeću primjenu Caddyja, da ne zatvori port koji
            // Caddy još poslužuje (ni ne otvori port prije slušatelja)
            if (r.apply()) applyState.setEdgeFirewallPending(true);
            else applyState.setEdgeFirewallPendingAfterCaddy();
        }

        // 7. primjena
        boolean applied = false;
        String applyError = null;
        if (r.apply()) {
            String[] notice = {null};
            applyError = apply(spec, node, state, compose, appYml, env, caddyfile, notice);
            if (applyError == null) {
                applyState.caddyApplied(ChangeChecks.routeOwners(routable, routes));
                // Caddy bez L4 modula: HTTP je primijenjen, a L4 zapisi ovog servisa čekaju nadogradnju Caddyja
                // korisnikov Caddy: napomena je izostavljena domena
                if (notice[0] != null && (!spec.l4Entries().isEmpty() || state.cluster().externalCaddy())) {
                    applyError = notice[0];
                }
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
        return new Saved(new ChangeResult(commit, applied, applyError, warnings), r.apply() ? firewall : null,
                state.cluster().edgeNode());
    }

    /** Spec i compose kakvi se commitaju. */
    record Placed(ServiceSpec spec, byte[] compose) {}

    /**
     * Ne-edge node (spec 8): servis s domenom dobiva {@code hostPort} (pri kreiranju iz {@link HostPorts}, poslije
     * zadržava onaj iz {@code app.yml}), a izloženi kontejner objavljuje {@code <wgIp>:<hostPort>:<port>} umjesto
     * mreže {@code edge}, koje na tom nodeu nema. U Swarm načinu je izloženi kontejner uz to na overlayu
     * ({@code swarm.overlay}), a objava i {@code hostPort} ostaju (dvostruki upstream za vrijeme prijelaza, povratak na
     * WireGuard bez gubitka); servis u usklađivanju ostaje u obliku WireGuarda. Servis bez domene samo gubi mrežu
     * {@code edge} (i overlay). Compose koji već odgovara ostaje bajt po bajt isti. Na edge nodeu compose se ne
     * mijenja, a {@code hostPort} se briše (Caddy ide preko mreže edge).
     */
    static Placed placeOnNode(ServiceSpec spec, byte[] compose, ServiceSpec existing, ClusterState state,
            NodeConfig node, boolean publishWithoutDomain) {
        if (!ComposeValidator.isRemote(state.cluster(), node)) {
            // L4 na edgeu: Caddy dolazi do kontejnera preko mreže edge, bez host porta
            ServiceSpec onEdge = withHostPort(spec, null).withL4(spec.l4Entries().stream()
                    .map(l -> l.withHostPort(null)).toList());
            List<String> l4Containers = onEdge.l4Entries().stream().map(ServiceSpec.L4::container).distinct().toList();
            if (l4Containers.isEmpty()) return new Placed(onEdge, compose);
            try {
                ComposeFile parsed = ComposeFile.parse(compose);
                byte[] out = parsed.withGatewayNetwork(state.cluster().gatewayNetworkName(), l4Containers).toYaml();
                return new Placed(onEdge, java.util.Arrays.equals(out, parsed.toYaml()) ? compose : out);
            } catch (RuntimeException e) {
                return new Placed(onEdge, compose); // neispravan compose prijavljuje validateCompose
            }
        }
        Integer kept = existing != null && node.name().equals(existing.node()) ? existing.hostPort() : null;
        // hostPort iz zahtjeva se nikad ne uzima (dodjeljuje ga HostPorts pod RepoLockom); bez domene se objavljuje
        // samo na izričit interni zahtjev (kopija vraćanja na ne-edge nodeu, ChangeRequest#publishWithoutDomain)
        boolean publish = (spec.domain() != null || publishWithoutDomain) && spec.expose() != null
                && node.wgIp() != null;
        Integer hostPort = publish && kept == null ? Integer.valueOf(HostPorts.allocate(state, node.name())) : kept;
        List<ServiceSpec.L4> oldL4 = existing != null && node.name().equals(existing.node()) ? existing.l4Entries()
                : List.of();
        List<ServiceSpec.L4> l4 = node.wgIp() == null ? spec.l4Entries()
                : assignL4HostPorts(spec.l4Entries(), oldL4, state, node, hostPort);
        ServiceSpec placed = withHostPort(spec, hostPort).withL4(l4);
        ComposeFile parsed;
        ComposeFile normalized;
        try {
            parsed = ComposeFile.parse(compose);
            normalized = publish && parsed.containers().contains(spec.expose().container())
                    ? parsed.publishOnWg(spec.expose().container(), node.wgIp(), hostPort, spec.expose().port())
                    : parsed.withoutEdgeNetwork();
            if (node.wgIp() != null && (!l4.isEmpty() || !oldL4.isEmpty())) {
                Set<Integer> owned = new HashSet<>();
                oldL4.forEach(x -> { if (x.hostPort() != null) owned.add(x.hostPort()); });
                l4.forEach(x -> { if (x.hostPort() != null) owned.add(x.hostPort()); });
                owned.remove(hostPort);
                Map<String, List<String>> wanted = new LinkedHashMap<>();
                for (ServiceSpec.L4 x : l4) {
                    if (x.hostPort() != null) {
                        wanted.computeIfAbsent(x.container(), k -> new ArrayList<>())
                                .add(ComposeValidator.l4WgPublish(node, x));
                    }
                }
                normalized = normalized.withL4Publishes(node.wgIp(), owned, wanted);
            }
            String exposed = spec.expose() == null ? null : spec.expose().container();
            boolean overlayWanted = ComposeValidator.isRemoteSwarm(state.cluster(), node) && spec.domain() != null
                    && exposed != null && parsed.containers().contains(exposed) && !converting(spec);
            normalized = withOverlay(normalized, state.cluster().swarmSettings().overlay(),
                    overlayWanted ? exposed : null);
        } catch (RuntimeException e) {
            return new Placed(placed, compose); // neispravan compose prijavljuje validateCompose
        }
        byte[] out = normalized.toYaml();
        return new Placed(placed, java.util.Arrays.equals(out, parsed.toYaml()) ? compose : out);
    }

    private static boolean converting(ServiceSpec spec) {
        return spec.adoption() != null && spec.adoption().state() == ServiceSpec.Adoption.State.CONVERTING;
    }

    /**
     * Compose u kojem je na overlayu točno {@code container} (null: nijedan), uz vanjsku definiciju mreže; compose
     * koji to već jest vraća se nepromijenjen (redoslijed mreža ostaje).
     */
    public static ComposeFile withOverlay(ComposeFile f, String overlay, String container) {
        boolean defined = f.definitions("networks").containsKey(overlay);
        boolean exact = f.containers().stream().allMatch(c -> f.networks(c).contains(overlay) == c.equals(container))
                && (container == null ? !defined
                        : defined && Boolean.TRUE.equals(f.definitions("networks").get(overlay).get("external")));
        if (exact) return f;
        ComposeFile out = f.withoutNetwork(overlay);
        return container == null ? out : out.withExternalNetwork(overlay, List.of(container));
    }

    /**
     * Host portovi L4 zapisa na ne-edge nodeu: zapis s istim portom i protokolom kao prije zadržava svoj host port,
     * novi dobiva sljedeći slobodan ({@link HostPorts}, uz HTTP {@code hostPort} i već dodijeljene); host port iz
     * zahtjeva se nikad ne uzima.
     */
    private static List<ServiceSpec.L4> assignL4HostPorts(List<ServiceSpec.L4> wanted, List<ServiceSpec.L4> old,
            ClusterState state, NodeConfig node, Integer httpHostPort) {
        Set<Integer> taken = new HashSet<>();
        if (httpHostPort != null) taken.add(httpHostPort);
        Map<String, Integer> kept = new HashMap<>();
        old.forEach(o -> { if (o.hostPort() != null) kept.putIfAbsent(o.port() + "/" + o.protocol(), o.hostPort()); });
        List<ServiceSpec.L4> out = new ArrayList<>();
        for (ServiceSpec.L4 w : wanted) {
            Integer hp = kept.remove(w.port() + "/" + w.protocol());
            if (hp == null || taken.contains(hp)) hp = HostPorts.allocate(state, node.name(), taken);
            taken.add(hp);
            out.add(w.withHostPort(hp));
        }
        return out;
    }

    private static ServiceSpec withHostPort(ServiceSpec s, Integer hostPort) {
        return new ServiceSpec(s.name(), s.node(), s.labels(), s.domain(), s.expose(), hostPort, s.backup(), s.admins(),
                s.adoption(), s.l4());
    }

    /**
     * Novi .env iz zahtjeva: {@code value == null} zadržava staru vrijednost, oznaka tajne je ručna (iz zahtjeva), a
     * komentari se vraćaju iz maske ({@link EnvFile#unmaskComment}). Postojeća tajna postaje obična varijabla samo uz
     * novu vrijednost, inače bi skidanje oznake otkrilo staru vrijednost. Dupli ključ se odbija, ne spaja tiho.
     */
    public static EnvFile mergeEnv(EnvFile old, List<EnvEntry> requested, String footer) {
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
            out.add(new EnvEntry(e.key(), value, e.secret(), e.comment()));
        }
        try {
            // komentari se vraćaju iz maske tek prema novom .env-u: red ostaje maskiran ako tajna iz njega u novom
            // .env-u više ne bi bila skrivena (obrisana ili bez oznake), da se stara vrijednost ne otkrije
            EnvFile result = new EnvFile(out, footer);
            List<EnvEntry> unmasked = new ArrayList<>();
            for (EnvEntry e : out) {
                unmasked.add(new EnvEntry(e.key(), e.value(), e.secret(),
                        EnvFile.unmaskComment(e.comment(), old, result)));
            }
            return new EnvFile(unmasked, EnvFile.unmaskComment(footer, old, result));
        } catch (EnvFile.InvalidEntryException ex) {
            throw ValidationException.envInvalid(ex);
        }
    }

    private List<String> recipients() {
        return Recipients.read(git);
    }

    /** Vraća null kad je sve primijenjeno, inače poruku greške. */
    private String apply(ServiceSpec spec, NodeConfig node, ClusterState state, byte[] compose, byte[] appYml,
            EnvFile env, byte[] caddyfile, String[] notice) {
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
            return "Gateway ne postoji u nodes/: " + c.edgeNode();
        }
        DeployResult reloaded;
        try (NodeExecutor ex = executors.forNode(c.edgeNode())) {
            reloaded = caddy.apply(ex, edge.name(), edge.basePath(), c.caddyTarget(), caddyfile, state.caddyConfFiles(),
                    true);
        } catch (RuntimeException e) {
            applyState.setCaddyPending(true);
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
        if (!reloaded.ok()) {
            // commit je već pushan; watcher ponavlja primjenu Caddyja (npr. kad Caddy bude preuzet)
            applyState.setCaddyPending(true);
            return reloaded.error();
        }
        applyState.setCaddyAppliedSha(reloaded.applied());
        if (!reloaded.error().isEmpty()) notice[0] = reloaded.error();
        return null;
    }

    /** Dešifrirani {@code .env} servisa iz trenutnog stanja repoa (npr. za redakciju izlaza naredbi). */
    public net.slavus.spaas.secrets.EnvFile currentEnv(String svc) {
        return ClusterState.load(git).env(svc, crypto, identity.get());
    }
}
