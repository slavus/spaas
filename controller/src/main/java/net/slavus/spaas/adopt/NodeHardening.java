package net.slavus.spaas.adopt;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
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
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.provision.BootstrapRenderer;
import net.slavus.spaas.provision.BootstrapStep;
import net.slavus.spaas.provision.Distro;
import net.slavus.spaas.provision.Profile;
import net.slavus.spaas.provision.ProfileStore;
import net.slavus.spaas.provision.ProvisionService;
import net.slavus.spaas.provision.SshdHardening;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Postupno ojačavanje preuzetog servera (spec 13, „Preuzimanje postojećeg servera“, korak 3). Koraci redom:
 * {@code keys}, {@code fail2ban}, {@code firewall-audit}, {@code firewall-deny}, {@code password-off},
 * {@code profile} ({@link Step}). Načela:
 * <ul>
 *   <li>ništa se ne mijenja bez izričite potvrde baš tog koraka ({@code confirm: true})</li>
 *   <li>prije promjene se promijenjene datoteke spremaju u {@code /etc/spaas/adopt-backup/<ts>-<korak>/}
 *       ({@link AdoptBackup}), a svaki korak ima povratak iz te kopije</li>
 *   <li>postojeći servisi ne smiju ostati odsječeni: vatrozid najprije ide u reviziju (samo bilježenje, dostupnost se
 *       ne mijenja), a {@code deny} tek nakon što korisnik potvrdi popis portova (Review Focus 3); nakon promjene
 *       vatrozida, sshd-a, ključeva ili profila kontroler otvara novu SSH sesiju, a ako ne uspije, stanje se vraća
 *       kroz postojeću</li>
 *   <li>nema prisilnog punog ažuriranja OS-a: skripta profila ide s {@code --skip-upgrade}</li>
 * </ul>
 *
 * <p>Skripta profila za preuzeti server ({@link BootstrapRenderer#forNode(ClusterState, NodeConfig, Distro.Family,
 * List, boolean)} s {@code allowAdopted}) nastaje tek nakon revizije, kad su potvrđeni portovi u
 * {@code nodes/<n>.yml firewallAllow}. Koraci prije toga (fail2ban, sshd) koriste skriptu koja sadrži samo svoj korak
 * ({@link BootstrapRenderer#forAdoptedSteps}) i ne može dirati vatrozid. Ključevi se upisuju izravno, u istom obliku
 * bloka kao korak KEYS skripte.
 *
 * <p>Stanje koraka (todo|done|skipped) je u SQLiteu ({@link HardeningStore}); HTTP poziv odmah vraća id posla.
 */
@ApplicationScoped
public class NodeHardening {

    public static final String TODO = "todo";
    public static final String DONE = "done";
    public static final String SKIPPED = "skipped";
    static final String STEP_SCRIPT = "/etc/spaas/adopt-step.sh";
    static final String AUDIT_NFT = "/etc/spaas/adopt-audit.nft";
    static final String AUTHORIZED_KEYS = "/root/.ssh/authorized_keys";
    static final String JAIL = "/etc/fail2ban/jail.d/spaas.local";
    static final String JAIL_D = "/etc/fail2ban/jail.d";
    static final String DAEMON_JSON = "/etc/docker/daemon.json";
    static final String FIREWALLD_CONF = "/etc/firewalld/firewalld.conf";
    static final String CLUSTER_KEYS_DIR = "cluster/ssh-keys";
    static final List<String> FIREWALL_FILES = List.of("/etc/nftables.d/spaas.nft",
            "/etc/systemd/system/spaas-firewall.service", "/etc/spaas/firewall.sha256");
    static final List<String> FIREWALLD_FILES = List.of(FIREWALLD_CONF, "/etc/firewalld/zones/spaas.xml",
            "/etc/firewalld/zones/trusted.xml");
    /** Ključevi daemon.json koji sele podatke ili mreže kontejnera (kao u skripti). */
    static final Set<String> DOCKER_DANGER = Set.of("data-root", "storage-driver", "bip", "default-address-pools",
            "hosts");
    static final String CONTAINERS = "if command -v docker >/dev/null 2>&1; then docker ps -aq; fi";
    /** AVC odbijanja od pokretanja po procesu (SELinux permissive: što bi u enforcing načinu stalo). */
    static final String AVC = "ausearch -m avc -ts boot -i 2>/dev/null | grep -oE 'comm=[^ ]+' | sort | uniq -c "
            + "| sort -rn | head -n 20";
    static final String DELETE_AUDIT_TABLE =
            "if nft list table inet spaas_audit >/dev/null 2>&1; then nft delete table inet spaas_audit; fi";
    static final String DELETE_SPAAS_TABLE =
            "if nft list table inet spaas >/dev/null 2>&1; then nft delete table inet spaas; fi";
    /** Datoteke koje skripta može dirati, a kopija ih ne sprema (tajne ili sistemski popisi korisnika). */
    private static final Set<String> NOT_BACKED_UP = Set.of("/etc/passwd", "/etc/shadow", "/etc/sudoers",
            "/etc/os-release");
    private static final Pattern WORD = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration SHORT = Duration.ofMinutes(15);
    private static final Duration LONG = Duration.ofMinutes(60);
    private static final int LOG_TAIL = 30;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(NodeHardening.class);

    /** Koraci postupnog ojačavanja (spec 13), redom. */
    public enum Step {
        KEYS("keys", "Ključevi klastera u authorized_keys", true, List.of(),
                "U /root/.ssh/authorized_keys dodaje se blok spaas (ključ spaas-control i ključevi klastera iz "
                        + "cluster/ssh-keys/). Postojeći ključevi se nikad ne brišu.",
                "Ključ koji je bio unutar starog bloka spaas, a nije među ključevima klastera, premješta se izvan "
                        + "bloka (ostaje).",
                "Nakon upisa kontroler otvara novu SSH sesiju; ako ne uspije, datoteka se vraća."),
        FAIL2BAN("fail2ban", "fail2ban", true, List.of(),
                "Instalira se paket fail2ban ako ga nema (na RHEL obitelji iz EPEL-a, koji mora već biti uključen).",
                "Jail sshd (i recidive) blokira IP adrese s previše neuspjelih prijava. Tko se prijavljuje lozinkom i "
                        + "griješi može biti blokiran; WG podmreža i adminIps iz cluster.yml su izuzeti.",
                "Postojeći jailovi u /etc/fail2ban/jail.d/ ostaju; dodaje se jail.d/spaas.local."),
        FIREWALL_AUDIT("firewall-audit", "Revizija vatrozida (samo bilježenje)", false, List.of(),
                "Samo čitanje: popis portova koje slušaju procesi (ss -lntup) i portova objavljenih za kontejnere "
                        + "(docker ps), s imenima procesa i kontejnera.",
                "Vatrozid prelazi u način bilježenja bez promjene dostupnosti: firewalld bilježi odbijene pakete "
                        + "(--set-log-denied=all) bez promjene zone; bez firewalld-a privremena nftables tablica "
                        + "spaas_audit samo bilježi nove veze i ništa ne odbacuje (ne preživi ponovno pokretanje).",
                "Bilježenje povećava količinu zapisa u journalu."),
        FIREWALL_DENY("firewall-deny", "Vatrozid: deny uz potvrđene portove", true, List.of("firewall-audit"),
                "Vatrozid prelazi na deny: otvoreni ostaju port SSH-a (stvarni portovi sshd-a), 51820/udp i portovi iz "
                        + "revizije koje potvrdiš. Ostali dolazni promet s interneta se odbija, i prema objavljenim "
                        + "portovima kontejnera.",
                "Port koji tijekom revizije nije bio u upotrebi (npr. servis koji se pokreće povremeno) bit će "
                        + "zatvoren.",
                "Na RHEL obitelji firewalld postaje uključen sa zadanom zonom spaas; ako firewalld nije radio, Docker "
                        + "se restarta (uz live-restore kontejneri rade dalje).",
                "Nakon promjene kontroler otvara novu SSH sesiju; ako ne uspije, vatrozid se vraća kroz postojeću."),
        PASSWORD_OFF("password-off", "Isključivanje prijave lozinkom", true, List.of("keys"),
                "sshd prema profilu: PasswordAuthentication no, KbdInteractiveAuthentication no, PermitRootLogin "
                        + "prohibit-password, MaxAuthTries 3. Tko se prijavljuje lozinkom (i drugi korisnici) više se "
                        + "neće moći prijaviti.",
                "Nakon reloada sshd-a otvara se nova SSH sesija; ako ne uspije, konfiguracija se vraća kroz postojeću "
                        + "sesiju."),
        PROFILE("profile", "Skripta profila (bez ažuriranja OS-a)", false,
                List.of("keys", "fail2ban", "firewall-audit", "firewall-deny", "password-off"),
                "Pokreće se skripta profila s --skip-upgrade: nema prisilnog punog ažuriranja OS-a.",
                "Mijenjaju se paketi, daemon.json (spaja se s postojećim; npr. log-driver vrijedi samo za nove "
                        + "kontejnere), sysctl, journald, vrijeme, automatska sigurnosna ažuriranja i SELinux (RHEL).",
                "Ako bi profil promijenio data-root, storage-driver, bip, default-address-pools ili hosts u "
                        + "daemon.json, a kontejneri postoje, korak se odbija.",
                "SELinux u načinu permissive prelazi u enforcing nakon sljedećeg ponovnog pokretanja; servisi bez "
                        + "ispravnih oznaka tada mogu stati. Traži zasebnu potvrdu (confirmSelinux).",
                "Koraci koje si preskočio (ključevi, fail2ban, vatrozid, lozinka) skripta ne izvodi.");

        final String id;
        final String title;
        final boolean skippable;
        final List<String> requires;
        final List<String> risks;

        Step(String id, String title, boolean skippable, List<String> requires, String... risks) {
            this.id = id;
            this.title = title;
            this.skippable = skippable;
            this.requires = requires;
            this.risks = List.of(risks);
        }

        public String id() {
            return id;
        }

        static Step of(String id) {
            for (Step s : values()) {
                if (s.id.equals(id)) return s;
            }
            throw new NotFoundException("Nepoznat korak ojačavanja: " + id);
        }

        /** Koraci koji ovaj korak traže (povratak je moguć tek kad nijedan od njih nije napravljen). */
        List<Step> dependents() {
            return Arrays.stream(values()).filter(s -> s.requires.contains(id)).toList();
        }
    }

    /**
     * Tijelo POST zahtjeva. {@code confirm}: izričita potvrda koraka (i povratka). {@code ports}: za
     * {@code firewall-deny} potvrđeni portovi iz revizije ({@code port/tcp|udp}). {@code confirmSelinux}: za
     * {@code profile} potvrda prijelaza SELinuxa iz permissive u enforcing.
     */
    public record StepRequest(Boolean confirm, List<String> ports, Boolean confirmSelinux) {}

    /**
     * Korak za GUI. {@code ready}: korak se sad može pokrenuti; inače {@code blockedBy} kaže zašto. {@code audit}:
     * rezultat revizije (samo {@code firewall-audit}); {@code allowed}: dopušteni portovi (samo {@code firewall-deny}).
     */
    public record StepView(String id, String title, String state, List<String> risks, List<String> requires,
            boolean skippable, boolean ready, String blockedBy, String backup, String detail, String updatedAt,
            List<FirewallAudit.Port> audit, List<String> allowed) {}

    public record HardeningView(String node, List<StepView> steps) {}

    /** Rezultat koraka: direktorij kopije (null ako ništa nije mijenjano), sažetak i JSON za SQLite. */
    private record Outcome(String backup, String detail, String data) {}

    /** Promjena nije uspjela, a stanje je vraćeno iz kopije. */
    private static final class RolledBack extends RuntimeException {
        RolledBack(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Posao jednog koraka na jednom nodeu. */
    private static final class Run {
        final Job job;
        final String name;
        final String user;
        NodeConfig node;
        Distro.Family family;

        Run(Job job, String name, String user) {
            this.job = job;
            this.name = name;
            this.user = user;
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final HardeningStore store;
    private final Supplier<String> controlKey;
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    @Inject
    public NodeHardening(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, HardeningStore store,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, audit, store,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " spaas-control");
    }

    /** {@code controlKey}: redak javnog ključa kontrolera za authorized_keys. */
    public NodeHardening(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, HardeningStore store,
            Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.store = store;
        this.controlKey = controlKey;
    }

    // ---- HTTP ulazi (brzi; sve na nodeu je u poslu) ----

    /** Koraci noda sa stanjem i rizicima; ne spaja se na node. */
    public HardeningView steps(String name) {
        NodeConfig node = node(name);
        Map<String, HardeningStore.Row> rows = store.all(name);
        List<StepView> out = new ArrayList<>();
        for (Step s : Step.values()) {
            HardeningStore.Row row = rows.get(s.id);
            String state = state(rows, s);
            String blocked = node.provisionedBySpaas() ? "Node je pripremio spaas (origin: spaas); postupno "
                    + "ojačavanje je za preuzete servere" : blocker(s, rows);
            boolean rerun = s == Step.FIREWALL_AUDIT && DONE.equals(state) && !DONE.equals(state(rows,
                    Step.FIREWALL_DENY));
            boolean ready = blocked == null && (TODO.equals(state) || rerun);
            out.add(new StepView(s.id, s.title, state, s.risks, s.requires, s.skippable, ready, blocked,
                    row == null ? null : row.backup(), row == null ? null : row.detail(),
                    row == null ? null : row.updatedAt(),
                    s == Step.FIREWALL_AUDIT ? auditPorts(rows) : null,
                    s == Step.FIREWALL_DENY && row != null && DONE.equals(row.state()) ? strings(row.data()) : null));
        }
        return new HardeningView(name, out);
    }

    /** Pokreće korak kao posao; provjere (potvrda, prethodni koraci, portovi) su prije posla. Vraća id posla. */
    public String start(String name, String stepId, StepRequest req, String user) {
        Step step = Step.of(stepId);
        NodeConfig node = adoptedNode(name);
        requireConfirm(req, step, "Korak");
        Map<String, HardeningStore.Row> rows = store.all(name);
        String state = state(rows, step);
        boolean rerun = step == Step.FIREWALL_AUDIT && DONE.equals(state)
                && !DONE.equals(state(rows, Step.FIREWALL_DENY));
        if (!TODO.equals(state) && !rerun) {
            throw new IllegalArgumentException("Korak " + step.id + " je već " + (DONE.equals(state) ? "napravljen"
                    : "preskočen") + "; za ponovno pokretanje najprije ga vrati (revert)");
        }
        String blocked = blocker(step, rows);
        if (blocked != null) throw new IllegalArgumentException(blocked);
        List<String> confirmed = step == Step.FIREWALL_DENY ? confirmedPorts(req, rows) : List.of();
        claim(name);
        try {
            return jobs.start("Ojačavanje noda " + name + ": " + step.title, user, job -> {
                try {
                    runStep(new Run(job, node.name(), user), step, req, confirmed);
                } finally {
                    running.remove(name);
                }
            });
        } catch (RuntimeException e) {
            running.remove(name);
            throw e;
        }
    }

    /**
     * Povratak koraka iz njegove kopije (ili poništenje preskakanja) kao posao. Odbija se dok je napravljen korak koji
     * ovaj traži (npr. revizija dok je deny napravljen).
     */
    public String revert(String name, String stepId, StepRequest req, String user) {
        Step step = Step.of(stepId);
        NodeConfig node = adoptedNode(name);
        requireConfirm(req, step, "Povratak koraka");
        Map<String, HardeningStore.Row> rows = store.all(name);
        if (TODO.equals(state(rows, step))) {
            throw new IllegalArgumentException("Korak " + step.id + " nije napravljen ni preskočen; nema što vratiti");
        }
        for (Step d : step.dependents()) {
            if (DONE.equals(state(rows, d))) {
                throw new IllegalArgumentException("Korak " + d.id + " traži korak " + step.id + "; najprije vrati "
                        + "korak " + d.id);
            }
        }
        HardeningStore.Row row = rows.get(step.id);
        claim(name);
        try {
            return jobs.start("Povratak ojačavanja noda " + name + ": " + step.title, user, job -> {
                try {
                    runRevert(new Run(job, node.name(), user), step, row);
                } finally {
                    running.remove(name);
                }
            });
        } catch (RuntimeException e) {
            running.remove(name);
            throw e;
        }
    }

    /** Korak se preskače (bez promjene na nodeu); skripta profila ga tada ne izvodi. */
    public HardeningView skip(String name, String stepId, StepRequest req, String user) {
        Step step = Step.of(stepId);
        if (!step.skippable) {
            throw new IllegalArgumentException("Korak " + step.id + " se ne može preskočiti");
        }
        adoptedNode(name);
        requireConfirm(req, step, "Preskakanje koraka");
        if (!TODO.equals(state(store.all(name), step))) {
            throw new IllegalArgumentException("Korak " + step.id + " nije u stanju todo");
        }
        claim(name);
        try {
            store.put(name, step.id, SKIPPED, null, "preskočeno", null, user);
            audit.record(user, "ojačavanje noda: korak preskočen", name + " " + step.id);
        } finally {
            running.remove(name);
        }
        return steps(name);
    }

    // ---- provjere ----

    private NodeConfig node(String name) {
        NodeConfig node = RepoLock.run(() -> ClusterState.load(git)).nodes().get(name);
        if (node == null) throw new NotFoundException("Node ne postoji: " + name);
        return node;
    }

    private NodeConfig adoptedNode(String name) {
        NodeConfig node = node(name);
        if (node.provisionedBySpaas()) {
            throw new IllegalArgumentException("Node " + name + " je pripremio spaas (origin: spaas); postupno "
                    + "ojačavanje je za preuzete servere");
        }
        return node;
    }

    private static void requireConfirm(StepRequest req, Step step, String what) {
        if (req == null || !Boolean.TRUE.equals(req.confirm())) {
            throw new IllegalArgumentException(what + " " + step.id + " traži izričitu potvrdu (confirm: true). "
                    + "Rizici: " + String.join(" ", step.risks));
        }
    }

    private static String state(Map<String, HardeningStore.Row> rows, Step s) {
        HardeningStore.Row r = rows.get(s.id);
        return r == null ? TODO : r.state();
    }

    /** Zašto se korak još ne može pokrenuti (prethodni koraci); null ako može. */
    static String blocker(Step step, Map<String, HardeningStore.Row> rows) {
        List<String> missing = new ArrayList<>();
        for (String id : step.requires) {
            Step req = Step.of(id);
            String st = state(rows, req);
            boolean ok = switch (step) {
                // deny traži napravljenu reviziju, ne preskočenu
                case FIREWALL_DENY -> DONE.equals(st);
                // revizija nije potrebna ako je deny preskočen (skripta profila tada ne dira vatrozid)
                case PROFILE -> !TODO.equals(st) || (req == Step.FIREWALL_AUDIT
                        && SKIPPED.equals(state(rows, Step.FIREWALL_DENY)));
                default -> !TODO.equals(st);
            };
            if (!ok) missing.add(id);
        }
        if (missing.isEmpty()) return null;
        if (step == Step.FIREWALL_DENY) {
            return "Korak firewall-deny traži reviziju vatrozida (firewall-audit): najprije popis portova koje "
                    + "koriste postojeći servisi, pa potvrda portova koji ostaju otvoreni";
        }
        return "Korak " + step.id + " traži da su prethodni koraci napravljeni ili preskočeni; nedostaje: "
                + String.join(", ", missing);
    }

    /** Potvrđeni portovi za deny: moraju biti iz revizije; portovi sshd-a se dodaju uvijek. */
    private static List<String> confirmedPorts(StepRequest req, Map<String, HardeningStore.Row> rows) {
        List<FirewallAudit.Port> audited = auditPorts(rows);
        Set<String> known = new TreeSet<>();
        for (FirewallAudit.Port p : audited) known.add(p.key());
        TreeSet<String> allow = new TreeSet<>(PORT_ORDER);
        for (String p : req.ports() == null ? List.<String>of() : req.ports()) {
            if (p == null || !known.contains(p)) {
                throw new IllegalArgumentException("Port " + p + " nije u reviziji vatrozida (" + String.join(", ",
                        known) + "); ponovi reviziju ako se servis u međuvremenu promijenio");
            }
            allow.add(p);
        }
        for (FirewallAudit.Port p : audited) {
            if (p.ssh()) allow.add(p.key());
        }
        return List.copyOf(allow);
    }

    private static final Comparator<String> PORT_ORDER = Comparator
            .comparingInt((String k) -> Integer.parseInt(k.substring(0, k.indexOf('/'))))
            .thenComparing(k -> k.substring(k.indexOf('/') + 1));

    private void claim(String name) {
        if (!running.add(name)) {
            throw new IllegalArgumentException("Na nodeu " + name + " već radi korak ojačavanja");
        }
    }

    // ---- posao ----

    private void runStep(Run run, Step step, StepRequest req, List<String> confirmed) {
        JobStep s = run.job.step(step.title);
        try (NodeExecutor ex = executors.forNode(run.name)) {
            load(run, ex);
            Map<String, HardeningStore.Row> rows = store.all(run.name);
            Outcome o = switch (step) {
                case KEYS -> keys(run, ex);
                case FAIL2BAN -> fail2ban(run, ex);
                case FIREWALL_AUDIT -> firewallAudit(run, ex, rows.get(step.id));
                case FIREWALL_DENY -> firewallDeny(run, ex, confirmed);
                case PASSWORD_OFF -> passwordOff(run, ex);
                case PROFILE -> profile(run, ex, req, rows);
            };
            store.put(run.name, step.id, DONE, o.backup(), o.detail(), o.data(), run.user);
            s.ok(o.detail());
        } catch (RolledBack e) {
            run.job.rolledBack();
            s.fail(e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnf(e, "Ojačavanje noda %s: korak %s nije uspio", run.name, step.id);
            s.fail(message(e));
        }
    }

    private void runRevert(Run run, Step step, HardeningStore.Row row) {
        JobStep s = run.job.step("Povratak: " + step.title);
        try {
            String detail;
            if (row == null || SKIPPED.equals(row.state()) || row.backup() == null) {
                detail = SKIPPED.equals(row == null ? null : row.state()) ? "preskakanje poništeno"
                        : "korak nije ništa mijenjao na nodeu";
            } else {
                try (NodeExecutor ex = executors.forNode(run.name)) {
                    load(run, ex);
                    revertActions(run, ex, step, row.backup());
                }
                detail = "vraćeno iz " + row.backup();
            }
            // povratak briše i podatke koraka (revizija: popis portova; deny: dopušteni portovi)
            store.put(run.name, step.id, TODO, null, detail, null, run.user);
            s.ok(detail);
        } catch (RuntimeException e) {
            LOG.warnf(e, "Povratak ojačavanja noda %s (%s) nije uspio", run.name, step.id);
            s.fail(message(e));
        }
    }

    /** Node iz repoa (svježe) i obitelj distribucije ({@code os.family}, inače {@code /etc/os-release}). */
    private void load(Run run, NodeExecutor ex) {
        run.node = RepoLock.run(() -> {
            git.fetchAndFastForward();
            NodeConfig n = ClusterState.load(git).nodes().get(run.name);
            if (n == null) throw new IllegalStateException("Node " + run.name + " više nije u repou");
            return n;
        });
        if (run.node.os() != null && run.node.os().family() != null) {
            run.family = Distro.family(run.node);
        } else {
            ExecResult os = ex.exec("cat /etc/os-release", TIMEOUT);
            if (!os.ok()) throw new IllegalStateException("/etc/os-release nije pročitan: " + os.stderr().strip());
            run.family = Distro.parse(os.stdout()).family();
        }
    }

    /**
     * Promjena nakon kopije {@code backup}; ako ne uspije, stanje se vraća iz kopije (kroz postojeću sesiju {@code ex})
     * i baca {@link RolledBack}.
     */
    private void changeOrRollback(Run run, NodeExecutor ex, Step step, String backup, Runnable change) {
        try {
            change.run();
        } catch (RuntimeException e) {
            String msg = message(e);
            run.job.log("✗ " + msg + "; vraćam stanje iz " + backup);
            try {
                revertActions(run, ex, step, backup);
            } catch (RuntimeException r) {
                throw new IllegalStateException(msg + "; povratak iz " + backup + " nije uspio (" + message(r)
                        + "), provjeri node ručno", e);
            }
            throw new RolledBack(msg + "; stanje je vraćeno iz " + backup, e);
        }
    }

    // ---- koraci ----

    private Outcome keys(Run run, NodeExecutor ex) {
        List<String> keys = clusterKeys();
        String current = ex.read(AUTHORIZED_KEYS).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
        KeysMerge m = mergeKeys(current, keys);
        if (m.content().equals(current)) {
            return new Outcome(null, "bez promjene: blok spaas već sadrži " + keys.size() + " ključ(a)", null);
        }
        String backup = AdoptBackup.create(ex, Step.KEYS.id, List.of(AUTHORIZED_KEYS), List.of(), Map.of());
        changeOrRollback(run, ex, Step.KEYS, backup, () -> {
            must(ex, "mkdir -p /root/.ssh && chmod 700 /root/.ssh", TIMEOUT);
            ex.write(AUTHORIZED_KEYS, m.content().getBytes(StandardCharsets.UTF_8), "600");
            newSession(run);
        });
        return new Outcome(backup, "blok spaas: " + keys.size() + " ključ(a); postojeći ključevi ostaju"
                + (m.kept().isEmpty() ? "" : "; " + m.kept().size() + " redak(a) iz starog bloka premješteno izvan "
                        + "bloka"), null);
    }

    /** Novi sadržaj authorized_keys; {@code kept}: retci starog bloka spaas koji nisu ključevi klastera. */
    record KeysMerge(String content, List<String> kept) {}

    /**
     * Blok spaas kao u koraku KEYS skripte: bez bloka se dodaje na kraj, a postojeći blok se zamjenjuje na mjestu.
     * Ništa se ne briše: retci starog bloka koji nisu među {@code keys} premještaju se odmah ispred bloka. Neispravan
     * blok (nezatvoren, ponovljen, obrnut) baca iznimku, jer bi zamjena mogla obrisati tuđe linije.
     */
    static KeysMerge mergeKeys(String current, List<String> keys) {
        String block = BootstrapRenderer.authorizedKeysBlock(keys);
        if (current == null || current.isEmpty()) return new KeysMerge(block, List.of());
        List<String> lines = current.lines().toList();
        int begin = lines.indexOf(BootstrapRenderer.KEYS_BEGIN);
        int end = lines.indexOf(BootstrapRenderer.KEYS_END);
        long starts = lines.stream().filter(BootstrapRenderer.KEYS_BEGIN::equals).count();
        long ends = lines.stream().filter(BootstrapRenderer.KEYS_END::equals).count();
        if (starts == 0 && ends == 0) {
            return new KeysMerge(current + (current.endsWith("\n") ? "" : "\n") + block, List.of());
        }
        if (starts != 1 || ends != 1 || begin > end) {
            throw new IllegalStateException(AUTHORIZED_KEYS + " ima neispravan spaas blok (oznake '"
                    + BootstrapRenderer.KEYS_BEGIN + "' i '" + BootstrapRenderer.KEYS_END + "'); popravi ga ručno, "
                    + "ništa nije promijenjeno");
        }
        List<String> kept = new ArrayList<>();
        for (String l : lines.subList(begin + 1, end)) {
            if (!l.isBlank() && !l.startsWith("#") && !keys.contains(l.strip())) kept.add(l);
        }
        StringBuilder s = new StringBuilder();
        for (String l : lines.subList(0, begin)) s.append(l).append('\n');
        for (String l : kept) s.append(l).append('\n');
        s.append(block);
        for (String l : lines.subList(end + 1, lines.size())) s.append(l).append('\n');
        return new KeysMerge(s.toString(), List.copyOf(kept));
    }

    /** Ključ spaas-control i ispravni ključevi iz {@code cluster/ssh-keys/*.pub} (Task 8 ih održava). */
    private List<String> clusterKeys() {
        List<String> keys = new ArrayList<>();
        keys.add(controlKey.get());
        RepoLock.run(() -> {
            for (String f : git.list(CLUSTER_KEYS_DIR)) {
                if (!f.endsWith(".pub")) continue;
                Optional<byte[]> b = git.read(CLUSTER_KEYS_DIR + "/" + f);
                if (b.isEmpty()) continue;
                String k = new String(b.get(), StandardCharsets.UTF_8).strip();
                if (!BootstrapRenderer.isAuthorizedKey(k)) {
                    LOG.warnf("Neispravan javni ključ u %s/%s; preskače se", CLUSTER_KEYS_DIR, f);
                } else if (!keys.contains(k)) {
                    keys.add(k);
                }
            }
        });
        return keys;
    }

    private Outcome fail2ban(Run run, NodeExecutor ex) {
        boolean installed = ex.exec("command -v fail2ban-client", TIMEOUT).ok();
        if (!installed && run.family == Distro.Family.RHEL && !ex.exec("rpm -q --quiet epel-release", TIMEOUT).ok()) {
            throw new IllegalStateException("fail2ban je na RHEL obitelji u EPEL-u, a EPEL nije uključen; uključi ga "
                    + "(dnf install epel-release, na RHEL-u uz CRB) pa ponovi korak. Ništa nije promijenjeno");
        }
        String script = stepScript(run, BootstrapStep.FAIL2BAN);
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("installed", installed ? "yes" : "no");
        meta.put("active", svc(ex, "is-active", "fail2ban"));
        meta.put("enabled", svc(ex, "is-enabled", "fail2ban"));
        String backup = AdoptBackup.create(ex, Step.FAIL2BAN.id, List.of(JAIL), List.of(JAIL_D), meta);
        changeOrRollback(run, ex, Step.FAIL2BAN, backup, () -> {
            if (!installed) {
                run.job.log("instalacija paketa fail2ban");
                must(ex, run.family == Distro.Family.RHEL ? "dnf -y install -- fail2ban"
                        : "env DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l NEEDRESTART_SUSPEND=1 sh -c "
                                + "'apt-get -q update && apt-get -q -y -o Dpkg::Options::=--force-confdef "
                                + "-o Dpkg::Options::=--force-confold install -- fail2ban'", LONG);
            }
            runStepScript(run, ex, script, BootstrapStep.FAIL2BAN);
        });
        return new Outcome(backup, "fail2ban " + (installed ? "je već bio instaliran" : "instaliran")
                + "; jail.d/spaas.local (sshd, recidive)", null);
    }

    private Outcome firewallAudit(Run run, NodeExecutor ex, HardeningStore.Row previous) {
        List<FirewallAudit.Port> ports = FirewallAudit.discover(ex, run.node.sshPort());
        String data = json(ports);
        String summary = ports.size() + " port(ova) u upotrebi: " + String.join(", ",
                ports.stream().map(FirewallAudit.Port::key).toList());
        if (previous != null && DONE.equals(previous.state())) {
            // ponovljena revizija: način bilježenja je već uključen, kopija iz prve revizije ostaje za povratak
            return new Outcome(previous.backup(), summary + "; revizija osvježena", data);
        }
        String backup;
        String mode;
        if ("active".equals(svc(ex, "is-active", "firewalld"))) {
            String old = ex.exec("firewall-cmd --get-log-denied", TIMEOUT).stdout().strip();
            if (!WORD.matcher(old).matches()) {
                throw new IllegalStateException("firewall-cmd --get-log-denied nije vratio ispravnu vrijednost: "
                        + old);
            }
            backup = AdoptBackup.create(ex, Step.FIREWALL_AUDIT.id, List.of(FIREWALLD_CONF), List.of(),
                    Map.of("mode", "firewalld", "logDenied", old));
            changeOrRollback(run, ex, Step.FIREWALL_AUDIT, backup,
                    () -> must(ex, "firewall-cmd --set-log-denied=all", TIMEOUT));
            mode = "firewalld bilježi odbijene pakete (LogDenied=all, prije " + old + "); zona nije promijenjena";
        } else if (ex.exec("command -v nft", TIMEOUT).ok()) {
            backup = AdoptBackup.create(ex, Step.FIREWALL_AUDIT.id, List.of(AUDIT_NFT), List.of(),
                    Map.of("mode", "nft"));
            changeOrRollback(run, ex, Step.FIREWALL_AUDIT, backup, () -> {
                must(ex, "mkdir -p /etc/spaas && chmod 700 /etc/spaas", TIMEOUT);
                ex.write(AUDIT_NFT, auditNft().getBytes(StandardCharsets.UTF_8), "600");
                must(ex, "nft -f " + AUDIT_NFT, TIMEOUT);
            });
            mode = "nftables tablica inet spaas_audit bilježi nove dolazne veze (journal, prefiks spaas-audit), "
                    + "ništa se ne odbacuje";
        } else {
            backup = null;
            mode = "ni firewalld ni nft nisu dostupni, pa vatrozid nije u načinu bilježenja";
        }
        run.job.log(mode);
        return new Outcome(backup, summary + "; " + mode, data);
    }

    /** Tablica revizije: samo bilježi nove veze (ulaz i DNAT prema kontejnerima), politika accept, bez drop-a. */
    static String auditNft() {
        return String.join("\n",
                "#!/usr/sbin/nft -f",
                "# spaas: revizija vatrozida preuzetog servera; samo bilježi nove veze, ništa ne odbacuje",
                "table inet spaas_audit",
                "delete table inet spaas_audit",
                "table inet spaas_audit {",
                "\tchain input {",
                "\t\ttype filter hook input priority filter - 10; policy accept;",
                "\t\tiifname \"lo\" return",
                "\t\tiifname \"wg0\" return",
                "\t\tiifname \"docker0\" return",
                "\t\tiifname \"br-*\" return",
                "\t\tct state new limit rate 20/second counter log prefix \"spaas-audit in: \" level info",
                "\t}",
                "\tchain forward {",
                "\t\ttype filter hook forward priority filter - 10; policy accept;",
                "\t\tct status dnat ct state new limit rate 20/second counter log prefix \"spaas-audit fwd: \" "
                        + "level info",
                "\t}",
                "}",
                "");
    }

    private Outcome firewallDeny(Run run, NodeExecutor ex, List<String> allow) {
        List<String> keys = clusterKeys();
        String script = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig current = state.nodes().get(run.name);
            if (current == null) throw new IllegalStateException("Node " + run.name + " više nije u repou");
            NodeConfig withAllow = withFirewallAllow(current, allow);
            // tek nakon revizije i potvrde: skripta preuzetog servera s portovima postojećih servisa
            String s = BootstrapRenderer.forNode(state, withAllow, run.family, keys, true);
            ObjectNode yml = RepoYaml.read(git.read(RepoPaths.nodeYml(run.name)).orElseThrow(), ObjectNode.class);
            ArrayNode arr = yml.putArray("firewallAllow");
            allow.forEach(arr::add);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.nodeYml(run.name), RepoYaml.write(yml));
            writes.put(RepoPaths.bootstrapScript(run.name), s.getBytes(StandardCharsets.UTF_8));
            CommitPush.run(git, git.head(), writes, Set.of(), "nodeovi: vatrozid preuzetog servera " + run.name
                    + " (potvrđeni portovi iz revizije: " + String.join(", ", allow) + ")", run.user);
            run.node = withAllow;
            return s;
        });
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("spaasTable", ex.exec("nft list table inet spaas >/dev/null 2>&1", TIMEOUT).ok() ? "present"
                : "absent");
        meta.put("unitEnabled", svc(ex, "is-enabled", "spaas-firewall.service"));
        List<String> files = new ArrayList<>(FIREWALL_FILES);
        if (run.family == Distro.Family.RHEL) {
            String active = svc(ex, "is-active", "firewalld");
            meta.put("firewalldActive", active);
            meta.put("firewalldEnabled", svc(ex, "is-enabled", "firewalld"));
            String zone = "active".equals(active)
                    ? ex.exec("firewall-cmd --get-default-zone", TIMEOUT).stdout().strip() : "";
            meta.put("defaultZone", WORD.matcher(zone).matches() ? zone : "unknown");
            files.addAll(FIREWALLD_FILES);
        }
        String backup = AdoptBackup.create(ex, Step.FIREWALL_DENY.id, files, List.of(), meta);
        changeOrRollback(run, ex, Step.FIREWALL_DENY, backup, () -> {
            upload(ex, script);
            runScript(run, ex, "bash " + ProvisionService.SCRIPT + " --step firewall", SHORT);
            newSession(run);
        });
        return new Outcome(backup, "deny; dopušteno: " + String.join(", ", allow) + " i "
                + BootstrapRenderer.WG_PORT + "/udp", json(allow));
    }

    private Outcome passwordOff(Run run, NodeExecutor ex) {
        Map<String, String> expected = RepoLock.run(() -> {
            Profile p = ProfileStore.forNode(ClusterState.load(git), run.node);
            return p.sshd() == null ? Map.<String, String>of() : p.sshd();
        });
        String script = stepScript(run, BootstrapStep.SSHD);
        String backup = AdoptBackup.create(ex, Step.PASSWORD_OFF.id, List.of(SshdHardening.DROPIN,
                SshdHardening.LEGACY), List.of(), Map.of());
        changeOrRollback(run, ex, Step.PASSWORD_OFF, backup, () -> {
            uploadStepScript(ex, script);
            try {
                SshdHardening.apply(ex, () -> executors.forNode(run.name), "bash " + STEP_SCRIPT + " --step "
                        + BootstrapStep.SSHD.scriptName(), expected, run.job::log);
            } finally {
                quiet(ex, "rm -f " + STEP_SCRIPT);
            }
        });
        return new Outcome(backup, "sshd: " + String.join(", ", expected.entrySet().stream()
                .map(e -> e.getKey() + " " + e.getValue()).toList()) + "; nova SSH sesija radi", null);
    }

    private Outcome profile(Run run, NodeExecutor ex, StepRequest req, Map<String, HardeningStore.Row> rows) {
        Profile p = RepoLock.run(() -> ProfileStore.forNode(ClusterState.load(git), run.node));
        preAudit(run, ex, p, req);
        Set<BootstrapStep> excluded = EnumSet.noneOf(BootstrapStep.class);
        if (SKIPPED.equals(state(rows, Step.KEYS))) excluded.add(BootstrapStep.KEYS);
        if (SKIPPED.equals(state(rows, Step.FAIL2BAN))) excluded.add(BootstrapStep.FAIL2BAN);
        if (SKIPPED.equals(state(rows, Step.FIREWALL_DENY))) excluded.add(BootstrapStep.FIREWALL);
        if (SKIPPED.equals(state(rows, Step.PASSWORD_OFF))) excluded.add(BootstrapStep.SSHD);
        List<String> keys = clusterKeys();
        String script = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig current = state.nodes().get(run.name);
            if (current == null) throw new IllegalStateException("Node " + run.name + " više nije u repou");
            String s = BootstrapRenderer.forNode(state, current, run.family, keys, true);
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            if (!git.read(RepoPaths.bootstrapScript(run.name)).map(old -> Arrays.equals(old, b)).orElse(false)) {
                CommitPush.run(git, git.head(), Map.of(RepoPaths.bootstrapScript(run.name), b), Set.of(),
                        "nodeovi: skripta profila preuzetog servera " + run.name, run.user);
            }
            return s;
        });
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("docker", svc(ex, "is-active", "docker"));
        meta.put("fail2ban", svc(ex, "is-active", "fail2ban"));
        String backup = AdoptBackup.create(ex, Step.PROFILE.id, profileFiles(p), List.of(JAIL_D), meta);
        changeOrRollback(run, ex, Step.PROFILE, backup, () -> {
            upload(ex, script);
            String base = "bash " + ProvisionService.SCRIPT + " --skip-upgrade";
            if (excluded.isEmpty()) {
                runScript(run, ex, base, LONG);
            } else {
                run.job.log("preskočeni koraci se ne izvode: " + excluded.stream().map(BootstrapStep::scriptName)
                        .toList());
                for (BootstrapStep s : BootstrapStep.values()) {
                    if (!excluded.contains(s)) runScript(run, ex, base + " --step " + s.scriptName(), LONG);
                }
            }
            newSession(run);
        });
        return new Outcome(backup, excluded.isEmpty() ? "cijela skripta profila bez ažuriranja OS-a (--skip-upgrade)"
                : "skripta profila bez ažuriranja OS-a i bez preskočenih koraka (" + excluded.stream()
                        .map(BootstrapStep::scriptName).toList() + ")", null);
    }

    /**
     * Revizija prije primjene profila, samo čitanjem: razlike u daemon.json (opasni ključevi uz postojeće kontejnere
     * odbijaju korak) i SELinux (permissive → enforcing traži {@code confirmSelinux}, uz popis AVC odbijanja).
     */
    private void preAudit(Run run, NodeExecutor ex, Profile p, StepRequest req) {
        JobStep s = run.job.step("Revizija prije primjene (Docker, SELinux)");
        try {
            List<String> notes = new ArrayList<>();
            notes.addAll(dockerAudit(ex, p));
            notes.addAll(selinuxAudit(run, ex, p, req));
            notes.forEach(run.job::log);
            s.ok(notes.isEmpty() ? "bez razlika koje traže potvrdu" : notes.size() + " napomena");
        } catch (RuntimeException e) {
            s.fail(message(e));
            throw e;
        }
    }

    private List<String> dockerAudit(NodeExecutor ex, Profile p) {
        Map<String, Object> want = p.dockerDaemon() == null ? Map.of() : p.dockerDaemon();
        if (want.isEmpty()) return List.of();
        Map<String, Object> old = ex.read(DAEMON_JSON).map(NodeHardening::jsonObject).orElse(Map.of());
        Map<String, Object> merged = deepMerge(old, want);
        TreeSet<String> changed = new TreeSet<>();
        for (String k : merged.keySet()) {
            if (!Objects.equals(old.get(k), merged.get(k))) changed.add(k);
        }
        List<String> danger = changed.stream().filter(DOCKER_DANGER::contains).toList();
        if (!danger.isEmpty() && containers(ex)) {
            throw new IllegalStateException("Profil mijenja " + String.join(", ", danger) + " u " + DAEMON_JSON
                    + ", a na serveru postoje kontejneri: podaci ili mreže kontejnera bi se izgubili. Korak se odbija "
                    + "(i skripta bi ga odbila); makni te ključeve iz profila noda ili ih uskladi s postojećim "
                    + "daemon.json. Ništa nije promijenjeno");
        }
        List<String> notes = new ArrayList<>();
        for (String k : changed) {
            notes.add("daemon.json " + k + ": " + (old.containsKey(k) ? json(old.get(k)) : "nije postavljeno")
                    + " → " + json(merged.get(k)) + (k.startsWith("log-") ? " (vrijedi samo za nove kontejnere)"
                            : ""));
        }
        return notes;
    }

    private List<String> selinuxAudit(Run run, NodeExecutor ex, Profile p, StepRequest req) {
        if (run.family != Distro.Family.RHEL || !"enforcing".equals(p.selinux())) return List.of();
        ExecResult g = ex.exec("getenforce", TIMEOUT);
        String mode = g.ok() ? g.stdout().strip() : "nepoznato";
        if (mode.equalsIgnoreCase("Disabled")) {
            return List.of("SELinux je isključen; skripta ga ne uključuje (traži relabel i ponovno pokretanje)");
        }
        if (!mode.equalsIgnoreCase("Permissive")) return List.of();
        ExecResult avc = ex.exec(AVC, TIMEOUT);
        List<String> lines = avc.stdout().lines().map(String::strip).filter(l -> !l.isEmpty())
                .map(l -> l.replaceAll("[^A-Za-z0-9 =._-]", "")).toList();
        String list = lines.isEmpty() ? "nema AVC odbijanja od pokretanja" : String.join(", ", lines);
        String note = "SELinux je permissive, a profil traži enforcing (vrijedi nakon sljedećeg ponovnog pokretanja); "
                + "AVC odbijanja od pokretanja (ti procesi bi u enforcing načinu bili blokirani): " + list;
        if (req == null || !Boolean.TRUE.equals(req.confirmSelinux())) {
            throw new IllegalStateException(note + ". Provjeri oznake (container_file_t za mape servisa) i ponovi "
                    + "korak s confirmSelinux: true. Ništa nije promijenjeno");
        }
        return List.of(note + " (potvrđeno)");
    }

    /** Datoteke koje skripta profila može promijeniti (bez vatrozida: njega mijenja samo korak firewall-deny). */
    private static List<String> profileFiles(Profile p) {
        TreeSet<String> files = new TreeSet<>(BootstrapRenderer.MANAGED_FILES);
        files.removeAll(NOT_BACKED_UP);
        FIREWALL_FILES.forEach(files::remove);
        FIREWALLD_FILES.forEach(files::remove);
        files.add(AUTHORIZED_KEYS);
        for (Profile.FileSpec f : p.files() == null ? List.<Profile.FileSpec>of() : p.files()) {
            if (f != null && f.path() != null) files.add(f.path());
        }
        return List.copyOf(files);
    }

    // ---- povratak ----

    private void revertActions(Run run, NodeExecutor ex, Step step, String backup) {
        AdoptBackup.Manifest m = AdoptBackup.restore(ex, backup, run.job::log);
        switch (step) {
            case KEYS -> { }
            case FAIL2BAN -> {
                boolean active = "active".equals(m.meta("active"));
                boolean enabled = "enabled".equals(m.meta("enabled"));
                if (active) {
                    quiet(ex, "systemctl reload fail2ban");
                } else if (enabled) {
                    quiet(ex, "systemctl stop fail2ban");
                } else {
                    quiet(ex, "systemctl disable --now fail2ban");
                }
                if ("no".equals(m.meta("installed"))) run.job.log("paket fail2ban ostaje instaliran (zaustavljen)");
            }
            case FIREWALL_AUDIT -> {
                if ("firewalld".equals(m.meta("mode"))) {
                    String old = m.meta("logDenied");
                    if (old == null || !WORD.matcher(old).matches()) {
                        throw new IllegalStateException("Kopija " + backup + " nema ispravan LogDenied");
                    }
                    must(ex, "firewall-cmd --set-log-denied=" + old, TIMEOUT);
                } else if ("nft".equals(m.meta("mode"))) {
                    must(ex, DELETE_AUDIT_TABLE, TIMEOUT);
                }
            }
            case FIREWALL_DENY -> revertFirewall(ex, m);
            case PASSWORD_OFF -> {
                must(ex, "sshd -t", TIMEOUT);
                must(ex, SshdHardening.RELOAD, TIMEOUT);
            }
            case PROFILE -> {
                must(ex, "sshd -t", TIMEOUT);
                must(ex, SshdHardening.RELOAD, TIMEOUT);
                quiet(ex, "systemctl daemon-reload");
                quiet(ex, "active".equals(m.meta("fail2ban")) ? "systemctl reload fail2ban"
                        : "systemctl disable --now fail2ban");
                if ("active".equals(m.meta("docker"))) quiet(ex, "systemctl reload docker");
                quiet(ex, "sysctl --system");
                quiet(ex, "systemctl restart systemd-journald");
                run.job.log("paketi, ljuska roota i SELinux oznake ostaju; promjene daemon.json koje traže restart "
                        + "Dockera vrijede tek nakon ručnog restarta, a način SELinuxa nakon ponovnog pokretanja");
            }
        }
    }

    /** Vatrozid na stanje prije koraka deny: tablica inet spaas, jedinica spaas-firewall i firewalld (zona). */
    private static void revertFirewall(NodeExecutor ex, AdoptBackup.Manifest m) {
        if ("present".equals(m.meta("spaasTable"))) {
            must(ex, "nft -f " + FIREWALL_FILES.get(0), TIMEOUT);
        } else {
            must(ex, DELETE_SPAAS_TABLE, TIMEOUT);
        }
        if (!"enabled".equals(m.meta("unitEnabled"))) quiet(ex, "systemctl disable spaas-firewall.service");
        must(ex, "systemctl daemon-reload", TIMEOUT);
        String firewalld = m.meta("firewalldActive");
        if (firewalld == null) return;
        if ("active".equals(firewalld)) {
            String zone = m.meta("defaultZone");
            if (zone != null && WORD.matcher(zone).matches() && !zone.equals("unknown")) {
                must(ex, "firewall-cmd --set-default-zone=" + zone, TIMEOUT);
            }
            must(ex, "firewall-cmd --reload", TIMEOUT);
        } else if ("enabled".equals(m.meta("firewalldEnabled"))) {
            quiet(ex, "systemctl stop firewalld");
        } else {
            quiet(ex, "systemctl disable --now firewalld");
        }
    }

    // ---- pomoćno ----

    /** Skripta samo s jednim ranim korakom (bez vatrozida), iz trenutnog repoa. */
    private String stepScript(Run run, BootstrapStep step) {
        List<String> keys = clusterKeys();
        return RepoLock.run(() -> BootstrapRenderer.forAdoptedSteps(ClusterState.load(git), run.node, run.family,
                keys, EnumSet.of(step)));
    }

    private static void uploadStepScript(NodeExecutor ex, String script) {
        must(ex, "mkdir -p /etc/spaas && chmod 700 /etc/spaas", TIMEOUT);
        ex.write(STEP_SCRIPT, script.getBytes(StandardCharsets.UTF_8), "700");
    }

    private static void runStepScript(Run run, NodeExecutor ex, String script, BootstrapStep step) {
        uploadStepScript(ex, script);
        try {
            runScript(run, ex, "bash " + STEP_SCRIPT + " --step " + step.scriptName(), SHORT);
        } finally {
            quiet(ex, "rm -f " + STEP_SCRIPT);
        }
    }

    private static void upload(NodeExecutor ex, String script) {
        must(ex, "mkdir -p /etc/spaas && chmod 700 /etc/spaas", TIMEOUT);
        ex.write(ProvisionService.SCRIPT, script.getBytes(StandardCharsets.UTF_8), "700");
    }

    private static void runScript(Run run, NodeExecutor ex, String command, Duration timeout) {
        ExecResult r = ex.exec(command, timeout);
        String text = (r.stdout() + "\n" + r.stderr()).strip();
        if (!text.isEmpty()) run.job.log(tail(text, LOG_TAIL, "\n"));
        if (!r.ok()) {
            throw new IllegalStateException("'" + command + "' nije uspjelo (izlaz " + r.exitCode() + "): "
                    + tail((r.stderr() + "\n" + r.stdout()).strip(), 5, " | "));
        }
    }

    private static String tail(String text, int n, String sep) {
        String[] lines = text.split("\n");
        return String.join(sep, Arrays.copyOfRange(lines, Math.max(0, lines.length - n), lines.length));
    }

    /** Nova SSH sesija (nova veza i prijava ključem): promjena nije zaključala kontroler. */
    private void newSession(Run run) {
        try (NodeExecutor fresh = executors.forNode(run.name)) {
            ExecResult r = fresh.exec("true", TIMEOUT);
            if (!r.ok()) throw new IllegalStateException("naredba u novoj sesiji vratila je " + r.exitCode());
        } catch (RuntimeException e) {
            throw new IllegalStateException("Nova SSH sesija nakon promjene nije uspjela (" + message(e) + ")", e);
        }
        run.job.log("nova SSH sesija radi");
    }

    private static boolean containers(NodeExecutor ex) {
        ExecResult r = ex.exec(CONTAINERS, TIMEOUT);
        // ne zna se: smatra se da kontejneri postoje (kao skripta)
        return !r.ok() || !r.stdout().isBlank();
    }

    private static String svc(NodeExecutor ex, String what, String unit) {
        String s = ex.exec("systemctl " + what + " " + unit, TIMEOUT).stdout().strip();
        return WORD.matcher(s).matches() ? s : "unknown";
    }

    private static NodeConfig withFirewallAllow(NodeConfig n, List<String> allow) {
        return new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(), n.wgIp(), n.labels(),
                n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(), n.os(), n.origin(),
                List.copyOf(allow), n.hw(), n.dockerVersion(), n.provisioning(), n.provisioningStep());
    }

    private static List<FirewallAudit.Port> auditPorts(Map<String, HardeningStore.Row> rows) {
        HardeningStore.Row r = rows.get(Step.FIREWALL_AUDIT.id);
        if (r == null || r.data() == null || !DONE.equals(r.state())) return List.of();
        try {
            return JSON.readValue(r.data(), new TypeReference<List<FirewallAudit.Port>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Zapis revizije vatrozida nije ispravan JSON", e);
        }
    }

    private static List<String> strings(String data) {
        if (data == null) return null;
        try {
            return JSON.readValue(data, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> jsonObject(byte[] b) {
        try {
            return JSON.readValue(b, new TypeReference<Map<String, Object>>() {});
        } catch (java.io.IOException e) {
            throw new IllegalStateException(DAEMON_JSON + " nije ispravan JSON objekt; popravi ga ručno. Ništa nije "
                    + "promijenjeno", e);
        }
    }

    /** Kao spajanje u skripti: ključevi profila pobjeđuju, mape se spajaju duboko. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> deepMerge(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> out = new LinkedHashMap<>(a);
        for (var e : b.entrySet()) {
            Object cur = out.get(e.getKey());
            out.put(e.getKey(), e.getValue() instanceof Map<?, ?> v && cur instanceof Map<?, ?> c
                    ? deepMerge((Map<String, Object>) c, (Map<String, Object>) v) : e.getValue());
        }
        return out;
    }

    private static void must(NodeExecutor ex, String command, Duration timeout) {
        ExecResult r = ex.exec(command, timeout);
        if (!r.ok()) {
            throw new IllegalStateException("'" + command + "' nije uspjelo: " + r.stderr().strip());
        }
    }

    /** Naredba čiji neuspjeh ne prekida povratak (npr. usluga koja ne postoji). */
    private static void quiet(NodeExecutor ex, String command) {
        try {
            ExecResult r = ex.exec(command, TIMEOUT);
            if (!r.ok()) LOG.debugf("'%s' nije uspjelo: %s", command, r.stderr().strip());
        } catch (RuntimeException e) {
            LOG.debugf(e, "'%s' nije uspjelo", command);
        }
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
