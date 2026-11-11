package net.slavus.spaas.caddy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;

/**
 * Nadogradnja spaas Caddyja na edgeu na {@link SpaasImages#CADDY} (L4 modul), kao posao: image se gradi na edgeu
 * iz build konteksta {@code images/caddy} kad ga nema (kao {@code spaas/node}; može trajati minutama), compose se
 * prebacuje na novi tag, a {@code up -d --pull never --wait} rekreira Caddy (kratak prekid HTTP-a). Ako Caddy ne
 * postane zdrav, vraća se stari compose i stari Caddy se ponovno pokreće. Drži {@link NodeOps} edgea.
 */
@ApplicationScoped
public class CaddyImageUpgrade {

    /** Klasni resurs: build kontekst {@code images/caddy}. */
    static final String RESOURCE = "/images/caddy/Dockerfile";
    /** Gdje se na edgeu gradi image. */
    static final String IMAGE_DIR = "/etc/spaas/caddy-image";
    static final Duration BUILD_TIMEOUT = Duration.ofMinutes(20);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration UP_TIMEOUT = Duration.ofSeconds(CaddyApplier.WAIT_SECONDS + 60);
    private static final Duration STATUS_TTL = Duration.ofSeconds(60);

    /**
     * Image Caddyja na edgeu: trenutni (iz composea, null kad compose nije spaas Caddy) i traženi; {@code l4}: trenutni
     * ima modul {@code layer4} ({@link CaddyCompose#imageHasL4}), pa L4 rute rade i bez nadogradnje na traženi.
     */
    public record Status(String current, String wanted, boolean upToDate, boolean l4) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final NodeOps ops;
    private final net.slavus.spaas.change.ApplyState applyState;
    private volatile Status cached;
    private volatile Instant cachedAt = Instant.EPOCH;

    @Inject
    public CaddyImageUpgrade(GitStore git, NodeExecutors executors, JobService jobs, NodeOps ops,
            net.slavus.spaas.change.ApplyState applyState) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.ops = ops;
        this.applyState = applyState;
    }

    private record Edge(String name, String compose) {}

    private Edge edge() {
        return RepoLock.run(() -> {
            ClusterState s = ClusterState.load(git);
            NodeConfig n = s.nodes().get(s.cluster().edgeNode());
            if (n == null) throw new IllegalStateException("Edge node ne postoji u nodes/: " + s.cluster().edgeNode());
            return new Edge(n.name(), n.basePath() + "/" + s.cluster().caddyDir() + "/compose.yml");
        });
    }

    /** Image iz compose datoteke na edgeu (keš {@value #STATUS_TTL_TEXT}); greška čitanja: trenutni null. */
    public Status status() {
        Status s = cached;
        if (s != null && Instant.now().isBefore(cachedAt.plus(STATUS_TTL))) return s;
        String current = null;
        try {
            Edge e = edge();
            try (NodeExecutor ex = executors.forNode(e.name())) {
                current = ex.read(e.compose()).map(b -> CaddyCompose.image(new String(b, StandardCharsets.UTF_8)))
                        .orElse(null);
            }
            // image bez L4 modula: novo L4 spremanje se odbija prije commita (L4_IMAGE_OUTDATED)
            if (current != null) EdgeCaddyState.noteImage(root(e.compose()), current);
        } catch (RuntimeException e) {
            current = null;
        }
        s = new Status(current, SpaasImages.CADDY, SpaasImages.CADDY.equals(current),
                CaddyCompose.imageHasL4(current));
        cached = s;
        cachedAt = Instant.now();
        return s;
    }

    static final String STATUS_TTL_TEXT = "60 s";

    /** Pokreće posao nadogradnje; {@code 409 NODE_BUSY} dok na edgeu radi druga operacija. */
    public String start(String user) {
        Edge e = edge();
        ops.claim(e.name(), "nadogradnja Caddyja");
        try {
            return jobs.start("Nadogradnja Caddyja na " + e.name() + " (" + SpaasImages.CADDY + ")", user, job -> {
                try {
                    run(job, e);
                } finally {
                    cached = null;
                    ops.release(e.name());
                }
            });
        } catch (RuntimeException ex) {
            ops.release(e.name());
            throw ex;
        }
    }

    private static String root(String composeFile) {
        return composeFile.substring(0, composeFile.lastIndexOf('/'));
    }

    void run(Job job, Edge e) {
        try (NodeExecutor ex = executors.forNode(e.name())) {
            if (!upgrade(job, ex, e.compose())) return;
            // posao drži edge (NodeOps): primjena s promjenom L4 portova ga ne zauzima ponovno
            if (applyState != null) ops.asOwner(e.name(), () -> applyFromGit(job, ex, e));
            if (applyState != null && applyState.edgeFirewallReady()) {
                // vatrozid koji je čekao Caddy (L4 portovi): posao već drži edge
                JobStep fw = job.step("Vatrozid edgea (L4 portovi)");
                String err = EdgeFirewall.applyPending(git, ex, e.name());
                if (err == null) {
                    applyState.setEdgeFirewallPending(false);
                    fw.ok("skripta edgea iz gita primijenjena (--step firewall)");
                } else {
                    fw.fail(err);
                }
            }
        }
    }

    /**
     * Nakon nadogradnje: Caddyfile iscrtan iz gita (kao watcher) se primjenjuje, pa L4 slušatelji koji su čekali L4
     * modul ({@link CaddyApplier#IMAGE_OUTDATED}) odmah rade; neuspjeh ostavlja Caddy na čekanju (watcher ponavlja).
     */
    private void applyFromGit(Job job, NodeExecutor ex, Edge e) {
        JobStep s = job.step("Caddyfile iz gita (i L4 rute)");
        try {
            CaddyApplier applier = new CaddyApplier(ops);
            EdgeCaddyChange change = new EdgeCaddyChange(git, executors, null, applyState, applier, () -> "");
            record Snap(ClusterState state, EdgeCaddyChange.Rendered rendered) {}
            Snap snap = RepoLock.run(() -> {
                ClusterState state = ClusterState.load(git);
                return new Snap(state, change.render(state,
                        git.read(net.slavus.spaas.repo.RepoPaths.caddyfile()).orElse(null), new java.util.HashMap<>()));
            });
            NodeConfig edge = snap.state().nodes().get(e.name());
            if (edge == null) throw new IllegalStateException("Edge node ne postoji u nodes/: " + e.name());
            net.slavus.spaas.deploy.DeployResult d = applier.apply(ex, edge.name(), edge.basePath(),
                    snap.state().cluster().caddyDir(), snap.rendered().caddyfile(), snap.state().caddyConfFiles(), true);
            job.log(d.log());
            if (!d.ok()) {
                applyState.setCaddyPending(true);
                s.fail(d.error() + "; primjena se ponavlja automatski");
                return;
            }
            applyState.setCaddyPending(false);
            applyState.setCaddyAppliedSha(d.applied());
            applyState.caddyApplied(net.slavus.spaas.change.ChangeChecks.routeOwners(snap.rendered().routable(),
                    snap.rendered().routes()));
            s.ok(d.error().isEmpty() ? "Caddyfile iz gita primijenjen" : d.error());
        } catch (RuntimeException err) {
            s.fail(err.getMessage());
        }
    }

    /**
     * Image {@link SpaasImages#CADDY} na edgeu: ako ga nema, build kontekst ({@code images/caddy}) ide u
     * {@value #IMAGE_DIR} i gradi se tamo (minute). Vraća opis za korak posla; baca kad build ne uspije.
     */
    public static String ensureImage(NodeExecutor ex, java.util.function.Consumer<String> log) {
        if (ex.exec("docker image inspect " + SpaasImages.CADDY + " >/dev/null", TIMEOUT).ok()) return "već postoji";
        must(ex, "mkdir -p " + IMAGE_DIR, TIMEOUT);
        ex.write(IMAGE_DIR + "/Dockerfile", resource(), "644");
        ExecResult b = ex.exec("docker build -t " + SpaasImages.CADDY + " " + IMAGE_DIR, BUILD_TIMEOUT);
        log.accept(tail(b.stdout() + b.stderr()));
        if (!b.ok()) throw new IllegalStateException("docker build nije uspio (izlaz " + b.exitCode() + ")");
        return "izgrađen na edgeu";
    }

    /** Koraci posla na edgeu; vidljivo za testove. True kad Caddy radi s novim imageom. */
    static boolean upgrade(Job job, NodeExecutor ex, String composeFile) {
        JobStep read = job.step("Compose spaas Caddyja (" + composeFile + ")");
        byte[] old;
        String text;
        try {
            old = ex.read(composeFile).orElseThrow(() -> new IllegalStateException(composeFile + " ne postoji"));
            text = new String(old, StandardCharsets.UTF_8);
            if (CaddyCompose.image(text) == null) {
                throw new IllegalStateException(composeFile + " ne pokreće spaas/caddy (Caddy nije preuzet)");
            }
            read.ok("image " + CaddyCompose.image(text));
        } catch (RuntimeException err) {
            read.fail(err.getMessage());
            return false;
        }
        JobStep build = job.step("Image " + SpaasImages.CADDY + " na edgeu");
        try {
            build.ok(ensureImage(ex, job::log));
        } catch (RuntimeException err) {
            build.fail(err.getMessage());
            return false;
        }
        JobStep up = job.step("Caddy s novim imageom (rekreacija, kratak prekid HTTP-a)");
        String root = root(composeFile);
        if (CaddyCompose.currentImage(text)) {
            up.ok("compose već koristi " + SpaasImages.CADDY);
            EdgeCaddyState.clearNoL4(root);
            return true;
        }
        // compose i rekreacija samo pod bravom Caddyja edgea (kao primjena Caddyfilea)
        java.util.concurrent.locks.ReentrantLock lock = EdgeCaddyState.lock(root);
        lock.lock();
        try {
            // compose je možda promijenila primjena dok je build trajao: čita se ponovno pod bravom
            byte[] current = ex.read(composeFile).orElse(old);
            text = new String(current, StandardCharsets.UTF_8);
            old = current;
            String cmd = CaddyApplier.up(composeFile);
            String error;
            try {
                ex.write(composeFile, CaddyCompose.withImage(text, SpaasImages.CADDY).getBytes(StandardCharsets.UTF_8),
                        "0644");
                ExecResult r = ex.exec(cmd, UP_TIMEOUT);
                if (r.ok()) {
                    up.ok("Caddy radi s " + SpaasImages.CADDY + " i zdrav je");
                    EdgeCaddyState.markUp(root);
                    EdgeCaddyState.clearNoL4(root);
                    return true;
                }
                error = output(r);
            } catch (RuntimeException err) {
                error = err.getMessage();
            }
            up.fail("Caddy s novim imageom nije postao zdrav: " + error);
            JobStep back = job.step("Vraćanje starog Caddyja");
            try {
                ex.write(composeFile, old, "0644");
                ExecResult r = ex.exec(cmd, UP_TIMEOUT);
                if (r.ok()) {
                    back.ok("stari compose vraćen, stari Caddy radi");
                    job.rolledBack();
                } else {
                    EdgeCaddyState.markDown(root, "nadogradnja vraćena, ali stari Caddy se nije pokrenuo: " + output(r));
                    back.fail("stari Caddy se nije pokrenuo: " + output(r) + " (provjeri na edgeu: docker compose -f "
                            + composeFile + " ps)");
                }
            } catch (RuntimeException err) {
                back.fail(err.getMessage());
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private static String output(ExecResult r) {
        return (r.stderr().strip().isEmpty() ? r.stdout() : r.stderr()).strip();
    }

    private static void must(NodeExecutor ex, String cmd, Duration timeout) {
        ExecResult r = ex.exec(cmd, timeout);
        if (!r.ok()) throw new IllegalStateException(cmd + ": " + r.stderr().strip());
    }

    private static byte[] resource() {
        try (InputStream in = CaddyImageUpgrade.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException("Nedostaje resurs " + RESOURCE);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String tail(String s) {
        String t = s.strip();
        return t.length() <= 2000 ? t : "…" + t.substring(t.length() - 2000);
    }
}
