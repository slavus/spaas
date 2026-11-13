package net.slavus.spaas.repo;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.repo.migrations.M1To2;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Migracije formata repoa ({@link RepoFormat}). Repo starijeg formata se pri pokretanju kontrolera i nakon svakog
 * uspješnog dohvata ({@code sync.RepoWatcher}) migrira do {@link RepoFormat#CURRENT}: svi koraci lanca idu u jedan
 * commit {@code spaas: format repoa N → M} s trailerom {@value #TRAILER}{@code : N->M}, pod {@link RepoLock}. Greška
 * bilo kojeg koraka ili pusha ostavlja repo netaknutim (ništa nije commitano, odnosno lokalni commit je poništen) i daje
 * pažnju {@value #KIND_FAILED}; pokušava se ponovno nakon sljedećeg dohvata. Noviji format se ne dira: kontroler tada
 * radi samo za čitanje ({@link RepoFormatGuard}, pažnja {@value #KIND_NEWER}).
 */
@ApplicationScoped
public class RepoMigrator {

    public static final String TRAILER = "Spaas-Repo-Format";
    public static final String KIND_FAILED = "repo-format-migration-failed";
    public static final String KIND_NEWER = "repo-format-newer";
    static final String AUTHOR = "spaas";
    static final String REVERT_MESSAGE = "spaas: vraćen format repoa nakon neuspjele nadogradnje";
    /** Koliko commitova unatrag {@link #revertAfterRollback} traži početni commit. */
    static final int REVERT_SEARCH = 1000;
    private static final Logger LOG = Logger.getLogger(RepoMigrator.class);

    /**
     * Ishod {@link #migrate()}: {@code commit} je migracijski commit (null kad ga nije bilo), {@code error} razlog
     * neuspjeha (null kad ga nema). Bez migracije i bez greške {@code from == to} (repo je već u ciljnom ili novijem
     * formatu, ili nema {@code cluster.yml}).
     */
    public record MigrationResult(int from, int to, String commit, String error) {
        public boolean migrated() {
            return commit != null && to > from;
        }

        public boolean failed() {
            return error != null;
        }
    }

    private final GitStore git;
    private final Map<Integer, RepoMigration> byFrom;
    private final int target;
    private final boolean enabled;
    private volatile String failure;
    /** Prva odgoda ponovnog pokušaja neuspjele migracije na istom HEAD-u; svaka sljedeća je dvostruka. */
    static final java.time.Duration RETRY_MIN = java.time.Duration.ofMinutes(5);
    /** Najdulja odgoda ponovnog pokušaja na istom HEAD-u. */
    static final java.time.Duration RETRY_MAX = java.time.Duration.ofHours(6);
    java.util.function.Supplier<java.time.Instant> clock = java.time.Instant::now;
    /** HEAD zadnjeg pada migracije, uzastopni padovi na njemu i kad smije ponovno (pod RepoLockom). */
    private String failedHead;
    private int failedCount;
    private java.time.Instant retryAt;

    @Inject
    public RepoMigrator(GitStore git, @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, List.of(new M1To2()), RepoFormat.CURRENT, GitStoreProducer.remoteConfigured(repoUrl, stateDir));
    }

    /** Migracije {@code migrations} do formata {@code target} (testovi: sintetski lanci). */
    public RepoMigrator(GitStore git, List<RepoMigration> migrations, int target) {
        this(git, migrations, target, true);
    }

    private RepoMigrator(GitStore git, List<RepoMigration> migrations, int target, boolean enabled) {
        this.git = git;
        Map<Integer, RepoMigration> m = new HashMap<>();
        for (RepoMigration x : migrations) {
            if (m.put(x.from(), x) != null) throw new IllegalArgumentException("dvije migracije iz formata " + x.from());
        }
        this.byFrom = Collections.unmodifiableMap(m);
        this.target = target;
        this.enabled = enabled;
    }

    /**
     * Pri pokretanju, u pozadini (start ne čeka remote): repo starijeg formata se dohvati i migrira. Bez
     * {@code spaas.repo-url} nema repoa ni migracije.
     */
    void onStart(@Observes StartupEvent ev) {
        if (!enabled) return;
        Thread.ofVirtual().name("spaas-repo-format").start(this::migrateOnStart);
    }

    void migrateOnStart() {
        try {
            RepoLock.run(() -> {
                OptionalInt f = RepoFormat.at(git);
                if (f.isEmpty() || f.getAsInt() >= target) return;
                // migracija ide na vrh remotea (inače bi push bio odbijen); razilaženje rješava watcher
                if (git.fetchAndFastForward().diverged()) return;
                migrate();
            });
        } catch (RuntimeException e) {
            LOG.warnf("Provjera formata repoa pri pokretanju nije uspjela (ponavlja se nakon dohvata): %s",
                    e.getMessage());
        }
    }

    /** Migrira HEAD do ciljnog formata (pod {@link RepoLock}); nikad ne baca. */
    public MigrationResult migrate() {
        return RepoLock.run(this::migrateLocked);
    }

    private MigrationResult migrateLocked() {
        String head = git.head();
        Optional<byte[]> cluster = head == null ? Optional.empty() : git.read(RepoPaths.clusterYml());
        if (cluster.isEmpty()) return new MigrationResult(target, target, null, null);
        int from;
        try {
            from = RepoFormat.read(cluster.get());
        } catch (IllegalArgumentException e) {
            return failed(0, e.getMessage());
        }
        if (from >= target) {
            failure = null;
            failedHead = null;
            return new MigrationResult(from, from, null, null);
        }
        // isti HEAD na kojem je pala: ponovni pokušaj tek nakon odgode (svaki je commit, push i reset)
        String lastFailure = failure;
        if (lastFailure != null && head.equals(failedHead) && clock.get().isBefore(retryAt)) {
            return new MigrationResult(from, from, null, lastFailure);
        }
        Overlay ctx = new Overlay(git);
        try {
            for (int v = from; v < target; v++) {
                RepoMigration m = byFrom.get(v);
                if (m == null) throw new IllegalStateException("nema migracije formata " + v + " → " + (v + 1));
                LOG.infof("Format repoa %d → %d: %s", v, v + 1, m.title());
                m.apply(ctx);
                int now = RepoFormat.read(ctx.read(RepoPaths.clusterYml())
                        .orElseThrow(() -> new IllegalStateException("migracija je obrisala cluster.yml")));
                if (now != v + 1) {
                    throw new IllegalStateException("migracija " + v + " → " + (v + 1) + " je ostavila "
                            + RepoFormat.FIELD + ": " + now);
                }
            }
            String commit = CommitPush.run(CommitSource.JOB, git, head, ctx.writes(), ctx.deletes(),
                    "spaas: format repoa " + from + " → " + target, AUTHOR, Map.of(TRAILER, from + "->" + target));
            failure = null;
            failedHead = null;
            LOG.infof("Repo je migriran s formata %d na %d (commit %s)", from, target, commit);
            return new MigrationResult(from, target, commit, null);
        } catch (RuntimeException e) {
            // odbijen push dohvaća remote, pa je HEAD nov i sljedeći krug pokušava odmah
            String failedAt = git.head();
            failedCount = failedAt != null && failedAt.equals(failedHead) ? failedCount + 1 : 1;
            failedHead = failedAt;
            java.time.Duration wait = RETRY_MIN.multipliedBy(1L << Math.min(failedCount - 1, 16));
            retryAt = clock.get().plus(wait.compareTo(RETRY_MAX) > 0 ? RETRY_MAX : wait);
            return failed(from, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private MigrationResult failed(int from, String why) {
        failure = why;
        LOG.warnf("Migracija formata repoa nije uspjela, repo je netaknut: %s", why);
        return new MigrationResult(from, from, null, why);
    }

    /**
     * Nakon povratka na stariji kontroler (neuspjela nadogradnja spaasa): jedan commit {@value #REVERT_MESSAGE} vraća
     * sve migracijske commitove (trailer {@value #TRAILER}) nastale nakon {@code headBefore}, ali samo kad nijedan
     * kasniji commit ne dira iste datoteke (tuđa izmjena se ne gazi). Vraća false i ne mijenja ništa kad
     * {@code headBefore} nije u povijesti HEAD-a, kad kasniji commit dira iste datoteke ili kad commit ili push ne
     * uspije; true i kad nema migracijskih commitova. Smije i kad je repo u novijem formatu od podržanog.
     */
    public boolean revertAfterRollback(String headBefore) {
        return RepoLock.run(() -> {
            try {
                return revertLocked(headBefore);
            } catch (RuntimeException e) {
                LOG.warnf("Povratak formata repoa nije uspio: %s", e.getMessage());
                return false;
            }
        });
    }

    private boolean revertLocked(String headBefore) {
        if (headBefore == null || git.head() == null) return false;
        // na vrh remotea: inače bi tuđi kasniji commit dao odbijen push (a radna kopija je možda zaostala)
        if (git.fetchAndFastForward().diverged()) {
            LOG.warn("Povratak formata repoa: lokalna kopija se razišla s remoteom");
            return false;
        }
        String head = git.head();
        List<CommitInfo> log = git.log(REVERT_SEARCH, null);
        int idx = -1;
        for (int i = 0; i < log.size(); i++) {
            if (log.get(i).id().equals(headBefore)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            LOG.warnf("Povratak formata repoa: commit %s nije u povijesti HEAD-a", headBefore);
            return false;
        }
        List<CommitInfo> after = new ArrayList<>(log.subList(0, idx));
        Collections.reverse(after); // od najstarijeg
        // putanja → prvi migracijski commit koji ju je mijenjao (vraća se na stanje prije njega)
        Map<String, String> firstMigration = new TreeMap<>();
        for (CommitInfo c : after) {
            if (git.trailers(c.id()).containsKey(TRAILER)) {
                for (String p : c.paths()) firstMigration.putIfAbsent(p, c.id());
            } else {
                for (String p : c.paths()) {
                    if (firstMigration.containsKey(p)) {
                        LOG.warnf("Povratak formata repoa odbijen: commit %s nakon migracije mijenja %s",
                                c.shortId(), p);
                        return false;
                    }
                }
            }
        }
        if (firstMigration.isEmpty()) return true;
        Map<String, byte[]> writes = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        firstMigration.forEach((path, commit) -> {
            Optional<byte[]> before = git.readAt(commit + "^", path);
            if (before.isPresent()) {
                writes.put(path, before.get());
            } else {
                deletes.add(path);
            }
        });
        String commit = CommitPush.runFormatChange(git, head, writes, deletes, REVERT_MESSAGE, AUTHOR, Map.of());
        LOG.infof("Migracije formata repoa nakon %s su vraćene (commit %s)", headBefore, commit);
        return true;
    }

    /** Je li repo (s remoteom) u formatu novijem od podržanog; bez repoa ne. */
    public boolean newerFormat() {
        return enabled && RepoFormatGuard.newer(git);
    }

    /**
     * Je li repo u ciljnom formatu (spremnost kontrolera nakon nadogradnje): bez repoa ({@code spaas.repo-url}) ili
     * {@code cluster.yml} da; stariji (migracija nije uspjela) ili noviji format ne.
     */
    public boolean done() {
        if (!enabled) return true;
        try {
            OptionalInt f = RepoFormat.at(git);
            return f.isEmpty() || f.getAsInt() == target;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Pažnja klastera: neuspjela migracija i repo u novijem formatu (kontroler samo čita). */
    public List<Attention> attention() {
        List<Attention> out = new ArrayList<>();
        String f = failure;
        if (f != null) {
            out.add(new Attention(KIND_FAILED, "error", "Migracija formata repoa nije uspjela: " + f
                    + "; repo je ostao netaknut, a migracija se ponavlja nakon sljedećeg dohvata s remotea"));
        }
        if (enabled) {
            OptionalInt n;
            try {
                n = RepoFormatGuard.formatOrEmpty(git);
            } catch (RuntimeException e) {
                n = OptionalInt.empty(); // nedostupan repo (klon nije uspio): o formatu se ništa ne zna
            }
            if (n.isPresent() && n.getAsInt() > RepoFormat.CURRENT) {
                out.add(new Attention(KIND_NEWER, "error",
                        RepoFormatNewerException.message(n.getAsInt(), RepoFormat.CURRENT)));
            }
        }
        return out;
    }

    /** HEAD uz izmjene lanca (zapisi i brisanja), za {@link MigrationContext}. */
    static final class Overlay implements MigrationContext {
        private final GitStore git;
        private final Map<String, byte[]> writes = new LinkedHashMap<>();
        private final Set<String> deletes = new LinkedHashSet<>();

        Overlay(GitStore git) {
            this.git = git;
        }

        @Override
        public Optional<byte[]> read(String path) {
            if (writes.containsKey(path)) return Optional.of(writes.get(path).clone());
            if (deletes.contains(path)) return Optional.empty();
            return git.read(path);
        }

        @Override
        public void write(String path, byte[] b) {
            deletes.remove(path);
            writes.put(path, b.clone());
        }

        @Override
        public void delete(String path) {
            writes.remove(path);
            if (git.read(path).isPresent()) deletes.add(path);
        }

        @Override
        public List<String> list(String prefix) {
            TreeSet<String> out = new TreeSet<>();
            for (String p : git.listTree()) {
                if (p.startsWith(prefix) && !deletes.contains(p)) out.add(p);
            }
            for (String p : writes.keySet()) {
                if (p.startsWith(prefix)) out.add(p);
            }
            return List.copyOf(out);
        }

        Map<String, byte[]> writes() {
            return writes;
        }

        Set<String> deletes() {
            return deletes;
        }
    }
}
