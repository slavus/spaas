package net.slavus.spaas.caddy;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ImageEnsure;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import net.slavus.spaas.tls.TlsRequests;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.ObjectNode;

/**
 * Uključivanje i isključivanje načina {@code caddy.mode: external}: rute ostaju na Caddyju koji je korisnik sam postavio.
 * Provjera uvjeta ne mijenja Caddy koji radi (nema reloada); stvara samo prazne datoteke u {@code spaas/}, da ih
 * korisnikov Caddyfile smije uvesti. Odgovori ne sadrže ništa iz korisnikove konfiguracije.
 */
@ApplicationScoped
public class ExternalCaddyService {

    private static final Logger LOG = Logger.getLogger(ExternalCaddyService.class);
    static final String AUDIT_ON = "vlastiti Caddy uključen";
    static final String AUDIT_OFF = "vlastiti Caddy isključen";
    static final String NOT_READY = "CADDY_NOT_READY";
    private static final Pattern CONTAINER = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}");
    /** Hash lozinke rute (bcrypt) u {@code sites.caddy}. */
    private static final Pattern BCRYPT = Pattern.compile("\\$2[abxy]\\$\\d\\d\\$[./A-Za-z0-9]{53}");
    private static final String PROBE_HOST = "spaas-probe.invalid";
    private static final String PROBE = "\nhttp://" + PROBE_HOST + " {\n\tabort\n}\n";

    /** {@code sites} i {@code global}: spaasove datoteke iz gita (hashevi lozinki skriveni); null kad je isključeno. */
    public record View(boolean enabled, String container, String sites, String global) {}

    /** {@code snippet}: redak koji korisnik dodaje u svoj compose ili Caddyfile; null kad ga nema. */
    public record Condition(String id, boolean ok, String snippet) {}

    /** Zapreka u klasteru; {@code subject}: servis, ruta ili domena (null kad se ne odnosi ni na što određeno). */
    public record Blocker(String code, String subject) {}

    public record Check(List<Condition> conditions, List<Blocker> blockers, boolean ready) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final ApplyState applyState;
    private final NodeOps nodeOps;
    private final JobService jobs;
    private final CaddyApplier caddy;
    private final EdgeCaddyChange edgeCaddy;

    @Inject
    public ExternalCaddyService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            NodeOps nodeOps, JobService jobs) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.applyState = applyState;
        this.nodeOps = nodeOps;
        this.jobs = jobs;
        this.caddy = new CaddyApplier(nodeOps);
        this.edgeCaddy = new EdgeCaddyChange(git, executors, audit, applyState, caddy, () -> null);
    }

    public View view() {
        return RepoLock.run(() -> {
            ClusterConfig c = ClusterState.load(git).cluster();
            if (!c.externalCaddy()) return new View(false, null, null, null);
            return new View(true, c.caddyTarget().container(), text(RepoPaths.caddyfile(c)),
                    text(RepoPaths.externalGlobal()));
        });
    }

    private String text(String path) {
        return git.read(path).map(b -> maskHashes(new String(b, StandardCharsets.UTF_8))).orElse("");
    }

    /** Tekst bez hasheva lozinki ruta. */
    public static String maskHashes(String text) {
        return BCRYPT.matcher(text).replaceAll("***");
    }

    /** Uvjeti za {@code container} i zapreke u klasteru. */
    public Check check(String container) {
        requireContainer(container);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        NodeConfig edge = edge(state);
        return nodeOps.hold(edge.name(), "provjera vlastitog Caddyja", () -> {
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                return inspect(ex, state, edge, container).check();
            }
        });
    }

    /** {@code project}: compose projekt kontejnera, null kad ga nema. */
    private record Inspected(Check check, Set<String> userDomains, String project) {}

    private Inspected inspect(NodeExecutor ex, ClusterState state, NodeConfig edge, String container) {
        ClusterConfig c = state.cluster();
        String network = c.gatewayNetworkName();
        ExternalCaddy.Facts f = null;
        try {
            f = ExternalCaddy.inspect(ex, container);
        } catch (ExternalCaddyException e) {
            LOG.debugf("Kontejner %s nije pročitan: %s", container, e.getMessage());
        }
        boolean running = f != null && f.running();
        boolean conf = f != null && f.confIsDirectory();
        boolean onNetwork = f != null && !f.hostNetwork() && f.networks().contains(network)
                && inCompose(ex, f, network);
        boolean admin = false;
        boolean imports = false;
        Set<String> user = new TreeSet<>();
        if (running && conf) {
            // poruke ExternalCaddyException ne citiraju konfiguraciju
            try {
                // nedostajuće datoteke prve: bez njih pada i ispravan Caddyfile koji ih već uvozi
                boolean on = c.externalCaddy() && container.equals(c.caddyTarget().container());
                byte[] sites = ensureFiles(ex, f, on);
                try {
                    admin = savedIsRunning(ex, f);
                } catch (RuntimeException e) {
                    LOG.infof("Provjera vlastitog Caddyja: %s", e.getMessage());
                }
                // neovisno o admin API-ju: redak koji već postoji se ne traži ponovno
                Set<String> hosts;
                if (on) {
                    hosts = ExternalCaddy.adapt(ex, f).hosts();
                    // stranica GUI-ja je uvijek među spaasovima (ili je ima sam korisnik)
                    imports = hosts.contains(("spaas." + c.baseDomain()).toLowerCase(java.util.Locale.ROOT));
                } else {
                    hosts = probe(ex, f, sites);
                    imports = hosts.remove(PROBE_HOST);
                }
                user.addAll(hosts);
                user.removeAll(CaddyfileRenderer.siteDomains(sites));
            } catch (RuntimeException e) {
                LOG.infof("Provjera vlastitog Caddyja: %s", e.getMessage());
            }
        }
        List<Condition> conditions = List.of(new Condition("running", running, null),
                new Condition("conf-directory", conf, "- ./conf:/etc/caddy"),
                new Condition("network", onNetwork, "services:\n  caddy: # your Caddy service\n    networks: # keep the networks it already has\n      - default\n      - "
                        + network + "\nnetworks:\n  " + network + ":\n    external: true"),
                new Condition("admin", admin, null),
                new Condition("import-sites", imports, "import spaas/sites.caddy"));
        List<Blocker> blockers = c.externalCaddy() ? List.of() : blockers(ex, state, edge, f, user);
        return new Inspected(new Check(conditions, blockers,
                blockers.isEmpty() && conditions.stream().allMatch(Condition::ok)), user, f == null ? null : f.project());
    }

    /** Je li mreža gatewaya i u composeu: mreža dodana samo naredbom nestaje kad korisnik ponovno stvori kontejner. */
    private static boolean inCompose(NodeExecutor ex, ExternalCaddy.Facts f, String network) {
        boolean readable = false;
        for (String file : f.composeFiles()) {
            try {
                Optional<byte[]> compose = ex.read(file);
                if (compose.isEmpty()) continue;
                readable = true;
                if (ComposeFile.parse(compose.get()).declaresNetwork(network)) return true;
            } catch (RuntimeException e) {
                LOG.debugf("Compose korisnikova Caddyja nije pročitan: %s", file);
            }
        }
        // bez composea na gatewayu (samostalan kontejner, alat koji ga drži drugdje) vrijedi stanje kontejnera
        return !readable;
    }

    /** Stvara prazne datoteke koje nedostaju; vraća sadržaj {@code sites.caddy}. */
    private byte[] ensureFiles(NodeExecutor ex, ExternalCaddy.Facts f, boolean enabled) {
        byte[] empty = CaddyfileRenderer.emptyExternal();
        byte[] sites = SpaasDir.read(ex, f.confHostDir(), ExternalCaddyApplier.SITES).orElse(null);
        if (sites == null) {
            SpaasDir.write(ex, f.confHostDir(), ExternalCaddyApplier.SITES, empty, "0644", null);
            sites = empty;
            if (enabled) applyState.setCaddyPending(true); // netko je obrisao datoteku: rute se vraćaju
        }
        // probna stranica provjere koju je prekinula veza
        String text = new String(sites, StandardCharsets.UTF_8);
        if (text.contains(PROBE)) {
            sites = text.replace(PROBE, "").getBytes(StandardCharsets.UTF_8);
            SpaasDir.write(ex, f.confHostDir(), ExternalCaddyApplier.SITES, sites, "0644", null);
        }
        if (SpaasDir.read(ex, f.confHostDir(), ExternalCaddyApplier.GLOBAL).isEmpty()) {
            SpaasDir.write(ex, f.confHostDir(), ExternalCaddyApplier.GLOBAL, empty, "0644", null);
        }
        return sites;
    }

    /** Je li ono što je na disku i učitano: inače bi reload iz spaasa učitao i korisnikove nedovršene izmjene. */
    private static boolean savedIsRunning(NodeExecutor ex, ExternalCaddy.Facts f) {
        ImageEnsure.ensure(ex, SpaasImages.node(), SpaasImages.NODE_CONTEXT_SHA256, BackupInstaller::nodeImageContext,
                LOG::debug);
        return ExternalCaddy.adapt(ex, f).config().equals(ExternalCaddy.running(ex, f));
    }

    /** Imena stranica s probnom stranicom u {@code sites.caddy}; prijašnji sadržaj se uvijek vraća. */
    private static Set<String> probe(NodeExecutor ex, ExternalCaddy.Facts f, byte[] sites) {
        byte[] with = (new String(sites, StandardCharsets.UTF_8) + PROBE).getBytes(StandardCharsets.UTF_8);
        try {
            SpaasDir.write(ex, f.confHostDir(), ExternalCaddyApplier.SITES, with, "0644", null);
            return new TreeSet<>(ExternalCaddy.adapt(ex, f).hosts());
        } finally {
            SpaasDir.write(ex, f.confHostDir(), ExternalCaddyApplier.SITES, sites, "0644", null);
        }
    }

    private List<Blocker> blockers(NodeExecutor ex, ClusterState state, NodeConfig edge, ExternalCaddy.Facts f,
            Set<String> user) {
        List<Blocker> out = new ArrayList<>(repoBlockers(state));
        ClusterConfig c = state.cluster();
        if (f != null && f.image().matches("(?:.*/)?" + CaddyCompose.NAME + "(?:[:@].*)?")
                || managedRunning(ex, edge.basePath() + "/" + c.caddyDir() + "/compose.yml")) {
            add(out, new Blocker("CADDY_MANAGED", null));
        }
        if (f != null) out.addAll(serviceBlockers(state, edge.name(), f.project()));
        for (String d : new TreeSet<>(ExternalCaddyDomains.wanted(state))) {
            if (user.contains(d)) out.add(new Blocker(ChangeChecks.USER_DOMAIN, d));
        }
        return List.copyOf(out);
    }

    /** Servisi na gatewayu koji su compose projekt korisnikova Caddyja. */
    private static List<Blocker> serviceBlockers(ClusterState state, String edge, String project) {
        if (project == null) return List.of();
        return state.services().values().stream().filter(s -> edge.equals(s.node()) && (project.equals(s.name())
                || s.adoption() != null && project.equals(s.adoption().project())))
                .map(s -> new Blocker("CADDY_IS_SERVICE", s.name())).toList();
    }

    private static boolean managedRunning(NodeExecutor ex, String compose) {
        if (!CaddyApplier.isSpaasCaddy(ex.read(compose).orElse(null))) return false;
        var r = ex.exec("docker compose -f " + net.slavus.spaas.deploy.ComposeCmd.quote(compose)
                + " ps -q --status running caddy", java.time.Duration.ofSeconds(60));
        // nepoznato stanje: radije zapreka nego dva Caddyja
        return !r.ok() || !r.stdout().isBlank();
    }

    private static void add(List<Blocker> out, Blocker b) {
        if (!out.contains(b)) out.add(b);
    }

    /** Zapreke koje se vide iz gita; ponavljaju se i pod RepoLockom prije commita. */
    private List<Blocker> repoBlockers(ClusterState state) {
        ClusterConfig c = state.cluster();
        List<Blocker> out = new ArrayList<>();
        if (c.caddy() != null && c.caddy().takenOver()) out.add(new Blocker("CADDY_MANAGED", null));
        if (c.network() == ClusterConfig.Network.SWARM || c.networkMigration() != null) {
            out.add(new Blocker("SWARM", null));
        }
        state.services().values().forEach(s -> {
            if (!s.l4Entries().isEmpty()) out.add(new Blocker("L4_ROUTES", s.name()));
            if (deliversTls(state.compose(s.name()))) out.add(new Blocker("TLS_DELIVERY", s.name()));
        });
        state.routes().values().stream().filter(ExternalRoute::isL4)
                .forEach(r -> out.add(new Blocker("L4_ROUTES", r.name())));
        if (!CaddyfileBlocks.manualPart(git.read(RepoPaths.caddyfile()).orElse(null)).isBlank()) {
            out.add(new Blocker("MANUAL_PART", null));
        }
        return out;
    }

    static boolean deliversTls(byte[] compose) {
        if (compose == null) return false;
        try {
            return !TlsRequests.parse(ComposeFile.parse(compose)).isEmpty();
        } catch (RuntimeException e) {
            return false; // neispravan compose ionako ne ulazi u rute
        }
    }

    // ---------------------------------------------------------------- uključivanje

    /**
     * Pokreće uključivanje; vraća id posla.
     *
     * @throws ValidationException uvjet ({@value #NOT_READY}) ili zapreka
     * @throws CaddyExternalException način je već uključen
     */
    public String enable(String container, String user) {
        requireContainer(container);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        if (state.cluster().externalCaddy()) {
            throw new CaddyExternalException("Vlastiti Caddy je već uključen (kontejner "
                    + state.cluster().caddyTarget().container() + ")");
        }
        String edge = edge(state).name();
        requireReady(check(container));
        return start(edge, "Uključivanje vlastitog Caddyja (" + container + ")", user,
                job -> runEnable(job, edge, container, user));
    }

    private static void requireReady(Check c) {
        List<Violation> v = new ArrayList<>();
        c.conditions().stream().filter(x -> !x.ok()).forEach(x -> v.add(new Violation(NOT_READY, null,
                "Uvjet za vlastiti Caddy nije ispunjen: " + x.id())));
        c.blockers().forEach(b -> v.add(violation(b)));
        if (!v.isEmpty()) throw new ValidationException(v);
    }

    private static Violation violation(Blocker b) {
        String what = switch (b.code()) {
            case "CADDY_MANAGED" -> "Caddyjem na gatewayu već upravlja spaas";
            case "L4_ROUTES" -> "L4 rute nisu podržane uz vlastiti Caddy";
            case "TLS_DELIVERY" -> "Isporuka certifikata servisu nije podržana uz vlastiti Caddy";
            case "CADDY_IS_SERVICE" -> "Taj Caddy je preuzet kao servis; najprije ga makni iz spaasa";
            case "SWARM" -> "Swarm mreža nije podržana uz vlastiti Caddy";
            case "MANUAL_PART" -> "Caddyfile u gitu ima ručni dio; najprije ga prenesi u svoj Caddyfile";
            case "ROUTES_EXIST" -> "Najprije ukloni domenu ili rutu";
            default -> "Domenu već ima tvoj Caddyfile";
        };
        return new Violation(b.code(), null, what + (b.subject() == null ? "" : ": " + b.subject()));
    }

    private void runEnable(Job job, String edgeName, String container, String user) {
        JobStep s = job.step("Provjera uvjeta");
        ClusterState next = null;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            ClusterState state = RepoLock.run(() -> ClusterState.load(git));
            NodeConfig edge = edge(state);
            Inspected i = inspect(ex, state, edge, container);
            requireReady(i.check());
            s.ok("svi uvjeti ispunjeni");

            s = job.step("Rute na tvojem Caddyju");
            next = state.withCluster(RepoYaml.read(clusterYml(container), ClusterConfig.class));
            EdgeCaddyState.setUserDomains(i.userDomains());
            EdgeCaddyChange.Rendered r = edgeCaddy.render(next, null, new HashMap<>());
            EdgeCaddyState.unretire(container);
            applyState.addCaddyCleanup(container);
            DeployResult d = apply(ex, edge, next, r.caddyfile());
            job.log(d.log());
            if (!d.ok()) throw new IllegalStateException(d.error());
            s.ok(d.error());

            s = job.step("Commit");
            s.ok(commitEnable(container, i.project(), r, d, user));
            afterCommit(() -> audit.record(user, AUDIT_ON, container));
        } catch (RuntimeException e) {
            s.fail(message(e));
            if (next == null || undo(job, edgeName, next, container)) EdgeCaddyState.forgetExternal();
        }
    }

    private String commitEnable(String container, String project, EdgeCaddyChange.Rendered applied, DeployResult d, String user) {
        return RepoLock.run(() -> {
            String head = edgeCaddy.sync(user);
            ClusterState state = ClusterState.load(git);
            List<Blocker> late = new ArrayList<>(repoBlockers(state));
            late.addAll(serviceBlockers(state, state.cluster().edgeNode(), project));
            if (state.cluster().externalCaddy() || !late.isEmpty()) {
                throw new IllegalStateException("Repozitorij se u međuvremenu promijenio"
                        + (late.isEmpty() ? "" : ": " + violation(late.getFirst()).message()) + "; ponovi uključivanje");
            }
            byte[] cluster = clusterYml(container);
            ClusterState next = state.withCluster(RepoYaml.read(cluster, ClusterConfig.class));
            EdgeCaddyChange.Rendered r = edgeCaddy.render(next, null, new HashMap<>());
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.clusterYml(), cluster);
            writes.put(RepoPaths.caddyfile(next.cluster()), r.caddyfile());
            writes.put(RepoPaths.externalGlobal(), CaddyfileRenderer.emptyExternal());
            Set<String> deletes = new TreeSet<>();
            if (git.read(RepoPaths.caddyfile()).isPresent()) deletes.add(RepoPaths.caddyfile());
            state.caddyConfFiles().keySet().forEach(p -> deletes.add(RepoPaths.caddyConfDir() + "/" + p));
            String commit = CommitPush.run(CommitSource.JOB, git, head, writes, deletes,
                    "caddy: vlastiti Caddy (" + container + ")", user);
            afterCommit(() -> {
                applyState.removeCaddyCleanup(container);
                // promjena koja je stigla između primjene i commita: primjenjuje je watcher
                applyState.setCaddyPending(!java.util.Arrays.equals(r.caddyfile(), applied.caddyfile()));
                applyState.caddyApplied(ChangeChecks.routeOwners(applied.routable(), applied.routes()));
                applyState.setCaddyAppliedSha(d.applied());
            });
            return commit;
        });
    }

    /** {@code cluster.yml} s načinom {@code external}. */
    private byte[] clusterYml(String container) {
        ObjectNode root = RepoLock.run(() -> RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(),
                ObjectNode.class));
        ObjectNode node = root.get("caddy") instanceof ObjectNode o ? o : root.putObject("caddy");
        node.put("takenOver", false);
        node.put("mode", "external");
        node.put("container", container);
        return RepoYaml.write(root);
    }

    /** Commit je već na remoteu: greška zapisa u bazu ne smije pokrenuti povratak. */
    private static void afterCommit(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            LOG.warn("Stanje vlastitog Caddyja nakon commita nije zapisano", e);
        }
    }

    /**
     * Prazne datoteke i reload: korisnikov Caddy opet radi samo sa svojim stranicama. Kad ne uspije (false), ponavlja
     * {@link #recover}.
     */
    private boolean undo(Job job, String edgeName, ClusterState next, String container) {
        JobStep s = job.step("Povratak");
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            DeployResult d = empty(ex, edge(next), next, container);
            if (d.ok()) {
                applyState.removeCaddyCleanup(container);
                s.ok("spaasove datoteke su prazne, git nije promijenjen");
                return true;
            }
            s.fail(d.error() + "; ponavlja se automatski");
        } catch (RuntimeException e) {
            s.fail(message(e) + "; ponavlja se automatski");
        }
        return false;
    }

    /**
     * Rute iz uključivanja koje nije došlo do commita (restart kontrolera, nedostupan gateway) uklanjaju se s
     * korisnikova Caddyja; ponavlja se dok ne uspije. Bez takvog zapisa ne radi ništa.
     */
    @Scheduled(every = "60s", delayed = "45s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void recover() {
        for (String container : applyState.caddyCleanups()) {
            String node = null;
            try {
                String name = edge(RepoLock.run(() -> ClusterState.load(git))).name();
                if (!nodeOps.tryClaim(name, "uklanjanje ruta s vlastitog Caddyja")) return; // i uključivanje u tijeku
                node = name;
                nodeOps.asOwner(name, () -> cleanUp(container));
            } catch (RuntimeException e) {
                LOG.warnf("Rute s Caddyja %s nisu uklonjene: %s", container, message(e));
            } finally {
                if (node != null) nodeOps.release(node);
            }
        }
    }

    private void cleanUp(String container) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ClusterConfig c = state.cluster();
        if (c.externalCaddy() && container.equals(c.caddyTarget().container())) {
            applyState.removeCaddyCleanup(container); // commit je ipak prošao
            applyState.setCaddyPending(true);
            return;
        }
        NodeConfig edge = edge(state);
        try (NodeExecutor ex = executors.forNode(edge.name())) {
            if (!ExternalCaddy.missing(ex, container)) {
                DeployResult d = empty(ex, edge, state, container);
                if (!d.ok()) throw new IllegalStateException(d.error());
            }
        }
        applyState.removeCaddyCleanup(container);
        if (!c.externalCaddy()) EdgeCaddyState.forgetExternal();
    }

    /** Prazni spaasove datoteke u kontejneru {@code container}; mreža gatewaya za to nije potrebna. */
    private DeployResult empty(NodeExecutor ex, NodeConfig edge, ClusterState state, String container) {
        return caddy.apply(ex, edge.name(), edge.basePath(), new CaddyTarget(state.cluster().caddyDir(), container,
                null), CaddyfileRenderer.emptyExternal(), Map.of(), true);
    }

    private DeployResult apply(NodeExecutor ex, NodeConfig edge, ClusterState state, byte[] sites) {
        return caddy.apply(ex, edge.name(), edge.basePath(), state.cluster().caddyTarget(), sites, Map.of(), true);
    }

    // ---------------------------------------------------------------- isključivanje

    /**
     * Pokreće isključivanje; vraća id posla.
     *
     * @throws ValidationException {@code ROUTES_EXIST}: postoje rute koje bi prestale raditi
     */
    public String disable(String user) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        requireOffPossible(state);
        String edge = edge(state).name();
        return start(edge, "Isključivanje vlastitog Caddyja", user, job -> runDisable(job, edge, user));
    }

    private static void requireOffPossible(ClusterState state) {
        if (!state.cluster().externalCaddy()) {
            throw new ValidationException(List.of(new Violation("CADDY_NOT_EXTERNAL", null,
                    "Vlastiti Caddy nije uključen")));
        }
        List<Violation> v = new ArrayList<>();
        state.services().values().stream().filter(s -> s.isRouted() && s.domain() != null || !s.l4Entries().isEmpty())
                .forEach(s -> v.add(violation(new Blocker("ROUTES_EXIST", s.name()))));
        state.routes().keySet().forEach(r -> v.add(violation(new Blocker("ROUTES_EXIST", r))));
        if (!v.isEmpty()) throw new ValidationException(v);
    }

    private void runDisable(Job job, String edgeName, String user) {
        JobStep s = job.step("Uklanjanje ruta s tvojeg Caddyja");
        String container = null;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            ClusterState state = RepoLock.run(() -> ClusterState.load(git));
            requireOffPossible(state);
            container = state.cluster().caddyTarget().container();
            // od sada nijedna druga primjena (watcher, uklanjanje servisa) ne vraća rute
            EdgeCaddyState.retire(container);
            if (ExternalCaddy.missing(ex, container)) {
                s.ok("kontejner " + container + " više ne postoji");
            } else {
                DeployResult d = empty(ex, edge(state), state, container);
                job.log(d.log());
                if (!d.ok()) throw new IllegalStateException(d.error());
                s.ok("spaasove datoteke su prazne");
            }
            s = job.step("Commit");
            s.ok(commitDisable(user));
            EdgeCaddyState.forgetExternal();
            String off = container;
            afterCommit(() -> audit.record(user, AUDIT_OFF, off));
        } catch (RuntimeException e) {
            s.fail(message(e));
            if (container != null) {
                // način je i dalje uključen, a ne zna se dokle je primjena došla: watcher vraća rute
                EdgeCaddyState.unretire(container);
                applyState.setCaddyPending(true);
            }
        }
    }

    private String commitDisable(String user) {
        return RepoLock.run(() -> {
            String head = edgeCaddy.sync(user);
            ClusterState state = ClusterState.load(git);
            requireOffPossible(state);
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            ObjectNode node = (ObjectNode) root.get("caddy");
            node.remove("mode");
            node.remove("container");
            byte[] cluster = RepoYaml.write(root);
            ClusterState next = state.withCluster(RepoYaml.read(cluster, ClusterConfig.class));
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.clusterYml(), cluster);
            writes.put(RepoPaths.caddyfile(), edgeCaddy.render(next, null, new HashMap<>()).caddyfile());
            Set<String> deletes = new TreeSet<>();
            for (String p : List.of(RepoPaths.caddyfile(state.cluster()), RepoPaths.externalGlobal())) {
                if (git.read(p).isPresent()) deletes.add(p);
            }
            String commit = CommitPush.run(CommitSource.JOB, git, head, writes, deletes,
                    "caddy: vlastiti Caddy isključen", user);
            afterCommit(() -> {
                applyState.setCaddyPending(false);
                applyState.caddyApplied(Map.of());
                applyState.setCaddyAppliedSha(null);
            });
            return commit;
        });
    }

    // ---------------------------------------------------------------- pomoćne

    private String start(String edge, String title, String user, java.util.function.Consumer<Job> work) {
        nodeOps.claim(edge, title);
        try {
            return jobs.start(title, user, job -> {
                try {
                    nodeOps.asOwner(edge, () -> work.accept(job));
                } finally {
                    nodeOps.release(edge);
                }
            });
        } catch (RuntimeException e) {
            nodeOps.release(edge);
            throw e;
        }
    }

    private static void requireContainer(String container) {
        if (container == null || !CONTAINER.matcher(container).matches()) {
            throw new ValidationException(List.of(new Violation("CADDY_CONTAINER_INVALID", null,
                    "Neispravno ime kontejnera")));
        }
    }

    private static NodeConfig edge(ClusterState state) {
        NodeConfig n = state.nodes().get(state.cluster().edgeNode());
        if (n == null) throw new IllegalStateException("Gateway ne postoji u nodes/: " + state.cluster().edgeNode());
        return n;
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
