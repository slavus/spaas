package net.slavus.spaas.drift;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.caddy.EdgeFirewall;
import net.slavus.spaas.caddy.ManualCaddyService;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.provision.ProfileDriftService;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.ComposeSecrets;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/** Periodična provjera drifta, spremanje u tablicu {@code drift} te prihvaćanje ili pregazivanje promjena. */
@ApplicationScoped
public class DriftService {

    static final String AUDIT_ACCEPT = "drift prihvaćen";
    static final String AUDIT_OVERWRITE = "drift pregažen";
    private static final Logger LOG = Logger.getLogger(DriftService.class);
    private static final Duration UP_TIMEOUT = Duration.ofMinutes(10);

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final DataSource ds;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final boolean enabled;
    private final ServiceBusy busy;
    private final NodeOps nodeOps;
    private final CaddyApplier caddy;
    private final ApplyState applyState;
    /** Null: bez instalacije backupa nakon primjene. */
    private final BackupInstaller backupInstaller;
    private volatile CaddyDrift caddyDrift;
    private volatile NodeDrift nodeDrift;
    private volatile String lastError;
    /** Raste pri svakom prihvaćanju, pregazivanju i upisu reda; {@link #touched} pamti zadnju po predmetu. */
    private final AtomicLong rowVersion = new AtomicLong();
    private final Map<String, Long> touched = new ConcurrentHashMap<>();
    static final String NOT_ACCEPTABLE = "DRIFT_NOT_ACCEPTABLE";

    @Inject
    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, ServiceBusy busy,
            NodeOps nodeOps, BackupInstaller backupInstaller,
            ManualCaddyService manualCaddy, ProfileDriftService profileDrift, JobService jobs,
            AgeIdentity identity,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, executors, audit, ds, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity::current,
                new ServiceDeployer(), busy, nodeOps, new CaddyApplier(nodeOps), backupInstaller,
                net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
        useCaddyDrift(new CaddyDrift(git, executors, audit, applyState, nodeOps, caddy, manualCaddy));
        useNodeDrift(new NodeDrift(git, executors, audit, nodeOps, jobs, profileDrift, backupInstaller, applyState,
                busy));
    }

    /** Prihvaćanje i pregazivanje drifta Caddyja; bez toga ({@code null}) vrsta {@code caddy} daje 422. */
    void useCaddyDrift(CaddyDrift c) {
        this.caddyDrift = c;
    }

    /** Otkrivanje, prihvaćanje i pregazivanje drifta noda; bez toga ({@code null}) vrsta {@code node} daje 422. */
    void useNodeDrift(NodeDrift n) {
        this.nodeDrift = n;
    }

    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer) {
        this(git, executors, audit, ds, crypto, identity, deployer, new ServiceBusy(), new NodeOps());
    }

    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, ServiceBusy busy, NodeOps nodeOps) {
        this(git, executors, audit, ds, crypto, identity, deployer, busy, nodeOps, new CaddyApplier(nodeOps), null,
                true);
    }

    /** {@code caddy}: primjena Caddyfilea za „Primijeni“ samo commitanog servisa. */
    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, ServiceBusy busy, NodeOps nodeOps,
            CaddyApplier caddy) {
        this(git, executors, audit, ds, crypto, identity, deployer, busy, nodeOps, caddy, null, true);
    }

    private DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, ServiceBusy busy, NodeOps nodeOps,
            CaddyApplier caddy, BackupInstaller backupInstaller, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.ds = ds;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
        this.enabled = enabled;
        this.busy = busy;
        this.nodeOps = nodeOps;
        this.caddy = caddy;
        this.applyState = new ApplyState(ds);
        this.backupInstaller = backupInstaller;
    }

    @Scheduled(every = "5m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledCheck() {
        if (!enabled) {
            return;
        }
        try {
            check();
        } catch (RuntimeException e) {
            lastError = "Provjera drifta nije uspjela: " + e.getMessage();
            LOG.warn(lastError, e);
        }
    }

    /** Node → greška zadnjeg čitanja za drift noda (npr. nedostupan, host ključ ne odgovara); uspjelo čitanje je briše. */
    private final Map<String, String> nodeErrors = new ConcurrentHashMap<>();

    /** Greške čitanja nodeova za drift noda, po nodeu (nisu u {@link #lastError()}). */
    public Map<String, String> nodeCheckErrors() {
        return Map.copyOf(nodeErrors);
    }

    /** Greške zadnje provjere (hrvatski tekst) ili null. */
    public String lastError() {
        return lastError;
    }

    /**
     * Provjerava sve servise i zamjenjuje redove drifta servisa rezultatom (ostale vrste ostaju). Stanje gita se
     * učitava pod RepoLockom, čitanje nodeova ide izvan njega, a upis opet pod njim. Stari red ostaje za servis koji
     * se nije mogao provjeriti (greška ide u {@link #lastError()}), koji je zauzet ({@link ServiceBusy}) ili mu je node
     * zauzet ({@link NodeOps}) na početku ili na kraju provjere ili je zauzet i pušten za vrijeme čitanja (npr.
     * nadogradnja koja je vraćena), i za servis čiji je drift u međuvremenu prihvaćen ili pregažen. Ako se git za
     * vrijeme čitanja promijenio, provjera se odmah ponavlja jednom; ako se promijenio i tada, ne upisuje se ništa, a
     * {@link #lastError()} to kaže.
     *
     * @return svi redovi drifta nakon provjere
     */
    public List<Drift> check() {
        Optional<List<Drift>> first = checkOnce();
        if (first.isPresent()) return first.get();
        Optional<List<Drift>> second = checkOnce();
        if (second.isPresent()) return second.get();
        lastError = HEAD_MOVED;
        return list();
    }

    static final String HEAD_MOVED = "Provjera drifta preskočena zbog promjene HEAD-a za vrijeme čitanja nodeova;"
            + " ponavlja se sljedeći put";

    /** Prazno kad se HEAD promijenio za vrijeme čitanja (ništa nije upisano). */
    private Optional<List<Drift>> checkOnce() {
        NodeDrift nd = nodeDrift;
        Start start = RepoLock.run(() -> {
            ClusterState s = ClusterState.load(git);
            return new Start(s, git.head(), rowVersion.get(), busy.generation(), nodeOps.generation(),
                    git.read(RepoPaths.caddyfile(s.cluster())).orElse(null), EdgeCaddyState.generation(),
                    nd == null || nd.backup() == null ? 0 : nd.backup().installGeneration());
        });
        ClusterState state = start.state();
        Set<String> skipped = new HashSet<>();
        state.services().forEach((svc, spec) -> {
            if (busyNow(svc, spec.node())) skipped.add(svc);
        });
        DriftDetector.Result r = DriftDetector.checkAll(state, executors, crypto, identity.get(), skipped::contains);
        CaddyCheck cc = checkCaddy(state, start.caddyfile());
        NodeCheck nc = checkNodes(nd, state);
        return RepoLock.run(() -> {
            if (!Objects.equals(start.head(), git.head())) {
                // odbacuju se rezultati servisa; Caddy i nodeovi se upisuju kad novi commitovi ne diraju ono s čim su
                // uspoređeni (npr. commit profila ne poništava provjeru Caddyja)
                Set<String> changed = changedSince(start.head());
                if (changed != null) {
                    List<Drift> previous = list();
                    if (changed.stream().noneMatch(DriftService::affectsCaddy)) storeCaddy(state, start, cc, previous);
                    if (changed.stream().noneMatch(DriftService::affectsNodes)) {
                        storeNodes(nd, state, start, nc, previous);
                    }
                }
                return Optional.<List<Drift>>empty();
            }
            List<Drift> previous = list();
            Map<String, Drift> old = new HashMap<>();
            previous.stream().filter(d -> Drift.SERVICE.equals(d.kind())).forEach(d -> old.put(d.subject(), d));
            Set<String> keep = new HashSet<>(skipped);
            keep.addAll(r.errors().keySet());
            state.services().forEach((svc, spec) -> {
                if (busyNow(svc, spec.node()) || touched.getOrDefault(key(Drift.SERVICE, svc), 0L) > start.version()
                        || busy.claimedSince(svc, start.busyGeneration())
                        || (spec.node() != null && nodeOps.claimedSince(spec.node(), start.nodeGeneration()))) {
                    keep.add(svc);
                }
            });
            List<Drift> rows = new ArrayList<>();
            for (Drift d : r.drifts()) {
                if (keep.contains(d.subject())) continue;
                Drift before = old.get(d.subject());
                rows.add(before != null && Objects.equals(before.node(), d.node()) ? d.since(before.detectedAt()) : d);
            }
            keep.stream().map(old::get).filter(Objects::nonNull).forEach(rows::add);
            replaceKind(Drift.SERVICE, rows);
            storeCaddy(state, start, cc, previous);
            storeNodes(nd, state, start, nc, previous);
            List<String> errors = new ArrayList<>(r.errors().values());
            if (cc.error() != null) errors.add(cc.error());
            // greške čitanja nodeova (nedostupan node, host ključ) su po nodeu, ne u zajedničkoj grešci provjere
            if (nc != null) {
                nodeErrors.keySet().retainAll(state.nodes().keySet());
                nc.results().keySet().forEach(nodeErrors::remove);
                nodeErrors.putAll(nc.errors());
            }
            lastError = errors.isEmpty() ? null : String.join("; ", errors);
            return Optional.of(list());
        });
    }

    /**
     * Stanje na početku provjere: git, njegov HEAD, verzija redova (prihvaćanja i pregazivanja usput), generacije
     * zauzimanja servisa i nodeova (posao koji počne i završi za vrijeme čitanja), {@code caddy/Caddyfile} i broj
     * primjena Caddyja ({@link EdgeCaddyState#generation()}).
     */
    private record Start(ClusterState state, String head, long version, long busyGeneration,
            long nodeGeneration, byte[] caddyfile, long caddyGeneration, long installGeneration) {}

    /** Putanje promijenjene od {@code oldHead} do HEAD-a (zovi pod RepoLockom); null kad se ne mogu odrediti. */
    private Set<String> changedSince(String oldHead) {
        try {
            Set<String> out = new HashSet<>();
            for (var c : git.log(200, null)) {
                if (c.id().equals(oldHead)) return out;
                if (c.paths() != null) out.addAll(c.paths());
            }
        } catch (RuntimeException e) {
            LOG.debugf("Promjene od %s nisu pročitane: %s", oldHead, e.getMessage());
        }
        return null;
    }

    /** Ulazi iscrtavanja Caddyfilea: sve osim skripti, profila i tajni backupa. */
    static boolean affectsCaddy(String path) {
        return !(path.startsWith("bootstrap/") || path.startsWith("profiles/") || path.startsWith("secrets/"));
    }

    /** Ulazi drifta noda (profil iz baze, skripte backupa iz servisa, noda i klastera): sve osim Caddyja. */
    static boolean affectsNodes(String path) {
        return !path.startsWith("caddy/");
    }

    /** Ishod čitanja nodeova (drift noda): drift ili ništa po nodeu, preskočeni nodeovi i greške čitanja. */
    private record NodeCheck(Map<String, Optional<Drift>> results, Set<String> skipped, Map<String, String> errors) {}

    /**
     * Drift nodeova, izvan RepoLocka. Node se preskače (stari red ostaje) dok na njemu radi operacija ({@link NodeOps}),
     * dok je neki njegov servis zauzet ({@link ServiceBusy}) i dok se na nj instalira backup; greška čitanja (npr. host
     * ključ ne odgovara) ide u {@link #lastError()} i nikad nije drift. Null bez {@link NodeDrift}.
     */
    private NodeCheck checkNodes(NodeDrift nd, ClusterState state) {
        if (nd == null) return null;
        Map<String, Optional<Drift>> results = new LinkedHashMap<>();
        Set<String> skipped = new HashSet<>();
        Map<String, String> errors = new LinkedHashMap<>();
        for (String node : state.nodes().keySet()) {
            if (nodeBusy(nd, state, node)) {
                skipped.add(node);
                continue;
            }
            try {
                results.put(node, nd.detect(state, node, find(Drift.NODE, node).orElse(null)));
            } catch (RuntimeException e) {
                errors.put(node, "Provjera noda " + node + " nije uspjela: " + e.getMessage());
            }
        }
        return new NodeCheck(results, skipped, errors);
    }

    private boolean nodeBusy(NodeDrift nd, ClusterState state, String node) {
        if (nodeOps.busy(node).isPresent() || (nd.backup() != null && nd.backup().installing(node))) return true;
        return state.services().values().stream()
                .anyMatch(s -> node.equals(s.node()) && busy.reason(s.name()).isPresent());
    }

    /**
     * Pod RepoLockom: redovi drifta nodeova se zamjenjuju ishodom; stari red ostaje za node koji je preskočen, nije
     * pročitan, sad je zauzet, bio je zauzet (on, neki njegov servis ili instalacija backupa na nj) za vrijeme čitanja,
     * ili mu je drift u međuvremenu prihvaćen ili pregažen. Redovi uklonjenih nodeova nestaju.
     */
    private void storeNodes(NodeDrift nd, ClusterState state, Start start, NodeCheck nc, List<Drift> previous) {
        if (nc == null) return;
        Map<String, Drift> old = new HashMap<>();
        previous.stream().filter(d -> Drift.NODE.equals(d.kind())).forEach(d -> old.put(d.subject(), d));
        List<Drift> rows = new ArrayList<>();
        for (String node : state.nodes().keySet()) {
            boolean keep = nc.skipped().contains(node) || !nc.results().containsKey(node)
                    || nodeBusy(nd, state, node) || nodeOps.claimedSince(node, start.nodeGeneration())
                    || touched.getOrDefault(key(Drift.NODE, node), 0L) > start.version()
                    || (nd.backup() != null && nd.backup().installedSince(node, start.installGeneration()))
                    || state.services().values().stream().anyMatch(s -> node.equals(s.node())
                            && busy.claimedSince(s.name(), start.busyGeneration()));
            Drift before = old.get(node);
            if (keep) {
                if (before != null) rows.add(before);
                continue;
            }
            nc.results().get(node).ifPresent(d -> rows.add(before != null ? d.since(before.detectedAt()) : d));
        }
        replaceKind(Drift.NODE, rows);
    }

    /**
     * Ponovna provjera drifta jednog noda (na kraju pregazivanja, dok posao drži node): red se zamjenjuje ishodom ili
     * briše. Greška čitanja ostavlja stari red. Nikad ne baca.
     */
    void recheckNode(String node) {
        NodeDrift nd = nodeDrift;
        if (nd == null) return;
        try {
            ClusterState state = RepoLock.run(() -> ClusterState.load(git));
            Optional<Drift> d = nd.detect(state, node, find(Drift.NODE, node).orElse(null));
            RepoLock.run(() -> {
                Optional<Drift> before = find(Drift.NODE, node);
                if (d.isPresent()) {
                    store(before.map(b -> d.get().since(b.detectedAt())).orElse(d.get()));
                } else {
                    delete(Drift.NODE, node);
                }
            });
        } catch (RuntimeException e) {
            LOG.warnf("Ponovna provjera drifta noda %s nije uspjela: %s", node, e.getMessage());
        }
    }

    /** Ishod čitanja edgea: preskočeno (stari red ostaje), drift ili ništa, i greška čitanja. */
    private record CaddyCheck(boolean skipped, Optional<Drift> drift, String error) {}

    /**
     * Drift Caddyfilea, izvan RepoLocka. Preskače se (stari red ostaje) dok na edgeu radi operacija ({@link NodeOps})
     * ili dok se Caddy primjenjuje ili nadograđuje (brava Caddyja), i kad čitanje ne uspije. Caddy na čekanju (git
     * noviji od edgea) se provjerava: drift je samo ono što se razlikuje i od osnovice i od gita.
     */
    private CaddyCheck checkCaddy(ClusterState state, byte[] gitCaddyfile) {
        String edge = state.cluster().edgeNode();
        if (state.nodes().get(edge) == null) return new CaddyCheck(false, Optional.empty(), null);
        if (caddyBusy(state)) return new CaddyCheck(true, Optional.empty(), null);
        try (NodeExecutor ex = executors.forNode(edge)) {
            return new CaddyCheck(false, CaddyDrift.detect(state, gitCaddyfile, ex, applyState), null);
        } catch (RuntimeException e) {
            return new CaddyCheck(true, Optional.empty(), "Provjera Caddyfilea na gatewayu " + edge
                    + " nije uspjela: " + e.getMessage());
        }
    }

    private boolean caddyBusy(ClusterState state) {
        NodeConfig n = state.nodes().get(state.cluster().edgeNode());
        // Caddy na čekanju nije razlog za preskakanje: CaddyDrift.detect tada uspoređuje i s osnovicom i s novim gitom
        return n != null && (nodeOps.busy(n.name()).isPresent()
                || EdgeCaddyState.busy(n.basePath(), state.cluster().caddyDir()));
    }

    /**
     * Pod RepoLockom: red drifta Caddyja se zamjenjuje ishodom, osim kad je provjera preskočena, edge je sad zauzet ili
     * je bio zauzet za vrijeme čitanja, Caddy se u međuvremenu primjenjivao, ili je drift Caddyja prihvaćen ili
     * pregažen usput.
     */
    private void storeCaddy(ClusterState state, Start start, CaddyCheck cc, List<Drift> previous) {
        String edge = state.cluster().edgeNode();
        if (cc.skipped() || caddyBusy(state) || EdgeCaddyState.generation() != start.caddyGeneration()
                || touched.getOrDefault(key(Drift.CADDY, edge), 0L) > start.version()
                || nodeOps.claimedSince(edge, start.nodeGeneration())) {
            return;
        }
        Optional<Drift> before = previous.stream().filter(d -> Drift.CADDY.equals(d.kind())
                && d.subject().equals(edge)).findFirst();
        replaceKind(Drift.CADDY, cc.drift().map(d -> before.map(b -> d.since(b.detectedAt())).orElse(d)).stream()
                .toList());
    }

    private boolean busyNow(String svc, String node) {
        return busy.reason(svc).isPresent() || (node != null && nodeOps.busy(node).isPresent());
    }

    /** Svi redovi drifta, po vrsti i predmetu. */
    public List<Drift> list() {
        List<Drift> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT kind, subject, node, detected_at, diff, files,"
                        + " accept_blocked, blocked FROM drift ORDER BY kind, subject");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(row(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje drifta nije uspjelo", e);
        }
        return out;
    }

    /** Red drifta {@code kind}/{@code subject}, ako postoji. */
    public Optional<Drift> find(String kind, String subject) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT kind, subject, node, detected_at, diff, files,"
                        + " accept_blocked, blocked FROM drift WHERE kind = ? AND subject = ?")) {
            ps.setString(1, kind);
            ps.setString(2, subject);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(row(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje drifta nije uspjelo", e);
        }
    }

    private static Drift row(ResultSet rs) throws SQLException {
        String files = rs.getString(6);
        Map<String, String> blocked = new LinkedHashMap<>();
        String b = rs.getString(8);
        if (b != null) {
            for (String line : b.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab > 0) blocked.put(line.substring(0, tab), line.substring(tab + 1));
            }
        }
        return new Drift(rs.getString(1), rs.getString(2), rs.getString(3), Instant.parse(rs.getString(4)),
                rs.getString(5), files == null ? null : files.isEmpty() ? List.of() : List.of(files.split("\n")),
                rs.getString(7), blocked);
    }

    /**
     * Datoteke s noda postaju commit u gitu; .env se ponovno šifrira. Prije commita vrijede ista pravila kao
     * za spremanje servisa (ValidationException, ništa se ne commita).
     */
    public void accept(String svc, String user) {
        accept(Drift.SERVICE, svc, Set.of(), false, user);
    }

    /**
     * Kao {@link #accept(String, String)}; servis s commitom koji je samo commitan („Samo commitaj“) prihvaća se samo uz
     * {@code revertUnapplied}, jer stanje noda poništava taj commit (inače 422 {@code COMMIT_NOT_APPLIED}).
     */
    public void accept(String svc, String user, boolean revertUnapplied) {
        accept(Drift.SERVICE, svc, Set.of(), revertUnapplied, user);
    }

    /**
     * Prihvaća drift u git. Red s {@code acceptBlocked} daje 422 {@code DRIFT_NOT_ACCEPTABLE} s razlogom. Za servis:
     * prazan {@code files} znači sve datoteke; inače se s noda uzimaju samo navedene, a ostale ostaju iz gita, i
     * pravila spremanja (preCheck, compose, .env) vrijede za tu kombinaciju. Djelomično prihvaćen drift ostaje s
     * preostalim datotekama. Zauzet servis daje 409 {@code SERVICE_BUSY}.
     */
    public void accept(String kind, String subject, Set<String> files, boolean revertUnapplied, String user) {
        accept(kind, subject, files, revertUnapplied, false, user);
    }

    /**
     * Kao {@link #accept(String, String, Set, boolean, String)}. .env koji na nodeu nedostaje prihvaća se (prazan
     * .env.age, odnosno brisanje kod preuzetog servisa) samo uz {@code acceptMissingEnv}, jer briše vrijednosti iz gita
     * (inače 422 {@code ENV_MISSING_ON_NODE}). Odabrane datoteke moraju biti među onima koje odstupaju.
     */
    public void accept(String kind, String subject, Set<String> files, boolean revertUnapplied,
            boolean acceptMissingEnv, String user) {
        acceptWithOutcome(kind, subject, files, revertUnapplied, acceptMissingEnv, user);
    }

    /**
     * Ishod prihvaćanja za API: {@code commit} (null kad ništa nije commitano), greška primjene nakon commita i
     * upozorenja. Za servis i node su prazni (commit je HEAD nakon prihvaćanja).
     */
    public record AcceptOutcome(String commit, String applyError, List<String> warnings) {
        public static final AcceptOutcome NONE = new AcceptOutcome(null, null, List.of());
    }

    /**
     * Kao {@link #accept(String, String, Set, boolean, boolean, String)}, s ishodom. Za Caddy {@code revertUnapplied}
     * izričito prihvaća stanje edgea iako noviji commit Caddyja još nije primijenjen (inače 422
     * {@value CaddyDrift#NOT_APPLIED_CODE}).
     */
    public AcceptOutcome acceptWithOutcome(String kind, String subject, Set<String> files, boolean revertUnapplied,
            boolean acceptMissingEnv, String user) {
        requireKind(kind);
        Set<String> selected = files == null ? Set.of() : Set.copyOf(files);
        Optional<Drift> row = find(kind, subject);
        Optional<String> blocked = row.map(Drift::acceptBlocked);
        if (blocked.isPresent()) {
            throw new ValidationException(List.of(new Violation(NOT_ACCEPTABLE, null,
                    "Drift " + subject + " se ne može prihvatiti u git: " + blocked.get())));
        }
        if (row.isPresent()) {
            for (String f : selected) {
                if (!row.get().files().contains(f)) {
                    throw new ValidationException(List.of(new Violation("DRIFT_FILE_UNKNOWN", null, "Datoteka " + f
                            + " ne odstupa od gita (odstupaju: " + String.join(", ", row.get().files()) + ")")));
                }
            }
        }
        if (Drift.CADDY.equals(kind) && caddyDrift != null) {
            return acceptCaddy(subject, row, selected, revertUnapplied, user);
        }
        if (Drift.NODE.equals(kind) && nodeDrift != null) {
            return acceptNodeDrift(subject, row, selected, user);
        }
        if (!Drift.SERVICE.equals(kind)) {
            throw unsupported(kind);
        }
        String svc = subject;
        Optional<String> unapplied = applyState.commitOnly(svc);
        if (unapplied.isPresent() && !revertUnapplied) {
            throw new ValidationException(List.of(new Violation("COMMIT_NOT_APPLIED", null, "Servis " + svc
                    + " ima commit " + unapplied.get().substring(0, Math.min(7, unapplied.get().length()))
                    + " koji je samo commitan i još nije primijenjen; prihvaćanje stanja noda bi ga poništilo."
                    + " Primijeni ga ili izričito potvrdi poništavanje.")));
        }
        // posao koji drži servis (nadogradnja, premještanje, vraćanje) mijenja node; njegovo stanje nije za git
        busy.checkFree(svc);
        boolean all = acceptNode(svc, selected, acceptMissingEnv, user);
        if (all) {
            // djelomično prihvaćanje ne poništava cijeli samo commitan commit
            applyState.clearCommitOnly(svc);
        }
        return AcceptOutcome.NONE;
    }

    /** Pregazivanje drifta vrste {@code kind}; za servis {@link #overwrite(String, String)}. */
    public String overwrite(String kind, String subject, String user) {
        requireKind(kind);
        if (Drift.CADDY.equals(kind) && caddyDrift != null) {
            String err = caddyDrift.overwrite(subject, user);
            delete(Drift.CADDY, subject);
            return err;
        }
        if (Drift.NODE.equals(kind) && nodeDrift != null) {
            return overwriteNode(subject, user).note();
        }
        if (!Drift.SERVICE.equals(kind)) {
            throw unsupported(kind);
        }
        return overwrite(subject, user);
    }

    /**
     * Pregazivanje drifta noda ({@link NodeDrift#overwrite}): posao pod {@link NodeOps} noda koji na kraju ponovno
     * provjerava drift noda; vraća id posla (null kad nema što pokrenuti) i napomenu (preuzeti server).
     *
     * @throws net.slavus.spaas.node.NodeBusyException dok na nodeu radi druga operacija (409 NODE_BUSY)
     */
    public NodeDrift.Overwrite overwriteNode(String node, String user) {
        if (nodeDrift == null) throw unsupported(Drift.NODE);
        return nodeDrift.overwrite(node, find(Drift.NODE, node).orElse(null), user, () -> recheckNode(node));
    }

    /**
     * Drift noda ({@link NodeDrift#accept}): stavke profila u {@code driftAccepted}; sigurnosne stavke i generirane
     * datoteke daju 422 {@value #NOT_ACCEPTABLE}. Red ostaje s neprihvaćenim stavkama.
     */
    private AcceptOutcome acceptNodeDrift(String node, Optional<Drift> row, Set<String> selected, String user) {
        // prazan odabir: samo stavke reda koji je korisnik vidio
        NodeDrift.Accepted a = nodeDrift.accept(node, selected, row.map(Drift::files).orElse(null), user);
        Set<String> taken = a.items();
        RepoLock.run(() -> {
            Optional<Drift> left = find(Drift.NODE, node).or(() -> row).map(d -> d.without(taken));
            if (left.isPresent()) {
                store(left.get());
            } else {
                delete(Drift.NODE, node);
            }
        });
        // node se ne dira: nema primjene ni upozorenja, samo commit nodes/<n>.yml
        return new AcceptOutcome(a.commit(), null, List.of());
    }

    /**
     * Drift Caddyja ({@link CaddyDrift#accept}): ručni dio i conf datoteke s edgea u git; izmjena generiranog dijela daje
     * 422 {@value CaddyDrift#GENERATED_CODE} (i kad je edge od provjere promijenjen). Red ostaje s datotekama koje nisu
     * prihvaćene.
     */
    private AcceptOutcome acceptCaddy(String edge, Optional<Drift> row, Set<String> selected,
            boolean revertUnapplied, String user) {
        CaddyDrift.Accepted a = caddyDrift.accept(edge, selected, revertUnapplied, user);
        if (a.saved() == null) {
            // edge više ne odstupa od gita
            delete(Drift.CADDY, edge);
            return new AcceptOutcome(null, null, List.of("Caddyfile na gatewayu više ne odstupa od gita; ništa nije"
                    + " commitano"));
        }
        if (a.saved().commit() == null) {
            // „Bez promjene“: ništa nije commitano, red ostaje do sljedeće provjere
            return new AcceptOutcome(null, null, a.saved().warnings());
        }
        Optional<Drift> left = row.map(d -> d.without(a.files()));
        if (left.isPresent()) {
            store(left.get());
        } else {
            delete(Drift.CADDY, edge);
        }
        audit.record(user, AUDIT_ACCEPT, "caddy/" + edge);
        return new AcceptOutcome(a.saved().commit(), a.saved().applyError(), a.saved().warnings());
    }

    private static void requireKind(String kind) {
        if (!Drift.KINDS.contains(kind)) {
            throw new IllegalArgumentException("Nepoznata vrsta drifta: " + kind);
        }
    }

    private static ValidationException unsupported(String kind) {
        return new ValidationException(List.of(new Violation("DRIFT_KIND_UNSUPPORTED", null,
                "Drift vrste " + kind + " se još ne prihvaća ni pregazuje odavde.")));
    }

    /** Datoteke servisa koje drift uspoređuje, redom. */
    static final List<String> SERVICE_FILES = List.of("compose.yml", "app.yml", ".env");

    /** Odabrane datoteke iz {@code known} (prazno: sve); nepoznata daje 422 {@code DRIFT_FILE_UNKNOWN}. */
    private static List<String> take(List<String> known, Set<String> selected) {
        for (String f : selected) {
            if (!known.contains(f)) {
                throw new ValidationException(List.of(new Violation("DRIFT_FILE_UNKNOWN", null,
                        "Datoteka " + f + " nije dio drifta servisa (" + String.join(", ", known) + ")")));
            }
        }
        return selected.isEmpty() ? known : known.stream().filter(selected::contains).toList();
    }

    private static String acceptMessage(String svc, NodeConfig node, List<String> taken, List<String> known) {
        String msg = svc + ": prihvaćena ručna izmjena s " + node.name();
        return taken.size() == known.size() ? msg : msg + " (" + String.join(", ", taken) + ")";
    }

    /** Vraća jesu li prihvaćene sve datoteke servisa. */
    private boolean acceptNode(String svc, Set<String> selected, boolean acceptMissingEnv, String user) {
        return RepoLock.run(() -> {
            // ponovno pod RepoLockom: posao je mogao zauzeti servis dok je ovo čekalo
            busy.checkFree(svc);
            git.fetchAndFastForward();
            String oldHead = git.head();
            ClusterState state = ClusterState.load(git);
            ServiceSpec current = requireService(state, svc);
            NodeConfig node = state.nodes().get(current.node());
            if (node == null) {
                throw new IllegalStateException("Node ne postoji u nodes/: " + current.node());
            }
            if (ComposeCmd.isAdopted(current)) {
                return acceptAdopted(svc, current, node, oldHead, selected, acceptMissingEnv, user);
            }
            String dir = node.basePath() + "/" + svc + "/";
            List<String> taken = take(SERVICE_FILES, selected);

            byte[] compose = state.compose(svc);
            byte[] appYml = state.appYml(svc);
            byte[] env = null;
            try (NodeExecutor ex = executors.forNode(current.node())) {
                if (taken.contains("compose.yml")) compose = require(ex, dir + "compose.yml");
                if (taken.contains("app.yml")) appYml = require(ex, dir + "app.yml");
                if (taken.contains(".env")) {
                    env = ex.read(dir + ".env").orElse(null);
                    if (env == null) {
                        requireMissingEnvConfirmed(svc, acceptMissingEnv);
                        env = new byte[0];
                    }
                }
            }
            if (compose == null || appYml == null) {
                throw new IllegalStateException("Servis " + svc + " nema compose.yml ili app.yml u repou");
            }
            ServiceSpec spec;
            try {
                spec = RepoYaml.read(appYml, ServiceSpec.class);
            } catch (RuntimeException e) {
                throw new ValidationException(List.of(new Violation("APP_YML_INVALID", null,
                        "app.yml na nodeu nije ispravan: " + e.getMessage())));
            }
            NodeConfig target = ChangeChecks.preCheck(svc, spec, state);
            ChangeChecks.validateCompose(compose, spec, state, target);
            ChangeChecks.validateNetworkIdentity(compose, spec, state, target);

            EnvFile nodeEnv = env == null ? null : nodeEnvForGit(env);

            Map<String, byte[]> writes = new LinkedHashMap<>();
            if (taken.contains("compose.yml")) writes.put(RepoPaths.composeYml(svc), compose);
            if (taken.contains("app.yml")) writes.put(RepoPaths.appYml(svc), appYml);
            if (nodeEnv != null) {
                writes.put(RepoPaths.envAge(svc), crypto.encrypt(nodeEnv.serialize(), Recipients.read(git)));
            }

            CommitPush.run(CommitSource.DRIFT, git, oldHead, writes, Set.of(),
                    acceptMessage(svc, node, taken, SERVICE_FILES), user);
            boolean all = taken.size() == SERVICE_FILES.size();
            resolved(svc, taken, all);
            audit.record(user, AUDIT_ACCEPT, svc);
            return all;
        });
    }

    private static void requireMissingEnvConfirmed(String svc, boolean acceptMissingEnv) {
        if (!acceptMissingEnv) {
            throw new ValidationException(List.of(new Violation("ENV_MISSING_ON_NODE", null,"Na nodeu servis "
                    + svc + " nema .env; prihvaćanje bi iz gita obrisalo sve njegove varijable i tajne. Potvrdi to"
                    + " izričito ili ne prihvaćaj .env.")));
        }
    }

    /**
     * .env s noda za git, istim tolerantnim čitanjem kao provjera drifta ({@link EnvFile#parseLenient(byte[], boolean)}):
     * red koji se ne može prenijeti ili vrijednost kojoj bi navodnici u gitu (jednostruki) promijenili značenje daju
     * 422, umjesto da se tiho izgube ili promijene. Poruke imenuju ključ, nikad vrijednost.
     */
    static EnvFile nodeEnvForGit(byte[] env) {
        EnvFile.LenientResult parsed;
        try {
            parsed = EnvFile.parseLenient(env, true);
        } catch (EnvFile.InvalidEntryException e) {
            throw ValidationException.envInvalid(e);
        }
        List<Violation> v = new ArrayList<>();
        parsed.skipped().forEach(m -> v.add(new Violation("ENV_INVALID", null, m)));
        for (var e : parsed.env().entries()) {
            String q = parsed.quoting().get(e.key());
            if (q != null && !EnvFile.sameMeaning(e.value(), q, EnvFile.storedQuoting(e.value()))) {
                v.add(new Violation("ENV_QUOTING", null,"Varijabla " + e.key() + " na nodeu koristi $ ili \\"
                        + (EnvFile.DOUBLE_QUOTING.equals(q) ? " u dvostrukim navodnicima" : " bez navodnika")
                        + "; spaas je u gitu sprema u jednostrukim navodnicima, pa bi joj se značenje promijenilo."
                        + " Prepiši je na nodeu u jednostrukim navodnicima ili je promijeni kroz GUI."));
            }
        }
        if (!v.isEmpty()) throw new ValidationException(v);
        return parsed.env();
    }

    /** Nakon prihvaćanja: red se briše ili (djelomično) ostaje bez prihvaćenih datoteka. */
    private void resolved(String svc, List<String> taken, boolean all) {
        Optional<Drift> left = all ? Optional.empty()
                : find(Drift.SERVICE, svc).map(d -> d.without(Set.copyOf(taken)));
        if (left.isPresent()) {
            store(left.get());
        } else {
            delete(Drift.SERVICE, svc);
        }
    }

    /**
     * Servis se ponovno primjenjuje iz gita; vraća null ili grešku primjene Caddyja/vatrozida edgea (servis je tada
     * primijenjen, a Caddy čeka watcher). Kao spremanje servisa ({@code ChangeService#save}) drži node servisa
     * ({@link NodeOps}, prije RepoLocka) i odbija zauzet servis, pa se ne preklapa s vraćanjem backupa, brisanjem ni
     * završnim backupom koji zaustavlja servis. Servis koji je samo commitan („Primijeni“) dobiva i Caddyfile iz gita
     * odmah, a vatrozid edgea koji čeka (L4 portovi) ide nakon brava, pod bravom edgea.
     *
     * @throws ServiceBusyException dok je servis zauzet (409)
     * @throws net.slavus.spaas.node.NodeBusyException dok na nodeu radi druga operacija (409 NODE_BUSY)
     */
    public String overwrite(String svc, String user) {
        busy.checkFree(svc);
        String node = RepoLock.run(() -> requireService(ClusterState.load(git), svc).node());
        Overwritten o = node == null ? RepoLock.run(() -> doOverwrite(svc, user, null))
                : nodeOps.hold(node, "pregazivanje drifta servisa " + svc,
                        () -> RepoLock.run(() -> doOverwrite(svc, user, node)));
        String err = o.caddyError();
        if (o.caddyApplied() && applyState.edgeFirewallReady()) {
            err = EdgeFirewall.applyPendingHeld(git, executors, nodeOps, applyState, o.edge());
        }
        if (backupInstaller != null && !o.adopted()) {
            // kao nakon spremanja: skripta i raspored backupa prate primijenjeni app.yml; greška ne ruši primjenu
            backupInstaller.installAfterApply(svc);
        }
        return err;
    }

    /** Ishod pod bravama: greška Caddyja (null), je li Caddy primijenjen i ime edgea za vatrozid. */
    private record Overwritten(String caddyError, boolean caddyApplied, String edge, boolean adopted) {}

    private Overwritten doOverwrite(String svc, String user, String expectedNode) {
        // ponovno pod bravama: servis je mogao biti zauzet dok je ovo čekalo
        busy.checkFree(svc);
        git.fetchAndFastForward();
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = requireService(state, svc);
        if (expectedNode != null && !expectedNode.equals(spec.node())) {
            throw new IllegalStateException("Servis " + svc + " je u međuvremenu premješten na " + spec.node()
                    + "; pokušaj ponovno");
        }
        NodeConfig node = state.nodes().get(spec.node());
        boolean adopted = ComposeCmd.isAdopted(spec);
        if (adopted) {
            if (node == null) {
                throw new IllegalStateException("Node ne postoji u nodes/: " + spec.node());
            }
            overwriteAdopted(state, svc, spec, node);
        } else {
            byte[] compose = state.compose(svc);
            if (node == null || compose == null) {
                throw new IllegalStateException("Servis " + svc + " nema node ili compose.yml u repou");
            }
            DeployResult r;
            try (NodeExecutor ex = executors.forNode(spec.node())) {
                r = deployer.deploy(ex, node.basePath(), spec, compose, state.appYml(svc),
                        state.env(svc, crypto, identity.get()));
            }
            if (!r.ok()) {
                throw new IllegalStateException("Primjena na " + node.name() + " nije uspjela: " + r.error());
            }
        }
        delete(Drift.SERVICE, svc);
        String caddyError = null;
        boolean caddyApplied = false;
        if (applyState.commitOnly(svc).isPresent()) {
            // „Primijeni“ za samo commitan servis: ni Caddyfile iz tog commita još nije primijenjen
            caddyError = applyCaddyFromGit(state, spec);
            caddyApplied = caddyError == null;
            applyState.clearCommitOnly(svc);
        }
        audit.record(user, AUDIT_OVERWRITE, svc);
        return new Overwritten(caddyError, caddyApplied, state.cluster().edgeNode(), adopted);
    }

    /**
     * Caddyfile iscrtan iz gita (kao watcher i nadogradnja Caddyja) na edge; null kad je primijenjen. Neuspjeh ostavlja
     * Caddy na čekanju (watcher ponavlja). Caddy bez L4 modula: HTTP je primijenjen, a napomena je greška samo kad
     * servis ima L4 zapise (kao spremanje servisa).
     */
    private String applyCaddyFromGit(ClusterState state, ServiceSpec spec) {
        EdgeCaddyChange change = new EdgeCaddyChange(git, executors, audit, applyState, caddy, () -> "");
        try {
            EdgeCaddyChange.Rendered r = change.render(state, git.read(RepoPaths.caddyfile(state.cluster())).orElse(null),
                    new HashMap<>());
            String[] notice = {null};
            String err = change.applyCaddy(state, r, state.caddyConfFiles(), notice);
            if (err != null) return err;
            applyState.setCaddyPending(false);
            return notice[0] != null && !spec.l4Entries().isEmpty() ? notice[0] : null;
        } catch (RuntimeException e) {
            applyState.setCaddyPending(true);
            return "Caddyfile nije primijenjen (ponavlja se automatski): " + e.getMessage();
        }
    }

    /**
     * Preuzeti servis: datoteke iz {@code sourceDir} na nodeu postaju {@code services/<svc>/source/}, a .env se
     * ponovno šifrira. Pravila iz spec 7 ne vrijede, pa nema validacije. Bez .env-a na nodeu briše se .env.age.
     * {@code selected} kao kod upravljanog servisa (prazno: sve compose datoteke i .env). Vraća je li prihvaćeno sve.
     */
    private boolean acceptAdopted(String svc, ServiceSpec spec, NodeConfig node, String oldHead,
            Set<String> selected, boolean acceptMissingEnv, String user) {
        ServiceSpec.Adoption a = spec.adoption();
        List<String> known = new ArrayList<>(a.composeFiles() == null ? List.of() : a.composeFiles());
        known.add(".env");
        List<String> taken = take(List.copyOf(known), selected);
        Map<String, byte[]> writes = new LinkedHashMap<>();
        Set<String> deletes = new HashSet<>();
        List<String> recipients = Recipients.read(git);
        Optional<byte[]> env = Optional.empty();
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            for (String f : taken) {
                if (f.equals(".env")) {
                    env = ex.read(a.sourceDir() + "/.env");
                    continue;
                }
                byte[] content = require(ex, a.sourceDir() + "/" + f);
                // doslovne tajne nikad u git kao tekst: takva datoteka ide šifrirana, a druga inačica nestaje
                boolean secret = !ComposeSecrets.literalSecretKeys(content).isEmpty();
                String keep = secret ? RepoPaths.adoptedFileAge(svc, f) : RepoPaths.adoptedFile(svc, f);
                String drop = secret ? RepoPaths.adoptedFile(svc, f) : RepoPaths.adoptedFileAge(svc, f);
                writes.put(keep, secret ? crypto.encrypt(content, recipients) : content);
                if (git.read(drop).isPresent()) deletes.add(drop);
            }
        }
        if (env.isPresent()) {
            byte[] plain = nodeEnvForGit(env.get()).serialize();
            writes.put(RepoPaths.adoptedEnvAge(svc), crypto.encrypt(plain, recipients));
        } else if (taken.contains(".env") && git.read(RepoPaths.adoptedEnvAge(svc)).isPresent()) {
            requireMissingEnvConfirmed(svc, acceptMissingEnv);
            deletes.add(RepoPaths.adoptedEnvAge(svc));
        }
        CommitPush.run(CommitSource.DRIFT, git, oldHead, writes, deletes, acceptMessage(svc, node, taken, known),
                user);
        boolean all = taken.size() == known.size();
        resolved(svc, taken, all);
        audit.record(user, AUDIT_ACCEPT, svc);
        return all;
    }

    /**
     * Preuzeti servis: izvorne datoteke iz gita se vraćaju u {@code sourceDir} (.env samo ako ga ima u gitu)
     * pa se radi {@code up -d} s izvornim argumentima.
     */
    private void overwriteAdopted(ClusterState state, String svc, ServiceSpec spec, NodeConfig node) {
        ServiceSpec.Adoption a = spec.adoption();
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (String f : a.composeFiles()) {
            byte[] content = state.adoptedSource(svc, f, crypto, identity.get());
            if (content == null) {
                throw new IllegalStateException("U repou nedostaje " + RepoPaths.adoptedFile(svc, f));
            }
            files.put(f, content);
        }
        Optional<EnvFile> env = state.adoptedEnv(svc, crypto, identity.get());
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            files.forEach((f, content) -> ex.write(a.sourceDir() + "/" + f, content, "0644"));
            env.ifPresent(e -> ex.write(a.sourceDir() + "/.env", e.serialize(), "0600"));
            ExecResult r = ex.exec(ComposeCmd.forAdopted(a) + " up -d", UP_TIMEOUT);
            if (!r.ok()) {
                String err = r.stderr().isBlank() ? r.stdout() : r.stderr();
                throw new IllegalStateException("Primjena na " + node.name() + " nije uspjela: " + err.strip());
            }
        }
    }

    private static ServiceSpec requireService(ClusterState state, String svc) {
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        return spec;
    }

    private static byte[] require(NodeExecutor ex, String path) {
        return ex.read(path).orElseThrow(() -> new IllegalStateException("Na nodeu nedostaje " + path));
    }

    private static final String INSERT = "INSERT OR REPLACE INTO drift(kind, subject, node, detected_at, diff, files,"
            + " accept_blocked, blocked) VALUES (?,?,?,?,?,?,?,?)";

    /** Zamjenjuje sve redove vrste {@code kind} (provjera); ostale vrste ostaju. */
    private void replaceKind(String kind, List<Drift> drifts) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement del = c.prepareStatement("DELETE FROM drift WHERE kind = ?");
                    PreparedStatement ins = c.prepareStatement(INSERT)) {
                del.setString(1, kind);
                del.executeUpdate();
                for (Drift d : drifts) {
                    bind(ins, d);
                    ins.executeUpdate();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis drifta nije uspio", e);
        }
    }

    /**
     * Upisuje ili zamjenjuje jedan red (djelomično prihvaćanje, drift Caddyja i noda). Kao prihvaćanje i
     * pregazivanje označava predmet promijenjenim, pa ga provjera koja je počela prije ne prepisuje.
     */
    void store(Drift d) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(INSERT)) {
            bind(ps, d);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis drifta nije uspio", e);
        }
        touch(d.kind(), d.subject());
    }

    private static void bind(PreparedStatement ps, Drift d) throws SQLException {
        ps.setString(1, d.kind());
        ps.setString(2, d.subject());
        ps.setString(3, d.node());
        ps.setString(4, d.detectedAt().toString());
        ps.setString(5, d.diff());
        ps.setString(6, String.join("\n", d.files()));
        ps.setString(7, d.acceptBlocked());
        ps.setString(8, d.blocked().isEmpty() ? null : String.join("\n", d.blocked().entrySet().stream()
                .map(e -> e.getKey() + "\t" + e.getValue().replace('\n', ' ')).toList()));
    }

    private void delete(String kind, String subject) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM drift WHERE kind = ? AND subject = ?")) {
            ps.setString(1, kind);
            ps.setString(2, subject);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje drifta nije uspjelo", e);
        }
        touch(kind, subject);
    }

    private void touch(String kind, String subject) {
        touched.put(key(kind, subject), rowVersion.incrementAndGet());
    }

    private static String key(String kind, String subject) {
        return kind + "/" + subject;
    }
}
