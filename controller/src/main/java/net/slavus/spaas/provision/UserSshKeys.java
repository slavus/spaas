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

    /** Prava korisnika ({@link RbacState} u produkciji); obje metode bacaju kad {@code rbac.yml} nije ispravan. */
    public interface Rights {
        Grants grants(String user, String source, Set<String> groups);

        boolean ldapEnabled();
    }

    /** Ključ korisnika: cijeli redak (s komentarom {@code spaas-user:<korisnik>}) i otisak. */
    public record Key(String key, String fingerprint) {}

    /** Promjena ključa: commit, otisak (null kod uklanjanja) i posao upisa na nodeove (null kad ga ne treba). */
    public record Change(String commit, String fingerprint, String jobId) {}

    /** Zadnji upis na node. */
    record NodeRow(String node, String users, boolean ok, String pending, String error) {}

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
            public boolean ldapEnabled() {
                return rbac.ldap().map(LdapSettings::enabled).orElseThrow(() -> new RbacInvalidException(
                        rbac.invalid().orElse("rbac.yml se ne može pročitati")));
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
        return RepoLock.run(() -> git.read(path(user))).map(b -> new String(b, StandardCharsets.UTF_8).strip())
                .map(l -> {
                    String fp = ClusterKeys.fingerprintOrNull(l);
                    return new Key(l, fp);
                });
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
        if (commit == null) return new Change(RepoLock.run(git::head), fp, null);
        audit.record(actor, "SSH ključ korisnika postavljen", user, fp, null);
        return new Change(commit, fp, reconcile("SSH ključ korisnika " + user + " postavljen", actor).orElse(null));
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
        audit.record(actor, "SSH ključ korisnika uklonjen", user, null, null);
        return Optional.of(new Change(commit, null,
                reconcile("SSH ključ korisnika " + user + " uklonjen", actor).orElse(null)));
    }

    // ---- tko dobiva ključ ----

    /**
     * Korisnik → redak ključa, za korisnike s ključem koji imaju {@code node.manage} na klasteru i nisu onemogućeni.
     *
     * @throws RuntimeException prava se ne mogu izračunati ({@code rbac.yml}, baza): ništa se ne smije ukloniti
     */
    @Override
    public Map<String, String> eligible() {
        Map<String, String> files = RepoLock.run(() -> {
            Map<String, String> out = new TreeMap<>();
            for (String f : git.list(DIR)) {
                if (!f.endsWith(".pub")) continue;
                git.read(DIR + "/" + f).ifPresent(b -> out.put(f.substring(0, f.length() - 4),
                        new String(b, StandardCharsets.UTF_8).strip()));
            }
            return out;
        });
        Map<String, String> out = new TreeMap<>();
        Boolean ldapEnabled = null;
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
            boolean ok;
            if (local.isPresent()) {
                ok = !local.get().disabled() && rights.grants(user, Principal.LOCAL, Set.of())
                        .canCluster(Perm.NODE_MANAGE);
            } else {
                if (ldapEnabled == null) ldapEnabled = rights.ldapEnabled();
                Optional<LdapUsers.Cached> ldap = ldapUsers.find(user);
                ok = ldapEnabled && ldap.isPresent() && !ldap.get().disabled()
                        && rights.grants(user, Principal.LDAP, ldap.get().groups()).canCluster(Perm.NODE_MANAGE);
            }
            if (ok) out.put(user, line);
        }
        // opozvan ključ i ključ koji je već u bloku (ključ klastera, drugi korisnik) ne ulaze, kao u ClusterKeys
        Set<String> skip = new java.util.HashSet<>(ClusterKeys.revoked(git));
        skip.addAll(clusterFingerprints());
        out.values().removeIf(line -> !skip.add(ClusterKeys.fingerprint(line)));
        return out;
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
            want = fingerprints(eligible());
        } catch (RuntimeException e) {
            LOG.warnf("Ključevi korisnika nisu usklađeni (%s): %s; na nodeovima ostaje zadnje stanje", reason,
                    e.getMessage());
            return Optional.empty();
        }
        if (!needsWrite(want)) return Optional.empty();
        return Optional.of(clusterKeys.redeploy(reason, user == null ? SYSTEM : user));
    }

    /** Svaki sat: upis i kad je stanje isto (ručno pokrenuta skripta noda uklanja ključeve korisnika). */
    @Scheduled(every = "1h", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void hourly() {
        try {
            Map<String, String> want = fingerprints(eligible());
            if (want.isEmpty() && !anythingDeployed()) return;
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
        try {
            reconcile(reason, SYSTEM);
        } catch (RuntimeException ex) {
            LOG.warnf("Usklađivanje ključeva korisnika (%s) nije uspjelo: %s", reason, ex.getMessage());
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
    public synchronized void deployed(Map<String, String> lines, Map<String, String> failures, List<String> nodes,
            String user) {
        Map<String, String> want = fingerprints(lines);
        String canon = canon(want);
        Map<String, String> before = state();
        Map<String, NodeRow> rows = rows();
        // audit samo kad se nešto promijenilo (ne pri svakoj satnoj provjeri ni ponovljenom neuspjehu istog noda)
        boolean changed = failures.isEmpty() && !want.equals(before);
        String now = Instant.now().toString();
        for (String node : nodes) {
            NodeRow prev = rows.get(node);
            String error = failures.get(node);
            if (error == null) {
                changed |= prev == null ? !want.isEmpty() : !prev.ok() || !prev.users().equals(canon);
                upsert(node, canon, true, null, null, now);
            } else {
                Map<String, String> had = prev != null ? parse(prev.users()) : before;
                Set<String> pending = new TreeSet<>();
                had.forEach((u, fp) -> {
                    if (!fp.equals(want.get(u))) pending.add(u);
                });
                if (prev != null && prev.pending() != null && !prev.pending().isEmpty()) {
                    for (String u : prev.pending().split(",")) {
                        if (!want.containsKey(u)) pending.add(u);
                    }
                }
                upsert(node, prev != null ? prev.users() : canon(before), false,
                        pending.isEmpty() ? null : String.join(",", pending), error, now);
            }
        }
        if (failures.isEmpty()) replaceState(want, now);
        if (changed) {
            List<String> ok = nodes.stream().filter(n -> !failures.containsKey(n)).toList();
            String detail = "korisnici: " + (want.isEmpty() ? "nijedan" : String.join(", ", want.keySet()))
                    + "; nodeovi: " + (ok.isEmpty() ? "nijedan" : String.join(", ", ok))
                    + (failures.isEmpty() ? "" : "; nije uspjelo: " + String.join(", ", failures.keySet()));
            audit.record(user == null ? SYSTEM : user, "SSH ključevi korisnika raspoređeni", null, detail, null);
        }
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
        if (r == null || r.ok() || r.pending() == null || r.pending().isEmpty()) return List.of();
        return List.of(new NodeAttention.Issue(PENDING, "error", "SSH ključ korisnika " + r.pending().replace(",", ", ")
                + " nije uklonjen s noda (" + r.error() + "); ponovni pokušaj pri sljedećoj promjeni i svaki sat"));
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
                PreparedStatement ps = c.prepareStatement("SELECT node, users, ok, pending, error FROM user_key_node");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.put(rs.getString(1), new NodeRow(rs.getString(1), rs.getString(2), rs.getInt(3) != 0,
                        rs.getString(4), rs.getString(5)));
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

    private void upsert(String node, String users, boolean ok, String pending, String error, String now) {
        exec("INSERT INTO user_key_node(node, users, ok, pending, error, at) VALUES (?,?,?,?,?,?)"
                + " ON CONFLICT(node) DO UPDATE SET users = excluded.users, ok = excluded.ok,"
                + " pending = excluded.pending, error = excluded.error, at = excluded.at",
                node, users, ok ? "1" : "0", pending, error, now);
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
