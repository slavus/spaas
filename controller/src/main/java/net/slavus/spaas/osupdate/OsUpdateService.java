package net.slavus.spaas.osupdate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.osupdate.RollingUpdate.NodeOutcome;
import net.slavus.spaas.provision.Distro;
import net.slavus.spaas.provision.OsUpdateHints;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Ažuriranja OS-a (spec 13).
 *
 * <p><b>Stanje</b> ({@link OsUpdateStatus}) se čita svakih 6 h i na zahtjev, samo čitanjem: na RHEL obitelji
 * {@code dnf check-update --refresh}, {@code updateinfo --security}, {@code needs-restarting -r}; na Debianu
 * {@code apt-get update} (osvježava samo popise paketa) i {@code apt list --upgradable}. Nikad se ništa ne nadograđuje
 * izvan izričitog posla. Rezultat je u {@code node_os_status}; neuspjela provjera čuva zadnje uspjelo stanje uz
 * grešku. Stanje daje i pažnju "sigurnosna ažuriranja"/"treba restart" ({@link OsUpdateHints}).
 *
 * <p><b>Ažuriranje noda</b> (posao, drži bravu noda {@link NodeOps}):
 * <ol>
 *   <li>snimka kontejnera koji rade, po servisu na nodeu (s njom se poslije uspoređuje health check)</li>
 *   <li>opcionalni backup usklađenih servisa s backupom ({@code BackupStatusService.run}), uz čekanje kraja; neuspjeh
 *       zaustavlja node prije nadogradnje. Neusklađeni preuzeti servis nema skriptu backupa i javlja se kao
 *       preskočen.</li>
 *   <li>Docker: ako {@code live-restore} na nodeu nije uključen, nadogradnja paketa Dockera restartala bi dockerd i
 *       sve kontejnere. Tada se paketi Dockera zadržavaju ({@code dnf --exclude}, na Debianu {@code apt-mark hold}
 *       samo za vrijeme posla) i posao to javlja, osim ako zahtjev izričito kaže {@code dockerRestart: true}.</li>
 *   <li>neinteraktivna nadogradnja ({@code dnf -y upgrade --refresh}, odnosno {@code apt-get full-upgrade} s
 *       {@code --force-confdef/--force-confold} i {@code NEEDRESTART_MODE=l}, da needrestart sam ne restarta
 *       servise)</li>
 *   <li>restart po {@link RebootPolicy}: {@code nohup sh -c 'sleep 2; systemctl reboot'} da se SSH naredba vrati</li>
 *   <li>nakon restarta: čekanje SSH-a (do 10 min, svakih 10 s, uvijek nova veza sa strogom provjerom host ključa)
 *       dok se {@code boot_id} ne promijeni, pa WireGuard handshake s edgeom noviji od restarta (do 3 min; edge
 *       provjerava samo da sučelje wg0 postoji)</li>
 *   <li>health check: kontejneri koji su radili prije moraju opet raditi (i biti zdravi ako imaju health check),
 *       {@link ServiceDeployer#waitReady}; na edgeu i spaas Caddy</li>
 *   <li>novo stanje ažuriranja</li>
 * </ol>
 *
 * <p><b>Zadano</b> za preuzeti server (nije {@code origin: spaas}): backup uključen i politika restarta {@code never},
 * osim ako zahtjev izričito kaže drugačije. Za node iz čarobnjaka: bez backupa, politika {@code if-needed}.
 */
@ApplicationScoped
public class OsUpdateService implements OsUpdateHints {

    static final String BOOT_ID = "cat /proc/sys/kernel/random/boot_id";
    static final String REBOOT = "nohup sh -c 'sleep 2; systemctl reboot' >/dev/null 2>&1 &";
    static final String LIVE_RESTORE = "docker info --format '{{.LiveRestoreEnabled}}'";
    static final String KERNEL = "uname -r";
    /** Vrijeme zadnjeg pokretanja u epoch sekundama (neovisno o vremenskoj zoni, za razliku od {@code uptime -s}). */
    static final String BOOT_TIME = "awk '/^btime/{print $2}' /proc/stat";
    static final String DNF_CHECK = "LC_ALL=C dnf -q check-update --refresh";
    static final String DNF_SECURITY = "LC_ALL=C dnf -q updateinfo list --security";
    static final String DNF_REPOS = "LC_ALL=C dnf -q repolist --enabled";
    static final String RPM_QA = "rpm -qa --qf '%{NAME}.%{ARCH} %|EPOCH?{%{EPOCH}:}:{}|%{VERSION}-%{RELEASE}\\n'";
    static final String DNF_NEEDS_RESTARTING = "LC_ALL=C dnf -q needs-restarting -r";
    static final String NEWEST_KERNEL = "rpm -q kernel --qf '%{VERSION}-%{RELEASE}.%{ARCH}\\n' | sort -V | tail -n 1";
    static final String APT_UPDATE = "LC_ALL=C apt-get update -q";
    static final String APT_UPGRADABLE = "LC_ALL=C apt list --upgradable 2>/dev/null";
    static final String APT_POLICY = "LC_ALL=C apt-cache policy";
    static final String DEB_REBOOT_REQUIRED = "test -f /var/run/reboot-required";
    static final String DNF_UPGRADE = "LC_ALL=C dnf -y upgrade --refresh";
    /** {@code DPkg::Lock::Timeout}: čeka bravu dpkg-a (npr. unattended-upgrades) umjesto da odmah padne. */
    static final String APT_UPGRADE = "export LC_ALL=C DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l; "
            + "apt-get -o DPkg::Lock::Timeout=600 update -q && apt-get -y -q -o DPkg::Lock::Timeout=600 "
            + "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold full-upgrade";
    /** Paketi čija nadogradnja restarta dockerd ili containerd. */
    static final List<String> DOCKER_PACKAGES = List.of("docker-ce", "docker-ce-cli", "containerd.io",
            "docker-ce-rootless-extras", "docker.io", "containerd", "moby-engine");
    static final String WG_UP = "ip link show dev wg0";

    static final Duration SSH_TIMEOUT = Duration.ofMinutes(10);
    static final Duration HANDSHAKE_TIMEOUT = Duration.ofMinutes(3);
    static final Duration POLL = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofSeconds(60);
    private static final Duration CHECK = Duration.ofMinutes(10);
    private static final Duration UPGRADE = Duration.ofMinutes(60);
    private static final Duration BACKUP_WAIT = Duration.ofHours(7);
    private static final ObjectMapper JSON = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private static final Logger LOG = Logger.getLogger(OsUpdateService.class);

    /** Zahtjev za ažuriranje jednog noda; null polja znače zadano (vidi opis klase). */
    public record UpdateRequest(Boolean backup, String reboot, Boolean dockerRestart) {}

    /** Postupno ažuriranje: nodeovi, zajedničke opcije i {@code parallel} (1, 2 ili 4; zadano 1). */
    public record RollingRequest(List<String> nodes, Boolean backup, String reboot, Integer parallel,
            Boolean dockerRestart) {}

    /** Zadnje uspjelo stanje (ili null) i greška zadnje provjere (null ako je uspjela). */
    public record View(OsUpdateStatus status, String error, Instant errorAt) {}

    /** Pokretanje backupa servisa kao posla; vraća id posla ({@code BackupStatusService.run}). */
    @FunctionalInterface
    public interface Backups {
        String start(String svc, String user);
    }

    /** Starost zadnjeg WG handshakea noda s edgeom ({@code WireguardService.handshakeAge}). */
    @FunctionalInterface
    public interface Handshakes {
        Optional<Duration> age(String node);
    }

    /** Opcije ažuriranja jednog noda nakon zadanih vrijednosti; {@code window} samo za politiku window. */
    record Options(boolean backup, RebootPolicy reboot, RebootPolicy.Occurrence window, boolean dockerRestart) {}

    /** Node i njegovi servisi iz jedne snimke repoa. */
    private record Target(NodeConfig node, boolean rhel, boolean edge, boolean wgPeer, List<ServiceSpec> services,
            String caddyRoot) {}

    /** Poslana naredba restarta: trenutak i {@code boot_id} prije (novi boot_id znači da se node restartao). */
    private record Reboot(Instant at, String bootIdBefore) {}

    /** Korak nije uspio; {@code service} je servis koji nije prošao health check. */
    private static final class NodeFailure extends RuntimeException {
        final String service;

        NodeFailure(String service, String message) {
            super(message);
            this.service = service;
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final DataSource ds;
    private final NodeOps ops;
    private final Backups backups;
    private final Handshakes handshakes;
    private final ServiceDeployer deployer;
    private final Supplier<Instant> clock;
    private final ServiceDeployer.Sleeper sleeper;
    private final boolean enabled;

    @Inject
    public OsUpdateService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, BackupStatusService backupStatus, WireguardService wireguard,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl) {
        this(git, executors, jobs, audit, ds, ops, backupStatus::run, wireguard::handshakeAge,
                new ServiceDeployer(OsUpdateService::realSleep, Duration.ofSeconds(5), Duration.ofMinutes(5)),
                Instant::now, OsUpdateService::realSleep, repoUrl.filter(u -> !u.isBlank()).isPresent());
    }

    public OsUpdateService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, Backups backups, Handshakes handshakes, ServiceDeployer deployer, Supplier<Instant> clock,
            ServiceDeployer.Sleeper sleeper, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.ds = ds;
        this.ops = ops;
        this.backups = backups;
        this.handshakes = handshakes;
        this.deployer = deployer;
        this.clock = clock;
        this.sleeper = sleeper;
        this.enabled = enabled;
    }

    private static void realSleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Čekanje prekinuto", e);
        }
    }

    // ---- stanje ----

    @Scheduled(cron = "0 37 */6 * * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (!enabled) return;
        for (String node : nodeNames()) {
            try {
                ops.claim(node, "provjera ažuriranja OS-a");
            } catch (IllegalArgumentException e) {
                LOG.infof("Provjera ažuriranja noda %s preskočena: %s", node, e.getMessage());
                continue;
            }
            try {
                refresh(node);
            } catch (RuntimeException e) {
                LOG.warnf("Provjera ažuriranja noda %s nije uspjela: %s", node, message(e));
            } finally {
                ops.release(node);
            }
        }
    }

    /** Provjera kao posao (drži bravu noda): {@code {jobId}}. */
    public String startCheck(String node, String user) {
        requireNode(node);
        ops.claim(node, "provjera ažuriranja OS-a");
        try {
            return jobs.start("Provjera ažuriranja OS-a: " + node, user, job -> {
                try {
                    JobStep s = job.step("Provjera ažuriranja: " + node);
                    try {
                        s.ok(summary(refresh(node)));
                    } catch (RuntimeException e) {
                        s.fail(message(e));
                    }
                } finally {
                    ops.release(node);
                }
            });
        } catch (RuntimeException e) {
            ops.release(node);
            throw e;
        }
    }

    /** Čita stanje s noda i zapisuje ga; greška se zapisuje uz zadnje uspjelo stanje i baca dalje. */
    OsUpdateStatus refresh(String node) {
        try {
            OsUpdateStatus s = collect(node);
            store(node, s, null);
            return s;
        } catch (RuntimeException e) {
            store(node, null, message(e));
            throw e;
        }
    }

    private OsUpdateStatus collect(String name) {
        Target t = target(name);
        try (NodeExecutor ex = executors.forNode(name)) {
            OsUpdateStatus.Packages packages;
            List<String> repos;
            if (t.rhel()) {
                ExecResult check = ex.exec(DNF_CHECK, CHECK);
                if (check.exitCode() != 0 && check.exitCode() != 100) {
                    throw new IllegalStateException("dnf check-update je vratio " + check.exitCode() + ": "
                            + tail(check));
                }
                ExecResult sec = must(ex, DNF_SECURITY, CHECK);
                ExecResult qa = must(ex, RPM_QA, SHORT);
                packages = OsUpdateStatus.dnf(check.exitCode() == 100 ? check.stdout() : "", sec.stdout(),
                        qa.stdout());
                repos = OsUpdateStatus.dnfRepos(must(ex, DNF_REPOS, SHORT).stdout());
            } else {
                must(ex, APT_UPDATE, CHECK);
                packages = OsUpdateStatus.apt(must(ex, APT_UPGRADABLE, SHORT).stdout());
                repos = OsUpdateStatus.aptRepos(must(ex, APT_POLICY, SHORT).stdout());
            }
            String kernel = must(ex, KERNEL, SHORT).stdout().strip();
            Instant lastBoot = parseBootTime(must(ex, BOOT_TIME, SHORT).stdout());
            boolean reboot = rebootRequired(ex, t.rhel(), kernel);
            List<OsUpdateStatus.PackageUpdate> list = OsUpdateStatus.sorted(packages.list());
            return new OsUpdateStatus(name, list.size(), packages.security(), reboot, kernel, lastBoot, repos,
                    now(), list);
        }
    }

    private static Instant parseBootTime(String out) {
        try {
            return Instant.ofEpochSecond(Long.parseLong(out.strip()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Treba li restart: {@code needs-restarting -r} (bez dodatka: najnoviji instalirani kernel), ili Debian datoteka. */
    private static boolean rebootRequired(NodeExecutor ex, boolean rhel, String runningKernel) {
        if (!rhel) {
            return ex.exec(DEB_REBOOT_REQUIRED, SHORT).exitCode() == 0;
        }
        ExecResult r = ex.exec(DNF_NEEDS_RESTARTING, SHORT);
        Boolean b = OsUpdateStatus.needsRestarting(r.exitCode(), r.stdout() + r.stderr());
        if (b != null) return b;
        String newest = must(ex, NEWEST_KERNEL, SHORT).stdout().strip();
        String running = runningKernel != null ? runningKernel : must(ex, KERNEL, SHORT).stdout().strip();
        return !newest.isEmpty() && !newest.equals(running);
    }

    /** Zadnje uspjelo stanje i greška zadnje provjere. */
    public View status(String node) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT status_json, error, error_at FROM node_os_status "
                        + "WHERE node = ?")) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return new View(null, null, null);
                String json = rs.getString(1);
                OsUpdateStatus s = json == null ? null : JSON.readValue(json, OsUpdateStatus.class);
                String at = rs.getString(3);
                return new View(s, rs.getString(2), at == null ? null : Instant.parse(at));
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Čitanje stanja ažuriranja noda " + node + " nije uspjelo", e);
        }
    }

    @Override
    public Optional<Hint> hint(String node) {
        OsUpdateStatus s = status(node).status();
        return s == null ? Optional.empty() : Optional.of(new Hint(s.security(), s.rebootRequired()));
    }

    /** Zapis: novo stanje briše grešku; greška ({@code status} null) čuva zadnje uspjelo stanje. */
    private void store(String node, OsUpdateStatus s, String error) {
        try (Connection c = ds.getConnection()) {
            if (s != null) {
                try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO node_os_status(node, "
                        + "checked_at, status_json, error, error_at) VALUES (?,?,?,NULL,NULL)")) {
                    ps.setString(1, node);
                    ps.setString(2, s.checkedAt().toString());
                    ps.setString(3, JSON.writeValueAsString(s));
                    ps.executeUpdate();
                }
            } else {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO node_os_status(node, error, error_at) "
                        + "VALUES (?,?,?) ON CONFLICT(node) DO UPDATE SET error = excluded.error, "
                        + "error_at = excluded.error_at")) {
                    ps.setString(1, node);
                    ps.setString(2, error);
                    ps.setString(3, now().toString());
                    ps.executeUpdate();
                }
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Zapis stanja ažuriranja noda " + node + " nije uspio", e);
        }
    }

    private static String summary(OsUpdateStatus s) {
        return s.available() + " ažuriranja, od toga " + s.security() + " sigurnosnih"
                + (s.rebootRequired() ? "; treba restart" : "");
    }

    // ---- poslovi ----

    /** Ažuriranje jednog noda kao posao: {@code {jobId}}. */
    public String startUpdate(String node, UpdateRequest req, String user) {
        UpdateRequest r = req == null ? new UpdateRequest(null, null, null) : req;
        Options o = options(requireNode(node), r.backup(), RebootPolicy.parse(r.reboot()), r.dockerRestart());
        ops.claim(node, "ažuriranje OS-a");
        try {
            String id = jobs.start("Ažuriranje OS-a: " + node, user, job -> {
                try {
                    update(job, node, o, "", user);
                } finally {
                    ops.release(node);
                }
            });
            audit.record(user, "ažuriranje OS-a", node + " (backup " + o.backup() + ", restart "
                    + o.reboot().value() + ")");
            return id;
        } catch (RuntimeException e) {
            ops.release(node);
            throw e;
        }
    }

    /** Samo restart noda, s istim čekanjem SSH-a i WG-a i health checkom: {@code {jobId}}. */
    public String startReboot(String node, String user) {
        requireNode(node);
        ops.claim(node, "restart noda");
        try {
            String id = jobs.start("Restart noda " + node, user, job -> {
                try {
                    reboot(job, node);
                } finally {
                    ops.release(node);
                }
            });
            audit.record(user, "restart noda", node);
            return id;
        } catch (RuntimeException e) {
            ops.release(node);
            throw e;
        }
    }

    /** Postupno ažuriranje više nodeova: {@code {jobId}}. Brava se uzima za svaki node tek kad dođe na red. */
    public String startRolling(RollingRequest req, String user) {
        if (req == null || req.nodes() == null || req.nodes().isEmpty()) {
            throw new IllegalArgumentException("Nedostaje popis nodeova");
        }
        List<String> nodes = List.copyOf(new LinkedHashSet<>(req.nodes()));
        int parallel = req.parallel() == null ? 1 : req.parallel();
        RebootPolicy policy = RebootPolicy.parse(req.reboot());
        record Plan(String edge, Set<String> withServices, Map<String, Options> options) {}
        Plan p = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            Map<String, Options> opts = new LinkedHashMap<>();
            for (String n : nodes) {
                ServiceName.validate(n);
                NodeConfig node = state.nodes().get(n);
                if (node == null) throw new NotFoundException("Node ne postoji: " + n);
                opts.put(n, options(node, req.backup(), policy, req.dockerRestart()));
            }
            Set<String> with = new LinkedHashSet<>();
            state.services().values().forEach(s -> with.add(s.node()));
            return new Plan(state.cluster().edgeNode(), with, opts);
        });
        for (String n : nodes) {
            ops.busy(n).ifPresent(what -> {
                throw new IllegalArgumentException("Na nodeu " + n + " već radi: " + what);
            });
        }
        List<List<String>> batches = RollingUpdate.plan(nodes, p.withServices(), p.edge(), parallel);
        String id = jobs.start("Postupno ažuriranje OS-a: " + String.join(", ", nodes), user, job ->
                RollingUpdate.run(job, batches, n -> {
                    try {
                        ops.claim(n, "postupno ažuriranje OS-a");
                    } catch (IllegalArgumentException e) {
                        job.step(n + ": ažuriranje").fail(e.getMessage());
                        return NodeOutcome.failed(n, null, e.getMessage());
                    }
                    try {
                        return update(job, n, p.options().get(n), n + ": ", user);
                    } finally {
                        ops.release(n);
                    }
                }));
        audit.record(user, "postupno ažuriranje OS-a", String.join(", ", nodes) + " (parallel " + parallel + ")");
        return id;
    }

    /** Zadane vrijednosti: preuzeti server ima backup i politiku never, node iz čarobnjaka if-needed bez backupa. */
    private Options options(NodeConfig node, Boolean backup, RebootPolicy reboot, Boolean dockerRestart) {
        boolean adopted = !node.provisionedBySpaas();
        RebootPolicy policy = reboot != null ? reboot : adopted ? RebootPolicy.NEVER : RebootPolicy.IF_NEEDED;
        RebootPolicy.Occurrence window = null;
        if (policy == RebootPolicy.WINDOW) {
            String w = node.updates() == null ? null : node.updates().window();
            if (w == null || w.isBlank()) {
                throw new IllegalArgumentException("Node " + node.name() + " nema prozor ažuriranja (nodes/"
                        + node.name() + ".yml updates.window, npr. \"Sun 03:00-05:00\")");
            }
            window = RebootPolicy.Window.parse(w).next(clock.get());
        }
        return new Options(backup != null ? backup : adopted, policy, window, Boolean.TRUE.equals(dockerRestart));
    }

    // ---- ažuriranje noda ----

    /** Ažuriranje jednog noda; pozivatelj drži bravu. Ne baca zbog noda: neuspjeh je neuspio korak i ishod. */
    NodeOutcome update(Job job, String name, Options o, String prefix, String user) {
        try {
            Target t = target(name);
            Map<String, List<String>> running = snapshot(job, t, prefix);
            if (o.backup()) backup(job, t, prefix, user);
            JobStep rebootStep;
            boolean required;
            try (NodeExecutor ex = executors.forNode(name)) {
                List<String> held = dockerHold(job, ex, t, o, prefix);
                upgrade(job, ex, t, held, prefix);
                rebootStep = job.step(prefix + "Restart (politika " + o.reboot().value() + ")");
                required = guarded(rebootStep, () -> rebootRequired(ex, t.rhel(), null));
            }
            // čekanje prozora bez otvorene SSH veze; restart kroz novu vezu
            if (rebootWanted(job, rebootStep, required, o, prefix)) {
                Reboot reboot;
                try (NodeExecutor ex = executors.forNode(name)) {
                    reboot = issueReboot(job, ex, prefix);
                }
                waitAfterReboot(job, t, reboot, prefix);
            }
            healthCheck(job, t, running, prefix);
            refreshStep(job, name, prefix);
            return NodeOutcome.ok(name);
        } catch (NodeFailure e) {
            return NodeOutcome.failed(name, e.service, e.getMessage());
        } catch (RuntimeException e) {
            job.step(prefix + "Ažuriranje").fail(message(e));
            return NodeOutcome.failed(name, null, message(e));
        }
    }

    private void reboot(Job job, String name) {
        Target t;
        try {
            t = target(name);
        } catch (RuntimeException e) {
            job.step("Node " + name).fail(message(e));
            return;
        }
        try {
            Map<String, List<String>> running = snapshot(job, t, "");
            Reboot reboot;
            try (NodeExecutor ex = executors.forNode(name)) {
                reboot = issueReboot(job, ex, "");
            } catch (NodeFailure e) {
                throw e;
            } catch (RuntimeException e) {
                throw fail(job.step("Restart noda"), null, message(e));
            }
            waitAfterReboot(job, t, reboot, "");
            healthCheck(job, t, running, "");
            refreshStep(job, name, "");
        } catch (NodeFailure e) {
            LOG.infof("Restart noda %s nije uspio: %s", name, e.getMessage());
        }
    }

    /** Kontejneri koji rade, po servisu na nodeu (prazno: servis nije radio, health check ga preskače). */
    private Map<String, List<String>> snapshot(Job job, Target t, String prefix) {
        JobStep s = job.step(prefix + "Servisi prije ažuriranja");
        Map<String, List<String>> out = new LinkedHashMap<>();
        try (NodeExecutor ex = executors.forNode(t.node().name())) {
            for (ServiceSpec svc : t.services()) {
                ExecResult r = ex.exec(composeCmd(t, svc) + " ps --format json", SHORT);
                if (!r.ok()) throw new NodeFailure(svc.name(), "docker compose ps servisa " + svc.name()
                        + " nije uspio: " + tail(r));
                out.put(svc.name(), ServiceDeployer.running(r.stdout()));
            }
        } catch (NodeFailure e) {
            s.fail(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            throw fail(s, null, message(e));
        }
        List<String> parts = new ArrayList<>();
        out.forEach((svc, c) -> parts.add(svc + " (" + c.size() + ")"));
        s.ok(parts.isEmpty() ? "na nodeu nema servisa" : "rade: " + String.join(", ", parts));
        return out;
    }

    private void backup(Job job, Target t, String prefix, String user) {
        for (ServiceSpec svc : t.services()) {
            JobStep s = job.step(prefix + "Backup: " + svc.name());
            if (!svc.isManaged()) {
                s.ok("preskočeno: servis nije usklađen i nema skriptu backupa");
                continue;
            }
            if (svc.backup() == null) {
                s.ok("preskočeno: servis nema backup");
                continue;
            }
            String id;
            try {
                id = backups.start(svc.name(), user);
            } catch (RuntimeException e) {
                throw fail(s, svc.name(), "backup nije pokrenut: " + message(e));
            }
            Job b = jobs.get(id).orElseThrow(() -> fail(s, svc.name(), "posao backupa " + id + " nije pronađen"));
            if (!b.await(BACKUP_WAIT)) throw fail(s, svc.name(), "backup nije završio u " + BACKUP_WAIT.toHours() + " h");
            if (!Job.OK.equals(b.status())) {
                throw fail(s, svc.name(), "backup nije uspio (posao " + id + ", " + b.status() + "); ažuriranje noda "
                        + "nije pokrenuto");
            }
            s.ok("posao " + id);
        }
    }

    /**
     * Paketi Dockera koje treba zadržati: kad {@code live-restore} nije uključen i zahtjev ne kaže
     * {@code dockerRestart}. Na Debianu se zadržavaju {@code apt-mark hold} (samo instalirani i oni koji već nisu
     * zadržani, da se poslije otpuste samo oni); vraća popis tako zadržanih (na RHEL-u paketi za {@code --exclude}).
     */
    private List<String> dockerHold(Job job, NodeExecutor ex, Target t, Options o, String prefix) {
        ExecResult info = ex.exec(LIVE_RESTORE, SHORT);
        if (!info.ok()) return List.of(); // nema Dockera
        if (info.stdout().strip().equals("true")) return List.of();
        JobStep s = job.step(prefix + "Docker bez live-restore");
        if (o.dockerRestart()) {
            s.ok("UPOZORENJE: live-restore nije uključen; nadogradnja Dockera restartat će dockerd i sve kontejnere "
                    + "(izričito potvrđeno)");
            return List.of();
        }
        if (t.rhel()) {
            s.ok("UPOZORENJE: live-restore nije uključen; paketi Dockera se ne nadograđuju (--exclude). Za nadogradnju "
                    + "Dockera uključi live-restore ili pokreni ažuriranje s dockerRestart");
            return DOCKER_PACKAGES;
        }
        String script = "held=$(apt-mark showhold); for p in " + String.join(" ", DOCKER_PACKAGES) + "; do "
                + "dpkg-query -W -f='${Status}' \"$p\" 2>/dev/null | grep -q 'install ok installed' || continue; "
                + "printf '%s\\n' \"$held\" | grep -qx \"$p\" && continue; apt-mark hold \"$p\" >/dev/null && echo \"$p\"; "
                + "done";
        ExecResult r = guarded(s, () -> ex.exec("bash -c " + ComposeCmd.quote(script), SHORT));
        if (!r.ok()) throw fail(s, null, "paketi Dockera nisu zadržani: " + tail(r));
        List<String> held = r.stdout().lines().map(String::strip).filter(l -> DOCKER_PACKAGES.contains(l)).toList();
        s.ok("UPOZORENJE: live-restore nije uključen; paketi Dockera zadržani za vrijeme ažuriranja (apt-mark hold: "
                + (held.isEmpty() ? "nijedan" : String.join(", ", held)) + "). Za nadogradnju Dockera uključi "
                + "live-restore ili pokreni ažuriranje s dockerRestart");
        return held;
    }

    private void upgrade(Job job, NodeExecutor ex, Target t, List<String> held, String prefix) {
        boolean rhel = t.rhel();
        JobStep s = job.step(prefix + "Nadogradnja paketa (" + (rhel ? "dnf" : "apt") + ")");
        String cmd = rhel ? DNF_UPGRADE + String.join("", held.stream().map(p -> " --exclude=" + p).toList())
                : "bash -c " + ComposeCmd.quote(APT_UPGRADE);
        ExecResult r;
        try {
            r = guarded(s, () -> ex.exec(cmd, UPGRADE));
        } finally {
            if (!rhel && !held.isEmpty()) unhold(job, ex, held, prefix);
        }
        String out = (r.stdout() + "\n" + r.stderr()).strip();
        if (!out.isEmpty()) job.log(lastLines(out, 40));
        if (!r.ok()) throw fail(s, null, "nadogradnja je vratila " + r.exitCode() + ": " + tail(r));
        s.ok("gotovo");
    }

    private static void unhold(Job job, NodeExecutor ex, List<String> held, String prefix) {
        String cmd = "apt-mark unhold " + String.join(" ", held);
        try {
            ExecResult u = ex.exec(cmd, SHORT);
            if (!u.ok()) job.log(prefix + "UPOZORENJE: '" + cmd + "' nije uspio: " + tail(u) + "; pokreni ga ručno");
        } catch (RuntimeException e) {
            job.log(prefix + "UPOZORENJE: '" + cmd + "' nije uspio: " + message(e) + "; pokreni ga ručno");
        }
    }

    /**
     * Odluka o restartu po politici; završava korak {@code s}. Za politiku window čeka početak odabranog prozora, a
     * ako je prozor istekao, restart se preskače i javlja.
     */
    private boolean rebootWanted(Job job, JobStep s, boolean required, Options o, String prefix) {
        if (o.reboot() == RebootPolicy.NEVER) {
            s.ok(required ? "preskočen (politika never); restart TREBA, pokreni ga ručno ili kasnije"
                    : "preskočen (politika never); restart ne treba");
            return false;
        }
        if (!required) {
            s.ok("restart ne treba");
            return false;
        }
        if (o.reboot() == RebootPolicy.WINDOW) {
            RebootPolicy.Occurrence w = o.window();
            Instant now = clock.get();
            if (now.isBefore(w.start())) {
                job.log(prefix + "restart čeka prozor " + w.start() + " – " + w.end() + " (UTC)");
                sleeper.sleep(Duration.between(now, w.start()));
            }
            now = clock.get();
            if (!w.contains(now)) {
                s.ok("PRESKOČEN: prozor " + w.start() + " – " + w.end() + " (UTC) je istekao; restart treba");
                job.log(prefix + "restart preskočen: prozor je istekao");
                return false;
            }
        }
        s.ok("restart treba");
        return true;
    }

    private Reboot issueReboot(Job job, NodeExecutor ex, String prefix) {
        JobStep s = job.step(prefix + "Restart noda");
        String before = guarded(s, () -> bootId(ex));
        if (before.isEmpty()) throw fail(s, null, "boot_id noda nije pročitan");
        Instant at = clock.get();
        ExecResult r = guarded(s, () -> ex.exec(REBOOT, SHORT));
        if (!r.ok()) throw fail(s, null, "naredba restarta nije uspjela: " + tail(r));
        s.ok("naredba poslana (boot_id " + before + ")");
        return new Reboot(at, before);
    }

    private static String bootId(NodeExecutor ex) {
        ExecResult r = ex.exec(BOOT_ID, SHORT);
        return r.ok() ? r.stdout().strip() : "";
    }

    /** SSH (nova veza, novi boot_id), pa WireGuard; na edgeu samo sučelje wg0. */
    private void waitAfterReboot(Job job, Target t, Reboot reboot, String prefix) {
        String name = t.node().name();
        String before = reboot.bootIdBefore();
        Instant rebootAt = reboot.at();
        JobStep s = job.step(prefix + "Čekanje SSH-a (do " + SSH_TIMEOUT.toMinutes() + " min)");
        Instant deadline = rebootAt.plus(SSH_TIMEOUT);
        String last = "node se još nije restartao";
        while (true) {
            sleeper.sleep(POLL);
            try (NodeExecutor fresh = executors.forNode(name)) {
                String id = bootId(fresh);
                if (!id.isEmpty() && !id.equals(before)) {
                    s.ok("node je ponovno dostupan nakon " + Duration.between(rebootAt, clock.get()).toSeconds()
                            + " s");
                    break;
                }
                last = id.isEmpty() ? "boot_id nije pročitan" : "node se još nije restartao";
            } catch (HostKeyMismatchException e) {
                throw fail(s, null, "host ključ noda se promijenio nakon restarta; spajanje odbijeno: " + message(e));
            } catch (RuntimeException e) {
                last = message(e);
            }
            if (!clock.get().isBefore(deadline)) {
                throw fail(s, null, "node nije dostupan preko SSH-a " + SSH_TIMEOUT.toMinutes()
                        + " min nakon restarta (" + last + "); provjeri konzolu noda");
            }
        }
        if (t.edge()) {
            if (!t.wgPeer()) return;
            JobStep w = job.step(prefix + "WireGuard sučelje na edgeu");
            try (NodeExecutor fresh = executors.forNode(name)) {
                ExecResult r = fresh.exec(WG_UP, SHORT);
                if (!r.ok()) throw fail(w, null, "sučelje wg0 na edgeu ne postoji nakon restarta: " + tail(r));
            } catch (NodeFailure e) {
                throw e;
            } catch (RuntimeException e) {
                throw fail(w, null, message(e));
            }
            w.ok("wg0 radi");
            return;
        }
        if (!t.wgPeer()) return;
        JobStep w = job.step(prefix + "WireGuard handshake s edgeom (do " + HANDSHAKE_TIMEOUT.toMinutes() + " min)");
        Instant wgDeadline = clock.get().plus(HANDSHAKE_TIMEOUT);
        String lastWg = "nema handshakea";
        while (true) {
            try {
                Optional<Duration> age = handshakes.age(name);
                Instant now = clock.get();
                if (age.isPresent() && age.get().compareTo(HANDSHAKE_TIMEOUT) < 0
                        && now.minus(age.get()).isAfter(rebootAt)) {
                    w.ok("zadnji handshake prije " + age.get().toSeconds() + " s");
                    return;
                }
                lastWg = age.map(a -> "zadnji handshake prije " + a.toSeconds() + " s (prije restarta)")
                        .orElse("nema handshakea");
            } catch (RuntimeException e) {
                lastWg = message(e);
            }
            if (!clock.get().isBefore(wgDeadline)) {
                throw fail(w, null, "nema WireGuard handshakea s edgeom " + HANDSHAKE_TIMEOUT.toMinutes()
                        + " min nakon restarta (" + lastWg + ")");
            }
            sleeper.sleep(POLL);
        }
    }

    /** Kontejneri koji su radili prije moraju opet raditi; na edgeu i spaas Caddy. */
    private void healthCheck(Job job, Target t, Map<String, List<String>> running, String prefix) {
        try (NodeExecutor ex = executors.forNode(t.node().name())) {
            for (ServiceSpec svc : t.services()) {
                List<String> expected = running.getOrDefault(svc.name(), List.of());
                JobStep s = job.step(prefix + "Health check: " + svc.name());
                if (expected.isEmpty()) {
                    s.ok("preskočeno: servis nije radio prije ažuriranja");
                    continue;
                }
                DeployResult r = guarded(s, () -> deployer.waitReady(ex, composeCmd(t, svc), expected));
                if (!r.ok()) throw fail(s, svc.name(), "servis " + svc.name() + " nije prošao health check: "
                        + r.error());
                s.ok("rade: " + String.join(", ", expected));
            }
            if (t.caddyRoot() != null && ex.read(t.caddyRoot() + "/compose.yml").isPresent()) {
                JobStep s = job.step(prefix + "Health check: Caddy");
                DeployResult r = deployer.waitReady(ex, "docker compose -f "
                        + ComposeCmd.quote(t.caddyRoot() + "/compose.yml"), List.of("caddy"));
                if (!r.ok()) throw fail(s, "caddy", "Caddy na edgeu ne radi: " + r.error());
                s.ok("caddy radi");
            }
        } catch (NodeFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw fail(job.step(prefix + "Health check"), null, message(e));
        }
    }

    private void refreshStep(Job job, String name, String prefix) {
        JobStep s = job.step(prefix + "Novo stanje ažuriranja");
        try {
            s.ok(summary(refresh(name)));
        } catch (RuntimeException e) {
            // ne ruši ažuriranje: stanje se ponovno čita u sljedećem terminu
            job.log(prefix + "UPOZORENJE: stanje ažuriranja nije pročitano: " + message(e));
            s.ok("stanje nije pročitano: " + message(e));
        }
    }

    /** Greška izvršavanja (npr. prekinuta SSH veza) postaje neuspjeh koraka {@code s}, da korak ne ostane "running". */
    private static <T> T guarded(JobStep s, Supplier<T> body) {
        try {
            return body.get();
        } catch (NodeFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw fail(s, null, message(e));
        }
    }

    private static NodeFailure fail(JobStep step, String service, String message) {
        step.fail(message);
        return new NodeFailure(service, message);
    }

    // ---- pomoćno ----

    private Target target(String name) {
        Target t = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            NodeConfig node = state.nodes().get(name);
            if (node == null) throw new NotFoundException("Node ne postoji: " + name);
            boolean edge = name.equals(state.cluster().edgeNode());
            boolean wg = git.read(RepoPaths.wgPeer(name)).isPresent();
            List<ServiceSpec> services = state.services().values().stream().filter(s -> name.equals(s.node()))
                    .toList();
            String caddy = edge ? node.basePath() + "/" + state.cluster().caddyDir() : null;
            return new Target(node, false, edge, wg, services, caddy);
        });
        return new Target(t.node(), family(t.node()) == Distro.Family.RHEL, t.edge(), t.wgPeer(), t.services(),
                t.caddyRoot());
    }

    /** Obitelj iz {@code os.family}, inače iz {@code /etc/os-release} noda (preuzeti server dodan prije plana 4). */
    private Distro.Family family(NodeConfig node) {
        if (node.os() != null && node.os().family() != null) return Distro.family(node);
        try (NodeExecutor ex = executors.forNode(node.name())) {
            return Distro.parse(must(ex, "cat /etc/os-release", SHORT).stdout()).family();
        }
    }

    private static String composeCmd(Target t, ServiceSpec svc) {
        return ComposeCmd.forService(t.node().basePath(), svc);
    }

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

    private Instant now() {
        return clock.get().truncatedTo(ChronoUnit.SECONDS);
    }

    private static ExecResult must(NodeExecutor ex, String cmd, Duration timeout) {
        ExecResult r = ex.exec(cmd, timeout);
        if (!r.ok()) throw new IllegalStateException("'" + cmd + "' je vratio " + r.exitCode() + ": " + tail(r));
        return r;
    }

    static String tail(ExecResult r) {
        String s = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        return lastLines(s, 5);
    }

    private static String lastLines(String s, int n) {
        List<String> lines = s.lines().toList();
        return String.join("\n", lines.subList(Math.max(0, lines.size() - n), lines.size()));
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
