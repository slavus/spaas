package net.slavus.spaas.provision;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.slavus.spaas.adopt.HardeningStore;
import net.slavus.spaas.adopt.NodeHardening;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.NodeRemoved;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Odstupanje noda od profila (spec 13). Svakih 6 h, za svaki node, suha proba skripte pripreme
 * ({@code --check}; nikad primjena) i zapis rezultata u {@code node_profile_drift}:
 * <ul>
 *   <li>node sa skriptom u gitu: ako se {@code /etc/spaas/bootstrap.sha256} (sažetak zadnje primijenjene skripte)
 *       razlikuje od sažetka {@code bootstrap/<n>.sh}, skripta iz gita se prvo uploada u {@value #SCRIPT}</li>
 *   <li>preuzeti server bez skripte u gitu: skripta se iscrtava samo za provjeru
 *       ({@code allowAdopted}; vatrozid odgođen, pa bez koraka firewall) i uploada u {@value #CHECK_SCRIPT}, ne na
 *       mjesto skripte pripreme, da se ne može slučajno pokrenuti cijela</li>
 *   <li>izlaz 0: u skladu; izlaz {@value BootstrapRenderer#CHECK_DIFF_EXIT}: JSON stavke razlika. Stanje
 *       ({@link Status#state()}): {@value #DRIFT} ako postoji stvarna razlika; {@value #SCRIPT_PENDING} ako se
 *       razlikuje samo sažetak skripte (stavka koraka {@code bootstrap}: stanje noda je u skladu, ali cijela skripta iz
 *       gita još nije pokrenuta, npr. nakon promjene ključeva klastera koje je kontroler već upisao); inače
 *       {@value #IN_SYNC}. Preskočene stavke (kontejner) i stavke koraka koje je preuzeti server u postupnom
 *       ojačavanju izričito preskočio ({@link HardeningStore}; {@code accepted}) nisu odstupanje</li>
 *   <li>nedostupan node ili greška skripte: stanje {@value #UNKNOWN}, {@code in_sync} NULL s razlogom, nikad "u
 *       skladu"</li>
 * </ul>
 * Skripta samo za provjeru ({@value #CHECK_SCRIPT}) se nakon provjere briše. Zastarjela skripta iz gita
 * ({@link StaleScript}: oznaka {@code scriptStale} ili opozvani ključ u bloku) se ne uploada ni za provjeru ni za
 * primjenu.
 * Provjera i ponovna primjena drže zajedničku bravu noda ({@link NodeOps}); zakazana provjera preskače node na kojem
 * radi druga operacija (pokušava opet u sljedećem terminu).
 *
 * <p>Ponovna primjena ({@link #startApply}) je samo za node iz čarobnjaka ({@code origin: spaas}): skripta iz gita,
 * korak SSHD kroz {@link SshdHardening} (reload, nova sesija, povratak; nikad slijepi reload), pa cijela skripta i
 * provjera. Vatrozid poštuje {@code firewallPolicy} (za {@code deferred} skripta nema koraka firewall). Preuzeti
 * server ide kroz postupno ojačavanje (revizija vatrozida, Docker i SELinux).
 */
@ApplicationScoped
public class ProfileDriftService implements NodeRemoved {

    public static final String SCRIPT = ProvisionService.SCRIPT;
    /** Skripta samo za provjeru preuzetog servera bez skripte u gitu. */
    public static final String CHECK_SCRIPT = "/etc/spaas/bootstrap-check.sh";
    public static final String SHA_FILE = "/etc/spaas/bootstrap.sha256";
    static final String STEP_SUMMARY = "bootstrap";
    public static final String IN_SYNC = "in-sync";
    public static final String DRIFT = "drift";
    public static final String SCRIPT_PENDING = "script-pending";
    public static final String UNKNOWN = "unknown";
    /** Korak postupnog ojačavanja ({@link NodeHardening.Step}) → korak skripte koji preskakanje isključuje. */
    private static final Map<String, String> HARDENING_STEPS = Map.of("keys", "keys", "fail2ban", "fail2ban",
            "password-off", "sshd", "firewall-deny", "firewall");
    private static final Duration CHECK_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration SHORT = Duration.ofSeconds(60);
    private static final Duration FULL_RUN = Duration.ofMinutes(60);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(ProfileDriftService.class);

    /**
     * Stavka razlike iz {@code --check}. {@code accepted}: korak koji je preuzeti server u postupnom ojačavanju
     * izričito preskočio (nije odstupanje).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(String step, String item, String want, String have, boolean skipped, boolean accepted) {

        Item accept() {
            return new Item(step, item, want, have, skipped, true);
        }

        /** Stvarna razlika (ne sažetak skripte, ne preskočena ni prihvaćena). */
        public boolean drift() {
            return !skipped && !accepted && !STEP_SUMMARY.equals(step);
        }

        /**
         * Prihvaćena u {@code driftAccepted} noda: isti korak, stavka i vrijednost na nodeu, a korak nije sigurnosni
         * ({@link #SECURITY_STEPS}; takav zapis u yml-u se ne poštuje).
         */
        public boolean acceptedBy(List<NodeConfig.AcceptedItem> accepted) {
            if (accepted == null || isSecurity(step, item)) return false;
            return accepted.stream().anyMatch(a -> java.util.Objects.equals(a.step(), step)
                    && java.util.Objects.equals(a.item(), item) && java.util.Objects.equals(a.have(), have));
        }
    }

    /**
     * Koraci čije se odstupanje nikad ne prihvaća u git (samo pregazi): pristup nodeu i njegova zaštita. Postupno
     * ojačavanje preuzetog servera ih i dalje smije izričito preskočiti ({@link HardeningStore}).
     */
    public static final java.util.Set<String> SECURITY_STEPS = java.util.Set.of("sshd", "firewall", "fail2ban",
            "keys", "selinux", "spaas_dirs", "wireguard", "repos", STEP_SUMMARY);

    /**
     * Sigurnosne stavke koraka {@code system}: automatska sigurnosna ažuriranja (unattended-upgrades, dnf-automatic)
     * i opcije montiranja osnovne putanje (nosuid, nodev, noexec).
     */
    private static final java.util.regex.Pattern SECURITY_SYSTEM_ITEM = java.util.regex.Pattern.compile(
            "auto-upgrades|unattended-upgrades|/etc/dnf/automatic\\.conf|dnf-automatic|^(mount|fstab) ");

    /** Stavka čije se odstupanje nikad ne prihvaća u git (samo pregazi). */
    public static boolean isSecurity(String step, String item) {
        if (SECURITY_STEPS.contains(step)) return true;
        return "system".equals(step) && item != null && SECURITY_SYSTEM_ITEM.matcher(item).find();
    }

    /**
     * Zadnja provjera. {@code state}: {@value #IN_SYNC}, {@value #DRIFT}, {@value #SCRIPT_PENDING} ili
     * {@value #UNKNOWN} (provjere još nije bilo ili nije uspjela: {@code error}, npr. "nedostupan: ..."). {@code inSync}
     * je true samo za {@value #IN_SYNC}, null za {@value #UNKNOWN}. {@code scriptPending}: cijela skripta iz gita još
     * nije primijenjena. {@code items}: razlike iz zadnje uspjele provjere.
     */
    public record Status(String state, Boolean inSync, boolean scriptPending, String checkedAt, List<Item> items,
            String error) {

        static Status of(List<Item> items, String checkedAt) {
            boolean drift = items.stream().anyMatch(Item::drift);
            boolean pending = items.stream().anyMatch(i -> STEP_SUMMARY.equals(i.step()));
            String state = drift ? DRIFT : pending ? SCRIPT_PENDING : IN_SYNC;
            return new Status(state, IN_SYNC.equals(state), pending, checkedAt, items, null);
        }

        /** Kao {@link #of(List, String)}; stavke prihvaćene u {@code driftAccepted} noda nisu odstupanje. */
        public static Status of(List<Item> items, String checkedAt, List<NodeConfig.AcceptedItem> accepted) {
            return of(markAccepted(items, accepted), checkedAt);
        }

        static Status unknown(String checkedAt, List<Item> items, String error) {
            return new Status(UNKNOWN, null, false, checkedAt, items, error);
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final DataSource ds;
    private final NodeOps ops;
    private final Supplier<String> controlKey;
    /** Retci ključeva korisnika koji smiju biti u bloku spaas; prazno kad se ne zna (tada se ne uspoređuju). */
    Supplier<Optional<java.util.Set<String>>> allowedUserLines = Optional::empty;
    /** Skripta je zamijenila blok spaas (ključevi korisnika se vraćaju). */
    java.util.function.Consumer<String> scriptRan = n -> {};
    /** Upis ključeva korisnika na nodeove čeka ili traje (tada odstupanje ključeva nije stvarno). */
    java.util.function.BooleanSupplier userKeysPending = () -> false;

    @Inject
    void setClusterKeys(jakarta.enterprise.inject.Instance<ClusterKeys> keys) {
        this.userKeysPending = () -> keys.isResolvable() && keys.get().redeployPending();
    }

    @Inject
    void setUserKeys(jakarta.enterprise.inject.Instance<UserSshKeys> keys) {
        this.allowedUserLines = () -> keys.isResolvable() ? keys.get().allowedLines() : Optional.empty();
        this.scriptRan = n -> {
            if (keys.isResolvable()) keys.get().scriptRan(n);
        };
    }

    /**
     * Provjera skripte ne gleda retke {@code spaas-user:*} u bloku (upisuje ih kontroler). Ovdje se uspoređuju s
     * očekivanima: redak korisnika koji ne smije biti na nodeu (ili nije oblika koji upisuje spaas) je odstupanje
     * koraka keys. Redak koji nedostaje nije odstupanje (vraća ga sljedeći upis ključeva).
     */
    List<Item> userKeyDrift(NodeExecutor ex) {
        // promjena ključeva/prava čeka upis na nodeove: kratko odstupanje nije drift
        if (userKeysPending.getAsBoolean()) return List.of();
        Optional<java.util.Set<String>> allowed = allowedUserLines.get();
        if (allowed.isEmpty()) return List.of();
        String current;
        List<String> lines;
        try {
            current = ex.read(net.slavus.spaas.adopt.AuthorizedKeysBlock.PATH)
                    .map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
            lines = net.slavus.spaas.adopt.AuthorizedKeysBlock.rawUserLines(current);
        } catch (RuntimeException e) {
            return List.of();
        }
        List<Item> out = new ArrayList<>();
        for (String l : lines) {
            if (allowed.get().contains(l)) continue;
            String[] t = l.split("\\s+");
            String fp = ClusterKeys.fingerprintOrNull(l);
            out.add(new Item("keys", net.slavus.spaas.adopt.AuthorizedKeysBlock.PATH + " " + t[t.length - 1],
                    "nema (ključ korisnika bez prava na nodeu)", "ključ korisnika" + (fp == null ? "" : " " + fp),
                    false, false));
        }
        return out;
    }
    private final boolean enabled;
    private final HardeningStore hardening;

    @Inject
    public ProfileDriftService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, executors, jobs, audit, ds, ops,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " " + ClusterKeys.CONTROL,
                net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
    }

    public ProfileDriftService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, Supplier<String> controlKey) {
        this(git, executors, jobs, audit, ds, ops, controlKey, true);
    }

    private ProfileDriftService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, DataSource ds,
            NodeOps ops, Supplier<String> controlKey, boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.ds = ds;
        this.ops = ops;
        this.controlKey = controlKey;
        this.enabled = enabled;
        this.hardening = new HardeningStore(ds);
    }

    @Scheduled(cron = "0 17 */6 * * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (!enabled) return;
        try {
            checkAll();
        } catch (RuntimeException e) {
            LOG.warnf(e, "Provjera odstupanja od profila nije uspjela");
        }
    }

    // ---- provjera ----

    /**
     * Provjera svih nodeova (zakazana): node na kojem radi druga operacija se preskače. Vraća rezultate provjerenih.
     */
    public Map<String, Status> checkAll() {
        Map<String, Status> out = new LinkedHashMap<>();
        for (String node : nodeNames()) {
            try {
                ops.claim(node, "provjera profila");
            } catch (IllegalArgumentException e) {
                LOG.infof("Provjera profila noda %s preskočena: %s", node, e.getMessage());
                continue;
            }
            try {
                out.put(node, check(node));
            } finally {
                ops.release(node);
            }
        }
        return out;
    }

    /** Provjera jednog noda i zapis rezultata; ne uzima bravu (pozivatelj je drži). Nikad ne baca zbog noda. */
    Status check(String node) {
        return check(node, line -> { });
    }

    private Status check(String name, Consumer<String> log) {
        Status previous = status(name);
        Status result;
        try {
            result = runCheck(name, log);
        } catch (NodeUnavailable e) {
            result = Status.unknown(now(), previous.items(), "nedostupan: " + e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnf("Provjera profila noda %s nije uspjela: %s", name, e.getMessage());
            result = Status.unknown(now(), previous.items(), "provjera nije uspjela: " + message(e));
        }
        synchronized (statusLock) {
            // prihvaćanje (driftAccepted) za vrijeme provjere: oznake iz gita u trenutku zapisa, ne s početka provjere
            result = withAccepted(result, currentAccepted(name));
            store(name, result);
        }
        return result;
    }

    /** Zapis stanja provjere i {@link #markAccepted} ne preklapaju se (redoslijed brava: ova pa RepoLock). */
    private final Object statusLock = new Object();

    private List<NodeConfig.AcceptedItem> currentAccepted(String name) {
        try {
            NodeConfig n = RepoLock.run(() -> ClusterState.load(git).nodes().get(name));
            return n == null ? List.of() : n.driftAccepted();
        } catch (RuntimeException e) {
            LOG.debugf("driftAccepted noda %s nije pročitan: %s", name, e.getMessage());
            return List.of();
        }
    }

    private static Status withAccepted(Status s, List<NodeConfig.AcceptedItem> accepted) {
        if (accepted == null || accepted.isEmpty()) return s;
        return UNKNOWN.equals(s.state()) ? Status.unknown(s.checkedAt(), markAccepted(s.items(), accepted), s.error())
                : Status.of(s.items(), s.checkedAt(), accepted);
    }

    /** Spajanje na node nije uspjelo. */
    private static final class NodeUnavailable extends RuntimeException {
        NodeUnavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private Status runCheck(String name, Consumer<String> log) {
        record Source(ClusterState state, NodeConfig node, byte[] script) {}
        Source src = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            NodeConfig node = state.nodes().get(name);
            if (node == null) throw new NotFoundException("Node ne postoji: " + name);
            byte[] script = git.read(RepoPaths.bootstrapScript(name)).orElse(null);
            // ni --check: skripta ostaje na nodeu i admin je može pokrenuti ručno
            if (script != null) StaleScript.require(name, node, script, ClusterKeys.revoked(git));
            return new Source(state, node, script);
        });
        NodeExecutor ex;
        try {
            ex = executors.forNode(name);
        } catch (RuntimeException e) {
            throw new NodeUnavailable(message(e), e);
        }
        try (ex) {
            String path;
            byte[] script;
            if (src.script() != null) {
                path = SCRIPT;
                script = src.script();
                String want = sha256(script);
                String have = ex.read(SHA_FILE).map(b -> new String(b, StandardCharsets.UTF_8).strip()).orElse("");
                if (!want.equals(have)) {
                    upload(ex, path, script);
                    log.accept("skripta iz gita je novija od primijenjene; uploadana u " + path);
                }
            } else {
                // preuzeti server bez skripte u gitu: iscrtava se samo za provjeru (vatrozid odgođen)
                Distro.Family family = src.node().os() != null && src.node().os().family() != null
                        ? Distro.family(src.node()) : osFamily(ex);
                List<String> keys = ClusterKeys.authorizedKeys(git, controlKey.get());
                script = RepoLock.run(() -> BootstrapRenderer.forNode(src.state(), src.node(), family, keys, true))
                        .getBytes(StandardCharsets.UTF_8);
                path = CHECK_SCRIPT;
                upload(ex, path, script);
            }
            ExecResult r;
            try {
                r = ex.exec("bash " + path + " --check", CHECK_TIMEOUT);
            } finally {
                if (CHECK_SCRIPT.equals(path)) {
                    ExecResult rm = ex.exec("rm -f " + CHECK_SCRIPT, SHORT);
                    if (!rm.ok()) LOG.warnf("%s na %s nije obrisan: %s", CHECK_SCRIPT, name, rm.stderr().strip());
                }
            }
            if (r.exitCode() != 0 && r.exitCode() != BootstrapRenderer.CHECK_DIFF_EXIT) {
                throw new IllegalStateException("skripta je vratila " + r.exitCode() + ": " + SshdHardening.tail(r));
            }
            List<Item> items = new ArrayList<>(parse(r.stdout()));
            items.addAll(userKeyDrift(ex));
            if (!src.node().provisionedBySpaas()) items = acceptSkipped(name, items);
            return Status.of(items, now(), src.node().driftAccepted());
        }
    }

    /** Prihvaćena odstupanja na nodeu za skriptu pripreme (ne vraća ih primjena). */
    public static final String ACCEPTED_FILE = "/etc/spaas/drift-accepted.tsv";

    /** Redak po stavci: korak, stavka i vrijednost odvojeni tabulatorom; stavka s tabulatorom ili prijelomom se preskače. */
    static byte[] acceptedTsv(List<NodeConfig.AcceptedItem> accepted) {
        StringBuilder sb = new StringBuilder();
        for (NodeConfig.AcceptedItem a : accepted) {
            String line = a.step() + "\t" + a.item() + "\t" + (a.have() == null ? "" : a.have());
            if (line.chars().filter(c -> c == '\t').count() != 2 || line.contains("\n") || line.contains("\r")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Stavke iz {@code driftAccepted} označene kao prihvaćene (ostale nepromijenjene). */
    static List<Item> markAccepted(List<Item> items, List<NodeConfig.AcceptedItem> accepted) {
        if (accepted == null || accepted.isEmpty()) return items;
        return items.stream().map(i -> !i.accepted() && i.acceptedBy(accepted) ? i.accept() : i).toList();
    }

    /**
     * Nakon prihvaćanja odstupanja u git (drift noda): zadnja provjera se ponovno zapisuje sa stavkama iz
     * {@code accepted} označenima kao prihvaćene, bez nove SSH provjere. Provjera koja nije uspjela ostaje takva.
     */
    public Status markAccepted(String node, List<NodeConfig.AcceptedItem> accepted) {
        synchronized (statusLock) {
            Status s = status(node);
            if (s.checkedAt() == null) return s;
            Status marked = withAccepted(s, accepted);
            store(node, marked);
            return marked;
        }
    }

    /** Stavke koraka koje je preuzeti server u postupnom ojačavanju izričito preskočio su prihvaćene. */
    private List<Item> acceptSkipped(String node, List<Item> items) {
        java.util.Set<String> skipped = new java.util.HashSet<>();
        hardening.all(node).forEach((step, row) -> {
            if (NodeHardening.SKIPPED.equals(row.state()) && HARDENING_STEPS.containsKey(step)) {
                skipped.add(HARDENING_STEPS.get(step));
            }
        });
        if (skipped.isEmpty()) return items;
        return items.stream().map(i -> skipped.contains(i.step()) ? i.accept() : i).toList();
    }

    private static void upload(NodeExecutor ex, String path, byte[] script) {
        ExecResult mk = ex.exec("mkdir -p /etc/spaas && chmod 700 /etc/spaas", SHORT);
        if (!mk.ok()) throw new IllegalStateException("/etc/spaas nije stvoren: " + mk.stderr().strip());
        ex.write(path, script, "700");
    }

    private static Distro.Family osFamily(NodeExecutor ex) {
        ExecResult os = ex.exec("cat /etc/os-release", SHORT);
        if (!os.ok()) throw new IllegalStateException("/etc/os-release nije pročitan: " + os.stderr().strip());
        return Distro.parse(os.stdout()).family();
    }

    static List<Item> parse(String stdout) {
        List<Item> out = new ArrayList<>();
        for (String line : stdout.split("\n")) {
            String l = line.strip();
            if (!l.startsWith("{")) continue;
            try {
                Item i = JSON.readValue(l, Item.class);
                if (i.step() != null) out.add(i);
            } catch (JsonProcessingException e) {
                LOG.debugf("Redak --check nije JSON: %s", l);
            }
        }
        return out;
    }

    // ---- poslovi ----

    /** Suha proba na jednom nodeu kao posao: {@code {jobId}}. */
    public String startCheck(String name, String user) {
        requireNode(name);
        ops.claim(name, "provjera profila");
        try {
            return jobs.start("Provjera profila noda " + name, user, job -> {
                try {
                    checkStep(job, name);
                } finally {
                    ops.release(name);
                }
            });
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
    }

    /** Suha proba na svim nodeovima kao posao, korak po nodeu; zauzeti node je neuspio korak. */
    public String startCheckAll(String user) {
        List<String> nodes = nodeNames();
        return jobs.start("Provjera profila svih nodeova", user, job -> {
            for (String n : nodes) {
                try {
                    ops.claim(n, "provjera profila");
                } catch (IllegalArgumentException e) {
                    job.step("Provjera profila: " + n).fail("preskočeno: " + e.getMessage());
                    continue;
                }
                try {
                    checkStep(job, n);
                } finally {
                    ops.release(n);
                }
            }
        });
    }

    private void checkStep(Job job, String name) {
        JobStep step = job.step("Provjera profila: " + name);
        Status s = check(name, job::log);
        if (UNKNOWN.equals(s.state())) {
            step.fail(s.error());
        } else {
            s.items().forEach(i -> job.log(name + ": " + i.step() + " " + i.item() + ": " + i.have() + " → "
                    + i.want()));
            step.ok(summary(s));
        }
    }

    private static String summary(Status s) {
        return switch (s.state()) {
            case DRIFT -> "odstupa od profila: " + s.items().stream().filter(Item::drift).count() + " razlika";
            case SCRIPT_PENDING -> "stanje je u skladu s profilom, ali skripta iz gita još nije primijenjena";
            default -> "u skladu s profilom";
        };
    }

    /**
     * Ponovna primjena profila na node iz čarobnjaka kao posao: skripta iz gita, sshd preko {@link SshdHardening},
     * cijela skripta i provjera.
     */
    public String startApply(String name, String user) {
        return startApply(name, user, null);
    }

    /**
     * Kao {@link #startApply(String, String)}; {@code after} (ako nije null) radi u istom poslu nakon primjene, dok
     * posao još drži node ({@link NodeOps#asOwner}), npr. ponovna instalacija generiranih datoteka backupa (drift noda).
     */
    public String startApply(String name, String user, Consumer<Job> after) {
        NodeConfig node = requireNode(name);
        if (!node.provisionedBySpaas()) {
            throw new IllegalArgumentException("Node " + name + " je preuzeti server; profil se na njega primjenjuje "
                    + "kroz postupno ojačavanje (korak profile, uz reviziju vatrozida, Dockera i SELinuxa)");
        }
        RepoLock.run(() -> {
            byte[] script = git.read(RepoPaths.bootstrapScript(name)).orElseThrow(() -> new IllegalArgumentException(
                    "Node " + name + " nema skriptu " + RepoPaths.bootstrapScript(name) + " u repou"));
            StaleScript.require(name, node, script, ClusterKeys.revoked(git));
        });
        ops.claim(name, "ponovna primjena profila");
        try {
            String id = jobs.start("Ponovna primjena profila na " + name, user, job -> {
                try {
                    apply(job, name, user);
                    if (after != null) ops.asOwner(name, () -> after.accept(job));
                } finally {
                    ops.release(name);
                }
                // skripta je zamijenila blok spaas: ključevi korisnika se vraćaju odmah (nakon brave noda)
                scriptRan.accept(name);
            });
            audit.record(user, "ponovna primjena profila", name);
            return id;
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
    }

    private void apply(Job job, String name, String user) {
        record Source(byte[] script, Map<String, String> sshd, List<NodeConfig.AcceptedItem> accepted) {}
        Source src;
        JobStep upload = job.step("Skripta iz gita na nodeu (" + SCRIPT + ")");
        try {
            src = RepoLock.run(() -> {
                git.fetchAndFastForward();
                ClusterState state = ClusterState.load(git);
                NodeConfig node = state.nodes().get(name);
                if (node == null) throw new IllegalStateException("Node " + name + " više nije u repou");
                byte[] script = git.read(RepoPaths.bootstrapScript(name)).orElseThrow(() -> new IllegalStateException(
                        RepoPaths.bootstrapScript(name) + " nije u repou"));
                StaleScript.require(name, node, script, ClusterKeys.revoked(git));
                Profile p = ProfileStore.forNode(state, node);
                List<NodeConfig.AcceptedItem> accepted = node.driftAccepted() == null ? List.of()
                        : node.driftAccepted().stream().filter(a -> !isSecurity(a.step(), a.item())).toList();
                return new Source(script, p.sshd() == null ? Map.of() : p.sshd(), accepted);
            });
            if (!src.accepted().isEmpty() && !new String(src.script(), StandardCharsets.UTF_8).contains(ACCEPTED_FILE)) {
                // stara skripta bi tiho vratila prihvaćena odstupanja
                throw new IllegalStateException(RepoPaths.bootstrapScript(name) + " ne poznaje prihvaćena odstupanja"
                        + " (driftAccepted); iscrtaj je ponovno (spremi profile noda) pa ponovi primjenu");
            }
            try (NodeExecutor ex = executors.forNode(name)) {
                upload(ex, SCRIPT, src.script());
                // prihvaćena odstupanja ostaju: skripta ih ne vraća (prazna datoteka briše stare)
                ex.write(ACCEPTED_FILE, acceptedTsv(src.accepted()), "600");
            }
            upload.ok(src.script().length + " B" + (src.accepted().isEmpty() ? ""
                    : ", prihvaćena odstupanja ostaju: " + src.accepted().size()));
        } catch (RuntimeException e) {
            upload.fail(message(e));
            return;
        }
        JobStep sshd = job.step("Ojačavanje sshd-a (reload, nova sesija)");
        try (NodeExecutor old = executors.forNode(name)) {
            SshdHardening.apply(old, () -> executors.forNode(name), ProvisionSteps.stepCommand(BootstrapStep.SSHD),
                    src.sshd(), job::log);
            sshd.ok("drop-in " + SshdHardening.DROPIN + ", nova sesija radi");
        } catch (RuntimeException e) {
            sshd.fail(message(e));
            return;
        }
        JobStep full = job.step("Cijela skripta");
        try (NodeExecutor ex = executors.forNode(name)) {
            ExecResult r = ex.exec(ProvisionSteps.stepCommand(null), FULL_RUN);
            String out = (r.stdout() + "\n" + r.stderr()).strip();
            if (!out.isEmpty()) job.log(out);
            if (!r.ok()) {
                full.fail("izlaz " + r.exitCode() + ": " + SshdHardening.tail(r));
                return;
            }
            full.ok("svi koraci bez greške");
        } catch (RuntimeException e) {
            full.fail(message(e));
            return;
        }
        // skripta mijenja ključeve, vatrozid i fail2ban: kontroler se mora moći ponovno prijaviti
        JobStep session = job.step("Nova SSH sesija nakon skripte");
        try (NodeExecutor fresh = executors.forNode(name)) {
            ExecResult t = fresh.exec("true", SHORT);
            if (!t.ok()) throw new IllegalStateException("naredba u novoj sesiji vratila je " + t.exitCode());
            session.ok("nova SSH sesija radi");
        } catch (RuntimeException e) {
            session.fail("nova SSH sesija nakon cijele skripte nije uspjela: " + message(e)
                    + "; provjeri pristup nodeu (postojeće sesije i konzola)");
            return;
        }
        checkStep(job, name);
    }

    // ---- stanje i pažnja ----

    public Status status(String node) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT checked_at, state, items_json, error "
                        + "FROM node_profile_drift WHERE node = ?")) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Status.unknown(null, List.of(), null);
                List<Item> items = JSON.readValue(rs.getString(3), new TypeReference<List<Item>>() {});
                return UNKNOWN.equals(rs.getString(2)) ? Status.unknown(rs.getString(1), items, rs.getString(4))
                        : Status.of(items, rs.getString(1));
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Čitanje stanja profila noda " + node + " nije uspjelo", e);
        }
    }

    /**
     * Pažnja: node odstupa od profila (warn), zadnja provjera nije uspjela (warn, npr. nedostupan) ili skripta iz gita
     * još nije primijenjena (info).
     */
    public List<NodeAttention.Issue> attention(String node) {
        Status s = status(node);
        if (s.checkedAt() == null) return List.of();
        return switch (s.state()) {
            case UNKNOWN -> List.of(new NodeAttention.Issue("profile-check-failed", "warn",
                    "provjera profila nije uspjela: " + s.error()));
            case DRIFT -> List.of(new NodeAttention.Issue("profile-drift", "warn", "node " + summary(s)));
            case SCRIPT_PENDING -> List.of(new NodeAttention.Issue("script-pending", "info",
                    "skripta iz gita još nije primijenjena (stanje noda je u skladu s profilom)"));
            default -> List.of();
        };
    }

    /** Uklonjeni node: zadnja provjera profila se briše. */
    @Override
    public void forget(String node) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM node_profile_drift WHERE node = ?")) {
            ps.setString(1, node);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Brisanje stanja profila noda " + node + " nije uspjelo", e);
        }
    }

    private void store(String node, Status s) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO node_profile_drift(node, checked_at, "
                        + "state, items_json, error) VALUES (?,?,?,?,?)")) {
            ps.setString(1, node);
            ps.setString(2, s.checkedAt());
            ps.setString(3, s.state());
            ps.setString(4, JSON.writeValueAsString(s.items()));
            ps.setString(5, s.error());
            ps.executeUpdate();
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Zapis stanja profila noda " + node + " nije uspio", e);
        }
    }

    // ---- pomoćno ----

    private List<String> nodeNames() {
        return RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()));
    }

    /** Node iz repoa; neispravno ime 422, nepostojeći node 404. */
    public NodeConfig requireNode(String name) {
        ServiceName.validate(name);
        NodeConfig node = RepoLock.run(() -> ClusterState.load(git).nodes().get(name));
        if (node == null) throw new NotFoundException("Node ne postoji: " + name);
        return node;
    }

    static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
