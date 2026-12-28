package net.slavus.spaas.adopt;

import net.slavus.spaas.Mappers;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupSecrets;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyTarget;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.HostPorts;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeImporter;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.ImportResult;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Usklađivanje preuzetog servisa: podaci se kopiraju (izvor se nikad ne briše ni mijenja) u
 * {@code <basePath>/<svc>/_data/}, servis se pokreće kao upravljani projekt {@code <svc>} s rutom u Caddyju, pa se
 * izvorni portovi uklanjaju. Svaki neuspjeh od zaustavljanja izvornog projekta nadalje vraća izvorni projekt,
 * {@code app.yml} na {@code unmanaged} i Caddy bez rute.
 */
@ApplicationScoped
public class ConversionService {

    static final String HELPER_IMAGE = "alpine:3.20";
    private static final String DATA_PREFIX = "./_data/";
    private static final String MOVE_ARROW = " -> _data/";
    /** Datoteka u sigurnosnoj kopiji s restart politikama izvornih kontejnera ({@code <ime> <politika>}). */
    static final String POLICIES = "restart-policies";
    /** Izvorni direktorij (bez {@code ./_data}) u sigurnosnoj kopiji usklađivanja na mjestu. */
    static final String SOURCE_ARCHIVE = "source.tgz";
    /** Anonimni volumeni izvornih kontejnera (vidi {@link AnonVolumes}); čita ih i prekid nakon pada kontrolera. */
    static final String ANON_VOLUMES = "anonymous-volumes";
    /** Direktoriji pod {@code _data/} u koje je posao kopirao (jedan po retku). */
    static final String COPIED_DIRS = "copied-dirs";
    /** Datoteke koje {@link ServiceDeployer} piše u {@code <basePath>/<svc>/}. */
    static final List<String> MANAGED_FILES = List.of("compose.yml", "app.yml", ".env");
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** Kopiranje i arhiviranje podataka, zaustavljanje i pokretanje projekata. */
    private static final Duration LONG = Duration.ofMinutes(30);
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(ZoneOffset.UTC);
    private static final ObjectMapper YAML = Mappers.yamlBuilder()
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
            .enable(YAMLWriteFeature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
            .build();

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final ApplyState applyState;
    private final AgeCrypto crypto;
    private final BackupSecrets backupSecrets;
    private final BackupInstaller backupInstaller;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final CaddyApplier caddy;
    private final int domainAttempts;
    private final Duration domainRetryDelay;
    private final NodeOps nodeOps;
    /** Servisi za koje upravo radi usklađivanje ili prekid. */
    private final Set<String> inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Inject
    public ConversionService(GitStore git, NodeExecutors executors, JobService jobs, ApplyState applyState,
            BackupInstaller backupInstaller, NodeOps nodeOps, AgeIdentity identity,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        // servis možda tek dohvaća certifikat ili se pokreće; domena dobiva do minute
        this(git, executors, jobs, applyState, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity),
                identity::current, new ServiceDeployer(), new CaddyApplier(nodeOps), 12,
                Duration.ofSeconds(5), backupInstaller, nodeOps);
        this.controlKey = () -> net.slavus.spaas.node.SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " "
                + net.slavus.spaas.provision.ClusterKeys.CONTROL;
    }

    public ConversionService(GitStore git, NodeExecutors executors, JobService jobs, ApplyState applyState,
            AgeCrypto crypto, Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy,
            int domainAttempts, Duration domainRetryDelay) {
        this(git, executors, jobs, applyState, crypto, identity, deployer, caddy, domainAttempts, domainRetryDelay,
                null);
    }

    /** {@code backupInstaller == null}: bez instalacije backupa nakon usklađivanja. */
    public ConversionService(GitStore git, NodeExecutors executors, JobService jobs, ApplyState applyState,
            AgeCrypto crypto, Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy,
            int domainAttempts, Duration domainRetryDelay, BackupInstaller backupInstaller) {
        this(git, executors, jobs, applyState, crypto, identity, deployer, caddy, domainAttempts, domainRetryDelay,
                backupInstaller, new NodeOps());
    }

    /** {@code nodeOps}: usklađivanje i njegov prekid drže node servisa cijelo vrijeme posla. */
    public ConversionService(GitStore git, NodeExecutors executors, JobService jobs, ApplyState applyState,
            AgeCrypto crypto, Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy,
            int domainAttempts, Duration domainRetryDelay, BackupInstaller backupInstaller, NodeOps nodeOps) {
        this.nodeOps = nodeOps;
        this.backupInstaller = backupInstaller;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.applyState = applyState;
        this.crypto = crypto;
        this.backupSecrets = new BackupSecrets(git, crypto);
        this.identity = identity;
        this.deployer = deployer;
        this.caddy = caddy;
        this.domainAttempts = domainAttempts;
        this.domainRetryDelay = domainRetryDelay;
    }

    // ---- plan ----

    /**
     * Plan iz spojenog composea izvornih datoteka ({@code docker compose ... config --no-interpolate} na nodeu,
     * samo čita). Reference {@code ${VAR}} ostaju u composeu, a vrijednosti su samo u šifriranom .env.
     *
     * @param exposeContainer null: kontejner koji je uvoz izabrao (prvi s objavljenim portom)
     * @param exposePort null: prvi ciljni port izloženog kontejnera
     * @throws ValidationException SERVICE_NOT_UNMANAGED, CADDY_NOT_TAKEN_OVER, SOURCE_DIR_CONFLICT,
     *     MANUAL_ROUTE_TO_INTERNAL, USER_ROUTE_TO_SERVICE i CADDY_NOT_READY (vlastiti Caddy), COMPOSE_CONFIG_FAILED, EXPOSE_MISSING, SECRET_IN_COMPOSE i kršenja
     *     pravila composea
     */
    public ConversionPlan plan(String svc, String domain, String exposeContainer, Integer exposePort) {
        record Loaded(ClusterState state, byte[] caddyfile) {}
        Loaded loaded = RepoLock.run(() -> {
            ClusterState st = ClusterState.load(git);
            return new Loaded(st, git.read(RepoPaths.caddyfile(st.cluster())).orElse(null));
        });
        ClusterState state = loaded.state();
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new jakarta.ws.rs.NotFoundException();
        }
        ClusterConfig c = state.cluster();
        net.slavus.spaas.change.ReservedNames.check(svc, c);
        if (!ComposeCmd.isAdopted(spec)) {
            throw violation("SERVICE_NOT_UNMANAGED", "Servis " + svc + " nije preuzet ili je već usklađen");
        }
        boolean external = c.externalCaddy();
        if (!external && (c.caddy() == null || !c.caddy().takenOver())) {
            throw violation("CADDY_NOT_TAKEN_OVER", "Caddy na gatewayu nije preuzet; najprije ga preuzmi");
        }
        NodeConfig node = state.nodes().get(spec.node());
        ServiceSpec.Adoption a = spec.adoption();
        String target = node.basePath() + "/" + svc;
        String source = trimSlash(a.sourceDir());
        // izvorni direktorij == direktorij servisa (npr. /apps/demo): usklađivanje na mjestu
        boolean inPlace = source.equals(target);
        if (source.startsWith(target + "/")) {
            throw violation("SOURCE_DIR_CONFLICT", "Izvorni direktorij " + a.sourceDir()
                    + " je unutar direktorija upravljanog servisa " + target + "; usklađivanje bi ga prepisalo");
        }
        String dom = domain == null || domain.isBlank() ? null : domain.strip().toLowerCase(java.util.Locale.ROOT);

        List<String> notes = new ArrayList<>();
        Normalized n;
        byte[] merged;
        Set<String> fileSources;
        Set<String> reserved = Set.of();
        EnvFile envFileVars;
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            ExecResult r = ex.exec(ComposeCmd.forAdopted(a) + " config --no-interpolate", TIMEOUT);
            if (!r.ok()) {
                throw violation("COMPOSE_CONFIG_FAILED", "docker compose config nije uspio: " + output(r));
            }
            merged = r.stdout().getBytes(StandardCharsets.UTF_8);
            n = normalize(merged, notes);
            refuseHostSystemMounts(n);
            fileSources = fileSources(ex, n);
            envFileVars = envFileVars(ex, r.stdout().getBytes(StandardCharsets.UTF_8), source + "/.env", notes);
            if (inPlace) {
                // postojeći sadržaj _data/ (i korisnikovi direktoriji koje compose ne koristi) se ne smije pogoditi
                ExecResult ls = ex.exec(nonEmptyEntries(source + "/_data"), TIMEOUT);
                reserved = ls.stdout().lines().map(String::strip).filter(l -> !l.isEmpty())
                        .collect(java.util.stream.Collectors.toCollection(HashSet::new));
            }
        }
        if (external) {
            refuseUserRoutes(state, node, a.project(), merged, n, notes);
            // korisnik je možda upravo maknuo svoj blok za tu domenu
            net.slavus.spaas.caddy.ExternalCaddyDomains.refresh(git, executors, applyState);
            // ruta bi se izostavila, a provjera domene prošla na korisnikovoj stranici
            Violation taken = dom == null ? null : ChangeChecks.userDomain(dom);
            if (taken != null) throw new ValidationException(List.of(taken));
        }
        ImportResult imp;
        try {
            imp = ComposeImporter.importCompose(n.compose(), svc, null, c.gatewayNetworkName());
        } catch (RuntimeException e) {
            throw violation("COMPOSE_INVALID", "Spojeni compose nije moguće uvesti: " + e.getMessage());
        }
        // vremenska zona samo za čitanje ostaje nepromijenjena (volumeMoves), pa uvozna napomena o prepisivanju ne vrijedi
        notes.addAll(imp.notes().stream()
                .filter(note -> !note.matches("^Volumen /etc/(localtime|timezone):/[^: ]+:ro kontejnera .*"))
                .toList());

        String exposed = exposeContainer == null || exposeContainer.isBlank() ? imp.exposedContainer()
                : exposeContainer.strip();
        Integer port = exposePort != null ? exposePort
                : exposed != null && exposed.equals(imp.exposedContainer()) ? imp.exposedPort() : null;
        if (dom != null && (exposed == null || port == null)) {
            throw violation("EXPOSE_MISSING", "Za domenu treba izloženi kontejner i port");
        }
        ServiceSpec.Expose expose = exposed == null || port == null ? null : new ServiceSpec.Expose(exposed, port);
        String exposedName = expose == null ? null : expose.container();
        Map<String, String> renames = manualRoutes(ManualCaddyfile.manualPart(loaded.caddyfile()), dom, svc,
                a.project(), n, exposedName, c.baseDomain(), notes);

        Map<String, Object> root = readYaml(imp.compose());
        List<String> moves = volumeMoves(root, n, fileSources, notes, inPlace ? source : null, reserved);
        if (inPlace) {
            notes.add("Usklađivanje na mjestu: " + source + " je ujedno direktorij servisa. Podaci pod " + source
                    + "/_data/ ostaju na mjestu; compose.yml, app.yml i .env upravljanog servisa pišu se u isti"
                    + " direktorij (prije toga se sprema source.tgz za povratak).");
            List<String> kept = a.composeFiles().stream().filter(f -> !f.equals("compose.yml")).toList();
            if (!kept.isEmpty()) {
                notes.add((kept.size() == 1 ? "Izvorna compose datoteka " + kept.get(0) + " ostaje u "
                        : "Izvorne compose datoteke " + String.join(", ", kept) + " ostaju u ") + source
                        + "; upravljani servis koristi samo compose.yml.");
            }
        }
        // ne-edge node (spec 8): bez mreže edge, izloženi kontejner objavljuje port na wg IP-u noda
        boolean remote = ComposeValidator.isRemote(c, node);
        // izvorni portovi servisa ostaju objavljeni dok traje usklađivanje, pa ni oni nisu slobodni
        Set<Integer> ownPorts = publishedPorts(n);
        Integer hostPort = remote && dom != null && expose != null && node.wgIp() != null
                ? Integer.valueOf(HostPorts.allocate(state, node.name(), ownPorts)) : null;
        setNetworks(root, exposedName, !remote, c.gatewayNetworkName());
        if (hostPort != null) {
            publishOnWg(root, exposedName, node.wgIp() + ":" + hostPort + ":" + expose.port());
            notes.add("Kontejner " + exposedName + " objavljuje " + node.wgIp() + ":" + hostPort + ":" + expose.port()
                    + " (samo na wg IP-u noda " + node.name() + "); Caddy na gatewayu dolazi na tu adresu.");
        }
        byte[] managed = writeYaml(root);
        List<String> originalPorts = exposedName == null ? List.of()
                : List.copyOf(n.ports().getOrDefault(exposedName, List.of()));
        n.ports().forEach((container, ports) -> {
            if (!container.equals(exposedName) && !ports.isEmpty()) {
                notes.add("Objavljeni portovi kontejnera " + container + " (" + String.join(", ", ports)
                        + ") nestaju pri pokretanju upravljanog servisa.");
            }
        });

        ServiceSpec managedSpec =
                withAdoption(spec, dom, expose, hostPort, ServiceSpec.Adoption.State.MANAGED, originalPorts);
        ServiceSpec convertingSpec =
                withAdoption(spec, dom, expose, hostPort, ServiceSpec.Adoption.State.CONVERTING, originalPorts);
        Map<String, ServiceSpec> services = new TreeMap<>(state.services());
        services.put(svc, managedSpec);
        ChangeChecks.preCheck(svc, managedSpec, state, services,
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(svc)));
        net.slavus.spaas.compose.Violation waiting = ChangeChecks.waitingDomain(svc, dom, state,
                applyState.waitingDomains());
        if (waiting != null) {
            throw new net.slavus.spaas.change.ValidationException(List.of(waiting));
        }
        byte[] converting = withPorts(managed, exposedName, originalPorts);
        if (ComposeValidator.isRemoteSwarm(c, node) && dom != null && exposedName != null) {
            // Swarm: usklađeni servis je na overlayu (Caddy ide po imenu kontejnera); u usklađivanju ostaje wg objava
            managed = net.slavus.spaas.change.ChangeService.withOverlay(net.slavus.spaas.compose.ComposeFile.parse(managed),
                    c.swarmSettings().overlay(), exposedName).toYaml();
            notes.add("Kontejner " + exposedName + " je na mreži " + c.swarmSettings().overlay() + " (Swarm); Caddy na"
                    + " gatewayu do njega dolazi preko overlaya, a objava na wg IP-u ostaje.");
            ChangeChecks.requireSwarmMember(managedSpec, state, node);
        }
        ChangeChecks.validateCompose(managed, managedSpec, state, node);
        ChangeChecks.validateCompose(converting, convertingSpec, state, node);
        // usklađeni servis ne smije na dijeljenoj mreži zadržati hostname, aliase ni links (preuzimanje tuđeg imena)
        ChangeChecks.validateNetworkIdentity(managed, managedSpec, state, node);
        ChangeChecks.validateNetworkIdentity(converting, convertingSpec, state, node);

        EnvFile adopted = state.adoptedEnv(svc, crypto, identity.get()).orElse(new EnvFile(List.of()));
        EnvFile env = adopted;
        try {
            // env_file datoteke (osim izvornog .env) pa environment blokovi, kojima compose daje prednost
            for (EnvEntry e : envFileVars.entries()) {
                env = env.with(e.key(), e.value());
            }
            for (EnvEntry e : imp.env().entries()) {
                env = env.with(e.key(), interpolate(e.value(), adopted, e.key(), notes));
            }
        } catch (EnvFile.InvalidEntryException e) {
            throw ValidationException.envInvalid(e);
        }
        refuseLiteralSecrets(env, managed, converting);
        return new ConversionPlan(svc, managed, List.copyOf(moves), originalPorts, dom, List.copyOf(notes), expose,
                env, inPlace, Map.copyOf(renames), hostPort);
    }

    /**
     * Ručni dio Caddyfilea nakon usklađivanja: ručna stranica domene nestaje (generirana ruta je zamjenjuje), a
     * upstreamovi prema kontejnerima projekta koji mijenjaju ime prepisuju se na novo ime
     * ({@code <svc>-<servis>-1}). Ruta prema kontejneru koji ostaje samo na mreži {@code internal} se odbija.
     *
     * @return staro → novo ime kontejnera za prepisivanje upstreamova
     * @throws ValidationException MANUAL_ROUTE_TO_INTERNAL
     */
    @SuppressWarnings("unchecked")
    private static Map<String, String> manualRoutes(String manual, String dom, String svc, String project,
            Normalized n, String exposed, String baseDomain, List<String> notes) {
        try {
            ManualCaddyfile.requireParsable(manual);
        } catch (IllegalArgumentException e) {
            // bez raščlanjenog ručnog dijela ručna stranica domene ne bi nestala, ni upstreamovi dobili nova imena
            throw violation("CADDYFILE_MANUAL_INVALID", e.getMessage());
        }
        String remaining = manual;
        if (dom != null) {
            remaining = ManualCaddyfile.removeSite(manual, dom);
            if (!remaining.equals(manual)) {
                notes.add("Ručna stranica za domenu " + dom + " uklanja se iz ručnog dijela Caddyfilea u istoj"
                        + " primjeni koja dodaje generiranu rutu; povratak je vraća.");
            }
        }
        // izvorna imena kontejnera: container_name ili <projekt>-<servis>-1 (i stari oblik <projekt>_<servis>_1)
        Map<String, String> oldNames = new HashMap<>();
        Map<String, Object> services = (Map<String, Object>) readYaml(n.compose()).get("services");
        services.forEach((c, v) -> {
            Object cn = v instanceof Map<?, ?> m ? m.get("container_name") : null;
            if (cn != null) oldNames.put(cn.toString(), c);
            if (project != null) {
                oldNames.put(project + "-" + c + "-1", c);
                oldNames.put(project + "_" + c + "_1", c);
            }
        });
        Map<String, String> renames = new TreeMap<>();
        Map<String, Violation> internal = new LinkedHashMap<>();
        Map<String, String> served = new LinkedHashMap<>();
        for (ManualCaddyfile.Upstream u : ManualCaddyfile.upstreams(remaining)) {
            String c = oldNames.get(u.host());
            if (c == null) continue;
            if (!c.equals(exposed)) {
                internal.putIfAbsent(u.site() + "|" + u.host(), new Violation("MANUAL_ROUTE_TO_INTERNAL", null,
                        "Ručna ruta " + u.site() + " vodi na kontejner " + u.host() + ", koji nakon usklađivanja"
                                + " nije na mreži gatewaya (samo internal); izloži taj kontejner ili ukloni rutu"));
            } else {
                String fresh = svc + "-" + c + "-1";
                if (!u.host().equals(fresh)) renames.put(u.host(), fresh);
                served.putIfAbsent(u.site(), fresh);
            }
        }
        if (dom == null) {
            notes.add("Servis se usklađuje bez domene, pa nema generiranu rutu; njegova ručna ruta u Caddyfileu ga i"
                    + " dalje poslužuje. Domena može biti poddomena od " + baseDomain + " ili vlastita domena (vlastiti"
                    + " blok u Caddyfileu i certifikat; DNS mora pokazivati na gateway).");
            served.forEach((site, container) -> notes.add("Ručna ruta " + site + " i nakon usklađivanja poslužuje"
                    + " servis (kontejner " + container + " na mreži gatewaya)."));
        }
        if (!internal.isEmpty()) {
            throw new ValidationException(List.copyOf(internal.values()));
        }
        renames.forEach((from, to) -> notes.add("Ručna ruta prema kontejneru " + from + " prepisuje se na " + to
                + " (novo ime kontejnera); povratak vraća staro ime."));
        return renames;
    }

    private static Set<Integer> publishedPorts(Normalized n) {
        Set<Integer> out = new HashSet<>();
        n.ports().values().forEach(ports -> ports.forEach(entry -> out.addAll(HostPorts.hostPorts(entry))));
        return out;
    }

    /**
     * Korisnikov Caddy ({@code caddy.mode: external}) ne smije voditi na kontejnere projekta. Kad se njegova
     * konfiguracija ne može pročitati, usklađivanje se odbija: rute su tada nepoznate.
     *
     * @throws ValidationException USER_ROUTE_TO_SERVICE, CADDY_NOT_READY
     */
    private void refuseUserRoutes(ClusterState state, NodeConfig node, String project, byte[] merged, Normalized n,
            List<String> notes) {
        ClusterConfig c = state.cluster();
        List<Violation> routes;
        try (NodeExecutor ex = executors.forNode(c.edgeNode()); NodeExecutor own = executors.forNode(node.name())) {
            var facts = net.slavus.spaas.caddy.ExternalCaddy.inspect(ex, c.caddyTarget().container());
            var config = net.slavus.spaas.caddy.ExternalCaddy.adapt(ex, facts).config();
            java.util.Set<String> unknown = UserCaddyRoutes.unresolved(config);
            if (!unknown.isEmpty()) {
                notes.add("Stranice " + String.join(", ", unknown) + " u tvojem Caddyju imaju varijablu u upstreamu, pa"
                        + " spaas ne zna vode li na ovaj servis. Provjeri ih prije usklađivanja.");
            }
            routes = UserCaddyRoutes.check(config, facts.networks(), readYaml(merged), project, node, node.name().equals(c.edgeNode()),
                    publishedPorts(n), UserCaddyRoutes.live(own, ex, project, facts.networks()));
        } catch (net.slavus.spaas.caddy.ExternalCaddyException e) {
            throw violation("CADDY_NOT_READY", "Rute tvojeg Caddyja nisu poznate, pa se servis ne usklađuje: "
                    + e.getMessage());
        }
        if (!routes.isEmpty()) throw new ValidationException(routes);
    }

    /** Plan i pokretanje posla; greške plana bacaju se odmah. Isti servis ne može imati dva posla odjednom. */
    public String start(String svc, String domain, String exposeContainer, Integer exposePort, String user) {
        claim(svc);
        String node = null;
        try {
            node = claimNode(svc, "usklađivanje servisa " + svc);
            ConversionPlan p = plan(svc, domain, exposeContainer, exposePort);
            String held = node;
            return jobs.start("Usklađivanje servisa " + svc, user, svc, job -> {
                try {
                    nodeOps.asOwner(held, () -> run(p, user, job));
                } finally {
                    nodeOps.release(held);
                    inFlight.remove(svc);
                }
            });
        } catch (RuntimeException e) {
            if (node != null) nodeOps.release(node);
            inFlight.remove(svc);
            throw e;
        }
    }

    /**
     * Zauzima node servisa (NodeOps, prije RepoLocka): usklađivanje seli podatke i zaustavlja izvorni projekt, pa se ne
     * preklapa s restartom, ažuriranjem ni ojačavanjem noda.
     *
     * @throws jakarta.ws.rs.NotFoundException ako servisa nema
     * @throws net.slavus.spaas.node.NodeBusyException ako je node zauzet
     */
    private String claimNode(String svc, String what) {
        ServiceSpec spec = RepoLock.run(() -> ClusterState.load(git)).services().get(svc);
        if (spec == null || spec.node() == null) throw new jakarta.ws.rs.NotFoundException();
        nodeOps.claimWaiting(spec.node(), what);
        return spec.node();
    }

    /**
     * Prekid usklađivanja servisa koji je ostao u stanju {@code converting} bez aktivnog posla (npr. nakon
     * restarta kontrolera): povratak na izvorni projekt kao posao.
     *
     * @throws ValidationException CONVERSION_RUNNING, NOT_CONVERTING
     */
    public String abort(String svc, String user) {
        ServiceSpec spec = RepoLock.run(() -> ClusterState.load(git)).services().get(svc);
        if (spec == null) {
            throw new jakarta.ws.rs.NotFoundException();
        }
        claim(svc);
        String node = null;
        try {
            if (spec.adoption() == null || spec.adoption().state() != ServiceSpec.Adoption.State.CONVERTING) {
                throw violation("NOT_CONVERTING", "Servis " + svc + " nije u usklađivanju");
            }
            node = claimNode(svc, "prekid usklađivanja servisa " + svc);
            String held = node;
            return jobs.start("Prekid usklađivanja servisa " + svc, user, svc, job -> {
                try {
                    nodeOps.asOwner(held, () -> runAbort(svc, user, job));
                } finally {
                    nodeOps.release(held);
                    inFlight.remove(svc);
                }
            });
        } catch (RuntimeException e) {
            if (node != null) nodeOps.release(node);
            inFlight.remove(svc);
            throw e;
        }
    }

    private void claim(String svc) {
        if (!inFlight.add(svc)) {
            throw violation("CONVERSION_RUNNING", "Za servis " + svc + " već radi usklađivanje ili njegov prekid");
        }
    }

    private void runAbort(String svc, String user, Job job) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(svc);
        if (spec == null || spec.adoption() == null
                || spec.adoption().state() != ServiceSpec.Adoption.State.CONVERTING) {
            throw new IllegalStateException("Servis " + svc + " nije u usklađivanju");
        }
        ServiceSpec.Adoption a = spec.adoption();
        ServiceSpec unmanaged = new ServiceSpec(svc, spec.node(), spec.labels(), null, null, null, spec.backup(),
                spec.admins(), new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, a.sourceDir(),
                        a.project(), a.composeFiles(), List.of()));
        NodeConfig node = state.nodes().get(spec.node());
        EdgeNode edge = EdgeNode.of(state);
        try (NodeExecutor ex = executors.forNode(spec.node());
                NodeExecutor remoteEdge = edge.isNode(node) ? null : executors.forNode(edge.name())) {
            Ops ops = new Ops(job, ex, svc, user, node.basePath(), state.cluster().caddyTarget(),
                    remoteEdge == null ? ex : remoteEdge, edge);
            JobStep s = job.step("Povratak na izvorni projekt");
            ExecResult ps = ops.exec("docker compose -p " + quote(svc) + " ps -a -q", TIMEOUT);
            boolean hasContainers = ps.ok() && !ps.stdout().isBlank();
            String dir = node.basePath() + "/" + svc;
            java.util.function.Consumer<List<String>> files;
            // sve se čita iz istog (najnovijeg) direktorija sigurnosnih kopija
            String bkp = newestBackupDir(ops, node.basePath(), svc);
            if (trimSlash(a.sourceDir()).equals(dir)) {
                // bez arhive upravljane datoteke nisu ni pisane (kopija prethodi pokretanju)
                files = errors -> {
                    if (bkp == null) {
                        return;
                    }
                    if (ops.exec("test -f " + quote(bkp + "/" + SOURCE_ARCHIVE), TIMEOUT).ok()) {
                        ops.restoreSource(bkp + "/" + SOURCE_ARCHIVE, dir, errors);
                    }
                    ops.restoreAnonVolumes(dir, a.composeFiles(),
                            AnonVolumes.parse(ops.readText(bkp + "/" + ANON_VOLUMES)), errors);
                    ops.setCopiesAside(dir, bkp, ops.readText(bkp + "/" + COPIED_DIRS).lines()
                            .filter(l -> !l.isBlank()).toList(), errors);
                };
            } else {
                // .env upravljanog direktorija nastaje tek usklađivanjem; neusklađen servis ga ne treba
                files = errors -> ops.run("rm -f " + quote(dir + "/.env"), errors);
            }
            ops.revert(s, hasContainers, true, unmanaged, RepoYaml.write(unmanaged), true,
                    bkp == null ? Map.of() : parsePolicies(ops.readText(bkp + "/" + POLICIES)), files);
        }
    }

    /**
     * Imena u {@code dir} osim praznih direktorija (zaostali prazni direktoriji prekinutog pokušaja ne zauzimaju
     * ime; nova kopija ionako ide u prazan direktorij).
     */
    static String nonEmptyEntries(String dir) {
        return "cd " + quote(dir) + " 2>/dev/null && for f in * .[!.]* ..?*; do [ -e \"$f\" ] || [ -L \"$f\" ]"
                + " || continue; if [ -d \"$f\" ] && [ -z \"$(ls -A \"$f\")\" ]; then continue; fi;"
                + " echo \"$f\"; done; true";
    }

    /** Najnoviji direktorij sigurnosnih kopija usklađivanja servisa (bez završne kose crte) ili null. */
    private static String newestBackupDir(Ops ops, String base, String svc) {
        ExecResult ls = ops.exec("ls -1d " + quote(backupRoot(base, svc)) + "/*/ 2>/dev/null | sort | tail -n 1",
                TIMEOUT);
        String path = ls.ok() ? ls.stdout().strip() : "";
        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        return path.isEmpty() ? null : path;
    }

    // ---- izvođenje ----

    public void run(ConversionPlan p, String user, Job job) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(p.service());
        if (spec == null || !ComposeCmd.isAdopted(spec)) {
            throw new IllegalStateException("Servis " + p.service() + " više nije preuzet i neusklađen");
        }
        NodeConfig node = state.nodes().get(spec.node());
        EdgeNode edge = EdgeNode.of(state);
        try (NodeExecutor ex = executors.forNode(spec.node());
                NodeExecutor remoteEdge = edge.isNode(node) ? null : executors.forNode(edge.name())) {
            new Run(p, user, job, ex, node.basePath(), spec, state.cluster().caddyTarget(),
                    remoteEdge == null ? ex : remoteEdge, edge).execute();
        }
    }

    /** Edge node, na kojem su Caddy i provjera domene (servis može biti na drugom nodeu). */
    private record EdgeNode(String name, String basePath) {

        static EdgeNode of(ClusterState state) {
            NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
            if (edge == null) {
                throw new IllegalStateException("Gateway ne postoji u nodes/: " + state.cluster().edgeNode());
            }
            return new EdgeNode(edge.name(), edge.basePath());
        }

        boolean isNode(NodeConfig node) {
            return name.equals(node.name());
        }
    }

    /** Jedno premještanje podataka iz plana. {@code dest} je relativno na {@code _data/}. */
    private record Move(String kind, String source, String dest) {

        static Move parse(String s) {
            int arrow = s.indexOf(MOVE_ARROW);
            int colon = s.indexOf(':');
            if (arrow < 0 || colon < 0 || colon > arrow) {
                throw new IllegalArgumentException("Neispravan zapis premještanja: " + s);
            }
            return new Move(s.substring(0, colon), s.substring(colon + 1, arrow),
                    s.substring(arrow + MOVE_ARROW.length()));
        }

        boolean isVolume() {
            return kind.equals("vol");
        }

        /** Bind mount datoteke: {@code dest} je {@code <dir>/<datoteka>}. */
        boolean isFile() {
            return dest.contains("/");
        }

        String destDir() {
            return isFile() ? dest.substring(0, dest.indexOf('/')) : dest;
        }

        String archive() {
            return (isVolume() ? source : "bind" + source.replace('/', '_')) + ".tgz";
        }
    }

    /**
     * Pomoćne operacije jednog posla na nodeu: naredbe s logom, koraci i povratak na izvorni projekt. Caddy (primjena,
     * provjera domene i validacija) je na edge nodeu ({@code edgeEx}, {@code edgeBase}); za servis na edgeu to je
     * isti executor kao {@code ex}.
     */
    private class Ops {
        final Job job;
        final NodeExecutor ex;
        final String svc;
        final String user;
        final String base;
        final CaddyTarget caddyTarget;
        final NodeExecutor edgeEx;
        final String edgeBase;
        /** Ime edge noda: promjena L4 portova Caddyja ga zauzima ({@link NodeOps}). */
        final String edgeName;
        /** Override s izvornim anonimnim volumenima, ako ga povratak piše; ide u izvorni {@code up -d}. */
        String extraComposeFile;

        Ops(Job job, NodeExecutor ex, String svc, String user, String base, CaddyTarget caddyTarget, NodeExecutor edgeEx,
                EdgeNode edge) {
            this.job = job;
            this.ex = ex;
            this.svc = svc;
            this.user = user;
            this.base = base;
            this.caddyTarget = caddyTarget;
            this.edgeEx = edgeEx;
            this.edgeBase = edge.basePath();
            this.edgeName = edge.name();
        }

        /**
         * Povratak: {@code down} novog projekta (bez {@code -v}), {@code up -d} izvornog projekta, commit koji vraća
         * {@code app.yml} (null: bez commita) i Caddy bez rute. Posao završava kao {@code rolled-back} ako je
         * izvorni projekt ponovno pokrenut.
         */
        void revert(JobStep s, boolean down, boolean up, ServiceSpec unmanaged, byte[] appYml, boolean applyCaddy,
                Map<String, String> policies, java.util.function.Consumer<List<String>> restoreFiles) {
            List<String> errors = new ArrayList<>();
            if (down && svc.equals(unmanaged.adoption().project())) {
                // isti projekt: down bi obrisao kontejnere s anonimnim volumenima; izvorni up -d ih ponovno stvara
                // iz izvornih datoteka i zadržava njihove anonimne volumene
                job.log("izvorni projekt se zove " + svc + ": bez down, izvorni up -d vraća kontejnere");
            } else if (down) {
                run("docker compose -p " + quote(svc) + " down", errors);
            }
            if (restoreFiles != null) {
                restoreFiles.accept(errors);
            }
            boolean started = up && run(ComposeCmd.forAdopted(unmanaged.adoption())
                    + (extraComposeFile == null ? "" : " -f " + quote(extraComposeFile)) + " up -d", errors);
            if (up) {
                restorePolicies(policies, errors);
            }
            if (started && svc.equals(unmanaged.adoption().project())) {
                removeManagedNetwork(ComposeCmd.forAdopted(unmanaged.adoption()));
            }
            Rendered withoutRoute = null;
            try {
                withoutRoute = RepoLock.run(() -> {
                    if (appYml != null) {
                        try {
                            revertCommit(unmanaged, appYml);
                        } catch (RuntimeException e) {
                            errors.add("git: " + message(e));
                        }
                    }
                    return render(ClusterState.load(git), unmanaged, null);
                });
            } catch (RuntimeException e) {
                errors.add("Caddyfile: " + message(e));
            }
            if (applyCaddy && withoutRoute != null) {
                try {
                    DeployResult r = caddy.apply(edgeEx, edgeName, edgeBase, caddyTarget, withoutRoute.caddyfile(),
                            withoutRoute.conf(), true);
                    job.log(r.log());
                    if (r.ok()) {
                        applyState.caddyApplied(withoutRoute.owners());
                        applyState.setCaddyAppliedSha(r.applied());
                    } else {
                        errors.add("Caddy: " + r.error());
                    }
                } catch (RuntimeException e) {
                    errors.add("Caddy: " + message(e));
                }
            }
            if (started) {
                job.rolledBack();
            }
            if (errors.isEmpty()) {
                s.ok(up ? "izvorni projekt " + unmanaged.adoption().project() + " ponovno radi; podaci su netaknuti"
                        : "ništa nije trebalo vraćati na nodeu");
            } else {
                s.fail(String.join("; ", errors));
            }
        }

        String readText(String path) {
            return ex.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse("");
        }

        /**
         * Kopije pokušaja na mjestu ostaju u {@code _data/}, pa bi ih ponovni pokušaj smatrao zauzetim imenima.
         * Premještaju se u {@code <bkp>/stale-<dir>}, kao i ostatak prethodnog pokušaja u {@code copyData}; nikad
         * se ne brišu.
         */
        void setCopiesAside(String dir, String bkp, List<String> dirs, List<String> errors) {
            for (String d : dirs) {
                String from = dir + "/_data/" + d;
                String to = bkp + "/stale-" + d;
                if (run("if [ -e " + quote(from) + " ]; then mv " + quote(from) + " " + quote(to) + "; fi", errors)) {
                    job.log("kopija " + from + " premještena u " + to);
                }
            }
        }

        /**
         * Vraća izvornim kontejnerima njihove anonimne volumene: piše override koji ih veže ({@code external}).
         * Ime je {@code <osnova>.override.<ext>} (compose ga sam učitava uz izvornu datoteku, pa ručni {@code up}
         * poslije radi). Ako takva datoteka već postoji, a nije naša, ne dira se: piše se
         * {@code compose.spaas-rollback.yml}. Izvorni {@code up -d} dobiva ga izričito s {@code -f}.
         */
        void restoreAnonVolumes(String dir, List<String> composeFiles, List<AnonVolumes> vols, List<String> errors) {
            if (vols.isEmpty()) {
                return;
            }
            String name = AnonVolumes.autoOverrideName(composeFiles);
            String path = name == null ? null : dir + "/" + name;
            String reason = path == null ? "izvorni compose nije standardnog imena" : null;
            if (reason == null) {
                // bilo koji od imena koja compose sam učitava, a nije naš: ne dira se. Greška čitanja (npr. prekid
                // veze) se tretira kao tuđa datoteka: nikad se ne prepisuje na temelju neuspjele provjere.
                try {
                    for (String candidate : AnonVolumes.OVERRIDE_NAMES) {
                        Optional<byte[]> cur = ex.read(dir + "/" + candidate);
                        if (cur.isPresent() && !new String(cur.get(), StandardCharsets.UTF_8)
                                .startsWith(AnonVolumes.MARKER)) {
                            reason = "datoteka " + candidate + " već postoji";
                            break;
                        }
                    }
                } catch (RuntimeException e) {
                    reason = "provjera postojećeg override-a nije uspjela (" + message(e) + ")";
                }
            }
            boolean separate = reason != null;
            if (separate) {
                path = dir + "/" + AnonVolumes.SEPARATE_NAME;
            }
            try {
                ex.write(path, AnonVolumes.overrideYaml(vols).getBytes(StandardCharsets.UTF_8), "0644");
            } catch (RuntimeException e) {
                errors.add("override " + path + ": " + message(e));
                return;
            }
            extraComposeFile = path;
            job.log("napisan " + path + ": izvorni anonimni volumeni (" + vols.size() + ") vezani na kontejnere"
                    + (separate ? "; " + reason + ", zato je napisana zasebna datoteka" : "")
                    + AnonVolumes.manualStartHint(composeFiles, path, !separate));
        }

        /**
         * Isti projekt: upravljano pokretanje je stvorilo mrežu {@code <svc>_internal} koju izvorni projekt ne treba.
         * Najbolji pokušaj: mreža koju još nešto koristi se ne dira (docker to odbija), greška se samo zapisuje.
         */
        private void removeManagedNetwork(String originalCmd) {
            String network = svc + "_internal";
            // izvorni compose koji sam definira mrežu internal: ta mreža je njegova, ne diramo je
            ExecResult cfg = exec(originalCmd + (extraComposeFile == null ? "" : " -f " + quote(extraComposeFile))
                    + " config --no-interpolate", TIMEOUT);
            boolean defines;
            try {
                defines = cfg.ok() && readYaml(cfg.stdout().getBytes(StandardCharsets.UTF_8))
                        .get("networks") instanceof Map<?, ?> nets && nets.containsKey("internal");
            } catch (RuntimeException e) {
                defines = true; // nečitljiv izlaz: radije ne diramo mrežu
            }
            if (!cfg.ok() || defines) {
                job.log("mreža " + network + " ostaje: " + (cfg.ok() ? "izvorni compose definira mrežu internal"
                        : "izvorni compose nije pročitan: " + output(cfg)));
                return;
            }
            ExecResult r = exec("docker network rm " + quote(network), TIMEOUT);
            if (!r.ok()) {
                job.log("mreža " + network + " nije uklonjena: " + output(r));
            }
        }

        /**
         * Na mjestu: izvorni direktorij iz {@code source.tgz}. Datoteke koje je zapisao spaas, a nisu bile u
         * arhivi, se brišu; ostalo se vraća iz arhive ({@code _data/} nije u arhivi i ostaje netaknut).
         */
        void restoreSource(String archive, String dir, List<String> errors) {
            ExecResult list = exec("tar -tzf " + quote(archive), TIMEOUT);
            if (!list.ok()) {
                errors.add("tar -tzf " + archive + ": " + output(list));
                return;
            }
            Set<String> members = new HashSet<>();
            list.stdout().lines().map(String::strip).forEach(l -> members.add(l.startsWith("./") ? l.substring(2) : l));
            for (String f : MANAGED_FILES) {
                if (!members.contains(f)) {
                    run("rm -f " + quote(dir + "/" + f), errors);
                }
            }
            run("tar -xzf " + quote(archive) + " -C " + quote(dir), errors);
        }

        /** Restart politike izvornih kontejnera kakve su bile prije zaustavljanja ({@code no} se ne dira). */
        void restorePolicies(Map<String, String> policies, List<String> errors) {
            Map<String, List<String>> byPolicy = new TreeMap<>();
            policies.forEach((name, policy) -> {
                if (!policy.equals("no") && CaddyTakeover.POLICY.matcher(policy).matches()) {
                    byPolicy.computeIfAbsent(policy, k -> new ArrayList<>()).add(quote(name));
                }
            });
            byPolicy.forEach((policy, names) ->
                    run("docker update " + quote("--restart=" + policy) + " " + String.join(" ", names), errors));
        }

        /**
         * Commit koji vraća {@code app.yml} na {@code unmanaged} i uklanja {@code compose.yml} i {@code .env.age}
         * upravljanog servisa (neusklađen servis ih nema); zovi unutar {@link RepoLock}.
         */
        private void revertCommit(ServiceSpec unmanaged, byte[] appYml) {
            git.fetchAndFastForward();
            ClusterState now = ClusterState.load(git);
            Rendered r = render(now, unmanaged, null);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.appYml(svc), appYml);
            writes.put(RepoPaths.caddyfile(now.cluster()), r.caddyfile());
            boolean fw = firewallPlan(writes, r.caddyfile());
            Set<String> deletes = new HashSet<>();
            for (String path : List.of(RepoPaths.composeYml(svc), RepoPaths.envAge(svc))) {
                if (git.read(path).isPresent()) deletes.add(path);
            }
            CommitPush.run(git, git.head(), writes, deletes, svc + ": usklađivanje vraćeno", user);
            if (fw) applyState.setEdgeFirewallPending(true);
        }

        void applyCaddy(JobStep s, Rendered r) {
            DeployResult d = caddy.apply(edgeEx, edgeName, edgeBase, caddyTarget, r.caddyfile(), r.conf(), true);
            job.log(d.log());
            if (!d.ok()) {
                s.fail(d.error());
                throw new StepFailed();
            }
            if (!d.error().isEmpty()) job.log(d.error());
            applyState.caddyApplied(r.owners());
            applyState.setCaddyAppliedSha(d.applied());
        }

        boolean attempt(JobStep s, Runnable body) {
            try {
                body.run();
                return true;
            } catch (StepFailed e) {
                return false;
            } catch (RuntimeException e) {
                s.fail(message(e));
                return false;
            }
        }

        void must(JobStep s, String cmd, Duration timeout) {
            must(s, ex, cmd, timeout);
        }

        void must(JobStep s, NodeExecutor on, String cmd, Duration timeout) {
            ExecResult r = exec(on, cmd, timeout);
            if (!r.ok()) {
                s.fail(cmd + ": " + output(r));
                throw new StepFailed();
            }
        }

        boolean run(String cmd, List<String> errors) {
            try {
                ExecResult r = exec(cmd, LONG);
                if (!r.ok()) {
                    errors.add(cmd + ": " + output(r));
                }
                return r.ok();
            } catch (RuntimeException e) {
                errors.add(cmd + ": " + message(e));
                return false;
            }
        }

        ExecResult exec(String cmd, Duration timeout) {
            return exec(ex, cmd, timeout);
        }

        ExecResult exec(NodeExecutor on, String cmd, Duration timeout) {
            job.log("$ " + cmd);
            ExecResult r = on.exec(cmd, timeout);
            String out = (r.stdout() + r.stderr()).strip();
            if (!out.isEmpty()) {
                job.log(out);
            }
            return r;
        }
    }

    private final class Run extends Ops {
        private final ConversionPlan p;
        /** {@code .env} servisa nakon pretvorbe (s TLS_P12_PASSWORD za pkcs12; isti u commitu i u deployu). */
        private EnvFile convertedEnv;
        private final ServiceSpec original;
        private final String originalCmd;
        private final List<Move> moves;
        /** Specovi i composei ovog posla; hostPort se može promijeniti pri commitu (vidi {@link #commitConverting}). */
        private ServiceSpec convertingSpec;
        private ServiceSpec managedSpec;
        private byte[] convertingCompose;
        private byte[] managedCompose;
        /** Što je ovaj posao promijenio; povratak vraća samo to. */
        private boolean stopped;
        private boolean deployed;
        private boolean committed;
        private boolean routeApplied;
        private byte[] originalAppYml;
        /** Sigurnosna kopija ovog izvođenja. */
        private final String bkp;
        /** Restart politike izvornih kontejnera prije zaustavljanja, po imenu kontejnera. */
        private final Map<String, String> policies = new LinkedHashMap<>();
        /** Na mjestu: izvorni direktorij je u {@code source.tgz}. */
        private boolean sourceArchived;
        /** Direktoriji pod {@code _data/} u koje je ovaj posao počeo kopirati (za povratak na mjestu). */
        private final Set<String> copiedDirs = new java.util.LinkedHashSet<>();
        private List<AnonVolumes> anonVolumes = List.of();
        /** {@code <basePath>/<svc>/.env} je postojao prije prvog pokretanja upravljanog servisa. */
        private boolean envExisted = true;

        private EnvFile env(byte[] compose) {
            if (convertedEnv == null) {
                convertedEnv = net.slavus.spaas.tls.CertDeliveryService.withP12Password(compose, p.env(), p.env());
            }
            return convertedEnv;
        }

        Run(ConversionPlan p, String user, Job job, NodeExecutor ex, String base, ServiceSpec original,
                CaddyTarget caddyTarget, NodeExecutor edgeEx, EdgeNode edge) {
            super(job, ex, p.service(), user, base, caddyTarget, edgeEx, edge);
            this.p = p;
            this.original = original;
            this.originalCmd = ComposeCmd.forAdopted(original.adoption());
            this.moves = p.volumeMoves().stream().map(Move::parse).toList();
            this.convertingSpec = withAdoption(original, p.domain(), p.expose(), p.hostPort(),
                    ServiceSpec.Adoption.State.CONVERTING, p.originalPorts());
            this.managedSpec = withAdoption(original, p.domain(), p.expose(), p.hostPort(),
                    ServiceSpec.Adoption.State.MANAGED, p.originalPorts());
            this.managedCompose = p.newCompose();
            this.convertingCompose = withPorts(p.newCompose(),
                    p.expose() == null ? null : p.expose().container(), p.originalPorts());
            this.bkp = backupDir(base, p.service());
        }

        void execute() {
            p.notes().forEach(note -> job.log("napomena: " + note));
            // kopija nakon zaustavljanja: baze i datoteke su u dosljednom stanju
            boolean ok = stopOriginal()
                    && backup()
                    && copyData()
                    && commitConverting()
                    && deploy("Pokretanje servisa s izvornim portovima", convertingCompose, convertingSpec)
                    && applyRoute()
                    && checkDomain("Provjera domene")
                    && deploy("Uklanjanje objavljenih portova", managedCompose, managedSpec)
                    && validateCaddy()
                    && checkDomain("Ponovna provjera domene")
                    && finish();
            if (!ok) {
                JobStep s = job.step("Povratak");
                String dir = base + "/" + svc;
                java.util.function.Consumer<List<String>> files = null;
                if (p.inPlace() && sourceArchived) {
                    files = errors -> {
                        restoreSource(bkp + "/" + SOURCE_ARCHIVE, dir, errors);
                        if (deployed) {
                            // bez upravljanog deploya kontejneri izvornog projekta su samo zaustavljeni
                            restoreAnonVolumes(dir, original.adoption().composeFiles(), anonVolumes, errors);
                        }
                        setCopiesAside(dir, bkp, List.copyOf(copiedDirs), errors);
                    };
                } else if (!p.inPlace() && deployed && !envExisted) {
                    // .env s tajnama u direktoriju neusklađenog servisa ne treba nikome
                    files = errors -> run("rm -f " + quote(dir + "/.env"), errors);
                }
                revert(s, deployed, stopped, original, committed ? originalAppYml : null,
                        committed || routeApplied, policies, files);
            }
        }

        // 2.
        private boolean backup() {
            JobStep s = job.step("Sigurnosna kopija podataka");
            return attempt(s, () -> {
                String dir = bkp;
                StringBuilder manifest = new StringBuilder();
                if (p.inPlace()) {
                    // upravljane datoteke se pišu u izvorni direktorij; povratak ga vraća iz ove arhive
                    String archive = dir + "/" + SOURCE_ARCHIVE;
                    must(s, "tar -C " + quote(base + "/" + svc) + " --exclude=./_data -czf " + quote(archive) + " .",
                            LONG);
                    sourceArchived = true;
                    manifest.append(SOURCE_ARCHIVE).append(" dir:").append(base).append('/').append(svc)
                            .append(" (bez _data)\n");
                }
                for (Move m : moves) {
                    String archive = m.archive();
                    String cmd;
                    if (m.isVolume()) {
                        cmd = "docker run --rm -v " + quote(m.source() + ":/v:ro") + " -v " + quote(dir + ":/b")
                                + " " + HELPER_IMAGE + " tar -C /v -czf " + quote("/b/" + archive) + " .";
                    } else if (m.isFile()) {
                        cmd = "tar -C " + quote(parent(m.source())) + " -czf " + quote(dir + "/" + archive) + " "
                                + quote(fileName(m.source()));
                    } else {
                        cmd = "tar -C " + quote(m.source()) + " -czf " + quote(dir + "/" + archive) + " .";
                    }
                    must(s, cmd, LONG);
                    ExecResult st = exec("stat -c %s " + quote(dir + "/" + archive), TIMEOUT);
                    String size = st.ok() && !st.stdout().isBlank() ? st.stdout().strip() : "?";
                    job.log(archive + ": " + size + " B");
                    manifest.append(archive).append(' ').append(m.kind()).append(':').append(m.source())
                            .append(' ').append(size).append('\n');
                }
                ex.write(dir + "/manifest.txt", manifest.toString().getBytes(StandardCharsets.UTF_8), "0600");
                s.ok(dir + " (" + moves.size() + " arhiva)");
            });
        }

        // 1.
        private boolean stopOriginal() {
            JobStep s = job.step("Zaustavljanje izvornog projekta");
            return attempt(s, () -> {
                must(s, "mkdir -p " + quote(bkp), TIMEOUT);
                // zaustavljeni kontejneri s restart politikom vratili bi se nakon restarta dockera ili noda
                ExecResult ps = exec(originalCmd + " ps -a -q", TIMEOUT);
                List<String> ids = ps.ok() ? ps.stdout().lines().map(String::strip).filter(l -> !l.isEmpty())
                        .map(ComposeCmd::quote).toList() : List.of();
                if (!ids.isEmpty()) {
                    ExecResult inspect = exec("docker inspect -f '{{.Name}} {{.HostConfig.RestartPolicy.Name}}' "
                            + String.join(" ", ids), TIMEOUT);
                    if (!inspect.ok()) {
                        s.fail("restart politike izvornih kontejnera nisu pročitane: " + output(inspect));
                        throw new StepFailed();
                    }
                    policies.putAll(parsePolicies(inspect.stdout()));
                    StringBuilder saved = new StringBuilder();
                    policies.forEach((name, policy) -> saved.append(name).append(' ').append(policy).append('\n'));
                    ex.write(bkp + "/" + POLICIES, saved.toString().getBytes(StandardCharsets.UTF_8), "0600");
                }
                if (p.inPlace() && svc.equals(original.adoption().project()) && !ids.isEmpty()) {
                    // upravljani compose zamjenjuje anonimne volumene bindom; povratak ih mora vratiti kontejnerima
                    ExecResult mounts = exec("docker inspect -f '" + AnonVolumes.INSPECT_FORMAT + "' "
                            + String.join(" ", ids), TIMEOUT);
                    if (!mounts.ok()) {
                        s.fail("anonimni volumeni izvornih kontejnera nisu pročitani: " + output(mounts));
                        throw new StepFailed();
                    }
                    AnonVolumes.Parsed parsed = AnonVolumes.parseInspect(mounts.stdout());
                    anonVolumes = parsed.volumes();
                    parsed.notes().forEach(job::log);
                    if (!anonVolumes.isEmpty()) {
                        ex.write(bkp + "/" + ANON_VOLUMES, AnonVolumes.serialize(anonVolumes)
                                .getBytes(StandardCharsets.UTF_8), "0600");
                        job.log("anonimni volumeni izvornih kontejnera zabilježeni: " + anonVolumes.size());
                    }
                }
                stopped = true; // i djelomično zaustavljen projekt povratak ponovno pokreće
                must(s, originalCmd + " stop", LONG);
                if (!policies.isEmpty()) {
                    must(s, "docker update --restart=no " + String.join(" ",
                            policies.keySet().stream().map(ComposeCmd::quote).toList()), TIMEOUT);
                }
                s.ok(original.adoption().project());
            });
        }

        // 3.
        private boolean copyData() {
            JobStep s = job.step("Kopiranje podataka");
            return attempt(s, () -> {
                Set<String> checked = new HashSet<>();
                for (Move m : moves) {
                    String to = base + "/" + svc + "/_data/" + m.destDir();
                    if (checked.add(m.destDir())) {
                        // ostatak prethodnog pokušaja se ne miješa s novom kopijom; premješta se, nikad ne briše
                        ExecResult ls = exec("ls -A " + quote(to) + " 2>/dev/null", TIMEOUT);
                        if (ls.ok() && !ls.stdout().isBlank()) {
                            must(s, "mv " + quote(to) + " " + quote(bkp + "/stale-" + m.destDir()), TIMEOUT);
                            job.log(to + " nije bio prazan; premješten u " + bkp + "/stale-" + m.destDir());
                        }
                    }
                    if (copiedDirs.add(m.destDir()) && p.inPlace()) {
                        ex.write(bkp + "/" + COPIED_DIRS, (String.join("\n", copiedDirs) + "\n")
                                .getBytes(StandardCharsets.UTF_8), "0600");
                    }
                    must(s, "mkdir -p " + quote(to), TIMEOUT);
                    String cmd;
                    if (m.isFile()) {
                        String name = fileName(m.source());
                        cmd = "docker run --rm -v " + quote(m.source() + ":/from/" + name + ":ro") + " -v "
                                + quote(to + ":/to") + " " + HELPER_IMAGE + " cp -a " + quote("/from/" + name)
                                + " /to/";
                    } else {
                        cmd = "docker run --rm -v " + quote(m.source() + ":/from:ro") + " -v " + quote(to + ":/to")
                                + " " + HELPER_IMAGE + " cp -a /from/. /to/";
                    }
                    must(s, cmd, LONG);
                }
                s.ok(moves.size() + " izvora kopirano; izvori su netaknuti");
            });
        }

        // 4.
        private boolean commitConverting() {
            JobStep s = job.step("Commit: usklađivanje u tijeku");
            return attempt(s, () -> {
                String commit = RepoLock.run(() -> {
                    git.fetchAndFastForward();
                    ClusterState fresh = ClusterState.load(git);
                    ServiceSpec cur = fresh.services().get(svc);
                    if (cur == null || !ComposeCmd.isAdopted(cur)) {
                        throw new IllegalStateException("Servis " + svc + " se u međuvremenu promijenio u repou");
                    }
                    originalAppYml = fresh.appYml(svc);
                    keepHostPortFree(fresh);
                    Map<String, byte[]> writes = new LinkedHashMap<>();
                    writes.put(RepoPaths.appYml(svc), RepoYaml.write(convertingSpec));
                    writes.put(RepoPaths.composeYml(svc), convertingCompose);
                    // spaas.tls.format: pkcs12 → lozinka p12 kao tajna (kao spremanje kroz ChangeService)
                    writes.put(RepoPaths.envAge(svc), crypto.encrypt(env(convertingCompose).serialize(),
                            Recipients.read(git)));
                    String c = CommitPush.run(git, git.head(), writes, Set.of(), svc + ": usklađivanje u tijeku",
                            user);
                    committed = true;
                    return c;
                });
                s.ok(commit);
            });
        }

        /**
         * hostPort iz plana mogao je u međuvremenu dobiti drugi servis na istom nodeu: tada se dodjeljuje novi i
         * prepisuju spec i compose ovog posla (zove se pod {@link RepoLock}, prije commita i prvog pokretanja).
         */
        private void keepHostPortFree(ClusterState fresh) {
            Integer port = managedSpec.hostPort();
            if (port == null) {
                return;
            }
            boolean taken = fresh.services().entrySet().stream().anyMatch(e -> !e.getKey().equals(svc)
                    && original.node().equals(e.getValue().node()) && port.equals(e.getValue().hostPort()));
            if (!taken) {
                return;
            }
            NodeConfig node = fresh.nodes().get(original.node());
            Set<Integer> own = new HashSet<>();
            p.originalPorts().forEach(o -> own.addAll(HostPorts.hostPorts(o)));
            int fresher = HostPorts.allocate(fresh, original.node(), own);
            String exposed = p.expose().container();
            String from = node.wgIp() + ":" + port + ":" + p.expose().port();
            String to = node.wgIp() + ":" + fresher + ":" + p.expose().port();
            managedCompose = replacePort(managedCompose, exposed, from, to);
            convertingCompose = replacePort(convertingCompose, exposed, from, to);
            managedSpec = withAdoption(original, p.domain(), p.expose(), fresher, ServiceSpec.Adoption.State.MANAGED,
                    p.originalPorts());
            convertingSpec = withAdoption(original, p.domain(), p.expose(), fresher,
                    ServiceSpec.Adoption.State.CONVERTING, p.originalPorts());
            job.log("host port " + port + " na nodeu " + original.node() + " u međuvremenu je zauzet; novi je "
                    + fresher + " (" + to + ")");
        }

        // 5. i 8.
        private boolean deploy(String name, byte[] compose, ServiceSpec spec) {
            JobStep s = job.step(name);
            if (!deployed && !p.inPlace()) {
                envExisted = exec("test -e " + quote(base + "/" + svc + "/.env"), TIMEOUT).ok();
            }
            deployed = true;
            return attempt(s, () -> {
                DeployResult r = deployer.deploy(ex, base, spec, compose, RepoYaml.write(spec), env(compose));
                job.log(r.log());
                if (!r.ok()) {
                    s.fail(r.error());
                    throw new StepFailed();
                }
                s.ok("projekt " + svc);
            });
        }

        // 6.
        private boolean applyRoute() {
            JobStep s = job.step("Primjena Caddyja s novom rutom");
            if (p.domain() == null && p.upstreamRenames().isEmpty()) {
                s.ok("servis nema domenu");
                return true;
            }
            routeApplied = true;
            return attempt(s, () -> {
                Rendered r = RepoLock.run(() -> render(ClusterState.load(git), managedSpec, managedCompose,
                        this::convertedManual));
                applyCaddy(s, r);
                s.ok(p.domain() == null ? "ručne rute: " + String.join(", ", p.upstreamRenames().values())
                        : p.domain());
            });
        }

        /** Ručni dio nakon usklađivanja: bez ručne stranice domene, upstreamovi na nova imena kontejnera. */
        private String convertedManual(String manual) {
            String m = p.domain() == null ? manual : ManualCaddyfile.removeSite(manual, p.domain());
            return ManualCaddyfile.rewriteUpstreams(m, p.upstreamRenames());
        }

        // 7.
        private boolean checkDomain(String name) {
            JobStep s = job.step(name);
            if (p.domain() == null) {
                s.ok("servis nema domenu");
                return true;
            }
            return attempt(s, () -> {
                String code = DomainProbe.probe(edgeEx, p.domain(), 443, domainAttempts, domainRetryDelay);
                if (DomainProbe.accepted(code)) {
                    s.ok(p.domain() + ": " + code);
                } else {
                    s.fail(p.domain() + ": " + code);
                    throw new StepFailed();
                }
            });
        }

        // 8. (provjera Caddyfilea nakon ponovnog pokretanja)
        private boolean validateCaddy() {
            JobStep s = job.step("Provjera Caddyfilea");
            return attempt(s, () -> {
                if (caddyTarget.external()) {
                    net.slavus.spaas.caddy.ExternalCaddy.validate(edgeEx,
                            net.slavus.spaas.caddy.ExternalCaddy.inspect(edgeEx, caddyTarget.container()));
                    s.ok("valjan");
                    return;
                }
                must(s, edgeEx, "docker compose -f " + quote(edgeBase + "/" + caddyTarget.dir() + "/compose.yml")
                        + " exec -T caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile", TIMEOUT);
                s.ok("valjan");
            });
        }

        /**
         * Override s anonimnim volumenima iz ranijeg povratka (prepoznaje se po prvom retku) više ne treba usklađenom
         * servisu; premješta se u sigurnosnu kopiju ove runde. Najbolji pokušaj, tuđe datoteke se ne diraju.
         */
        private void moveRollbackOverridesAway() {
            List<String> names = new ArrayList<>(AnonVolumes.OVERRIDE_NAMES);
            names.add(AnonVolumes.SEPARATE_NAME);
            for (String name : names) {
                String f = quote(base + "/" + svc + "/" + name);
                ExecResult r = exec("if [ -f " + f + " ] && [ \"$(head -n 1 " + f + ")\" = " + quote(AnonVolumes.MARKER)
                        + " ]; then mv " + f + " " + quote(bkp + "/") + "; fi", TIMEOUT);
                if (!r.ok()) {
                    job.log("upozorenje: " + name + " nije premješten: " + output(r));
                }
            }
        }

        // 9.: Caddy za usklađeno stanje, pa commit
        private boolean finish() {
            JobStep s = job.step("Servis usklađen: Caddy i commit");
            routeApplied = true;
            return attempt(s, () -> {
                Rendered applied = RepoLock.run(() -> {
                    git.fetchAndFastForward();
                    return render(ClusterState.load(git), managedSpec, managedCompose, this::convertedManual);
                });
                applyCaddy(s, applied);
                String commit = RepoLock.run(() -> {
                    git.fetchAndFastForward();
                    ClusterState fresh = ClusterState.load(git);
                    ServiceSpec cur = fresh.services().get(svc);
                    if (cur == null || cur.adoption() == null
                            || cur.adoption().state() != ServiceSpec.Adoption.State.CONVERTING) {
                        throw new IllegalStateException("Servis " + svc + " se u međuvremenu promijenio u repou");
                    }
                    Rendered r = render(fresh, managedSpec, managedCompose, this::convertedManual);
                    Map<String, byte[]> writes = new LinkedHashMap<>();
                    writes.put(RepoPaths.appYml(svc), RepoYaml.write(managedSpec));
                    writes.put(RepoPaths.composeYml(svc), managedCompose);
                    writes.put(RepoPaths.caddyfile(fresh.cluster()), r.caddyfile());
                    writes.putAll(backupSecrets.passwordWrites(svc));
                    boolean fw = firewallPlan(writes, r.caddyfile());
                    String done = CommitPush.run(git, git.head(), writes, Set.of(), svc + ": usklađen", user);
                    if (fw) applyState.setEdgeFirewallPending(true);
                    return done;
                });
                s.ok(commit);
                if (p.inPlace()) {
                    moveRollbackOverridesAway();
                }
                if (backupInstaller != null) {
                    // tek usklađen servis dobiva skriptu i raspored; greška ne ruši usklađivanje
                    backupInstaller.installService(svc);
                    Map<String, String> errs = backupInstaller.errors();
                    for (String key : List.of(BackupInstaller.NODE_ERROR_PREFIX + original.node(), svc)) {
                        if (errs.containsKey(key)) {
                            job.log("upozorenje: " + errs.get(key));
                        }
                    }
                }
            });
        }
    }

    /** Caddyfile s rutama i servisi koji su u njemu (za vlasnike domena). */
    private record Rendered(byte[] caddyfile, List<ServiceSpec> routable,
            List<net.slavus.spaas.routes.ExternalRoute> routes, Map<String, byte[]> conf) {
        Map<String, String> owners() {
            return ChangeChecks.routeOwners(routable, routes);
        }
    }

    /**
     * Caddyfile za stanje u kojem servis ima {@code spec}; {@code compose} je compose s kojim se servis provjerava
     * (null: iz repoa). Zovi unutar {@link RepoLock}.
     */
    private Rendered render(ClusterState state, ServiceSpec spec, byte[] compose) {
        return render(state, spec, compose, null);
    }

    /** Javni ključ kontrolera za skriptu edgea (vatrozid L4 portova). */
    private java.util.function.Supplier<String> controlKey = () -> "ssh-ed25519 "
            + "AAAAC3NzaC1lZDI1NTE5AAAAIEJzZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0ZXN0 "
            + net.slavus.spaas.provision.ClusterKeys.CONTROL;

    /**
     * Vatrozid edgea u istom commitu: ručni dio Caddyfilea se mijenja (stara stranica preuzetog servisa nestaje), pa se
     * skup L4 slušatelja može promijeniti ({@code l4Allow}). True kad vatrozid čeka primjenu (watcher, nakon Caddyja).
     */
    private boolean firewallPlan(Map<String, byte[]> writes, byte[] caddyfile) {
        ClusterState state = ClusterState.load(git);
        return net.slavus.spaas.caddy.EdgeFirewall.plan(git, state,
                git.read(RepoPaths.caddyfile(state.cluster())).orElse(null), caddyfile,
                () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes).changed();
    }

    /** Kao {@link #render(ClusterState, ServiceSpec, byte[])}, s ručnim dijelom iz gita promijenjenim kroz {@code manual}. */
    private Rendered render(ClusterState state, ServiceSpec spec, byte[] compose,
            java.util.function.UnaryOperator<String> manual) {
        Map<String, ServiceSpec> services = new TreeMap<>(state.services());
        services.put(spec.name(), spec);
        byte[] existing = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
        if (manual != null) {
            existing = ManualCaddyfile.withManual(manual.apply(ManualCaddyfile.manualPart(existing)));
        }
        // ručni dio koji se ne može raščlaniti bi izostavio sve vanjske rute: Caddyfile se ne mijenja
        ChangeChecks.requireManualParsable(existing);
        List<ServiceSpec> routable = ChangeChecks.renderable(state, services,
                name -> name.equals(spec.name()) && compose != null ? compose : state.compose(name),
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(spec.name())), new HashMap<>(),
                existing);
        var routes = ChangeChecks.renderableRoutes(state, routable, existing, applyState.domainOwners(),
                new HashMap<>());
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(), existing,
                name -> name.equals(spec.name()) && compose != null ? compose : state.compose(name));
        return new Rendered(caddyfile, routable, routes, state.caddyConfFiles());
    }

    /** Korak je već označen kao neuspio. */
    private static final class StepFailed extends RuntimeException {
        StepFailed() {
            super(null, null, false, false);
        }
    }

    // ---- spojeni compose ----

    /**
     * Spojeni compose u kratkoj sintaksi (kakvu uvoz očekuje). Po kontejneru: {@code volumes} su kratki zapisi
     * predani uvozu, {@code sources} izvor svakog od njih ({@code vol:<pravo ime>}, {@code bind:<putanja>} ili null
     * kad se ne kopira), a {@code ports} objavljeni portovi u kratkoj sintaksi.
     */
    record Normalized(byte[] compose, Map<String, List<String>> volumes, Map<String, List<String>> sources,
            Map<String, List<String>> ports) {}

    /** Duga sintaksa iz {@code docker compose config} u kratku; imenovani volumeni dobivaju pravo docker ime. */
    @SuppressWarnings("unchecked")
    static Normalized normalize(byte[] merged, List<String> notes) {
        Map<String, Object> root;
        try {
            root = readYaml(merged);
        } catch (RuntimeException e) {
            throw violation("COMPOSE_INVALID", "Izlaz docker compose config nije ispravan YAML: " + e.getMessage());
        }
        Object name = root.remove("name");
        String project = name == null ? null : name.toString();
        Map<String, String> volumeNames = new HashMap<>();
        if (root.get("volumes") instanceof Map<?, ?> vols) {
            vols.forEach((k, v) -> {
                Object real = v instanceof Map<?, ?> m ? m.get("name") : null;
                volumeNames.put(String.valueOf(k), real != null ? real.toString()
                        : project == null ? String.valueOf(k) : project + "_" + k);
            });
        }
        if (!(root.get("services") instanceof Map<?, ?> services)) {
            throw violation("COMPOSE_INVALID", "Spojeni compose nema 'services'");
        }
        Map<String, List<String>> volumes = new LinkedHashMap<>();
        Map<String, List<String>> sources = new LinkedHashMap<>();
        Map<String, List<String>> ports = new LinkedHashMap<>();
        for (var entry : services.entrySet()) {
            String c = String.valueOf(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> raw)) continue;
            Map<String, Object> svc = (Map<String, Object>) raw;
            List<String> shortVols = new ArrayList<>();
            List<String> src = new ArrayList<>();
            List<Object> tmpfs = new ArrayList<>(list(svc.get("tmpfs")));
            for (Object v : list(svc.get("volumes"))) {
                if (v instanceof Map<?, ?> m) {
                    String type = String.valueOf(m.get("type"));
                    String targetPath = String.valueOf(m.get("target"));
                    Object source = m.get("source");
                    String suffix = isTrue(m.get("read_only")) ? ":ro" : "";
                    switch (type) {
                        case "volume" -> {
                            if (source == null || source.toString().isBlank()) {
                                shortVols.add(targetPath);
                                src.add(null);
                                notes.add("Anonimni volumen " + targetPath + " kontejnera " + c
                                        + " se ne kopira; novi direktorij je prazan.");
                            } else {
                                shortVols.add(source + ":" + targetPath + suffix);
                                src.add("vol:" + volumeNames.getOrDefault(source.toString(),
                                        project == null ? source.toString() : project + "_" + source));
                            }
                        }
                        case "bind" -> {
                            shortVols.add(source + ":" + targetPath + suffix);
                            src.add("bind:" + source);
                        }
                        case "tmpfs" -> tmpfs.add(targetPath);
                        default -> notes.add("Mount tipa " + type + " (" + targetPath + ") kontejnera " + c
                                + " nije prenesen.");
                    }
                } else {
                    String s = String.valueOf(v);
                    int colon = s.indexOf(':');
                    String source = colon < 0 ? null : s.substring(0, colon);
                    shortVols.add(s);
                    src.add(source == null ? null : source.startsWith("/") ? "bind:" + source
                            : "vol:" + volumeNames.getOrDefault(source, source));
                }
            }
            if (svc.containsKey("volumes")) {
                if (shortVols.isEmpty()) svc.remove("volumes");
                else svc.put("volumes", shortVols);
            }
            if (!tmpfs.isEmpty()) svc.put("tmpfs", tmpfs);
            List<String> shortPorts = new ArrayList<>();
            for (Object port : list(svc.get("ports"))) {
                shortPorts.add(shortPort(port));
            }
            if (svc.containsKey("ports")) svc.put("ports", shortPorts);
            if (svc.get("env_file") instanceof List<?> envFiles) {
                svc.put("env_file", envFiles.stream()
                        .map(e -> e instanceof Map<?, ?> m ? String.valueOf(m.get("path")) : String.valueOf(e))
                        .toList());
            }
            volumes.put(c, shortVols);
            sources.put(c, src);
            ports.put(c, shortPorts);
        }
        return new Normalized(writeYaml(root), volumes, sources, ports);
    }

    /**
     * Vrijednost iz {@code environment} bloka (bez interpolacije) razriješena kao što bi compose: {@code $$} je
     * {@code $}, {@code ${X}} i {@code $X} uzimaju se iz izvornog .env, {@code ${X:-z}}/{@code ${X-z}} daju zamjenu
     * za praznu/nepostavljenu, {@code ${X:+z}}/{@code ${X+z}} daju {@code z} samo za nepraznu/postavljenu, a
     * {@code ${X:?e}}/{@code ${X?e}} zahtijevaju vrijednost. Zamjene mogu sadržavati varijable. Nepoznata varijabla
     * bez operatora postaje prazna, uz napomenu.
     *
     * @throws ValidationException ENV_REQUIRED_MISSING za {@code ?} bez vrijednosti
     */
    static String interpolate(String value, EnvFile source, String key, List<String> notes) {
        Map<String, String> vars = new HashMap<>();
        source.entries().forEach(e -> vars.put(e.key(), e.value()));
        return interpolate(value, vars, key, notes);
    }

    private static String interpolate(String value, Map<String, String> vars, String key, List<String> notes) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < value.length()) {
            char ch = value.charAt(i);
            if (ch != '$' || i + 1 >= value.length()) {
                out.append(ch);
                i++;
                continue;
            }
            char next = value.charAt(i + 1);
            if (next == '$') {
                out.append('$');
                i += 2;
            } else if (next == '{') {
                int end = closingBrace(value, i + 2);
                if (end < 0) {
                    out.append(value.substring(i));
                    break;
                }
                String expr = value.substring(i + 2, end);
                int op = indexOfOperator(expr);
                String name = op < 0 ? expr : expr.substring(0, op);
                String rest = op < 0 ? "" : expr.substring(op);
                String v = vars.get(name);
                boolean colon = rest.startsWith(":");
                String operator = colon ? rest.substring(1, Math.min(2, rest.length())) : rest.isEmpty() ? ""
                        : rest.substring(0, 1);
                String arg = rest.substring(Math.min(rest.length(), colon ? 2 : 1));
                // ':' znači "prazno vrijedi kao nepostavljeno"
                boolean set = v != null && (!colon || !v.isEmpty());
                switch (operator) {
                    case "-" -> out.append(set ? v : interpolate(arg, vars, key, notes));
                    case "+" -> out.append(set ? interpolate(arg, vars, key, notes) : "");
                    case "?" -> {
                        if (!set) {
                            throw violation("ENV_REQUIRED_MISSING", "Varijabla " + name + " (u " + key + ") je"
                                    + " obavezna (" + "${" + expr + "}) a nema vrijednost u izvornom .env");
                        }
                        out.append(v);
                    }
                    default -> out.append(resolve(name, v, key, notes));
                }
                i = end + 1;
            } else if (next == '_' || Character.isLetter(next)) {
                int end = i + 1;
                while (end < value.length()
                        && (value.charAt(end) == '_' || Character.isLetterOrDigit(value.charAt(end)))) {
                    end++;
                }
                String name = value.substring(i + 1, end);
                out.append(resolve(name, vars.get(name), key, notes));
                i = end;
            } else {
                out.append(ch);
                i++;
            }
        }
        return out.toString();
    }

    /**
     * Varijable iz {@code env_file} datoteka spojenog composea (osim izvornog .env, koji je već u gitu). Compose
     * {@code config --no-interpolate} ostavlja samo putanje, a uvoz ih uklanja; zato se sadržaj čita s noda
     * (tolerantno) i ide u upravljani .env. Kasnija datoteka ima prednost, kao u composeu.
     */
    @SuppressWarnings("unchecked")
    private static EnvFile envFileVars(NodeExecutor ex, byte[] merged, String sourceEnv, List<String> notes) {
        EnvFile out = new EnvFile(List.of());
        Set<String> seen = new HashSet<>();
        Object services = readYaml(merged).get("services");
        if (!(services instanceof Map<?, ?> map)) {
            return out;
        }
        for (var e : ((Map<String, Object>) map).entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> svc)) continue;
            for (Object f : list(svc.get("env_file"))) {
                String path = f instanceof Map<?, ?> m ? String.valueOf(m.get("path")) : String.valueOf(f);
                boolean required = !(f instanceof Map<?, ?> m) || !"false".equals(String.valueOf(m.get("required")));
                if (path.equals(sourceEnv) || !seen.add(path)) continue;
                Optional<byte[]> content = ex.read(path);
                if (content.isEmpty()) {
                    if (required) {
                        notes.add("env_file " + path + " (kontejner " + e.getKey() + ") nije čitljiv na nodeu;"
                                + " njegove varijable nisu prenesene.");
                    }
                    continue;
                }
                EnvFile.LenientResult parsed = EnvFile.parseLenient(content.get());
                notes.addAll(parsed.skipped().stream().map(s -> path + ": " + s).toList());
                for (EnvEntry v : parsed.env().entries()) {
                    out = out.with(v.key(), v.value());
                }
                if (!parsed.env().entries().isEmpty()) {
                    notes.add("Varijable iz env_file " + path + " (kontejner " + e.getKey() + ") premještene su u"
                            + " .env: " + String.join(", ", parsed.env().entries().stream().map(EnvEntry::key)
                                    .toList()) + ".");
                }
            }
        }
        return out;
    }

    /**
     * Bind sistemske putanje noda (docker socket, {@code /proc}, {@code /sys}, {@code /etc/*}, {@code /}) se ne
     * kopira u {@code _data/} niti smije ostati: takav servis se ne usklađuje.
     */
    private static void refuseHostSystemMounts(Normalized n) {
        List<Violation> found = new ArrayList<>();
        n.sources().forEach((c, list) -> {
            List<String> shortVols = n.volumes().getOrDefault(c, List.of());
            Set<String> reported = new HashSet<>();
            for (int i = 0; i < list.size(); i++) {
                String s = list.get(i);
                if (s == null || !s.startsWith("bind:")) continue;
                String path = s.substring("bind:".length());
                // vremenska zona samo za čitanje ostaje kakva jest (bez kopije)
                if (i < shortVols.size() && ComposeValidator.isAllowedHostBind(shortVols.get(i))) continue;
                if (isHostSystemPath(path) && reported.add(path)) {
                    found.add(new Violation("HOST_PATH_MOUNT", c, "Kontejner " + c + " montira sistemsku putanju"
                            + " noda " + path + "; takav servis se ne usklađuje (dopušteni su samo /etc/localtime i"
                            + " /etc/timezone samo za čitanje, :ro)"));
                }
            }
        });
        if (!found.isEmpty()) {
            throw new ValidationException(found);
        }
    }

    static boolean isHostSystemPath(String path) {
        String p = trimSlash(path);
        return p.equals("/") || p.equals("/var/run/docker.sock") || p.equals("/run/docker.sock")
                || p.equals("/proc") || p.startsWith("/proc/") || p.equals("/sys") || p.startsWith("/sys/")
                || p.equals("/etc") || p.startsWith("/etc/");
    }

    /** Zatvarajuća zagrada za izraz koji počinje na {@code from}, uz ugniježđene {@code ${...}}; -1 ako je nema. */
    private static int closingBrace(String value, int from) {
        int depth = 0;
        for (int i = from; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                if (depth == 0) return i;
                depth--;
            }
        }
        return -1;
    }

    private static int indexOfOperator(String expr) {
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == ':' || c == '-' || c == '?' || c == '+') return i;
        }
        return -1;
    }

    private static String resolve(String name, String value, String key, List<String> notes) {
        if (value == null) {
            notes.add("Varijabla " + name + " (u " + key + ") nije u izvornom .env; vrijednost je prazna.");
            return "";
        }
        return value;
    }

    /**
     * Vrijednost tajne iz .env ({@link EnvFile#isSecretKey}, barem 6 znakova) doslovno u composeu znači tajnu u
     * gitu: plan se odbija. Obične vrijednosti (npr. {@code POSTGRES_USER=postgres}) smiju se pojaviti.
     */
    private static void refuseLiteralSecrets(EnvFile env, byte[]... composes) {
        List<Violation> found = new ArrayList<>();
        for (EnvEntry e : env.entries()) {
            if (!EnvFile.isSecretKey(e.key()) || e.value().length() < 6) continue;
            for (byte[] compose : composes) {
                if (new String(compose, StandardCharsets.UTF_8).contains(e.value())) {
                    found.add(new Violation("SECRET_IN_COMPOSE", null, "Vrijednost varijable " + e.key()
                            + " doslovno je upisana u compose; zamijeni je referencom ${" + e.key() + "}"));
                    break;
                }
            }
        }
        if (!found.isEmpty()) {
            throw new ValidationException(found);
        }
    }

    /** {@code [host_ip:][published:]target[/protokol]}; tcp se ne piše. */
    private static String shortPort(Object port) {
        if (!(port instanceof Map<?, ?> m)) {
            return String.valueOf(port);
        }
        String target = String.valueOf(m.get("target"));
        String published = m.get("published") == null ? "" : m.get("published").toString();
        String hostIp = m.get("host_ip") == null ? "" : m.get("host_ip").toString();
        StringBuilder sb = new StringBuilder();
        if (!hostIp.isEmpty()) {
            sb.append(hostIp.contains(":") ? "[" + hostIp + "]" : hostIp).append(':').append(published).append(':');
        } else if (!published.isEmpty()) {
            sb.append(published).append(':');
        }
        sb.append(target);
        Object protocol = m.get("protocol");
        if (protocol != null && !protocol.toString().equals("tcp")) {
            sb.append('/').append(protocol);
        }
        return sb.toString();
    }

    /**
     * Izvori bind mountova koji su na nodeu obične datoteke (samo čita). Uvoz to pogađa po imenu, što ne radi za
     * datoteke bez nastavka ({@code ./Caddyfile}) ni za direktorije s točkom u imenu.
     */
    private static Set<String> fileSources(NodeExecutor ex, Normalized n) {
        List<String> binds = n.sources().values().stream().flatMap(List::stream)
                .filter(s -> s != null && s.startsWith("bind:")).map(s -> s.substring("bind:".length()))
                .distinct().toList();
        if (binds.isEmpty()) {
            return Set.of();
        }
        String cmd = "for p in " + String.join(" ", binds.stream().map(b -> quote(b)).toList())
                + "; do [ -f \"$p\" ] && echo \"$p\"; done; true";
        ExecResult r = ex.exec(cmd, TIMEOUT);
        if (!r.ok()) {
            throw violation("BIND_CHECK_FAILED", "Provjera bind mountova na nodeu nije uspjela: " + output(r));
        }
        return Set.copyOf(r.stdout().lines().filter(binds::contains).toList());
    }

    /**
     * Premještanja podataka: kratki zapisi predani uvozu uspoređuju se s onima koje je uvoz prepisao (isti
     * redoslijed). Bind izvor je datoteka ili direktorij prema stanju na nodeu ({@code fileSources}). Isti izvor u
     * više kontejnera dijeli jedan direktorij, kao i prije.
     */
    @SuppressWarnings("unchecked")
    private static List<String> volumeMoves(Map<String, Object> root, Normalized n, Set<String> fileSources,
            List<String> notes, String inPlaceSource, Set<String> reserved) {
        List<String> moves = new ArrayList<>();
        Map<String, String> dirBySource = new HashMap<>();
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        // na mjestu: novi direktoriji ne smiju pogoditi postojeće ni one koje binds pod _data/ već koriste
        Set<String> used = new HashSet<>(reserved);
        if (inPlaceSource != null) {
            n.sources().values().forEach(list -> list.forEach(s -> {
                String rel = inPlaceRelative(s, inPlaceSource);
                if (rel != null) used.add(rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel);
            }));
        }
        for (var e : services.entrySet()) {
            String c = e.getKey();
            Map<String, Object> svc = (Map<String, Object>) e.getValue();
            List<String> before = n.volumes().getOrDefault(c, List.of());
            List<String> src = n.sources().getOrDefault(c, List.of());
            List<String> after = new ArrayList<>(list(svc.get("volumes")).stream().map(String::valueOf).toList());
            boolean changed = false;
            for (int i = 0; i < before.size() && i < after.size(); i++) {
                String converted = after.get(i);
                if (ComposeValidator.isAllowedHostBind(before.get(i))) {
                    // vremenska zona samo za čitanje: isti zapis, bez kopije i sigurnosne kopije
                    if (!converted.equals(before.get(i))) {
                        after.set(i, before.get(i));
                        changed = true;
                    }
                    continue;
                }
                if (converted.equals(before.get(i)) || src.get(i) == null || !converted.startsWith(DATA_PREFIX)) {
                    continue;
                }
                String rest = converted.substring(converted.indexOf(':'));
                String dest = converted.substring(DATA_PREFIX.length(), converted.indexOf(':'));
                String inPlaceRel = inPlaceSource == null ? null : inPlaceRelative(src.get(i), inPlaceSource);
                if (inPlaceRel != null) {
                    // podaci su već u <svc>/_data/: isti put, bez kopiranja
                    after.set(i, DATA_PREFIX + inPlaceRel + rest);
                    changed = true;
                    continue;
                }
                if (src.get(i).startsWith("bind:")) {
                    String path = src.get(i).substring("bind:".length());
                    boolean file = fileSources.contains(path);
                    String dir = dest.contains("/") ? dest.substring(0, dest.indexOf('/')) : dest;
                    String actual = file ? dir + "/" + path.substring(path.lastIndexOf('/') + 1) : dir;
                    if (!actual.equals(dest)) {
                        dest = actual;
                        after.set(i, DATA_PREFIX + dest + rest);
                        changed = true;
                        notes.add("Izvor " + path + " kontejnera " + c + " je na nodeu "
                                + (file ? "datoteka" : "direktorij") + "; montira se " + DATA_PREFIX + dest + ".");
                    }
                }
                if (inPlaceSource != null && (dest.contains("/") || !dirBySource.containsKey(src.get(i)))) {
                    String file = dest.contains("/") ? dest.substring(dest.indexOf('/')) : "";
                    String fresh = freeDir(c, used) + file;
                    if (!fresh.equals(dest)) {
                        dest = fresh;
                        after.set(i, DATA_PREFIX + dest + rest);
                        changed = true;
                    }
                }
                if (!dest.contains("/")) {
                    String shared = dirBySource.putIfAbsent(src.get(i), dest);
                    if (shared != null) {
                        after.set(i, DATA_PREFIX + shared + rest);
                        changed = true;
                        notes.add("Kontejner " + c + " dijeli " + src.get(i) + " s drugim kontejnerom: ./_data/"
                                + shared + ".");
                        continue;
                    }
                }
                moves.add(src.get(i) + MOVE_ARROW + dest);
            }
            if (changed) {
                svc.put("volumes", after);
            }
        }
        return moves;
    }

    /** Put ispod {@code <izvor>/_data/} za bind izvor {@code bind:<izvor>/_data/X}, inače null. */
    private static String inPlaceRelative(String source, String inPlaceSource) {
        String prefix = "bind:" + inPlaceSource + "/_data/";
        if (source == null || !source.startsWith(prefix)) return null;
        String rel = trimSlash(source.substring(prefix.length()));
        return rel.isEmpty() || rel.equals("/") || List.of(rel.split("/")).contains("..") ? null : rel;
    }

    /** Prvo slobodno ime {@code c}, {@code c-2}, ... koje nije u {@code used}; dodaje ga u {@code used}. */
    private static String freeDir(String c, Set<String> used) {
        String dir = c;
        for (int i = 2; !used.add(dir); i++) {
            dir = c + "-" + i;
        }
        return dir;
    }

    /**
     * Samo izloženi kontejner je na mreži gatewaya {@code gw} (kad je {@code edge} true); ostali samo na {@code internal}.
     * Na ne-edge nodeu ({@code edge} false) mreže edge nema.
     */
    @SuppressWarnings("unchecked")
    private static void setNetworks(Map<String, Object> root, String exposed, boolean edge, String gw) {
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        services.forEach((c, v) -> ((Map<String, Object>) v).put("networks",
                edge && c.equals(exposed) ? List.of("internal", gw) : List.of("internal")));
        Map<String, Object> nets = new LinkedHashMap<>();
        nets.put("internal", new LinkedHashMap<>());
        if (exposed != null && edge) {
            nets.put(gw, new LinkedHashMap<>(Map.of("external", true)));
        }
        root.put("networks", nets);
    }

    /** {@code ports} zapis {@code from} izloženog kontejnera postaje {@code to}; ostali zapisi ostaju. */
    @SuppressWarnings("unchecked")
    private static byte[] replacePort(byte[] compose, String exposed, String from, String to) {
        Map<String, Object> root = readYaml(compose);
        Map<String, Object> container = (Map<String, Object>) ((Map<String, Object>) root.get("services")).get(exposed);
        if (container.get("ports") instanceof List<?> ports) {
            container.put("ports", new ArrayList<>(ports.stream()
                    .map(e -> from.equals(String.valueOf(e)) ? to : e).toList()));
        }
        return writeYaml(root);
    }

    /** Izloženi kontejner objavljuje samo {@code entry} ({@code <wgIp>:<hostPort>:<port>}). */
    @SuppressWarnings("unchecked")
    private static void publishOnWg(Map<String, Object> root, String exposed, String entry) {
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        ((Map<String, Object>) services.get(exposed)).put("ports", new ArrayList<>(List.of(entry)));
    }

    /**
     * Compose s izvornim portovima na izloženom kontejneru (stanje {@code converting}); objava na wg IP-u
     * ne-edge noda, ako je ima, ostaje iza njih.
     */
    @SuppressWarnings("unchecked")
    static byte[] withPorts(byte[] compose, String exposed, List<String> ports) {
        if (exposed == null || ports.isEmpty()) {
            return compose;
        }
        Map<String, Object> root = readYaml(compose);
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        Map<String, Object> container = (Map<String, Object>) services.get(exposed);
        List<String> all = new ArrayList<>(ports);
        if (container.get("ports") instanceof List<?> existing) {
            existing.stream().map(String::valueOf).filter(e -> !all.contains(e)).forEach(all::add);
        }
        container.put("ports", all);
        return writeYaml(root);
    }

    private static ServiceSpec withAdoption(ServiceSpec s, String domain, ServiceSpec.Expose expose,
            Integer hostPort, ServiceSpec.Adoption.State state, List<String> originalPorts) {
        ServiceSpec.Adoption a = s.adoption();
        return new ServiceSpec(s.name(), s.node(), s.labels(), domain, expose, hostPort, s.backup(), s.admins(),
                new ServiceSpec.Adoption(state, a.sourceDir(), a.project(), a.composeFiles(), originalPorts), s.l4());
    }

    /** {@code <roditelj basePath>/backups/adopt/<svc>/<UTC vrijeme>}. */
    static String backupDir(String basePath, String svc) {
        return backupRoot(basePath, svc) + "/" + STAMP.format(Instant.now());
    }

    /** {@code <roditelj basePath>/backups/adopt/<svc>}: sve sigurnosne kopije usklađivanja servisa. */
    static String backupRoot(String basePath, String svc) {
        Path parent = Path.of(basePath).getParent();
        String root = parent == null || parent.toString().equals("/") ? "" : parent.toString();
        return root + "/backups/adopt/" + svc;
    }

    /** Redovi {@code <ime> <politika>} (ime može početi s {@code /}, kao u {@code docker inspect}). */
    static Map<String, String> parsePolicies(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length == 2 && !parts[0].isEmpty()) {
                out.put(parts[0].startsWith("/") ? parts[0].substring(1) : parts[0], parts[1]);
            }
        }
        return out;
    }

    private static Map<String, Object> readYaml(byte[] yaml) {
        Map<String, Object> m = YAML.readValue(yaml, new TypeReference<LinkedHashMap<String, Object>>() {});
        return m == null ? new LinkedHashMap<>() : m;
    }

    private static byte[] writeYaml(Map<String, Object> root) {
        return YAML.writeValueAsBytes(root);
    }

    private static List<?> list(Object v) {
        if (v == null) return List.of();
        return v instanceof List<?> l ? l : List.of(v);
    }

    private static boolean isTrue(Object v) {
        return v instanceof Boolean b ? b : v != null && "true".equalsIgnoreCase(v.toString());
    }

    private static String trimSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String parent(String path) {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }

    private static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String output(ExecResult r) {
        String err = r.stderr() == null ? "" : r.stderr().strip();
        return err.isEmpty() ? (r.stdout() == null ? "" : r.stdout().strip()) : err;
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
