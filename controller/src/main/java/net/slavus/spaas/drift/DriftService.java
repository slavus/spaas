package net.slavus.spaas.drift;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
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

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final DataSource ds;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final boolean enabled;
    private volatile String lastError;

    @Inject
    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl) {
        this(git, executors, audit, ds, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")),
                new ServiceDeployer(), repoUrl.filter(u -> !u.isBlank()).isPresent());
    }

    public DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer) {
        this(git, executors, audit, ds, crypto, identity, deployer, true);
    }

    private DriftService(GitStore git, NodeExecutors executors, Audit audit, DataSource ds, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.ds = ds;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
        this.enabled = enabled;
    }

    @Scheduled(every = "5m", delayed = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledCheck() {
        if (!enabled) {
            return;
        }
        try {
            check();
            lastError = null;
        } catch (RuntimeException e) {
            lastError = "Provjera drifta nije uspjela: " + e.getMessage();
            LOG.warn(lastError, e);
        }
    }

    /** Greška zadnje zakazane provjere ili null. */
    public String lastError() {
        return lastError;
    }

    /** Provjerava sve servise i zamjenjuje sadržaj tablice {@code drift} rezultatom. */
    public synchronized List<Drift> check() {
        ClusterState state = ClusterState.load(git);
        List<Drift> found = DriftDetector.check(state, executors, crypto, identity.get());
        Map<String, Instant> previous = new HashMap<>();
        list().forEach(d -> previous.put(d.service() + "/" + d.node(), d.detectedAt()));
        List<Drift> out = new ArrayList<>();
        for (Drift d : found) {
            Instant at = previous.getOrDefault(d.service() + "/" + d.node(), d.detectedAt());
            out.add(new Drift(d.service(), d.node(), at, d.diff()));
        }
        replaceAll(out);
        return out;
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

    /** Datoteke s noda postaju commit u gitu; .env se ponovno šifrira. */
    public synchronized void accept(String svc, String user) {
        git.fetchAndFastForward();
        String oldHead = git.head();
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = requireService(state, svc);
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + spec.node());
        }
        String dir = node.basePath() + "/" + svc + "/";

        Map<String, byte[]> writes = new LinkedHashMap<>();
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            writes.put(RepoPaths.composeYml(svc), require(ex, dir + "compose.yml"));
            writes.put(RepoPaths.appYml(svc), require(ex, dir + "app.yml"));
            byte[] env = ex.read(dir + ".env").orElse(new byte[0]);
            writes.put(RepoPaths.envAge(svc), crypto.encrypt(EnvFile.parse(env).serialize(), Recipients.read(git)));
        }

        String message = svc + ": prihvaćena ručna izmjena s " + node.name();
        try {
            git.commit(writes, Set.of(), message, user);
            git.push();
        } catch (PushRejectedException e) {
            git.resetHard(oldHead);
            throw new ConflictException(remoteHeadAfterReset(oldHead));
        } catch (RuntimeException e) {
            git.resetHard(oldHead);
            throw e;
        }
        delete(svc);
        audit.record(user, AUDIT_ACCEPT, svc);
    }

    /** Servis se ponovno primjenjuje iz gita. */
    public synchronized void overwrite(String svc, String user) {
        git.fetchAndFastForward();
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = requireService(state, svc);
        NodeConfig node = state.nodes().get(spec.node());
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
        delete(svc);
        audit.record(user, AUDIT_OVERWRITE, svc);
    }

    private static ServiceSpec requireService(ClusterState state, String svc) {
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new IllegalArgumentException("Servis ne postoji u repou: " + svc);
        }
        return spec;
    }

    private static byte[] require(NodeExecutor ex, String path) {
        return ex.read(path).orElseThrow(() -> new IllegalStateException("Na nodeu nedostaje " + path));
    }

    private String remoteHeadAfterReset(String oldHead) {
        try {
            git.fetchAndFastForward();
            return git.head();
        } catch (RuntimeException e) {
            return oldHead;
        }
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
