package net.slavus.spaas.provision;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.slavus.spaas.adopt.AuthorizedKeysBlock;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * SSH ključevi klastera: javni ključevi u {@code cluster/ssh-keys/<ime>.pub}, koji uz ključ kontrolera
 * ({@value #CONTROL}, iz {@code spaas.keys-dir}, nije u repou i ne može se ukloniti) čine blok spaas u
 * {@code /root/.ssh/authorized_keys} svakog noda.
 *
 * <p>Promjena (dodavanje, zamjena, uklanjanje) je jedan commit: datoteka ključa i iznova iscrtane skripte
 * {@code bootstrap/<n>.sh} svih nodeova koji skriptu imaju u gitu. Zatim posao na svakom nodeu zamjenjuje blok spaas
 * ({@link AuthorizedKeysBlock}): tuđe linije se nikad ne brišu, retci koje je netko stavio u blok premještaju se ispred
 * njega, a briše se samo uklonjeni ili zamijenjeni ključ. Node bez bloka spaas (preuzeti server kojemu korak keys nije
 * napravljen ili je preskočen) se ne dira. Nakon upisa kontroler otvara novu SSH sesiju; ako ne uspije, datoteka se
 * vraća kroz postojeću. Node na kojem radi druga operacija ({@link NodeOps}) se preskače (korak posla ne uspije, a
 * ključevi se na njega upisuju sljedećom promjenom ili korakom keys skripte).
 */
@ApplicationScoped
public class ClusterKeys {

    public static final String DIR = "cluster/ssh-keys";
    /** Ključ kontrolera; nije u repou, uvijek je prvi u bloku i ne može se ukloniti. */
    public static final String CONTROL = "spaas-control";
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern BASE64 = Pattern.compile("^[A-Za-z0-9+/]+={0,2}$");
    private static final int MIN_RSA_BITS = 3072;
    private static final Logger LOG = Logger.getLogger(ClusterKeys.class);

    /** Ključ za GUI: ime, cijeli redak, tip, veličina (RSA i ECDSA) i je li to ključ kontrolera. */
    public record Key(String name, String key, String type, Integer bits, boolean control) {}

    /** Rezultat promjene: commit i posao koji ključeve upisuje na nodeove. */
    public record Change(String commit, String jobId) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final NodeOps ops;
    private final Supplier<String> controlKey;

    @Inject
    public ClusterKeys(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, NodeOps ops,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, audit, ops,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " " + CONTROL);
    }

    public ClusterKeys(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, NodeOps ops,
            Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.ops = ops;
        this.controlKey = controlKey;
    }

    /**
     * Retci bloka spaas: ključ kontrolera pa ispravni ključevi iz {@value #DIR} po imenu. Neispravan ključ u repou
     * (npr. dodan mimo API-ja) se preskače uz upozorenje u logu.
     */
    public static List<String> authorizedKeys(GitStore git, String controlKey) {
        List<String> keys = new ArrayList<>();
        keys.add(controlKey);
        RepoLock.run(() -> {
            for (String f : git.list(DIR).stream().sorted().toList()) {
                if (!f.endsWith(".pub")) continue;
                Optional<byte[]> b = git.read(DIR + "/" + f);
                if (b.isEmpty()) continue;
                String k = new String(b.get(), StandardCharsets.UTF_8).strip();
                try {
                    parse(k);
                    if (!keys.contains(k)) keys.add(k);
                } catch (IllegalArgumentException e) {
                    LOG.warnf("Neispravan javni ključ u %s/%s (%s); preskače se", DIR, f, e.getMessage());
                }
            }
        });
        return keys;
    }

    // ---- čitanje ----

    public List<Key> list() {
        List<Key> out = new ArrayList<>();
        out.add(key(CONTROL, controlKey.get(), true));
        RepoLock.run(() -> {
            for (String f : git.list(DIR).stream().sorted().toList()) {
                if (!f.endsWith(".pub")) continue;
                String name = f.substring(0, f.length() - 4);
                git.read(DIR + "/" + f).ifPresent(b -> out.add(key(name, new String(b, StandardCharsets.UTF_8).strip(),
                        false)));
            }
        });
        return out;
    }

    public Key get(String name) {
        return list().stream().filter(k -> k.name().equals(name)).findFirst()
                .orElseThrow(() -> new NotFoundException("Nema ključa klastera " + name));
    }

    private static Key key(String name, String line, boolean control) {
        try {
            Parsed p = parse(line);
            return new Key(name, line, p.type, p.bits, control);
        } catch (IllegalArgumentException e) {
            return new Key(name, line, null, null, control);
        }
    }

    // ---- promjene ----

    /** Dodaje ili zamjenjuje ključ {@code name}; komentar ključa postaje ime. */
    public Change put(String name, String key, String user) {
        requireName(name);
        Parsed p = parse(key == null ? "" : key.strip());
        String line = p.type + " " + p.blob + " " + name;
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            Optional<String> old = git.read(path(name)).map(b -> new String(b, StandardCharsets.UTF_8).strip());
            if (old.isPresent() && old.get().equals(line)) {
                return new Change(git.head(), null);
            }
            Change c = commitAndDeploy(Map.of(path(name), (line + "\n").getBytes(StandardCharsets.UTF_8)), Set.of(),
                    old.map(List::of).orElse(List.of()), "ključevi klastera: " + (old.isPresent() ? "zamijenjen "
                            : "dodan ") + name, user);
            audit.record(user, old.isPresent() ? "ključ klastera zamijenjen" : "ključ klastera dodan", name);
            return c;
        });
    }

    /** Uklanja ključ {@code name}; ključ {@value #CONTROL} se ne može ukloniti. */
    public Change remove(String name, String user) {
        if (CONTROL.equals(name)) {
            throw new IllegalArgumentException("Ključ " + CONTROL + " se ne može ukloniti: kontroler se njime spaja na "
                    + "nodeove");
        }
        requireName(name);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            String old = git.read(path(name)).map(b -> new String(b, StandardCharsets.UTF_8).strip())
                    .orElseThrow(() -> new NotFoundException("Nema ključa klastera " + name));
            Change c = commitAndDeploy(Map.of(), Set.of(path(name)), List.of(old), "ključevi klastera: uklonjen " + name,
                    user);
            audit.record(user, "ključ klastera uklonjen", name);
            return c;
        });
    }

    /** Commit ključa i skripti (zovi unutar RepoLocka), zatim posao upisa na nodeove. */
    private Change commitAndDeploy(Map<String, byte[]> keyWrites, Set<String> deletes, List<String> dropped,
            String message, String user) {
        ClusterState state = ClusterState.load(git);
        List<String> keys = keysAfter(keyWrites, deletes);
        Map<String, byte[]> writes = new LinkedHashMap<>(keyWrites);
        writes.putAll(ProfileService.scripts(git, state, state.nodes().keySet(), keys));
        String commit = CommitPush.run(git, git.head(), writes, deletes, message, user);
        List<String> nodes = List.copyOf(state.nodes().keySet());
        String jobId = jobs.start("Ključevi klastera na nodeovima", user, job -> deploy(job, nodes, keys, dropped));
        return new Change(commit, jobId);
    }

    /** Ključevi bloka kakvi će biti nakon commita ({@code writes} i {@code deletes} u {@value #DIR}). */
    private List<String> keysAfter(Map<String, byte[]> writes, Set<String> deletes) {
        TreeMap<String, String> byFile = new TreeMap<>();
        for (String f : git.list(DIR)) {
            if (f.endsWith(".pub")) git.read(DIR + "/" + f).ifPresent(b -> byFile.put(DIR + "/" + f,
                    new String(b, StandardCharsets.UTF_8).strip()));
        }
        writes.forEach((p, b) -> byFile.put(p, new String(b, StandardCharsets.UTF_8).strip()));
        deletes.forEach(byFile::remove);
        List<String> keys = new ArrayList<>();
        keys.add(controlKey.get());
        for (String k : byFile.values()) {
            try {
                parse(k);
                if (!keys.contains(k)) keys.add(k);
            } catch (IllegalArgumentException e) {
                LOG.warnf("Neispravan javni ključ u %s (%s); preskače se", DIR, e.getMessage());
            }
        }
        return keys;
    }

    // ---- posao ----

    private void deploy(Job job, List<String> nodes, List<String> keys, List<String> dropped) {
        for (String node : nodes) {
            JobStep step = job.step("Ključevi: " + node);
            try {
                ops.claim(node, "ključevi klastera");
            } catch (IllegalArgumentException e) {
                step.fail("preskočeno: " + e.getMessage() + "; ključevi se upisuju sljedećom promjenom ili korakom keys");
                continue;
            }
            try {
                step.ok(deployOn(node, keys, dropped));
            } catch (RuntimeException e) {
                LOG.warnf("Ključevi klastera na %s nisu upisani: %s", node, e.getMessage());
                step.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                ops.release(node);
            }
        }
    }

    private String deployOn(String node, List<String> keys, List<String> dropped) {
        try (NodeExecutor ex = executors.forNode(node)) {
            String current = ex.read(AuthorizedKeysBlock.PATH).map(b -> new String(b, StandardCharsets.UTF_8))
                    .orElse(null);
            if (current == null || !current.lines().anyMatch(BootstrapRenderer.KEYS_BEGIN::equals)) {
                return "preskočeno: " + AuthorizedKeysBlock.PATH + " nema bloka spaas (ključevi se dodaju korakom keys)";
            }
            AuthorizedKeysBlock.Merge m = AuthorizedKeysBlock.merge(current, keys, dropped);
            if (m.content().equals(current)) return "bez promjene";
            ex.write(AuthorizedKeysBlock.PATH, m.content().getBytes(StandardCharsets.UTF_8), "600");
            try (NodeExecutor fresh = executors.forNode(node)) {
                ExecResult t = fresh.exec("true", TIMEOUT);
                if (!t.ok()) throw new IllegalStateException("naredba u novoj sesiji vratila je " + t.exitCode());
            } catch (RuntimeException e) {
                ex.write(AuthorizedKeysBlock.PATH, current.getBytes(StandardCharsets.UTF_8), "600");
                throw new IllegalStateException("Nova SSH sesija nakon promjene ključeva nije uspjela (" + e.getMessage()
                        + "); " + AuthorizedKeysBlock.PATH + " je vraćen", e);
            }
            return keys.size() + " ključ(a) u bloku spaas; tuđe linije ostaju"
                    + (m.kept().isEmpty() ? "" : "; " + m.kept().size() + " redak(a) premješteno ispred bloka");
        }
    }

    // ---- provjera ----

    private static String path(String name) {
        return DIR + "/" + name + ".pub";
    }

    private static void requireName(String name) {
        if (!ServiceName.isValid(name)) {
            throw new IllegalArgumentException("Neispravno ime ključa (mala slova, brojke i '-'): " + name);
        }
        if (CONTROL.equals(name)) {
            throw new IllegalArgumentException("Ime " + CONTROL + " je rezervirano za ključ kontrolera");
        }
    }

    private record Parsed(String type, String blob, Integer bits) {}

    /**
     * Provjera javnog ključa: jedan redak {@code <tip> <base64> [komentar]}; tip je ssh-ed25519,
     * ecdsa-sha2-nistp256/384/521 ili ssh-rsa (barem {@value #MIN_RSA_BITS} bita), a base64 blok mora biti ključ tog
     * tipa.
     */
    private static Parsed parse(String line) {
        if (line.isEmpty() || line.contains("\n") || line.contains("\r")) {
            throw new IllegalArgumentException("Ključ mora biti jedan redak: <tip> <base64> [komentar]");
        }
        if (line.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Ključ sadrži kontrolne znakove");
        }
        String[] t = line.split(" +");
        if (t.length < 2) throw new IllegalArgumentException("Ključ mora biti <tip> <base64> [komentar]");
        String type = t[0];
        if (!BASE64.matcher(t[1]).matches()) throw new IllegalArgumentException("Ključ nije ispravan base64");
        byte[] blob;
        try {
            blob = Base64.getDecoder().decode(t[1]);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Ključ nije ispravan base64");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(blob))) {
            String inner = new String(field(in), StandardCharsets.US_ASCII);
            if (!inner.equals(type)) {
                throw new IllegalArgumentException("Tip ključa (" + type + ") ne odgovara sadržaju (" + safe(inner)
                        + ")");
            }
            Integer bits;
            switch (type) {
                case "ssh-ed25519" -> {
                    if (field(in).length != 32) throw new IllegalArgumentException("Neispravan ed25519 ključ");
                    bits = 256;
                }
                case "ssh-rsa" -> {
                    field(in); // e
                    bits = new BigInteger(1, field(in)).bitLength();
                    if (bits < MIN_RSA_BITS) {
                        throw new IllegalArgumentException("RSA ključ ima " + bits + " bita; najmanje je "
                                + MIN_RSA_BITS);
                    }
                }
                case "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521" -> {
                    String curve = new String(field(in), StandardCharsets.US_ASCII);
                    if (!type.endsWith(curve)) throw new IllegalArgumentException("Neispravna ECDSA krivulja");
                    if (field(in).length < 65) throw new IllegalArgumentException("Neispravan ECDSA ključ");
                    bits = Integer.parseInt(curve.substring("nistp".length()));
                }
                default -> throw new IllegalArgumentException("Nepodržan tip ključa " + safe(type)
                        + " (dopušteni: ssh-ed25519, ecdsa-sha2-nistp256/384/521, ssh-rsa od " + MIN_RSA_BITS
                        + " bita)");
            }
            if (in.available() > 0) throw new IllegalArgumentException("Višak podataka u ključu");
            return new Parsed(type, t[1], bits);
        } catch (IOException e) {
            throw new IllegalArgumentException("Neispravan sadržaj ključa");
        }
    }

    /** SSH string: duljina (4 bajta) pa podaci. */
    private static byte[] field(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > in.available()) throw new IOException("duljina");
        return in.readNBytes(len);
    }

    private static String safe(String s) {
        String c = s.replaceAll("[^A-Za-z0-9@._-]", "");
        return c.length() > 40 ? c.substring(0, 40) : c;
    }
}
