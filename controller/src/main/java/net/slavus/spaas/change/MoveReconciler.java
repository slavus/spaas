package net.slavus.spaas.change;

import static net.slavus.spaas.change.ServiceMove.message;
import static net.slavus.spaas.change.ServiceMove.tail;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.util.List;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.upgrade.RegistryPull;

/**
 * Premještanja prekinuta padom kontrolera ({@link MoveRuns#markInterrupted}): red postaje {@code interrupted}
 * (pažnja servisa s ishodom usklađivanja). Odluka ide po gitu (nakon dohvata s remotea), ne po zapisanoj fazi:
 * <ul>
 *   <li>git drži servis na izvoru: cilj (od faze {@code target}) ide u {@code down} bez {@code -v} — i izolirane baze
 *       restorea i aplikacija nakon commita povratka — pa se izvor pokreće; kad cilj nije ugašen, a mogao je raditi
 *       (faza od {@code committed}), izvor se ne pokreće (servis ne smije raditi na oba noda);</li>
 *   <li>git drži servis na cilju: izvor ostaje zaustavljen; u fazi {@code target} (pad usred primjene commita) commit
 *       se označava kao neprimijenjen ({@link ApplyState#markCommitOnly}), pa ga GUI nudi za primjenu.</li>
 * </ul>
 * Djelomični direktorij na cilju se ne briše automatski (navodi ga pažnja).
 */
final class MoveReconciler {

    private static final List<String> AFTER_TARGET = List.of(MoveRuns.TARGET, MoveRuns.COMMITTED, MoveRuns.CLEANUP);

    private final ServiceMove m;

    MoveReconciler(ServiceMove m) {
        this.m = m;
    }

    void reconcile() {
        for (MoveRuns.Run row : m.runs.markInterrupted()) {
            if (MoveRuns.STARTED.equals(row.phase())) {
                m.runs.note(row.job(), "ništa nije promijenjeno");
                continue;
            }
            String note;
            try {
                note = one(row);
            } catch (RuntimeException e) {
                note = "usklađivanje nije uspjelo: " + message(e);
            }
            ServiceMove.LOG.warnf("Premještanje %s (%s na %s) prekinuto u fazi %s: %s", row.service(), row.source(),
                    row.target(), row.phase(), note);
            try {
                m.runs.note(row.job(), note);
            } catch (RuntimeException e) {
                ServiceMove.LOG.warnf("Zapis usklađivanja premještanja %s nije uspio: %s", row.service(),
                        e.getMessage());
            }
        }
    }

    private String one(MoveRuns.Run row) {
        ClusterState state;
        try {
            state = RepoLock.run(() -> {
                m.git.fetchAndFastForward();
                return ClusterState.load(m.git);
            });
        } catch (RuntimeException e) {
            return "git nije dohvaćen (" + message(e) + "); provjeri na kojem nodeu servis radi";
        }
        ServiceSpec spec = state.services().get(row.service());
        NodeConfig src = state.nodes().get(row.source());
        NodeConfig tgt = state.nodes().get(row.target());
        String srcDir = src == null ? row.service() : ServiceMove.base(src, state.cluster()) + "/" + row.service();
        String tgtDir = tgt == null ? row.service() : ServiceMove.base(tgt, state.cluster()) + "/" + row.service();
        if (spec == null || src == null || !row.source().equals(spec.node())) {
            String text = "commit s novim nodeom postoji: izvor " + row.source() + " ostaje zaustavljen, a " + srcDir
                    + " ondje ostaje dok ga ne ukloniš ručno";
            if (spec != null && row.target().equals(spec.node()) && MoveRuns.TARGET.equals(row.phase())) {
                String commit = RepoLock.run(() -> {
                    var log = m.git.log(1, RepoPaths.serviceDir(row.service()));
                    return log.isEmpty() ? null : log.getFirst().id();
                });
                if (commit != null) m.applyState.markCommitOnly(row.service(), commit);
                return text + "; primjena na " + row.target() + " možda nije završila: primijeni commit na stranici"
                        + " servisa";
            }
            return text;
        }
        String targetNote = "";
        if (AFTER_TARGET.contains(row.phase()) && tgt != null) {
            String down = downTarget(row, ComposeCmd.of(ServiceMove.base(tgt, state.cluster()), row.service()),
                    tgtDir);
            if (down != null && !MoveRuns.TARGET.equals(row.phase())) {
                return down + "; izvor " + row.source() + " se zato ne pokreće (servis ne smije raditi na oba"
                        + " noda): ugasi cilj, pa pokreni izvor";
            }
            targetNote = down != null ? "; " + down : "; cilj " + row.target() + " ugašen";
            targetNote += ", djelomični " + tgtDir + " na " + row.target() + " možda ostaje, obriši ga ručno";
        }
        return startSource(row, ComposeCmd.of(ServiceMove.base(src, state.cluster()), row.service())) + targetNote;
    }

    /** {@code down} bez {@code -v} na cilju; null kad je uspjelo (ili tamo nema composea), inače razlog. */
    private String downTarget(MoveRuns.Run row, String cmd, String dir) {
        if (!m.nodeOps.tryClaim(row.target(), "gašenje nakon prekinutog premještanja " + row.service())) {
            return "node " + row.target() + " je zauzet, cilj nije ugašen";
        }
        try (NodeExecutor ex = m.executors.forNode(row.target())) {
            ExecResult r = ex.exec("if [ -f " + quote(dir + "/compose.yml") + " ]; then "
                    + RegistryPull.bounded(ServiceMove.TIMEOUT, cmd + " down") + "; fi",
                    ServiceMove.TIMEOUT.plusMinutes(1));
            return r.ok() ? null : "gašenje cilja " + row.target() + " nije uspjelo: " + tail(r);
        } catch (RuntimeException e) {
            return "gašenje cilja " + row.target() + " nije uspjelo: " + message(e);
        } finally {
            m.nodeOps.release(row.target());
        }
    }

    private String startSource(MoveRuns.Run row, String cmd) {
        if (!m.nodeOps.tryClaim(row.source(), "pokretanje nakon prekinutog premještanja " + row.service())) {
            return "node " + row.source() + " je zauzet; servis pokreni ručno (" + cmd + " up -d)";
        }
        if (!m.busy.claim(row.service(), "pokretanje nakon prekinutog premještanja")) {
            m.nodeOps.release(row.source());
            return "servis je zauzet; pokreni ga ručno";
        }
        try (NodeExecutor ex = m.executors.forNode(row.source())) {
            ExecResult up = ex.exec(RegistryPull.bounded(ServiceMove.TIMEOUT, cmd + " up -d --pull never"),
                    ServiceMove.TIMEOUT.plusMinutes(1));
            return up.ok() ? "izvor " + row.source() + " ponovno pokrenut"
                    : "pokretanje izvora " + row.source() + " nije uspjelo: " + tail(up);
        } catch (RuntimeException e) {
            return "pokretanje izvora " + row.source() + " nije uspjelo: " + message(e);
        } finally {
            m.busy.release(row.service());
            m.nodeOps.release(row.source());
        }
    }
}
