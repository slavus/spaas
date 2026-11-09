package net.slavus.spaas.osupdate;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.TestAudit;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;

/**
 * Klaster za testove ažuriranja OS-a (sve u UTC, lažni sat koji pomiče lažno spavanje):
 * <ul>
 *   <li>{@code edge}: preuzeti server (bez {@code origin}), Ubuntu, spaas Caddy u {@code /srv/caddy}</li>
 *   <li>{@code n1}, {@code n4}: iz čarobnjaka, Ubuntu, bez servisa, prozor ažuriranja Sun 03:00-05:00</li>
 *   <li>{@code n2}: iz čarobnjaka, Rocky, servis {@code app} (kontejneri web i db, s backupom)</li>
 *   <li>{@code n3}: iz čarobnjaka, Ubuntu, servis {@code shop} (kontejner shop, bez backupa), isti prozor</li>
 * </ul>
 * Svaki node ima WG javni ključ u gitu. Simulirani node ({@link Sim}) odgovara na naredbe stanja, nadogradnje i
 * restarta; nakon restarta mijenja {@code boot_id}, a može biti nedostupan nekoliko pokušaja spajanja.
 */
final class OsUpdateFixture {

    /** Nedjelja 8. 11. 2026. u 01:00 UTC. */
    static final Instant START = Instant.parse("2026-11-08T01:00:00Z");

    final JGitStore store;
    final DataSource ds;
    final Audit audit;
    final JobService jobs;
    final NodeOps ops = new NodeOps();
    final AtomicReference<Instant> now = new AtomicReference<>(START);
    final List<Duration> sleeps = new CopyOnWriteArrayList<>();
    final Map<String, Sim> nodes = new ConcurrentHashMap<>();
    final List<String> backupsStarted = new CopyOnWriteArrayList<>();
    final Set<String> failingBackups = ConcurrentHashMap.newKeySet();
    /** Redoslijed početka nadogradnje po nodeu (za redoslijed postupnog ažuriranja). */
    final List<String> upgradeOrder = new CopyOnWriteArrayList<>();
    /** Id-jevi svih pokrenutih poslova, redom. */
    final List<String> jobIds = new CopyOnWriteArrayList<>();
    final NodeExecutors executors = this::executor;
    final ServiceDeployer.Sleeper sleeper = d -> {
        sleeps.add(d);
        now.updateAndGet(t -> t.plus(d));
    };

    /** Stanje simuliranog noda. */
    final class Sim {
        final String name;
        final boolean rhel;
        final RecordingExecutor ex = new RecordingExecutor();
        volatile String bootId = "boot-1";
        volatile boolean rebooted;
        volatile boolean rebootRequired;
        volatile boolean rebootRequiredAfterUpgrade;
        volatile boolean liveRestore = true;
        /** Izlaz {@code docker info} (null: odgovara prema {@link #liveRestore}). */
        volatile ExecResult dockerInfo;
        volatile boolean dockerInstalled = true;
        /** Izlaz nadogradnje. */
        volatile int upgradeExit = 0;
        volatile String systemdVersion = "systemd 252 (252.5-2ubuntu3)\n+PAM +AUDIT";
        /** Sadržaj oznake zadržanih paketa Dockera (null: datoteka ne postoji). */
        volatile List<String> heldFile;
        /** Paketi Dockera koje bi {@code apt-mark hold} zadržao. */
        volatile List<String> holdable = List.of("docker-ce", "containerd.io");
        /** RHEL bez dodatka needs-restarting: izlaz popisa kernela i pokrenuti kernel. */
        volatile boolean needsRestartingMissing;
        volatile ExecResult kernels = new ExecResult(0, "5.14.0-427.13.1.el9_4.x86_64\n", "");
        volatile String runningKernel;
        /** Neuspjeli pokušaji spajanja nakon restarta. */
        final AtomicInteger downAfterReboot = new AtomicInteger(2);
        /** Broj provjera handshakea nakon restarta koje još vraćaju handshake od 20 s prije restarta. */
        final AtomicInteger staleHandshakes = new AtomicInteger(0);
        /** Broj čitanja boot_id nakon naredbe restarta koja još vraćaju stari (node se još nije spustio). */
        final AtomicInteger oldBootReads = new AtomicInteger(0);
        volatile Instant rebootAt;
        /** Trajanje nadogradnje (pomiče lažni sat). */
        volatile Duration upgradeTakes = Duration.ofMinutes(3);
        /** Compose projekt → kontejneri koji rade; nakon restarta {@link #afterReboot} ako je zadano. */
        final Map<String, List<String>> running = new ConcurrentHashMap<>();
        final Map<String, List<String>> afterReboot = new ConcurrentHashMap<>();

        Sim(String name, boolean rhel) {
            this.name = name;
            this.rhel = rhel;
            this.runningKernel = rhel ? "5.14.0-427.13.1.el9_4.x86_64" : "6.8.0-41-generic";
            ex.when(NodeUpdateJob.BOOT_ID::equals, () -> new ExecResult(0, (rebooted
                    && oldBootReads.getAndUpdate(i -> Math.max(0, i - 1)) > 0 ? "boot-1" : bootId) + "\n", ""));
            ex.when(NodeUpdateJob.REBOOT::equals, () -> {
                rebooted = true;
                rebootAt = now.get();
                bootId = "boot-" + now.get().getEpochSecond();
                rebootRequired = false;
                return new ExecResult(0, "", "");
            });
            ex.when(NodeUpdateJob.LIVE_RESTORE::equals, () -> dockerInfo != null ? dockerInfo
                    : new ExecResult(0, liveRestore + "\n", ""));
            ex.when(c -> c.equals(NodeUpdateJob.DOCKER_INSTALLED_RHEL) || c.equals(NodeUpdateJob.DOCKER_INSTALLED_DEB),
                    () -> new ExecResult(dockerInstalled ? 0 : 1, "", ""));
            ex.when(NodeUpdateJob.HOLD::equals, () -> {
                heldFile = new java.util.ArrayList<>(holdable);
                return new ExecResult(0, String.join("\n", holdable) + "\n", "");
            });
            ex.when(NodeUpdateJob.RELEASE_HELD::equals, () -> {
                List<String> h = heldFile;
                heldFile = null;
                return new ExecResult(0, h == null ? "" : String.join("\n", h) + "\n", "");
            });
            ex.when(OsUpdateStatusService.HELD_EXISTS::equals,
                    () -> new ExecResult(heldFile != null && !heldFile.isEmpty() ? 0 : 1, "", ""));
            ex.when(NodeUpdateJob.SYSTEMD_VERSION::equals, () -> new ExecResult(0, systemdVersion + "\n", ""));
            ex.when(c -> c.contains(" ps --format json"), () -> ps(lastCommand()));
            ex.when(OsUpdateStatusService.DEB_REBOOT_REQUIRED::equals,
                    () -> new ExecResult(rebootRequired ? 0 : 1, "", ""));
            ex.when(OsUpdateStatusService.DNF_NEEDS_RESTARTING::equals, () -> needsRestartingMissing
                    ? new ExecResult(1, "", "No such command: needs-restarting. Please use /usr/bin/dnf --help")
                    : rebootRequired ? new ExecResult(1, resource("rocky9-needs-restarting-yes.txt"), "")
                    : new ExecResult(0, resource("rocky9-needs-restarting-no.txt"), ""));
            ex.when(OsUpdateStatusService.KERNELS::equals, () -> kernels);
            ex.when(c -> c.contains("dnf -y upgrade") || c.contains("full-upgrade"), () -> {
                upgradeOrder.add(name);
                now.updateAndGet(t -> t.plus(upgradeTakes));
                if (upgradeExit != 0) return new ExecResult(upgradeExit, "", "E: Sub-process /usr/bin/dpkg returned an "
                        + "error code (1)");
                rebootRequired = rebootRequiredAfterUpgrade;
                return new ExecResult(0, "Complete!\n", "");
            });
            ex.when(OsUpdateStatusService.DNF_CHECK::equals,
                    () -> new ExecResult(100, resource("rocky9-check-update.txt"), ""));
            ex.when(OsUpdateStatusService.DNF_SECURITY::equals,
                    () -> new ExecResult(0, resource("rocky9-updateinfo-security.txt"), ""));
            ex.when(OsUpdateStatusService.RPM_QA::equals,
                    () -> new ExecResult(0, resource("rocky9-rpm-qa.txt"), ""));
            ex.when(OsUpdateStatusService.DNF_REPOS::equals,
                    () -> new ExecResult(0, resource("rocky9-repolist.txt"), ""));
            ex.when(OsUpdateStatusService.APT_UPGRADABLE::equals,
                    () -> new ExecResult(0, resource("ubuntu2404-apt-list-upgradable.txt"), ""));
            ex.when(OsUpdateStatusService.APT_POLICY::equals,
                    () -> new ExecResult(0, resource("ubuntu2404-apt-cache-policy.txt"), ""));
            ex.when(OsUpdateStatusService.KERNEL::equals, () -> new ExecResult(0, runningKernel + "\n", ""));
            ex.when(OsUpdateStatusService.BOOT_TIME::equals, () -> new ExecResult(0, "1792088048\n", ""));
        }

        private String lastCommand() {
            List<String> c = ex.commands();
            return c.get(c.size() - 1);
        }

        private ExecResult ps(String command) {
            Matcher m = PROJECT.matcher(command);
            String project = m.find() ? m.group(1) : command.contains("/caddy/compose.yml") ? "caddy" : "?";
            List<String> up = rebooted && afterReboot.containsKey(project) ? afterReboot.get(project)
                    : running.getOrDefault(project, project.equals("caddy") ? List.of("caddy") : List.of());
            StringBuilder sb = new StringBuilder();
            for (String c : up) sb.append("{\"Service\":\"").append(c).append("\",\"State\":\"running\"}\n");
            return new ExecResult(0, sb.toString(), "");
        }

        /** Naredbe na nodeu. */
        List<String> commands() {
            return ex.commands();
        }
    }

    private static final Pattern PROJECT = Pattern.compile("--project-name (\\S+)");

    OsUpdateFixture(Path tmp) throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        Map<String, String> files = new LinkedHashMap<>();
        files.put("cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: admin@test.local\n"
                + "tlsMode: internal\nedgeNode: edge\nbasePath: /srv\n");
        String ubuntu = "os: {id: ubuntu, version: \"24.04\", family: debian}\n";
        files.put("nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:e\nwgIp: 10.10.0.1\n" + ubuntu);
        files.put("nodes/n1.yml", "name: n1\naddress: 203.0.113.2\nhostKey: SHA256:a\nwgIp: 10.10.0.2\n"
                + "origin: spaas\nupdates: {window: \"Sun 03:00-05:00\"}\n" + ubuntu);
        files.put("nodes/n2.yml", "name: n2\naddress: 203.0.113.3\nhostKey: SHA256:b\nwgIp: 10.10.0.3\n"
                + "origin: spaas\nos: {id: rocky, version: \"9.4\", family: rhel}\n");
        files.put("nodes/n3.yml", "name: n3\naddress: 203.0.113.4\nhostKey: SHA256:c\nwgIp: 10.10.0.4\n"
                + "origin: spaas\nupdates: {window: \"Sun 03:00-05:00\"}\n" + ubuntu);
        files.put("nodes/n4.yml", "name: n4\naddress: 203.0.113.5\nhostKey: SHA256:d\nwgIp: 10.10.0.5\n"
                + "origin: spaas\nupdates: {window: \"Sun 03:00-05:00\"}\n" + ubuntu);
        files.put("services/app/app.yml", "name: app\nnode: n2\nbackup: {schedule: \"0 3 * * *\"}\n");
        files.put("services/shop/app.yml", "name: shop\nnode: n3\n");
        for (String n : List.of("edge", "n1", "n2", "n3", "n4")) {
            files.put("wireguard/peers/" + n + ".pub", n.toUpperCase().charAt(0) + "A".repeat(42) + "=\n");
        }
        for (var e : files.entrySet()) {
            Path f = dir.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
        }
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("seed").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.fetchAndFastForward();
        ds = TestDb.create(tmp.resolve("state.db"));
        audit = TestAudit.of(ds);
        jobs = new JobService(audit) {
            @Override
            public String start(String title, String user, java.util.function.Consumer<Job> work) {
                String id = super.start(title, user, work);
                jobIds.add(id);
                return id;
            }
        };
        for (String n : List.of("edge", "n1", "n3", "n4")) nodes.put(n, new Sim(n, false));
        nodes.put("n2", new Sim("n2", true));
        nodes.get("edge").ex.spaasCaddy("/srv/caddy");
        nodes.get("n2").running.put("app", List.of("web", "db"));
        nodes.get("n3").running.put("shop", List.of("shop"));
    }

    private NodeExecutor executor(String name) {
        Sim s = nodes.get(name);
        if (s == null) throw new IllegalStateException("nepoznat node " + name);
        if (s.rebooted && s.downAfterReboot.getAndUpdate(i -> Math.max(0, i - 1)) > 0) {
            throw new IllegalStateException("Povezivanje na " + name + " nije uspjelo: Connection refused");
        }
        return s.ex;
    }

    Sim node(String name) {
        return nodes.get(name);
    }

    /** Handshakeovi peerova na edgeu: nakon restarta edgea svježi (5 s), inače stari (10 min). */
    Map<String, Optional<Duration>> allHandshakes() {
        Sim e = nodes.get("edge");
        Duration age = !e.rebooted ? Duration.ofMinutes(10)
                : e.staleHandshakes.getAndUpdate(i -> Math.max(0, i - 1)) > 0
                ? Duration.between(e.rebootAt.minusSeconds(20), now.get()) : Duration.ofSeconds(5);
        Map<String, Optional<Duration>> out = new LinkedHashMap<>();
        for (String n : List.of("n1", "n2", "n3", "n4")) out.put(n.toUpperCase() + "A".repeat(42) + "=", Optional.of(age));
        return out;
    }

    /**
     * Handshake: prije restarta star 10 min; nakon restarta prvih {@code staleHandshakes} provjera vraća handshake od
     * 20 s prije restarta (mlađi od 3 min, ali stari), zatim svjež od 5 s.
     */
    Optional<Duration> handshake(String node) {
        Sim s = nodes.get(node);
        if (!s.rebooted) return Optional.of(Duration.ofMinutes(10));
        if (s.staleHandshakes.getAndUpdate(i -> Math.max(0, i - 1)) > 0) {
            return Optional.of(Duration.between(s.rebootAt.minusSeconds(20), now.get()));
        }
        return Optional.of(Duration.ofSeconds(5));
    }

    OsUpdateStatusService status() {
        return new OsUpdateStatusService(store, executors, jobs, ds, ops, now::get, true);
    }

    NodeUpdateJob job() {
        return job(status());
    }

    NodeUpdateJob job(OsUpdateStatusService status) {
        return new NodeUpdateJob(store, executors, jobs, audit, ds, ops, status, this::backup,
                new NodeUpdateJob.Handshakes() {
                    @Override
                    public Optional<Duration> age(String node) {
                        return handshake(node);
                    }

                    @Override
                    public Map<String, Optional<Duration>> all() {
                        return allHandshakes();
                    }
                }, new ServiceDeployer(sleeper, Duration.ofSeconds(5), Duration.ofMinutes(1)), now::get, sleeper, true);
    }

    private String backup(String svc, String user) {
        backupsStarted.add(svc);
        return jobs.start("Backup " + svc, user, job -> {
            if (failingBackups.contains(svc)) {
                job.step("Izvođenje skripte backupa").fail("Backup nije uspio: restic: repository locked");
            } else {
                job.step("Izvođenje skripte backupa").ok("izlaz 0");
            }
        });
    }

    /** Čeka kraj posla (najviše 30 s) i vraća snimku. */
    Job.Snapshot await(String jobId) {
        Job job = jobs.get(jobId).orElseThrow();
        if (!job.await(Duration.ofSeconds(30))) throw new AssertionError("posao nije završio: " + job.snapshot());
        return job.snapshot();
    }

    /** Poslovi pokrenuti nakon prvih {@code before}. */
    List<Job> startedJobs(int before) {
        return jobIds.subList(before, jobIds.size()).stream().map(id -> jobs.get(id).orElseThrow()).toList();
    }

    /** Zadnje stanje ažuriranja noda s jednim paketom (npr. docker-ce s novom glavnom inačicom). */
    void commitStatus(String node, String pkg, String current, String available) {
        OsUpdateStatus st = new OsUpdateStatus(node, 1, 0, false, "k", null, List.of(), now.get(),
                List.of(new OsUpdateStatus.PackageUpdate(pkg, current, available, false)), false);
        try (var c = ds.getConnection(); var ps = c.prepareStatement("INSERT OR REPLACE INTO node_os_status(node, "
                + "checked_at, status_json) VALUES (?,?,?)")) {
            ps.setString(1, node);
            ps.setString(2, now.get().toString());
            ps.setString(3, OsUpdateStatusService.JSON.writeValueAsString(st));
            ps.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    void commit(Map<String, String> files) {
        RepoLock.run(() -> {
            Map<String, byte[]> writes = new LinkedHashMap<>();
            files.forEach((k, v) -> writes.put(k, v.getBytes(StandardCharsets.UTF_8)));
            CommitPush.run(store, store.head(), writes, Set.of(), "test", "test");
        });
    }

    static String resource(String name) {
        try (InputStream in = OsUpdateFixture.class.getResourceAsStream("/osupdate/" + name)) {
            if (in == null) throw new IllegalStateException("nema fiksture " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
