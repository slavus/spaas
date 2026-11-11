package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.backup.BackupPlanner;
import net.slavus.spaas.backup.BackupScript;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.CommitTrailers;
import net.slavus.spaas.repo.ServiceSpec;
import static net.slavus.spaas.upgrade.StepSupport.exec;
import static net.slavus.spaas.upgrade.StepSupport.fail;
import static net.slavus.spaas.upgrade.StepSupport.moveError;
import static net.slavus.spaas.upgrade.StepSupport.message;
import static net.slavus.spaas.upgrade.StepSupport.sleep;
import static net.slavus.spaas.upgrade.StepSupport.tail;
import static net.slavus.spaas.upgrade.UpgradeRollback.KEEP_DAYS;
import static net.slavus.spaas.upgrade.UpgradeRollback.MOVE;
import static net.slavus.spaas.upgrade.UpgradeRollback.REASON;
import static net.slavus.spaas.upgrade.UpgradeRollback.SHORT;
import static net.slavus.spaas.upgrade.UpgradeRollback.STOP;

/**
 * Jedan posao povratka na stari direktorij podataka (način kept-dir iz {@link UpgradeRollback}): sigurnosna snimka,
 * {@code stop}, trajni upisi (trenutni {@link KeptDirs#ROLE_CURRENT}, stari {@link KeptDirs#ROLE_OLD}), dva
 * preimenovanja kroz {@link DataDirShell}, compose roditelja, pokretanje, zdravlje i commit; neuspjeh prije commita
 * vraća direktorije ({@link DataDirShell#undoKept}).
 */
final class KeptDirRollback {
    private final UpgradeRollback u;
    final Job job;
    final UpgradeRollback.Resolved r;
    final String user;
    final String data;
    final String aside;
    final String keptPath;
    final String keptInode;
    final String marker;
    final String ts;
    String curInode;
    String safetyTs;
    boolean safetyAttempted;
    boolean stopped;
    boolean recorded;
    boolean committed;
    /** Nakon povratka je na putanji {@code aside} i dalje nešto (drugi inode): upis se ne briše. */
    boolean asideLeft;

    KeptDirRollback(UpgradeRollback u, Job job, UpgradeRollback.Resolved r, String user, String ts) {
        this.u = u;
        this.job = job;
        this.r = r;
        this.user = user;
        this.data = r.svcDir() + "/_data/" + r.pg().dataDir();
        this.aside = r.svcDir() + "/_old/" + r.pg().dataDir() + "." + PostgresMajorUpgrade.major(r.pg().currentTag())
                + "-rollback-" + ts;
        this.keptPath = r.kept().path();
        this.keptInode = r.kept().inode();
        this.marker = "/backups/" + r.svc() + "/" + BackupScript.RESTORE_MARKER;
        this.ts = ts;
    }

    void run() {
        String svc = r.svc();
        String cmd = r.cmd();
        try (NodeExecutor ex = u.executors.forNode(r.spec().node())) {
            try {
                // 0. node radi ono što je u gitu; stari direktorij je onaj upisani
                JobStep s = job.step("Stanje servisa na nodeu");
                byte[] onNode = ex.read(r.composePath()).orElse(null);
                if (onNode == null || !Arrays.equals(onNode, r.currentCompose())) {
                    fail(s, "SERVICE_NOT_IN_SYNC: compose.yml na nodeu " + (onNode == null ? "ne postoji"
                            : "se razlikuje od gita") + "; najprije uskladi servis. Ništa nije promijenjeno.");
                }
                ExecResult pre = ex.exec(DataDirShell.rollbackPreflight(r.svcDir(), r.pg().dataDir(), aside, keptPath), SHORT);
                String[] f = pre.stdout().strip().split("\\s+");
                if (!pre.ok() || f.length != 2 || !UpgradeRollback.INODE.matcher(f[0]).matches() || !UpgradeRollback.INODE.matcher(f[1]).matches()) {
                    fail(s, "Direktoriji podataka: " + (pre.ok() ? "neočekivan izlaz " + pre.stdout().strip()
                            : tail(pre)) + ". Ništa nije promijenjeno.");
                }
                if (!f[1].equals(keptInode)) {
                    fail(s, keptPath + " nije upisani stari direktorij (inode " + f[1] + ", upisan " + keptInode
                            + "). Ništa nije promijenjeno.");
                }
                curInode = f[0];
                // pokretanje ide s --pull never: image stanja prije mora biti na nodeu (pull bi tražio vjerodajnice)
                List<String> missing = missingImages(ex);
                if (!missing.isEmpty()) {
                    fail(s, "Image stanja prije nije na nodeu: " + String.join(", ", missing) + "; povuci ga (ili"
                            + " vrati snimku ručno). Ništa nije promijenjeno.");
                }
                s.ok(data + " " + curInode + ", " + keptPath + " " + keptInode);

                // 1. oznaka za raspored backupa i sigurnosna snimka (zaobilazi oznaku)
                s = job.step("Oznaka vraćanja za raspored backupa");
                ExecResult mr = inNode(ex, "mkdir -p -- " + quote("/backups/" + svc) + " && touch -- "
                        + quote(marker));
                if (!mr.ok()) fail(s, "Oznaka nije zapisana: " + tail(mr));
                s.ok(marker);
                safetyAttempted = true;
                job.log("Sigurnosna snimka trenutnog stanja (full-stop)");
                safetyTs = u.backups.runSafety(ex, job, svc, BackupPlanner.FULL_STOP);
                job.log("Sigurnosna snimka: " + safetyTs);

                // 2. trajan upis prije zaustavljanja i premještanja: nakon pada servis ostaje zauzet, a pažnja navodi
                // oba direktorija
                s = job.step("Upis direktorija podataka");
                record(s);
                s.ok(aside + ", " + keptPath);

                // 3. zaustavljanje
                s = job.step("Zaustavljanje servisa " + svc);
                stopped = true;
                exec(ex, s, RegistryPull.bounded(STOP, cmd + " stop"), STOP.plusMinutes(1), "stop");
                s.ok("");

                s = job.step("Trenutni direktorij podataka u _old/");
                ExecResult mv = ex.exec(DataDirShell.bounded(MOVE, DataDirShell.putAside(data, aside, curInode)),
                        MOVE.plusMinutes(1));
                if (!mv.ok()) fail(s, moveError(mv));
                s.ok(data + " → " + aside);

                // 4. stari direktorij na mjesto
                s = job.step("Stari direktorij podataka natrag");
                mv = ex.exec(DataDirShell.bounded(MOVE, DataDirShell.bringIn(keptPath, data, keptInode)), MOVE.plusMinutes(1));
                if (!mv.ok()) fail(s, moveError(mv));
                s.ok(keptPath + " → " + data);

                // 5. compose roditelja, pokretanje i zdravlje
                s = job.step("compose.yml iz stanja prije " + r.shortId() + " i pokretanje");
                ex.write(r.composePath(), r.parentCompose(), "0644");
                exec(ex, s, RegistryPull.bounded(UpgradeService.TIMEOUT, cmd + " up -d --pull never"),
                        UpgradeService.TIMEOUT.plusMinutes(1), "up -d");
                DeployResult d = u.deployer.waitReady(ex, cmd, ComposeFile.parse(r.parentCompose()).containers());
                if (!d.ok()) fail(s, d.error());
                s.ok("svi kontejneri rade (" + r.pg().container() + " " + r.pg().parentTag() + ")");

                // 6. commit (compose i app.yml roditelja) kroz ChangeService, uz trailer sigurnosne snimke
                s = job.step("Commit");
                String commit = commit(s);
                s.ok(commit);

                // 7. stari direktorij je opet u _data; trenutni se čuva do roka
                keepAfter();
                job.log("Vraćeno na stanje prije " + r.shortId() + ", commit " + commit + ". Direktorij " + aside
                        + " čuva se do " + u.kept.today().plusDays(KEEP_DAYS) + ".");
            } catch (RuntimeException e) {
                if ((stopped || recorded) && !committed) undo();
                throw e;
            } finally {
                removeMarker(ex);
            }
        } finally {
            if (safetyAttempted) {
                try {
                    u.backups.sync(svc);
                } catch (RuntimeException e) {
                    UpgradeRollback.LOG.warnf("Sinkronizacija stanja backupa %s nije uspjela: %s", svc, e.getMessage());
                }
            }
        }
    }

    private String commit(JobStep s) {
        String head = RepoLock.run(() -> {
            u.git.fetchAndFastForward();
            return u.git.head();
        });
        ServiceSpec spec = r.rollbackSpec();
        // Spaas-Rollback: nakon pada kontrolera usklađivanje po njemu dovršava upise ({@link UpgradeRollback#reconcile})
        Map<String, String> trailers = new java.util.LinkedHashMap<>();
        if (safetyTs != null) trailers.put(CommitTrailers.BACKUP, safetyTs);
        trailers.put(CommitTrailers.ROLLBACK, ts);
        ChangeResult cr;
        try {
            cr = u.busy.asOwner(r.svc(), () -> u.changes.save(new ChangeRequest(r.svc(), r.parentCompose(), spec,
                    null, r.message(), true, head, user, false, false, null, trailers)));
        } catch (RuntimeException e) {
            fail(s, "Commit nije uspio: " + message(e));
            throw e;
        }
        committed = true;
        if (!cr.applied()) {
            // podaci i compose na nodeu su već stanje prije; ne vraća se ništa
            keepAfter();
            fail(s, "Commit " + cr.commit() + " je pushan, ali primjena nije uspjela: " + cr.applyError());
        }
        return cr.commit();
    }

    private void keepAfter() {
        try {
            u.kept.forget(r.spec().node(), keptPath);
            u.kept.keep(r.svc(), r.spec().node(), aside, REASON, u.kept.today().plusDays(KEEP_DAYS));
        } catch (RuntimeException e) {
            job.log("Upis " + aside + " za čišćenje nije uspio (ostaje dok se ne ukloni ručno): " + message(e));
        }
    }

    /**
     * Neuspjeh prije commita: preko nove veze (uz ponovne pokušaje) stari direktorij natrag u {@code _old/},
     * trenutni na mjesto, trenutni compose i pokretanje. Ravna se po inodeima na nodeu, pa se smije ponoviti. Ne
     * baca; kad ne uspije, upisi {@link KeptDirs#RUNNING} ostaju (servis ostaje zauzet, pažnja navodi direktorije).
     */
    private void undo() {
        JobStep s = job.step("Povratak na trenutno stanje");
        String problem = "nema pokušaja";
        for (Duration wait : u.reconnectDelays) {
            sleep(wait);
            try (NodeExecutor ex = u.executors.forNode(r.spec().node())) {
                ExecResult stop = ex.exec(RegistryPull.bounded(STOP, r.cmd() + " stop"), STOP.plusMinutes(1));
                if (!stop.ok()) {
                    problem = "stop nije uspio: " + tail(stop);
                    continue;
                }
                if (recorded) {
                    ExecResult back = ex.exec(DataDirShell.bounded(MOVE, DataDirShell.undoKept(data, aside, curInode, keptPath,
                            keptInode)), MOVE.plusMinutes(1));
                    if (!back.ok()) {
                        problem = "direktoriji nisu vraćeni (" + tail(back) + ")";
                        break;
                    }
                    asideLeft = back.stdout().contains("SOURCE_LEFT");
                }
                ex.write(r.composePath(), r.currentCompose(), "0644");
                ExecResult up = ex.exec(RegistryPull.bounded(UpgradeService.TIMEOUT, r.cmd() + " up -d --pull"
                        + " never"), UpgradeService.TIMEOUT.plusMinutes(1));
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    break;
                }
                if (recorded) forgetRunning();
                DeployResult d = u.deployer.waitReady(ex, r.cmd(), ComposeFile.parse(r.currentCompose()).containers());
                if (!d.ok()) {
                    s.fail("Direktoriji su vraćeni, ali servis nije zdrav: " + d.error());
                    return;
                }
                s.ok("servis radi kao prije povratka (" + r.pg().container() + " " + r.pg().currentTag() + ")");
                return;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
                job.log("Povratak: " + problem);
            }
        }
        s.fail("Povratak na trenutno stanje nije uspio: " + problem);
        job.log(recorded ? "Servis " + r.svc() + " možda ne radi. Trenutni podaci: " + aside + " ili " + data
                + "; stari podaci: " + keptPath + " ili " + data + ". Ništa se ne briše automatski; servis ostaje"
                + " zauzet dok se pažnja ne razriješi."
                : "Servis " + r.svc() + " možda ne radi; direktoriji podataka nisu premještani (trenutni podaci su u "
                        + data + ").");
    }

    /**
     * Oba upisa ({@link KeptDirs#RUNNING}) ili nijedan: kad drugi ne uspije, prvi se briše (inače bi sam čuvao servis
     * zbog premještanja koje se nije dogodilo).
     */
    private void record(JobStep s) {
        String node = r.spec().node();
        // riješeno je kad je u _data trenutni (povratak poništen) ili stari direktorij (povratak gotov)
        List<String> settled = List.of(curInode, keptInode);
        try {
            u.kept.keep(r.svc(), node, aside, KeptDirs.RUNNING, KeptDirs.NEVER, curInode, KeptDirs.ROLE_CURRENT,
                    settled);
        } catch (RuntimeException e) {
            fail(s, "Upis direktorija nije uspio, podaci se ne premještaju: " + message(e));
        }
        try {
            // rok starog direktorija ostaje (RUNNING se ionako ne briše), pa ga puštanje čuvara može vratiti
            u.kept.keep(r.svc(), node, keptPath, KeptDirs.RUNNING, r.kept().until(), keptInode, KeptDirs.ROLE_OLD,
                    settled);
        } catch (RuntimeException e) {
            try {
                u.kept.forget(node, aside);
            } catch (RuntimeException cleanup) {
                job.log("Upis " + aside + " nije obrisan (" + message(cleanup) + "); ništa nije premješteno, servis"
                        + " se pušta potvrdom na kartici Nadogradnja");
                recorded = true;
            }
            fail(s, "Upis direktorija nije uspio, podaci se ne premještaju: " + message(e));
        }
        recorded = true;
    }

    /** Imagei composea roditelja kojih nema na nodeu ({@code docker image inspect}). */
    private List<String> missingImages(NodeExecutor ex) {
        ComposeFile cf = ComposeFile.parse(r.parentCompose());
        List<String> out = new java.util.ArrayList<>();
        for (String k : cf.containers()) {
            String image = cf.image(k);
            if (image == null || out.contains(image)) continue;
            ExecResult has = ex.exec("docker image inspect -f '{{.Id}}' " + quote(image), SHORT);
            if (!has.ok()) out.add(image);
        }
        return out;
    }

    /** Direktoriji su opet gdje su bili prije posla: upis trenutnog se briše, stari dobiva prijašnji razlog i rok. */
    private void forgetRunning() {
        try {
            if (asideLeft) {
                // trenutni je na mjestu, a na putanji je direktorij s drugim inodeom: ne smije se zaboraviti
                u.kept.hold(r.svc(), r.spec().node(), aside, "na putanji je direktorij s drugim inodeom (trenutni"
                        + " podaci su u " + data + ")");
            } else {
                u.kept.forget(r.spec().node(), aside);
            }
            u.kept.keep(r.svc(), r.spec().node(), keptPath, r.kept().reason(), r.kept().until(), keptInode);
        } catch (RuntimeException e) {
            job.log("Upisi direktorija nisu vraćeni (" + message(e) + "); provjeri pažnju servisa");
        }
    }

    private void removeMarker(NodeExecutor ex) {
        try {
            ExecResult m = inNode(ex, "rm -f -- " + quote(marker));
            if (!m.ok()) job.log("Brisanje oznake " + marker + " nije uspjelo: " + tail(m));
        } catch (RuntimeException e) {
            job.log("Brisanje oznake " + marker + " nije uspjelo: " + message(e));
        }
    }

    /** Skripta u kontejneru spaas-node (ondje je {@code /backups}). */
    private static ExecResult inNode(NodeExecutor ex, String script) {
        return ex.exec("docker exec " + UpgradeService.NODE_PROJECT + " bash -c " + quote(script), SHORT);
    }
}
