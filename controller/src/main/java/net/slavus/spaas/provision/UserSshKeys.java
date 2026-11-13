package net.slavus.spaas.provision;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.adopt.AuthorizedKeysBlock;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.ldap.LdapUsers;
import net.slavus.spaas.ldap.UserAccessChanged;
import net.slavus.spaas.node.NodeRemoved;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.RbacChanged;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import org.jboss.logging.Logger;

/**
 * SSH ključevi admina i operatera na nodeovima (spec §13). Ključ korisnika je javni ključ u gitu
 * ({@value #DIR}{@code /<korisnik>.pub}, nije tajna); postavlja ga sam korisnik ili admin, a svaka promjena je commit
 * izvora {@code gui}.
 *
 * <p>Na nodeove ide ({@link #eligible()}) samo ključ korisnika koji ima {@code node.manage} na cijelom klasteru i nije
 * onemogućen; LDAP korisnik s grupama iz {@code ldap_user} (zadnja prijava ili potvrđena sinkronizacija), i samo dok je
 * LDAP uključen. Ključevi ulaze u blok spaas iza ključeva klastera ({@link ClusterKeys}), nikad u
 * {@code bootstrap/<n>.sh}.
 *
 * <p>Uklanjanje je samo pri potvrđenom gubitku: kad se prava ne mogu izračunati ({@code rbac.yml} nije ispravan, baza
 * ne radi), {@link #eligible()} baca iznimku, {@link #reconcile} ne radi ništa, a upis ključeva klastera čuva retke
 * korisnika na nodeu. LDAP koji ne radi ne mijenja {@code ldap_user}, pa ni ključeve (sinkronizacija onemogućuje samo
 * potvrđeno nestale korisnike).
 *
 * <p>Stanje u bazi: {@code user_key_state} (skup upisan na sve nodeove) i {@code user_key_node} (ishod zadnjeg upisa po
 * nodeu). {@link #reconcile} pokreće upis kad se skup razlikuje ili neki node nije uspješno upisan; pokreću ga promjena
 * {@code rbac.yml}, LDAP sinkronizacija, promjena ključa ili korisnika, priprema noda i raspored svaki sat. Raspored
 * upisuje i kad je sve isto, jer ručno pokrenuta skripta noda privremeno uklanja ključeve korisnika.
 */
@ApplicationScoped
public class UserSshKeys implements ClusterKeys.UserKeys, NodeRemoved {

    public static final String DIR = "cluster/user-keys";
    /** Vrsta pažnje noda: uklanjanje ključa korisnika s noda nije uspjelo. */
    public static final String PENDING = "user-key-pending";
    static final String SYSTEM = "spaas";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Logger LOG = Logger.getLogger(UserSshKeys.class);

    /** Vrsta pažnje noda: node nema bloka spaas, pa ključevi korisnika nisu upisani. */
    public static final String SKIPPED = "user-key-skipped";
    /** Pažnja klastera: LDAP korisnici imaju ključ, a periodička LDAP sinkronizacija nije uključena. */
    public static final String LDAP_SYNC_OFF = "user-keys-ldap-sync-off";

    /** Prava korisnika ({@link RbacState} u produkciji); obje metode bacaju kad {@code rbac.yml} nije ispravan. */
    public interface Rights {
        Grants grants(String user, String source, Set<String> groups);

        /**
         * Smiju li ključevi LDAP korisnika na nodeove: LDAP je uključen i periodička sinkronizacija radi
         * ({@code syncMinutes > 0}), pa se uklonjeni korisnik u LDAP-u otkrije i njegov ključ ukloni.
         */
        boolean ldapKeysAllowed();
    }

    /** LDAP korisnik postavlja ključ dok periodička LDAP sinkronizacija nije uključena (422). */
    public static final class LdapSyncOffException extends IllegalArgumentException {
        LdapSyncOffException() {
            super("SSH ključ LDAP korisnika ide na nodeove samo uz uključenu periodičku LDAP sinkronizaciju (Postavke → "
                    + "LDAP, sinkronizacija svakih N minuta); bez nje se uklonjeni korisnik u LDAP-u ne bi otkrio");
        }
    }

    /**
     * Ključ korisnika: cijeli redak (s komentarom {@code spaas-user:<korisnik>}), otisak i tko ga je zadnji postavio
     * (autor zadnjeg commita datoteke; null kad se ne zna).
     */
    public record Key(String key, String fingerprint, String setBy) {}

    /** Promjena ključa: commit, otisak (null kod uklanjanja) i posao upisa na nodeove (null kad ga ne treba). */
    public record Change(String commit, String fingerprint, String jobId) {}

    /** Zadnji upis na node. */
    record NodeRow(String node, String users, boolean ok, String pending, String error, boolean skipped) {}

    private final GitStore git;
    private final DataSource ds;
    private final UserStore users;
    private final LdapUsers ldapUsers;
    private final Rights rights;
    private final ClusterKeys clusterKeys;
    private final Audit audit;

    @Inject
    public UserSshKeys(GitStore git, DataSource ds, UserStore users, LdapUsers ldapUsers, RbacState rbac,
            ClusterKeys clusterKeys, Audit audit) {
        this(git, ds, users, ldapUsers, new Rights() {
            @Override
            public Grants grants(String user, String source, Set<String> groups) {
                return rbac.grants(user, source, groups);
            }

            @Override
            public boolean ldapKeysAllowed() {
                LdapSettings s = rbac.ldap().orElseThrow(() -> new RbacInvalidException(
                        rbac.invalid().orElse("rbac.yml se ne može pročitati")));
                return s.enabled() && s.syncMinutes() > 0;
            }
        }, clusterKeys, audit);
    }

    public UserSshKeys(GitStore git, DataSource ds, UserStore users, LdapUsers ldapUsers, Rights rights,
            ClusterKeys clusterKeys, Audit audit) {
        this.git = git;
        this.ds = ds;
        this.users = users;
        this.ldapUsers = ldapUsers;
        this.rights = rights;
        this.clusterKeys = clusterKeys;
        this.audit = audit;
    }

    // ---- ključ korisnika (git) ----

    public Optional<Key> key(String user) {
        if (!validName(user)) return Optional.empty();
        return RepoLock.run(() -> git.read(path(user)).map(b -> new String(b, StandardCharsets.UTF_8).strip())
                .map(l -> {
                    String setBy;
                    try {
                        var log = git.log(1, path(user));
                        setBy = log.isEmpty() ? null : log.get(0).author();
                    } catch (RuntimeException e) {
                        setBy = null;
                    }
                    return new Key(l, ClusterKeys.fingerprintOrNull(l), setBy);
                }));
    }

    /** Korisnici koji imaju ključ u gitu. */
    public Set<String> withKeys() {
        return RepoLock.run(() -> {
            Set<String> out = new TreeSet<>();
            for (String f : git.list(DIR)) {
                if (f.endsWith(".pub")) out.add(f.substring(0, f.length() - 4));
            }
            return out;
        });
    }

    /**
     * Postavlja ili zamjenjuje ključ korisnika {@code user} (provjera kao kod ključeva klastera; komentar postaje
     * {@code spaas-user:<korisnik>}). Opozvan ključ i ključ koji se već koristi u klasteru se odbijaju.
     *
     * @throws IllegalArgumentException neispravan ključ ili ime, breakglass
     */
    public Change put(String user, String key, String actor) {
        requireUser(user);
        String line = ClusterKeys.userLine(key, user);
        if (!users.exists(user) && ldapUsers.find(user).isPresent() && !rights.ldapKeysAllowed()) {
            throw new LdapSyncOffException();
        }
        String fp = ClusterKeys.fingerprint(line);
        Set<String> clusterFps = clusterFingerprints();
        String commit = RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (ClusterKeys.revoked(git).contains(fp)) {
                throw new IllegalArgumentException("Ključ je opozvan (" + ClusterKeys.REVOKED + "); postavi novi ključ");
            }
            if (clusterFps.contains(fp)) {
                throw new IllegalArgumentException("Isti ključ je već ključ klastera; postavi osobni ključ");
            }
            for (String f : git.list(DIR)) {
                if (!f.endsWith(".pub") || f.equals(user + ".pub")) continue;
                String other = git.read(DIR + "/" + f).map(b -> new String(b, StandardCharsets.UTF_8)).orElse("");
                if (fp.equals(ClusterKeys.fingerprintOrNull(other))) {
                    throw new IllegalArgumentException("Isti ključ već ima drugi korisnik; svatko treba osobni ključ");
                }
            }
            Optional<String> old = git.read(path(user)).map(b -> new String(b, StandardCharsets.UTF_8).strip());
            if (old.isPresent() && old.get().equals(line)) return null;
            return CommitPush.run(CommitSource.GUI, git, git.head(),
                    Map.of(path(user), (line + "\n").getBytes(StandardCharsets.UTF_8)), Set.of(),
                    "SSH ključ korisnika " + user + (old.isPresent() ? " zamijenjen" : " postavljen"), actor);
        });
        // ponovljen isti ključ i dalje usklađuje (npr. prethodni upis nije uspio); greška nakon commita nije 500
        String reason = "SSH ključ korisnika " + user + " postavljen";
        if (commit == null) return new Change(RepoLock.run(git::head), fp, safeReconcile(reason, actor).orElse(null));
        safeAudit(actor, "SSH ključ korisnika postavljen", user, fp);
        return new Change(commit, fp, safeReconcile(reason, actor).orElse(null));
    }

    private void safeAudit(String actor, String action, String object, String detail) {
        try {
            audit.record(actor, action, object, detail, null);
        } catch (RuntimeException e) {
            LOG.warnf("Audit '%s' za %s nije zapisan: %s", action, object, e.getMessage());
        }
    }

    /** Uklanja ključ korisnika iz gita i s nodeova. @throws NotFoundException korisnik nema ključ */
    public Change remove(String user, String actor) {
        return removeIfPresent(user, actor).orElseThrow(() -> new NotFoundException("Korisnik nema SSH ključ"));
    }

    /** Kao {@link #remove}, bez greške kad ključa nema (brisanje korisnika). */
    public Optional<Change> removeIfPresent(String user, String actor) {
        if (!validName(user)) return Optional.empty();
        String commit = RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (git.read(path(user)).isEmpty()) return null;
            return CommitPush.run(CommitSource.GUI, git, git.head(), Map.of(), Set.of(path(user)),
                    "SSH ključ korisnika " + user + " uklonjen", actor);
        });
        if (commit == null) return Optional.empty();
        safeAudit(actor, "SSH ključ korisnika uklonjen", user, null);
        return Optional.of(new Change(commit, null,
                safeReconcile("SSH ključ korisnika " + user + " uklonjen", actor).orElse(null)));
    }

    // ---- tko dobiva ključ ----

    /**
     * Odluka po korisniku s ključem u gitu:
     * <ul>
     *   <li>dopušteno ({@code granted}): {@code node.manage} na klasteru, račun nije onemogućen; LDAP korisnik je u
     *       {@code ldap_user}, nije onemogućen, a periodička LDAP sinkronizacija je uključena</li>
     *   <li>odbijeno (nije ni u jednom popisu): nema datoteke, neispravan ili opozvan ključ, lokalni račun onemogućen ili
     *       obrisan, LDAP korisnik onemogućen ili nepoznat, nema prava</li>
     *   <li>bez odluke ({@code unknown}): samo kad se prava ne mogu izračunati (npr. {@code rbac.yml} nije ispravan)</li>
     * </ul>
     *
     * @throws RuntimeException git ili baza se ne mogu pročitati (tada ClusterKeys čuva retke na nodeu, osim opozvanih)
     */
    @Override
    public ClusterKeys.Eligible eligible() {
        // ključevi i popis opozvanih iz istog stanja repoa (jedan RepoLock)
        record Read(Map<String, String> files, Set<String> revoked) {}
        Read read = RepoLock.run(() -> {
            Map<String, String> out = new TreeMap<>();
            for (String f : git.list(DIR)) {
                if (!f.endsWith(".pub")) continue;
                git.read(DIR + "/" + f).ifPresent(b -> out.put(f.substring(0, f.length() - 4),
                        new String(b, StandardCharsets.UTF_8).strip()));
            }
            return new Read(out, ClusterKeys.revoked(git));
        });
        Map<String, String> files = read.files();
        Map<String, String> granted = new TreeMap<>();
        Map<String, String> unknown = new TreeMap<>();
        for (var e : files.entrySet()) {
            String user = e.getKey();
            if (!validName(user) || Breakglass.isName(user) || UserStore.isReserved(user)) continue;
            String line;
            try {
                line = ClusterKeys.userLine(e.getValue(), user);
            } catch (IllegalArgumentException ex) {
                LOG.warnf("Neispravan ključ korisnika u %s/%s.pub (%s); preskače se", DIR, user, ex.getMessage());
                continue;
            }
            Optional<UserStore.LocalUser> local = users.find(user);
            Optional<LdapUsers.Cached> ldap = local.isPresent() ? Optional.empty() : ldapUsers.find(user);
            if (local.isPresent() ? local.get().disabled() : ldap.isEmpty() || ldap.get().disabled()) continue;
            try {
                boolean ok = local.isPresent()
                        ? rights.grants(user, Principal.LOCAL, Set.of()).canCluster(Perm.NODE_MANAGE)
                        : rights.ldapKeysAllowed()
                                && rights.grants(user, Principal.LDAP, ldap.get().groups()).canCluster(Perm.NODE_MANAGE);
                if (ok) granted.put(user, line);
            } catch (RuntimeException ex) {
                // prava nisu poznata: postojeći redak ostaje, ništa se ne dodaje
                unknown.put(user, line);
            }
        }
        // opozvan ključ i ključ koji je već u bloku (ključ klastera, drugi korisnik) ne ulaze, kao u ClusterKeys
        Set<String> revoked = read.revoked();
        Set<String> skip = new java.util.HashSet<>(revoked);
        skip.addAll(clusterFingerprints());
        granted.values().removeIf(line -> !skip.add(ClusterKeys.fingerprint(line)));
        unknown.values().removeIf(line -> revoked.contains(ClusterKeys.fingerprint(line)));
        return new ClusterKeys.Eligible(granted, unknown);
    }

    /**
     * Retci korisnika koji smiju biti u bloku spaas (dopušteni i oni bez odluke); prazno kad se ništa ne može
     * pročitati (provjera drifta tada ne uspoređuje retke korisnika).
     */
    public Optional<Set<String>> allowedLines() {
        try {
            ClusterKeys.Eligible e = eligible();
            Set<String> out = new java.util.HashSet<>(e.granted().values());
            out.addAll(e.unknown().values());
            return Optional.of(out);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /** LDAP korisnik (bez lokalnog računa) čiji ključ ne ide na nodeove jer periodička sinkronizacija nije uključena. */
    public boolean ldapSyncOff(String user) {
        try {
            return !users.exists(user) && ldapUsers.find(user).isPresent() && !rights.ldapKeysAllowed();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Pažnja klastera {@value #LDAP_SYNC_OFF}: LDAP korisnici imaju ključ, a sinkronizacija nije uključena. */
    public List<net.slavus.spaas.change.Attention> clusterAttention() {
        try {
            if (rights.ldapKeysAllowed()) return List.of();
            List<String> ldap = withKeys().stream().filter(u -> !users.exists(u) && ldapUsers.find(u).isPresent())
                    .toList();
            if (ldap.isEmpty()) return List.of();
            return List.of(new net.slavus.spaas.change.Attention(LDAP_SYNC_OFF, "warn", "LDAP korisnici "
                    + String.join(", ", ldap) + " imaju SSH ključ, ali periodička LDAP sinkronizacija nije uključena, pa "
                    + "njihovi ključevi nisu na nodeovima (uključi sinkronizaciju u Postavke → LDAP)"));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** Otisci ključeva klastera (i ključa kontrolera kad se može pročitati). */
    private Set<String> clusterFingerprints() {
        Set<String> out = new java.util.HashSet<>();
        List<String> lines = new ArrayList<>();
        try {
            clusterKeys.list().forEach(k -> lines.add(k.key()));
        } catch (RuntimeException e) {
            LOG.debugf("Ključ kontrolera se ne može pročitati (%s); provjeravaju se samo ključevi iz repoa",
                    e.getMessage());
            RepoLock.run(() -> {
                for (String f : git.list(ClusterKeys.DIR)) {
                    git.read(ClusterKeys.DIR + "/" + f).ifPresent(b -> lines.add(new String(b, StandardCharsets.UTF_8)));
                }
            });
        }
        for (String k : lines) {
            String f = k == null ? null : ClusterKeys.fingerprintOrNull(k);
            if (f != null) out.add(f);
        }
        return out;
    }

    // ---- usklađivanje ----

    /**
     * Pokreće upis na nodeove ({@link ClusterKeys#redeploy}) kad se skup ključeva razlikuje od upisanog ili neki node
     * nije uspješno upisan. Kad se prava ne mogu izračunati, ne radi ništa. Vraća id posla.
     */
    public Optional<String> reconcile(String reason, String user) {
        Map<String, String> want;
        try {
            want = effective(eligible(), state());
        } catch (RuntimeException e) {
            LOG.warnf("Ključevi korisnika nisu usklađeni (%s): %s; na nodeovima ostaje zadnje stanje", reason,
                    e.getMessage());
            return Optional.empty();
        }
        if (!needsWrite(want)) return Optional.empty();
        return Optional.of(clusterKeys.redeploy(reason, user == null ? SYSTEM : user));
    }

    /**
     * Skup koji treba biti na nodeovima (korisnik → otisak): dopušteni, i korisnici bez odluke čiji je isti ključ već
     * upisan ({@code state}).
     */
    private static Map<String, String> effective(ClusterKeys.Eligible e, Map<String, String> state) {
        Map<String, String> want = fingerprints(e.granted());
        fingerprints(e.unknown()).forEach((u, fp) -> {
            if (fp.equals(state.get(u))) want.put(u, fp);
        });
        return want;
    }

    /**
     * Skripta noda (primjena profila, pregazi drift, priprema, korak keys ili profila preuzetog servera) je zamijenila
     * blok spaas bez ključeva korisnika: zapis noda se briše i ključevi se odmah vraćaju.
     */
    public void scriptRan(String node) {
        try {
            forget(node);
        } catch (RuntimeException e) {
            LOG.warnf("Stanje ključeva korisnika za %s nije obrisano: %s", node, e.getMessage());
        }
        safeReconcile("skripta noda " + node);
    }

    /** Svaki sat: upis i kad je stanje isto (ručno pokrenuta skripta noda uklanja ključeve korisnika). */
    @Scheduled(every = "1h", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void hourly() {
        // repo u novijem formatu: kontroler samo čita i ne dira nodeove
        if (net.slavus.spaas.repo.RepoFormatGuard.newer(git)) return;
        try {
            ClusterKeys.Eligible e = eligible();
            if (e.granted().isEmpty() && e.unknown().isEmpty() && !anythingDeployed()) return;
            clusterKeys.redeployQuietly("SSH ključevi korisnika (provjera svaki sat)", SYSTEM);
        } catch (RuntimeException e) {
            LOG.warnf("Provjera ključeva korisnika nije uspjela: %s", e.getMessage());
        }
    }

    void onRbacChanged(@Observes RbacChanged e) {
        safeReconcile("promjena cluster/rbac.yml");
    }

    void onAccessChanged(@Observes UserAccessChanged e) {
        safeReconcile("LDAP sinkronizacija: " + String.join(", ", new TreeSet<>(e.usernames())));
    }

    /** Usklađivanje iz događaja ili drugog toka: greška se samo bilježi. */
    public void safeReconcile(String reason) {
        safeReconcile(reason, SYSTEM);
    }

    /** Kao {@link #reconcile}, ali greška se samo bilježi (npr. nakon commita, da zahtjev ne vrati 500). */
    public Optional<String> safeReconcile(String reason, String user) {
        try {
            return reconcile(reason, user);
        } catch (RuntimeException ex) {
            LOG.warnf("Usklađivanje ključeva korisnika (%s) nije uspjelo: %s", reason, ex.getMessage());
            return Optional.empty();
        }
    }

    private boolean needsWrite(Map<String, String> want) {
        Map<String, String> state = state();
        Map<String, NodeRow> rows = rows();
        List<String> nodes = RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()));
        if (want.isEmpty() && state.isEmpty()
                && nodes.stream().map(rows::get).allMatch(r -> r == null || r.ok() && r.users().isEmpty())) {
            return false;
        }
        if (!want.equals(state)) return true;
        String canon = canon(want);
        return nodes.stream().map(rows::get).anyMatch(r -> r == null || !r.ok() || !r.users().equals(canon));
    }

    private boolean anythingDeployed() {
        return !state().isEmpty() || rows().values().stream().anyMatch(r -> !r.ok() || !r.users().isEmpty());
    }

    /** Ishod posla iz {@link ClusterKeys}: stanje po nodeu, pažnja za neuspjelo uklanjanje i audit promjene. */
    @Override
    public synchronized void deployed(ClusterKeys.Outcome o, String user) {
        Map<String, String> before = state();
        Map<String, String> want = effective(new ClusterKeys.Eligible(o.users(), o.unknown()), before);
        Set<String> undecided = o.unknown().keySet();
        Map<String, String> failures = o.failures();
        String canon = canon(want);
        Map<String, NodeRow> rows = rows();
        // audit samo kad se nešto promijenilo (ne pri svakoj satnoj provjeri ni ponovljenom neuspjehu istog noda)
        boolean changed = failures.isEmpty() && !want.equals(before);
        String now = Instant.now().toString();
        for (String node : o.nodes()) {
            NodeRow prev = rows.get(node);
            String error = failures.get(node);
            if (error == null) {
                changed |= prev == null ? !want.isEmpty() : !prev.ok() || !prev.users().equals(canon);
                upsert(node, canon, true, null, null, o.skipped().contains(node), now);
            } else {
                // novi node bez zapisa: na njemu nema ključeva korisnika, pa nema ni čega ukloniti
                Map<String, String> had = prev != null ? parse(prev.users()) : Map.of();
                Set<String> pending = new TreeSet<>();
                had.forEach((u, fp) -> {
                    if (!fp.equals(want.get(u)) && !undecided.contains(u)) pending.add(u);
                });
                if (prev != null && prev.pending() != null && !prev.pending().isEmpty()) {
                    for (String u : prev.pending().split(",")) {
                        if (!want.containsKey(u) && !undecided.contains(u)) pending.add(u);
                    }
                }
                upsert(node, prev != null ? prev.users() : "", false,
                        pending.isEmpty() ? null : String.join(",", pending), error, false, now);
            }
        }
        if (failures.isEmpty()) replaceState(want, now);
        if (changed) {
            List<String> ok = o.nodes().stream().filter(n -> !failures.containsKey(n)).toList();
            Set<String> added = new TreeSet<>();
            want.forEach((u, fp) -> {
                if (!fp.equals(before.get(u))) added.add(u);
            });
            Set<String> removed = new TreeSet<>();
            before.forEach((u, fp) -> {
                if (!fp.equals(want.get(u))) removed.add(u);
            });
            String detail = "dodani: " + list(added) + "; uklonjeni: " + list(removed)
                    + "; korisnici: " + list(want.keySet())
                    + "; nodeovi: " + list(ok)
                    + (o.skipped().isEmpty() ? "" : "; bez bloka spaas: " + list(o.skipped()))
                    + (failures.isEmpty() ? "" : "; nije uspjelo: " + list(failures.keySet()));
            safeAudit(user == null ? SYSTEM : user, "SSH ključevi korisnika raspoređeni", null, detail);
        }
    }

    private static String list(java.util.Collection<String> c) {
        return c.isEmpty() ? "nijedan" : String.join(", ", c);
    }

    // ---- pažnja ----

    /** Pažnja noda {@value #PENDING} (error): uklanjanje ključa korisnika s noda nije uspjelo. */
    public List<NodeAttention.Issue> attention(String node) {
        NodeRow r;
        try {
            r = rows().get(node);
        } catch (RuntimeException e) {
            return List.of();
        }
        if (r == null) return List.of();
        if (r.ok() && r.skipped() && !r.users().isEmpty()) {
            return List.of(new NodeAttention.Issue(SKIPPED, "warn", "SSH ključevi korisnika (" + String.join(", ",
                    parse(r.users()).keySet()) + ") nisu upisani: " + AuthorizedKeysBlock.PATH + " nema bloka spaas "
                    + "(preuzeti server bez koraka keys ili se kontroler ne spaja kao root)"));
        }
        if (r.ok() || r.pending() == null || r.pending().isEmpty()) return List.of();
        return List.of(new NodeAttention.Issue(PENDING, "error", "SSH ključ korisnika " + r.pending().replace(",", ", ")
                + " je možda još na nodeu: uklanjanje nije uspjelo (" + r.error() + "). Kontroler ponovno upisuje "
                + "ključeve pri svakoj promjeni i svaki sat; dok node nije dostupan, provjeri ga ručno"));
    }

    @Override
    public void forget(String node) {
        exec("DELETE FROM user_key_node WHERE node = ?", node);
    }

    // ---- baza ----

    private Map<String, String> state() {
        Map<String, String> out = new TreeMap<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT username, fingerprint FROM user_key_state");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.put(rs.getString(1), rs.getString(2));
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Stanje ključeva korisnika se ne može pročitati", e);
        }
    }

    Map<String, NodeRow> rows() {
        Map<String, NodeRow> out = new LinkedHashMap<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT node, users, ok, pending, error, skipped FROM user_key_node");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.put(rs.getString(1), new NodeRow(rs.getString(1), rs.getString(2), rs.getInt(3) != 0,
                        rs.getString(4), rs.getString(5), rs.getInt(6) != 0));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Stanje ključeva korisnika se ne može pročitati", e);
        }
    }

    private void replaceState(Map<String, String> want, String now) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement del = c.prepareStatement("DELETE FROM user_key_state")) {
                    del.executeUpdate();
                }
                try (PreparedStatement ins = c.prepareStatement(
                        "INSERT INTO user_key_state(username, fingerprint, deployed_at) VALUES (?,?,?)")) {
                    for (var e : want.entrySet()) {
                        ins.setString(1, e.getKey());
                        ins.setString(2, e.getValue());
                        ins.setString(3, now);
                        ins.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Stanje ključeva korisnika nije zapisano", e);
        }
    }

    private void upsert(String node, String users, boolean ok, String pending, String error, boolean skipped,
            String now) {
        exec("INSERT INTO user_key_node(node, users, ok, pending, error, skipped, at) VALUES (?,?,?,?,?,?,?)"
                + " ON CONFLICT(node) DO UPDATE SET users = excluded.users, ok = excluded.ok,"
                + " pending = excluded.pending, error = excluded.error, skipped = excluded.skipped, at = excluded.at",
                node, users, ok ? "1" : "0", pending, error, skipped ? "1" : "0", now);
    }

    private void exec(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Stanje ključeva korisnika nije zapisano", e);
        }
    }

    // ---- pomoćno ----

    private static Map<String, String> fingerprints(Map<String, String> lines) {
        Map<String, String> out = new TreeMap<>();
        lines.forEach((u, l) -> out.put(u, ClusterKeys.fingerprint(l)));
        return out;
    }

    /** {@code korisnik:otisak} po retku, po imenu. */
    private static String canon(Map<String, String> fps) {
        List<String> out = new ArrayList<>();
        new TreeMap<>(fps).forEach((u, fp) -> out.add(u + ":" + fp));
        return String.join("\n", out);
    }

    private static Map<String, String> parse(String canon) {
        Map<String, String> out = new TreeMap<>();
        if (canon == null || canon.isEmpty()) return out;
        for (String l : canon.split("\n")) {
            int i = l.indexOf(':');
            if (i > 0) out.put(l.substring(0, i), l.substring(i + 1));
        }
        return out;
    }

    private static boolean validName(String user) {
        return user != null && NAME.matcher(user).matches();
    }

    private static void requireUser(String user) {
        if (!validName(user)) throw new IllegalArgumentException("Neispravno korisničko ime");
        if (Breakglass.isName(user) || UserStore.isReserved(user)) {
            throw new IllegalArgumentException("Račun " + user + " nema osobni SSH ključ na nodeovima");
        }
    }

    private static String path(String user) {
        return DIR + "/" + user + ".pub";
    }
}
