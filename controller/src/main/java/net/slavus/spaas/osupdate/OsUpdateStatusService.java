package net.slavus.spaas.osupdate;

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
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.NodeRemoved;
import net.slavus.spaas.provision.Distro;
import net.slavus.spaas.provision.OsUpdateHints;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Stanje ažuriranja OS-a ({@link OsUpdateStatus}, spec 13), svakih 6 h i na zahtjev, samo čitanjem:
 * <ul>
 *   <li>RHEL obitelj: {@code dnf check-update --refresh}, {@code updateinfo --security}, {@code rpm -qa},
 *       {@code repolist}, {@code needs-restarting -r} (bez dodatka: usporedba kernela, {@link #rebootRequired})</li>
 *   <li>Debian: {@code apt-get update} (osvježava samo popise paketa, čeka bravu najviše
 *       {@value #APT_LOCK_WAIT_S} s), {@code apt list --upgradable}, {@code apt-cache policy},
 *       {@code /var/run/reboot-required} i oznaka zadržanih paketa Dockera ({@value #HELD_FILE})</li>
 * </ul>
 * Nikad se ništa ne nadograđuje izvan izričitog posla ({@link NodeUpdateJob}). Provjera ne uzima bravu noda
 * ({@link NodeOps}), jer samo čita: node na kojem radi druga operacija (npr. nadogradnja) se preskače, a provjera na
 * zahtjev za njega vraća 422. Rezultat je u {@code node_os_status}; neuspjela provjera čuva zadnje uspjelo stanje uz
 * grešku. Stanje daje i pažnju noda ({@link OsUpdateHints}): sigurnosna ažuriranja, restart, zadržani paketi Dockera
 * i zakazani ili preskočeni restart u prozoru.
 */
@ApplicationScoped
public class OsUpdateStatusService implements OsUpdateHints, NodeRemoved {

    static final int APT_LOCK_WAIT_S = 30;
    /** Paketi Dockera koje je spaas zadržao ({@code apt-mark hold}) za vrijeme ažuriranja, jedan po retku. */
    static final String HELD_FILE = "/var/lib/spaas/os-update-held";
    static final String KERNEL = "uname -r";
    /** Vrijeme zadnjeg pokretanja u epoch sekundama (neovisno o vremenskoj zoni, za razliku od {@code uptime -s}). */
    static final String BOOT_TIME = "awk '/^btime/{print $2}' /proc/stat";
    static final String DNF_CHECK = "LC_ALL=C dnf -q check-update --refresh";
    static final String DNF_SECURITY = "LC_ALL=C dnf -q updateinfo list --security";
    static final String DNF_REPOS = "LC_ALL=C dnf -q repolist --enabled";
    static final String RPM_QA = "rpm -qa --qf '%{NAME}.%{ARCH} %|EPOCH?{%{EPOCH}:}:{}|%{VERSION}-%{RELEASE}\\n'";
    static final String DNF_NEEDS_RESTARTING = "LC_ALL=C dnf -q needs-restarting -r";
    static final String KERNELS = "bash -c 'set -o pipefail; rpm -q kernel --qf \"%{VERSION}-%{RELEASE}.%{ARCH}\\n\" "
            + "| sort -V'";
    static final String APT_UPDATE = "LC_ALL=C apt-get -o DPkg::Lock::Timeout=" + APT_LOCK_WAIT_S + " update -q";
    static final String APT_UPGRADABLE = "LC_ALL=C apt list --upgradable 2>/dev/null";
    static final String APT_POLICY = "LC_ALL=C apt-cache policy";
    static final String DEB_REBOOT_REQUIRED = "test -f /var/run/reboot-required";
    static final String HELD_EXISTS = "test -s " + HELD_FILE;

    private static final Duration SHORT = Duration.ofSeconds(60);
    private static final Duration CHECK = Duration.ofMinutes(5);
    static final ObjectMapper JSON = JsonMapper.builder().addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private static final Logger LOG = Logger.getLogger(OsUpdateStatusService.class);

    /** Zakazani ili zadnji restart u prozoru u kojem je node. */
    public record PlannedReboot(String state, Instant windowStart, Instant windowEnd, String message) {}

    /** Zadnje uspjelo stanje (ili null), greška zadnje provjere (null ako je uspjela) i restart u prozoru. */
    public record View(OsUpdateStatus status, String error, Instant errorAt, PlannedReboot plannedReboot) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final DataSource ds;
    private final NodeOps ops;
    private final RebootPlans plans;
    private final Supplier<Instant> clock;
    private final boolean enabled;

    @Inject
    public OsUpdateStatusService(GitStore git, NodeExecutors executors, JobService jobs, DataSource ds, NodeOps ops,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, executors, jobs, ds, ops, Instant::now,
                net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
    }

    public OsUpdateStatusService(GitStore git, NodeExecutors executors, JobService jobs, DataSource ds, NodeOps ops,
            Supplier<Instant> clock, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.ds = ds;
        this.ops = ops;
        this.plans = new RebootPlans(ds);
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(cron = "0 37 */6 * * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (!enabled) return;
        for (String node : RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()))) {
            Optional<String> busy = ops.busy(node);
            if (busy.isPresent()) {
                LOG.infof("Provjera ažuriranja noda %s preskočena: radi %s", node, busy.get());
                continue;
            }
            try {
                refresh(node);
            } catch (RuntimeException e) {
                LOG.warnf("Provjera ažuriranja noda %s nije uspjela: %s", node, message(e));
            }
        }
    }

    /** Provjera kao posao; ne uzima bravu, ali odbija node na kojem radi druga operacija: {@code {jobId}}. */
    public String startCheck(String node, String user) {
        requireNode(node);
        ops.busy(node).ifPresent(what -> {
            throw new IllegalArgumentException("Na nodeu " + node + " radi: " + what + "; provjera ažuriranja "
                    + "kad završi");
        });
        return jobs.start("Provjera ažuriranja OS-a: " + node, user, job -> {
            JobStep s = job.step("Provjera ažuriranja: " + node);
            try {
                s.ok(summary(refresh(node)));
            } catch (RuntimeException e) {
                s.fail(message(e));
            }
        });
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
        NodeConfig node = requireNode(name);
        boolean rhel = isRhel(node, executors);
        try (NodeExecutor ex = executors.forNode(name)) {
            OsUpdateStatus.Packages packages;
            List<String> repos;
            boolean held = false;
            if (rhel) {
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
                held = ex.exec(HELD_EXISTS, SHORT).exitCode() == 0;
            }
            String kernel = must(ex, KERNEL, SHORT).stdout().strip();
            Instant lastBoot = parseBootTime(must(ex, BOOT_TIME, SHORT).stdout());
            Boolean reboot = rebootRequired(ex, rhel);
            List<OsUpdateStatus.PackageUpdate> list = OsUpdateStatus.sorted(packages.list());
            return new OsUpdateStatus(name, list.size(), packages.security(), Boolean.TRUE.equals(reboot), kernel,
                    lastBoot, repos, now(), list, held);
        }
    }

    private static Instant parseBootTime(String out) {
        try {
            return Instant.ofEpochSecond(Long.parseLong(out.strip()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Treba li restart: Debian {@code /var/run/reboot-required}; RHEL {@code needs-restarting -r}, a bez dodatka
     * usporedba s najnovijim kernelom paketa {@code kernel} ({@link OsUpdateStatus#kernelReboot}). Null: ne zna se
     * (npr. kernel-ml), pa restarta nema.
     */
    static Boolean rebootRequired(NodeExecutor ex, boolean rhel) {
        if (!rhel) {
            return ex.exec(DEB_REBOOT_REQUIRED, SHORT).exitCode() == 0;
        }
        ExecResult r = ex.exec(DNF_NEEDS_RESTARTING, SHORT);
        Boolean b = OsUpdateStatus.needsRestarting(r.exitCode(), r.stdout() + r.stderr());
        if (b != null) return b;
        ExecResult k = ex.exec(KERNELS, SHORT);
        ExecResult running = ex.exec(KERNEL, SHORT);
        return OsUpdateStatus.kernelReboot(k.exitCode(), k.stdout(), running.ok() ? running.stdout() : null);
    }

    /** RHEL obitelj iz {@code os.family}, inače iz {@code /etc/os-release} noda (preuzeti server prije plana 4). */
    static boolean isRhel(NodeConfig node, NodeExecutors executors) {
        if (node.os() != null && node.os().family() != null) return Distro.family(node) == Distro.Family.RHEL;
        try (NodeExecutor ex = executors.forNode(node.name())) {
            return Distro.parse(must(ex, "cat /etc/os-release", SHORT).stdout()).family() == Distro.Family.RHEL;
        }
    }

    /** Zadnje uspjelo stanje, greška zadnje provjere i restart u prozoru. */
    public View status(String node) {
        PlannedReboot planned = plans.latest(node).map(p -> new PlannedReboot(p.state(), p.windowStart(),
                p.windowEnd(), p.message())).orElse(null);
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT status_json, error, error_at FROM node_os_status "
                        + "WHERE node = ?")) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return new View(null, null, null, planned);
                String json = rs.getString(1);
                OsUpdateStatus s = json == null ? null : JSON.readValue(json, OsUpdateStatus.class);
                String at = rs.getString(3);
                return new View(s, rs.getString(2), at == null ? null : Instant.parse(at), planned);
            }
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("Čitanje stanja ažuriranja noda " + node + " nije uspjelo", e);
        }
    }

    /** Pažnja noda; nikad ne baca (neispravan zapis ili greška baze znači bez napomena o ažuriranjima). */
    @Override
    public Optional<Hint> hint(String node) {
        View v;
        try {
            v = status(node);
        } catch (RuntimeException e) {
            LOG.warnf("Stanje ažuriranja noda %s nije čitljivo: %s", node, message(e));
            return Optional.empty();
        }
        List<Note> notes = new ArrayList<>();
        if (v.status() != null && v.status().dockerHeld()) {
            notes.add(new Note("docker-held", "warn", "paketi Dockera su zadržani (spaas, apt-mark hold) nakon "
                    + "prekinutog ažuriranja; otpuštaju se na početku sljedećeg ažuriranja"));
        }
        PlannedReboot p = v.plannedReboot();
        if (p != null && RebootPlans.PENDING.equals(p.state())) {
            notes.add(new Note("reboot-scheduled", "info", "restart zakazan u prozoru " + p.windowStart() + " – "
                    + p.windowEnd() + " (UTC)"));
        } else if (p != null && (RebootPlans.EXPIRED.equals(p.state()) || RebootPlans.FAILED.equals(p.state()))) {
            notes.add(new Note("reboot-window", "warn", "restart u prozoru " + p.windowStart() + ": "
                    + p.message()));
        }
        if (v.status() == null && notes.isEmpty()) return Optional.empty();
        return Optional.of(v.status() == null ? new Hint(0, false, notes)
                : new Hint(v.status().security(), v.status().rebootRequired(), notes));
    }

    /**
     * Uklonjeni node: stanje ažuriranja se briše, a planovi restarta u kojima je, a još nisu završili, se otkazuju
     * (ostali nodeovi iz takvog plana čekaju novo ažuriranje; pažnja "treba restart" ostaje).
     */
    @Override
    public void forget(String node) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM node_os_status WHERE node = ?")) {
            ps.setString(1, node);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje stanja ažuriranja noda " + node + " nije uspjelo", e);
        }
        int cancelled = plans.cancelOpen(node, "node uklonjen: " + node);
        if (cancelled > 0) LOG.infof("Otkazano planova restarta s uklonjenim nodeom %s: %d", node, cancelled);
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
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("Zapis stanja ažuriranja noda " + node + " nije uspio", e);
        }
    }

    static String summary(OsUpdateStatus s) {
        return s.available() + " ažuriranja, od toga " + s.security() + " sigurnosnih"
                + (s.rebootRequired() ? "; treba restart" : "");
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

    static ExecResult must(NodeExecutor ex, String cmd, Duration timeout) {
        ExecResult r = ex.exec(cmd, timeout);
        if (!r.ok()) throw new IllegalStateException("'" + cmd + "' je vratio " + r.exitCode() + ": " + tail(r));
        return r;
    }

    static String tail(ExecResult r) {
        String s = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
        return lastLines(s, 5);
    }

    static String lastLines(String s, int n) {
        List<String> lines = s.lines().toList();
        return String.join("\n", lines.subList(Math.max(0, lines.size() - n), lines.size()));
    }

    static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
