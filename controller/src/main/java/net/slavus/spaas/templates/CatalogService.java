package net.slavus.spaas.templates;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.diff.DiffAlgorithm;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.EditList;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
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

/**
 * Katalozi predložaka s interneta (izvori u {@code cluster.yml}, {@link CatalogSource}).
 *
 * <p>Dohvat: zaseban read-only bare klon po katalogu u {@code <state>/catalogs/<ime>}, plitko ({@code depth 1}) i
 * samo pinani ref ({@code refs/tags/<ref>} ili commit) u {@code refs/spaas/pinned}, bez vjerodajnica i samo preko
 * HTTPS-a. Dohvat ide u privremeni direktorij; tek kad prođe provjere (veličina, {@code index.yml}) zamjenjuje
 * prethodni, pa neuspjeh ostavlja zadnji ispravan katalog. Datoteke se čitaju izravno iz git objekata (nema radne
 * kopije, symlinkova ni submodula na disku).
 *
 * <p>Katalog sam ne daje predloške čarobnjaku: predložak se mora vendorati u repo klastera
 * ({@code templates/<id>/} + {@code .source.yml}) izričitim pozivom {@link #vendor}, commitom uz audit. Servis tako
 * nikad ne ovisi o dostupnosti kataloga, a git klastera ostaje izvor istine.
 */
@ApplicationScoped
public class CatalogService {

    static final String AUDIT_SOURCE = "katalog izvor promijenjen";
    static final String AUDIT_SOURCE_REMOVED = "katalog izvor uklonjen";
    static final String AUDIT_VENDOR = "predložak iz kataloga";
    static final String PINNED_REF = "refs/spaas/pinned";
    static final int MAX_SOURCES = 10;
    static final int TIMEOUT_SECONDS = 60;
    private static final String CFG = "spaas";

    /** Granice protiv zloupotrebe: veličina dohvaćenog repoa, pojedine datoteke predloška i broj unosa. */
    public record Limits(long maxRepoBytes, int maxFileBytes, int maxEntries) {
        public static final Limits DEFAULT = new Limits(16L * 1024 * 1024, 256 * 1024, 200);
    }

    /**
     * Unos kataloga za GUI. {@code installedVersion}/{@code installedFrom} iz {@code .source.yml} u repou;
     * {@code updateAvailable}: predložak je vendoran iz ovog kataloga, a datoteke u repou razlikuju se od kataloga;
     * {@code modified}: datoteke u repou izmijenjene su nakon vendoranja; {@code localTemplate}: u repou je istoimeni
     * predložak koji nije iz kataloga (ne prepisuje se); {@code error}: zašto se unos ne može koristiti.
     */
    public record EntryView(String id, String version, String status, String name, String description,
            boolean builtin, String installedVersion, String installedFrom, boolean updateAvailable, boolean modified,
            boolean localTemplate, String error) {}

    /** Izvor i stanje lokalne kopije; {@code commit} je null dok katalog nije uspješno dohvaćen za ovaj url/ref. */
    public record SourceView(String name, String url, String ref, String commit, String fetchedAt, String error,
            String warning, List<EntryView> entries) {}

    /** Diff predloška u repou prema katalogu; {@code head} se šalje natrag kao potvrda ({@code expectedHead}). */
    public record Diff(String catalog, String id, String installedVersion, String version, String status,
            String head, String diff) {}

    /** Učitan unos: datoteke iz kataloga i predložak, ili greška. */
    private record Loaded(CatalogIndex.Entry entry, Map<String, byte[]> files, Template template, String error) {}

    private record Snapshot(String commit, String fetchedAt, String warning, List<Loaded> entries, String error) {}

    private static final class FetchException extends Exception {
        FetchException(String message) {
            super(message);
        }
    }

    /** Nikad ne daje vjerodajnice (ni zadane JGit-ove): katalog je javan. */
    private static final CredentialsProvider NO_CREDENTIALS = new CredentialsProvider() {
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
    };

    private final GitStore git;
    private final Audit audit;
    private final Path root;
    private final Limits limits;
    private final boolean allowFileUrlsForTests;
    private final Map<String, String> refreshErrors = new ConcurrentHashMap<>();
    /** Zamjena i čitanje lokalnih kopija. */
    private final Object dirLock = new Object();
    /** Jedan dohvat odjednom (mrežni dio je izvan {@link #dirLock}, da čitanje ne čeka mrežu). */
    private final Object fetchLock = new Object();

    @Inject
    public CatalogService(GitStore git, Audit audit, @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, audit, Path.of(stateDir), Limits.DEFAULT, false);
    }

    /**
     * @param allowFileUrlsForTests testna kuka: dopušta {@code file:} izvore (lokalni git repo, bez mreže). Bean iz
     *                              CDI-ja je uvijek nema.
     */
    CatalogService(GitStore git, Audit audit, Path stateDir, Limits limits, boolean allowFileUrlsForTests) {
        this.git = git;
        this.audit = audit;
        this.root = stateDir.resolve("catalogs");
        this.limits = limits;
        this.allowFileUrlsForTests = allowFileUrlsForTests;
    }

    // --- izvori ---

    public List<SourceView> list() {
        ClusterConfig cluster = cluster();
        List<SourceView> out = new ArrayList<>();
        for (CatalogSource s : cluster.catalogs()) {
            out.add(view(s, cluster));
        }
        return out;
    }

    /** Dodaje ili mijenja izvor (po imenu); commit {@code cluster.yml} uz audit. @return hash commita */
    public String putSource(CatalogSource requested, String author) {
        CatalogSource s = CatalogSource.validate(requested, allowFileUrlsForTests);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterConfig cluster = cluster();
            List<CatalogSource> sources = new ArrayList<>();
            boolean replaced = false;
            for (CatalogSource c : cluster.catalogs()) {
                if (Objects.equals(c.name(), s.name())) {
                    sources.add(s);
                    replaced = true;
                } else {
                    if (c.url() != null && sameUrl(c.url(), s.url())) {
                        throw CatalogSource.invalid("Katalog s adresom " + s.url() + " već postoji: " + c.name());
                    }
                    sources.add(c);
                }
            }
            if (!replaced) {
                if (sources.size() >= MAX_SOURCES) {
                    throw CatalogSource.invalid("Najviše " + MAX_SOURCES + " kataloga");
                }
                sources.add(s);
            }
            String commit = writeSources(sources, "katalog: izvor " + s.name() + " (" + s.url() + "@" + s.ref() + ")",
                    author);
            audit.record(author, AUDIT_SOURCE, s.name() + " " + s.url() + "@" + s.ref());
            return commit;
        });
    }

    /** Uklanja izvor i njegovu lokalnu kopiju; vendorani predlošci ostaju u repou. @return hash commita */
    public String removeSource(String name, String author) {
        String commit = RepoLock.run(() -> {
            git.fetchAndFastForward();
            List<CatalogSource> sources = new ArrayList<>(cluster().catalogs());
            if (!sources.removeIf(c -> Objects.equals(c.name(), name))) {
                throw new NotFoundException("Nema kataloga " + name);
            }
            String c = writeSources(sources, "katalog: uklonjen izvor " + name, author);
            audit.record(author, AUDIT_SOURCE_REMOVED, name);
            return c;
        });
        refreshErrors.remove(name);
        if (net.slavus.spaas.repo.ServiceName.isValid(name)) {
            synchronized (dirLock) {
                deleteTree(root.resolve(name));
            }
        }
        return commit;
    }

    private String writeSources(List<CatalogSource> sources, String message, String author) {
        ObjectNode doc = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
        if (sources.isEmpty()) {
            doc.remove("catalogs");
        } else {
            doc.set("catalogs", RepoYaml.read(RepoYaml.write(sources), JsonNode.class));
        }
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

    /** Dohvaća sve izvore redom; neuspjeh jednog ne zaustavlja ostale. */
    public List<SourceView> refreshAll() {
        for (CatalogSource s : cluster().catalogs()) {
            refreshQuietly(s);
        }
        return list();
    }

    /** Dohvaća izvor (mreža); greška se ne baca nego prikazuje u {@link SourceView#error()}. */
    public SourceView refresh(String name) {
        CatalogSource s = source(name);
        refreshQuietly(s);
        return view(s, cluster());
    }

    private void refreshQuietly(CatalogSource raw) {
        try {
            CatalogSource s = CatalogSource.validate(raw, allowFileUrlsForTests);
            synchronized (fetchLock) {
                fetch(s);
            }
            refreshErrors.remove(s.name());
        } catch (ValidationException e) {
            refreshErrors.put(raw.name(), message(e));
        } catch (FetchException e) {
            refreshErrors.put(raw.name(), e.getMessage());
        } catch (GitAPIException | JGitInternalException | IOException | UncheckedIOException
                | IllegalArgumentException e) {
            refreshErrors.put(raw.name(), "Dohvat kataloga nije uspio: " + e.getMessage());
        }
    }

    private void fetch(CatalogSource s) throws FetchException, GitAPIException, IOException {
        Files.createDirectories(root);
        Path tmp = Files.createTempDirectory(root, ".fetch-" + s.name() + "-");
        try {
            String commit;
            String warning = null;
            try (Repository r = new FileRepositoryBuilder().setGitDir(tmp.toFile()).setBare().build();
                    Git g = Git.wrap(r)) {
                r.create(true);
                StoredConfig cfg = r.getConfig();
                // preusmjerenje bi moglo odvesti na drugi host ili s https na http
                cfg.setString("http", null, "followRedirects", "false");
                cfg.save();

                RefSpec spec;
                if (s.isCommit()) {
                    spec = new RefSpec(s.ref() + ":" + PINNED_REF);
                } else {
                    Collection<Ref> refs = transport(g.lsRemote().setRemote(s.url()).setHeads(true).setTags(true))
                            .call();
                    boolean tag = refs.stream().anyMatch(x -> x.getName().equals("refs/tags/" + s.ref()));
                    boolean branch = refs.stream().anyMatch(x -> x.getName().equals("refs/heads/" + s.ref()));
                    if (!tag && branch) {
                        throw new FetchException("Ref " + s.ref() + " je grana, a ne tag: katalog se pina na tag ili"
                                + " na commit, da se ne mijenja bez izmjene u cluster.yml");
                    }
                    if (!tag) {
                        throw new FetchException("Tag " + s.ref() + " ne postoji u katalogu " + s.url());
                    }
                    spec = new RefSpec("+refs/tags/" + s.ref() + ":" + PINNED_REF);
                }
                // bez setCheckFetchedObjects: JGit-ova provjera povezanosti ne poznaje plitku granicu i odbija svaki
                // plitki dohvat; datoteke se ionako čitaju kroz TreeWalk uz provjeru vrste, veličine i sha256
                transport(g.fetch().setRemote(s.url()).setRefSpecs(spec).setDepth(1).setTagOpt(TagOpt.NO_TAGS)
                        .setRemoveDeletedRefs(false)).call();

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
                ObjectId pinned = r.resolve(PINNED_REF + "^{commit}");
                if (pinned == null) {
                    throw new FetchException("Ref " + s.ref() + " ne pokazuje na commit");
                }
                commit = pinned.name();
                if (s.isCommit() && !commit.equals(s.ref())) {
                    throw new FetchException("Dohvaćen je commit " + commit + " umjesto " + s.ref());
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

                Optional<String> previous = previousCommit(s);
                if (previous.isPresent() && !previous.get().equals(commit)) {
                    warning = "Tag " + s.ref() + " se pomaknuo: prije " + previous.get().substring(0, 12)
                            + ", sada " + commit.substring(0, 12) + ". Provjeri izvor kataloga.";
                }
                cfg.setString(CFG, null, "url", s.url());
                cfg.setString(CFG, null, "ref", s.ref());
                cfg.setString(CFG, null, "commit", commit);
                cfg.setString(CFG, null, "fetchedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
                if (warning != null) {
                    cfg.setString(CFG, null, "warning", warning);
                }
                cfg.save();
            }
            synchronized (dirLock) {
                Path dir = root.resolve(s.name());
                deleteTree(dir);
                Files.move(tmp, dir, StandardCopyOption.ATOMIC_MOVE);
            }
        } finally {
            deleteTree(tmp);
        }
    }

    /** Commit prethodnog dohvata istog url-a i taga (za upozorenje da se tag pomaknuo). */
    private Optional<String> previousCommit(CatalogSource s) {
        if (s.isCommit()) {
            return Optional.empty();
        }
        synchronized (dirLock) {
            Path dir = root.resolve(s.name());
            if (!Files.isDirectory(dir)) {
                return Optional.empty();
            }
            try (Repository r = open(dir)) {
                StoredConfig c = r.getConfig();
                if (s.url().equals(c.getString(CFG, null, "url")) && s.ref().equals(c.getString(CFG, null, "ref"))) {
                    return Optional.ofNullable(c.getString(CFG, null, "commit"));
                }
            } catch (IOException e) {
                return Optional.empty();
            }
            return Optional.empty();
        }
    }

    /**
     * Bez vjerodajnica, s rokom; u produkciji samo HTTPS transport (i nakon JGit-ova tumačenja adrese, ne samo prema
     * provjeri u {@link CatalogSource}).
     */
    private <C extends TransportCommand<C, ?>> C transport(C cmd) {
        return cmd.setCredentialsProvider(NO_CREDENTIALS).setTimeout(TIMEOUT_SECONDS).setTransportConfigCallback(t -> {
            if (!allowFileUrlsForTests && !(t instanceof TransportHttp
                    && "https".equalsIgnoreCase(t.getURI().getScheme()))) {
                throw new IllegalArgumentException("Katalog se dohvaća samo preko https: " + t.getURI());
            }
            t.setCredentialsProvider(NO_CREDENTIALS);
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
                if (pinned == null) {
                    return null;
                }
                RevCommit commit = w.parseCommit(pinned);
                String fetchedAt = c.getString(CFG, null, "fetchedAt");
                String warning = c.getString(CFG, null, "warning");
                CatalogIndex index;
                try {
                    index = CatalogIndex.parse(readIndex(r, commit.getTree()), limits.maxEntries());
                } catch (IllegalArgumentException | FetchException e) {
                    return new Snapshot(commit.name(), fetchedAt, warning, List.of(), e.getMessage());
                }
                List<Loaded> entries = new ArrayList<>();
                long[] budget = {limits.maxRepoBytes()};
                for (CatalogIndex.Entry e : index.entries()) {
                    entries.add(load(r, commit.getTree(), e, cluster, budget));
                }
                return new Snapshot(commit.name(), fetchedAt, warning, entries, null);
            } catch (IOException e) {
                return new Snapshot(null, null, null, List.of(), "Lokalna kopija kataloga nije čitljiva: "
                        + e.getMessage());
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

    /** Ista provjera kao za ugrađene predloške: iscrtani compose kroz {@link ComposeValidator} i pinani imagei. */
    private static List<String> composeProblems(Template t, ClusterConfig cluster) {
        String base = cluster.baseDomain() == null ? "example.com" : cluster.baseDomain();
        List<String> out = new ArrayList<>();
        try {
            TemplateRenderer.Rendered rendered = TemplateRenderer.render(t, t.id(),
                    t.expose() == null ? null : t.id() + "." + base, base);
            ComposeFile compose = ComposeFile.parse(rendered.compose());
            String edge = cluster.edgeNode() == null ? "edge" : cluster.edgeNode();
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

    private SourceView view(CatalogSource raw, ClusterConfig cluster) {
        CatalogSource s;
        try {
            s = CatalogSource.validate(raw, allowFileUrlsForTests);
        } catch (ValidationException e) {
            return new SourceView(raw.name(), raw.url(), raw.ref(), null, null, message(e), null, List.of());
        }
        Snapshot snap = snapshot(s, cluster);
        String error = refreshErrors.get(s.name());
        if (snap == null) {
            return new SourceView(s.name(), s.url(), s.ref(), null, null, error, null, List.of());
        }
        List<EntryView> entries = new ArrayList<>();
        Map<String, RepoTemplate> repo = repoTemplates(snap.entries().stream().map(l -> l.entry().id()).toList());
        for (Loaded l : snap.entries()) {
            entries.add(entryView(s, l, repo.get(l.entry().id())));
        }
        return new SourceView(s.name(), s.url(), s.ref(), snap.commit(), snap.fetchedAt(),
                error != null ? error : snap.error(), snap.warning(), entries);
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
                if (net.slavus.spaas.repo.ServiceName.isValid(id)) {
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

    private static EntryView entryView(CatalogSource s, Loaded l, RepoTemplate repo) {
        CatalogIndex.Entry e = l.entry();
        String installedVersion = null;
        String installedFrom = null;
        boolean update = false;
        boolean modified = false;
        boolean local = false;
        if (repo != null && repo.exists()) {
            if (repo.pin() == null) {
                local = true;
            } else {
                installedVersion = repo.pin().version();
                installedFrom = repo.pin().catalog();
                for (String f : CatalogIndex.FILES) {
                    byte[] b = repo.files().get(f);
                    if (b == null || !sha256(b).equals(repo.pin().sha256().get(f))) {
                        modified = true;
                    }
                }
                if (l.error() == null && s.name().equals(installedFrom)) {
                    for (String f : CatalogIndex.FILES) {
                        if (!Arrays.equals(repo.files().get(f), l.files().get(f))) {
                            update = true;
                        }
                    }
                }
            }
        }
        Template t = l.template();
        return new EntryView(e.id(), e.version(), e.status(), t == null ? null : t.name(),
                t == null ? null : t.description(), TemplateStore.BUILTIN.contains(e.id()), installedVersion,
                installedFrom, update, modified, local, l.error());
    }

    // --- vendoranje ---

    /** Diff datoteka predloška u repou prema katalogu (prazno ako predložak u repou ne postoji). */
    public Diff diff(String catalog, String id) {
        CatalogSource s = validSource(catalog);
        Loaded l = usable(s, id).loaded();
        return RepoLock.run(() -> {
            RepoTemplate repo = repoTemplate(id);
            StringBuilder out = new StringBuilder();
            for (String f : CatalogIndex.FILES) {
                byte[] before = repo.files().getOrDefault(f, new byte[0]);
                byte[] after = l.files().get(f);
                if (!Arrays.equals(before, after)) {
                    String path = TemplateStore.DIR + "/" + id + "/" + f;
                    out.append("--- a/").append(path).append('\n').append("+++ b/").append(path).append('\n');
                    out.append(unifiedDiff(before, after));
                }
            }
            return new Diff(s.name(), id, repo.pin() == null ? null : repo.pin().version(), l.entry().version(),
                    l.entry().status(), git.head(), out.toString());
        });
    }

    /**
     * Kopira predložak iz kataloga u repo klastera ({@code templates/<id>/} i {@code .source.yml}) commitom
     * {@code katalog <ime>@<ref>: <id> <verzija>} uz audit. Isti poziv primjenjuje nadogradnju.
     *
     * @param allowDraft   izričito „koristi nacrt“ za predložak sa statusom draft
     * @param expectedHead potvrda: HEAD repoa koji je korisnik vidio (npr. iz {@link #diff}); inače 409
     * @throws ValidationException CATALOG_DRAFT, CATALOG_ENTRY_INVALID, CATALOG_NOT_FETCHED, CATALOG_LOCAL_TEMPLATE
     * @throws ConflictException  kad se HEAD pomaknuo od {@code expectedHead}
     */
    public String vendor(String catalog, String id, boolean allowDraft, String expectedHead, String author) {
        CatalogSource s = validSource(catalog);
        Usable u = usable(s, id);
        Loaded l = u.loaded();
        CatalogIndex.Entry e = l.entry();
        if (e.draft() && !allowDraft) {
            throw violation("CATALOG_DRAFT", "Predložak " + id + " je u pripremi (draft): instalira se samo uz izričito"
                    + " „koristi nacrt“");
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

    private CatalogSource source(String name) {
        return cluster().catalogs().stream().filter(c -> Objects.equals(c.name(), name)).findFirst()
                .orElseThrow(() -> new NotFoundException("Nema kataloga " + name));
    }

    private CatalogSource validSource(String name) {
        return CatalogSource.validate(source(name), allowFileUrlsForTests);
    }

    private static Repository open(Path dir) throws IOException {
        return new FileRepositoryBuilder().setGitDir(dir.toFile()).setBare().setMustExist(true).build();
    }

    private static String unifiedDiff(byte[] before, byte[] after) {
        RawText a = new RawText(before);
        RawText b = new RawText(after);
        EditList edits = DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM)
                .diff(RawTextComparator.DEFAULT, a, b);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DiffFormatter f = new DiffFormatter(out)) {
            f.format(edits, a, b);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toString(StandardCharsets.UTF_8);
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
                    throw new UncheckedIOException(e);
                }
            }).sum();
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
