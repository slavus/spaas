package net.slavus.spaas.upgrade;


import java.time.Duration;
import java.util.List;
import net.slavus.spaas.backup.RestoreRollback;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import static net.slavus.spaas.upgrade.StepSupport.failed;
import static net.slavus.spaas.upgrade.StepSupport.moveError;
import static net.slavus.spaas.upgrade.StepSupport.sleep;
import static net.slavus.spaas.upgrade.StepSupport.message;
import static net.slavus.spaas.upgrade.StepSupport.tail;
import static net.slavus.spaas.upgrade.UpgradeRollback.KEEP_DAYS;
import static net.slavus.spaas.upgrade.UpgradeRollback.MOVE;
import static net.slavus.spaas.upgrade.UpgradeRollback.REASON;
import static net.slavus.spaas.upgrade.UpgradeRollback.SHORT;
import static net.slavus.spaas.upgrade.UpgradeRollback.STOP;

/**
 * Način restore povratka ({@link UpgradeRollback}) kad snimka ima drugu glavnu verziju Postgresa: nakon zaustavljanja
 * trenutni direktorij podataka ide u {@code _old/<dir>.<nova>-rollback-<ts>} (trajan upis, uloga
 * {@link KeptDirs#ROLE_CURRENT}), na mjesto dolazi prazni, a na node compose snimke; neuspjeh prije commita vraća
 * trenutni direktorij ({@link DataDirShell#restoreAside}). Sva premještanja idu kroz {@link DataDirShell}.
 */
final class PgDataLayout implements RestoreRollback.DataLayout {
    private final UpgradeRollback u;
    final UpgradeRollback.Resolved r;
    final String ts;
    final String data;
    final String aside;
    final String failedDir;
    String curInode;
    byte[] nodeCompose;
    byte[] snapshotCompose;
    boolean recorded;

    PgDataLayout(UpgradeRollback u, UpgradeRollback.Resolved r, String ts) {
        this.u = u;
        this.r = r;
        this.ts = ts;
        UpgradeRollback.PgChange pg = r.pg();
        this.data = r.svcDir() + "/_data/" + pg.dataDir();
        this.aside = r.svcDir() + "/_old/" + pg.dataDir() + "." + PostgresMajorUpgrade.major(pg.currentTag())
                + "-rollback-" + ts;
        this.failedDir = r.svcDir() + "/_old/" + pg.dataDir() + "." + PostgresMajorUpgrade.major(pg.parentTag())
                + "-failed-rollback-" + ts;
    }

    @Override
    public void prepare(NodeExecutor ex, Job job, byte[] snapCompose) {
        UpgradeRollback.PgChange pg = r.pg();
        JobStep s = job.step("Prazni direktorij podataka za Postgres " + pg.parentTag());
        ComposeFile sc;
        try {
            sc = ComposeFile.parse(snapCompose);
        } catch (RuntimeException e) {
            throw failed(s, "compose.yml snimke se ne može pročitati: " + e.getMessage());
        }
        String snapTag = sc.containers().contains(pg.container()) ? UpgradeRollback.tag(sc.image(pg.container())) : null;
        if (snapTag == null || PostgresMajorUpgrade.major(snapTag) != PostgresMajorUpgrade.major(pg.parentTag())
                || !pg.dataDir().equals(PostgresMajorUpgrade.dataDir(sc, pg.container()).orElse(null))) {
            throw failed(s, "Snimka nema očekivani Postgres " + pg.container() + " " + pg.parentTag() + " s"
                    + " direktorijem _data/" + pg.dataDir() + "; ništa nije premješteno");
        }
        snapshotCompose = snapCompose;
        nodeCompose = ex.read(r.composePath()).orElse(null);
        if (nodeCompose == null) throw failed(s, "compose.yml na nodeu ne postoji; ništa nije premješteno");
        ExecResult pre = ex.exec(DataDirShell.rollbackPreflight(r.svcDir(), pg.dataDir(), aside, null), SHORT);
        String out = pre.stdout().strip();
        if (!pre.ok() || !UpgradeRollback.INODE.matcher(out).matches()) {
            throw failed(s, "Direktorij podataka " + data + ": " + (pre.ok() ? "neočekivan izlaz " + out
                    : tail(pre)) + "; ništa nije premješteno");
        }
        curInode = out;
        try {
            // riješeno je samo kad je trenutni direktorij opet u _data (prazni s vraćenim dumpom nije zamjena)
            u.kept.keep(r.svc(), r.spec().node(), aside, KeptDirs.RUNNING, KeptDirs.NEVER, curInode,
                    KeptDirs.ROLE_CURRENT, List.of(curInode));
        } catch (RuntimeException e) {
            throw failed(s, "Upis direktorija nije uspio, podaci se ne premještaju: " + message(e));
        }
        recorded = true;
        String owner = sc.labels(pg.container()).get(ServiceDeployer.OWNER_LABEL);
        ExecResult mv = ex.exec(DataDirShell.bounded(MOVE, DataDirShell.putAside(data, aside, curInode) + "; " + DataDirShell.mkEmpty(data,
                owner != null && UpgradeRollback.OWNER.matcher(owner).matches() ? owner : null, aside)), MOVE.plusMinutes(1));
        if (!mv.ok()) throw failed(s, moveError(mv));
        ex.write(r.composePath(), snapCompose, "0644");
        s.ok(data + " → " + aside + "; prazni " + data + " i compose.yml snimke");
    }

    @Override
    public void awaitInitialized(NodeExecutor ex, Job job, List<String> live) {
        UpgradeRollback.PgChange pg = r.pg();
        if (!live.contains(pg.container())) return;
        JobStep s = job.step("Inicijalizacija Postgresa " + pg.parentTag());
        PostgresMajorUpgrade.Context c = new PostgresMajorUpgrade.Context(ex, job, r.base(), r.svc(),
                pg.container(), pg.dataDir(), pg.currentTag(), pg.parentTag(), snapshotCompose, nodeCompose,
                r.spec().node(), ts);
        u.pgMajor.waitInitialized(c, s);
        String target = PostgresMajorUpgrade.mountTarget(snapshotCompose, pg.container());
        String dir;
        try {
            dir = PostgresMajorUpgrade.clusterInfo(ex, r.cmd(), pg.container()).dataDirectory();
        } catch (IllegalStateException e) {
            throw failed(s, e.getMessage());
        }
        if (!PostgresMajorUpgrade.under(dir, target)) {
            throw failed(s, "data_directory " + dir + " nije ispod mounta " + target + " (PGDATA iz .env?)");
        }
        s.ok(pg.container() + " radi (" + dir + ")");
    }

    @Override
    public void done(Job job) {
        try {
            u.kept.keep(r.svc(), r.spec().node(), aside, REASON, u.kept.today().plusDays(KEEP_DAYS));
            job.log("Prijašnji direktorij podataka " + aside + " čuva se do " + u.kept.today().plusDays(KEEP_DAYS));
        } catch (RuntimeException e) {
            job.log("Upis " + aside + " za čišćenje nije uspio (ostaje dok se ne ukloni ručno): " + message(e));
        }
    }

    @Override
    public boolean undo(NodeExecutor first, Job job) {
        JobStep s = job.step("Povratak trenutnog direktorija podataka");
        String problem = "nema pokušaja";
        boolean useFirst = true;
        for (Duration wait : u.reconnectDelays) {
            sleep(wait);
            NodeExecutor fresh = null;
            try {
                NodeExecutor ex = useFirst ? first : (fresh = u.executors.forNode(r.spec().node()));
                useFirst = false;
                ExecResult stop = ex.exec(RegistryPull.bounded(STOP, r.cmd() + " stop"), STOP.plusMinutes(1));
                if (!stop.ok()) {
                    problem = "stop nije uspio: " + tail(stop);
                    continue;
                }
                boolean failedKept = false;
                boolean asideLeft = false;
                if (recorded) {
                    ExecResult back = ex.exec(DataDirShell.bounded(MOVE, DataDirShell.restoreAside(data, aside, curInode,
                            failedDir)), MOVE.plusMinutes(1));
                    if (!back.ok()) {
                        problem = "trenutni direktorij nije vraćen (" + tail(back) + ")";
                        // djelomično vraćeni je možda već u -failed- (upisan bez roka, ne briše se)
                        if (back.stdout().contains("FAILED_KEPT")) {
                            try {
                                u.kept.keep(r.svc(), r.spec().node(), failedDir, REASON, KeptDirs.NEVER);
                            } catch (RuntimeException e) {
                                job.log("Upis " + failedDir + " nije uspio: " + message(e));
                            }
                        }
                        break;
                    }
                    failedKept = back.stdout().contains("FAILED_KEPT");
                    asideLeft = back.stdout().contains("SOURCE_LEFT");
                }
                if (nodeCompose != null) ex.write(r.composePath(), nodeCompose, "0644");
                ExecResult up = ex.exec(RegistryPull.bounded(UpgradeService.TIMEOUT, r.cmd() + " up -d --pull"
                        + " never"), UpgradeService.TIMEOUT.plusMinutes(1));
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    break;
                }
                if (recorded) {
                    try {
                        if (asideLeft) {
                            u.kept.hold(r.svc(), r.spec().node(), aside, "na putanji je direktorij s drugim inodeom"
                                    + " (trenutni podaci su u " + data + ")");
                        } else {
                            u.kept.forget(r.spec().node(), aside);
                        }
                        if (failedKept) {
                            u.kept.keep(r.svc(), r.spec().node(), failedDir, REASON, u.kept.today().plusDays(KEEP_DAYS));
                        }
                    } catch (RuntimeException e) {
                        job.log("Upisi direktorija nisu ažurirani (" + message(e) + "); provjeri pažnju servisa");
                    }
                }
                s.ok("servis radi s trenutnim podacima (" + r.pg().container() + " " + r.pg().currentTag() + ")"
                        + (failedKept ? "; djelomično vraćeni direktorij je u " + failedDir + " (čuva se " + KEEP_DAYS
                                + " dana)" : ""));
                return true;
            } catch (RuntimeException e) {
                problem = "veza s nodeom: " + message(e);
                job.log("Povratak: " + problem);
            } finally {
                if (fresh != null) fresh.close();
            }
        }
        s.fail("Povratak trenutnog direktorija nije uspio: " + problem);
        job.log(recorded ? "Servis " + r.svc() + " možda ne radi. Trenutni podaci: " + aside + " ili " + data + ". Ništa"
                + " se ne briše automatski; servis ostaje zauzet dok se pažnja ne razriješi."
                : "Servis " + r.svc() + " možda ne radi; direktoriji podataka nisu premještani (" + data + ").");
        return false;
    }

    @Override
    public void handOver() {
        // s upisom RUNNING razlog posla zamjenjuje čuvar (ServiceBusy.replace), bez trenutka slobode
        u.pgMajor.handOver(r.svc());
    }
}
