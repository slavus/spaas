package net.slavus.spaas.change;

import static net.slavus.spaas.change.ServiceMove.fail;
import static net.slavus.spaas.change.ServiceMove.message;
import static net.slavus.spaas.change.ServiceMove.sleep;
import static net.slavus.spaas.change.ServiceMove.tail;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitTrailers;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.upgrade.DataDirShell;
import net.slavus.spaas.upgrade.KeptDirs;
import net.slavus.spaas.upgrade.RegistryPull;

/**
 * Jedan posao premještanja ({@link ServiceMove#start}); izvodi se kao vlasnik oba noda i servisa. Koraci:
 * <ol>
 *   <li>compose na izvoru odgovara gitu, cilj nema {@code <base>/<svc>}, HTTPS prije, provjera čitanja repozitorija
 *       s cilja ({@link net.slavus.spaas.backup.RestoreService#probeRead}) — sve dok izvor još radi;</li>
 *   <li>skripta backupa i hladna snimka na izvoru (faza {@code stopped});</li>
 *   <li>podaci na cilju (faza {@code target});</li>
 *   <li>commit s novim nodeom i primjena (sukob s remoteom: ponovni pokušaj), HTTPS;</li>
 *   <li>backup na cilju, gašenje i premještanje izvora.</li>
 * </ol>
 * Povratak prije commita: izvor {@code up -d}, pa čišćenje djelomičnog cilja; kad se ne zna je li commit pushan,
 * cilj se ne dira (pažnja). Nakon commita: commit povratka; ako njegova primjena ne dođe do Caddyja, izvor se pokreće
 * i Caddyfile iz gita primjenjuje izravno, a cilj se gasi tek kad promet ide na izvor.
 */
final class MoveJob {

    private static final Pattern INODE = Pattern.compile("^\\d+:\\d+$");
    private static final int COMMIT_ATTEMPTS = 3;

    /** Ishod provjere je li commit premještanja na remoteu. */
    enum Landed { YES, NO, UNKNOWN }

    private final ServiceMove m;
    final Job job;
    final ServiceMove.Target t;
    final String user;
    final String svc;
    final String srcCmd;
    final String tgtCmd;
    final String ts = KeptDirs.ts(Instant.now());
    final List<String> containers;
    String backupTs;
    boolean httpsBaselineOk;
    boolean targetCreated;
    /** Commit premještanja (i kad primjena nije uspjela). */
    String commit;
    /** Push je javio grešku, a remote nije bilo moguće pročitati. */
    boolean commitUnknown;
    /**
     * Servis ostaje čuvan ({@link MoveRuns#GUARD_REASON}, stanje {@link MoveRuns#COMMIT_UNKNOWN}): ne zna se je li
     * commit premještanja na remoteu, a izvor radi.
     */
    boolean guard;
    /** Commit povratka je pushan (git opet drži servis na izvoru). */
    boolean revertCommitted;
    String outcome = MoveRuns.ABORTED;
    /** Kamo je nakon povratka premješten direktorij cilja (ili null). */
    String targetAside;
    String detail;

    MoveJob(ServiceMove m, Job job, ServiceMove.Target t, String user) {
        this.m = m;
        this.job = job;
        this.t = t;
        this.user = user;
        this.svc = t.spec().name();
        this.srcCmd = ComposeCmd.of(t.sourceBase(), svc);
        this.tgtCmd = ComposeCmd.of(t.targetBase(), svc);
        this.containers = ComposeFile.parse(t.compose()).containers();
    }

    void run() {
        // 0.-2. izvor: stanje i provjere (sve dok radi), skripta backupa, hladna snimka (servis ostaje zaustavljen)
        try (NodeExecutor src = m.executors.forNode(t.source())) {
            prepare(src);
            JobStep s = job.step("Instalacija skripte backupa na nodeu " + t.source());
            m.installer.installService(svc);
            String error = m.installer.errors().get(svc);
            if (error != null) {
                fail(s, "Skripta backupa nije instalirana, premještanje nije krenulo (ništa nije promijenjeno): "
                        + error);
            }
            s.ok("");
            // trajni zapis prije zaustavljanja: nakon pada kontrolera izvor se vraća u rad
            m.runs.phase(job.id(), MoveRuns.STOPPED);
            try {
                backupTs = m.backups.runForMove(src, job, svc);
                job.log("Snimka za premještanje: " + backupTs + " (servis " + svc + " je zaustavljen)");
            } catch (RuntimeException e) {
                sourceBack("Backup prije premještanja nije uspio: " + message(e));
                throw e;
            } finally {
                try {
                    m.backups.sync(svc);
                } catch (RuntimeException e) {
                    ServiceMove.LOG.warnf("Sinkronizacija stanja backupa %s nije uspjela: %s", svc, e.getMessage());
                }
            }
        }

        // 3. cilj: samo podaci (aplikacija se ne pokreće na praznom _data)
        try {
            m.runs.phase(job.id(), MoveRuns.TARGET);
            targetCreated = true;
            RestorePlan p = m.restore.planMove(svc, backupTs, t.target());
            m.restore.restoreOnto(p, job);
        } catch (RuntimeException e) {
            sourceBack("Vraćanje podataka na " + t.target() + " nije uspjelo: " + message(e));
            cleanTarget();
            throw e;
        }

        // 4.-5. commit s novim nodeom (primjena na cilju, Caddy ruta) i HTTPS
        try {
            commit();
            try {
                m.runs.phase(job.id(), MoveRuns.COMMITTED);
            } catch (RuntimeException e) {
                // zapis faze nije uvjet: odluke nakon pada idu po gitu
                job.log("Upozorenje: faza premještanja nije zapisana: " + message(e));
            }
            postHooks();
            if (t.spec().domain() != null) https();
        } catch (RuntimeException e) {
            if (commitUnknown) {
                unknownCommit(message(e));
            } else if (commit == null) {
                sourceBack("Commit nije uspio: " + message(e));
                cleanTarget();
            } else {
                revert(message(e));
            }
            throw e;
        }

        // 6. backup na cilju, gašenje i premještanje izvora
        outcome = MoveRuns.OK;
        backupOnTarget();
        try {
            m.runs.phase(job.id(), MoveRuns.CLEANUP);
        } catch (RuntimeException e) {
            job.log("Upozorenje: faza premještanja nije zapisana: " + message(e));
        }
        cleanSource();
        // servis koji se vratio na node na kojem je prije bio: /backups/<svc> ondje su opet njegove snimke
        try {
            m.kept.forget(t.target(), KeptDirs.backupsOf(svc));
        } catch (RuntimeException e) {
            job.log("Upis " + KeptDirs.backupsOf(svc) + " na " + t.target() + " nije obrisan: " + message(e));
        }
        detail = t.source() + " na " + t.target() + ", commit " + commit;
        job.log("Premještanje gotovo: " + svc + " radi na nodeu " + t.target() + " (commit " + commit + ")");
    }

    /**
     * Compose na izvoru je onaj iz gita, cilj nema {@code <base>/<svc>}, HTTPS prije promjena i provjera da cilj
     * čita repozitorij servisa; ništa se ne mijenja.
     */
    private void prepare(NodeExecutor src) {
        JobStep s = job.step("Stanje servisa na nodeovima " + t.source() + " i " + t.target());
        byte[] onNode = src.read(t.sourceBase() + "/" + svc + "/compose.yml").orElse(null);
        if (onNode == null || !Arrays.equals(onNode, t.compose())) {
            fail(s, "SERVICE_NOT_IN_SYNC: compose.yml na nodeu " + t.source() + (onNode == null ? " ne postoji"
                    : " se razlikuje od gita (drift ili neprimijenjena promjena)") + "; najprije uskladi servis. Ništa"
                    + " nije promijenjeno.");
        }
        Boolean exists = m.targetDirExists(t);
        if (exists == null) fail(s, "Direktorij " + t.targetBase() + "/" + svc + " na " + t.target() + " nije"
                + " provjeren; ništa nije promijenjeno");
        if (exists) fail(s, ServiceMove.targetNotEmpty(t).violations().getFirst().message()
                + " Ništa nije promijenjeno.");
        if (t.spec().domain() != null) {
            HttpsProbe.Result h = HttpsProbe.check(m.executors, t.state(), t.spec().domain(), 2, m.httpsDelay);
            httpsBaselineOk = h instanceof HttpsProbe.Ok;
            if (!httpsBaselineOk) {
                job.log("Upozorenje: prije premještanja " + h.message() + "; HTTPS neće odlučivati o povratku.");
            }
        }
        s.ok("compose.yml odgovara gitu, " + t.targetBase() + "/" + svc + " na " + t.target() + " ne postoji");
        // čitanje repozitorija s cilja: vjerodajnice ili prefiks koji ne dopušta čitanje otkrivaju se prije zastoja
        m.restore.probeRead(svc, t.target(), job);
        // imagei na cilju prije zaustavljanja izvora: pull nije dio zastoja, a neuspjeh ništa ne mijenja
        prePull();
    }

    /** {@code docker pull} imagea servisa koji još nisu na cilju (vjerodajnice registryja samo za taj pull). */
    private void prePull() {
        List<String> images;
        try {
            ComposeFile cf = ComposeFile.parse(t.compose());
            images = cf.containers().stream().map(cf::image).filter(i -> i != null && !i.isBlank()).distinct()
                    .toList();
        } catch (RuntimeException e) {
            return;
        }
        if (images.isEmpty()) return;
        try (NodeExecutor ex = m.executors.forNode(t.target())) {
            for (String image : images) {
                ExecResult has = ex.exec("docker image inspect " + quote(image) + " >/dev/null 2>&1", ServiceMove.SHORT);
                if (has.ok()) continue;
                JobStep s = job.step("Dohvat imagea " + image + " na nodeu " + t.target());
                net.slavus.spaas.upgrade.ImageRef ref;
                try {
                    ref = net.slavus.spaas.upgrade.ImageRef.parse(image);
                } catch (IllegalArgumentException e) {
                    fail(s, "Image " + image + " se ne može pročitati; ništa nije promijenjeno");
                    return;
                }
                java.util.Optional<net.slavus.spaas.upgrade.RegistryCredentials.Creds> creds = m.registries == null
                        || m.registries.insecure(ref.registry()) ? java.util.Optional.empty()
                        : m.registries.get(ref.registry());
                try {
                    RegistryPull.pull(ex, "docker", image, ref, creds, s);
                } catch (IllegalStateException e) {
                    throw new ServiceMove.StepFailed(e.getMessage() + "; ništa nije promijenjeno");
                }
            }
        }
    }

    /**
     * Commit kroz ChangeService (vlasnik oba noda i servisa): compose i hostPort za cilj, primjena, Caddy. Sukob s
     * remoteom (nepovezan commit u međuvremenu) se ponavlja do {@value #COMMIT_ATTEMPTS} puta uz ponovnu provjeru.
     */
    private void commit() {
        JobStep s = job.step("Commit s nodeom " + t.target() + " i primjena");
        ChangeResult res = null;
        for (int attempt = 1; res == null; attempt++) {
            Snap snap = snap();
            ClusterState now = snap.state();
            String head = snap.head();
            ServiceSpec current = now.services().get(svc);
            if (current == null || !current.isManaged() || !t.source().equals(current.node())
                    || !Arrays.equals(t.compose(), now.compose(svc))) {
                fail(s, "Servis " + svc + " se u gitu u međuvremenu promijenio (obrisan, premješten ili izmijenjen);"
                        + " premještanje se vraća");
            }
            try {
                res = m.changes.save(new ChangeRequest(svc, ServiceMove.movedCompose(now, current, t.compose(),
                        now.nodes().get(t.target())), ServiceMove.movedSpec(current, t.target()), null,
                        svc + ": premješten s " + t.source() + " na " + t.target(), true, head, user, false, false,
                        null, Map.of(CommitTrailers.BACKUP, backupTs)));
            } catch (ConflictException e) {
                if (attempt >= COMMIT_ATTEMPTS) fail(s, "Commit nije uspio (remote se stalno mijenja): " + message(e));
                job.log("Remote se promijenio prije commita; ponovni pokušaj " + (attempt + 1));
            } catch (RuntimeException e) {
                Landed landed = landed(svc, t.target());
                if (landed == Landed.UNKNOWN) {
                    commitUnknown = true;
                    fail(s, "Push je javio grešku (" + message(e) + "), a remote nije pročitan");
                }
                if (landed == Landed.NO) fail(s, "Commit nije uspio: " + message(e));
                // push je javio grešku, ali remote ima commit: primjena nije izvedena
                commit = latestCommit();
                fail(s, "Push je javio grešku (" + message(e) + "), ali remote ima commit " + commit
                        + "; primjena nije izvedena");
            }
        }
        commit = res.commit();
        job.log("commit " + res.commit());
        if (!res.applied()) {
            fail(s, "Commit " + res.commit() + " je pushan, ali primjena na " + t.target() + " nije uspjela: "
                    + res.applyError());
        }
        s.ok("commit " + res.commit() + ", servis radi na " + t.target());
    }

    /** Je li remote servis na nodeu {@code node}; dohvat se ponavlja, a bez njega ishod je nepoznat. */
    private Landed landed(String svc, String node) {
        for (Duration wait : m.reconnectDelays) {
            sleep(wait);
            try {
                return RepoLock.run(() -> {
                    m.git.fetchAndFastForward();
                    ServiceSpec s = ClusterState.load(m.git).services().get(svc);
                    return s != null && node.equals(s.node()) ? Landed.YES : Landed.NO;
                });
            } catch (RuntimeException e) {
                job.log("Dohvat remotea nakon greške pusha nije uspio: " + message(e));
            }
        }
        return Landed.UNKNOWN;
    }

    private String latestCommit() {
        try {
            return RepoLock.run(() -> {
                var log = m.git.log(1, RepoPaths.serviceDir(svc));
                return log.isEmpty() ? null : log.getFirst().id();
            });
        } catch (RuntimeException e) {
            return "?";
        }
    }

    private void https() {
        String domain = t.spec().domain();
        JobStep s = job.step("Provjera HTTPS-a");
        ClusterState now = RepoLock.run(() -> ClusterState.load(m.git));
        if (!httpsBaselineOk) {
            HttpsProbe.Result h = HttpsProbe.check(m.executors, now, domain, 1, Duration.ZERO);
            s.ok("upozorenje: " + h.message() + " (ni prije premještanja nije radio, ne odlučuje o povratku)");
            return;
        }
        HttpsProbe.Result h = HttpsProbe.check(m.executors, now, domain, m.httpsAttempts, m.httpsDelay);
        switch (h) {
            case HttpsProbe.Ok ok -> s.ok(ok.message());
            case HttpsProbe.BadStatus bad -> fail(s, bad.message());
            case HttpsProbe.Unreachable u -> {
                job.log("Upozorenje: " + u.message());
                s.ok("upozorenje: " + u.message());
            }
        }
    }

    /**
     * Post hookovi premještenog servisa na cilju nakon primjene, prije HTTPS-a: snimka za premještanje nastaje nakon
     * pre hookova (npr. način održavanja), pa podaci na cilju nose to stanje. Ne baca: podaci i commit su na cilju,
     * a o povratku odlučuje HTTPS; neuspjeh ostaje upozorenje u poslu (izvedi hook ručno).
     */
    private void postHooks() {
        List<String> post = t.spec().backup() == null || t.spec().backup().post() == null ? List.of()
                : t.spec().backup().post();
        if (post.isEmpty()) return;
        String dir = t.targetBase() + "/" + svc;
        try (NodeExecutor tgt = m.executors.forNode(t.target())) {
            for (String h : post) {
                JobStep s = job.step("Post hook na nodeu " + t.target() + ": " + h.trim());
                String why;
                try {
                    ExecResult r = net.slavus.spaas.backup.RestoreService.inNode(tgt,
                            net.slavus.spaas.backup.BackupPlanner.hookShell(dir, h), ServiceMove.TIMEOUT);
                    why = r.ok() ? null : tail(r);
                } catch (RuntimeException e) {
                    why = message(e);
                }
                if (why == null) {
                    s.ok("");
                } else {
                    job.log("Upozorenje: post hook nije uspio na " + t.target() + " (servis je premješten; izvedi ga"
                            + " ručno): " + why);
                    s.ok("upozorenje: post hook nije uspio: " + why);
                }
            }
        }
    }

    /** Skripta, raspored i restic lozinka prate servis na cilj; izvor gubi svoje. Ne baca. */
    private void backupOnTarget() {
        JobStep s = job.step("Backup na nodeu " + t.target());
        List<String> problems = new ArrayList<>();
        try {
            m.installer.uninstallService(t.source(), svc);
        } catch (RuntimeException e) {
            problems.add("skripta na " + t.source() + " nije uklonjena: " + message(e));
        }
        m.installer.installService(svc);
        String error = m.installer.errors().get(svc);
        if (error != null) problems.add("instalacija na " + t.target() + ": " + error);
        if (problems.isEmpty()) {
            s.ok("skripta i raspored na " + t.target());
        } else {
            job.log("Upozorenje: " + String.join("; ", problems));
            s.ok("upozorenje: " + String.join("; ", problems));
        }
    }

    /**
     * Izvor: {@code down} (bez {@code -v}), pa {@code <base>/<svc>} preimenovanjem u
     * {@code <base>/.spaas-moved/<svc>-<ts>} (upis s inodeom prije preimenovanja) i {@code /backups/<svc>} na
     * {@value ServiceMove#BACKUPS_KEEP_DAYS} dana. Neuspjeh ostavlja direktorij na mjestu s pažnjom; servis je već
     * premješten, pa posao ne pada. Ne baca.
     */
    private void cleanSource() {
        JobStep s = job.step("Gašenje servisa na nodeu " + t.source());
        String dir = t.sourceBase() + "/" + svc;
        String dest = t.sourceBase() + "/.spaas-moved/" + svc + "-" + ts;
        String problem = null;
        boolean removed = false;
        for (Duration wait : m.reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = m.executors.forNode(t.source())) {
                if (!removed) {
                    ExecResult down = ex.exec(RegistryPull.bounded(ServiceMove.TIMEOUT, srcCmd + " down"),
                            ServiceMove.TIMEOUT.plusMinutes(1));
                    if (!down.ok()) {
                        problem = "docker compose down nije uspio: " + tail(down);
                        break;
                    }
                    removed = true;
                }
                String err = moveAside(ex, t.source(), dir, dest);
                if (err != null) {
                    problem = err;
                    break;
                }
                m.kept.keep(svc, t.source(), KeptDirs.backupsOf(svc), ServiceMove.REASON,
                        m.kept.today().plusDays(ServiceMove.BACKUPS_KEEP_DAYS));
                s.ok(dir + " je u " + dest + " (" + ServiceMove.KEEP_DAYS + " dana), " + KeptDirs.backupsOf(svc) + " "
                        + ServiceMove.BACKUPS_KEEP_DAYS + " dana");
                return;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
                job.log("Gašenje izvora: " + problem);
            }
        }
        String containersState = removed ? "kontejneri su uklonjeni (docker compose down)"
                : "kontejneri izvora su zaustavljeni, ali nisu uklonjeni; uz restart: always Docker ih pokreće nakon"
                        + " svog restarta, pa ih ukloni (" + srcCmd + " down)";
        try {
            m.kept.hold(svc, t.source(), dir, "servis je premješten na " + t.target() + ", ali izvor nije počišćen ("
                    + problem + "); " + containersState);
        } catch (RuntimeException e) {
            ServiceMove.LOG.warnf("Upis izvora %s nije uspio: %s", dir, e.getMessage());
        }
        job.log("Upozorenje: " + problem + "; " + dir + " na " + t.source() + " ostaje (vidi pažnju servisa); "
                + containersState);
        s.ok("upozorenje: " + problem);
    }

    /**
     * {@code dir} u {@code dest} preimenovanjem (provjera, upis s inodeom, pa {@code rename}); null kad je uspjelo,
     * inače razlog. Upis se briše kad sigurno ništa nije premješteno.
     */
    private String moveAside(NodeExecutor ex, String node, String dir, String dest) {
        ExecResult pre = ex.exec(DataDirShell.bounded(Duration.ofMinutes(5), DataDirShell.movePreflight(dir, dest)),
                Duration.ofMinutes(6));
        String inode = pre.stdout().strip();
        if (!pre.ok() || !INODE.matcher(inode).matches()) {
            return "provjera prije premještanja direktorija nije prošla: " + tail(pre);
        }
        m.kept.keep(svc, node, dest, ServiceMove.REASON, m.kept.today().plusDays(ServiceMove.KEEP_DAYS), inode,
                KeptDirs.ROLE_OLD, null);
        ExecResult mv = ex.exec(DataDirShell.bounded(Duration.ofMinutes(5), DataDirShell.putAside(dir, dest, inode)),
                Duration.ofMinutes(6));
        if (!mv.ok()) {
            if (mv.exitCode() == DataDirShell.NOT_MOVED_EXIT || mv.exitCode() == DataDirShell.RENAME_FAILED_EXIT) {
                m.kept.forget(node, dest);
            }
            return "premještanje " + dir + " nije uspjelo: " + tail(mv);
        }
        return null;
    }

    // ---- povratak ----

    /** Prije commita: izvor {@code up -d} preko nove veze (uz ponovne pokušaje); ishod u {@link #outcome}. */
    private void sourceBack(String why) {
        detail = why;
        if (startSource()) {
            job.rolledBack();
            outcome = MoveRuns.ROLLED_BACK;
        } else {
            outcome = MoveRuns.FAILED;
        }
    }

    private boolean startSource() {
        JobStep s = job.step("Ponovno pokretanje na nodeu " + t.source());
        String problem = null;
        for (Duration wait : m.reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = m.executors.forNode(t.source())) {
                ExecResult up = ex.exec(RegistryPull.bounded(ServiceMove.TIMEOUT, srcCmd + " up -d --pull never"),
                        ServiceMove.TIMEOUT.plusMinutes(1));
                ServiceMove.log(job, up);
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    break;
                }
                DeployResult d = m.deployer.waitReady(ex, srcCmd, containers);
                if (d.ok()) {
                    s.ok("servis radi na " + t.source());
                    return true;
                }
                problem = "servis nije zdrav: " + d.error();
                break;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
                job.log("Pokretanje izvora: " + problem);
            }
        }
        s.fail("Servis na " + t.source() + " nije ponovno pokrenut: " + problem);
        return false;
    }

    /** Cilj: {@code down} bez {@code -v} kad ondje postoji compose; podaci ostaju. Ne baca. */
    private void stopTarget() {
        String dir = t.targetBase() + "/" + svc;
        try (NodeExecutor ex = m.executors.forNode(t.target())) {
            ExecResult down = ex.exec("if [ -f " + quote(dir + "/compose.yml") + " ]; then "
                    + RegistryPull.bounded(ServiceMove.TIMEOUT, tgtCmd + " down") + "; fi",
                    ServiceMove.TIMEOUT.plusMinutes(1));
            if (!down.ok()) job.log("Upozorenje: gašenje na " + t.target() + " nije uspjelo: " + tail(down));
        } catch (RuntimeException e) {
            job.log("Upozorenje: gašenje na " + t.target() + " nije uspjelo: " + message(e));
        }
    }

    /** Cilj: {@code down} i brisanje {@code <base>/<svc>} koji je stvorio ovaj posao. Ne baca. */
    private void cleanTarget() {
        if (!targetCreated) return;
        JobStep s = job.step("Čišćenje na nodeu " + t.target());
        String dir = t.targetBase() + "/" + svc;
        String d = quote(dir);
        try (NodeExecutor ex = m.executors.forNode(t.target())) {
            ExecResult down = ex.exec("if [ -f " + quote(dir + "/compose.yml") + " ]; then " + tgtCmd
                    + " down; fi", ServiceMove.TIMEOUT);
            ServiceMove.log(job, down);
            ExecResult rm = ex.exec("if [ -L " + d + " ]; then echo 'simbolička veza' >&2; exit 5; fi; if [ -e " + d
                    + " ]; then rm -rf -- " + d + "; fi", ServiceMove.TIMEOUT);
            if (!rm.ok()) {
                s.fail(dir + " nije obrisan: " + tail(rm));
                return;
            }
            s.ok(dir + " obrisan");
        } catch (RuntimeException e) {
            s.fail(dir + " na " + t.target() + " nije počišćen: " + message(e) + "; obriši ga ručno");
        }
    }

    /**
     * Nakon commita: novi commit vraća izvorni node (ChangeService s primjenom pokreće izvor i vraća Caddy rutu). Ako
     * primjena ne uspije, izvor se pokreće i Caddyfile iz gita primjenjuje izravno; cilj ide u {@code down} (direktorij
     * u {@code .spaas-moved/}) tek kad promet ide na izvor. Ne baca.
     */
    private void revert(String why) {
        detail = why;
        JobStep s = job.step("Povratak na node " + t.source());
        ChangeResult res = null;
        for (int attempt = 1; res == null; attempt++) {
            try {
                Snap snap = snap();
                ClusterState now = snap.state();
                String head = snap.head();
                ServiceSpec current = now.services().get(svc);
                if (current == null || !t.target().equals(current.node())) {
                    throw new IllegalStateException("servis " + svc + " u gitu više nije na " + t.target());
                }
                ChangeRequest req = new ChangeRequest(svc, t.compose(), t.spec(), null, svc
                        + ": premještanje na " + t.target() + " vraćeno", true, head, user, false, false, null,
                        Map.of());
                res = net.slavus.spaas.caddy.MovePins.asOwner(svc, () -> m.changes.save(req));
            } catch (ConflictException e) {
                if (attempt < COMMIT_ATTEMPTS) {
                    job.log("Remote se promijenio prije commita povratka; ponovni pokušaj " + (attempt + 1));
                    continue;
                }
                revertFailed(s, why, "commit povratka nije uspio: " + message(e));
                return;
            } catch (RuntimeException e) {
                revertFailed(s, why, "commit povratka nije uspio: " + message(e));
                return;
            }
        }
        revertCommitted = true;
        // git opet drži servis na izvoru (sa stvarnim novim smještajem): prikvačena ruta više ne treba
        net.slavus.spaas.caddy.MovePins.unpin(svc);
        job.log("commit povratka " + res.commit());
        // greška instalacije backupa na izvoru (primjena povratka) prije nego što je uklanjanje s cilja obriše
        String installError = m.installer.errors().get(svc);
        if (!res.applied()) {
            job.log("Primjena povratka nije uspjela (" + res.applyError() + "); izvor se pokreće izravno");
            if (!startSource()) {
                // Caddy ostaje na cilju (koji radi) dok izvor ne radi
                revertFailed(s, why, "commit povratka " + res.commit() + " je pushan, ali izvor nije pokrenut; cilj "
                        + t.target() + " i dalje radi");
                return;
            }
            String caddyError = null;
            for (Duration wait : m.reconnectDelays) {
                sleep(wait);
                caddyError = reapplyCaddy();
                if (caddyError == null) break;
            }
            if (caddyError != null) {
                // trajni nastavak: cilj se gasi čim primjena Caddyja (watcher) uspije, pa radi samo izvor
                m.applyState.setCaddyPending(true);
                uninstallTargetBackup();
                s.fail("izvor radi, ali Caddy ruta nije vraćena (" + caddyError + "; ponavlja se automatski); cilj "
                        + t.target() + " ostaje upaljen dok promet ide na njega, a gasi se čim Caddy bude primijenjen");
                outcome = MoveRuns.TARGET_DOWN_PENDING;
                detail = why + "; Caddy ruta nije vraćena na " + t.source() + " (" + caddyError + ")";
                return;
            }
        }
        s.ok("commit " + res.commit() + ", servis radi na " + t.source());
        boolean down = moveTargetAside();
        uninstallTargetBackup();
        if (down && targetAside != null) {
            job.log("Promjene koje je servis zapisao na " + t.target() + " između commita premještanja i povratka nisu"
                    + " na " + t.source() + ": ostaju samo u " + targetAside + " (" + ServiceMove.KEEP_DAYS + " dana)");
        }
        if (installError != null) {
            job.log("Upozorenje: instalacija backupa na " + t.source() + " nije uspjela: " + installError);
        }
        if (!down) {
            outcome = MoveRuns.FAILED;
            detail = why + "; servis je vraćen na " + t.source() + ", ali cilj " + t.target() + " nije ugašen: ugasi"
                    + " ga ručno (" + tgtCmd + " down), inače servis radi na oba noda";
            return;
        }
        job.rolledBack();
        outcome = MoveRuns.ROLLED_BACK;
    }

    /** Primjena commita premještanja instalirala je backup na cilju; ondje servisa više nema (ili radi bez njega). */
    private void uninstallTargetBackup() {
        try {
            m.installer.uninstallService(t.target(), svc);
        } catch (RuntimeException e) {
            job.log("Upozorenje: skripta backupa na " + t.target() + " nije uklonjena: " + message(e));
        }
    }

    /** Stanje gita i HEAD iz istog odsječka pod RepoLockom (nakon dohvata). */
    private record Snap(ClusterState state, String head) {}

    private Snap snap() {
        return RepoLock.run(() -> {
            m.git.fetchAndFastForward();
            return new Snap(ClusterState.load(m.git), m.git.head());
        });
    }

    /**
     * Push commita premještanja javio je grešku, a remote nije pročitan. Servis odmah dobiva trajnog čuvara (razlog
     * {@link MoveRuns#GUARD_REASON}, red {@link MoveRuns#COMMIT_UNKNOWN}): watcher ga ne primjenjuje i Caddy se ne
     * mijenja, pa commit koji je ipak stigao na remote ne može servis pokrenuti na cilju dok radi izvor. Izvor se
     * pokreće, a dohvat remotea se ponavlja ({@link ServiceMove#unknownDelays}); poznat ishod razrješava
     * ({@link #resolve}), inače čuvar ostaje i razrješava ga {@link MoveReconciler#resolvePending}.
     */
    private void unknownCommit(String why) {
        guard = true;
        if (!m.busy.replace(svc, MoveRuns.GUARD_REASON)) m.busy.claim(svc, MoveRuns.GUARD_REASON);
        // ruta ostaje na izvoru za svakog pisca Caddyfilea, i kad commit premještanja stigne na remote
        ServiceMove.pin(t.state(), svc, t.spec().domain(), t.spec());
        detail = unknownDetail(why);
        outcome = MoveRuns.COMMIT_UNKNOWN;
        try {
            m.runs.done(job.id(), MoveRuns.COMMIT_UNKNOWN, detail);
        } catch (RuntimeException e) {
            job.log("Upozorenje: stanje premještanja nije zapisano: " + message(e));
        }
        // spremanje je možda primijenilo commit na cilju prije greške: cilj se gasi (bez -v) prije pokretanja izvora
        stopTarget();
        startSource();
        m.startedAfterBoot.add(job.id());
        Landed landed = Landed.UNKNOWN;
        for (Duration wait : m.unknownDelays) {
            sleep(wait);
            landed = landedOnce(svc, t.target());
            if (landed != Landed.UNKNOWN) break;
        }
        if (landed == Landed.UNKNOWN) {
            job.log("Stanje commita i dalje nepoznato; servis ostaje čuvan, razrješenje se ponavlja automatski");
            return;
        }
        resolve(landed);
    }

    String unknownDetail(String why) {
        return "push commita „" + svc + ": premješten s " + t.source() + " na " + t.target() + "“ javio je grešku ("
                + why + "), a remote nije pročitan. Izvor " + t.source() + " radi, podaci na " + t.target()
                + " ostaju";
    }

    /**
     * Poznat ishod nepoznatog commita: na remoteu je ({@link Landed#YES}) → commit povratka (izvor, Caddy ruta) i
     * gašenje cilja; nije ({@link Landed#NO}) → izvor radi, a djelomični cilj se briše. Čuvar ostaje samo kad commit
     * povratka nije pushan.
     */
    void resolve(Landed landed) {
        if (landed == Landed.YES) {
            job.log("Commit premještanja je ipak na remoteu: vraća se na " + t.source());
            commit = latestCommit();
            revert("commit premještanja je pushan iako je push javio grešku");
            guard = !revertCommitted;
            if (guard) {
                outcome = MoveRuns.COMMIT_UNKNOWN;
                detail = unknownDetail("commit je pushan, a povratak još nije: " + detail);
            }
            return;
        }
        job.log("Commit premještanja nije na remoteu: servis ostaje na " + t.source());
        guard = false;
        if (startSource()) {
            job.rolledBack();
            outcome = MoveRuns.ROLLED_BACK;
        } else {
            outcome = MoveRuns.FAILED;
        }
        detail = "commit premještanja nije pushan; servis je na " + t.source();
        targetCreated = true;
        cleanTarget();
    }

    /** Jedan dohvat remotea: je li servis na nodeu {@code node}; greška dohvata je nepoznat ishod. */
    Landed landedOnce(String svc, String node) {
        try {
            return RepoLock.run(() -> {
                m.git.fetchAndFastForward();
                ServiceSpec s = ClusterState.load(m.git).services().get(svc);
                return s != null && node.equals(s.node()) ? Landed.YES : Landed.NO;
            });
        } catch (RuntimeException e) {
            job.log("Dohvat remotea nije uspio: " + message(e));
            return Landed.UNKNOWN;
        }
    }

    private void revertFailed(JobStep s, String why, String what) {
        s.fail(what);
        outcome = MoveRuns.FAILED;
        detail = why + "; " + what;
    }

    /** Caddyfile iz gita (nakon commita povratka) na edge; null kad je primijenjen, inače greška. */
    private String reapplyCaddy() {
        JobStep s = job.step("Caddy ruta prema " + t.source());
        try {
            ClusterState state = RepoLock.run(() -> ClusterState.load(m.git));
            byte[] caddyfile = RepoLock.run(() -> m.git.read(RepoPaths.caddyfile(state.cluster())).orElse(null));
            ClusterConfig c = state.cluster();
            NodeConfig edge = state.nodes().get(c.edgeNode());
            if (edge == null || caddyfile == null) {
                s.fail("Caddyfile ili gateway nije u gitu");
                return "Caddyfile ili gateway nije u gitu";
            }
            CaddyApplier caddy = m.caddy;
            DeployResult d;
            try (NodeExecutor ex = m.executors.forNode(edge.name())) {
                d = caddy.apply(ex, edge.name(), edge.basePath(), c.caddyTarget(), caddyfile, state.caddyConfFiles(),
                        true);
            }
            if (!d.ok()) {
                s.fail(d.error());
                return d.error();
            }
            m.applyState.setCaddyPending(false);
            m.applyState.setCaddyAppliedSha(d.applied());
            s.ok("Caddyfile iz gita primijenjen");
            return null;
        } catch (RuntimeException e) {
            s.fail(message(e));
            return message(e);
        }
    }

    /**
     * Cilj nakon povratka: {@code down} i direktorij u {@code .spaas-moved/} na {@value ServiceMove#KEEP_DAYS} dana.
     * Vraća je li cilj ugašen. Ne baca.
     */
    boolean moveTargetAside() {
        JobStep s = job.step("Gašenje na nodeu " + t.target());
        String dir = t.targetBase() + "/" + svc;
        String dest = t.targetBase() + "/.spaas-moved/" + svc + "-" + ts;
        try (NodeExecutor ex = m.executors.forNode(t.target())) {
            ExecResult down = ex.exec(RegistryPull.bounded(ServiceMove.TIMEOUT, tgtCmd + " down"),
                    ServiceMove.TIMEOUT.plusMinutes(1));
            if (!down.ok()) {
                s.fail("docker compose down na " + t.target() + " nije uspio: " + tail(down));
                return false;
            }
            String err = moveAside(ex, t.target(), dir, dest);
            if (err == null) targetAside = dest;
            s.ok(err == null ? dir + " je u " + dest + " (" + ServiceMove.KEEP_DAYS + " dana)"
                    : "upozorenje: " + dir + " ostaje na " + t.target() + " (" + err + "); obriši ga ručno");
            return true;
        } catch (RuntimeException e) {
            s.fail("Gašenje na " + t.target() + " nije uspjelo: " + message(e));
            return false;
        }
    }
}
