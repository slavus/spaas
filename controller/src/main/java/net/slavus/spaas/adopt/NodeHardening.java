package net.slavus.spaas.adopt;

import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;
import net.slavus.spaas.adopt.HardeningSteps.Outcome;
import net.slavus.spaas.adopt.HardeningSteps.RolledBack;
import net.slavus.spaas.adopt.HardeningSteps.Run;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Postupno ojačavanje preuzetog servera (spec 13, „Preuzimanje postojećeg servera“, korak 3). Koraci redom:
 * {@code keys}, {@code fail2ban}, {@code firewall-audit}, {@code firewall-deny}, {@code password-off},
 * {@code profile} ({@link Step}). Načela:
 * <ul>
 *   <li>ništa se ne mijenja bez izričite potvrde baš tog koraka ({@code confirm: true})</li>
 *   <li>prije promjene se promijenjene datoteke spremaju u {@code /etc/spaas/adopt-backup/<ts>-<korak>/}
 *       ({@link AdoptBackup}), redak koraka prelazi u {@code running} s tom kopijom, a svaki korak ima povratak</li>
 *   <li>postojeći servisi ne smiju ostati odsječeni: vatrozid najprije ide u reviziju (samo bilježenje), a
 *       {@code deny} tek nakon potvrde popisa portova (Review Focus 3); nakon promjene vatrozida, sshd-a, ključeva
 *       ili profila kontroler otvara novu SSH sesiju, a ako ne uspije, stanje se vraća kroz postojeću</li>
 *   <li>nema prisilnog punog ažuriranja OS-a: skripta profila ide s {@code --skip-upgrade}</li>
 * </ul>
 *
 * <p>Ova klasa vodi provjere (potvrda, prethodni koraci, zajednička brava noda {@link NodeOps}), stanje
 * ({@link HardeningStore}) i poslove; korake izvodi {@link HardeningSteps}, a povratak {@link HardeningRevert}.
 */
@ApplicationScoped
public class NodeHardening {

    public static final String TODO = "todo";
    public static final String DONE = "done";
    public static final String SKIPPED = "skipped";
    /** Promjena je u tijeku ili je prekinuta (pad kontrolera, neuspio povratak): kopija postoji, korak se vraća. */
    public static final String RUNNING = "running";
    private static final Logger LOG = Logger.getLogger(NodeHardening.class);

    /** Koraci postupnog ojačavanja (spec 13), redom. */
    public enum Step {
        KEYS("keys", "Ključevi klastera u authorized_keys", true, List.of(),
                "U /root/.ssh/authorized_keys dodaje se blok spaas (ključ spaas-control i ključevi klastera iz "
                        + "cluster/ssh-keys/). Postojeći ključevi se nikad ne brišu.",
                "Ključ koji je bio unutar starog bloka spaas, a nije među ključevima klastera, premješta se izvan "
                        + "bloka (ostaje). Povratak vraća samo blok spaas; ostale linije ostaju.",
                "Nakon upisa kontroler otvara novu SSH sesiju; ako ne uspije, datoteka se vraća."),
        FAIL2BAN("fail2ban", "fail2ban", true, List.of(),
                "Instalira se paket fail2ban ako ga nema (na RHEL obitelji iz EPEL-a, koji mora već biti uključen).",
                "Jail sshd (i recidive) blokira IP adrese s previše neuspjelih prijava. Tko se prijavljuje lozinkom i "
                        + "griješi može biti blokiran; WG podmreža i adminIps iz cluster.yml su izuzeti.",
                "Postojeći jailovi u /etc/fail2ban/jail.d/ ostaju; dodaje se jail.d/spaas.local."),
        FIREWALL_AUDIT("firewall-audit", "Revizija vatrozida (samo bilježenje)", false, List.of(),
                "Samo čitanje: portovi koje slušaju procesi (ss -lntup), portovi svih kontejnera, i zaustavljenih "
                        + "(docker inspect), i stvarni portovi sshd-a. Rasponi ostaju jedan unos.",
                "Bez firewalld-a: privremena nftables tablica spaas_audit samo bilježi nove veze i ništa ne odbacuje "
                        + "(ne preživi ponovno pokretanje).",
                "S firewalld-om: --set-log-denied=all bilježi odbijene pakete bez promjene zone, ali ponovno učitava "
                        + "firewalld. Ako se runtime pravila razlikuju od permanent, korak se odbija (reload bi ih "
                        + "obrisao); spremanje runtime u permanent je zasebno potvrđena radnja "
                        + "(confirmRuntimeToPermanent).",
                "Bilježenje povećava količinu zapisa u journalu."),
        FIREWALL_DENY("firewall-deny", "Vatrozid: deny uz potvrđene portove", true, List.of("firewall-audit"),
                "Vatrozid prelazi na deny: otvoreni ostaju port SSH-a (stvarni portovi sshd-a), 51820/udp i portovi iz "
                        + "revizije koje potvrdiš. Ostali dolazni promet s interneta se odbija, i prema objavljenim "
                        + "portovima kontejnera.",
                "Port koji nije bio u upotrebi ni u reviziji (npr. servis koji se pokreće povremeno) bit će zatvoren; "
                        + "ako se od revizije pojavio novi port, korak staje i traži novu reviziju.",
                "Na RHEL obitelji firewalld postaje uključen sa zadanom zonom spaas. Ako firewalld nije radio, Docker "
                        + "se restarta: bez live-restore uz pokrenute kontejnere korak se odbija, inače traži potvrdu "
                        + "confirmDockerRestart. Ako firewalld radi, runtime i permanent pravila moraju biti jednaki.",
                "Nakon promjene kontroler otvara novu SSH sesiju; ako ne uspije, vatrozid se vraća kroz postojeću. "
                        + "Repo (firewallAllow, firewallPolicy: deny) se mijenja tek nakon uspjeha."),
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
                        + "kontejnere, a userland-proxy false mijenja promet prema objavljenim portovima s hosta), "
                        + "sysctl, journald, vrijeme, automatska sigurnosna ažuriranja i SELinux (RHEL).",
                "Ako bi profil promijenio data-root, storage-driver, bip, default-address-pools ili hosts u "
                        + "daemon.json, a kontejneri postoje, korak se odbija.",
                "SELinux u načinu permissive (ili nepoznatom) prelazi u enforcing nakon sljedećeg ponovnog pokretanja; "
                        + "servisi bez ispravnih oznaka tada mogu stati. Traži zasebnu potvrdu (confirmSelinux).",
                "Ono što mijenjaju hookovi profila (profiles/hooks/) nije u kopiji i povratak to ne vraća; ni "
                        + "instalirani paketi ni ljuska roota se ne vraćaju.",
                "Koraci koje si preskočio (ključevi, fail2ban, lozinka) skripta ne izvodi; vatrozid samo ako je "
                        + "firewall-deny napravljen.");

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
     * {@code firewall-deny} potvrđeni portovi iz revizije ({@code port/tcp|udp} ili raspon). {@code confirmSelinux}:
     * za {@code profile} potvrda prijelaza SELinuxa u enforcing. {@code confirmDockerRestart}: za
     * {@code firewall-deny} na RHEL-u kad se firewalld prvi put pokreće. {@code confirmRuntimeToPermanent}: za
     * {@code firewall-audit} spremanje runtime pravila firewalld-a u permanent (zasebna radnja).
     */
    public record StepRequest(Boolean confirm, List<String> ports, Boolean confirmSelinux,
            Boolean confirmDockerRestart, Boolean confirmRuntimeToPermanent) {}

    /**
     * Korak za GUI. {@code ready}: korak se sad može pokrenuti; inače {@code blockedBy} kaže zašto. {@code audit}:
     * portovi iz revizije i {@code auditWarnings} (samo {@code firewall-audit}); {@code allowed}: dopušteni portovi
     * (samo {@code firewall-deny}).
     */
    public record StepView(String id, String title, String state, List<String> risks, List<String> requires,
            boolean skippable, boolean ready, String blockedBy, String backup, String detail, String updatedAt,
            List<FirewallAudit.Port> audit, List<String> auditWarnings, List<String> allowed) {}

    public record HardeningView(String node, List<StepView> steps) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final HardeningStore store;
    private final NodeOps ops;
    private final HardeningSteps steps;
    private final HardeningRevert revert;

    @Inject
    public NodeHardening(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, HardeningStore store,
            NodeOps ops, @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, audit, store, ops,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " spaas-control");
    }

    /** {@code controlKey}: redak javnog ključa kontrolera za authorized_keys. */
    public NodeHardening(GitStore git, NodeExecutors executors, JobService jobs, Audit audit, HardeningStore store,
            NodeOps ops, Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.store = store;
        this.ops = ops;
        this.steps = new HardeningSteps(git, executors, controlKey);
        this.revert = new HardeningRevert(steps);
        this.steps.revert = revert;
    }

    /** Korak keys ili profila (i njihov povratak) je zamijenio blok spaas: ključevi korisnika se vraćaju. */
    java.util.function.Consumer<String> keysRewritten = n -> {};

    @Inject
    void setUserKeys(jakarta.enterprise.inject.Instance<net.slavus.spaas.provision.UserSshKeys> keys) {
        this.keysRewritten = n -> {
            if (keys.isResolvable()) keys.get().scriptRan(n);
        };
    }

    private void afterKeysStep(Step step, String node) {
        if (step == Step.KEYS || step == Step.PROFILE) keysRewritten.accept(node);
    }

    // ---- HTTP ulazi (brzi; sve na nodeu je u poslu) ----

    /** Koraci noda sa stanjem i rizicima; ne spaja se na node. */
    public HardeningView steps(String name) {
        NodeConfig node = node(name);
        Map<String, HardeningStore.Row> rows = store.all(name);
        FirewallAudit.Result audited = audited(rows);
        List<StepView> out = new ArrayList<>();
        for (Step s : Step.values()) {
            HardeningStore.Row row = rows.get(s.id);
            String state = state(rows, s);
            String blocked = node.provisionedBySpaas() ? "Node je pripremio spaas (origin: spaas); postupno "
                    + "ojačavanje je za preuzete servere" : blocker(s, rows);
            boolean ready = blocked == null && (TODO.equals(state) || rerunAudit(s, rows));
            out.add(new StepView(s.id, s.title, state, s.risks, s.requires, s.skippable, ready, blocked,
                    row == null ? null : row.backup(), row == null ? null : row.detail(),
                    row == null ? null : row.updatedAt(),
                    s == Step.FIREWALL_AUDIT ? audited.ports() : null,
                    s == Step.FIREWALL_AUDIT ? audited.warnings() : null,
                    s == Step.FIREWALL_DENY && row != null && DONE.equals(row.state()) && row.data() != null
                            ? HardeningSteps.fromJson(row.data(), new TypeReference<List<String>>() {}) : null));
        }
        return new HardeningView(name, out);
    }

    /** Pokreće korak kao posao; brava noda pa provjere (potvrda, prethodni koraci, portovi). Vraća id posla. */
    public String start(String name, String stepId, StepRequest req, String user) {
        Step step = Step.of(stepId);
        ops.claim(name, "ojačavanje noda (" + step.id + ")");
        try {
            NodeConfig node = adoptedNode(name);
            requireConfirm(req, step, "Korak");
            Map<String, HardeningStore.Row> rows = store.all(name);
            String state = state(rows, step);
            if (RUNNING.equals(state)) {
                throw new IllegalArgumentException("Korak " + step.id + " je prekinut (running, kopija "
                        + rows.get(step.id).backup() + "); najprije ga vrati (revert)");
            }
            if (!TODO.equals(state) && !rerunAudit(step, rows)) {
                throw new IllegalArgumentException("Korak " + step.id + " je već " + (DONE.equals(state)
                        ? "napravljen" : "preskočen") + "; za ponovno pokretanje najprije ga vrati (revert)");
            }
            String blocked = blocker(step, rows);
            if (blocked != null) throw new IllegalArgumentException(blocked);
            FirewallAudit.Result audited = audited(rows);
            List<String> confirmed = step == Step.FIREWALL_DENY ? confirmedPorts(req, audited) : List.of();
            return jobs.start("Ojačavanje noda " + name + ": " + step.title, user, job -> {
                try {
                    runStep(job, node.name(), user, step, req, confirmed, audited);
                } finally {
                    ops.release(name);
                }
                afterKeysStep(step, name);
            });
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
    }

    /**
     * Povratak koraka iz njegove kopije (ili poništenje preskakanja) kao posao. Odbija se dok je napravljen korak koji
     * ovaj traži (npr. revizija dok je deny napravljen).
     */
    public String revert(String name, String stepId, StepRequest req, String user) {
        Step step = Step.of(stepId);
        ops.claim(name, "povratak ojačavanja noda (" + step.id + ")");
        try {
            NodeConfig node = adoptedNode(name);
            requireConfirm(req, step, "Povratak koraka");
            Map<String, HardeningStore.Row> rows = store.all(name);
            if (TODO.equals(state(rows, step))) {
                throw new IllegalArgumentException("Korak " + step.id + " nije napravljen ni preskočen; nema što "
                        + "vratiti");
            }
            for (Step d : step.dependents()) {
                String st = state(rows, d);
                if (DONE.equals(st) || RUNNING.equals(st)) {
                    throw new IllegalArgumentException("Korak " + d.id + " traži korak " + step.id + "; najprije "
                            + "vrati korak " + d.id);
                }
            }
            HardeningStore.Row row = rows.get(step.id);
            return jobs.start("Povratak ojačavanja noda " + name + ": " + step.title, user, job -> {
                try {
                    runRevert(job, node.name(), user, step, row);
                } finally {
                    ops.release(name);
                }
                afterKeysStep(step, name);
            });
        } catch (RuntimeException e) {
            ops.release(name);
            throw e;
        }
    }

    /**
     * Korak se preskače (bez promjene na nodeu); skripta profila ga tada ne izvodi. Preskočen deny zapisuje
     * {@code firewallPolicy: deferred} (u gitu nema deny skripte preuzetog servera).
     */
    public HardeningView skip(String name, String stepId, StepRequest req, String user) {
        Step step = Step.of(stepId);
        if (!step.skippable) {
            throw new IllegalArgumentException("Korak " + step.id + " se ne može preskočiti");
        }
        ops.claim(name, "ojačavanje noda (preskakanje " + step.id + ")");
        try {
            adoptedNode(name);
            requireConfirm(req, step, "Preskakanje koraka");
            if (!TODO.equals(state(store.all(name), step))) {
                throw new IllegalArgumentException("Korak " + step.id + " nije u stanju todo");
            }
            if (step == Step.FIREWALL_DENY) {
                steps.commitDeferred(name, user, "nodeovi: vatrozid preuzetog servera " + name + " odgođen "
                        + "(firewall-deny preskočen)");
            }
            store.put(name, step.id, SKIPPED, null, "preskočeno", null, user);
            audit.record(user, "ojačavanje noda: korak preskočen", name + " " + step.id);
        } finally {
            ops.release(name);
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

    static String state(Map<String, HardeningStore.Row> rows, Step s) {
        HardeningStore.Row r = rows.get(s.id);
        return r == null ? TODO : r.state();
    }

    /** Revizija se smije ponoviti (osvježiti popis) dok deny nije napravljen. */
    private static boolean rerunAudit(Step s, Map<String, HardeningStore.Row> rows) {
        return s == Step.FIREWALL_AUDIT && DONE.equals(state(rows, s)) && TODO.equals(state(rows, Step.FIREWALL_DENY));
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
                // revizija nije potrebna ako je deny preskočen (vatrozid tada ostaje odgođen)
                case PROFILE -> DONE.equals(st) || SKIPPED.equals(st) || (req == Step.FIREWALL_AUDIT
                        && SKIPPED.equals(state(rows, Step.FIREWALL_DENY)));
                default -> DONE.equals(st) || SKIPPED.equals(st);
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

    private static FirewallAudit.Result audited(Map<String, HardeningStore.Row> rows) {
        HardeningStore.Row r = rows.get(Step.FIREWALL_AUDIT.id);
        if (r == null || r.data() == null || !DONE.equals(r.state())) return new FirewallAudit.Result(List.of(),
                List.of());
        return HardeningSteps.fromJson(r.data(), new TypeReference<FirewallAudit.Result>() {});
    }

    /** Potvrđeni portovi za deny: moraju biti iz revizije; portovi sshd-a se dodaju uvijek. */
    private static List<String> confirmedPorts(StepRequest req, FirewallAudit.Result audited) {
        TreeSet<String> allow = new TreeSet<>(PORT_ORDER);
        for (String p : req.ports() == null ? List.<String>of() : req.ports()) {
            if (p == null || !audited.keys().contains(p)) {
                throw new IllegalArgumentException("Port " + p + " nije u reviziji vatrozida (" + String.join(", ",
                        audited.keys()) + "); ponovi reviziju ako se servis u međuvremenu promijenio");
            }
            allow.add(p);
        }
        for (FirewallAudit.Port p : audited.ports()) {
            if (p.ssh()) allow.add(p.key());
        }
        return List.copyOf(allow);
    }

    private static final Comparator<String> PORT_ORDER = Comparator
            .comparingInt((String k) -> Integer.parseInt(k.substring(0, k.indexOf('/')).split("-")[0]))
            .thenComparing(k -> k);

    // ---- posao ----

    private void runStep(Job job, String name, String user, Step step, StepRequest req, List<String> confirmed,
            FirewallAudit.Result audited) {
        JobStep s = job.step(step.title);
        Run run = new Run(job, name, user, dir -> store.put(name, step.id, RUNNING, dir, "promjena u tijeku (kopija "
                + dir + ")", null, user));
        try (NodeExecutor ex = executors.forNode(name)) {
            steps.load(run, ex);
            Map<String, HardeningStore.Row> rows = store.all(name);
            Outcome o = switch (step) {
                case KEYS -> steps.keys(run, ex);
                case FAIL2BAN -> steps.fail2ban(run, ex);
                case FIREWALL_AUDIT -> steps.firewallAudit(run, ex, rows.get(step.id), req);
                case FIREWALL_DENY -> steps.firewallDeny(run, ex, confirmed, req, audited);
                case PASSWORD_OFF -> steps.passwordOff(run, ex);
                case PROFILE -> steps.profile(run, ex, req, rows);
            };
            store.put(name, step.id, DONE, o.backup(), o.detail(), o.data(), user);
            s.ok(o.detail());
        } catch (RolledBack e) {
            job.rolledBack();
            store.put(name, step.id, TODO, null, e.getMessage(), null, user);
            s.fail(e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnf("Ojačavanje noda %s: korak %s nije uspio: %s", name, step.id, HardeningSteps.message(e));
            if (run.backup != null) {
                // promjena je počela, a povratak nije uspio: ostaje running s kopijom, za ručni povratak
                store.put(name, step.id, RUNNING, run.backup, "prekinuto: " + HardeningSteps.message(e)
                        + "; vrati korak (revert)", null, user);
            }
            s.fail(HardeningSteps.message(e));
        }
    }

    private void runRevert(Job job, String name, String user, Step step, HardeningStore.Row row) {
        JobStep s = job.step("Povratak: " + step.title);
        try {
            String detail;
            if (SKIPPED.equals(row.state()) || row.backup() == null) {
                detail = SKIPPED.equals(row.state()) ? "preskakanje poništeno" : "korak nije ništa mijenjao na nodeu";
            } else {
                Run run = new Run(job, name, user, dir -> { });
                try (NodeExecutor ex = executors.forNode(name)) {
                    steps.load(run, ex);
                    revert.actions(run, ex, step, row.backup(), row.data(), false);
                }
                detail = "vraćeno iz " + row.backup();
            }
            // povratak briše i podatke koraka (revizija: popis portova; deny: dopušteni portovi)
            store.put(name, step.id, TODO, null, detail, null, user);
            s.ok(detail);
        } catch (RuntimeException e) {
            LOG.warnf("Povratak ojačavanja noda %s (%s) nije uspio: %s", name, step.id, HardeningSteps.message(e));
            s.fail(HardeningSteps.message(e));
        }
    }
}
