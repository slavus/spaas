package net.slavus.spaas.repo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;

/**
 * Provjera i priprema novog git remotea (Postavke → Klaster → Git) bez diranja radne kopije i bez RepoLocka: dohvat
 * ide u privremeni bare repo (ograničen vremenom i veličinom, briše se nakon provjere), radna kopija se samo čita.
 * SSH vjeruje samo zadanom host ključu (privremeni {@code known_hosts}, ništa se ne pamti) i spaja se na adresu koju
 * je odobrio {@code ProbeGuard} ({@code connectHost}). Identitet je ključ kontrolera ({@code <keys-dir>/id_ed25519}).
 */
public final class GitRemoteCheck {

    private static final String MAIN = Constants.R_HEADS + "main";
    /** Najdulje čekanje mreže po operaciji (s). */
    private static final int TIMEOUT_S = 30;
    /** Ukupno trajanje dohvata za provjeru (ms) i najveća veličina privremenog repoa (bajtovi). */
    static final long FETCH_MAX_MS = 60_000;
    static final long FETCH_MAX_BYTES = 64L * 1024 * 1024;
    /** {@link #FETCH_MAX_BYTES}; u testu manje. */
    static long fetchMaxBytes = FETCH_MAX_BYTES;

    /**
     * {@code reachable}: dohvat je uspio; {@code empty}: remote nema nijednu granu; {@code containsHead}: grana
     * {@code main} remotea sadrži trenutni HEAD; {@code behind}: {@code main} remotea je predak trenutnog HEAD-a (push je
     * fast-forward); {@code authFailed}: poslužitelj je odbio ključ kontrolera; {@code error}: razlog neuspjeha.
     */
    public record Result(boolean reachable, boolean empty, boolean containsHead, boolean behind, boolean authFailed,
            String error) {}

    private GitRemoteCheck() {}

    /**
     * Adresa koju podržavamo: SSH ({@code ssh://}, {@code git@host:put}); lokalni {@code file://} samo uz
     * {@code allowFile} (razvoj i testovi, nikad u produkciji).
     */
    public static URIish parse(String url, boolean allowFile) {
        if (url == null || url.isBlank() || url.strip().contains("\n") || url.strip().contains(" ")) {
            throw new IllegalArgumentException("Adresa remotea je prazna ili ima razmake");
        }
        URIish u;
        try {
            u = new URIish(url.strip());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Neispravna adresa remotea: " + e.getMessage());
        }
        if (isSsh(u)) {
            if (u.getPass() != null) throw new IllegalArgumentException("Adresa remotea ne smije sadržavati lozinku");
            return u;
        }
        if (allowFile && "file".equals(u.getScheme())) return u;
        throw new IllegalArgumentException("Podržan je samo SSH remote (ssh://… ili git@host:put); prijava je deploy "
                + "ključem kontrolera");
    }

    public static boolean isSsh(URIish u) {
        String s = u.getScheme();
        return s == null ? u.getHost() != null : List.of("ssh", "git+ssh", "ssh+git").contains(s);
    }

    public static int port(URIish u) {
        return u.getPort() > 0 ? u.getPort() : 22;
    }

    /**
     * Stanje novog remotea prema {@code head} radne kopije {@code workDir} (koja se samo čita). {@code hostKey}: redak
     * {@code <vrsta> <base64>} za SSH; {@code connectHost}: adresa na koju se spaja (null: host iz adrese).
     */
    public static Result inspect(Path workDir, String url, String connectHost, Path sshKey, String hostKey,
            String head, boolean allowFile) {
        URIish u = parse(url, allowFile);
        Path tmpHosts = null;
        Path tmpRepo = null;
        AtomicBoolean overLimit = new AtomicBoolean();
        try {
            tmpHosts = isSsh(u) ? knownHosts(u, connectHost, hostKey) : null;
            String target = effectiveUrl(u, connectHost);
            try (SshdSessionFactory f = tmpHosts == null ? null : JGitStore.sshFactory(sshKey, tmpHosts)) {
                Collection<Ref> refs = transport(Git.lsRemoteRepository().setRemote(target).setHeads(true)
                        .setTimeout(TIMEOUT_S), f).call();
                if (refs.isEmpty()) return new Result(true, true, false, false, false, null);
                if (refs.stream().noneMatch(r -> r.getName().equals(MAIN))) {
                    return new Result(true, false, false, false, false, null);
                }
                tmpRepo = Files.createTempDirectory("spaas-remote-check");
                Git.init().setBare(true).setInitialBranch("main").setDirectory(tmpRepo.toFile()).call().close();
                alternates(tmpRepo, workDir);
                try (Git tmp = Git.open(tmpRepo.toFile())) {
                    transport(tmp.fetch().setRemote(target).setTimeout(TIMEOUT_S)
                            .setProgressMonitor(new Limit(tmpRepo, overLimit))
                            .setRefSpecs(new RefSpec("+" + MAIN + ":" + MAIN)), f).call();
                    // i brz dohvat (bez provjere u tijeku) ne smije ostaviti više od ograničenja
                    if (size(tmpRepo) > fetchMaxBytes) {
                        overLimit.set(true);
                        throw new IllegalStateException("prevelik dohvat");
                    }
                    ObjectId remoteMain = tmp.getRepository().resolve(MAIN);
                    boolean contains = isAncestor(tmp.getRepository(), head, remoteMain);
                    boolean behind = false;
                    if (!contains && remoteMain != null && head != null) {
                        try (Git local = Git.open(workDir.toFile())) {
                            behind = isAncestor(local.getRepository(), remoteMain.name(), local.getRepository()
                                    .resolve(head));
                        }
                    }
                    return new Result(true, false, contains, behind, false, null);
                }
            }
        } catch (GitAPIException | IOException | RuntimeException e) {
            if (overLimit.get()) {
                return new Result(false, false, false, false, false, "Dohvat remotea za provjeru prelazi "
                        + FETCH_MAX_MS / 1000 + " s ili " + fetchMaxBytes / (1024 * 1024) + " MiB");
            }
            return failure(e);
        } finally {
            deleteQuietly(tmpHosts);
            deleteTree(tmpRepo);
        }
    }

    /**
     * Objekti radne kopije kao alternates privremenog repoa (samo čitanje): dohvat šalje njezine commitove kao „have“,
     * pa kopija trenutnog repoa ne prenosi povijest ponovno, a novi objekti idu samo u privremeni repo.
     */
    private static void alternates(Path tmpRepo, Path workDir) throws IOException {
        Path objects = workDir.resolve(".git").resolve("objects").toAbsolutePath();
        if (!Files.isDirectory(objects)) return;
        Path info = tmpRepo.resolve("objects").resolve("info");
        Files.createDirectories(info);
        Files.writeString(info.resolve("alternates"), objects + "\n", StandardCharsets.UTF_8);
    }

    /** Je li commit {@code ancestor} (ime ili hash) u povijesti {@code tip} unutar {@code repo}; false kad ga nema. */
    private static boolean isAncestor(Repository repo, String ancestor, ObjectId tip) throws IOException {
        if (ancestor == null || tip == null) return false;
        ObjectId a;
        try {
            a = ObjectId.fromString(ancestor);
        } catch (IllegalArgumentException e) {
            a = repo.resolve(ancestor);
        }
        if (a == null || !repo.getObjectDatabase().has(a)) return false;
        try (RevWalk w = new RevWalk(repo)) {
            return w.isMergedInto(w.parseCommit(a), w.parseCommit(tip));
        }
    }

    /** Gura trenutni {@code head} kao {@code main} na remote (prazan, ili fast-forward kad remote zaostaje). */
    public static void pushHead(Path workDir, String url, String connectHost, Path sshKey, String hostKey,
            String head, boolean allowFile) {
        URIish u = parse(url, allowFile);
        Path tmp = null;
        try (Git git = Git.open(workDir.toFile())) {
            tmp = isSsh(u) ? knownHosts(u, connectHost, hostKey) : null;
            try (SshdSessionFactory f = tmp == null ? null : JGitStore.sshFactory(sshKey, tmp)) {
                Iterable<PushResult> results = transport(git.push().setRemote(effectiveUrl(u, connectHost))
                        .setTimeout(TIMEOUT_S).setRefSpecs(new RefSpec(head + ":" + MAIN)), f).call();
                for (PushResult r : results) {
                    for (RemoteRefUpdate up : r.getRemoteUpdates()) {
                        if (up.getStatus() != RemoteRefUpdate.Status.OK
                                && up.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE) {
                            throw new IllegalStateException("Push na novi remote odbijen: " + up.getStatus()
                                    + (up.getMessage() == null ? "" : " (" + up.getMessage() + ")"));
                        }
                    }
                }
            }
        } catch (GitAPIException e) {
            throw new IllegalStateException("Push na novi remote nije uspio: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deleteQuietly(tmp);
        }
    }

    /** Adresa sa zamijenjenim hostom ({@code connectHost}, npr. razriješena javna adresa); inače ista. */
    static String effectiveUrl(URIish u, String connectHost) {
        if (!isSsh(u) || connectHost == null || connectHost.equalsIgnoreCase(u.getHost())) return u.toString();
        return u.setHost(connectHost.contains(":") ? "[" + connectHost + "]" : connectHost).toString();
    }

    private static Result failure(Exception e) {
        String msg = rootMessage(e);
        String lower = msg.toLowerCase(Locale.ROOT);
        boolean auth = lower.contains("auth") || lower.contains("permission denied") || lower.contains("not authorized");
        return new Result(false, false, false, false, auth, msg);
    }

    private static String rootMessage(Throwable e) {
        StringBuilder sb = new StringBuilder(String.valueOf(e.getMessage()));
        Throwable t = e.getCause();
        while (t != null && t != t.getCause()) {
            if (t.getMessage() != null && !sb.toString().contains(t.getMessage())) sb.append(": ").append(t.getMessage());
            t = t.getCause();
        }
        return sb.toString();
    }

    private static <C extends TransportCommand<C, ?>> C transport(C cmd, SshdSessionFactory f) {
        if (f != null) {
            cmd.setTransportConfigCallback(t -> {
                if (t instanceof SshTransport ssh) ssh.setSshSessionFactory(f);
            });
        }
        return cmd;
    }

    /** Privremeni {@code known_hosts} s jednim (potvrđenim ili upravo viđenim) ključem, za adresu spajanja. */
    private static Path knownHosts(URIish u, String connectHost, String hostKey) throws IOException {
        if (hostKey == null || hostKey.isBlank()) {
            throw new IllegalArgumentException("Za SSH remote potreban je host ključ");
        }
        Path tmp = Files.createTempFile("spaas-remote-check", ".known_hosts");
        String host = connectHost == null ? u.getHost() : connectHost;
        String pattern = org.apache.sshd.client.config.hosts.KnownHostHashValue.createHostPattern(host, port(u));
        Files.writeString(tmp, pattern + " " + hostKey.strip() + "\n", StandardCharsets.UTF_8);
        return tmp;
    }

    /** Prekida dohvat nakon {@link #FETCH_MAX_MS} ili kad privremeni repo prijeđe {@link #FETCH_MAX_BYTES}. */
    private static final class Limit implements ProgressMonitor {
        private final Path dir;
        private final AtomicBoolean over;
        private final long deadline = System.currentTimeMillis() + FETCH_MAX_MS;
        private long nextSizeCheck;

        Limit(Path dir, AtomicBoolean over) {
            this.dir = dir;
            this.over = over;
        }

        @Override
        public boolean isCancelled() {
            long now = System.currentTimeMillis();
            if (now > deadline) over.set(true);
            if (!over.get() && now >= nextSizeCheck) {
                nextSizeCheck = now + 500;
                if (size(dir) > fetchMaxBytes) over.set(true);
            }
            return over.get();
        }

        @Override public void start(int totalTasks) {}
        @Override public void beginTask(String title, int totalWork) {}
        @Override public void update(int completed) {}
        @Override public void endTask() {}
        @Override public void showDuration(boolean enabled) {}
    }

    private static long size(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        } catch (IOException | UncheckedIOException e) {
            return 0;
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | UncheckedIOException e) {
            // privremeni repo bez tajni
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            // privremena datoteka bez tajni
        }
    }
}
