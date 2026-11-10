package net.slavus.spaas.drift;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeFirewall;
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
import net.slavus.spaas.secrets.AgeKeys;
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
    private volatile String lastError;

    @Inject
    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, ServiceBusy busy,
            NodeOps nodeOps, BackupInstaller backupInstaller,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl) {
        this(git, executors, audit, ds, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")),
                new ServiceDeployer(), busy, nodeOps, new CaddyApplier(nodeOps), backupInstaller,
                repoUrl.filter(u -> !u.isBlank()).isPresent());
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

    /** Greške zadnje provjere (hrvatski tekst) ili null. */
    public String lastError() {
        return lastError;
    }

    /**
     * Provjerava sve servise i zamjenjuje sadržaj tablice {@code drift} rezultatom. Za servise koji se nisu
     * mogli provjeriti ostaju stari redovi, a greška ide u {@link #lastError()}.
     */
    public List<Drift> check() {
        return RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            DriftDetector.Result r = DriftDetector.checkAll(state, executors, crypto, identity.get());
            List<Drift> previous = list();
            Map<String, Instant> since = new HashMap<>();
            previous.forEach(d -> since.put(d.service() + "/" + d.node(), d.detectedAt()));
            List<Drift> out = new ArrayList<>();
            for (Drift d : r.drifts()) {
                out.add(new Drift(d.service(), d.node(),
                        since.getOrDefault(d.service() + "/" + d.node(), d.detectedAt()), d.diff()));
            }
            previous.stream().filter(d -> r.errors().containsKey(d.service())).forEach(out::add);
            replaceAll(out);
            lastError = r.errors().isEmpty() ? null : String.join("; ", r.errors().values());
            return out;
        });
    }

    public List<Drift> list() {
        List<Drift> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT service, node, detected_at, diff FROM drift ORDER BY service, node");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Drift(rs.getString(1), rs.getString(2), Instant.parse(rs.getString(3)), rs.getString(4)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje drifta nije uspjelo", e);
        }
        return out;
    }

    /**
     * Datoteke s noda postaju commit u gitu; .env se ponovno šifrira. Prije commita vrijede ista pravila kao
     * za spremanje servisa (ValidationException, ništa se ne commita).
     */
    public void accept(String svc, String user) {
        accept(svc, user, false);
    }

    /**
     * Kao {@link #accept(String, String)}; servis s commitom koji je samo commitan („Samo commitaj“) prihvaća se samo uz
     * {@code revertUnapplied}, jer stanje noda poništava taj commit (inače 422 {@code COMMIT_NOT_APPLIED}).
     */
    public void accept(String svc, String user, boolean revertUnapplied) {
        Optional<String> unapplied = applyState.commitOnly(svc);
        if (unapplied.isPresent() && !revertUnapplied) {
            throw new ValidationException(List.of(new Violation("COMMIT_NOT_APPLIED", null, "Servis " + svc
                    + " ima commit " + unapplied.get().substring(0, Math.min(7, unapplied.get().length()))
                    + " koji je samo commitan i još nije primijenjen; prihvaćanje stanja noda bi ga poništilo."
                    + " Primijeni ga ili izričito potvrdi poništavanje.")));
        }
        acceptNode(svc, user);
        applyState.clearCommitOnly(svc);
    }

    private void acceptNode(String svc, String user) {
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            String oldHead = git.head();
            ClusterState state = ClusterState.load(git);
            ServiceSpec current = requireService(state, svc);
            NodeConfig node = state.nodes().get(current.node());
            if (node == null) {
                throw new IllegalStateException("Node ne postoji u nodes/: " + current.node());
            }
            if (ComposeCmd.isAdopted(current)) {
                acceptAdopted(state, svc, current, node, oldHead, user);
                return;
            }
            String dir = node.basePath() + "/" + svc + "/";

            byte[] compose;
            byte[] appYml;
            byte[] env;
            try (NodeExecutor ex = executors.forNode(current.node())) {
                compose = require(ex, dir + "compose.yml");
                appYml = require(ex, dir + "app.yml");
                env = ex.read(dir + ".env").orElse(new byte[0]);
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

            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.composeYml(svc), compose);
            writes.put(RepoPaths.appYml(svc), appYml);
            EnvFile nodeEnv;
            try {
                nodeEnv = EnvFile.parse(env);
            } catch (EnvFile.InvalidEntryException e) {
                throw ValidationException.envInvalid(e);
            }
            writes.put(RepoPaths.envAge(svc), crypto.encrypt(nodeEnv.serialize(), Recipients.read(git)));

            CommitPush.run(CommitSource.DRIFT, git, oldHead, writes, Set.of(), svc + ": prihvaćena ručna izmjena s " + node.name(), user);
            delete(svc);
            audit.record(user, AUDIT_ACCEPT, svc);
        });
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
        delete(svc);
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
            EdgeCaddyChange.Rendered r = change.render(state, git.read(RepoPaths.caddyfile()).orElse(null),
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
     */
    private void acceptAdopted(ClusterState state, String svc, ServiceSpec spec, NodeConfig node, String oldHead,
            String user) {
        ServiceSpec.Adoption a = spec.adoption();
        Map<String, byte[]> writes = new LinkedHashMap<>();
        Set<String> deletes = new java.util.HashSet<>();
        List<String> recipients = Recipients.read(git);
        Optional<byte[]> env;
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            for (String f : a.composeFiles()) {
                byte[] content = require(ex, a.sourceDir() + "/" + f);
                // doslovne tajne nikad u git kao tekst: takva datoteka ide šifrirana, a druga inačica nestaje
                boolean secret = !ComposeSecrets.literalSecretKeys(content).isEmpty();
                String keep = secret ? RepoPaths.adoptedFileAge(svc, f) : RepoPaths.adoptedFile(svc, f);
                String drop = secret ? RepoPaths.adoptedFile(svc, f) : RepoPaths.adoptedFileAge(svc, f);
                writes.put(keep, secret ? crypto.encrypt(content, recipients) : content);
                if (git.read(drop).isPresent()) deletes.add(drop);
            }
            env = ex.read(a.sourceDir() + "/.env");
        }
        if (env.isPresent()) {
            byte[] plain = EnvFile.parseLenient(env.get()).env().serialize();
            writes.put(RepoPaths.adoptedEnvAge(svc), crypto.encrypt(plain, recipients));
        } else if (git.read(RepoPaths.adoptedEnvAge(svc)).isPresent()) {
            deletes.add(RepoPaths.adoptedEnvAge(svc));
        }
        CommitPush.run(CommitSource.DRIFT, git, oldHead, writes, deletes, svc + ": prihvaćena ručna izmjena s " + node.name(), user);
        delete(svc);
        audit.record(user, AUDIT_ACCEPT, svc);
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

    private void replaceAll(List<Drift> drifts) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement del = c.prepareStatement("DELETE FROM drift");
                    PreparedStatement ins = c.prepareStatement(
                            "INSERT INTO drift(service, node, detected_at, diff) VALUES (?,?,?,?)")) {
                del.executeUpdate();
                for (Drift d : drifts) {
                    ins.setString(1, d.service());
                    ins.setString(2, d.node());
                    ins.setString(3, d.detectedAt().toString());
                    ins.setString(4, d.diff());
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

    private void delete(String svc) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM drift WHERE service = ?")) {
            ps.setString(1, svc);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje drifta nije uspjelo", e);
        }
    }
}
