package net.slavus.spaas.repo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;

/**
 * Provjera i priprema novog git remotea (Postavke → Klaster → Git) bez diranja trenutnog: dohvat ide u privremenu
 * referencu radne kopije, a SSH vjeruje samo zadanom host ključu (privremeni {@code known_hosts}, ništa se ne pamti).
 * Identitet je ključ kontrolera ({@code <keys-dir>/id_ed25519}), kao za {@link JGitStore}.
 */
public final class GitRemoteCheck {

    /** Privremena referenca dohvaćene grane {@code main} novog remotea; briše se nakon provjere. */
    static final String PROBE_REF = "refs/spaas/remote-check/main";
    private static final String MAIN = Constants.R_HEADS + "main";
    /** Najdulje čekanje mreže po operaciji (s), da provjera ne drži RepoLock predugo. */
    private static final int TIMEOUT_S = 30;

    /**
     * {@code reachable}: dohvat je uspio; {@code empty}: remote nema nijednu granu; {@code containsHead}: grana
     * {@code main} remotea sadrži trenutni HEAD; {@code authFailed}: poslužitelj je odbio ključ kontrolera;
     * {@code error}: razlog kad dohvat nije uspio.
     */
    public record Result(boolean reachable, boolean empty, boolean containsHead, boolean authFailed, String error) {}

    private GitRemoteCheck() {}

    /** Adresa koju podržavamo: SSH ({@code ssh://}, {@code git@host:put}) ili lokalni {@code file://} (razvoj). */
    public static URIish parse(String url) {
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
        if ("file".equals(u.getScheme())) return u;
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
     * Dohvaća {@code main} novog remotea u {@link #PROBE_REF} radne kopije {@code workDir} i provjerava sadrži li
     * {@code head}. {@code hostKey}: redak {@code <vrsta> <base64>} za SSH (null za {@code file://}).
     */
    public static Result inspect(Path workDir, String url, Path sshKey, String hostKey, String head) {
        URIish u = parse(url);
        Path tmp = null;
        try (Git git = Git.open(workDir.toFile())) {
            tmp = isSsh(u) ? knownHosts(u, hostKey) : null;
            try (SshdSessionFactory f = tmp == null ? null : JGitStore.sshFactory(sshKey, tmp)) {
                Collection<Ref> refs = transport(Git.lsRemoteRepository().setRemote(url).setHeads(true).setTimeout(TIMEOUT_S), f).call();
                if (refs.isEmpty()) return new Result(true, true, false, false, null);
                if (refs.stream().noneMatch(r -> r.getName().equals(MAIN))) {
                    return new Result(true, false, false, false, null);
                }
                transport(git.fetch().setRemote(url).setTimeout(TIMEOUT_S).setRefSpecs(new RefSpec("+" + MAIN + ":" + PROBE_REF)), f)
                        .call();
                var repo = git.getRepository();
                ObjectId remote = repo.resolve(PROBE_REF);
                ObjectId local = head == null ? null : repo.resolve(head);
                boolean contains = false;
                if (remote != null && local != null) {
                    try (RevWalk w = new RevWalk(repo)) {
                        contains = w.isMergedInto(w.parseCommit(local), w.parseCommit(remote));
                    }
                }
                deleteRef(repo);
                return new Result(true, false, contains, false, null);
            }
        } catch (GitAPIException | RuntimeException e) {
            return failure(e);
        } catch (IOException e) {
            return failure(e);
        } finally {
            deleteQuietly(tmp);
        }
    }

    /** Gura trenutni {@code head} kao {@code main} na (prazan) remote. */
    public static void pushHead(Path workDir, String url, Path sshKey, String hostKey, String head) {
        URIish u = parse(url);
        Path tmp = null;
        try (Git git = Git.open(workDir.toFile())) {
            tmp = isSsh(u) ? knownHosts(u, hostKey) : null;
            try (SshdSessionFactory f = tmp == null ? null : JGitStore.sshFactory(sshKey, tmp)) {
                Iterable<PushResult> results = transport(git.push().setRemote(url).setTimeout(TIMEOUT_S)
                        .setRefSpecs(new RefSpec(head + ":" + MAIN)), f).call();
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

    private static Result failure(Exception e) {
        String msg = rootMessage(e);
        String lower = msg.toLowerCase(Locale.ROOT);
        boolean auth = lower.contains("auth") || lower.contains("permission denied") || lower.contains("not authorized");
        return new Result(false, false, false, auth, msg);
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

    /** Privremeni {@code known_hosts} s jednim (potvrđenim ili upravo viđenim) ključem. */
    private static Path knownHosts(URIish u, String hostKey) throws IOException {
        if (hostKey == null || hostKey.isBlank()) {
            throw new IllegalArgumentException("Za SSH remote potreban je host ključ");
        }
        Path tmp = Files.createTempFile("spaas-remote-check", ".known_hosts");
        String pattern = org.apache.sshd.client.config.hosts.KnownHostHashValue.createHostPattern(u.getHost(), port(u));
        Files.writeString(tmp, pattern + " " + hostKey.strip() + "\n", StandardCharsets.UTF_8);
        return tmp;
    }

    private static void deleteRef(org.eclipse.jgit.lib.Repository repo) throws IOException {
        RefUpdate d = repo.updateRef(PROBE_REF);
        d.setForceUpdate(true);
        d.delete();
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
