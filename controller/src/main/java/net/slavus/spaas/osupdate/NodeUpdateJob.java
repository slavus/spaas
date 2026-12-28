package net.slavus.spaas.osupdate;

import static net.slavus.spaas.osupdate.OsUpdateStatusService.lastLines;
import static net.slavus.spaas.osupdate.OsUpdateStatusService.message;
import static net.slavus.spaas.osupdate.OsUpdateStatusService.tail;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Ažuriranje OS-a noda, samo restart i postupno ažuriranje kao poslovi (spec 13). Svaki posao drži bravu noda
 * ({@link NodeOps}).
 *
 * <p><b>Ažuriranje noda:</b>
 * <ol>
 *   <li>paketi Dockera koje je prekinuto ažuriranje ostavilo zadržane ({@value OsUpdateStatusService#HELD_FILE}) se
 *       otpuštaju</li>
 *   <li>snimka kontejnera koji rade, po servisu (s njom se uspoređuje health check)</li>
 *   <li>opcionalni backup usklađenih servisa s backupom, uz čekanje kraja; neuspjeh zaustavlja node prije
 *       nadogradnje. Neusklađeni preuzeti servis nema skriptu backupa: korak s UPOZORENJEM i sažetak, bez
 *       blokiranja.</li>
 *   <li>Docker: nadogradnja paketa Dockera restarta dockerd. Kad {@code live-restore} nije uključen, kad je
 *       nadogradnja na novu glavnu inačicu (live-restore vrijedi samo unutar glavne inačice) ili kad
 *       {@code docker info} ne odgovara a Docker je instaliran, paketi Dockera se zadržavaju ({@code dnf --exclude},
 *       na Debianu {@code apt-mark hold} zapisan u {@value OsUpdateStatusService#HELD_FILE} i otpušten u
 *       {@code finally} kroz novu vezu), osim ako zahtjev kaže {@code dockerRestart: true}</li>
 *   <li>neinteraktivna nadogradnja kao jedinica systemd-a ({@code systemd-run --wait --pipe --collect}), da prekid
 *       SSH veze ne prekine dpkg/rpm; bez {@code --wait}/{@code --pipe} (systemd stariji od 235) {@code nohup} s
 *       logom i čekanjem izlaznog koda</li>
 *   <li>restart po {@link RebootPolicy}: {@code if-needed} odmah; {@code window} zapisuje plan restarta
 *       ({@link RebootPlans}) i pušta bravu, a zakazivač ({@link #tick}) ga pokreće na početku prozora; nepoznato
 *       (npr. kernel-ml) znači bez restarta</li>
 *   <li>nakon restarta: SSH (nova veza sa strogim host ključem dok se {@code boot_id} ne promijeni, do 10 min),
 *       WireGuard handshake noviji od restarta (do 3 min; na edgeu handshakeovi peerova), health check svih servisa
 *       i na edgeu Caddyja</li>
 * </ol>
 *
 * <p><b>Zadano</b> za preuzeti server: backup i politika {@code never}; za node iz čarobnjaka: bez backupa,
 * {@code if-needed}.
 */
@ApplicationScoped
public class NodeUpdateJob {

    static final String BOOT_ID = "cat /proc/sys/kernel/random/boot_id";
    static final String REBOOT = "nohup sh -c 'sleep 2; systemctl reboot' >/dev/null 2>&1 &";
    /** {@code timeout}: dockerd koji visi ne smije zaustaviti posao. */
    static final String LIVE_RESTORE = "timeout 20 docker info --format '{{.LiveRestoreEnabled}}'";
    /** Paketi čija nadogradnja restarta dockerd ili containerd. */
    static final List<String> DOCKER_PACKAGES = List.of("docker-ce", "docker-ce-cli", "containerd.io",
            "docker-ce-rootless-extras", "docker.io", "containerd", "moby-engine");
    static final String DOCKER_INSTALLED_RHEL = "rpm -q --quiet docker-ce || rpm -q --quiet moby-engine";
    static final String DOCKER_INSTALLED_DEB = "dpkg-query -W -f='${Status}' docker-ce docker.io 2>/dev/null "
            + "| grep -q 'install ok installed'";
    static final String HOLD = "mkdir -p /var/lib/spaas && held=$(apt-mark showhold) && for p in "
            + String.join(" ", DOCKER_PACKAGES) + "; do "
            + "dpkg-query -W -f='${Status}' \"$p\" 2>/dev/null | grep -q 'install ok installed' || continue; "
            + "printf '%s\\n' \"$held\" | grep -qx \"$p\" && continue; "
            + "apt-mark hold \"$p\" >/dev/null && echo \"$p\" >> " + OsUpdateStatusService.HELD_FILE
            + " && echo \"$p\"; done";
    /** Otpušta pakete koje je spaas zadržao i briše oznaku; ispisuje otpuštene. */
    static final String RELEASE_HELD = "f=" + OsUpdateStatusService.HELD_FILE + "; if [ -e \"$f\" ]; then "
            + "if [ -s \"$f\" ]; then xargs apt-mark unhold < \"$f\" >/dev/null || exit 1; cat \"$f\"; fi; "
            + "rm -f \"$f\"; fi";
    static final String DNF_UPGRADE = "dnf -y upgrade --refresh";
    static final String APT_UPGRADE = "apt-get -o DPkg::Lock::Timeout=600 update -q && apt-get -y -q "
            + "-o DPkg::Lock::Timeout=600 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "
            + "full-upgrade";
    static final String SYSTEMD_VERSION = "systemd-run --version";
    static final String UNIT = "spaas-os-upgrade";
    static final String UPGRADE_LOG = "/var/log/spaas-os-upgrade.log";
    static final String UPGRADE_EXIT = "/var/lib/spaas/os-upgrade.exit";
    static final String WG_UP = "ip link show dev wg0";

    static final Duration SSH_TIMEOUT = Duration.ofMinutes(10);
    static final Duration HANDSHAKE_TIMEOUT = Duration.ofMinutes(3);
    static final Duration POLL = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofSeconds(60);
    private static final Duration UPGRADE = Duration.ofMinutes(60);
    private static final Duration BACKUP_WAIT = Duration.ofHours(7);
    private static final Pattern SYSTEMD = Pattern.compile("^systemd (\\d+)");
    private static final Logger LOG = Logger.getLogger(NodeUpdateJob.class);

    /** Zahtjev za ažuriranje jednog noda; null polja znače zadano (vidi opis klase). */
    public record UpdateRequest(Boolean backup, String reboot, Boolean dockerRestart) {}

    /** Postupno ažuriranje: nodeovi, zajedničke opcije i {@code parallel} (1, 2 ili 4; zadano 1). */
    public record RollingRequest(List<String> nodes, Boolean backup, String reboot, Integer parallel,
            Boolean dockerRestart) {}

    /** Pokretanje backupa servisa kao posla; vraća id posla ({@code BackupStatusService.run}). */
    @FunctionalInterface
    public interface Backups {
        String start(String svc, String user);
    }

    /** WireGuard handshakeovi s edgea ({@code WireguardService}). */
    public interface Handshakes {
        /** Starost zadnjeg handshakea noda s edgeom. */
        Optional<Duration> age(String node);

        /** Starost zadnjeg handshakea svih peerova edgea (javni ključ → starost). */
        Map<String, Optional<Duration>> all();
    }

    /** Opcije ažuriranja jednog noda nakon zadanih vrijednosti; {@code window} samo za politiku window. */
    record Options(boolean backup, RebootPolicy reboot, RebootPolicy.Occurrence window, boolean dockerRestart) {}

    /**
     * Node i njegovi servisi iz jedne snimke repoa. {@code caddyRoot}: direktorij spaas Caddyja, {@code userCaddy}:
     * kontejner korisnikova Caddyja; na gatewayu je postavljeno jedno, drugdje nijedno.
     */
    private record Target(NodeConfig node, boolean rhel, boolean edge, boolean wgPeer, List<ServiceSpec> services,
            String caddyRoot, String userCaddy) {}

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
    private final NodeOps ops;
    private final OsUpdateStatusService status;
    private final RebootPlans plans;
    private final Backups backups;
    private final Handshakes handshakes;
    private final ServiceDeployer deployer;
    private final Supplier<Instant> clock;
    private final ServiceDeployer.Sleeper sleeper;
    private final boolean enabled;
    /**
     * Servisi noda s nedovršenom novom glavnom verzijom Postgresa ({@code KeptDirs.guardedServices}); restart noda se
     * tada odbija. Testni konstruktor nema nijedan.
     */
    volatile java.util.function.Function<String, List<String>> guardedServices = n -> List.of();
    /** Planovi restarta koje izvodi posao ovog procesa (nakon restarta kontrolera prazno: planovi se nastavljaju). */
    private final Set<Long> activePlans = ConcurrentHashMap.newKeySet();

    @Inject
    public NodeUpdateJob(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, OsUpdateStatusService status, BackupStatusService backupStatus, WireguardService wireguard,
            net.slavus.spaas.upgrade.KeptDirs keptDirs,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, executors, jobs, audit, ds, ops, status, backupStatus::run, new Handshakes() {
            @Override
            public Optional<Duration> age(String node) {
                return wireguard.handshakeAge(node);
            }

            @Override
            public Map<String, Optional<Duration>> all() {
                return wireguard.handshakeAges();
            }
        }, new ServiceDeployer(NodeUpdateJob::realSleep, Duration.ofSeconds(5), Duration.ofMinutes(5)), Instant::now,
                NodeUpdateJob::realSleep, net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
        this.guardedServices = keptDirs::guardedServices;
    }

    public NodeUpdateJob(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, OsUpdateStatusService status, Backups backups, Handshakes handshakes,
            ServiceDeployer deployer, Supplier<Instant> clock, ServiceDeployer.Sleeper sleeper, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.ops = ops;
        this.status = status;
        this.plans = new RebootPlans(ds);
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

    // ---- pokretanje poslova ----

    /** Ažuriranje jednog noda kao posao: {@code {jobId}}. */
    public String startUpdate(String node, UpdateRequest req, String user) {
        UpdateRequest r = req == null ? new UpdateRequest(null, null, null) : req;
        Options o = options(status.requireNode(node), r.backup(), RebootPolicy.parse(r.reboot()), r.dockerRestart());
        ops.claim(node, "ažuriranje OS-a");
        try {
            String id = jobs.start("Ažuriranje OS-a: " + node, user, job -> {
                Set<String> pending = ConcurrentHashMap.newKeySet();
                NodeOutcome out;
                try {
                    // vlasnik noda: backup prije ažuriranja (ručni backup drži node) ga ne čeka
                    out = ops.asOwner(node, () -> update(job, node, o, "", user, pending));
                } finally {
                    ops.release(node);
                }
                if (out.ok() && !pending.isEmpty()) schedule(job, List.of(List.of(node)), o.window(), user);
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
        status.requireNode(node);
        ops.claim(node, "restart noda");
        try {
            String id = jobs.start("Restart noda " + node, user, job -> {
                try {
                    rebootNow(job, node, "", null);
                } catch (NodeFailure e) {
                    LOG.infof("Restart noda %s nije uspio: %s", node, e.getMessage());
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

    /**
     * Postupno ažuriranje više nodeova: {@code {jobId}}. Brava se uzima za svaki node tek kad dođe na red. S politikom
     * window svi nodeovi moraju imati isti prozor: nadogradnja ide odmah, a restarti nodeova koji ga trebaju su jedan
     * plan (isti redoslijed i serije, staje na prvom neuspjehu) koji počinje na početku prozora.
     */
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
        Set<RebootPolicy.Occurrence> windows = new LinkedHashSet<>();
        p.options().values().forEach(o -> {
            if (o.window() != null) windows.add(o.window());
        });
        if (windows.size() > 1) {
            throw new IllegalArgumentException("Postupno ažuriranje s politikom window traži isti prozor ažuriranja "
                    + "(updates.window) na svim odabranim nodeovima");
        }
        for (String n : nodes) {
            ops.busy(n).ifPresent(what -> {
                throw new IllegalArgumentException("Na nodeu " + n + " već radi: " + what);
            });
        }
        List<List<String>> batches = RollingUpdate.plan(nodes, p.withServices(), p.edge(), parallel);
        String id = jobs.start("Postupno ažuriranje OS-a: " + String.join(", ", nodes), user, job -> {
            Set<String> pending = ConcurrentHashMap.newKeySet();
            List<NodeOutcome> out = RollingUpdate.run(job, batches, n -> {
                try {
                    ops.claim(n, "postupno ažuriranje OS-a");
                } catch (IllegalArgumentException e) {
                    job.step(n + ": ažuriranje").fail(e.getMessage());
                    return NodeOutcome.failed(n, null, e.getMessage());
                }
                try {
                    return ops.asOwner(n, () -> update(job, n, p.options().get(n), n + ": ", user, pending));
                } finally {
                    ops.release(n);
                }
            });
            if (pending.isEmpty()) return;
            if (out.stream().anyMatch(o -> !o.ok())) {
                job.log("Restarti u prozoru nisu zakazani jer postupno ažuriranje nije završilo; treba ih: "
                        + String.join(", ", pending));
                return;
            }
            List<List<String>> rebootBatches = batches.stream().map(b -> b.stream().filter(pending::contains)
                    .toList()).filter(b -> !b.isEmpty()).toList();
            schedule(job, rebootBatches, windows.iterator().next(), user);
        });
        audit.record(user, "postupno ažuriranje OS-a", String.join(", ", nodes) + " (parallel " + parallel + ")");
        return id;
    }

    private void schedule(Job job, List<List<String>> batches, RebootPolicy.Occurrence window, String user) {
        long id = plans.create(batches, window, user, job.id(), clock.get());
        job.step("Restart u prozoru").ok("zakazan za " + window.start() + " – " + window.end() + " (UTC): "
                + String.join(", ", batches.stream().flatMap(List::stream).toList()) + " (plan " + id + ")");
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

    /**
     * Ažuriranje jednog noda; pozivatelj drži bravu. Ne baca zbog noda: neuspjeh je neuspio korak i ishod. Node kojem
     * restart treba, a politika je window, dodaje se u {@code pendingReboot}.
     */
    NodeOutcome update(Job job, String name, Options o, String prefix, String user, Set<String> pendingReboot) {
        try {
            Target t = target(name);
            if (!t.rhel()) releaseHeld(job, name, prefix);
            Map<String, List<String>> running = snapshot(job, t, prefix);
            if (o.backup()) backup(job, t, prefix, user);
            JobStep rebootStep;
            Boolean required;
            try (NodeExecutor ex = executors.forNode(name)) {
                List<String> held = dockerHold(job, ex, t, o, prefix);
                try {
                    upgrade(job, ex, t, held, prefix);
                } finally {
                    if (!t.rhel() && !held.isEmpty()) releaseHeld(job, name, prefix);
                }
                rebootStep = job.step(prefix + "Restart (politika " + o.reboot().value() + ")");
                required = guarded(rebootStep, () -> OsUpdateStatusService.rebootRequired(ex, t.rhel()));
            }
            if (decideReboot(job, rebootStep, required, o, prefix)) {
                if (o.reboot() == RebootPolicy.WINDOW) {
                    pendingReboot.add(name);
                } else {
                    Reboot reboot;
                    try (NodeExecutor ex = executors.forNode(name)) {
                        reboot = issueReboot(job, ex, name, prefix);
                    }
                    waitAfterReboot(job, t, reboot, prefix);
                }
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

    /**
     * Restart sada: snimka, restart, čekanje i health check. {@code baselines} (može biti null) dobiva snimku prije
     * restarta, da se plan nakon restarta kontrolera može nastaviti.
     */
    private void rebootNow(Job job, String name, String prefix, Map<String, Map<String, List<String>>> baselines) {
        Target t = target(name);
        Map<String, List<String>> running = snapshot(job, t, prefix);
        if (baselines != null) baselines.put(name, running);
        Reboot reboot;
        try (NodeExecutor ex = executors.forNode(name)) {
            reboot = issueReboot(job, ex, name, prefix);
        } catch (NodeFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw fail(job.step(prefix + "Restart noda"), null, message(e));
        }
        waitAfterReboot(job, t, reboot, prefix);
        healthCheck(job, t, running, prefix);
        refreshStep(job, name, prefix);
    }

    /** Otpušta pakete Dockera koje je spaas zadržao (nova veza); greška je upozorenje, oznaka tada ostaje. */
    private void releaseHeld(Job job, String name, String prefix) {
        try (NodeExecutor ex = executors.forNode(name)) {
            ExecResult r = ex.exec(RELEASE_HELD, SHORT);
            if (!r.ok()) {
                job.log(prefix + "UPOZORENJE: zadržani paketi Dockera nisu otpušteni: " + tail(r) + "; vidi "
                        + OsUpdateStatusService.HELD_FILE);
            } else if (!r.stdout().isBlank()) {
                job.step(prefix + "Zadržani paketi Dockera").ok("otpušteni (apt-mark unhold): "
                        + String.join(", ", r.stdout().strip().lines().toList()));
            }
        } catch (RuntimeException e) {
            job.log(prefix + "UPOZORENJE: zadržani paketi Dockera nisu otpušteni: " + message(e) + "; vidi "
                    + OsUpdateStatusService.HELD_FILE);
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
        List<String> without = new ArrayList<>();
        for (ServiceSpec svc : t.services()) {
            JobStep s = job.step(prefix + "Backup: " + svc.name());
            if (!svc.isManaged()) {
                s.ok("UPOZORENJE: preskočeno, servis nije usklađen i nema skriptu backupa");
                without.add(svc.name());
                continue;
            }
            if (svc.backup() == null) {
                s.ok("UPOZORENJE: preskočeno, servis nema backup");
                without.add(svc.name());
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
        if (!without.isEmpty()) {
            job.step(prefix + "Backup").ok("UPOZORENJE: " + without.size() + " servisa bez backupa ("
                    + String.join(", ", without) + "); ažuriranje se nastavlja");
        }
    }

    /**
     * Paketi Dockera koje treba zadržati (vidi opis klase). Na Debianu se zadržavaju {@code apt-mark hold} i zapisuju
     * u {@value OsUpdateStatusService#HELD_FILE}; vraća zadržane (na RHEL-u pakete za {@code --exclude}).
     */
    private List<String> dockerHold(Job job, NodeExecutor ex, Target t, Options o, String prefix) {
        ExecResult info = ex.exec(LIVE_RESTORE, SHORT);
        String reason;
        if (info.ok()) {
            if (info.stdout().strip().equals("true")) {
                String major = dockerMajorUpgrade(t.node().name());
                if (major == null) return List.of();
                reason = "nadogradnja Dockera na novu glavnu inačicu (" + major + ") restarta kontejnere i uz "
                        + "live-restore";
            } else {
                reason = "live-restore nije uključen; nadogradnja Dockera restartala bi dockerd i sve kontejnere";
            }
        } else {
            boolean installed = ex.exec(t.rhel() ? DOCKER_INSTALLED_RHEL : DOCKER_INSTALLED_DEB, SHORT).ok();
            if (!installed) return List.of();
            reason = "docker info ne odgovara (" + (info.exitCode() == 124 ? "istek od 20 s" : tail(info))
                    + "), pa se live-restore ne zna";
        }
        JobStep s = job.step(prefix + "Paketi Dockera");
        if (o.dockerRestart()) {
            s.ok("UPOZORENJE: " + reason + "; izričito potvrđeno (dockerRestart), paketi Dockera se nadograđuju");
            return List.of();
        }
        String how = "Za nadogradnju Dockera uključi live-restore ili pokreni ažuriranje s dockerRestart";
        if (t.rhel()) {
            s.ok("UPOZORENJE: " + reason + "; paketi Dockera se ne nadograđuju (--exclude). " + how);
            return DOCKER_PACKAGES;
        }
        ExecResult r = guarded(s, () -> ex.exec(HOLD, SHORT));
        if (!r.ok()) throw fail(s, null, "paketi Dockera nisu zadržani: " + tail(r));
        List<String> held = r.stdout().lines().map(String::strip).filter(DOCKER_PACKAGES::contains).toList();
        s.ok("UPOZORENJE: " + reason + "; paketi Dockera zadržani za vrijeme ažuriranja (apt-mark hold: "
                + (held.isEmpty() ? "nijedan" : String.join(", ", held)) + "). " + how);
        return held;
    }

    /** Glavna inačica Dockera na koju bi nadogradnja išla (iz zadnjeg stanja), ili null ako nije nova glavna. */
    private String dockerMajorUpgrade(String node) {
        OsUpdateStatus s;
        try {
            s = status.status(node).status();
        } catch (RuntimeException e) {
            return null;
        }
        if (s == null || s.packages() == null) return null;
        for (OsUpdateStatus.PackageUpdate p : s.packages()) {
            String base = p.name().replaceAll("\\.(x86_64|aarch64|noarch)$", "");
            if (!base.equals("docker-ce")) continue;
            String from = major(p.current());
            String to = major(p.available());
            if (from != null && to != null && !from.equals(to)) return from + " → " + to;
        }
        return null;
    }

    private static String major(String version) {
        if (version == null) return null;
        Matcher m = Pattern.compile("^(?:\\d+:)?(\\d+)\\.").matcher(version);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Nadogradnja kao prolazna jedinica systemd-a ({@value #UNIT}), tako da prekid SSH veze ne prekine dpkg/rpm. Za
     * systemd stariji od 235 (bez {@code --pipe}): {@code nohup} s logom {@value #UPGRADE_LOG} i čekanjem izlaznog
     * koda u {@value #UPGRADE_EXIT}.
     */
    private void upgrade(Job job, NodeExecutor ex, Target t, List<String> held, String prefix) {
        boolean rhel = t.rhel();
        JobStep s = job.step(prefix + "Nadogradnja paketa (" + (rhel ? "dnf" : "apt") + ")");
        String inner = rhel ? DNF_UPGRADE + String.join("", held.stream().map(p -> " --exclude=" + p).toList())
                : APT_UPGRADE;
        List<String> env = rhel ? List.of("LC_ALL=C")
                : List.of("LC_ALL=C", "DEBIAN_FRONTEND=noninteractive", "NEEDRESTART_MODE=l");
        ExecResult r = guarded(s, () -> systemdRunWaits(ex) ? ex.exec(systemdRun(env, inner), UPGRADE)
                : upgradeDetached(job, ex, env, inner, prefix));
        String out = (r.stdout() + "\n" + r.stderr()).strip();
        if (!out.isEmpty()) job.log(lastLines(out, 40));
        if (!r.ok()) throw fail(s, null, "nadogradnja je vratila " + r.exitCode() + ": " + tail(r));
        s.ok("gotovo");
    }

    static String systemdRun(List<String> env, String inner) {
        return "systemd-run --unit=" + UNIT + " --wait --pipe --collect --quiet "
                + String.join("", env.stream().map(e -> "--setenv=" + e + " ").toList())
                + "/bin/sh -c " + ComposeCmd.quote(inner);
    }

    /** systemd-run ima {@code --wait} i {@code --pipe} (systemd 235 ili noviji). */
    private static boolean systemdRunWaits(NodeExecutor ex) {
        ExecResult v = ex.exec(SYSTEMD_VERSION, SHORT);
        if (!v.ok()) return false;
        Matcher m = SYSTEMD.matcher(v.stdout().strip());
        return m.find() && Integer.parseInt(m.group(1)) >= 235;
    }

    private ExecResult upgradeDetached(Job job, NodeExecutor ex, List<String> env, String inner, String prefix) {
        String start = "mkdir -p /var/lib/spaas && rm -f " + UPGRADE_EXIT + " && nohup env " + String.join(" ", env)
                + " /bin/sh -c " + ComposeCmd.quote(inner + " > " + UPGRADE_LOG + " 2>&1; echo $? > " + UPGRADE_EXIT)
                + " >/dev/null 2>&1 &";
        ExecResult st = ex.exec(start, SHORT);
        if (!st.ok()) return st;
        job.log(prefix + "systemd-run bez --wait/--pipe: nadogradnja radi u pozadini (" + UPGRADE_LOG + ")");
        Instant deadline = clock.get().plus(UPGRADE);
        while (true) {
            sleeper.sleep(POLL);
            Optional<byte[]> code = ex.read(UPGRADE_EXIT);
            if (code.isPresent()) {
                String log = ex.exec("tail -n 40 " + UPGRADE_LOG, SHORT).stdout();
                int exit;
                try {
                    exit = Integer.parseInt(new String(code.get(), java.nio.charset.StandardCharsets.UTF_8).strip());
                } catch (NumberFormatException e) {
                    exit = -1;
                }
                return new ExecResult(exit, log, "");
            }
            if (!clock.get().isBefore(deadline)) {
                return new ExecResult(-1, "", "nadogradnja nije završila u " + UPGRADE.toMinutes() + " min; vidi "
                        + UPGRADE_LOG);
            }
        }
    }

    /** Odluka o restartu po politici; završava korak {@code s}. */
    private static boolean decideReboot(Job job, JobStep s, Boolean required, Options o, String prefix) {
        if (required == null) {
            s.ok("treba li restart: nepoznato, bez restarta (needs-restarting nije dostupan, a pokrenuti kernel nije "
                    + "iz paketa kernel)");
            return false;
        }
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
            s.ok("restart treba; zakazuje se za prozor " + o.window().start() + " – " + o.window().end() + " (UTC)");
            job.log(prefix + "restart u prozoru " + o.window().start());
            return true;
        }
        s.ok("restart treba");
        return true;
    }

    private Reboot issueReboot(Job job, NodeExecutor ex, String node, String prefix) {
        JobStep s = job.step(prefix + "Restart noda");
        // servis s nedovršenom novom glavnom verzijom Postgresa (stari podaci u _old/): kontejneri s restart: always bi
        // se nakon restarta noda pokrenuli na praznom _data, pa se restart odbija dok se stanje ne riješi
        List<String> held;
        try {
            held = guardedServices.apply(node);
        } catch (RuntimeException e) {
            throw fail(s, null, "nedovršene nadogradnje servisa nisu pročitane (" + message(e) + "); restart se ne"
                    + " izvodi");
        }
        if (!held.isEmpty()) {
            throw fail(s, null, "servisi " + String.join(", ", held) + " imaju nedovršenu novu glavnu verziju Postgresa"
                    + " (podaci u _old/); restart noda bi ih pokrenuo na praznom direktoriju. Najprije riješi pažnju"
                    + " servisa.");
        }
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

    /** SSH (nova veza, novi boot_id), pa WireGuard handshake noviji od restarta (na edgeu: handshakeovi peerova). */
    private void waitAfterReboot(Job job, Target t, Reboot reboot, String prefix) {
        String name = t.node().name();
        Instant rebootAt = reboot.at();
        JobStep s = job.step(prefix + "Čekanje SSH-a (do " + SSH_TIMEOUT.toMinutes() + " min)");
        Instant deadline = rebootAt.plus(SSH_TIMEOUT);
        String last = "node se još nije restartao";
        while (true) {
            sleeper.sleep(POLL);
            try (NodeExecutor fresh = executors.forNode(name)) {
                String id = bootId(fresh);
                if (!id.isEmpty() && !id.equals(reboot.bootIdBefore())) {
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
        if (!t.wgPeer()) return;
        JobStep w = job.step(prefix + (t.edge() ? "WireGuard handshakeovi peerova na gatewayu"
                : "WireGuard handshake s gatewayem") + " (do " + HANDSHAKE_TIMEOUT.toMinutes() + " min)");
        Instant wgDeadline = clock.get().plus(HANDSHAKE_TIMEOUT);
        String lastWg = "nema handshakea";
        while (true) {
            try {
                Instant now = clock.get();
                if (t.edge()) {
                    Map<String, Optional<Duration>> all = handshakes.all();
                    if (all.isEmpty()) {
                        w.ok("gateway nema peerova");
                        return;
                    }
                    long fresh = all.values().stream().filter(a -> a.isPresent() && fresh(a.get(), now, rebootAt))
                            .count();
                    if (fresh > 0) {
                        w.ok(fresh + " od " + all.size() + " peerova ima handshake nakon restarta");
                        return;
                    }
                    lastWg = "nijedan od " + all.size() + " peerova nema handshake nakon restarta";
                } else {
                    Optional<Duration> age = handshakes.age(name);
                    if (age.isPresent() && fresh(age.get(), now, rebootAt)) {
                        w.ok("zadnji handshake prije " + age.get().toSeconds() + " s");
                        return;
                    }
                    lastWg = age.map(a -> "zadnji handshake prije " + a.toSeconds() + " s (prije restarta)")
                            .orElse("nema handshakea");
                }
            } catch (RuntimeException e) {
                lastWg = message(e);
            }
            if (!clock.get().isBefore(wgDeadline)) {
                throw fail(w, null, "nema WireGuard handshakea " + HANDSHAKE_TIMEOUT.toMinutes()
                        + " min nakon restarta (" + lastWg + ")");
            }
            sleeper.sleep(POLL);
        }
    }

    /** Handshake mlađi od 3 min i noviji od naredbe restarta. */
    private static boolean fresh(Duration age, Instant now, Instant rebootAt) {
        return age.compareTo(HANDSHAKE_TIMEOUT) < 0 && now.minus(age).isAfter(rebootAt);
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
            if (t.userCaddy() != null) {
                JobStep s = job.step(prefix + "Health check: Caddy");
                DeployResult r = guarded(s, () -> deployer.waitRunning(ex, t.userCaddy()));
                if (!r.ok()) throw fail(s, "caddy", "tvoj Caddy na gatewayu ne radi: " + r.error());
                s.ok("kontejner " + t.userCaddy() + " radi");
            }
            if (t.caddyRoot() != null && ex.read(t.caddyRoot() + "/compose.yml").isPresent()) {
                JobStep s = job.step(prefix + "Health check: Caddy");
                DeployResult r = guarded(s, () -> deployer.waitReady(ex, "docker compose -f "
                        + ComposeCmd.quote(t.caddyRoot() + "/compose.yml"), List.of("caddy")));
                if (!r.ok()) throw fail(s, "caddy", "Caddy na gatewayu ne radi: " + r.error());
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
            s.ok(OsUpdateStatusService.summary(status.refresh(name)));
        } catch (RuntimeException e) {
            // ne ruši ažuriranje: stanje se ponovno čita u sljedećem terminu
            job.log(prefix + "UPOZORENJE: stanje ažuriranja nije pročitano: " + message(e));
            s.ok("stanje nije pročitano: " + message(e));
        }
    }

    // ---- restart u prozoru ----

    @Scheduled(every = "60s", delayed = "30s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledTick() {
        if (!enabled) return;
        try {
            tick();
        } catch (RuntimeException e) {
            LOG.warnf(e, "Zakazivač restarta u prozoru nije uspio");
        }
    }

    /**
     * Pokreće planove restarta kojima je počeo prozor (i nastavlja one koje je prekinuo restart kontrolera). Plan
     * kojem je prozor istekao prije početka postaje {@code expired}; plan čiji je node zauzet čeka sljedeći krug.
     */
    void tick() {
        // repo u novijem formatu: kontroler samo čita i ne dira nodeove; planovi čekaju povratak formata
        if (net.slavus.spaas.repo.RepoFormatGuard.newer(git)) return;
        Instant now = clock.get();
        for (RebootPlans.Plan p : plans.open()) {
            if (activePlans.contains(p.id()) || now.isBefore(p.windowStart())) continue;
            if (!now.isBefore(p.windowEnd())) {
                String msg = "prozor je istekao; restart nije napravljen: " + String.join(", ", p.remaining());
                plans.update(p.id(), RebootPlans.EXPIRED, p.jobId(), p.progress(), msg);
                audit.record(p.user(), "restart u prozoru preskočen", msg);
                continue;
            }
            if (p.remaining().stream().anyMatch(n -> ops.busy(n).isPresent())) continue;
            if (!activePlans.add(p.id())) continue;
            try {
                jobs.start("Restart u prozoru: " + String.join(", ", p.remaining()), p.user(), job -> {
                    try {
                        runPlan(job, p.id());
                    } finally {
                        activePlans.remove(p.id());
                    }
                });
            } catch (RuntimeException e) {
                activePlans.remove(p.id());
                throw e;
            }
        }
    }

    private void runPlan(Job job, long id) {
        RebootPlans.Plan p = plans.get(id).orElseThrow();
        List<String> done = new ArrayList<>(p.progress().done());
        Map<String, Map<String, List<String>>> baselines = new ConcurrentHashMap<>(p.progress().baselines());
        Object lock = new Object();
        Runnable save = () -> {
            synchronized (lock) {
                plans.update(id, RebootPlans.RUNNING, job.id(), new RebootPlans.Progress(List.copyOf(done),
                        new LinkedHashMap<>(baselines)), null);
            }
        };
        save.run();
        for (List<String> batch : p.batches()) {
            List<String> todo = batch.stream().filter(n -> !done.contains(n)).toList();
            if (todo.isEmpty()) continue;
            if (!clock.get().isBefore(p.windowEnd())) {
                List<String> left = p.batches().stream().flatMap(List::stream).filter(n -> !done.contains(n)).toList();
                String msg = "prozor je istekao; nisu restartani: " + String.join(", ", left);
                job.step("Restart u prozoru").ok("PRESKOČEN: " + msg);
                plans.update(id, RebootPlans.EXPIRED, job.id(), new RebootPlans.Progress(List.copyOf(done),
                        new LinkedHashMap<>(baselines)), msg);
                audit.record(p.user(), "restart u prozoru preskočen", msg);
                return;
            }
            List<NodeOutcome> outcomes = RollingUpdate.runBatch(todo, n -> {
                String prefix = n + ": ";
                try {
                    ops.claim(n, "restart u prozoru");
                } catch (IllegalArgumentException e) {
                    job.step(prefix + "Restart").fail(e.getMessage());
                    return NodeOutcome.failed(n, null, e.getMessage());
                }
                try {
                    plannedReboot(job, n, prefix, baselines, save);
                    synchronized (lock) {
                        done.add(n);
                    }
                    save.run();
                    return NodeOutcome.ok(n);
                } catch (NodeFailure e) {
                    return NodeOutcome.failed(n, e.service, e.getMessage());
                } catch (RuntimeException e) {
                    job.step(prefix + "Restart").fail(message(e));
                    return NodeOutcome.failed(n, null, message(e));
                } finally {
                    ops.release(n);
                }
            });
            List<NodeOutcome> failed = outcomes.stream().filter(o -> !o.ok()).toList();
            if (!failed.isEmpty()) {
                List<String> left = p.batches().stream().flatMap(List::stream)
                        .filter(n -> !done.contains(n) && !todo.contains(n)).toList();
                String msg = "zaustavljeno: " + String.join("; ", failed.stream().map(NodeOutcome::describe).toList())
                        + (left.isEmpty() ? "" : ". Nisu dirani: " + String.join(", ", left));
                job.step("Restart u prozoru").fail(msg);
                plans.update(id, RebootPlans.FAILED, job.id(), new RebootPlans.Progress(List.copyOf(done),
                        new LinkedHashMap<>(baselines)), msg);
                return;
            }
        }
        job.step("Restart u prozoru").ok("gotovo: " + String.join(", ", done));
        plans.update(id, RebootPlans.DONE, job.id(), new RebootPlans.Progress(List.copyOf(done),
                new LinkedHashMap<>(baselines)), "gotovo");
    }

    /**
     * Restart jednog noda iz plana: ponovna provjera treba li restart. Snimka prije restarta ostaje u planu; ako
     * postoji (restart kontrolera usred restarta noda), a restart više ne treba, radi se samo health check.
     */
    private void plannedReboot(Job job, String name, String prefix, Map<String, Map<String, List<String>>> baselines,
            Runnable save) {
        Target t = target(name);
        JobStep s = job.step(prefix + "Treba li restart");
        Boolean required;
        try (NodeExecutor ex = executors.forNode(name)) {
            required = guarded(s, () -> OsUpdateStatusService.rebootRequired(ex, t.rhel()));
        } catch (NodeFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw fail(s, null, message(e));
        }
        Map<String, List<String>> earlier = baselines.get(name);
        if (!Boolean.TRUE.equals(required)) {
            s.ok(required == null ? "nepoznato, bez restarta" : "restart više ne treba");
            if (earlier != null) healthCheck(job, t, earlier, prefix);
            return;
        }
        s.ok("treba");
        Map<String, List<String>> running = snapshot(job, t, prefix);
        baselines.put(name, running);
        save.run();
        Reboot reboot;
        try (NodeExecutor ex = executors.forNode(name)) {
            reboot = issueReboot(job, ex, name, prefix);
        } catch (NodeFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw fail(job.step(prefix + "Restart noda"), null, message(e));
        }
        waitAfterReboot(job, t, reboot, prefix);
        healthCheck(job, t, running, prefix);
        refreshStep(job, name, prefix);
    }

    // ---- pomoćno ----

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

    private Target target(String name) {
        Target t = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            NodeConfig node = state.nodes().get(name);
            if (node == null) throw new NotFoundException("Node ne postoji: " + name);
            boolean edge = name.equals(state.cluster().edgeNode());
            boolean wg = git.read(RepoPaths.wgPeer(name)).isPresent();
            List<ServiceSpec> services = state.services().values().stream().filter(s -> name.equals(s.node()))
                    .toList();
            boolean external = state.cluster().externalCaddy();
            String user = edge && external ? state.cluster().caddyTarget().container() : null;
            String caddy = edge && !external ? node.basePath() + "/" + state.cluster().caddyDir() : null;
            return new Target(node, false, edge, wg, services, caddy, user);
        });
        return new Target(t.node(), OsUpdateStatusService.isRhel(t.node(), executors), t.edge(), t.wgPeer(),
                t.services(), t.caddyRoot(), t.userCaddy());
    }

    private static String composeCmd(Target t, ServiceSpec svc) {
        return ComposeCmd.forService(t.node().basePath(), svc);
    }
}
