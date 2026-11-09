package net.slavus.spaas.provision;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Odstupanje noda od profila (spec 13). Svakih 6 h, za svaki node, suha proba skripte pripreme
 * ({@code --check}; nikad primjena) i zapis rezultata u {@code node_profile_drift}:
 * <ul>
 *   <li>node sa skriptom u gitu: ako se {@code /etc/spaas/bootstrap.sha256} (sažetak zadnje primijenjene skripte)
 *       razlikuje od sažetka {@code bootstrap/<n>.sh}, skripta iz gita se prvo uploada u {@value #SCRIPT}</li>
 *   <li>preuzeti server bez skripte u gitu: skripta se iscrtava samo za provjeru
 *       ({@code allowAdopted}; vatrozid odgođen, pa bez koraka firewall) i uploada u {@value #CHECK_SCRIPT}, ne na
 *       mjesto skripte pripreme, da se ne može slučajno pokrenuti cijela</li>
 *   <li>izlaz 0: u skladu; izlaz {@value BootstrapRenderer#CHECK_DIFF_EXIT}: JSON stavke razlika. Stavka koraka
 *       {@code bootstrap} (sažetak skripte) i preskočene stavke ne znače odstupanje: stanje noda je u skladu, samo
 *       cijela nova skripta još nije pokrenuta (npr. nakon promjene ključeva klastera koje je kontroler već upisao)</li>
 *   <li>nedostupan node ili greška skripte: {@code in_sync} NULL s razlogom, nikad "u skladu"</li>
 * </ul>
 * Provjera i ponovna primjena drže zajedničku bravu noda ({@link NodeOps}); zakazana provjera preskače node na kojem
 * radi druga operacija (pokušava opet u sljedećem terminu).
 *
 * <p>Ponovna primjena ({@link #startApply}) je samo za node iz čarobnjaka ({@code origin: spaas}): skripta iz gita,
 * korak SSHD kroz {@link SshdHardening} (reload, nova sesija, povratak; nikad slijepi reload), pa cijela skripta i
 * provjera. Vatrozid poštuje {@code firewallPolicy} (za {@code deferred} skripta nema koraka firewall). Preuzeti
 * server ide kroz postupno ojačavanje (revizija vatrozida, Docker i SELinux).
 */
@ApplicationScoped
public class ProfileDriftService {

    public static final String SCRIPT = ProvisionService.SCRIPT;
    /** Skripta samo za provjeru preuzetog servera bez skripte u gitu. */
    public static final String CHECK_SCRIPT = "/etc/spaas/bootstrap-check.sh";
    public static final String SHA_FILE = "/etc/spaas/bootstrap.sha256";
    static final String STEP_SUMMARY = "bootstrap";
    private static final Duration CHECK_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration SHORT = Duration.ofSeconds(60);
    private static final Duration FULL_RUN = Duration.ofMinutes(60);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(ProfileDriftService.class);

    /** Stavka razlike iz {@code --check}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(String step, String item, String want, String have, boolean skipped) {}

    /**
     * Zadnja provjera: {@code inSync} true/false, ili null kad provjere još nije bilo ili nije uspjela
     * ({@code error}, npr. "nedostupan: ..."). {@code items}: razlike iz zadnje uspjele provjere.
     */
    public record Status(Boolean inSync, String checkedAt, List<Item> items, String error) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final DataSource ds;
    private final NodeOps ops;
    private final Supplier<String> controlKey;
    private final boolean enabled;

    @Inject
    public ProfileDriftService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl) {
        this(git, executors, jobs, audit, ds, ops,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " " + ClusterKeys.CONTROL,
                repoUrl.filter(u -> !u.isBlank()).isPresent());
    }

    public ProfileDriftService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, Supplier<String> controlKey) {
        this(git, executors, jobs, audit, ds, ops, controlKey, true);
    }

    private ProfileDriftService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, Supplier<String> controlKey, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.ds = ds;
        this.ops = ops;
        this.controlKey = controlKey;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 17 */6 * * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (!enabled) return;
        try {
            checkAll();
        } catch (RuntimeException e) {
            LOG.warnf(e, "Provjera odstupanja od profila nije uspjela");
        }
    }

    // ---- provjera ----

    /**
     * Provjera svih nodeova (zakazana): node na kojem radi druga operacija se preskače. Vraća rezultate provjerenih.
     */
    public Map<String, Status> checkAll() {
        Map<String, Status> out = new LinkedHashMap<>();
        for (String node : nodeNames()) {
            try {
                ops.claim(node, "provjera profila");
            } catch (IllegalArgumentException e) {
                LOG.infof("Provjera profila noda %s preskočena: %s", node, e.getMessage());
                continue;
            }
            try {
                out.put(node, check(node));
            } finally {
                ops.release(node);
            }
        }
        return out;
    }

    /** Provjera jednog noda i zapis rezultata; ne uzima bravu (pozivatelj je drži). Nikad ne baca zbog noda. */
    public Status check(String node) {
        return check(node, line -> { });
    }

    private Status check(String name, Consumer<String> log) {
        Status previous = status(name);
        Status result;
        try {
            result = runCheck(name, log);
        } catch (NodeUnavailable e) {
            result = new Status(null, now(), previous.items(), "nedostupan: " + e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnf("Provjera profila noda %s nije uspjela: %s", name, e.getMessage());
            result = new Status(null, now(), previous.items(), "provjera nije uspjela: " + message(e));
        }
        store(name, result);
        return result;
    }

    /** Spajanje na node nije uspjelo. */
    private static final class NodeUnavailable extends RuntimeException {
        NodeUnavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private Status runCheck(String name, Consumer<String> log) {
        record Source(ClusterState state, NodeConfig node, byte[] script) {}
        Source src = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            NodeConfig node = state.nodes().get(name);
            if (node == null) throw new NotFoundException("Node ne postoji: " + name);
            return new Source(state, node, git.read(RepoPaths.bootstrapScript(name)).orElse(null));
        });
        NodeExecutor ex;
        try {
            ex = executors.forNode(name);
        } catch (RuntimeException e) {
            throw new NodeUnavailable(message(e), e);
        }
        try (ex) {
            String path;
            byte[] script;
            if (src.script() != null) {
                path = SCRIPT;
                script = src.script();
                String want = sha256(script);
                String have = ex.read(SHA_FILE).map(b -> new String(b, StandardCharsets.UTF_8).strip()).orElse("");
                if (!want.equals(have)) {
                    upload(ex, path, script);
                    log.accept("skripta iz gita je novija od primijenjene; uploadana u " + path);
                }
            } else {
                // preuzeti server bez skripte u gitu: iscrtava se samo za provjeru (vatrozid odgođen)
                Distro.Family family = src.node().os() != null && src.node().os().family() != null
                        ? Distro.family(src.node()) : osFamily(ex);
                List<String> keys = ClusterKeys.authorizedKeys(git, controlKey.get());
                script = RepoLock.run(() -> BootstrapRenderer.forNode(src.state(), src.node(), family, keys, true))
                        .getBytes(StandardCharsets.UTF_8);
                path = CHECK_SCRIPT;
                upload(ex, path, script);
            }
            ExecResult r = ex.exec("bash " + path + " --check", CHECK_TIMEOUT);
            if (r.exitCode() != 0 && r.exitCode() != BootstrapRenderer.CHECK_DIFF_EXIT) {
                throw new IllegalStateException("skripta je vratila " + r.exitCode() + ": " + SshdHardening.tail(r));
            }
            List<Item> items = parse(r.stdout());
            boolean inSync = items.stream().allMatch(i -> i.skipped() || STEP_SUMMARY.equals(i.step()));
            return new Status(inSync, now(), items, null);
        }
    }

    private static void upload(NodeExecutor ex, String path, byte[] script) {
        ExecResult mk = ex.exec("mkdir -p /etc/spaas && chmod 700 /etc/spaas", SHORT);
        if (!mk.ok()) throw new IllegalStateException("/etc/spaas nije stvoren: " + mk.stderr().strip());
        ex.write(path, script, "700");
    }

    private static Distro.Family osFamily(NodeExecutor ex) {
        ExecResult os = ex.exec("cat /etc/os-release", SHORT);
        if (!os.ok()) throw new IllegalStateException("/etc/os-release nije pročitan: " + os.stderr().strip());
        return Distro.parse(os.stdout()).family();
    }

    static List<Item> parse(String stdout) {
        List<Item> out = new ArrayList<>();
        for (String line : stdout.split("\n")) {
            String l = line.strip();
            if (!l.startsWith("{")) continue;
            try {
                Item i = JSON.readValue(l, Item.class);
                if (i.step() != null) out.add(i);
            } catch (JsonProcessingException e) {
                LOG.debugf("Redak --check nije JSON: %s", l);
            }
        }
        return out;
    }

    // ---- poslovi ----

    /** Suha proba na jednom nodeu kao posao: {@code {jobId}}. */
    public String startCheck(String name, String user) {
        requireNode(name);
        ops.claim(name, "provjera profila");
        try {
            return jobs.start("Provjera profila noda " + name, user, job -> {
                try {
                    checkStep(job, name);
                } finally {
                    ops.release(name);
                }
            });
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
    }

    /** Suha proba na svim nodeovima kao posao, korak po nodeu; zauzeti node je neuspio korak. */
    public String startCheckAll(String user) {
        List<String> nodes = nodeNames();
        return jobs.start("Provjera profila svih nodeova", user, job -> {
            for (String n : nodes) {
                try {
                    ops.claim(n, "provjera profila");
                } catch (IllegalArgumentException e) {
                    job.step("Provjera profila: " + n).fail("preskočeno: " + e.getMessage());
                    continue;
                }
                try {
                    checkStep(job, n);
                } finally {
                    ops.release(n);
                }
            }
        });
    }

    private void checkStep(Job job, String name) {
        JobStep step = job.step("Provjera profila: " + name);
        Status s = check(name, job::log);
        if (s.inSync() == null) {
            step.fail(s.error());
        } else {
            s.items().forEach(i -> job.log(name + ": " + i.step() + " " + i.item() + ": " + i.have() + " → "
                    + i.want()));
            step.ok(summary(s));
        }
    }

    private static String summary(Status s) {
        long diffs = s.items().stream().filter(i -> !i.skipped() && !STEP_SUMMARY.equals(i.step())).count();
        if (Boolean.TRUE.equals(s.inSync())) {
            return "u skladu s profilom" + (s.items().isEmpty() ? "" : " (cijela skripta iz gita još nije pokrenuta)");
        }
        return "odstupa od profila: " + diffs + " razlika";
    }

    /**
     * Ponovna primjena profila na node iz čarobnjaka kao posao: skripta iz gita, sshd preko {@link SshdHardening},
     * cijela skripta i provjera.
     */
    public String startApply(String name, String user) {
        NodeConfig node = requireNode(name);
        if (!node.provisionedBySpaas()) {
            throw new IllegalArgumentException("Node " + name + " je preuzeti server; profil se na njega primjenjuje "
                    + "kroz postupno ojačavanje (korak profile, uz reviziju vatrozida, Dockera i SELinuxa)");
        }
        if (RepoLock.run(() -> git.read(RepoPaths.bootstrapScript(name)).isEmpty())) {
            throw new IllegalArgumentException("Node " + name + " nema skriptu " + RepoPaths.bootstrapScript(name)
                    + " u repou");
        }
        ops.claim(name, "ponovna primjena profila");
        try {
            String id = jobs.start("Ponovna primjena profila na " + name, user, job -> {
                try {
                    apply(job, name, user);
                } finally {
                    ops.release(name);
                }
            });
            audit.record(user, "ponovna primjena profila", name);
            return id;
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
    }

    private void apply(Job job, String name, String user) {
        record Source(byte[] script, Map<String, String> sshd) {}
        Source src;
        JobStep upload = job.step("Skripta iz gita na nodeu (" + SCRIPT + ")");
        try {
            src = RepoLock.run(() -> {
                git.fetchAndFastForward();
                ClusterState state = ClusterState.load(git);
                NodeConfig node = state.nodes().get(name);
                if (node == null) throw new IllegalStateException("Node " + name + " više nije u repou");
                byte[] script = git.read(RepoPaths.bootstrapScript(name)).orElseThrow(() -> new IllegalStateException(
                        RepoPaths.bootstrapScript(name) + " nije u repou"));
                Profile p = ProfileStore.forNode(state, node);
                return new Source(script, p.sshd() == null ? Map.of() : p.sshd());
            });
            try (NodeExecutor ex = executors.forNode(name)) {
                upload(ex, SCRIPT, src.script());
            }
            upload.ok(src.script().length + " B");
        } catch (RuntimeException e) {
            upload.fail(message(e));
            return;
        }
        JobStep sshd = job.step("Ojačavanje sshd-a (reload, nova sesija)");
        try (NodeExecutor old = executors.forNode(name)) {
            SshdHardening.apply(old, () -> executors.forNode(name), ProvisionSteps.stepCommand(BootstrapStep.SSHD),
                    src.sshd(), job::log);
            sshd.ok("drop-in " + SshdHardening.DROPIN + ", nova sesija radi");
        } catch (RuntimeException e) {
            sshd.fail(message(e));
            return;
        }
        JobStep full = job.step("Cijela skripta");
        try (NodeExecutor ex = executors.forNode(name)) {
            ExecResult r = ex.exec(ProvisionSteps.stepCommand(null), FULL_RUN);
            String out = (r.stdout() + "\n" + r.stderr()).strip();
            if (!out.isEmpty()) job.log(out);
            if (!r.ok()) {
                full.fail("izlaz " + r.exitCode() + ": " + SshdHardening.tail(r));
                return;
            }
            full.ok("svi koraci bez greške");
        } catch (RuntimeException e) {
            full.fail(message(e));
            return;
        }
        checkStep(job, name);
    }

    // ---- stanje i pažnja ----

    public Status status(String node) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT checked_at, in_sync, items_json, error "
                        + "FROM node_profile_drift WHERE node = ?")) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return new Status(null, null, List.of(), null);
                int sync = rs.getInt(2);
                Boolean inSync = rs.wasNull() ? null : sync == 1;
                List<Item> items = JSON.readValue(rs.getString(3), new TypeReference<List<Item>>() {});
                return new Status(inSync, rs.getString(1), items, rs.getString(4));
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Čitanje stanja profila noda " + node + " nije uspjelo", e);
        }
    }

    /** Pažnja: node odstupa od profila, ili zadnja provjera nije uspjela (npr. nedostupan). */
    public List<NodeAttention.Issue> attention(String node) {
        Status s = status(node);
        if (s.checkedAt() == null) return List.of();
        if (s.inSync() == null) {
            return List.of(new NodeAttention.Issue("profile-check-failed", "warn",
                    "provjera profila nije uspjela: " + s.error()));
        }
        if (!s.inSync()) {
            return List.of(new NodeAttention.Issue("profile-drift", "warn", "node " + summary(s)));
        }
        return List.of();
    }

    private void store(String node, Status s) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO node_profile_drift(node, checked_at, "
                        + "in_sync, items_json, error) VALUES (?,?,?,?,?)")) {
            ps.setString(1, node);
            ps.setString(2, s.checkedAt());
            if (s.inSync() == null) ps.setNull(3, java.sql.Types.INTEGER);
            else ps.setInt(3, s.inSync() ? 1 : 0);
            ps.setString(4, JSON.writeValueAsString(s.items()));
            ps.setString(5, s.error());
            ps.executeUpdate();
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Zapis stanja profila noda " + node + " nije uspio", e);
        }
    }

    // ---- pomoćno ----

    private List<String> nodeNames() {
        return RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()));
    }

    /** Node iz repoa; neispravno ime 422, nepostojeći node 404. */
    public NodeConfig requireNode(String name) {
        ServiceName.validate(name);
        NodeConfig node = RepoLock.run(() -> ClusterState.load(git).nodes().get(name));
        if (node == null) throw new NotFoundException("Node ne postoji: " + name);
        return node;
    }

    static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
