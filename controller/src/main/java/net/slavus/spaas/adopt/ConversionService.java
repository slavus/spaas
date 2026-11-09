package net.slavus.spaas.adopt;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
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
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeImporter;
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
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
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
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /** Kopiranje i arhiviranje podataka, zaustavljanje i pokretanje projekata. */
    private static final Duration LONG = Duration.ofMinutes(30);
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(ZoneOffset.UTC);
    private static final ObjectMapper YAML = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                    .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                    .enable(YAMLGenerator.Feature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS));

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final ApplyState applyState;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final CaddyApplier caddy;
    private final int domainAttempts;
    private final Duration domainRetryDelay;

    @Inject
    public ConversionService(GitStore git, NodeExecutors executors, JobService jobs, ApplyState applyState,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        // servis možda tek dohvaća certifikat ili se pokreće; domena dobiva do minute
        this(git, executors, jobs, applyState, new JaggedAgeCrypto(),
                () -> AgeKeys.load(Path.of(keysDir, "age.key")), new ServiceDeployer(), new CaddyApplier(), 12,
                Duration.ofSeconds(5));
    }

    public ConversionService(GitStore git, NodeExecutors executors, JobService jobs, ApplyState applyState,
            AgeCrypto crypto, Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy,
            int domainAttempts, Duration domainRetryDelay) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.applyState = applyState;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
        this.caddy = caddy;
        this.domainAttempts = domainAttempts;
        this.domainRetryDelay = domainRetryDelay;
    }

    // ---- plan ----

    /**
     * Plan iz spojenog composea izvornih datoteka ({@code docker compose ... config} na nodeu, samo čita).
     *
     * @param exposeContainer null: kontejner koji je uvoz izabrao (prvi s objavljenim portom)
     * @param exposePort null: prvi ciljni port izloženog kontejnera
     * @throws ValidationException SERVICE_NOT_UNMANAGED, NOT_EDGE_NODE, CADDY_NOT_TAKEN_OVER, SOURCE_DIR_CONFLICT,
     *     COMPOSE_CONFIG_FAILED, EXPOSE_MISSING i kršenja pravila composea
     */
    public ConversionPlan plan(String svc, String domain, String exposeContainer, Integer exposePort) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new jakarta.ws.rs.NotFoundException();
        }
        ClusterConfig c = state.cluster();
        if (!ComposeCmd.isAdopted(spec)) {
            throw violation("SERVICE_NOT_UNMANAGED", "Servis " + svc + " nije preuzet ili je već usklađen");
        }
        if (!c.edgeNode().equals(spec.node())) {
            throw violation("NOT_EDGE_NODE", "Usklađivanje je moguće samo za servise na edge nodeu ("
                    + c.edgeNode() + ")");
        }
        if (c.caddy() == null || !c.caddy().takenOver()) {
            throw violation("CADDY_NOT_TAKEN_OVER", "Caddy na edge nodeu nije preuzet; najprije ga preuzmi");
        }
        NodeConfig node = state.nodes().get(spec.node());
        ServiceSpec.Adoption a = spec.adoption();
        String target = node.basePath() + "/" + svc;
        String source = trimSlash(a.sourceDir());
        if (source.equals(target) || source.startsWith(target + "/")) {
            throw violation("SOURCE_DIR_CONFLICT", "Izvorni direktorij " + a.sourceDir()
                    + " je unutar direktorija upravljanog servisa " + target + "; usklađivanje bi ga prepisalo");
        }
        String dom = domain == null || domain.isBlank() ? null : domain.strip();

        byte[] merged;
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            ExecResult r = ex.exec(ComposeCmd.forAdopted(a) + " config", TIMEOUT);
            if (!r.ok()) {
                throw violation("COMPOSE_CONFIG_FAILED", "docker compose config nije uspio: " + output(r));
            }
            merged = r.stdout().getBytes(StandardCharsets.UTF_8);
        }

        List<String> notes = new ArrayList<>();
        Normalized n = normalize(merged, notes);
        ImportResult imp;
        try {
            imp = ComposeImporter.importCompose(n.compose(), svc);
        } catch (RuntimeException e) {
            throw violation("COMPOSE_INVALID", "Spojeni compose nije moguće uvesti: " + e.getMessage());
        }
        notes.addAll(imp.notes());

        String exposed = exposeContainer == null || exposeContainer.isBlank() ? imp.exposedContainer()
                : exposeContainer.strip();
        Integer port = exposePort != null ? exposePort
                : exposed != null && exposed.equals(imp.exposedContainer()) ? imp.exposedPort() : null;
        if (dom != null && (exposed == null || port == null)) {
            throw violation("EXPOSE_MISSING", "Za domenu treba izloženi kontejner i port");
        }
        ServiceSpec.Expose expose = exposed == null || port == null ? null : new ServiceSpec.Expose(exposed, port);
        String exposedName = expose == null ? null : expose.container();

        Map<String, Object> root = readYaml(imp.compose());
        List<String> moves = volumeMoves(root, n, notes);
        setNetworks(root, exposedName);
        byte[] managed = writeYaml(root);
        List<String> originalPorts = exposedName == null ? List.of()
                : List.copyOf(n.ports().getOrDefault(exposedName, List.of()));
        notes.add("Compose je spojen naredbom docker compose config: vrijednosti varijabli iz .env upisane su u"
                + " compose. Provjeri da u njemu nema tajni.");

        ServiceSpec managedSpec = withAdoption(spec, dom, expose, ServiceSpec.Adoption.State.MANAGED, originalPorts);
        ServiceSpec convertingSpec =
                withAdoption(spec, dom, expose, ServiceSpec.Adoption.State.CONVERTING, originalPorts);
        Map<String, ServiceSpec> services = new TreeMap<>(state.services());
        services.put(svc, managedSpec);
        ChangeChecks.preCheck(svc, managedSpec, state, services,
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(svc)));
        ChangeChecks.validateCompose(managed, managedSpec, state, node);
        ChangeChecks.validateCompose(withPorts(managed, exposedName, originalPorts), convertingSpec, state, node);

        EnvFile env = state.adoptedEnv(svc, crypto, identity.get()).orElse(new EnvFile(List.of()));
        try {
            for (EnvEntry e : imp.env().entries()) {
                env = env.with(e.key(), e.value());
            }
        } catch (EnvFile.InvalidEntryException e) {
            throw ValidationException.envInvalid(e);
        }
        return new ConversionPlan(svc, managed, List.copyOf(moves), originalPorts, dom, List.copyOf(notes), expose,
                env);
    }

    /** Plan i pokretanje posla; greške plana bacaju se odmah. */
    public String start(String svc, String domain, String exposeContainer, Integer exposePort, String user) {
        ConversionPlan p = plan(svc, domain, exposeContainer, exposePort);
        return jobs.start("Usklađivanje servisa " + svc, user, job -> run(p, user, job));
    }

    // ---- izvođenje ----

    public void run(ConversionPlan p, String user, Job job) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ServiceSpec spec = state.services().get(p.service());
        if (spec == null || !ComposeCmd.isAdopted(spec)) {
            throw new IllegalStateException("Servis " + p.service() + " više nije preuzet i neusklađen");
        }
        NodeConfig node = state.nodes().get(spec.node());
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            new Run(p, user, job, ex, node.basePath(), spec, state.cluster().caddyDir()).execute();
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

    private final class Run {
        private final ConversionPlan p;
        private final String user;
        private final Job job;
        private final NodeExecutor ex;
        private final String base;
        private final String svc;
        private final String caddyDir;
        private final ServiceSpec original;
        private final String originalCmd;
        private final List<Move> moves;
        private final ServiceSpec convertingSpec;
        private final ServiceSpec managedSpec;
        private final byte[] convertingCompose;
        private boolean committed;
        private boolean composeExisted;
        private boolean envExisted;
        private byte[] originalAppYml;
        private boolean routeApplied;

        Run(ConversionPlan p, String user, Job job, NodeExecutor ex, String base, ServiceSpec original,
                String caddyDir) {
            this.p = p;
            this.user = user;
            this.job = job;
            this.ex = ex;
            this.base = base;
            this.svc = p.service();
            this.caddyDir = caddyDir;
            this.original = original;
            this.originalCmd = ComposeCmd.forAdopted(original.adoption());
            this.moves = p.volumeMoves().stream().map(Move::parse).toList();
            this.convertingSpec = withAdoption(original, p.domain(), p.expose(),
                    ServiceSpec.Adoption.State.CONVERTING, p.originalPorts());
            this.managedSpec = withAdoption(original, p.domain(), p.expose(), ServiceSpec.Adoption.State.MANAGED,
                    p.originalPorts());
            this.convertingCompose = withPorts(p.newCompose(),
                    p.expose() == null ? null : p.expose().container(), p.originalPorts());
        }

        void execute() {
            p.notes().forEach(note -> job.log("napomena: " + note));
            if (!backup()) {
                return; // ništa još nije promijenjeno
            }
            boolean ok = stopOriginal()
                    && copyData()
                    && commitConverting()
                    && deploy("Pokretanje servisa s izvornim portovima", convertingCompose, convertingSpec)
                    && applyRoute()
                    && checkDomain("Provjera domene")
                    && deploy("Uklanjanje objavljenih portova", p.newCompose(), managedSpec)
                    && validateCaddy()
                    && checkDomain("Ponovna provjera domene")
                    && commitManaged();
            if (!ok) {
                rollback();
            }
        }

        // 1.
        private boolean backup() {
            JobStep s = job.step("Sigurnosna kopija podataka");
            return attempt(s, () -> {
                String dir = backupDir(base, svc);
                must(s, "mkdir -p " + quote(dir), TIMEOUT);
                StringBuilder manifest = new StringBuilder();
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

        // 2.
        private boolean stopOriginal() {
            JobStep s = job.step("Zaustavljanje izvornog projekta");
            return attempt(s, () -> {
                must(s, originalCmd + " stop", LONG);
                s.ok(original.adoption().project());
            });
        }

        // 3.
        private boolean copyData() {
            JobStep s = job.step("Kopiranje podataka");
            return attempt(s, () -> {
                for (Move m : moves) {
                    String to = base + "/" + svc + "/_data/" + m.destDir();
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
                    composeExisted = git.read(RepoPaths.composeYml(svc)).isPresent();
                    envExisted = git.read(RepoPaths.envAge(svc)).isPresent();
                    Map<String, byte[]> writes = new LinkedHashMap<>();
                    writes.put(RepoPaths.appYml(svc), RepoYaml.write(convertingSpec));
                    writes.put(RepoPaths.composeYml(svc), convertingCompose);
                    writes.put(RepoPaths.envAge(svc), crypto.encrypt(p.env().serialize(), Recipients.read(git)));
                    String c = CommitPush.run(git, git.head(), writes, Set.of(), svc + ": usklađivanje u tijeku",
                            user);
                    committed = true;
                    return c;
                });
                s.ok(commit);
            });
        }

        // 5. i 8.
        private boolean deploy(String name, byte[] compose, ServiceSpec spec) {
            JobStep s = job.step(name);
            return attempt(s, () -> {
                DeployResult r = deployer.deploy(ex, base, spec, compose, RepoYaml.write(spec), p.env());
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
            if (p.domain() == null) {
                s.ok("servis nema domenu");
                return true;
            }
            routeApplied = true;
            return attempt(s, () -> {
                Rendered r = RepoLock.run(() -> render(ClusterState.load(git), managedSpec, p.newCompose()));
                applyCaddy(s, r);
                s.ok(p.domain());
            });
        }

        // 7.
        private boolean checkDomain(String name) {
            JobStep s = job.step(name);
            if (p.domain() == null) {
                s.ok("servis nema domenu");
                return true;
            }
            return attempt(s, () -> {
                String code = DomainProbe.probe(ex, p.domain(), 443, domainAttempts, domainRetryDelay);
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
                must(s, "docker compose -f " + quote(base + "/" + caddyDir + "/compose.yml")
                        + " exec -T caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile", TIMEOUT);
                s.ok("valjan");
            });
        }

        // 9.
        private boolean commitManaged() {
            JobStep s = job.step("Commit: servis usklađen");
            return attempt(s, () -> {
                String commit = RepoLock.run(() -> {
                    git.fetchAndFastForward();
                    ClusterState fresh = ClusterState.load(git);
                    ServiceSpec cur = fresh.services().get(svc);
                    if (cur == null || cur.adoption() == null
                            || cur.adoption().state() != ServiceSpec.Adoption.State.CONVERTING) {
                        throw new IllegalStateException("Servis " + svc + " se u međuvremenu promijenio u repou");
                    }
                    Rendered r = render(fresh, managedSpec, p.newCompose());
                    Map<String, byte[]> writes = new LinkedHashMap<>();
                    writes.put(RepoPaths.appYml(svc), RepoYaml.write(managedSpec));
                    writes.put(RepoPaths.composeYml(svc), p.newCompose());
                    writes.put(RepoPaths.caddyfile(), r.caddyfile());
                    return CommitPush.run(git, git.head(), writes, Set.of(), svc + ": usklađen", user);
                });
                s.ok(commit);
            });
        }

        private void rollback() {
            JobStep s = job.step("Povratak");
            List<String> errors = new ArrayList<>();
            run("docker compose -p " + quote(svc) + " down", errors);
            boolean started = run(originalCmd + " up -d", errors);
            Rendered withoutRoute = null;
            try {
                withoutRoute = RepoLock.run(() -> {
                    if (committed) {
                        try {
                            revertCommit();
                        } catch (RuntimeException e) {
                            errors.add("git: " + message(e));
                        }
                    }
                    return render(ClusterState.load(git), original, null);
                });
            } catch (RuntimeException e) {
                errors.add("Caddyfile: " + message(e));
            }
            if (routeApplied && withoutRoute != null) {
                try {
                    DeployResult r = caddy.apply(ex, base, caddyDir, withoutRoute.caddyfile(), withoutRoute.conf());
                    job.log(r.log());
                    if (r.ok()) {
                        applyState.replaceDomainOwners(ChangeChecks.routeOwners(withoutRoute.routable()));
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
                s.ok("izvorni projekt " + original.adoption().project() + " ponovno radi; podaci su netaknuti");
            } else {
                s.fail(String.join("; ", errors));
            }
        }

        /** Commit koji vraća {@code app.yml} na {@code unmanaged}; zovi unutar {@link RepoLock}. */
        private void revertCommit() {
            git.fetchAndFastForward();
            Rendered r = render(ClusterState.load(git), original, null);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.appYml(svc), originalAppYml);
            writes.put(RepoPaths.caddyfile(), r.caddyfile());
            Set<String> deletes = new HashSet<>();
            if (!composeExisted) deletes.add(RepoPaths.composeYml(svc));
            if (!envExisted) deletes.add(RepoPaths.envAge(svc));
            CommitPush.run(git, git.head(), writes, deletes, svc + ": usklađivanje vraćeno", user);
        }

        // ---- pomoćne ----

        private void applyCaddy(JobStep s, Rendered r) {
            DeployResult d = caddy.apply(ex, base, caddyDir, r.caddyfile(), r.conf());
            job.log(d.log());
            if (!d.ok()) {
                s.fail(d.error());
                throw new StepFailed();
            }
            applyState.replaceDomainOwners(ChangeChecks.routeOwners(r.routable()));
        }

        private boolean attempt(JobStep s, Runnable body) {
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

        private void must(JobStep s, String cmd, Duration timeout) {
            ExecResult r = exec(cmd, timeout);
            if (!r.ok()) {
                s.fail(cmd + ": " + output(r));
                throw new StepFailed();
            }
        }

        private boolean run(String cmd, List<String> errors) {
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

        private ExecResult exec(String cmd, Duration timeout) {
            job.log("$ " + cmd);
            ExecResult r = ex.exec(cmd, timeout);
            String out = (r.stdout() + r.stderr()).strip();
            if (!out.isEmpty()) {
                job.log(out);
            }
            return r;
        }
    }

    /** Caddyfile s rutama i servisi koji su u njemu (za vlasnike domena). */
    private record Rendered(byte[] caddyfile, List<ServiceSpec> routable, Map<String, byte[]> conf) {}

    /**
     * Caddyfile za stanje u kojem servis ima {@code spec}; {@code compose} je compose s kojim se servis provjerava
     * (null: iz repoa). Zovi unutar {@link RepoLock}.
     */
    private Rendered render(ClusterState state, ServiceSpec spec, byte[] compose) {
        Map<String, ServiceSpec> services = new TreeMap<>(state.services());
        services.put(spec.name(), spec);
        List<ServiceSpec> routable = ChangeChecks.renderable(state, services,
                name -> name.equals(spec.name()) && compose != null ? compose : state.compose(name),
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(spec.name())), new HashMap<>());
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), routable, state.nodes(),
                git.read(RepoPaths.caddyfile()).orElse(null));
        return new Rendered(caddyfile, routable, state.caddyConfFiles());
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
        Map<String, Object> root = readYaml(merged);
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
     * Premještanja podataka: kratki zapisi predani uvozu uspoređuju se s onima koje je uvoz prepisao (isti
     * redoslijed). Isti izvor u više kontejnera dijeli jedan direktorij, kao i prije.
     */
    @SuppressWarnings("unchecked")
    private static List<String> volumeMoves(Map<String, Object> root, Normalized n, List<String> notes) {
        List<String> moves = new ArrayList<>();
        Map<String, String> dirBySource = new HashMap<>();
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        for (var e : services.entrySet()) {
            String c = e.getKey();
            Map<String, Object> svc = (Map<String, Object>) e.getValue();
            List<String> before = n.volumes().getOrDefault(c, List.of());
            List<String> src = n.sources().getOrDefault(c, List.of());
            List<String> after = new ArrayList<>(list(svc.get("volumes")).stream().map(String::valueOf).toList());
            boolean changed = false;
            for (int i = 0; i < before.size() && i < after.size(); i++) {
                String converted = after.get(i);
                if (converted.equals(before.get(i)) || src.get(i) == null || !converted.startsWith(DATA_PREFIX)) {
                    continue;
                }
                String dest = converted.substring(DATA_PREFIX.length(), converted.indexOf(':'));
                if (!dest.contains("/")) {
                    String shared = dirBySource.putIfAbsent(src.get(i), dest);
                    if (shared != null) {
                        after.set(i, DATA_PREFIX + shared + converted.substring(converted.indexOf(':')));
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

    /** Samo izloženi kontejner je na mreži {@code edge}; ostali samo na {@code internal}. */
    @SuppressWarnings("unchecked")
    private static void setNetworks(Map<String, Object> root, String exposed) {
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        services.forEach((c, v) -> ((Map<String, Object>) v).put("networks",
                c.equals(exposed) ? List.of("internal", "edge") : List.of("internal")));
        Map<String, Object> nets = new LinkedHashMap<>();
        nets.put("internal", new LinkedHashMap<>());
        if (exposed != null) {
            nets.put("edge", new LinkedHashMap<>(Map.of("external", true)));
        }
        root.put("networks", nets);
    }

    /** Compose s izvornim portovima na izloženom kontejneru (stanje {@code converting}). */
    @SuppressWarnings("unchecked")
    static byte[] withPorts(byte[] compose, String exposed, List<String> ports) {
        if (exposed == null || ports.isEmpty()) {
            return compose;
        }
        Map<String, Object> root = readYaml(compose);
        Map<String, Object> services = (Map<String, Object>) root.get("services");
        ((Map<String, Object>) services.get(exposed)).put("ports", new ArrayList<>(ports));
        return writeYaml(root);
    }

    private static ServiceSpec withAdoption(ServiceSpec s, String domain, ServiceSpec.Expose expose,
            ServiceSpec.Adoption.State state, List<String> originalPorts) {
        ServiceSpec.Adoption a = s.adoption();
        return new ServiceSpec(s.name(), s.node(), s.labels(), domain, expose, null, s.backup(), s.admins(),
                new ServiceSpec.Adoption(state, a.sourceDir(), a.project(), a.composeFiles(), originalPorts));
    }

    /** {@code <roditelj basePath>/backups/adopt/<svc>/<UTC vrijeme>}. */
    static String backupDir(String basePath, String svc) {
        Path parent = Path.of(basePath).getParent();
        String root = parent == null || parent.toString().equals("/") ? "" : parent.toString();
        return root + "/backups/adopt/" + svc + "/" + STAMP.format(Instant.now());
    }

    private static Map<String, Object> readYaml(byte[] yaml) {
        try {
            Map<String, Object> m = YAML.readValue(yaml, new TypeReference<LinkedHashMap<String, Object>>() {});
            return m == null ? new LinkedHashMap<>() : m;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] writeYaml(Map<String, Object> root) {
        try {
            return YAML.writeValueAsBytes(root);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
