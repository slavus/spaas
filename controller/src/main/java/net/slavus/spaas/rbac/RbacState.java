package net.slavus.spaas.rbac;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import org.jboss.logging.Logger;

/**
 * {@code cluster/rbac.yml} i servisi (ime, oznake, {@code admins}) za HEAD gita, u predmemoriji dok se HEAD ne
 * promijeni. Neispravan ili nečitljiv {@code rbac.yml} daje {@link #invalid()}; tada {@link #grants} baca
 * {@link RbacInvalidException} (fail-closed za sve osim breakglassa, kojeg pozivatelj rješava sam).
 */
@ApplicationScoped
public class RbacState {

    private static final Logger LOG = Logger.getLogger(RbacState.class);
    static final String UNREADABLE = "rbac.yml se ne može pročitati";
    static final String MISSING = "cluster/rbac.yml je postojao, a sada ga nema u gitu";
    static final String NOT_A_FILE = "cluster/rbac.yml nije datoteka";

    /** {@code config} je null kad datoteke nema ({@code invalid} null) ili kad nije ispravna. */
    record Snapshot(String head, RbacConfig config, String invalid, Map<String, ServiceSpec> services) {}

    @Inject
    Instance<GitStore> git;

    @Inject
    AuthFlags flags;

    private volatile Snapshot cached;

    /** Razlog zašto {@code rbac.yml} nije ispravan; prazno kad je ispravan ili ga nema. */
    public Optional<String> invalid() {
        return Optional.ofNullable(snapshot().invalid());
    }

    /**
     * Efektivna prava (izravne dodjele, LDAP grupe, {@code app.yml admins}). Dok {@code rbac.yml} ne postoji (prije
     * {@code RbacBootstrap} iz Taska 6), lokalni korisnik dobiva {@code admin} na klasteru, kao i prije uvođenja prava.
     *
     * @throws RbacInvalidException {@code rbac.yml} nije ispravan ili se ne može pročitati
     */
    public Grants grants(String user, String source, Set<String> groups) {
        if (!Principal.LOCAL.equals(source) && net.slavus.spaas.auth.Breakglass.isName(user)) {
            // prava breakglassa ima samo lokalni račun; vanjski račun tog imena (u bilo kojem obliku) nema nikakva
            return new Grants(List.of(), List.of());
        }
        Snapshot s = snapshot();
        if (s.invalid() != null) {
            throw new RbacInvalidException(s.invalid());
        }
        RbacConfig cfg;
        if (s.config() != null) {
            cfg = s.config();
        } else if (Principal.LOCAL.equals(source)) {
            cfg = new RbacConfig(RbacConfig.empty().roles(), List.of(new Assignment(user, Role.ADMIN, Scope.CLUSTER)),
                    null);
        } else {
            cfg = RbacConfig.empty();
        }
        return Rbac.grants(user, groups, cfg, s.services());
    }

    /** Uloga iz {@code rbac.yml} (i ugrađene sa zadanim pravima); prazno za nepoznatu. */
    public Optional<Role> role(String id) {
        RbacConfig cfg = snapshot().config();
        return cfg != null ? cfg.role(id) : Role.builtin(id);
    }

    /** Servis kako ga vidi provjera prava; prazno kad ne postoji u HEAD-u. */
    public Optional<ServiceRef> service(String name) {
        ServiceSpec spec = name == null ? null : snapshot().services().get(name);
        return spec == null ? Optional.empty() : Optional.of(ServiceRef.of(spec));
    }

    /** Svi servisi HEAD-a kako ih vidi provjera prava, po imenu. */
    public List<ServiceRef> services() {
        return snapshot().services().values().stream().map(ServiceRef::of)
                .sorted(java.util.Comparator.comparing(ServiceRef::name)).toList();
    }

    /** Repo (u testu zamjenjiv). */
    GitStore gitStore() {
        return git.get();
    }

    Snapshot snapshot() {
        GitStore g;
        String head;
        try {
            g = gitStore();
            head = g.head();
        } catch (RuntimeException e) {
            LOG.warnf("rbac.yml se ne može pročitati: %s", e.getMessage());
            return new Snapshot(null, null, UNREADABLE, Map.of());
        }
        Snapshot s = cached;
        if (s != null && head != null && Objects.equals(head, s.head())) {
            return s;
        }
        // rbac.yml se čita na head, a servisi (ClusterState) na trenutnom HEAD-u: ako se HEAD pomaknuo između, snimka bi
        // miješala dva commita, pa se čita ponovno (i ne sprema u predmemoriju dok nije dosljedna)
        for (int attempt = 0; attempt < 3; attempt++) {
            s = load(g, head);
            String after;
            try {
                after = g.head();
            } catch (RuntimeException e) {
                return new Snapshot(null, null, UNREADABLE, Map.of());
            }
            if (Objects.equals(head, after)) {
                if (head != null) {
                    cached = s;
                }
                return s;
            }
            head = after;
        }
        LOG.warn("HEAD se mijenja dok se čita rbac.yml; prava se privremeno ne mogu izračunati");
        return new Snapshot(null, null, UNREADABLE, Map.of());
    }

    /**
     * Fail-closed: prijelazno pravilo „nema rbac.yml → lokalni korisnici su admini“ vrijedi samo dok {@code rbac.yml}
     * nikad nije postojao ({@link AuthFlags#RBAC_BOOTSTRAPPED} u bazi; postavlja se čim se datoteka prvi put vidi, a
     * {@code RbacBootstrap} iz Taska 6 kad je zapiše). Nakon toga nestala datoteka, prazan repo bez HEAD-a ili
     * direktorij na mjestu datoteke daju neispravan {@code rbac.yml} (radi samo breakglass).
     */
    private Snapshot load(GitStore g, String head) {
        Optional<byte[]> raw;
        boolean directory;
        try {
            raw = head == null ? g.read(RepoPaths.rbacYml()) : g.readAt(head, RepoPaths.rbacYml());
            directory = raw.isEmpty() && head != null && !g.list(RepoPaths.rbacYml()).isEmpty();
        } catch (RuntimeException e) {
            LOG.warnf("rbac.yml se ne može pročitati: %s", e.getMessage());
            return new Snapshot(head, null, UNREADABLE, Map.of());
        }
        if (directory) {
            LOG.warn("cluster/rbac.yml je direktorij, a ne datoteka.");
            return new Snapshot(head, null, NOT_A_FILE, Map.of());
        }
        boolean bootstrapped;
        try {
            if (raw.isPresent()) {
                flags.setIfAbsent(AuthFlags.RBAC_BOOTSTRAPPED, String.valueOf(head));
                bootstrapped = true;
            } else {
                bootstrapped = flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isPresent();
            }
        } catch (RuntimeException e) {
            LOG.warnf("Zastavica %s se ne može pročitati: %s", AuthFlags.RBAC_BOOTSTRAPPED, e.getMessage());
            return new Snapshot(null, null, UNREADABLE, Map.of());
        }
        if (raw.isEmpty() && bootstrapped) {
            LOG.warn("cluster/rbac.yml je postojao, a sada ga nema.");
            return new Snapshot(head, null, MISSING, Map.of());
        }
        RbacConfig cfg = null;
        String invalid = null;
        if (raw.isPresent()) {
            try {
                cfg = RbacYaml.parse(raw.get());
            } catch (RuntimeException e) {
                invalid = e.getMessage() == null ? "rbac.yml nije ispravan" : e.getMessage();
                LOG.warnf("rbac.yml nije ispravan: %s", invalid);
            }
        }
        Map<String, ServiceSpec> services;
        try {
            services = ClusterState.load(g).services();
        } catch (RuntimeException e) {
            // bez servisa nema ni app.yml admins ni oznaka: manje prava, nikad više
            services = Map.of();
        }
        return new Snapshot(head, cfg, invalid, services);
    }
}
