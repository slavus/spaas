package net.slavus.spaas.rbac;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.SyncResult;
import org.jboss.logging.Logger;

/**
 * Izmjene {@code cluster/rbac.yml} iz GUI-ja: svaka je jedan commit ({@code Spaas-Source: gui}) pod
 * {@link RepoLock}, nakon provjere ({@link RbacYaml}) i sinkronizacije s remoteom. Nakon commita (izvan brave) ide
 * {@link RbacChanged}. Provjera prava čita {@code rbac.yml} po HEAD-u ({@link RbacState}), pa nova prava vrijede od
 * sljedećeg zahtjeva, i za već otvorene sesije.
 */
@ApplicationScoped
public class RbacService {

    private static final Logger LOG = Logger.getLogger(RbacService.class);
    /** Kôd kršenja (422) kad bi {@code rbac.yml} nakon izmjene bio neispravan. */
    public static final String INVALID = "RBAC_INVALID";
    static final String ROLES_MESSAGE = "rbac: izmjena uloga";

    @Inject
    Instance<GitStore> gitBean;

    @Inject
    AuthFlags flags;

    @Inject
    Event<RbacChanged> events;

    private GitStore fixedGit;
    private Consumer<RbacChanged> fixedEvents;

    public RbacService() {}

    /** Izvan CDI-ja (testovi). */
    RbacService(GitStore git, AuthFlags flags, Consumer<RbacChanged> events) {
        this.fixedGit = git;
        this.flags = flags;
        this.fixedEvents = events;
    }

    GitStore git() {
        return fixedGit != null ? fixedGit : gitBean.get();
    }

    /**
     * {@code rbac.yml} u HEAD-u; prazna konfiguracija (ugrađene uloge, bez dodjela) kad datoteke nema.
     *
     * @throws RbacInvalidException datoteka nije ispravna
     */
    public RbacConfig current() {
        return parse(git().read(RepoPaths.rbacYml()));
    }

    public String head() {
        return git().head();
    }

    /**
     * Sprema cijelu konfiguraciju kao jedan commit. Vraća novi commit, ili {@code expectedHead} kad se datoteka ne
     * mijenja (bez commita i događaja).
     *
     * @throws ConflictException HEAD (nakon dohvata s remotea) nije {@code expectedHead}
     * @throws ValidationException konfiguracija nije ispravna; ništa nije zapisano
     */
    public String save(RbacConfig next, String expectedHead, String author, String message) {
        validated(next);
        return change(expectedHead, true, cur -> next, false, author, message).orElse(expectedHead);
    }

    /** Najveći tekst {@code rbac.yml} koji se prima kroz API. */
    static final int MAX_RAW = 256 * 1024;

    /** Tekst {@code rbac.yml} u HEAD-u (i neispravan); prazno kad datoteke nema. */
    public Optional<String> raw() {
        return git().read(RepoPaths.rbacYml()).map(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Sprema tekst {@code rbac.yml} kakav jest (komentari i raspored ostaju), nakon iste provjere kao čitanje, kao
     * jedan commit. Služi popravku neispravne datoteke iz GUI-ja (breakglass) bez pristupa gitu.
     *
     * @throws ConflictException HEAD nije {@code expectedHead}
     * @throws ValidationException tekst nije ispravan {@code rbac.yml}; ništa nije zapisano
     */
    public String saveRaw(String yaml, String expectedHead, String author, String message) {
        return saveRawChecked(yaml, expectedHead, author, message).commit();
    }

    /**
     * Ishod {@link #saveRawChecked}: commit (ili {@code expectedHead} bez promjene) i je li datoteka koju je zamijenio
     * bila neispravna (utvrđeno pod RepoLockom, nad istim HEAD-om koji commit mijenja).
     */
    public record RawSaved(String commit, boolean repairedInvalid) {}

    /** Kao {@link #saveRaw}, uz podatak je li zamijenjena datoteka bila neispravna. */
    public RawSaved saveRawChecked(String yaml, String expectedHead, String author, String message) {
        byte[] bytes = (yaml == null ? "" : yaml).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length > MAX_RAW) {
            throw invalid("rbac.yml je prevelik (najviše " + MAX_RAW / 1024 + " KiB)");
        }
        RbacConfig parsed;
        try {
            parsed = RbacYaml.parse(bytes);
        } catch (RbacInvalidException | IllegalArgumentException e) {
            throw invalid(e.getMessage() == null ? "rbac.yml nije ispravan" : e.getMessage());
        }
        validated(parsed);
        RawSaved saved = RepoLock.run(() -> {
            GitStore g = git();
            String oldHead = syncLocked(g);
            if (!Objects.equals(oldHead, expectedHead)) {
                throw new ConflictException(oldHead);
            }
            Optional<byte[]> raw = g.read(RepoPaths.rbacYml());
            if (raw.isPresent() && Arrays.equals(raw.get(), bytes)) {
                return new RawSaved(null, false);
            }
            boolean wasInvalid = raw.isPresent() && parseOrNull(raw) == null;
            return new RawSaved(commitLocked(g, oldHead, bytes, CommitSource.GUI, author, message), wasInvalid);
        });
        if (saved.commit() == null) {
            return new RawSaved(expectedHead, false);
        }
        fire(saved.commit());
        return saved;
    }

    /**
     * Uloge ({@code roles} zamjenjuje sve osim {@code admin}, koja se ignorira ako je poslana): ugrađene kojih nema
     * vraćaju se na zadana prava, vlastite kojih nema se brišu (neispravno ako ih koristi dodjela ili mapiranje
     * grupe). Dodjele i LDAP ostaju. Vraća commit (ili HEAD kad nema promjene).
     */
    public String saveRoles(List<Role> roles, String expectedHead, String author) {
        List<Role> next = new ArrayList<>();
        for (Role r : roles == null ? List.<Role>of() : roles) {
            if (r == null || Role.ADMIN.equals(r.id())) {
                continue;
            }
            next.add(new Role(r.id(), r.name(), r.perms(), Role.builtin(r.id()).isPresent(), false));
        }
        return change(expectedHead, true, cur -> new RbacConfig(next, cur.assignments(), cur.ldap()), true, author,
                ROLES_MESSAGE).orElse(expectedHead);
    }

    /**
     * Zamjenjuje izravne dodjele korisnika {@code user} (ostali korisnici, uloge i LDAP ostaju) jednim commitom.
     * Vraća commit, ili HEAD kad se ništa ne mijenja.
     */
    public String replaceAssignments(String user, List<Assignment> assignments, String author) {
        List<Assignment> mine = assignments.stream().map(a -> new Assignment(user, a.role(), a.scope())).toList();
        return change(null, false, cur -> {
            List<Assignment> all = new ArrayList<>(cur.assignments().stream()
                    .filter(a -> !a.user().equals(user)).toList());
            all.addAll(mine);
            return new RbacConfig(cur.roles(), all, cur.ldap());
        }, true, author, "rbac: dodjele korisnika " + user).orElseGet(this::head);
    }

    /**
     * Dodaje jednu izravnu dodjelu (kartica Pristup servisa) jednim commitom; ostale dodjele, uloge i LDAP ostaju.
     * {@code guard} dobiva trenutnu konfiguraciju pod RepoLockom (nakon sinkronizacije) i baca iznimku kad dodjela
     * više nije dopuštena (npr. dodjeljivač je u međuvremenu izgubio pravo). Vraća commit, ili HEAD kad dodjela već
     * postoji.
     */
    public String addAssignment(Assignment a, Consumer<RbacConfig> guard, String author, String message) {
        return change(null, false, cur -> {
            guard.accept(cur);
            if (cur.assignments().contains(a)) {
                return cur;
            }
            List<Assignment> all = new ArrayList<>(cur.assignments());
            all.add(a);
            return new RbacConfig(cur.roles(), all, cur.ldap());
        }, true, author, message).orElseGet(this::head);
    }

    /** Uklanja jednu izravnu dodjelu jednim commitom (uz {@code guard} kao {@link #addAssignment}); prazno kad je nema. */
    public Optional<String> removeAssignment(Assignment a, Consumer<RbacConfig> guard, String author,
            String message) {
        return change(null, false, cur -> {
            guard.accept(cur);
            return new RbacConfig(cur.roles(), cur.assignments().stream().filter(x -> !x.equals(a)).toList(),
                    cur.ldap());
        }, true, author, message);
    }

    /** Uklanja izravne dodjele obrisanog korisnika; prazno kad ih nije imao (bez commita). */
    public Optional<String> removeUser(String user, String author) {
        return change(null, false, cur -> new RbacConfig(cur.roles(), cur.assignments().stream()
                .filter(a -> !a.user().equals(user)).toList(), cur.ldap()), true, author,
                "rbac: uklonjen korisnik " + user);
    }

    /**
     * Pod RepoLockom: sinkronizacija, (po potrebi) provjera HEAD-a, nova konfiguracija iz trenutne, provjera i commit;
     * nakon brave događaj. Prazno kad se ništa ne mijenja.
     */
    private Optional<String> change(String expectedHead, boolean checkHead, UnaryOperator<RbacConfig> fn,
            boolean needsCurrent, String author, String message) {
        Optional<String> commit = RepoLock.run(() -> {
            GitStore g = git();
            String oldHead = syncLocked(g);
            if (checkHead && !Objects.equals(oldHead, expectedHead)) {
                throw new ConflictException(oldHead);
            }
            Optional<byte[]> raw = g.read(RepoPaths.rbacYml());
            // cijela nova konfiguracija (save) smije zamijeniti i neispravnu datoteku (popravak breakglassom)
            RbacConfig cur = needsCurrent ? parse(raw) : parseOrNull(raw);
            RbacConfig next = fn.apply(cur);
            byte[] bytes = validated(next);
            if (raw.isPresent() && (next.equals(cur) || Arrays.equals(raw.get(), bytes))) {
                return Optional.<String>empty();
            }
            return Optional.of(commitLocked(g, oldHead, bytes, CommitSource.GUI, author, message));
        });
        commit.ifPresent(this::fire);
        return commit;
    }

    static final String LDAP_MESSAGE = "rbac: LDAP postavke";

    /**
     * LDAP postavke ({@code ldap:} u {@code rbac.yml}) i, kad je {@code encryptPassword} zadan, nova bind lozinka u
     * {@code secrets/ldap.age}, u jednom commitu. {@code encryptPassword} dobiva primatelje klastera (pod RepoLockom)
     * i vraća šifrat; lozinka nikad ne prolazi kroz ovu klasu u čistom obliku. Uloge i dodjele ostaju. Vraća commit ili
     * HEAD kad se ništa ne mijenja.
     *
     * @throws ConflictException HEAD nije {@code expectedHead}
     * @throws ValidationException postavke nisu ispravne; ništa nije zapisano
     */
    public String saveLdap(LdapSettings ldap, java.util.function.Function<List<String>, byte[]> encryptPassword,
            String expectedHead, String author) {
        Optional<String> commit = RepoLock.run(() -> {
            GitStore g = git();
            String oldHead = syncLocked(g);
            if (!Objects.equals(oldHead, expectedHead)) {
                throw new ConflictException(oldHead);
            }
            Optional<byte[]> raw = g.read(RepoPaths.rbacYml());
            RbacConfig cur = parse(raw);
            RbacConfig next = new RbacConfig(cur.roles(), cur.assignments(), ldap);
            byte[] bytes = validated(next);
            Map<String, byte[]> writes = new java.util.LinkedHashMap<>();
            if (raw.isEmpty() || !(next.equals(cur) || Arrays.equals(raw.get(), bytes))) {
                writes.put(RepoPaths.rbacYml(), bytes);
            }
            if (encryptPassword != null) {
                writes.put(RepoPaths.ldapSecret(), encryptPassword.apply(net.slavus.spaas.change.Recipients.read(g)));
            }
            if (writes.isEmpty()) {
                return Optional.<String>empty();
            }
            String c = CommitPush.run(CommitSource.GUI, g, oldHead, writes, Set.of(), LDAP_MESSAGE, author);
            try {
                flags.setIfAbsent(AuthFlags.RBAC_BOOTSTRAPPED, c);
            } catch (RuntimeException e) {
                LOG.warnf("Zastavica %s nije upisana: %s", AuthFlags.RBAC_BOOTSTRAPPED, e.getMessage());
            }
            return Optional.of(c);
        });
        commit.ifPresent(this::fire);
        return commit.orElse(expectedHead);
    }

    /** Dohvat s remotea pod RepoLockom; razišla grana (push pukao nakon commita) vraća se na remote. */
    String syncLocked(GitStore g) {
        SyncResult sync = g.fetchAndFastForward();
        if (sync.diverged()) {
            SyncResult reset = g.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
        }
        return g.head();
    }

    /** Commit i push pod RepoLockom (bez događaja); {@code rbac.yml} od sada postoji ({@link AuthFlags}). */
    String commitLocked(GitStore g, String oldHead, byte[] bytes, CommitSource source, String author,
            String message) {
        String commit = CommitPush.run(source, g, oldHead, Map.of(RepoPaths.rbacYml(), bytes), Set.of(), message,
                author);
        try {
            flags.setIfAbsent(AuthFlags.RBAC_BOOTSTRAPPED, commit);
        } catch (RuntimeException e) {
            // RbacState je postavlja i sama čim vidi datoteku
            LOG.warnf("Zastavica %s nije upisana: %s", AuthFlags.RBAC_BOOTSTRAPPED, e.getMessage());
        }
        return commit;
    }

    /** {@link RbacChanged} nakon otpuštanja RepoLocka; greška slušatelja ne poništava spremljeni commit. */
    void fire(String commit) {
        RbacChanged e = new RbacChanged(commit);
        try {
            if (fixedEvents != null) {
                fixedEvents.accept(e);
            } else {
                events.fire(e);
            }
        } catch (RuntimeException ex) {
            LOG.warnf(ex, "Slušatelj promjene rbac.yml nije uspio");
        }
    }

    /**
     * Zapis konfiguracije koji prolazi iste provjere kao čitanje ({@link RbacYaml#parse}); uz to breakglass ni u kojem
     * obliku slova nema dodjele.
     *
     * @throws ValidationException 422 {@value #INVALID}
     */
    static byte[] validated(RbacConfig next) {
        for (Assignment a : next.assignments()) {
            if (a == null || Breakglass.isName(a.user())) {
                throw invalid("Račun breakglass ne može imati dodjele u rbac.yml");
            }
        }
        try {
            byte[] bytes = RbacYaml.write(next);
            RbacYaml.parse(bytes);
            return bytes;
        } catch (RbacInvalidException | IllegalArgumentException | NullPointerException e) {
            throw invalid(e.getMessage() == null ? "rbac.yml nije ispravan" : e.getMessage());
        }
    }

    private static ValidationException invalid(String message) {
        return new ValidationException(List.of(new Violation(INVALID, null, message)));
    }

    private static RbacConfig parse(Optional<byte[]> raw) {
        return raw.isEmpty() ? RbacConfig.empty() : RbacYaml.parse(raw.get());
    }

    private static RbacConfig parseOrNull(Optional<byte[]> raw) {
        try {
            return parse(raw);
        } catch (RbacInvalidException e) {
            return null;
        }
    }
}
