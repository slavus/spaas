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
            return withoutRemote(row, message(e));
        }
        ServiceSpec spec = state.services().get(row.service());
        NodeConfig src = state.nodes().get(row.source());
        NodeConfig tgt = state.nodes().get(row.target());
        String srcDir = src == null ? row.service() : ServiceMove.base(src, state.cluster()) + "/" + row.service();
        String tgtDir = tgt == null ? row.service() : ServiceMove.base(tgt, state.cluster()) + "/" + row.service();
        // faza TARGET može zaostati (zapis faze COMMITTED smije pasti): commit premještanja nakon početka posla
        // znači da je posao došao barem do commita
        String phase = MoveRuns.TARGET.equals(row.phase()) && moveCommitted(row) ? MoveRuns.COMMITTED : row.phase();
        if (spec == null || src == null || !row.source().equals(spec.node())) {
            // kontejneri izvora su zaustavljeni (snimka), ali ne uklonjeni: uz restart: always bi ih Docker pokrenuo
            String srcDown = src == null ? "node " + row.source() + " nije u repou"
                    : down(row.source(), ComposeCmd.of(ServiceMove.base(src, state.cluster()), row.service()), srcDir,
                            row.service());
            String text = "commit s novim nodeom postoji: izvor " + row.source() + (srcDown == null
                    ? " je ugašen (docker compose down bez -v)" : " ostaje zaustavljen (" + srcDown + ")") + ", a "
                    + srcDir + " ondje ostaje dok ga ne ukloniš ručno";
            if (spec != null && row.target().equals(spec.node()) && MoveRuns.TARGET.equals(phase)) {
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
        if (AFTER_TARGET.contains(phase) && tgt != null) {
            String down = down(row.target(), ComposeCmd.of(ServiceMove.base(tgt, state.cluster()), row.service()),
                    tgtDir, row.service());
            if (down != null && !MoveRuns.TARGET.equals(phase)) {
                return down + "; izvor " + row.source() + " se zato ne pokreće (servis ne smije raditi na oba"
                        + " noda): ugasi cilj, pa pokreni izvor";
            }
            targetNote = down != null ? "; " + down : "; cilj " + row.target() + " ugašen";
            targetNote += ", djelomični " + tgtDir + " na " + row.target() + " možda ostaje, obriši ga ručno";
        }
        String started = startSource(row, ComposeCmd.of(ServiceMove.base(src, state.cluster()), row.service()));
        if (AFTER_TARGET.contains(phase) && !MoveRuns.TARGET.equals(phase)) {
            // pad usred primjene povratka: commit povratka se nudi za primjenu, a Caddy ruta se iscrtava iz gita
            var head = RepoLock.run(() -> m.git.log(1, RepoPaths.serviceDir(row.service())));
            if (!head.isEmpty() && head.getFirst().message().contains("vraćeno")) {
                m.applyState.markCommitOnly(row.service(), head.getFirst().id());
                targetNote += "; commit povratka čeka primjenu (stranica servisa)";
            }
            m.applyState.setCaddyPending(true);
        }
        return started + targetNote;
    }

    /**
     * Remote nije dohvaćen nakon pada. Prije faze {@code target} commita nije ni bilo: izvor se pokreće. U fazi
     * {@code target} commit je možda pushan: kao nepoznato stanje commita (čuvar, prikvačena ruta, cilj u down, izvor
     * radi; razrješava {@link #resolvePending}). Nakon commita usklađivanje čeka dostupan remote
     * ({@link MoveRuns#RECONCILE}).
     */
    private String withoutRemote(MoveRuns.Run row, String why) {
        ClusterState local;
        try {
            local = RepoLock.run(() -> ClusterState.load(m.git));
        } catch (RuntimeException e) {
            m.runs.setState(row.job(), MoveRuns.RECONCILE, "git nije pročitan (" + why + ")");
            return "git nije pročitan (" + why + "); usklađivanje se ponavlja";
        }
        NodeConfig src = local.nodes().get(row.source());
        NodeConfig tgt = local.nodes().get(row.target());
        if (src == null || tgt == null) {
            m.runs.setState(row.job(), MoveRuns.RECONCILE, "node nije u lokalnom gitu");
            return "node nije u lokalnom gitu; usklađivanje se ponavlja";
        }
        String srcCmd = ComposeCmd.of(ServiceMove.base(src, local.cluster()), row.service());
        if (MoveRuns.STOPPED.equals(row.phase())) {
            return "remote nije dohvaćen (" + why + "), ali commita prije faze target nema: " + startSource(row, srcCmd);
        }
        if (MoveRuns.TARGET.equals(row.phase())) {
            if (!m.busy.claim(row.service(), MoveRuns.GUARD_REASON)
                    && !m.busy.reason(row.service()).orElse("").startsWith(MoveRuns.GUARD_REASON)) {
                m.runs.setState(row.job(), MoveRuns.RECONCILE, "servis je zauzet");
                return "servis je zauzet; usklađivanje se ponavlja";
            }
            ServiceSpec current = local.services().get(row.service());
            ServiceMove.pin(local, row.service(), current == null ? null : current.domain(), originalSpec(local, row));
            String tgtDir = ServiceMove.base(tgt, local.cluster()) + "/" + row.service();
            String down = down(row.target(), ComposeCmd.of(ServiceMove.base(tgt, local.cluster()), row.service()),
                    tgtDir, row.service());
            String note = "remote nije dohvaćen (" + why + ") u fazi target: stanje commita nije poznato"
                    + (down == null ? "; cilj ugašen" : "; " + down);
            String started = startSourceGuarded(row, srcCmd);
            m.startedAfterBoot.add(row.job());
            m.runs.setState(row.job(), MoveRuns.COMMIT_UNKNOWN, note + "; " + started);
            return note + "; " + started;
        }
        m.runs.setState(row.job(), MoveRuns.RECONCILE, "remote nije dohvaćen (" + why + ")");
        return "remote nije dohvaćen (" + why + "); usklađivanje se ponavlja";
    }

    /** Je li nakon početka posla commitano premještanje ({@code <svc>: premješten s <izvor> na <cilj>}). */
    private boolean moveCommitted(MoveRuns.Run row) {
        try {
            java.time.Instant started = java.time.Instant.parse(row.startedAt());
            String msg = row.service() + ": premješten s " + row.source() + " na " + row.target();
            return RepoLock.run(() -> m.git.log(20, RepoPaths.serviceDir(row.service()))).stream()
                    .anyMatch(c -> !c.time().isBefore(started.minusSeconds(5)) && c.message().startsWith(msg));
        } catch (RuntimeException e) {
            return true; // ne zna se: sigurnija strana (cilj je možda radio)
        }
    }

    /** {@code down} bez {@code -v} na nodeu; null kad je uspjelo (ili tamo nema composea), inače razlog. */
    private String down(String node, String cmd, String dir, String svc) {
        if (!m.nodeOps.tryClaim(node, "gašenje nakon prekinutog premještanja " + svc)) {
            return "node " + node + " je zauzet, servis ondje nije ugašen";
        }
        try (NodeExecutor ex = m.executors.forNode(node)) {
            ExecResult r = ex.exec("if [ -f " + quote(dir + "/compose.yml") + " ]; then "
                    + RegistryPull.bounded(ServiceMove.TIMEOUT, cmd + " down") + "; fi",
                    ServiceMove.TIMEOUT.plusMinutes(1));
            return r.ok() ? null : "gašenje na " + node + " nije uspjelo: " + tail(r);
        } catch (RuntimeException e) {
            return "gašenje na " + node + " nije uspjelo: " + message(e);
        } finally {
            m.nodeOps.release(node);
        }
    }

    // ---- nepoznato stanje commita ----

    /** Pri pokretanju (prije watchera): servisi s nerazriješenim commitom premještanja ponovno dobivaju čuvara. */
    void guardUnknown() {
        ClusterState state = null;
        try {
            state = RepoLock.run(() -> ClusterState.load(m.git));
        } catch (RuntimeException e) {
            ServiceMove.LOG.warnf("Git nije pročitan za prikvačene rute premještanja: %s", e.getMessage());
        }
        for (MoveRuns.Run row : m.runs.unknown()) {
            ServiceSpec original = state == null ? null : originalSpec(state, row);
            if (state != null) {
                ServiceMove.pin(state, row.service(), state.services().get(row.service()) == null ? null
                        : state.services().get(row.service()).domain(), original);
            } else {
                net.slavus.spaas.caddy.MovePins.pin(new net.slavus.spaas.caddy.MovePins.Pin(row.service(), null, null,
                        null));
            }
            if (!m.busy.claim(row.service(), MoveRuns.GUARD_REASON)
                    && !m.busy.reason(row.service()).orElse("").startsWith(MoveRuns.GUARD_REASON)) {
                ServiceMove.LOG.warnf("Servis %s je zauzet (%s); čuvar premještanja se postavlja kad se oslobodi",
                        row.service(), m.busy.reason(row.service()).orElse(""));
            }
        }
    }

    /**
     * Za svaki nerazriješen commit: čuvar, jedan dohvat remotea i, kad je ishod poznat a oba noda slobodna, posao
     * razrješenja ({@link MoveJob#resolve}: povratak ako je commit premještanja na remoteu, inače čišćenje cilja).
     * Vraća id-eve pokrenutih poslova.
     */
    /**
     * Spec prije premještanja: trenutni kad git servis drži na izvoru, inače iz roditelja commita premještanja (ako je
     * on zadnji commit servisa); null kad se ne može odrediti.
     */
    private ServiceSpec originalSpec(ClusterState state, MoveRuns.Run row) {
        String svc = row.service();
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) return null;
        if (row.source().equals(spec.node())) return spec;
        try {
            String msg = svc + ": premješten s " + row.source() + " na " + row.target();
            var move = RepoLock.run(() -> m.git.log(50, RepoPaths.serviceDir(svc))).stream()
                    .filter(c -> c.message().startsWith(msg)).findFirst();
            if (move.isEmpty()) return null;
            byte[] app = RepoLock.run(() -> m.git.readAt(move.get().id() + "^", RepoPaths.appYml(svc))
                    .orElse(null));
            return app == null ? null : net.slavus.spaas.repo.RepoYaml.read(app, ServiceSpec.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    List<String> resolvePending() {
        List<String> started = new java.util.ArrayList<>();
        for (MoveRuns.Run row : m.runs.inState(MoveRuns.RECONCILE)) {
            try {
                m.runs.setState(row.job(), MoveRuns.INTERRUPTED, row.detail());
                String note = one(row);
                // one() vraća red u RECONCILE/COMMIT_UNKNOWN kad remote i dalje nije dostupan
                m.runs.note(row.job(), note);
            } catch (RuntimeException e) {
                m.runs.setState(row.job(), MoveRuns.RECONCILE, "usklađivanje nije uspjelo: " + message(e));
            }
        }
        for (MoveRuns.Run row : m.runs.inState(MoveRuns.TARGET_DOWN_PENDING)) {
            try {
                String id = targetDownWhenRouted(row);
                if (id != null) started.add(id);
            } catch (RuntimeException e) {
                ServiceMove.LOG.warnf("Gašenje cilja nakon povratka %s nije uspjelo: %s", row.service(), message(e));
            }
        }
        for (MoveRuns.Run row : m.runs.unknown()) {
            try {
                String id = resolveOne(row);
                if (id != null) started.add(id);
            } catch (RuntimeException e) {
                ServiceMove.LOG.warnf("Razrješenje premještanja %s nije uspjelo: %s", row.service(), message(e));
            }
        }
        return started;
    }

    /**
     * Povratak je commitan, a Caddy ruta je išla na cilj: kad je Caddy primijenjen (watcher), cilj se gasi
     * ({@link MoveJob#moveTargetAside}). Vraća id posla ili null.
     */
    private String targetDownWhenRouted(MoveRuns.Run row) {
        if (m.applyState.caddyPending()) return null;
        String svc = row.service();
        ClusterState state = RepoLock.run(() -> ClusterState.load(m.git));
        ServiceSpec spec = state.services().get(svc);
        NodeConfig src = state.nodes().get(row.source());
        NodeConfig tgt = state.nodes().get(row.target());
        if (spec == null || src == null || tgt == null || !row.source().equals(spec.node())) {
            m.runs.note(row.job(), "git više ne drži servis na " + row.source() + "; potvrdi „Riješeno ručno“");
            return null;
        }
        if (!m.nodeOps.tryClaim(row.target(), "gašenje nakon povratka premještanja " + svc)) return null;
        ServiceMove.Target t = new ServiceMove.Target(state, spec, state.compose(svc), row.source(), row.target(),
                ServiceMove.base(src, state.cluster()), ServiceMove.base(tgt, state.cluster()));
        try {
            return m.jobs.start("Gašenje servisa " + svc + " na " + row.target() + " nakon povratka",
                    "spaas", svc, job -> {
                MoveJob run = new MoveJob(m, job, t, "spaas");
                try {
                    boolean down = m.nodeOps.asOwner(row.target(), run::moveTargetAside);
                    if (down) {
                        try {
                            m.installer.uninstallService(row.target(), svc);
                        } catch (RuntimeException e) {
                            job.log("Upozorenje: skripta backupa na " + row.target() + " nije uklonjena: "
                                    + message(e));
                        }
                        m.runs.setState(row.job(), MoveRuns.ROLLED_BACK, "cilj " + row.target() + " ugašen nakon"
                                + " primjene Caddyja" + (run.targetAside == null ? "" : "; podaci u " + run.targetAside));
                    }
                } finally {
                    m.nodeOps.release(row.target());
                }
            });
        } catch (RuntimeException e) {
            m.nodeOps.release(row.target());
            throw e;
        }
    }

    private String resolveOne(MoveRuns.Run row) {
        String svc = row.service();
        String reason = m.busy.reason(svc).orElse("");
        if (reason.isEmpty()) {
            m.busy.claim(svc, MoveRuns.GUARD_REASON);
        } else if (!reason.startsWith(MoveRuns.GUARD_REASON)) {
            return null; // posao još radi (npr. vlastiti pokušaji dohvata)
        }
        if (!m.startedAfterBoot.contains(row.job())) {
            // nakon pada kontrolera izvor je možda ostao zaustavljen (i bez dostupnog remotea); up -d je idempotentan
            try {
                ClusterState local = RepoLock.run(() -> ClusterState.load(m.git));
                NodeConfig s0 = local.nodes().get(row.source());
                if (s0 != null) {
                    startSourceGuarded(row, ComposeCmd.of(ServiceMove.base(s0, local.cluster()), svc));
                    m.startedAfterBoot.add(row.job());
                }
            } catch (RuntimeException e) {
                ServiceMove.LOG.warnf("Pokretanje izvora %s nakon pokretanja kontrolera: %s", svc, message(e));
            }
        }
        ClusterState state;
        try {
            state = RepoLock.run(() -> {
                m.git.fetchAndFastForward();
                return ClusterState.load(m.git);
            });
        } catch (RuntimeException e) {
            return null; // remote još nedostupan: sljedeći put
        }
        ServiceSpec spec = state.services().get(svc);
        NodeConfig src = state.nodes().get(row.source());
        NodeConfig tgt = state.nodes().get(row.target());
        if (spec == null || src == null || tgt == null) {
            m.runs.note(row.job(), "servis ili node više nije u repou; potvrdi „Riješeno ručno“ u Postavkama");
            if (spec == null) net.slavus.spaas.caddy.MovePins.unpin(svc); // servisa nema: nema ni rute
            return null;
        }
        if (net.slavus.spaas.caddy.MovePins.get(svc).map(p -> !p.known()).orElse(true)) {
            // i pin bez speca (npr. git nije bio čitljiv pri pokretanju) se osvježava
            ServiceMove.pin(state, svc, spec.domain(), originalSpec(state, row));
        }

        MoveJob.Landed landed = row.target().equals(spec.node()) ? MoveJob.Landed.YES : MoveJob.Landed.NO;
        ServiceSpec original = spec;
        byte[] compose = state.compose(svc);
        if (landed == MoveJob.Landed.YES) {
            // izvorni compose i app.yml iz roditelja commita premještanja
            String msg = svc + ": premješten s " + row.source() + " na " + row.target();
            var head = RepoLock.run(() -> m.git.log(1, RepoPaths.serviceDir(svc)));
            if (head.isEmpty() || !head.getFirst().message().startsWith(msg)) {
                m.runs.note(row.job(), "commit premještanja je na remoteu, ali servis je poslije mijenjan: uskladi git"
                        + " i nodeove ručno (Povijest), pa potvrdi „Riješeno ručno“ u Postavkama");
                return null;
            }
            String parent = head.getFirst().id() + "^";
            byte[] app = RepoLock.run(() -> m.git.readAt(parent, RepoPaths.appYml(svc)).orElse(null));
            compose = RepoLock.run(() -> m.git.readAt(parent, RepoPaths.composeYml(svc)).orElse(null));
            if (app == null || compose == null) return null;
            original = net.slavus.spaas.repo.RepoYaml.read(app, ServiceSpec.class);
        }
        List<String> order = java.util.stream.Stream.of(row.source(), row.target()).sorted().toList();
        if (!m.nodeOps.tryClaim(order.get(0), "razrješenje premještanja " + svc)) return null;
        if (!m.nodeOps.tryClaim(order.get(1), "razrješenje premještanja " + svc)) {
            m.nodeOps.release(order.get(0));
            return null;
        }
        ServiceMove.Target t = new ServiceMove.Target(state, original, compose, row.source(), row.target(),
                ServiceMove.base(src, state.cluster()), ServiceMove.base(tgt, state.cluster()));
        MoveJob.Landed result = landed;
        try {
            return m.jobs.start("Razrješenje premještanja " + svc + " (" + row.source() + " na " + row.target() + ")",
                    "spaas", svc, job -> {
                        MoveJob run = new MoveJob(m, job, t, "spaas");
                        run.guard = true;
                        try {
                            m.nodeOps.asOwner(order.get(0), () -> m.nodeOps.asOwner(order.get(1),
                                    () -> m.busy.asOwner(svc, () -> {
                                        run.resolve(result);
                                        return null;
                                    })));
                        } finally {
                            try {
                                m.runs.done(row.job(), run.guard ? MoveRuns.COMMIT_UNKNOWN : run.outcome, run.detail);
                            } catch (RuntimeException e) {
                                ServiceMove.LOG.warnf("Zapis razrješenja premještanja %s nije uspio: %s", svc,
                                        e.getMessage());
                            }
                            if (!run.guard) {
                                net.slavus.spaas.caddy.MovePins.unpin(svc);
                                m.busy.release(svc);
                            }
                            order.forEach(m.nodeOps::release);
                        }
                    });
        } catch (RuntimeException e) {
            order.forEach(m.nodeOps::release);
            throw e;
        }
    }

    /** {@code up -d} izvora dok servis drži čuvar (bez vlastitog zauzeća servisa). */
    private String startSourceGuarded(MoveRuns.Run row, String cmd) {
        if (!m.nodeOps.tryClaim(row.source(), "pokretanje čuvanog servisa " + row.service())) {
            return "node " + row.source() + " je zauzet; izvor se pokreće pri sljedećem pokušaju";
        }
        try (NodeExecutor ex = m.executors.forNode(row.source())) {
            ExecResult up = ex.exec(RegistryPull.bounded(ServiceMove.TIMEOUT, cmd + " up -d --pull never"),
                    ServiceMove.TIMEOUT.plusMinutes(1));
            return up.ok() ? "izvor " + row.source() + " radi" : "pokretanje izvora nije uspjelo: " + tail(up);
        } catch (RuntimeException e) {
            return "pokretanje izvora nije uspjelo: " + message(e);
        } finally {
            m.nodeOps.release(row.source());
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
