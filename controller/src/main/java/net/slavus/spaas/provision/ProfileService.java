package net.slavus.spaas.provision;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Uređivanje profila ({@code profiles/<ime>.yml}) i popisa profila noda (Postavke → Profili, Detalj noda). Svaka
 * promjena je jedan commit koji uz profil ili {@code nodes/<n>.yml} sadrži iznova iscrtane skripte
 * {@code bootstrap/<n>.sh} svih nodeova na koje promjena utječe, pa skripta u gitu nikad ne zaostaje za profilom.
 * Skripta se iscrtava samo nodeovima koji je već imaju u gitu (preuzeti server je dobiva tek kroz postupno
 * ojačavanje, nakon revizije vatrozida).
 *
 * <p>Profil je u praksi root kod na svakom nodeu: pisanje je zasad za svakog prijavljenog korisnika uz zapis u audit,
 * a u planu 7 (RBAC) postaje samo za admina.
 */
@ApplicationScoped
public class ProfileService {

    /** sshd vrijednosti koje base mora zadržati (spec 13); iste provjerava {@link NodeSecurity}. */
    static final Map<String, String> BASE_SSHD = NodeSecurity.BASE_SSHD;

    /** Profil za GUI: ugrađen, u repou, i nodeovi koji ga koriste (base svi, edge edge node). */
    public record ProfileInfo(String name, boolean builtin, boolean inRepo, String description, List<String> usedBy) {}

    /** Tijelo {@code PUT /api/nodes/{n}/profiles}. */
    public record NodeProfiles(List<String> profiles, List<String> extraPackages, String hook) {}

    private final GitStore git;
    private final Audit audit;
    private final Supplier<String> controlKey;

    @Inject
    public ProfileService(GitStore git, Audit audit, @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, audit, () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " " + ClusterKeys.CONTROL);
    }

    public ProfileService(GitStore git, Audit audit, Supplier<String> controlKey) {
        this.git = git;
        this.audit = audit;
        this.controlKey = controlKey;
    }

    // ---- čitanje ----

    public List<ProfileInfo> list() {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        TreeSet<String> names = new TreeSet<>(ProfileStore.BUILTIN);
        for (String f : RepoLock.run(() -> git.list(ProfileStore.DIR))) {
            if (f.endsWith(".yml")) names.add(f.substring(0, f.length() - 4));
        }
        List<ProfileInfo> out = new ArrayList<>();
        for (String n : names) {
            if (!ServiceName.isValid(n)) continue;
            String description;
            try {
                description = ProfileStore.load(state, n).description();
            } catch (RuntimeException e) {
                description = "neispravan profil: " + e.getMessage();
            }
            out.add(new ProfileInfo(n, ProfileStore.BUILTIN.contains(n), state.profileYaml(n) != null, description,
                    usedBy(state, n)));
        }
        return out;
    }

    /** YAML profila iz repoa, ili ugrađeni ako ga u repou nema. */
    public byte[] yaml(String name) {
        ProfileStore.repoPath(name);
        byte[] b = RepoLock.run(() -> ClusterState.load(git)).profileYaml(name);
        if (b != null) return b;
        if (ProfileStore.BUILTIN.contains(name)) return ProfileStore.builtinYaml(name);
        throw new NotFoundException("Nema profila " + name);
    }

    // ---- promjene ----

    /**
     * Zapisuje profil: stroga provjera ({@link ProfileStore#validate}), za base i obavezne vrijednosti iz spec 13, pa
     * jedan commit s profilom i skriptama nodeova koji ga koriste. Kršenja baca kao {@link ValidationException}.
     */
    public String putProfile(String name, byte[] yaml, String user) {
        ProfileStore.repoPath(name); // ime
        byte[] body = yaml == null ? new byte[0] : yaml;
        List<Violation> violations = new ArrayList<>();
        for (ProfileStore.Violation v : ProfileStore.validate(body)) {
            violations.add(violation((v.path().isEmpty() ? "" : v.path() + ": ") + v.message()));
        }
        if (violations.isEmpty()) {
            try {
                Profile p = ProfileStore.parse(name, body);
                if (ProfileStore.BASE.equals(name)) violations.addAll(baseRules(p));
            } catch (IllegalArgumentException e) {
                violations.add(violation(e.getMessage()));
            }
        }
        if (!violations.isEmpty()) throw new ValidationException(violations);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState next = ClusterState.load(git).withProfile(name, body);
            List<String> affected = next.nodes().keySet().stream().filter(n -> usedBy(next, name).contains(n))
                    .toList();
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(ProfileStore.repoPath(name), body);
            renderOrReject(next, affected, writes);
            String commit = CommitPush.run(git, git.head(), writes, Set.of(), "profili: " + name
                    + (affected.isEmpty() ? "" : " (skripte: " + String.join(", ", affected) + ")"), user);
            audit.record(user, "profil zapisan", name);
            return commit;
        });
    }

    /** Briše profil iz repoa; base se ne briše, a ni profil koji neki node koristi. */
    public String deleteProfile(String name, String user) {
        ProfileStore.repoPath(name);
        if (ProfileStore.BASE.equals(name)) {
            throw new IllegalArgumentException("Profil base je obavezan i ne može se obrisati");
        }
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (state.profileYaml(name) == null) throw new NotFoundException("Profil " + name + " nije u repou");
            List<String> users = usedBy(state, name);
            if (!users.isEmpty()) {
                // i za ugrađeni: brisanje bi vratilo ugrađenu inačicu, a skripte tih nodeova ostale bi iz obrisane
                throw new IllegalArgumentException("Profil " + name + " koriste nodeovi: " + String.join(", ", users)
                        + "; najprije ga makni iz njihovih profila (ugrađeni profil se umjesto brisanja uređuje)");
            }
            String commit = CommitPush.run(git, git.head(), Map.of(), Set.of(ProfileStore.repoPath(name)),
                    "profili: obrisan " + name, user);
            audit.record(user, "profil obrisan", name);
            return commit;
        });
    }

    /**
     * Profili, dodatni paketi i hook noda u {@code nodes/<n>.yml}; isti commit sadrži iznova iscrtanu
     * {@code bootstrap/<n>.sh} (ako node skriptu ima u gitu). Ostala polja noda ostaju.
     */
    public String setNodeProfiles(String name, NodeProfiles req, String user) {
        ServiceName.validate(name);
        if (req == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        List<String> profiles = clean(req.profiles());
        for (String p : profiles) {
            if (!ServiceName.isValid(p)) throw new IllegalArgumentException("Neispravno ime profila: " + p);
            if (ProfileStore.BASE.equals(p) || ProfileStore.EDGE.equals(p)) {
                throw new IllegalArgumentException("Profil " + p + " se dodaje sam (base svakom nodeu, gateway gateway "
                        + "nodeu); ne navodi ga");
            }
        }
        List<String> extra = clean(req.extraPackages());
        for (String pkg : extra) {
            if (!ProfileStore.PACKAGE.matcher(pkg).matches()) {
                throw new IllegalArgumentException("Neispravno ime paketa: " + pkg);
            }
        }
        String hook = req.hook() == null || req.hook().isBlank() ? null : req.hook().strip();
        if (hook != null && !ProfileStore.validHook(hook)) {
            throw new IllegalArgumentException("Hook mora biti datoteka ispod " + ProfileStore.HOOKS_PREFIX + ": "
                    + hook);
        }
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig current = state.nodes().get(name);
            if (current == null) throw new NotFoundException("Node ne postoji: " + name);
            if (hook != null && state.profileFile(hook.substring(ProfileStore.DIR.length() + 1)) == null) {
                throw new IllegalArgumentException("Hook " + hook + " nije u repou");
            }
            ObjectNode yml = RepoYaml.read(git.read(RepoPaths.nodeYml(name)).orElseThrow(), ObjectNode.class);
            list(yml, "profiles", profiles);
            list(yml, "extraPackages", extra);
            if (hook == null) yml.remove("hook");
            else yml.put("hook", hook);
            byte[] ymlBytes = RepoYaml.write(yml);
            NodeConfig next = RepoYaml.read(ymlBytes, NodeConfig.class);
            ClusterState nextState = state.withNode(next);
            try {
                ProfileStore.forNode(nextState, next);
            } catch (IllegalStateException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.nodeYml(name), ymlBytes);
            renderOrReject(nextState, List.of(name), writes);
            String commit = CommitPush.run(git, git.head(), writes, Set.of(), "nodeovi: profili noda " + name,
                    user);
            audit.record(user, "profili noda promijenjeni", name + ": " + String.join(", ", profiles));
            return commit;
        });
    }

    // ---- skripte ----

    /**
     * Iznova iscrtane skripte {@code bootstrap/<n>.sh} nodeova iz {@code nodes} koji skriptu već imaju u gitu; samo one
     * koje se razlikuju od skripte u gitu. Zovi unutar RepoLocka.
     *
     * @throws IllegalArgumentException ako se skripta nekog noda ne može iscrtati (npr. profil traži hook koji ne
     *     postoji, ili node nema zapisanu distribuciju {@code os.family})
     */
    public static Map<String, byte[]> scripts(GitStore git, ClusterState state, Collection<String> nodes,
            List<String> keys) {
        return scripts(git, state, nodes, keys, null);
    }

    /**
     * Kao {@link #scripts(GitStore, ClusterState, Collection, List)}; uz {@code failed} se node čija se skripta ne može
     * iscrtati ne baca, nego se zapisuje u {@code failed} (ime → razlog), a njegova skripta ostaje kakva je.
     */
    public static Map<String, byte[]> scripts(GitStore git, ClusterState state, Collection<String> nodes,
            List<String> keys, Map<String, String> failed) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        renderInto(git, state, nodes, keys, failed, out, false);
        return out;
    }

    /**
     * Kao {@link #scripts(GitStore, ClusterState, Collection, List, Map)}, ali u {@code writes}: uz skripte miče i
     * oznaku {@link StaleScript} iz {@code nodes/<n>.yml} svakog uspješno iscrtanog noda (polazi od verzije noda koja
     * je već u {@code writes}). Zovi unutar RepoLocka.
     */
    public static void renderInto(GitStore git, ClusterState state, Collection<String> nodes, List<String> keys,
            Map<String, String> failed, Map<String, byte[]> writes) {
        renderInto(git, state, nodes, keys, failed, writes, true);
    }

    private static void renderInto(GitStore git, ClusterState state, Collection<String> nodes, List<String> keys,
            Map<String, String> failed, Map<String, byte[]> out, boolean clearStale) {
        for (String n : nodes) {
            NodeConfig node = state.nodes().get(n);
            if (node == null) continue;
            String path = RepoPaths.bootstrapScript(n);
            Optional<byte[]> current = git.read(path);
            if (current.isEmpty()) continue;
            try {
                if (node.os() == null || node.os().family() == null) {
                    throw new IllegalStateException("nema zapisanu distribuciju (os.family u nodes/" + n + ".yml)");
                }
                byte[] script = BootstrapRenderer.forNode(state, node, Distro.family(node), keys, true)
                        .getBytes(StandardCharsets.UTF_8);
                if (!Arrays.equals(current.get(), script)) out.put(path, script);
                if (clearStale) StaleScript.mark(git, out, n, null);
            } catch (IllegalArgumentException | IllegalStateException e) {
                if (failed == null) {
                    throw new IllegalArgumentException("Skripta noda " + n + " se ne može iscrtati: " + e.getMessage(),
                            e);
                }
                failed.put(n, e.getMessage());
            }
        }
    }

    /** Skripte nodeova u {@code writes} (i oznaka zastarjele skripte maknuta); baca ako se neka ne može iscrtati. */
    private void renderOrReject(ClusterState state, List<String> nodes, Map<String, byte[]> writes) {
        renderInto(git, state, nodes, ClusterKeys.authorizedKeys(git, controlKey.get()), null, writes);
    }

    /** Nodeovi koji koriste profil (spojeni popis iz {@link ProfileStore#forNode}: base, edge, profili noda). */
    static List<String> usedBy(ClusterState state, String profile) {
        List<String> out = new ArrayList<>();
        for (NodeConfig n : state.nodes().values()) {
            boolean uses = ProfileStore.BASE.equals(profile)
                    || ProfileStore.EDGE.equals(profile) && n.name().equals(state.cluster().edgeNode())
                    || n.profiles() != null && n.profiles().contains(profile);
            if (uses) out.add(n.name());
        }
        return out.stream().sorted().toList();
    }

    /** Obavezne vrijednosti base profila (spec 13): ojačani sshd i vatrozid deny. */
    private static List<Violation> baseRules(Profile p) {
        List<Violation> out = new ArrayList<>();
        Map<String, String> sshd = new LinkedHashMap<>();
        if (p.sshd() != null) p.sshd().forEach((k, v) -> sshd.put(k.toLowerCase(Locale.ROOT), v));
        BASE_SSHD.forEach((k, want) -> {
            String have = sshd.get(k.toLowerCase(Locale.ROOT));
            if (have == null || !have.equalsIgnoreCase(want)) {
                out.add(violation("sshd." + k + ": base mora imati " + k + " " + want + " (spec 13)"));
            }
        });
        if (p.firewall() == null || !"deny".equals(p.firewall().policy())) {
            out.add(violation("firewall.policy: base mora imati policy deny (spec 13)"));
        }
        return out;
    }

    private static Violation violation(String message) {
        return new Violation("PROFILE_INVALID", null, message);
    }

    private static List<String> clean(List<String> l) {
        if (l == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String s : l) {
            if (s == null || s.isBlank()) throw new IllegalArgumentException("Prazna vrijednost u popisu");
            if (!out.contains(s.strip())) out.add(s.strip());
        }
        return out;
    }

    private static void list(ObjectNode yml, String field, List<String> values) {
        if (values.isEmpty()) {
            yml.remove(field);
            return;
        }
        ArrayNode arr = yml.putArray(field);
        values.forEach(arr::add);
    }
}
