package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupPlanner;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.DeletedServices;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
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
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.TextDiff;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.templates.Template;
import net.slavus.spaas.templates.TemplateRenderer;
import net.slavus.spaas.templates.TemplateStore;
import org.jboss.logging.Logger;

/**
 * Čarobnjak novog servisa (spec 7 i 17): pregled bez commita i stvaranje iz predloška ili vlastitog composea. Spremanje
 * ide kroz {@link ChangeService} (commit, push, primjena: {@code _data} s vlasnikom iz {@code spaas.owner}, pull, baze
 * pa ostali, health check, Caddy reload); nakon primjene slijede provjera HTTPS-a s edgea, naredbe predloška
 * ({@code postInstall}) i prvi backup kao posao.
 *
 * <p>Tajne predloška generira kontroler pri stvaranju; pregled ih ne vraća. Lozinke koje predložak navodi u
 * {@code credentials} vraćaju se u odgovoru na stvaranje i još jednom kroz {@link InitialCredentials}; poslije su samo
 * u {@code .env.age}.
 */
@ApplicationScoped
public class ServiceCreation {

    /**
     * {@code template} (id predloška) ili {@code compose} (pregledani compose iz uvoza, uz {@code env}); {@code expose}
     * null znači bez rute i bez domene (kvačica „Izloži“). Za predložak se izloženi kontejner uzima iz predloška.
     * {@code allowDraft}: izričito „koristi nacrt“ za predložak iz kataloga u statusu draft.
     */
    public record Request(String template, String compose, List<EnvEntry> env, String name, String node,
            String domain, ServiceSpec.Expose expose, boolean allowDraft, String message, boolean apply,
            String expectedHead, String team) {

        /** Bez tima. */
        public Request(String template, String compose, List<EnvEntry> env, String name, String node, String domain,
                ServiceSpec.Expose expose, boolean allowDraft, String message, boolean apply, String expectedHead) {
            this(template, compose, env, name, node, domain, expose, allowDraft, message, apply, expectedHead, null);
        }
    }

    /** Oznaka tima ({@code labels.tim}); po njoj opseg {@code label:tim=<v>} obuhvaća servis. */
    public static final String TEAM_LABEL = "tim";

    /**
     * Oznake novog servisa: {@code tim} iz zahtjeva (prazno ili null: bez tima; predlošci ne postavljaju oznake). Po
     * njima se provjerava pravo {@code svc.create} prije stvaranja.
     */
    public static Map<String, String> labels(Request r) {
        if (r == null || r.team() == null || r.team().isBlank()) {
            return Map.of();
        }
        String team = r.team().strip();
        if (!net.slavus.spaas.rbac.Scope.LABEL_VALUE.matcher(team).matches()) {
            throw new IllegalArgumentException("Neispravan tim: " + team + " (slova, brojke, . _ -, najviše 64)");
        }
        return Map.of(TEAM_LABEL, team);
    }

    private static Map<String, String> labelsOrNull(Request r) {
        Map<String, String> l = labels(r);
        return l.isEmpty() ? null : l;
    }

    /** Ključ budućeg {@code .env}, bez vrijednosti. */
    public record EnvKey(String key, boolean secret) {}

    /** {@code blocking}: stvaranje će biti odbijeno dok se uzrok ne ukloni. */
    public record Warning(String code, String message, boolean blocking) {}

    /** Pregled: ništa nije zapisano ni commitano. {@code caddyDiff} je prazan kad se Caddyfile ne mijenja. */
    public record Preview(String compose, List<EnvKey> envKeys, String caddyDiff, List<String> backupSteps,
            List<String> installSteps, List<Warning> warnings) {}

    /** Korak nakon primjene (HTTPS, postInstall, prvi backup) koji nije izveden, s razlogom. */
    public record Step(String name, boolean ok, String detail) {}

    /**
     * Ishod stvaranja, odmah nakon commita i primjene. {@code credentials} su generirane lozinke administratora
     * (prikazuju se jednom; još jednom ih daje {@link InitialCredentials}). {@code jobId} je posao nakon instalacije
     * (HTTPS, postInstall, prvi backup) koji čarobnjak prati; null kad servis nije primijenjen, a tada
     * {@code steps} kažu zašto koraci nisu izvedeni.
     */
    public record Created(String commit, boolean applied, String applyError, List<Violation> warnings,
            List<EnvEntry> credentials, String notes, boolean firstRunWarning, String domain, List<Step> steps,
            String jobId) {}

    /** Prvi backup unutar posla nakon instalacije: (posao, servis); baca kad backup nije uspio. */
    @FunctionalInterface
    public interface FirstBackup {
        void run(Job job, String svc);
    }

    /** RAM noda u MB (null kad nije poznat). */
    public record NodeMemory(Long totalMb, Long availableMb) {}

    /** Servis spreman za pregled ili commit. */
    private record Prepared(ServiceSpec spec, byte[] compose, EnvFile env, Template template, String domain) {}

    static final String AUDIT_POST_INSTALL = "naredbe nakon instalacije";
    private static final Logger LOG = Logger.getLogger(ServiceCreation.class);
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(10);

    private final GitStore git;
    private final ChangeService changes;
    private final TemplateStore templates;
    private final NodeExecutors executors;
    private final ApplyState applyState;
    private final ServiceDeployer deployer;
    private final Audit audit;
    private final Function<String, NodeMemory> memory;
    private final Predicate<String> deleted;
    private final JobService jobs;
    private final FirstBackup firstBackup;
    private final InitialCredentials initialCredentials;
    private final int httpsAttempts;
    private final Duration httpsDelay;
    private final ServiceSettings settings;
    private final PostInstallPending pending;
    /** Servisi kojima posao upravo izvodi postInstall (stvaranje ili ponovno pokretanje). */
    private final Set<String> running = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Inject
    public ServiceCreation(GitStore git, ChangeService changes, TemplateStore templates, NodeExecutors executors,
            ApplyState applyState, Audit audit, NodeService nodes, DeletedServices deletedServices,
            BackupStatusService backups, JobService jobs, InitialCredentials initialCredentials,
            ServiceSettings settings, PostInstallPending pending) {
        this(git, changes, templates, executors, applyState, new ServiceDeployer(), audit, n -> {
            NodeService.Memory m = nodes.cachedMemory(n);
            return new NodeMemory(m.totalMb(), m.availableMb());
        }, svc -> deletedServices.get(svc).isPresent(), jobs, backups::runInJob, initialCredentials, 5,
                Duration.ofSeconds(3), settings, pending);
    }

    /**
     * {@code firstBackup}: prvi backup unutar posla nakon instalacije; {@code httpsAttempts} i {@code httpsDelay}:
     * provjera HTTPS-a s edgea ({@code curl -sk --resolve}).
     */
    public ServiceCreation(GitStore git, ChangeService changes, TemplateStore templates, NodeExecutors executors,
            ApplyState applyState, ServiceDeployer deployer, Audit audit, Function<String, NodeMemory> memory,
            Predicate<String> deleted, JobService jobs, FirstBackup firstBackup,
            InitialCredentials initialCredentials, int httpsAttempts, Duration httpsDelay, ServiceSettings settings,
            PostInstallPending pending) {
        this.git = git;
        this.changes = changes;
        this.templates = templates;
        this.executors = executors;
        this.applyState = applyState;
        this.deployer = deployer;
        this.audit = audit;
        this.memory = memory;
        this.deleted = deleted;
        this.jobs = jobs;
        this.firstBackup = firstBackup;
        this.initialCredentials = initialCredentials;
        this.httpsAttempts = httpsAttempts;
        this.httpsDelay = httpsDelay;
        this.settings = settings;
        this.pending = pending;
    }

    /**
     * Compose za izabrani node, ključevi {@code .env}, diff Caddyfilea, koraci backupa i instalacije i upozorenja.
     * Predložak se iscrtava s privremenim tajnama koje se odmah odbacuju.
     *
     * @throws IllegalArgumentException neispravno ime, domena ili predložak koji se ne može iscrtati
     */
    public Preview preview(Request r) {
        ClusterState state = ClusterState.load(git);
        Prepared p = prepare(r, state);
        String svc = p.spec().name();
        List<Warning> warnings = new ArrayList<>();
        NodeConfig node = p.spec().node() == null ? null : state.nodes().get(p.spec().node());

        ChangeService.Placed placed = node == null ? new ChangeService.Placed(p.spec(), p.compose())
                : ChangeService.placeOnNode(p.spec(), p.compose(), null, state, node, false);
        ServiceSpec spec = placed.spec();
        byte[] compose = placed.compose();

        if (state.services().containsKey(svc)) {
            warnings.add(new Warning("SERVICE_EXISTS", "Servis " + svc + " već postoji. Odaberi drugo ime.", true));
        }
        Map<String, ServiceSpec> services = new HashMap<>(state.services());
        services.put(svc, spec);
        ChangeChecks.DomainOwnership ownership =
                new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(svc));
        try {
            NodeConfig checked = ChangeChecks.preCheck(svc, spec, state, services, ownership);
            ChangeChecks.validateCompose(compose, spec, state, checked);
        } catch (ValidationException e) {
            e.violations().forEach(v -> warnings.add(new Warning(v.code(), v.message(), true)));
        }
        net.slavus.spaas.compose.Violation inManual = ChangeChecks.domainTaken(state.cluster(), spec, null,
                git.read(RepoPaths.caddyfile(state.cluster())).orElse(null));
        if (inManual != null) warnings.add(new Warning(inManual.code(), inManual.message(), true));
        Violation waiting = ChangeChecks.waitingDomain(svc, p.domain(), state, applyState.waitingDomains());
        if (waiting != null) warnings.add(new Warning(waiting.code(), waiting.message(), true));
        ComposeValidator.warnings(spec, state.cluster())
                .forEach(v -> warnings.add(new Warning(v.code(), v.message(), false)));
        if (p.template() != null && templates.isDraft(p.template().id())) {
            warnings.add(new Warning("TEMPLATE_DRAFT", "Predložak " + p.template().id() + " je nacrt iz kataloga"
                    + " (u pripremi); stvaranje traži izričito „koristi nacrt“.", !r.allowDraft()));
        }
        if (p.template() != null && p.template().firstRunWarning() && p.domain() != null) {
            warnings.add(new Warning("FIRST_RUN_INSTALLER", "Nakon instalacije odmah otvori https://" + p.domain()
                    + " i dovrši instalaciju: do tada je instalator javan.", false));
        }
        if (node != null) {
            placementWarnings(node, p, compose, warnings);
            previousService(svc, node, warnings);
            String data = leftoverData(svc, node, state);
            if (data != null) warnings.add(new Warning(DATA_NOT_EMPTY, dataMessage(svc, data), true));
        }

        // s postInstallom commit ide bez rute (create): diff, compose i koraci pokazuju to, a ne odmah javnu rutu
        boolean hold = holdsRoute(p, state);
        ServiceSpec shownSpec = spec;
        byte[] shownCompose = compose;
        if (hold) {
            ServiceSpec hs = heldSpec(p.spec());
            ChangeService.Placed hp = node == null ? new ChangeService.Placed(hs, noEdge(p.compose()))
                    : ChangeService.placeOnNode(hs, noEdge(p.compose()), null, state, node, false);
            shownSpec = hp.spec();
            shownCompose = hp.compose();
            services.put(svc, shownSpec);
            warnings.add(new Warning("ROUTE_AFTER_POST_INSTALL", "Ruta https://" + p.domain() + " se uključuje tek"
                    + " kad naredbe nakon instalacije (postInstall) uspiju; do tada servis nije izložen.", false));
        }
        final byte[] diffCompose = shownCompose;
        String caddyDiff = "";
        List<String> backupSteps = List.of();
        List<String> installSteps = List.of();
        if (node != null) {
            byte[] existing = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
            List<ServiceSpec> routable = ChangeChecks.renderable(state, services,
                    name -> name.equals(svc) ? diffCompose : state.compose(name), ownership, new HashMap<>(),
                    existing);
            var routes = ChangeChecks.renderableRoutes(state, routable, existing, applyState.domainOwners(),
                    new HashMap<>());
            // diff prema Caddyfileu iz gita (to je ono što commit mijenja); bez njega prema rutama bez novog servisa
            byte[] before = existing != null ? existing : CaddyfileRenderer.render(state.cluster(),
                    routable.stream().filter(s -> !s.name().equals(svc)).toList(), routes, state.nodes(), null, state::compose);
            byte[] after = CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(), existing,
                    name -> name.equals(svc) ? diffCompose : state.compose(name));
            caddyDiff = TextDiff.unified(before, after);
            try {
                ClusterConfig.BackupTarget target = state.cluster().backup();
                backupSteps = BackupPlanner.plan(shownSpec, ComposeFile.parse(shownCompose), state.cluster(), node,
                        git.head(),
                        target == null ? null : target.url()).steps().stream()
                        .map(s -> s.kind() + ": " + s.description()).toList();
            } catch (RuntimeException e) {
                warnings.add(new Warning("BACKUP_PLAN", "Plan backupa nije dostupan: " + e.getMessage(), false));
            }
            try {
                installSteps = installSteps(shownSpec, shownCompose, p, state, node, hold);
            } catch (RuntimeException e) {
                warnings.add(new Warning("COMPOSE_INVALID", "Koraci instalacije nisu dostupni: " + e.getMessage(),
                        true));
            }
        }
        List<EnvKey> envKeys = p.env().entries().stream().map(e -> new EnvKey(e.key(), e.secret())).toList();
        return new Preview(new String(shownCompose, StandardCharsets.UTF_8), envKeys, caddyDiff, backupSteps,
                installSteps, warnings);
    }

    /**
     * Stvara servis ({@code create}: odbija postojeće ime) i vraća se odmah nakon commita i primjene, s lozinkama.
     * HTTPS s edgea, {@code postInstall} i prvi backup idu u jedan posao ({@link Created#jobId()}); njihov neuspjeh ne
     * poništava commit i vidi se u koracima posla. Lozinke se još jednom mogu preuzeti kroz
     * {@link InitialCredentials}.
     *
     * @throws ValidationException TEMPLATE_DRAFT bez {@code allowDraft}, ili kršenja pravila iz {@link ChangeService}
     */
    public Created create(Request r, String author) {
        ClusterState state = ClusterState.load(git);
        Prepared p = prepare(r, state);
        if (p.template() != null && templates.isDraft(p.template().id()) && !r.allowDraft()) {
            throw new ValidationException(List.of(new Violation("TEMPLATE_DRAFT", null, "Predložak "
                    + p.template().id() + " je nacrt iz kataloga; potvrdi „koristi nacrt“ za stvaranje servisa.")));
        }
        String svc = p.spec().name();
        NodeConfig target = p.spec().node() == null ? null : state.nodes().get(p.spec().node());
        String data = target == null ? null : leftoverData(svc, target, state);
        if (data != null) {
            throw new ValidationException(List.of(new Violation(DATA_NOT_EMPTY, null, dataMessage(svc, data))));
        }
        // prije commita: greška u predlošku ne smije doći nakon što su tajne već commitane
        List<ServiceDeployer.ExecStep> post = p.template() == null ? List.of()
                : TemplateRenderer.postInstallSteps(p.template(), svc, p.domain(), state.cluster().baseDomain());
        String message = r.message() == null || r.message().isBlank() ? svc + ": novi servis" : r.message();
        // s postInstallom ruta ulazi u git tek nakon njegova uspjeha: zadana prijava aplikacije nikad nije javna
        boolean hold = p.domain() != null && p.spec().expose() != null && !post.isEmpty();
        ServiceSpec s0 = p.spec();
        ServiceSpec spec = hold ? heldSpec(s0) : s0;
        byte[] compose = hold ? noEdge(p.compose()) : p.compose();
        // red čekanja prije commita: bez njega bi servis ostao tiho neizložen, bez pažnje i ponovnog pokretanja;
        // greška zapisa odbija stvaranje (ništa nije commitano). Bez zadržavanja briše se stari red istog imena.
        if (hold) {
            requireHeldDomainFree(svc, s0, p.domain(), state);
            pending.put(svc, p.template().id(), p.domain(), s0.expose());
        } else {
            pending.remove(svc);
        }
        // commit sa zadržanom rutom nema domenu, pa je ChangeService ne provjerava: to radi requireHeldDomainFree
        ChangeResult cr;
        try {
            cr = changes.save(new ChangeRequest(svc, compose, spec, p.env().entries(), message,
                    r.apply(), r.expectedHead(), author, true));
        } catch (RuntimeException e) {
            if (hold) {
                try {
                    pending.remove(svc);
                } catch (RuntimeException ignored) {
                    // red bez servisa se zanemaruje (ChangeChecks.waitingDomain, rerunPostInstall)
                }
            }
            throw e;
        }

        Template t = p.template();
        List<EnvEntry> credentials = credentials(t, p.env());
        // prije bilo kakvog daljnjeg rada: izgubljen odgovor ne smije značiti izgubljenu lozinku
        initialCredentials.put(svc, author, credentials);

        List<Step> steps = new ArrayList<>();
        String jobId = null;
        if (!cr.applied()) {
            String why = r.apply() ? "primjena nije uspjela" : "servis nije primijenjen (samo commit)";
            if (p.domain() != null) steps.add(new Step("HTTPS", false, hold
                    ? "ruta nije uključena: čeka uspješan postInstall (" + why + ")" : "nije provjeren: " + why));
            if (!post.isEmpty()) steps.add(new Step("postInstall", false, "nije izveden: " + why));
            steps.add(new Step("prvi backup", false, "nije pokrenut: " + why));
            if (hold) {
                recordFailure(svc, "servis nije primijenjen; najprije ga primijeni, pa ponovno pokreni postInstall");
            }
        } else {
            if (hold) running.add(svc);
            try {
                jobId = jobs.start("Dovršetak instalacije " + svc, author, svc, job -> {
                    try {
                        afterInstall(job, state, p, post, hold, author);
                    } finally {
                        if (hold) running.remove(svc);
                    }
                });
            } catch (RuntimeException e) {
                if (hold) running.remove(svc);
                throw e;
            }
        }
        return new Created(cr.commit(), cr.applied(), cr.applyError(), cr.warnings(), credentials,
                t == null ? null : t.notes(), t != null && t.firstRunWarning(), p.domain(), steps, jobId);
    }

    /**
     * Posao nakon instalacije. Bez zadržane rute: HTTPS, postInstall, prvi backup (neuspio korak ne preskače
     * sljedeće). Sa zadržanom rutom ({@code hold}): postInstall, pa tek nakon uspjeha ruta (domena u {@code app.yml}
     * kroz {@link ServiceSettings}) i HTTPS; neuspio postInstall ostavlja rutu isključenu i posao neuspjelim. Prvi
     * backup ide uvijek (podaci su već na nodeu).
     */
    private void afterInstall(Job job, ClusterState state, Prepared p, List<ServiceDeployer.ExecStep> post,
            boolean hold, String author) {
        String svc = p.spec().name();
        if (hold) {
            postInstallThenRoute(job, state, svc, p.spec().node(), p.env(), post, p.domain(), p.spec().expose(),
                    author);
        } else {
            if (p.domain() != null) {
                JobStep s = job.step("HTTPS");
                Step r = https(state, p.domain());
                if (r.ok()) s.ok(r.detail()); else s.fail(r.detail());
            }
            if (!post.isEmpty()) {
                JobStep s = job.step("postInstall");
                Step r = postInstall(state, svc, p.spec().node(), p.env(), post, author);
                if (r.ok()) s.ok(r.detail()); else s.fail(r.detail());
            }
        }
        // greška backupa završava posao kao neuspio (JobService), s porukom u logu posla
        firstBackup.run(job, svc);
    }

    /** postInstall; uspjeh uključuje rutu i provjerava HTTPS, neuspjeh je ostavlja isključenom (pažnja ostaje). */
    private void postInstallThenRoute(Job job, ClusterState state, String svc, String node, EnvFile env,
            List<ServiceDeployer.ExecStep> post, String domain, ServiceSpec.Expose expose, String author) {
        JobStep s = job.step("postInstall");
        Step r = postInstall(state, svc, node, env, post, author);
        if (!r.ok()) {
            s.fail(r.detail() + "; ruta nije uključena: servis nije izložen na " + domain
                    + " dok postInstall ne uspije (ponovno pokretanje u pažnji servisa)");
            recordFailure(svc, r.detail());
            return;
        }
        s.ok(r.detail());
        JobStep route = job.step("Ruta");
        try {
            // trenutni HEAD kao očekivani: posao namjerno ne traži konflikt s izmjenama nakon stvaranja; ChangeService
            // pod RepoLockom ipak ponovno provjerava pravila (npr. DOMAIN_DUPLICATE) na tom stanju
            ChangeResult cr = settings.save(svc, new ServiceSettings.Request(domain, expose, null, git.head()),
                    author);
            if (!cr.applied()) {
                throw new IllegalStateException("primjena nije uspjela: " + cr.applyError());
            }
            route.ok(domain);
        } catch (RuntimeException e) {
            route.fail("ruta nije uključena: " + e.getMessage());
            recordFailure(svc, "uključivanje rute: " + e.getMessage());
            return;
        }
        try {
            pending.remove(svc);
        } catch (RuntimeException e) {
            LOG.errorf("Ruta %s je uključena, ali zapis čekanja nije obrisan: %s", svc, e.getMessage());
        }
        JobStep h = job.step("HTTPS");
        Step hr = https(ClusterState.load(git), domain);
        if (hr.ok()) h.ok(hr.detail()); else h.fail(hr.detail());
    }

    private void recordFailure(String svc, String detail) {
        try {
            pending.failed(svc, detail);
        } catch (RuntimeException e) {
            LOG.errorf("Greška postInstalla za %s nije zapisana: %s", svc, e.getMessage());
        }
    }

    /**
     * Ponovni postInstall servisa čija ruta čeka ({@link PostInstallPending}); uspjeh uključuje rutu. Vraća id posla.
     *
     * @throws ValidationException POST_INSTALL_NOT_PENDING kad nijedna ruta servisa ne čeka postInstall
     */
    public String rerunPostInstall(String svc, String author) {
        ServiceName.validate(svc);
        PostInstallPending.Entry e = pending.get(svc).orElseThrow(() -> new ValidationException(List.of(
                new Violation("POST_INSTALL_NOT_PENDING", null, "Servis " + svc + " nema rutu koja čeka postInstall"))));
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (spec.domain() != null) {
            // domena je u međuvremenu postavljena (Postavke): ponovni postInstall je ne smije prepisati
            pending.remove(svc);
            throw new ValidationException(List.of(new Violation("POST_INSTALL_NOT_PENDING", null, "Servis " + svc
                    + " već ima domenu " + spec.domain() + "; ruta više ne čeka postInstall")));
        }
        Template t;
        try {
            t = templates.get(e.template());
        } catch (RuntimeException ex) {
            throw new ValidationException(List.of(new Violation("POST_INSTALL_TEMPLATE_GONE", null, "Predložak "
                    + e.template() + " više nije u katalogu, pa se postInstall ne može ponovno pokrenuti; vrati"
                    + " predložak ili pokreni naredbe ručno i postavi domenu u Postavkama")));
        }
        List<ServiceDeployer.ExecStep> post = TemplateRenderer.postInstallSteps(t, svc, e.domain(),
                state.cluster().baseDomain());
        EnvFile env = changes.currentEnv(svc);
        // postInstall često nije idempotentan (npr. stvaranje admina): jedan posao po servisu
        if (!running.add(svc)) {
            throw new ValidationException(List.of(new Violation("POST_INSTALL_RUNNING", null,
                    "postInstall servisa " + svc + " već radi; pričekaj kraj posla")));
        }
        try {
            return jobs.start("Ponovni postInstall " + svc, author, svc, job -> {
                try {
                    postInstallThenRoute(job, state, svc, spec.node(), env, post, e.domain(), e.expose(), author);
                } finally {
                    running.remove(svc);
                }
            });
        } catch (RuntimeException ex) {
            running.remove(svc);
            throw ex;
        }
    }

    /** Ruta se zadržava do uspješnog postInstalla: izloženi predložak s naredbama nakon instalacije. */
    private static boolean holdsRoute(Prepared p, ClusterState state) {
        if (p.domain() == null || p.spec().expose() == null || p.template() == null) {
            return false;
        }
        try {
            return !TemplateRenderer.postInstallSteps(p.template(), p.spec().name(), p.domain(),
                    state.cluster().baseDomain()).isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Zadržana ruta: commit nema domenu, pa se domena provjerava ovdje, prije zapisa reda i commita: ne smije je
     * čekati drugi servis ni držati drugi servis u gitu (pravila kao u {@link ChangeChecks#preCheck}).
     *
     * @throws ValidationException DOMAIN_DUPLICATE (i ostala kršenja domene)
     */
    private void requireHeldDomainFree(String svc, ServiceSpec unheld, String domain, ClusterState state) {
        List<Violation> v = new ArrayList<>();
        Violation w = ChangeChecks.waitingDomain(svc, domain, state, applyState.waitingDomains());
        if (w != null) v.add(w);
        Map<String, ServiceSpec> services = new HashMap<>(state.services());
        services.put(svc, unheld);
        try {
            ChangeChecks.preCheck(svc, unheld, state, services,
                    new ChangeChecks.DomainOwnership(applyState.domainOwners(), Set.of(svc)));
        } catch (ValidationException e) {
            // ostala pravila provjerava ChangeService na specu koji se stvarno commita
            e.violations().stream().filter(x -> x.code().startsWith("DOMAIN")).forEach(v::add);
        }
        if (!v.isEmpty()) {
            throw new ValidationException(v);
        }
    }

    /** Spec bez domene i izlaganja (commit prije postInstalla). */
    private static ServiceSpec heldSpec(ServiceSpec s) {
        return new ServiceSpec(s.name(), s.node(), s.labels(), null, null, s.hostPort(), s.backup(), s.admins());
    }

    /** Iscrtava predložak (svježe tajne) ili uzima pregledani compose; domena samo za izloženi servis. */
    private Prepared prepare(Request r, ClusterState state) {
        if (r == null || r.name() == null) {
            throw new IllegalArgumentException("Nedostaje ime servisa");
        }
        String svc = r.name().strip();
        ServiceName.validate(svc);
        boolean exposed = r.expose() != null;
        String domain = exposed && r.domain() != null && !r.domain().isBlank()
                ? r.domain().strip().toLowerCase(Locale.ROOT) : null;
        if (domain != null && !ComposeValidator.isValidDomain(domain)) {
            throw new IllegalArgumentException("Domena nije ispravno ime hosta: " + r.domain());
        }
        if (r.template() != null && !r.template().isBlank()) {
            Template t = templates.get(r.template());
            Template used = exposed || t.expose() == null ? t : withoutExpose(t);
            TemplateRenderer.Rendered raw = TemplateRenderer.render(used, svc,
                    used.expose() == null ? null : domain, state.cluster().baseDomain());
            // predložak piše spaas-network (stari katalog edge): mreža gatewaya ovog klastera
            TemplateRenderer.Rendered rendered = new TemplateRenderer.Rendered(
                    net.slavus.spaas.compose.GatewayNetwork.rename(raw.compose(),
                            state.cluster().gatewayNetworkName()), raw.env(), raw.appSpec(), raw.postInstall());
            if (templates.fromCatalog(r.template())) {
                // predložak iz kataloga (i nakon ručne izmjene u repou): bez pristupa hostu, hookovi samo u kontejneru
                List<String> problems = net.slavus.spaas.templates.CatalogPolicy.problems(t,
                        net.slavus.spaas.compose.ComposeFile.parse(rendered.compose()));
                if (!problems.isEmpty()) {
                    throw new ValidationException(problems.stream()
                            .map(m -> new Violation("TEMPLATE_CATALOG_POLICY", null, m)).toList());
                }
            }
            ServiceSpec a = rendered.appSpec();
            byte[] compose = used.expose() == null ? noEdge(rendered.compose()) : rendered.compose();
            ServiceSpec spec = new ServiceSpec(svc, r.node(), labelsOrNull(r), a.domain(), a.expose(), null, a.backup(),
                    a.admins());
            return new Prepared(spec, compose, rendered.env(), t, a.domain());
        }
        if (r.compose() == null || r.compose().isBlank()) {
            throw new IllegalArgumentException("Nedostaje predložak ili compose");
        }
        if (exposed && (r.expose().container() == null || r.expose().port() < 1)) {
            throw new IllegalArgumentException("Izloženi kontejner treba ime i port");
        }
        if (exposed && domain == null) {
            throw new IllegalArgumentException("Izloženi servis treba domenu");
        }
        byte[] compose = r.compose().getBytes(StandardCharsets.UTF_8);
        if (!exposed) {
            compose = noEdge(compose);
        }
        EnvFile env = new EnvFile(List.of());
        try {
            for (EnvEntry e : r.env() == null ? List.<EnvEntry>of() : r.env()) {
                env = env.with(e.key(), e.value() == null ? "" : e.value());
            }
        } catch (EnvFile.InvalidEntryException e) {
            throw ValidationException.envInvalid(e);
        }
        ServiceSpec spec = new ServiceSpec(svc, r.node(), labelsOrNull(r), domain, r.expose(), null, null, null);
        return new Prepared(spec, compose, env, null, domain);
    }

    private static Template withoutExpose(Template t) {
        return new Template(t.id(), t.name(), t.description(), null, t.backup(), t.secrets(), t.env(), t.minMemoryMb(),
                t.firstRunWarning(), t.notes(), t.postInstall(), t.credentials(), t.compose());
    }

    private static byte[] noEdge(byte[] compose) {
        try {
            ComposeFile parsed = ComposeFile.parse(compose);
            if (net.slavus.spaas.repo.ClusterConfig.GATEWAY_NETWORKS.stream()
                    .noneMatch(parsed.definitions("networks")::containsKey)) {
                return compose;
            }
            return parsed.withoutEdgeNetwork().toYaml();
        } catch (RuntimeException e) {
            return compose; // neispravan compose prijavljuje validateCompose
        }
    }

    /** RAM ({@code minMemoryMb} i zbroj limita prema slobodnom), node isključen iz smještaja. */
    private void placementWarnings(NodeConfig node, Prepared p, byte[] compose, List<Warning> out) {
        if (!node.acceptsNewServices()) {
            out.add(new Warning("NODE_CORDONED", "Node " + node.name() + " je isključen iz smještaja novih servisa"
                    + " (ne smještaj nove); servis će ipak biti smješten na njega ako nastaviš.", false));
        }
        NodeMemory m = memory.apply(node.name());
        Long free = m == null ? null : m.availableMb();
        Long total = m != null && m.totalMb() != null ? m.totalMb() : node.hw() == null ? null : node.hw().memMb();
        Long budget = free != null ? free : total;
        if (budget == null) {
            return;
        }
        long limits = 0;
        try {
            ComposeFile cf = ComposeFile.parse(compose);
            for (String c : cf.containers()) {
                Long mb = cf.memoryLimitMb(c);
                limits += mb == null ? 0 : mb;
            }
        } catch (RuntimeException e) {
            return;
        }
        int min = p.template() == null ? 0 : p.template().minMemoryMb();
        if (min > budget || limits > budget) {
            out.add(new Warning("LOW_RAM", "Node " + node.name() + " ima " + budget + " MB "
                    + (free != null ? "slobodnog" : "ukupnog") + " RAM-a, a servis traži najmanje " + min
                    + " MB (zbroj limita kontejnera: " + limits + " MB). Odaberi node s više RAM-a ili smanji limite.",
                    false));
        }
    }

    static final String DATA_NOT_EMPTY = "DATA_DIR_NOT_EMPTY";

    /**
     * {@code <base>/<svc>/_data} na ciljnom nodeu koji nije prazan (npr. ostatak obrisanog servisa ili servisa iz
     * drugog predloška): novi servis bi ga preuzeo s novim tajnama (baza sa starom lozinkom). Vraća putanju ili null
     * (prazan, ne postoji ili node ne odgovara: tada stvaranje ionako ne uspije na primjeni).
     */
    private String leftoverData(String svc, NodeConfig node, ClusterState state) {
        String base = node.basePath() != null && !node.basePath().isBlank() ? node.basePath()
                : state.cluster().basePath();
        String dir = base + "/" + svc + "/_data";
        try (NodeExecutor ex = executors.forNode(node.name())) {
            ExecResult r = ex.exec("ls -A " + ComposeCmd.quote(dir) + " 2>/dev/null | head -n 1", CHECK_TIMEOUT);
            return r.ok() && !r.stdout().isBlank() ? dir : null;
        } catch (RuntimeException e) {
            LOG.debugf("Provjera %s na %s nije uspjela: %s", dir, node.name(), e.getMessage());
            return null;
        }
    }

    private static String dataMessage(String svc, String dir) {
        return "Na nodeu već postoje podaci u " + dir + " (ostatak prijašnjeg servisa " + svc + "?). Novi servis bi ih"
                + " preuzeo s novim lozinkama. Odaberi drugo ime ili drugi node, ili najprije premjesti ili obriši taj"
                + " direktorij na nodeu.";
    }

    /** Ime obrisanog servisa: završna snimka, restic lozinka ili lokalni backupi i dalje postoje. */
    private void previousService(String svc, NodeConfig node, List<Warning> out) {
        List<String> found = new ArrayList<>();
        if (deleted.test(svc)) {
            found.add("završna snimka obrisanog servisa");
        }
        if (git.read(RepoPaths.resticPassword(svc)).isPresent()) {
            found.add(RepoPaths.resticPassword(svc));
        }
        try (NodeExecutor ex = executors.forNode(node.name())) {
            ExecResult r = ex.exec("test -e " + ComposeCmd.quote("/backups/" + svc), CHECK_TIMEOUT);
            if (r.ok()) {
                found.add("/backups/" + svc + " na " + node.name());
            }
        } catch (RuntimeException e) {
            LOG.debugf("Provjera /backups/%s na %s nije uspjela: %s", svc, node.name(), e.getMessage());
        }
        if (!found.isEmpty()) {
            out.add(new Warning("NAME_PREVIOUSLY_USED", "Ime " + svc + " je već korišteno za obrisani servis ("
                    + String.join(", ", found) + "): novi servis koristi isti restic repozitorij, pa će se u njegovim"
                    + " backupima vidjeti i stare snimke.", false));
        }
    }

    private List<String> installSteps(ServiceSpec spec, byte[] compose, Prepared p, ClusterState state,
            NodeConfig node, boolean hold) {
        String base = node.basePath() != null && !node.basePath().isBlank() ? node.basePath()
                : state.cluster().basePath();
        List<String> out = new ArrayList<>();
        out.add("git commit i push: services/" + spec.name() + "/compose.yml, app.yml, .env.age (tajne generirane"
                + " na kontroleru), restic lozinka, Caddyfile");
        out.addAll(ServiceDeployer.installSteps(base, spec, compose));
        if (spec.domain() != null) {
            out.add("caddy reload na gatewayu " + state.cluster().edgeNode());
            out.add("provjera https://" + spec.domain() + " s gatewaya (curl -sk --resolve)");
        }
        if (p.template() != null) {
            out.add("postInstall (naredbe predloška u kontejneru):");
            String cmd = "docker compose";
            for (ServiceDeployer.ExecStep s : TemplateRenderer.postInstallSteps(p.template(), spec.name(), p.domain(),
                    state.cluster().baseDomain())) {
                out.add(cmd + " exec -T" + (s.user() == null ? "" : " -u " + ComposeCmd.quote(s.user())) + " "
                        + ComposeCmd.quote(s.container()) + " sh -c " + ComposeCmd.quote(s.script()));
            }
        }
        if (hold) {
            out.add("Ruta (tek nakon uspješnog postInstalla): domena " + p.domain() + " u app.yml, commit, caddy reload"
                    + " na gatewayu " + state.cluster().edgeNode());
            out.add("provjera https://" + p.domain() + " s gatewaya (curl -sk --resolve)");
        }
        out.add("instalacija backupa (skripta i raspored), prvi backup kao posao");
        return out;
    }

    private Step https(ClusterState state, String domain) {
        HttpsProbe.Result r = HttpsProbe.check(executors, state, domain, httpsAttempts, httpsDelay);
        return new Step("HTTPS", r instanceof HttpsProbe.Ok, r.message());
    }

    /** Tajne su u skripti samo kao {@code "$KLJUČ"}; izlaz naredbe prolazi kroz redakciju svih tajni servisa. */
    private Step postInstall(ClusterState state, String svc, String nodeName, EnvFile env,
            List<ServiceDeployer.ExecStep> steps, String author) {
        NodeConfig node = state.nodes().get(nodeName);
        String base = node.basePath() != null && !node.basePath().isBlank() ? node.basePath()
                : state.cluster().basePath();
        List<String> secrets = env.entries().stream().filter(EnvEntry::secret).map(EnvEntry::value).toList();
        DeployResult r;
        try (NodeExecutor ex = executors.forNode(node.name())) {
            r = deployer.postInstall(ex, base, svc, steps, secrets);
        } catch (RuntimeException e) {
            // ServiceDeployer redigira izlaz i grešku; ovdje i poruku iznimke (ide u posao, audit i SQLite pažnju)
            String msg = String.valueOf(e.getMessage());
            for (String secret : secrets) {
                if (secret != null && !secret.isEmpty()) msg = msg.replace(secret, "***");
            }
            r = new DeployResult(false, "", msg);
        }
        audit.record(author, AUDIT_POST_INSTALL, svc + (r.ok() ? "" : " (neuspjelo)"));
        return new Step("postInstall", r.ok(), r.ok() ? steps.size() + " naredbi" : r.error());
    }

    /** Generirane lozinke koje predložak navodi u {@code credentials} (env ključevi), s vrijednostima iz novog .env. */
    private static List<EnvEntry> credentials(Template t, EnvFile env) {
        if (t == null) {
            return List.of();
        }
        Map<String, String> values = new HashMap<>();
        env.entries().forEach(e -> values.put(e.key(), e.value()));
        List<EnvEntry> out = new ArrayList<>();
        for (String key : t.credentials()) {
            if (values.get(key) != null) {
                out.add(new EnvEntry(key, values.get(key), true));
            }
        }
        return out;
    }
}
