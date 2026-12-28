package net.slavus.spaas.templates;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.TextDiff;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Katalozi predložaka s interneta (izvori u {@code cluster.yml}, {@link CatalogSource}).
 *
 * <p>Dohvat: zaseban read-only bare klon po katalogu u {@code <state>/catalogs/<ime>}, plitko ({@code depth 1}) i
 * samo pinani ref ({@code refs/tags/<ref>} ili commit) u {@code refs/spaas/pinned}, bez vjerodajnica i samo preko
 * HTTPS-a. Prijenos prekida {@link FetchGuard} (rok i veličina). Dohvat ide u privremeni direktorij; tek kad prođe
 * provjere (pin, veličina, {@code index.yml}) zamjenjuje prethodni, pa neuspjeh ostavlja zadnji ispravan katalog.
 * Datoteke se čitaju izravno iz git objekata (nema radne kopije, symlinkova ni submodula na disku).
 *
 * <p>Sidro povjerenja je pinani commit u {@code cluster.yml} ({@code catalogs[].commit}): prvi uspješan dohvat taga
 * ga zapisuje (commit uz audit), a tag koji se poslije pomakne je greška dok admin izričito ne prihvati novi commit
 * ({@link #repin}).
 *
 * <p>Katalog sam ne daje predloške čarobnjaku: predložak se mora vendorati u repo klastera
 * ({@code templates/<id>/} + {@code .source.yml}) izričitim pozivom {@link #vendor}, commitom uz audit. Servis tako
 * nikad ne ovisi o dostupnosti kataloga, a git klastera ostaje izvor istine.
 */
@ApplicationScoped
public class CatalogService {

    static final String AUDIT_SOURCE = "katalog izvor promijenjen";
    static final String AUDIT_SOURCE_REMOVED = "katalog izvor uklonjen";
    static final String AUDIT_PIN = "katalog pinan";
    static final String AUDIT_REPIN = "katalog ponovno pinan";
    static final String AUDIT_VENDOR = "predložak iz kataloga";
    static final String PINNED_REF = "refs/spaas/pinned";
    static final int MAX_SOURCES = 10;
    /** Rok za pojedinu mrežnu operaciju JGit-a (spajanje, čitanje). */
    static final int TIMEOUT_SECONDS = 60;
    /** Ukupni rok prijenosa (sat), neovisno o tome koliko sporo poslužitelj šalje. */
    static final Duration FETCH_DEADLINE = Duration.ofSeconds(120);
    /** Koliko zahtjev čeka da drugi dohvat završi prije 409. */
    static final long BUSY_WAIT_MS = 500;
    static final String FETCH_PREFIX = ".fetch-";
    private static final String CFG = "spaas";

    /** Granice protiv zloupotrebe: veličina dohvaćenog repoa, pojedine datoteke predloška i broj unosa. */
    public record Limits(long maxRepoBytes, int maxFileBytes, int maxEntries) {
        public static final Limits DEFAULT = new Limits(16L * 1024 * 1024, 256 * 1024, 200);
    }

    /**
     * Unos kataloga za GUI. {@code installedVersion}/{@code installedFrom} iz {@code .source.yml} u repou;
     * {@code updateAvailable}: vendoran iz ovog kataloga, a katalog ima drugu verziju ili druge datoteke od
     * vendoranih; {@code modified}: datoteke u repou izmijenjene su nakon vendoranja; {@code commitMismatch}: vendoran
     * iz istog url/ref, ali iz drugog commita (tag je ponovno pinan); {@code localTemplate}: u repou je istoimeni
     * predložak koji nije iz kataloga (ne prepisuje se); {@code error}: zašto se unos ne može koristiti.
     */
    public record EntryView(String id, String version, String status, String name, String description,
            boolean builtin, String installedVersion, String installedFrom, boolean updateAvailable, boolean modified,
            boolean commitMismatch, boolean localTemplate, String error) {}

    /**
     * Izvor i stanje lokalne kopije. {@code pinnedCommit} je sidro iz {@code cluster.yml} (null dok tag nije prvi put
     * dohvaćen); {@code commit} je dohvaćeni commit (null dok katalog nije dohvaćen za ovaj url/ref/pin);
     * {@code movedTo} je commit na koji tag sada pokazuje kad se pomaknuo (prihvaća se s {@link #repin}).
     */
    public record SourceView(String name, String url, String ref, String pinnedCommit, String commit,
            String fetchedAt, String error, String movedTo, List<EntryView> entries) {}

    /**
     * Diff predloška u repou prema katalogu. Potvrda vendoranja šalje natrag {@code head} ({@code expectedHead}) i
     * {@code catalogCommit}; {@code sha256} su datoteke kataloga koje će biti vendorane; {@code replacesCatalog} je
     * katalog iz kojeg je predložak sada (traži izričitu zamjenu); {@code backupHooks} su hookovi predloška
     * ({@link CatalogPolicy#hooks}), koji se izvode kao root na nodeu.
     */
    public record Diff(String catalog, String id, String installedVersion, String version, String status,
            String head, String catalogCommit, Map<String, String> sha256, String replacesCatalog, String diff,
            List<String> backupHooks) {}

    /** Učitan unos: datoteke iz kataloga i predložak, ili greška. */
    private record Loaded(CatalogIndex.Entry entry, Map<String, byte[]> files, Template template, String error) {}

    private record Snapshot(String commit, String fetchedAt, List<Loaded> entries, String error) {}

    private static final class FetchException extends Exception {
        FetchException(String message) {
            super(message);
        }
    }

    /**
     * Nikad ne daje vjerodajnice (ni zadane JGit-ove): katalog je javan. Instanca po dohvatu, ne statička: JGit se u
     * native imageu inicijalizira u runtimeu, pa njegov podtip ne smije biti u heapu imagea (NativeStaticInitTest).
     */
    private static final class NoCredentials extends CredentialsProvider {
        @Override
        public boolean isInteractive() {
            return false;
        }

        @Override
        public boolean supports(CredentialItem... items) {
            return false;
        }

        @Override
        public boolean get(URIish uri, CredentialItem... items) {
            return false;
        }
    }

    /**
     * Prekida prijenos (JGit pita {@link #isCancelled} tijekom primanja paketa) kad prođe ukupni rok ili kad
     * privremeni direktorij dohvata (uključujući paket koji upravo stiže) premaši najveću veličinu kataloga.
     */
    static final class FetchGuard implements ProgressMonitor {
        private final Path dir;
        private final long maxBytes;
        private final Duration deadline;
        private final LongSupplier nanoClock;
        private final long start;
        private volatile String reason;

        FetchGuard(Path dir, long maxBytes, Duration deadline, LongSupplier nanoClock) {
            this.dir = dir;
            this.maxBytes = maxBytes;
            this.deadline = deadline;
            this.nanoClock = nanoClock;
            this.start = nanoClock.getAsLong();
        }

        String reason() {
            return reason;
        }

        @Override
        public boolean isCancelled() {
            if (reason != null) {
                return true;
            }
            if (nanoClock.getAsLong() - start > deadline.toNanos()) {
                reason = "dohvat traje predugo (više od " + deadline.toSeconds() + " s)";
            } else {
                long size = dirSizeQuiet(dir);
                if (size > maxBytes) {
                    reason = "katalog je prevelik (više od " + maxBytes + " B)";
                }
            }
            return reason != null;
        }

        @Override
        public void start(int totalTasks) {}

        @Override
        public void beginTask(String title, int totalWork) {}

        @Override
        public void update(int completed) {}

        @Override
        public void endTask() {}

        @Override
        public void showDuration(boolean enabled) {}
    }

    private static final Logger LOG = Logger.getLogger(CatalogService.class);

    private final GitStore git;
    private final Audit audit;
    private final JobService jobs;
    private final Path root;
    private final Limits limits;
    private final boolean allowFileUrlsForTests;
    private final Map<String, String> refreshErrors = new ConcurrentHashMap<>();
    private final Map<String, String> movedTo = new ConcurrentHashMap<>();
    /** Zamjena i čitanje lokalnih kopija. */
    private final Object dirLock = new Object();
    /** Jedan dohvat (ili uklanjanje izvora) odjednom; drugi zahtjev dobiva 409 umjesto da čeka mrežu. */
    private final ReentrantLock fetchLock = new ReentrantLock();

    @Inject
    public CatalogService(GitStore git, Audit audit, JobService jobs,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, audit, jobs, Path.of(stateDir), Limits.DEFAULT, false);
    }

    /**
     * @param allowFileUrlsForTests testna kuka: dopušta {@code file:} izvore (lokalni git repo, bez mreže). Bean iz
     *                              CDI-ja je uvijek nema.
     */
    CatalogService(GitStore git, Audit audit, JobService jobs, Path stateDir, Limits limits,
            boolean allowFileUrlsForTests) {
        this.git = git;
        this.audit = audit;
        this.jobs = jobs;
        this.root = stateDir.resolve("catalogs");
        this.limits = limits;
        this.allowFileUrlsForTests = allowFileUrlsForTests;
        removeLeftovers();
    }

    /** Privremeni direktoriji dohvata prekinutog gašenjem kontrolera. */
    private void removeLeftovers() {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> s = Files.list(root)) {
            for (Path p : s.filter(p -> p.getFileName().toString().startsWith(FETCH_PREFIX)).toList()) {
                deleteTree(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // --- izvori ---

    public List<SourceView> list() {
        ClusterConfig cluster = cluster();
        List<CatalogSource> sources = cluster.catalogs();
        Map<String, Integer> names = new HashMap<>();
        for (CatalogSource s : sources) {
            if (s.name() != null) names.merge(s.name(), 1, Integer::sum);
        }
        List<SourceView> out = new ArrayList<>();
        for (int i = 0; i < sources.size(); i++) {
            CatalogSource s = sources.get(i);
            String name = s.name() == null ? "#" + (i + 1) : s.name();
            if (names.getOrDefault(s.name(), 0) > 1) {
                out.add(new SourceView(name, s.url(), s.ref(), s.commit(), null, null,
                        "Ime kataloga " + name + " je u cluster.yml dvaput", null, List.of()));
            } else {
                out.add(view(s, name, cluster));
            }
        }
        return out;
    }

    /**
     * Dodaje ili mijenja izvor (po imenu); commit {@code cluster.yml} uz audit. Promjena url-a ili refa briše pin
     * (za commit ref pin je sam ref). Ostali unosi u {@code catalogs} ostaju doslovno kakvi jesu.
     *
     * @return hash commita
     */
    public String putSource(CatalogSource requested, String author) {
        CatalogSource v = CatalogSource.validate(requested, allowFileUrlsForTests);
        String commit = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ObjectNode doc = clusterDoc();
            ArrayNode arr = catalogsNode(doc);
            int replace = -1;
            CatalogSource s = v.withCommit(v.isCommit() ? v.ref() : null);
            for (int i = 0; i < arr.size(); i++) {
                CatalogSource c = CatalogSource.fromNode(arr.get(i));
                if (Objects.equals(c.name(), v.name())) {
                    if (replace < 0) {
                        replace = i;
                        if (Objects.equals(c.url(), v.url()) && Objects.equals(c.ref(), v.ref()) && c.commit() != null
                                && !v.isCommit()) {
                            s = v.withCommit(c.commit()); // isti izvor: pin ostaje
                        }
                    }
                } else if (c.url() != null && sameUrl(c.url(), v.url())) {
                    throw CatalogSource.invalid("Katalog s adresom " + v.url() + " već postoji: " + c.name());
                }
            }
            if (replace >= 0) {
                arr.set(replace, s.toNode());
            } else {
                if (arr.size() >= MAX_SOURCES) {
                    throw CatalogSource.invalid("Najviše " + MAX_SOURCES + " kataloga");
                }
                arr.add(s.toNode());
            }
            doc.set("catalogs", arr);
            String c = commitDoc(doc, "katalog: izvor " + v.name() + " (" + v.url() + "@" + v.ref() + ")", author);
            audit.record(author, AUDIT_SOURCE, v.name() + " " + v.url() + "@" + v.ref());
            return c;
        });
        refreshErrors.remove(v.name());
        movedTo.remove(v.name());
        return commit;
    }

    /** Uklanja izvor (sve unose tog imena) i njegovu lokalnu kopiju; vendorani predlošci ostaju. @return commit */
    public String removeSource(String name, String author) {
        lockFetch();
        try {
            String commit = RepoLock.run(() -> {
                git.fetchAndFastForward();
                ObjectNode doc = clusterDoc();
                ArrayNode arr = catalogsNode(doc);
                boolean removed = false;
                for (int i = arr.size() - 1; i >= 0; i--) {
                    if (Objects.equals(CatalogSource.fromNode(arr.get(i)).name(), name)) {
                        arr.remove(i);
                        removed = true;
                    }
                }
                if (!removed) {
                    throw new NotFoundException("Nema kataloga " + name);
                }
                if (arr.isEmpty()) {
                    doc.remove("catalogs");
                } else {
                    doc.set("catalogs", arr);
                }
                String c = commitDoc(doc, "katalog: uklonjen izvor " + name, author);
                audit.record(author, AUDIT_SOURCE_REMOVED, name);
                return c;
            });
            refreshErrors.remove(name);
            movedTo.remove(name);
            if (ServiceName.isValid(name)) {
                synchronized (dirLock) {
                    deleteTree(root.resolve(name));
                }
            }
            return commit;
        } finally {
            fetchLock.unlock();
        }
    }

    /**
     * Izričito prihvaća novi commit taga (npr. nakon greške da se tag pomaknuo): zapisuje ga kao pin u
     * {@code cluster.yml} commitom uz audit. Sadržaj se dohvaća sljedećim osvježavanjem.
     *
     * @return hash commita
     */
    public String repin(String name, String commit, String author) {
        if (!CatalogSource.isCommitId(commit)) {
            throw CatalogSource.invalid("Pin mora biti puni commit (40 heks znakova): " + commit);
        }
        CatalogSource s = validSource(name);
        if (s.isCommit() && !s.ref().equals(commit)) {
            throw CatalogSource.invalid("Izvor " + name + " je pinan na commit " + s.ref() + "; promijeni ref");
        }
        String c = RepoLock.run(() -> {
            git.fetchAndFastForward();
            String r = writePin(name, s, commit, "katalog: ponovno pinan " + name + " " + s.ref() + " → "
                    + commit.substring(0, 12), author);
            if (r == null) {
                throw new NotFoundException("Nema kataloga " + name);
            }
            audit.record(author, AUDIT_REPIN, name + " " + s.url() + "@" + s.ref() + " " + commit);
            return r;
        });
        refreshErrors.remove(name);
        movedTo.remove(name);
        return c;
    }

    /** Postavlja pin unosa (ime, isti url i ref); null ako takvog unosa više nema. */
    private String writePin(String name, CatalogSource s, String commit, String message, String author) {
        ObjectNode doc = clusterDoc();
        ArrayNode arr = catalogsNode(doc);
        for (int i = 0; i < arr.size(); i++) {
            CatalogSource c = CatalogSource.fromNode(arr.get(i));
            if (Objects.equals(c.name(), name) && s.url().equals(c.url() == null ? null : c.url().strip())
                    && s.ref().equals(c.ref() == null ? null : c.ref().strip()) && arr.get(i) instanceof ObjectNode o) {
                o.put("commit", commit);
                doc.set("catalogs", arr);
                return commitDoc(doc, message, author);
            }
        }
        return null;
    }

    private ObjectNode clusterDoc() {
        return RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
    }

    private static ArrayNode catalogsNode(ObjectNode doc) {
        JsonNode n = doc.get("catalogs");
        return n instanceof ArrayNode a ? a.deepCopy() : doc.arrayNode();
    }

    private String commitDoc(ObjectNode doc, String message, String author) {
        return CommitPush.run(git, git.head(), Map.of(RepoPaths.clusterYml(), RepoYaml.write(doc)), Set.of(), message,
                author);
    }

    private static boolean sameUrl(String a, String b) {
        return normalize(a).equals(normalize(b));
    }

    private static String normalize(String url) {
        String u = url.strip().toLowerCase(Locale.ROOT);
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u.endsWith(".git") ? u.substring(0, u.length() - 4) : u;
    }

    // --- dohvat ---

    /**
     * Osvježava jedan izvor ({@code name}) ili sve ({@code null}) kao posao, da zahtjev ne čeka mrežu. Posao ne uspije
     * ako ijedan izvor ne uspije; greška je i uz izvor u {@link #list}.
     *
     * @throws CatalogConflictException CATALOG_BUSY kad dohvat već traje
     */
    public String refreshJob(String name, String user) {
        List<String> names = name == null
                ? cluster().catalogs().stream().map(CatalogSource::name).filter(Objects::nonNull).distinct().toList()
                : List.of(source(name).name());
        if (fetchLock.isLocked()) {
            throw busy();
        }
        return jobs.start("Osvježavanje kataloga " + (name == null ? "(svi)" : name), user, job -> {
            List<String> failed = new ArrayList<>();
            for (String n : names) {
                SourceView v = refresh(n, user);
                if (v.error() != null) {
                    failed.add(n + ": " + v.error());
                    job.log(n + ": " + v.error());
                } else {
                    job.log(n + ": dohvaćen " + v.commit());
                }
            }
            if (!failed.isEmpty()) {
                throw new IllegalStateException(String.join("; ", failed));
            }
        });
    }

    /** Dohvaća izvor (mreža); greška se ne baca nego prikazuje u {@link SourceView#error()}. */
    public SourceView refresh(String name, String user) {
        CatalogSource raw = source(name);
        lockFetch();
        try {
            refreshQuietly(raw, user);
        } finally {
            fetchLock.unlock();
        }
        CatalogSource now = source(name); // s pinom koji je dohvat možda upravo zapisao
        return view(now, now.name(), cluster());
    }

    private void lockFetch() {
        try {
            if (!fetchLock.tryLock(BUSY_WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw busy();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw busy();
        }
    }

    private static CatalogConflictException busy() {
        return new CatalogConflictException("CATALOG_BUSY", "Osvježavanje kataloga je u tijeku; pokušaj kad završi");
    }

    /** Samo za testove: izvodi {@code body} dok druga nit drži bravu dohvata. */
    <T> T whileFetching(Supplier<T> body) {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            fetchLock.lock();
            try {
                locked.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                fetchLock.unlock();
            }
        });
        try {
            locked.await();
            return body.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            release.countDown();
            try {
                holder.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void refreshQuietly(CatalogSource raw, String user) {
        try {
            CatalogSource s = CatalogSource.validate(raw, allowFileUrlsForTests);
            String commit = fetch(s);
            refreshErrors.remove(s.name());
            movedTo.remove(s.name());
            if (s.commit() == null) {
                recordPin(s, commit, user);
            }
        } catch (ValidationException e) {
            refreshErrors.put(raw.name(), message(e));
        } catch (FetchException e) {
            refreshErrors.put(raw.name(), e.getMessage());
        } catch (GitAPIException | JGitInternalException | IOException | UncheckedIOException
                | IllegalArgumentException e) {
            refreshErrors.put(raw.name(), "Dohvat kataloga nije uspio: " + e.getMessage());
        }
    }

    /** Prvi uspješan dohvat taga: commit postaje pin u cluster.yml (commit uz audit). */
    private void recordPin(CatalogSource s, String commit, String user) {
        try {
            RepoLock.run(() -> {
                git.fetchAndFastForward();
                String c = writePin(s.name(), s, commit, "katalog: pin " + s.name() + " " + s.ref() + " → "
                        + commit.substring(0, 12), user);
                if (c != null) {
                    audit.record(user, AUDIT_PIN, s.name() + " " + s.url() + "@" + s.ref() + " " + commit);
                }
            });
        } catch (RuntimeException e) {
            refreshErrors.put(s.name(), "Katalog je dohvaćen, ali pin nije zapisan u cluster.yml: " + e.getMessage());
        }
    }

    /** @return dohvaćeni commit */
    private String fetch(CatalogSource s) throws FetchException, GitAPIException, IOException {
        Files.createDirectories(root);
        Path tmp = Files.createTempDirectory(root, FETCH_PREFIX + s.name() + "-");
        try {
            String commit;
            try (Repository r = new FileRepositoryBuilder().setGitDir(tmp.toFile()).setBare().build();
                    Git g = Git.wrap(r)) {
                r.create(true);
                StoredConfig cfg = r.getConfig();
                // lokalna konfiguracija nadjačava korisničku: bez preusmjeravanja (drugi host ili http), uvijek
                // provjera certifikata, bez proxyja, kolačića i dodatnih zaglavlja
                cfg.setString("http", null, "followRedirects", "false");
                cfg.setBoolean("http", null, "sslVerify", true);
                cfg.setString("http", null, "proxy", "");
                cfg.setString("http", null, "cookieFile", "");
                cfg.setStringList("http", null, "extraHeader", List.of(""));
                cfg.save();

                RefSpec spec;
                ObjectId advertised = null;
                if (s.isCommit()) {
                    spec = new RefSpec(s.ref() + ":" + PINNED_REF);
                } else {
                    Collection<Ref> refs = transport(g.lsRemote().setRemote(s.url()).setHeads(true).setTags(true))
                            .call();
                    Optional<Ref> tag = refs.stream().filter(x -> x.getName().equals("refs/tags/" + s.ref()))
                            .findFirst();
                    boolean branch = refs.stream().anyMatch(x -> x.getName().equals("refs/heads/" + s.ref()));
                    if (tag.isEmpty() && branch) {
                        throw new FetchException("Ref " + s.ref() + " je grana, a ne tag: katalog se pina na tag ili"
                                + " na commit, da se ne mijenja bez izmjene u cluster.yml");
                    }
                    if (tag.isEmpty()) {
                        throw new FetchException("Tag " + s.ref() + " ne postoji u katalogu " + s.url());
                    }
                    advertised = tag.get().getObjectId();
                    spec = new RefSpec("+refs/tags/" + s.ref() + ":" + PINNED_REF);
                }
                FetchGuard guard = new FetchGuard(tmp, limits.maxRepoBytes(), FETCH_DEADLINE, System::nanoTime);
                try {
                    // bez setCheckFetchedObjects: JGit-ova provjera povezanosti ne poznaje plitku granicu i odbija
                    // svaki plitki dohvat
                    transport(g.fetch().setRemote(s.url()).setRefSpecs(spec).setDepth(1).setTagOpt(TagOpt.NO_TAGS)
                            .setRemoveDeletedRefs(false).setProgressMonitor(guard)).call();
                } catch (GitAPIException | RuntimeException e) {
                    // prekid čuvara JGit javlja ovisno o trenutku (pregovaranje, primanje paketa, indeksiranje)
                    // različitim iznimkama; razlog je uvijek čuvarov
                    if (guard.reason() != null) {
                        FetchException fe = new FetchException("Dohvat kataloga je prekinut: " + guard.reason());
                        fe.addSuppressed(e);
                        throw fe;
                    }
                    throw e;
                }
                if (guard.reason() != null) {
                    throw new FetchException("Dohvat kataloga je prekinut: " + guard.reason());
                }

                if (s.isCommit() && r.exactRef(PINNED_REF) == null) {
                    // JGit dohvaća objekt traženog commita, ali odredišni ref ne postavlja sam
                    ObjectId want = ObjectId.fromString(s.ref());
                    if (!r.getObjectDatabase().has(want)) {
                        throw new FetchException("Katalog " + s.url() + " ne daje commit " + s.ref()
                                + " (ne postoji ili poslužitelj ne dopušta dohvat po commitu): koristi tag");
                    }
                    RefUpdate u = r.updateRef(PINNED_REF);
                    u.setNewObjectId(want);
                    u.disableRefLog();
                    u.forceUpdate();
                }
                Ref pinnedRef = r.exactRef(PINNED_REF);
                if (advertised != null && (pinnedRef == null || !advertised.equals(pinnedRef.getObjectId()))) {
                    throw new FetchException("Tag " + s.ref() + ": dohvaćeni objekt nije onaj koji katalog oglašava");
                }
                ObjectId pinned = r.resolve(PINNED_REF + "^{commit}");
                if (pinned == null) {
                    throw new FetchException("Ref " + s.ref() + " ne pokazuje na commit");
                }
                commit = pinned.name();
                if (s.isCommit() && !commit.equals(s.ref())) {
                    throw new FetchException("Dohvaćen je commit " + commit + " umjesto " + s.ref());
                }
                if (s.commit() != null && !commit.equals(s.commit())) {
                    movedTo.put(s.name(), commit);
                    throw new FetchException("Tag " + s.ref() + " se pomaknuo: pinan je " + s.commit().substring(0, 12)
                            + ", a sada pokazuje na " + commit.substring(0, 12) + ". Sadržaj nije zamijenjen; ako je"
                            + " promjena očekivana, provjeri katalog i prihvati novi commit.");
                }
                long size = dirSize(tmp);
                if (size > limits.maxRepoBytes()) {
                    throw new FetchException("Katalog je prevelik (" + size + " B, najviše " + limits.maxRepoBytes()
                            + " B)");
                }
                try (RevWalk w = new RevWalk(r)) {
                    RevTree tree = w.parseCommit(pinned).getTree();
                    CatalogIndex.parse(readIndex(r, tree), limits.maxEntries());
                } catch (IllegalArgumentException e) {
                    throw new FetchException(e.getMessage());
                }
                cfg.setString(CFG, null, "url", s.url());
                cfg.setString(CFG, null, "ref", s.ref());
                cfg.setString(CFG, null, "commit", commit);
                cfg.setString(CFG, null, "fetchedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
                cfg.save();
            }
            synchronized (dirLock) {
                Path dir = root.resolve(s.name());
                deleteTree(dir);
                Files.move(tmp, dir, StandardCopyOption.ATOMIC_MOVE);
            }
            return commit;
        } finally {
            deleteTreeQuietly(tmp);
        }
    }

    /**
     * Brisanje privremenog direktorija dohvata ne smije sakriti ishod dohvata (npr. grešku čuvara veličine); ostatak
     * briše {@link #removeLeftovers} pri sljedećem pokretanju.
     */
    private static void deleteTreeQuietly(Path dir) {
        try {
            deleteTree(dir);
        } catch (UncheckedIOException e) {
            LOG.warnf("Privremeni direktorij dohvata kataloga %s nije obrisan: %s", dir, e.getMessage());
        }
    }

    /**
     * Bez vjerodajnica, s rokom i provjerom objekata; u produkciji samo HTTPS transport (i nakon JGit-ova tumačenja
     * adrese, ne samo prema provjeri u {@link CatalogSource}).
     */
    private <C extends TransportCommand<C, ?>> C transport(C cmd) {
        return cmd.setCredentialsProvider(new NoCredentials()).setTimeout(TIMEOUT_SECONDS).setTransportConfigCallback(t -> {
            if (!allowFileUrlsForTests && !(t instanceof TransportHttp
                    && "https".equalsIgnoreCase(t.getURI().getScheme()))) {
                throw new IllegalArgumentException("Katalog se dohvaća samo preko https: " + t.getURI());
            }
            // bez setObjectChecker: s njim JGit uključuje i provjeru povezanosti, koja odbija svaki plitki dohvat
            // ("peer did not supply a complete object graph"); datoteke se čitaju uz provjeru vrste, veličine i sha256
            t.setCredentialsProvider(new NoCredentials());
        });
    }

    // --- čitanje lokalne kopije ---

    private Snapshot snapshot(CatalogSource s, ClusterConfig cluster) {
        synchronized (dirLock) {
            Path dir = root.resolve(s.name());
            if (!Files.isDirectory(dir)) {
                return null;
            }
            try (Repository r = open(dir); RevWalk w = new RevWalk(r)) {
                StoredConfig c = r.getConfig();
                if (!s.url().equals(c.getString(CFG, null, "url")) || !s.ref().equals(c.getString(CFG, null, "ref"))) {
                    return null; // izvor je promijenjen nakon dohvata: lokalna kopija ne vrijedi
                }
                ObjectId pinned = r.resolve(PINNED_REF + "^{commit}");
                if (pinned == null || s.commit() != null && !s.commit().equals(pinned.name())) {
                    return null; // pin u cluster.yml je drugi commit: lokalna kopija ne vrijedi
                }
                RevCommit commit = w.parseCommit(pinned);
                String fetchedAt = c.getString(CFG, null, "fetchedAt");
                CatalogIndex index;
                try {
                    index = CatalogIndex.parse(readIndex(r, commit.getTree()), limits.maxEntries());
                } catch (IllegalArgumentException | FetchException e) {
                    return new Snapshot(commit.name(), fetchedAt, List.of(), e.getMessage());
                }
                List<Loaded> entries = new ArrayList<>();
                long[] budget = {limits.maxRepoBytes()};
                for (CatalogIndex.Entry e : index.entries()) {
                    entries.add(load(r, commit.getTree(), e, cluster, budget));
                }
                return new Snapshot(commit.name(), fetchedAt, entries, null);
            } catch (IOException e) {
                return new Snapshot(null, null, List.of(), "Lokalna kopija kataloga nije čitljiva: " + e.getMessage());
            }
        }
    }

    private byte[] readIndex(Repository r, RevTree tree) throws IOException, FetchException {
        byte[] b = readFile(r, tree, "index.yml", new long[] {limits.maxFileBytes()});
        if (b == null) {
            throw new FetchException("U katalogu nema index.yml");
        }
        return b;
    }

    /** Datoteka iz stabla; null ako je nema. @throws FetchException ako nije obična datoteka ili je prevelika */
    private byte[] readFile(Repository r, RevTree tree, String path, long[] budget) throws IOException, FetchException {
        try (TreeWalk tw = TreeWalk.forPath(r, path, tree)) {
            if (tw == null) {
                return null;
            }
            FileMode mode = tw.getFileMode(0);
            if (mode != FileMode.REGULAR_FILE && mode != FileMode.EXECUTABLE_FILE) {
                throw new FetchException(path + " nije obična datoteka (symlink, direktorij ili submodul)");
            }
            ObjectLoader l = r.open(tw.getObjectId(0));
            long size = l.getSize();
            if (size > limits.maxFileBytes()) {
                throw new FetchException(path + " je prevelik (" + size + " B, najviše " + limits.maxFileBytes()
                        + " B)");
            }
            if (size > budget[0]) {
                throw new FetchException("Katalog je prevelik: ukupna veličina predložaka premašuje granicu");
            }
            budget[0] -= size;
            return l.getBytes();
        }
    }

    private Loaded load(Repository r, RevTree tree, CatalogIndex.Entry e, ClusterConfig cluster, long[] budget)
            throws IOException {
        if (!e.problems().isEmpty()) {
            return new Loaded(e, Map.of(), null, String.join("; ", e.problems()));
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        try {
            for (String f : CatalogIndex.FILES) {
                byte[] b = readFile(r, tree, e.path() + "/" + f, budget);
                if (b == null) {
                    return new Loaded(e, Map.of(), null, "U katalogu nedostaje " + e.path() + "/" + f);
                }
                if (!sha256(b).equals(e.sha256().get(f))) {
                    return new Loaded(e, Map.of(), null, "sha256 se ne podudara za " + f + ": datoteka nije ona "
                            + "koju index navodi, pa se unos odbija");
                }
                files.put(f, b);
            }
        } catch (FetchException ex) {
            return new Loaded(e, Map.of(), null, ex.getMessage());
        }
        Template t;
        try {
            t = Template.parse(e.id(), files.get("template.yml"), files.get("compose.yml"));
        } catch (IllegalArgumentException ex) {
            return new Loaded(e, files, null, ex.getMessage());
        }
        List<String> problems = composeProblems(t, cluster);
        return new Loaded(e, files, problems.isEmpty() ? t : null, problems.isEmpty() ? null
                : String.join("; ", problems));
    }

    /**
     * Ista provjera kao za ugrađene predloške (iscrtani compose kroz {@link ComposeValidator} i pinani imagei) uz
     * pravila za predloške iz kataloga ({@link CatalogPolicy}: bez pristupa hostu, hookovi samo u kontejneru).
     */
    private static List<String> composeProblems(Template t, ClusterConfig cluster) {
        String base = cluster.baseDomain() == null ? "example.com" : cluster.baseDomain();
        List<String> out = new ArrayList<>();
        try {
            TemplateRenderer.Rendered rendered = TemplateRenderer.render(t, t.id(),
                    t.expose() == null ? null : t.id() + "." + base, base);
            ComposeFile compose = ComposeFile.parse(
                    net.slavus.spaas.compose.GatewayNetwork.rename(rendered.compose(), cluster.gatewayNetworkName()));
            String edge = cluster.edgeNode() == null ? "gateway" : cluster.edgeNode();
            NodeConfig node = new NodeConfig(edge, "192.0.2.1", 22, "root", "SHA256:x", "10.10.0.1", null, null,
                    null, null);
            for (Violation v : ComposeValidator.validate(compose, rendered.appSpec(), cluster, node)) {
                out.add((v.container() == null ? "" : v.container() + ": ") + v.message());
            }
            for (String c : compose.containers()) {
                String image = compose.image(c);
                if (!pinnedImage(image)) {
                    out.add(c + ": image mora imati verziju (tag, ne latest) ili digest: " + image);
                }
            }
            out.addAll(CatalogPolicy.problems(t, compose));
        } catch (RuntimeException ex) {
            out.add(String.valueOf(ex.getMessage()));
        }
        return out;
    }

    static boolean pinnedImage(String image) {
        if (image == null || image.isBlank()) {
            return false;
        }
        if (image.contains("@sha256:")) {
            return true;
        }
        String last = image.substring(image.lastIndexOf('/') + 1);
        int colon = last.indexOf(':');
        return colon > 0 && colon < last.length() - 1 && !last.substring(colon + 1).equals("latest");
    }

    // --- prikaz ---

    private SourceView view(CatalogSource raw, String name, ClusterConfig cluster) {
        CatalogSource s;
        try {
            s = CatalogSource.validate(raw, allowFileUrlsForTests);
        } catch (ValidationException e) {
            return new SourceView(name, raw.url(), raw.ref(), raw.commit(), null, null, message(e), null, List.of());
        }
        Snapshot snap = snapshot(s, cluster);
        String error = refreshErrors.get(s.name());
        String moved = movedTo.get(s.name());
        if (snap == null) {
            return new SourceView(s.name(), s.url(), s.ref(), s.commit(), null, null, error, moved, List.of());
        }
        List<EntryView> entries = new ArrayList<>();
        Map<String, RepoTemplate> repo = repoTemplates(snap.entries().stream().map(l -> l.entry().id()).toList());
        for (Loaded l : snap.entries()) {
            entries.add(entryView(s, snap.commit(), l, repo.get(l.entry().id())));
        }
        return new SourceView(s.name(), s.url(), s.ref(), s.commit(), snap.commit(), snap.fetchedAt(),
                error != null ? error : snap.error(), moved, entries);
    }

    /** Predložak u repou klastera: datoteke i pin (ako je iz kataloga). */
    private record RepoTemplate(Map<String, byte[]> files, CatalogIndex.Pin pin) {

        boolean exists() {
            return !files.isEmpty();
        }
    }

    private Map<String, RepoTemplate> repoTemplates(List<String> ids) {
        return RepoLock.run(() -> {
            Map<String, RepoTemplate> out = new LinkedHashMap<>();
            for (String id : ids) {
                if (ServiceName.isValid(id)) {
                    out.put(id, repoTemplate(id));
                }
            }
            return out;
        });
    }

    private RepoTemplate repoTemplate(String id) {
        String dir = TemplateStore.DIR + "/" + id + "/";
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (String f : CatalogIndex.FILES) {
            git.read(dir + f).ifPresent(b -> files.put(f, b));
        }
        CatalogIndex.Pin pin = null;
        Optional<byte[]> p = git.read(dir + CatalogIndex.Pin.FILE);
        if (p.isPresent()) {
            try {
                pin = CatalogIndex.Pin.parse(p.get());
            } catch (IllegalArgumentException e) {
                pin = null;
            }
        }
        return new RepoTemplate(files, pin);
    }

    private static EntryView entryView(CatalogSource s, String snapshotCommit, Loaded l, RepoTemplate repo) {
        CatalogIndex.Entry e = l.entry();
        String installedVersion = null;
        String installedFrom = null;
        boolean update = false;
        boolean modified = false;
        boolean commitMismatch = false;
        boolean local = false;
        if (repo != null && repo.exists()) {
            CatalogIndex.Pin pin = repo.pin();
            if (pin == null) {
                local = true;
            } else {
                installedVersion = pin.version();
                installedFrom = pin.catalog();
                for (String f : CatalogIndex.FILES) {
                    byte[] b = repo.files().get(f);
                    if (b == null || !sha256(b).equals(pin.sha256().get(f))) {
                        modified = true;
                    }
                }
                if (s.name().equals(installedFrom)) {
                    commitMismatch = s.url().equals(pin.url()) && s.ref().equals(pin.ref())
                            && !Objects.equals(snapshotCommit, pin.commit());
                    update = l.error() == null && (!Objects.equals(e.version(), pin.version())
                            || !e.sha256().equals(pin.sha256()));
                }
            }
        }
        Template t = l.template();
        return new EntryView(e.id(), e.version(), e.status(), t == null ? null : t.name(),
                t == null ? null : t.description(), TemplateStore.BUILTIN.contains(e.id()), installedVersion,
                installedFrom, update, modified, commitMismatch, local, l.error());
    }

    // --- vendoranje ---

    /** Diff datoteka predloška u repou prema katalogu (prazno ako predložak u repou ne postoji). */
    public Diff diff(String catalog, String id) {
        CatalogSource s = validSource(catalog);
        Usable u = usable(s, id);
        Loaded l = u.loaded();
        return RepoLock.run(() -> {
            RepoTemplate repo = repoTemplate(id);
            StringBuilder out = new StringBuilder();
            for (String f : CatalogIndex.FILES) {
                byte[] before = repo.files().getOrDefault(f, new byte[0]);
                byte[] after = l.files().get(f);
                if (!Arrays.equals(before, after)) {
                    String path = TemplateStore.DIR + "/" + id + "/" + f;
                    out.append("--- a/").append(path).append('\n').append("+++ b/").append(path).append('\n');
                    out.append(TextDiff.unified(before, after));
                }
            }
            CatalogIndex.Pin pin = repo.pin();
            return new Diff(s.name(), id, pin == null ? null : pin.version(), l.entry().version(),
                    l.entry().status(), git.head(), u.commit(), l.entry().sha256(),
                    pin != null && !pin.catalog().equals(s.name()) ? pin.catalog() : null, out.toString(),
                    CatalogPolicy.hooks(l.template()));
        });
    }

    /**
     * Kopira predložak iz kataloga u repo klastera ({@code templates/<id>/} i {@code .source.yml}) commitom
     * {@code katalog <ime>@<ref>: <id> <verzija>} uz audit. Isti poziv primjenjuje nadogradnju.
     *
     * @param allowDraft            izričito „koristi nacrt“ za predložak sa statusom draft
     * @param expectedHead          potvrda: HEAD repoa iz {@link #diff}; inače 409
     * @param expectedCatalogCommit potvrda: commit kataloga iz {@link #diff}; inače 409 CATALOG_CHANGED
     * @param replaceCatalog        izričito zamjenjuje predložak vendoran iz drugog kataloga
     * @throws ValidationException      CATALOG_DRAFT, CATALOG_ENTRY_INVALID, CATALOG_NOT_FETCHED,
     *                                  CATALOG_LOCAL_TEMPLATE, CATALOG_OTHER_SOURCE
     * @throws ConflictException        kad se HEAD pomaknuo od {@code expectedHead}
     * @throws CatalogConflictException CATALOG_CHANGED kad je katalog dohvaćen ponovno nakon pregleda
     */
    public String vendor(String catalog, String id, boolean allowDraft, String expectedHead,
            String expectedCatalogCommit, boolean replaceCatalog, String author) {
        CatalogSource s = validSource(catalog);
        Usable u = usable(s, id);
        Loaded l = u.loaded();
        CatalogIndex.Entry e = l.entry();
        if (e.draft() && !allowDraft) {
            throw violation("CATALOG_DRAFT", "Predložak " + id + " je u pripremi (draft): instalira se samo uz izričito"
                    + " „koristi nacrt“");
        }
        if (!Objects.equals(u.commit(), expectedCatalogCommit)) {
            throw new CatalogConflictException("CATALOG_CHANGED", "Katalog " + s.name() + " je u međuvremenu dohvaćen"
                    + " ponovno (sada commit " + u.commit() + "): pogledaj diff ponovno");
        }
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            String head = git.head();
            if (!Objects.equals(head, expectedHead)) {
                throw new ConflictException(head);
            }
            RepoTemplate repo = repoTemplate(id);
            if (repo.exists() && repo.pin() == null) {
                throw violation("CATALOG_LOCAL_TEMPLATE", "U repou je vlastiti predložak " + TemplateStore.DIR + "/"
                        + id + "/ koji nije iz kataloga; ne prepisuje se");
            }
            if (repo.pin() != null && !repo.pin().catalog().equals(s.name()) && !replaceCatalog) {
                throw violation("CATALOG_OTHER_SOURCE", "Predložak " + id + " je instaliran iz kataloga "
                        + repo.pin().catalog() + "; zamjena drugim katalogom traži izričitu potvrdu");
            }
            String dir = TemplateStore.DIR + "/" + id + "/";
            Map<String, String> sha = new LinkedHashMap<>();
            Map<String, byte[]> writes = new LinkedHashMap<>();
            for (String f : CatalogIndex.FILES) {
                writes.put(dir + f, l.files().get(f));
                sha.put(f, sha256(l.files().get(f)));
            }
            CatalogIndex.Pin pin = new CatalogIndex.Pin(s.name(), s.url(), s.ref(), u.commit(), e.version(),
                    e.status(), sha);
            writes.put(dir + CatalogIndex.Pin.FILE, pin.write());
            String commit = CommitPush.run(git, head, writes, Set.of(),
                    "katalog " + s.name() + "@" + s.ref() + ": " + id + " " + e.version(), author);
            audit.record(author, AUDIT_VENDOR, id + " " + e.version() + " (" + s.name() + "@" + s.ref() + ")");
            return commit;
        });
    }

    /** Ispravan unos i commit kataloga iz kojeg je pročitan (isto čitanje lokalne kopije). */
    private record Usable(String commit, Loaded loaded) {}

    private Usable usable(CatalogSource s, String id) {
        Snapshot snap = snapshot(s, cluster());
        if (snap == null || snap.error() != null) {
            throw violation("CATALOG_NOT_FETCHED", "Katalog " + s.name() + " nije dohvaćen za " + s.ref()
                    + ": osvježi ga");
        }
        Loaded l = snap.entries().stream().filter(x -> x.entry().id().equals(id)).findFirst()
                .orElseThrow(() -> new NotFoundException("Nema predloška " + id + " u katalogu " + s.name()));
        if (l.error() != null) {
            throw violation("CATALOG_ENTRY_INVALID", "Predložak " + id + " iz kataloga nije ispravan: " + l.error());
        }
        return new Usable(snap.commit(), l);
    }

    // --- pomoćno ---

    private ClusterConfig cluster() {
        return RepoLock.run(() -> RepoYaml.read(git.read(RepoPaths.clusterYml())
                .orElseThrow(() -> new IllegalStateException("U repou nedostaje cluster.yml")), ClusterConfig.class));
    }

    /** @throws ValidationException kad je ime u cluster.yml dvaput */
    private CatalogSource source(String name) {
        List<CatalogSource> found = cluster().catalogs().stream().filter(c -> Objects.equals(c.name(), name))
                .toList();
        if (found.isEmpty()) {
            throw new NotFoundException("Nema kataloga " + name);
        }
        if (found.size() > 1) {
            throw CatalogSource.invalid("Ime kataloga " + name + " je u cluster.yml dvaput");
        }
        return found.getFirst();
    }

    private CatalogSource validSource(String name) {
        return CatalogSource.validate(source(name), allowFileUrlsForTests);
    }

    private static Repository open(Path dir) throws IOException {
        return new FileRepositoryBuilder().setGitDir(dir.toFile()).setBare().setMustExist(true).build();
    }

    static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long dirSize(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0; // datoteka je nestala tijekom obilaska (npr. JGit preimenuje paket)
                }
            }).sum();
        }
    }

    /** Veličina bez iznimke (za {@link FetchGuard}, koji se zove tijekom prijenosa). */
    static long dirSizeQuiet(Path dir) {
        try {
            return dirSize(dir);
        } catch (IOException | UncheckedIOException e) {
            return 0;
        }
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String message(ValidationException e) {
        return String.join("; ", e.violations().stream().map(Violation::message).toList());
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
