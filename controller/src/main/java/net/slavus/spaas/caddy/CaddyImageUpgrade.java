package net.slavus.spaas.caddy;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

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

    /** Image Caddyja na edgeu: trenutni (iz composea, null kad compose nije spaas Caddy) i traženi. */
    public record Status(String current, String wanted, boolean upToDate) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final NodeOps ops;
    private volatile Status cached;
    private volatile Instant cachedAt = Instant.EPOCH;

    @Inject
    public CaddyImageUpgrade(GitStore git, NodeExecutors executors, JobService jobs, NodeOps ops) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.ops = ops;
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
        } catch (RuntimeException e) {
            current = null;
        }
        s = new Status(current, SpaasImages.CADDY, SpaasImages.CADDY.equals(current));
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

    void run(Job job, Edge e) {
        try (NodeExecutor ex = executors.forNode(e.name())) {
            upgrade(job, ex, e.compose());
        }
    }

    /** Koraci posla na edgeu; vidljivo za testove. */
    static void upgrade(Job job, NodeExecutor ex, String composeFile) {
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
            return;
        }
        JobStep build = job.step("Image " + SpaasImages.CADDY + " na edgeu");
        try {
            if (ex.exec("docker image inspect " + SpaasImages.CADDY + " >/dev/null", TIMEOUT).ok()) {
                build.ok("već postoji");
            } else {
                must(ex, "mkdir -p " + IMAGE_DIR, TIMEOUT);
                ex.write(IMAGE_DIR + "/Dockerfile", resource(), "644");
                ExecResult b = ex.exec("docker build -t " + SpaasImages.CADDY + " " + IMAGE_DIR, BUILD_TIMEOUT);
                job.log(tail(b.stdout() + b.stderr()));
                if (!b.ok()) throw new IllegalStateException("docker build nije uspio (izlaz " + b.exitCode() + ")");
                build.ok("izgrađen na edgeu");
            }
        } catch (RuntimeException err) {
            build.fail(err.getMessage());
            return;
        }
        JobStep up = job.step("Caddy s novim imageom (rekreacija, kratak prekid HTTP-a)");
        if (CaddyCompose.currentImage(text)) {
            up.ok("compose već koristi " + SpaasImages.CADDY);
            return;
        }
        String cmd = "docker compose -f " + quote(composeFile) + " up -d --pull never --wait --wait-timeout "
                + CaddyApplier.WAIT_SECONDS + " caddy";
        String error;
        try {
            ex.write(composeFile, CaddyCompose.withImage(text, SpaasImages.CADDY).getBytes(StandardCharsets.UTF_8),
                    "0644");
            ExecResult r = ex.exec(cmd, UP_TIMEOUT);
            if (r.ok()) {
                up.ok("Caddy radi s " + SpaasImages.CADDY + " i zdrav je");
                return;
            }
            error = (r.stderr().strip().isEmpty() ? r.stdout() : r.stderr()).strip();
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
                back.fail("stari Caddy se nije pokrenuo: " + r.stderr().strip() + " (provjeri na edgeu: docker compose -f "
                        + composeFile + " ps)");
            }
        } catch (RuntimeException err) {
            back.fail(err.getMessage());
        }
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
