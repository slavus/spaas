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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * <p>Promjena (dodavanje, zamjena, uklanjanje) je jedan commit: datoteka ključa, popis opozvanih ključeva
 * ({@value #REVOKED}: otisci uklonjenih i zamijenjenih ključeva) i iznova iscrtane skripte {@code bootstrap/<n>.sh}
 * nodeova koji skriptu imaju u gitu. Node čija se skripta ne može iscrtati ne blokira promjenu ključa: navodi se u
 * {@link Change#warnings()}, a isti commit ga označava ({@link StaleScript}, {@code scriptStale} u
 * {@code nodes/<n>.yml}), pa se njegova stara skripta (sa starim blokom ključeva) ne šalje na node. Opozvani ključ nikad ne ulazi u blok, ni kad bi se vratio u repo mimo API-ja; ponovno
 * dodavanje kroz API ga skida s popisa.
 *
 * <p>Zatim posao na svakom nodeu zamjenjuje cijeli blok spaas ({@link AuthorizedKeysBlock#replace}, kao {@code ak_merge}
 * skripte): blok je spaasov, a retci izvan njega se nikad ne diraju. Ključevi se čitaju iz repoa tek u trenutku upisa
 * na node (ne iz snimke u trenutku commita), pa ni posao koji je čekao ni dva posla zaredom ne mogu vratiti uklonjeni
 * ključ. Node bez bloka spaas (preuzeti server kojemu korak keys nije napravljen ili je preskočen) se ne dira. Na
 * zauzeti node ({@link NodeOps}) posao čeka do {@link #claimWait}, a onda korak ne uspije; sljedeća promjena ili korak
 * keys skripte upisuje trenutne ključeve. Nakon upisa kontroler otvara novu SSH sesiju; ako ne uspije, datoteka se
 * vraća kroz postojeću.
 *
 * <p>Iza ključeva klastera blok nosi ključeve korisnika ({@link UserKeys}, Task 12: admini i operateri s
 * {@code node.manage} na klasteru), s komentarom {@value #USER_TAG}{@code <korisnik>}. Oni ulaze samo u upis koji radi
 * posao, nikad u {@code bootstrap/<n>.sh}. Kad se skup ključeva korisnika ne može izračunati (npr. {@code rbac.yml}
 * nije ispravan), retci korisnika koji su već u bloku noda ostaju kakvi jesu: ništa se ne dodaje ni ne uklanja.
 * Upisi na nodeove idu jedan po jedan ({@link #deployLock}), pa ishod zadnjeg posla odgovara stanju nodeova.
 */
@ApplicationScoped
public class ClusterKeys {

    public static final String DIR = "cluster/ssh-keys";
    /** Otisci opozvanih ključeva, redak {@code SHA256:<otisak> <ime>}. */
    public static final String REVOKED = "cluster/ssh-keys-revoked";
    /** Ključ kontrolera; nije u repou, uvijek je prvi u bloku i ne može se ukloniti. */
    public static final String CONTROL = "spaas-control";
    /** Komentar retka s ključem korisnika u bloku spaas: {@code spaas-user:<korisnik>}. */
    public static final String USER_TAG = "spaas-user:";
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern BASE64 = Pattern.compile("^[A-Za-z0-9+/]+={0,2}$");
    private static final Pattern KEY_TYPE = Pattern.compile("^(ssh-|ecdsa-|sk-)[A-Za-z0-9@.-]+$");
    private static final int MIN_RSA_BITS = 3072;
    private static final Logger LOG = Logger.getLogger(ClusterKeys.class);

    /** Ključ za GUI: ime, cijeli redak, tip, veličina (RSA i ECDSA) i je li to ključ kontrolera. */
    public record Key(String name, String key, String type, Integer bits, boolean control) {}

    /**
     * Rezultat promjene: commit, posao koji ključeve upisuje na nodeove i upozorenja (nodeovi čija skripta nije
     * iscrtana).
     */
    public record Change(String commit, String jobId, List<String> warnings) {}

    /**
     * Odluka o ključevima korisnika: {@code granted} (korisnik → redak) idu na nodeove; {@code unknown} (korisnik →
     * redak iz gita) su korisnici čija se prava trenutno ne mogu izračunati (npr. {@code rbac.yml} nije ispravan): njihov
     * redak ostaje na nodeu ako je već tamo i jednak je ključu u gitu, ali se ne dodaje. Svi ostali se uklanjaju.
     */
    public record Eligible(Map<String, String> granted, Map<String, String> unknown) {
        public Eligible {
            granted = Map.copyOf(granted);
            unknown = Map.copyOf(unknown);
        }

        public static Eligible of(Map<String, String> granted) {
            return new Eligible(granted, Map.of());
        }
    }

    /**
     * Ishod posla: {@code users} upisani skup (bez opozvanih i ponovljenih), {@code unknown} korisnici bez odluke,
     * {@code failures} nodeovi (→ greška) na kojima upis nije uspio, {@code skipped} nodeovi bez bloka spaas (ništa nije
     * upisano), {@code nodes} svi nodeovi posla.
     */
    public record Outcome(Map<String, String> users, Map<String, String> unknown, Map<String, String> failures,
            Set<String> skipped, List<String> nodes) {}

    /**
     * Ključevi korisnika u bloku spaas ({@link UserSshKeys}). {@link #eligible()} se zove jednom po poslu, prije upisa;
     * kad baci iznimku (ništa se ne može pročitati), retci korisnika na nodeovima koji nisu opozvani ostaju.
     * {@link #deployed} javlja ishod posla.
     */
    public interface UserKeys {
        UserKeys NONE = new UserKeys() {
            @Override
            public Eligible eligible() {
                return Eligible.of(Map.of());
            }

            @Override
            public void deployed(Outcome outcome, String user) {}
        };

        Eligible eligible();

        void deployed(Outcome outcome, String user);
    }

    /** Ishod upisa na jedan node (za posao ili tihi upis iz rasporeda). */
    interface Steps {
        void ok(String node, String detail);

        void fail(String node, String error);

        void log(String line);
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final NodeOps ops;
    private final Supplier<String> controlKey;
    /** Koliko posao čeka zauzeti node prije nego korak ne uspije. */
    Duration claimWait = Duration.ofSeconds(60);
    private volatile Supplier<UserKeys> userKeys = () -> UserKeys.NONE;
    /** Upisi na nodeove jedan po jedan; redoslijed brava je deployLock → NodeOps → RepoLock. */
    private final java.util.concurrent.locks.ReentrantLock deployLock = new java.util.concurrent.locks.ReentrantLock();
    /** Posao {@link #redeploy} koji još čeka {@link #deployLock} (ključeve će pročitati tek tada). */
    private final java.util.concurrent.atomic.AtomicReference<String> queuedRedeploy =
            new java.util.concurrent.atomic.AtomicReference<>();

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

    /** Ključevi korisnika ({@link UserSshKeys}); čita se lijeno, pri svakom poslu. */
    @Inject
    void setUserKeys(jakarta.enterprise.inject.Instance<UserSshKeys> keys) {
        this.userKeys = () -> keys.isResolvable() ? keys.get() : UserKeys.NONE;
    }

    /** Ključevi korisnika (testovi i ručno sastavljanje). */
    public void userKeys(UserKeys keys) {
        this.userKeys = () -> keys;
    }

    /**
     * Retci bloka spaas: ključ kontrolera pa ispravni, neopozvani ključevi iz {@value #DIR} po imenu. Neispravan ključ
     * u repou (npr. dodan mimo API-ja) se preskače uz upozorenje u logu.
     */
    public static List<String> authorizedKeys(GitStore git, String controlKey) {
        return RepoLock.run(() -> {
            TreeMap<String, String> byFile = new TreeMap<>();
            for (String f : git.list(DIR)) {
                if (f.endsWith(".pub")) git.read(DIR + "/" + f).ifPresent(b -> byFile.put(DIR + "/" + f,
                        new String(b, StandardCharsets.UTF_8).strip()));
            }
            return keys(controlKey, byFile, revoked(git.read(REVOKED).orElse(null)));
        });
    }

    private static List<String> keys(String controlKey, TreeMap<String, String> byFile, Set<String> revoked) {
        List<String> keys = new ArrayList<>();
        keys.add(controlKey);
        for (var e : byFile.entrySet()) {
            String k = e.getValue();
            try {
                parse(k);
                if (revoked.contains(fingerprint(k))) {
                    LOG.warnf("Ključ u %s je opozvan (%s); preskače se", e.getKey(), REVOKED);
                } else if (!keys.contains(k)) {
                    keys.add(k);
                }
            } catch (IllegalArgumentException ex) {
                LOG.warnf("Neispravan javni ključ u %s (%s); preskače se", e.getKey(), ex.getMessage());
            }
        }
        return keys;
    }

    /** Otisci opozvanih ključeva iz repoa. */
    public static Set<String> revoked(GitStore git) {
        return RepoLock.run(() -> revoked(git.read(REVOKED).orElse(null)));
    }

    private static Set<String> revoked(byte[] file) {
        Set<String> out = new LinkedHashSet<>();
        if (file == null) return out;
        for (String line : new String(file, StandardCharsets.UTF_8).split("\n")) {
            String t = line.strip();
            if (t.startsWith("SHA256:")) out.add(t.split("\\s+")[0]);
        }
        return out;
    }

    /** Otisak ključa kao u OpenSSH-u: {@code SHA256:<base64 bez paddinga>} sha256 bloka ključa. */
    public static String fingerprint(String line) {
        Parsed p = parse(line.strip());
        return fingerprintOfBlob(p.blob);
    }

    /** Otisak ključa iz retka authorized_keys (i s opcijama ispred tipa); null ako redak nije ključ. */
    public static String fingerprintOrNull(String line) {
        String[] t = line.strip().split("\\s+");
        for (int i = 0; i + 1 < t.length; i++) {
            if (KEY_TYPE.matcher(t[i]).matches() && BASE64.matcher(t[i + 1]).matches()) {
                try {
                    return fingerprintOfBlob(t[i + 1]);
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String fingerprintOfBlob(String blob) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(blob));
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- ključevi korisnika ----

    private static final Pattern USER_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /**
     * Redak ključa korisnika za blok spaas: tip i base64 iz {@code key} (provjera kao {@link #put}: jedan redak, bez
     * opcija, dopušteni tipovi, RSA od {@value #MIN_RSA_BITS} bita); komentar se zamjenjuje s
     * {@value #USER_TAG}{@code <user>}.
     */
    public static String userLine(String key, String user) {
        if (user == null || !USER_NAME.matcher(user).matches()) {
            throw new IllegalArgumentException("Neispravno korisničko ime za SSH ključ");
        }
        Parsed p = parse(key == null ? "" : key.strip());
        return p.type + " " + p.blob + " " + USER_TAG + user;
    }

    /**
     * Retci ključeva korisnika za blok, po imenu: bez neispravnih, opozvanih ({@code revoked}) i onih čiji je otisak
     * već u bloku (ključ klastera ili drugog korisnika).
     */
    static List<String> userLines(List<String> cluster, Map<String, String> users, Set<String> revoked) {
        Set<String> seen = new java.util.HashSet<>();
        for (String k : cluster) {
            String fp = fingerprintOrNull(k);
            if (fp != null) seen.add(fp);
        }
        List<String> out = new ArrayList<>();
        for (var e : new TreeMap<>(users).entrySet()) {
            String line;
            try {
                line = userLine(e.getValue(), e.getKey());
            } catch (IllegalArgumentException ex) {
                LOG.warnf("Ključ korisnika %s nije ispravan (%s); preskače se", e.getKey(), ex.getMessage());
                continue;
            }
            String fp = fingerprint(line);
            if (revoked.contains(fp)) {
                LOG.warnf("Ključ korisnika %s je opozvan (%s); preskače se", e.getKey(), REVOKED);
            } else if (!seen.add(fp)) {
                LOG.warnf("Ključ korisnika %s je već u bloku spaas; preskače se", e.getKey());
            } else {
                out.add(line);
            }
        }
        return out;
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

    /** Dodaje ili zamjenjuje ključ {@code name}; komentar ključa postaje ime. Zamijenjeni ključ se opoziva. */
    public Change put(String name, String key, String user) {
        requireName(name);
        Parsed p = parse(key == null ? "" : key.strip());
        String line = p.type + " " + p.blob + " " + name;
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            Optional<String> old = git.read(path(name)).map(b -> new String(b, StandardCharsets.UTF_8).strip());
            Set<String> revoked = revoked(git);
            String fp = fingerprintOfBlob(p.blob);
            if (old.isPresent() && old.get().equals(line) && !revoked.contains(fp)) {
                return new Change(git.head(), null, List.of());
            }
            revoked.remove(fp);
            old.map(ClusterKeys::fingerprintOrNull).filter(f -> !f.equals(fp)).ifPresent(revoked::add);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(path(name), (line + "\n").getBytes(StandardCharsets.UTF_8));
            Change c = commitAndDeploy(writes, Set.of(), revoked, revokedNames(old.orElse(null), name),
                    "ključevi klastera: " + (old.isPresent() ? "zamijenjen " : "dodan ") + name, user);
            audit.record(user, old.isPresent() ? "ključ klastera zamijenjen" : "ključ klastera dodan", name);
            return c;
        });
    }

    /** Uklanja i opoziva ključ {@code name}; ključ {@value #CONTROL} se ne može ukloniti. */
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
            Set<String> revoked = revoked(git);
            String fp = fingerprintOrNull(old);
            if (fp != null) revoked.add(fp);
            Change c = commitAndDeploy(Map.of(), Set.of(path(name)), revoked, revokedNames(old, name),
                    "ključevi klastera: uklonjen " + name, user);
            audit.record(user, "ključ klastera uklonjen", name);
            return c;
        });
    }

    /** Ime uz otisak novo opozvanog ključa (samo za čitljivost datoteke). */
    private static Map<String, String> revokedNames(String oldLine, String name) {
        String fp = oldLine == null ? null : fingerprintOrNull(oldLine);
        return fp == null ? Map.of() : Map.of(fp, name);
    }

    /** Commit ključa, opozvanih i skripti (zovi unutar RepoLocka), zatim posao upisa na nodeove. */
    private Change commitAndDeploy(Map<String, byte[]> keyWrites, Set<String> deletes, Set<String> revoked,
            Map<String, String> names, String message, String user) {
        ClusterState state = ClusterState.load(git);
        Map<String, byte[]> writes = new LinkedHashMap<>(keyWrites);
        byte[] revokedFile = revokedFile(revoked, names);
        if (!Arrays.equals(revokedFile, git.read(REVOKED).orElse(new byte[0]))) writes.put(REVOKED, revokedFile);
        TreeMap<String, String> byFile = new TreeMap<>();
        for (String f : git.list(DIR)) {
            if (f.endsWith(".pub")) git.read(DIR + "/" + f).ifPresent(b -> byFile.put(DIR + "/" + f,
                    new String(b, StandardCharsets.UTF_8).strip()));
        }
        keyWrites.forEach((p, b) -> byFile.put(p, new String(b, StandardCharsets.UTF_8).strip()));
        deletes.forEach(byFile::remove);
        List<String> keys = keys(controlKey.get(), byFile, revoked);
        Map<String, String> failed = new TreeMap<>();
        ProfileService.renderInto(git, state, state.nodes().keySet(), keys, failed, writes);
        // stara skripta ima stari blok ključeva: oznaka u istom commitu, pa je provjera i primjena odbijaju
        failed.forEach((n, why) -> StaleScript.mark(git, writes, n, "promjena ključeva klastera: " + why));
        List<String> warnings = new ArrayList<>();
        failed.forEach((n, why) -> warnings.add("skripta noda " + n + " nije iscrtana (" + StaleScript.MESSAGE
                + "; provjera i primjena profila je odbijaju dok se ne iscrta): " + why));
        warnings.forEach(w -> LOG.warn(w));
        String commit = CommitPush.run(git, git.head(), writes, deletes, message, user);
        List<String> nodes = List.copyOf(state.nodes().keySet());
        String jobId = jobs.start("Ključevi klastera na nodeovima", user, job -> {
            warnings.forEach(job::log);
            deploy(job, nodes, user);
        });
        return new Change(commit, jobId, List.copyOf(warnings));
    }

    /** Datoteka opozvanih: postojeći retci (s imenom) za otiske koji ostaju, novi s imenom iz {@code names}. */
    private byte[] revokedFile(Set<String> revoked, Map<String, String> names) {
        Map<String, String> lines = new LinkedHashMap<>();
        for (String line : new String(git.read(REVOKED).orElse(new byte[0]), StandardCharsets.UTF_8).split("\n")) {
            String t = line.strip();
            if (t.startsWith("SHA256:")) lines.putIfAbsent(t.split("\\s+")[0], t);
        }
        StringBuilder s = new StringBuilder();
        for (String fp : revoked) {
            s.append(lines.getOrDefault(fp, fp + (names.containsKey(fp) ? " " + names.get(fp) : ""))).append('\n');
        }
        return s.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---- posao ----

    private void deploy(Job job, List<String> nodes, String user) {
        deploy(jobSteps(job), () -> nodes, user);
    }

    private static Steps jobSteps(Job job) {
        return new Steps() {
            @Override
            public void ok(String node, String detail) {
                job.step("Ključevi: " + node).ok(detail);
            }

            @Override
            public void fail(String node, String error) {
                job.step("Ključevi: " + node).fail(error);
            }

            @Override
            public void log(String line) {
                job.log(line);
            }
        };
    }

    /**
     * Upis bloka na nodeove, jedan posao za drugim. Ključevi korisnika se čitaju jednom, nakon {@link #deployLock}; kad
     * se ne mogu izračunati, retci korisnika na nodeu ostaju. Na kraju {@link UserKeys#deployed} dobiva ishod.
     */
    private void deploy(Steps steps, Supplier<List<String>> nodeList, String user) {
        deploy(steps, nodeList, user, claimWait);
    }

    private void deploy(Steps steps, Supplier<List<String>> nodeList, String user, Duration wait) {
        deployLock.lock();
        try {
            List<String> nodes = nodeList.get();
            UserKeys source = userKeys.get();
            Map<String, String> users;
            Map<String, String> unknown = Map.of();
            try {
                Eligible eligible = source.eligible();
                // bez opozvanih i ponovljenih: users je točno ono što ide na nodeove (i u stanje ključeva korisnika)
                users = new TreeMap<>();
                for (String line : userLines(authorizedKeys(git, controlKey.get()), eligible.granted(), revoked(git))) {
                    users.put(userOf(line), line);
                }
                unknown = eligible.unknown();
                if (!unknown.isEmpty()) {
                    steps.log("prava korisnika " + String.join(", ", new TreeMap<>(unknown).keySet()) + " se ne mogu "
                            + "izračunati; njihovi postojeći retci na nodeovima ostaju, novi se ne dodaju");
                }
            } catch (RuntimeException e) {
                users = null;
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                LOG.warnf("Ključevi korisnika se ne mogu izračunati (%s); retci korisnika na nodeovima ostaju", why);
                steps.log("ključevi korisnika se ne mogu izračunati (" + why + "); retci korisnika na nodeovima ostaju"
                        + " kakvi jesu (osim opozvanih)");
            }
            Map<String, String> failures = new TreeMap<>();
            Set<String> skipped = new java.util.TreeSet<>();
            for (String node : nodes) {
                try {
                    ops.claim(node, "ključevi klastera", wait);
                } catch (IllegalArgumentException e) {
                    String why = "preskočeno: " + e.getMessage()
                            + "; ključevi se upisuju sljedećom promjenom ili korakom keys";
                    steps.fail(node, why);
                    failures.put(node, why);
                    continue;
                }
                try {
                    NodeResult r = deployOn(node, users, unknown);
                    if (r.skipped()) skipped.add(node);
                    steps.ok(node, r.detail());
                } catch (RuntimeException e) {
                    LOG.warnf("Ključevi klastera na %s nisu upisani: %s", node, e.getMessage());
                    String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    steps.fail(node, why);
                    failures.put(node, why);
                } finally {
                    ops.release(node);
                }
            }
            if (users != null) {
                try {
                    source.deployed(new Outcome(users, unknown, failures, skipped, nodes), user);
                } catch (RuntimeException e) {
                    LOG.warnf("Stanje ključeva korisnika nije zapisano: %s", e.getMessage());
                }
            }
        } finally {
            deployLock.unlock();
        }
    }

    /** Korisnik iz retka {@link #userLine}. */
    static String userOf(String line) {
        String s = line.strip();
        return s.substring(s.lastIndexOf(' ') + 1 + USER_TAG.length());
    }

    private record NodeResult(String detail, boolean skipped) {}

    /**
     * Blok spaas (s ključevima korisnika) iznova na svim nodeovima, kao posao ({@code reason} u logu posla). Dok
     * prethodni takav posao još čeka na red, vraća se njegov id (on će pročitati najnovije stanje).
     */
    public String redeploy(String reason, String user) {
        String waiting = queuedRedeploy.get();
        if (waiting != null) return waiting;
        java.util.concurrent.atomic.AtomicReference<String> self = new java.util.concurrent.atomic.AtomicReference<>();
        synchronized (queuedRedeploy) {
            waiting = queuedRedeploy.get();
            if (waiting != null) return waiting;
            String id = jobs.start("SSH ključevi korisnika na nodeovima", user, job -> {
                job.log(reason);
                // dobavljač nodeova radi tek nakon deployLocka: od tada novi redeploy pokreće novi posao; monitor čeka
                // da redeploy upiše id ovog posla
                try {
                    deploy(jobSteps(job), () -> {
                        unqueue(self.get());
                        return currentNodes();
                    }, user);
                } finally {
                    unqueue(self.get());
                }
            });
            self.set(id);
            queuedRedeploy.set(id);
            return id;
        }
    }

    /**
     * Čeka li posao {@link #redeploy} na red ili upravo upisuje ključeve: stanje bloka na nodeovima tada još ne prati
     * git (provjera drifta ključeve korisnika ne uspoređuje).
     */
    public boolean redeployPending() {
        return queuedRedeploy.get() != null || deployLock.isLocked();
    }

    private void unqueue(String id) {
        synchronized (queuedRedeploy) {
            queuedRedeploy.compareAndSet(id, null);
        }
    }

    /**
     * Kao {@link #redeploy}, ali u pozivajućoj niti i bez posla (raspored); ishod ide u log. Zauzeti node se ne čeka
     * (preskače se do sljedećeg pokušaja), pa raspored ne drži {@link #deployLock} dugo.
     */
    public void redeployQuietly(String reason, String user) {
        deploy(new Steps() {
            @Override
            public void ok(String node, String detail) {
                LOG.debugf("%s: %s: %s", reason, node, detail);
            }

            @Override
            public void fail(String node, String error) {
                LOG.warnf("%s: ključevi na %s nisu upisani: %s", reason, node, error);
            }

            @Override
            public void log(String line) {
                LOG.info(line);
            }
        }, this::currentNodes, user, Duration.ZERO);
    }

    private List<String> currentNodes() {
        return RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()));
    }

    /**
     * Blok spaas na nodeu = trenutni ključevi iz repoa (čitaju se sada, pod bravom noda), pa ključevi korisnika
     * {@code users} i postojeći retci korisnika bez odluke ({@code unknown}: samo redak jednak ključu u gitu). Kad je
     * {@code users} null, postojeći retci korisnika ostaju, osim opozvanih.
     */
    private NodeResult deployOn(String node, Map<String, String> users, Map<String, String> unknown) {
        List<String> keys = new ArrayList<>(authorizedKeys(git, controlKey.get()));
        Set<String> revoked;
        try {
            revoked = revoked(git);
        } catch (RuntimeException e) {
            revoked = Set.of();
        }
        try (NodeExecutor ex = executors.forNode(node)) {
            String current = ex.read(AuthorizedKeysBlock.PATH).map(b -> new String(b, StandardCharsets.UTF_8))
                    .orElse(null);
            Map<String, String> lines = new TreeMap<>();
            for (String l : AuthorizedKeysBlock.userLines(current)) {
                String u = userOf(l);
                if (users == null || l.equals(unknown.get(u))) lines.put(u, l);
            }
            if (users != null) lines.putAll(users);
            keys.addAll(userLines(keys, lines, revoked));
            String next = AuthorizedKeysBlock.replace(current, keys);
            if (next == null) {
                return new NodeResult("preskočeno: " + AuthorizedKeysBlock.PATH
                        + " nema bloka spaas (ključevi se dodaju korakom keys)", true);
            }
            if (next.equals(current)) return new NodeResult("bez promjene (" + keys.size() + " ključ(a))", false);
            ex.write(AuthorizedKeysBlock.PATH, next.getBytes(StandardCharsets.UTF_8), "600");
            try (NodeExecutor fresh = executors.forNode(node)) {
                ExecResult t = fresh.exec("true", TIMEOUT);
                if (!t.ok()) throw new IllegalStateException("naredba u novoj sesiji vratila je " + t.exitCode());
            } catch (RuntimeException e) {
                ex.write(AuthorizedKeysBlock.PATH, current.getBytes(StandardCharsets.UTF_8), "600");
                throw new IllegalStateException("Nova SSH sesija nakon promjene ključeva nije uspjela (" + e.getMessage()
                        + "); " + AuthorizedKeysBlock.PATH + " je vraćen", e);
            }
            return new NodeResult(keys.size() + " ključ(a) u bloku spaas; retci izvan bloka ostaju", false);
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
