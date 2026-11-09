package net.slavus.spaas.adopt;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.slavus.spaas.adopt.NodeHardening.Step;
import net.slavus.spaas.adopt.NodeHardening.StepRequest;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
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
import org.jboss.logging.Logger;

/**
 * Izvršitelji koraka postupnog ojačavanja ({@link Step}); provjere, stanje i poslove vodi {@link NodeHardening}, a
 * povratak {@link HardeningRevert}. Svaki korak koji mijenja node najprije sprema kopiju ({@link AdoptBackup}), a ako
 * promjena ne uspije, stanje se odmah vraća kroz postojeću sesiju ({@link RolledBack}). Repo se mijenja tek nakon
 * uspjele promjene na nodeu.
 */
final class HardeningSteps {

    static final String STEP_SCRIPT = "/etc/spaas/adopt-step.sh";
    static final String AUDIT_NFT = "/etc/spaas/adopt-audit.nft";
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
    static final String CONTAINERS_ALL = "if command -v docker >/dev/null 2>&1; then docker ps -aq; fi";
    static final String CONTAINERS_RUNNING = "if command -v docker >/dev/null 2>&1; then docker ps -q; fi";
    static final String LIVE_RESTORE = "docker info --format '{{.LiveRestoreEnabled}}'";
    /** AVC odbijanja od pokretanja po procesu (SELinux permissive: što bi u enforcing načinu stalo). */
    static final String AVC = "ausearch -m avc -ts boot -i 2>/dev/null | grep -oE 'comm=[^ ]+' | sort | uniq -c "
            + "| sort -rn | head -n 20";
    /** Datoteke koje skripta može dirati, a kopija ih ne sprema (tajne ili sistemski popisi korisnika). */
    private static final Set<String> NOT_BACKED_UP = Set.of("/etc/passwd", "/etc/shadow", "/etc/sudoers",
            "/etc/os-release");
    static final Pattern WORD = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration SHORT = Duration.ofMinutes(15);
    private static final Duration LONG = Duration.ofMinutes(60);
    private static final int LOG_TAIL = 30;
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(HardeningSteps.class);

    /** Posao jednog koraka na jednom nodeu. */
    static final class Run {
        final Job job;
        final String name;
        final String user;
        /** Poziva se odmah nakon kopije (redak u stanju running s kopijom, za povratak i nakon pada). */
        final Consumer<String> backupTaken;
        NodeConfig node;
        Distro.Family family;
        /** Distribucija pročitana s noda kad je nema u {@code nodes/<n>.yml} (zapisuje se uz commit). */
        NodeConfig.Os discoveredOs;
        String backup;

        Run(Job job, String name, String user, Consumer<String> backupTaken) {
            this.job = job;
            this.name = name;
            this.user = user;
            this.backupTaken = backupTaken;
        }
    }

    /** Rezultat koraka: direktorij kopije (null ako ništa nije mijenjano), sažetak i JSON za SQLite. */
    record Outcome(String backup, String detail, String data) {}

    /** Promjena nije uspjela, a stanje je vraćeno iz kopije. */
    static final class RolledBack extends RuntimeException {
        RolledBack(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final GitStore git;
    private final NodeExecutors executors;
    private final Supplier<String> controlKey;
    HardeningRevert revert;

    HardeningSteps(GitStore git, NodeExecutors executors, Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.controlKey = controlKey;
    }

    /** Node iz repoa (svježe) i obitelj distribucije ({@code os.family}, inače {@code /etc/os-release}). */
    void load(Run run, NodeExecutor ex) {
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
            Distro d = Distro.parse(os.stdout());
            run.family = d.family();
            run.discoveredOs = d.toOs();
        }
    }

    /** Kopija prije promjene; redak koraka odmah prelazi u running s tom kopijom. */
    String backup(Run run, NodeExecutor ex, Step step, List<String> files, List<String> dirs,
            Map<String, String> meta) {
        String dir = AdoptBackup.create(ex, step.id(), files, dirs, meta);
        run.backup = dir;
        run.backupTaken.accept(dir);
        return dir;
    }

    /**
     * Promjena nakon kopije {@code backup}; ako ne uspije, stanje se vraća iz kopije (kroz postojeću sesiju {@code ex})
     * i baca {@link RolledBack}. {@code data}: podaci koraka za povratak (ključevi: premješteni retci).
     */
    void changeOrRollback(Run run, NodeExecutor ex, Step step, String backup, String data, Runnable change) {
        try {
            change.run();
        } catch (RuntimeException e) {
            String msg = message(e);
            run.job.log("✗ " + msg + "; vraćam stanje iz " + backup);
            try {
                revert.actions(run, ex, step, backup, data, true);
            } catch (RuntimeException r) {
                throw new IllegalStateException(msg + "; povratak iz " + backup + " nije uspio (" + message(r)
                        + "), provjeri node ručno i vrati korak (revert)", e);
            }
            throw new RolledBack(msg + "; stanje je vraćeno iz " + backup, e);
        }
    }

    // ---- koraci ----

    Outcome keys(Run run, NodeExecutor ex) {
        List<String> keys = clusterKeys();
        String current = ex.read(AuthorizedKeysBlock.PATH).map(b -> new String(b, StandardCharsets.UTF_8))
                .orElse(null);
        AuthorizedKeysBlock.Merge m = AuthorizedKeysBlock.merge(current, keys);
        if (m.content().equals(current)) {
            return new Outcome(null, "bez promjene: blok spaas već sadrži " + keys.size() + " ključ(a)", null);
        }
        String data = json(m.kept());
        String backup = backup(run, ex, Step.KEYS, List.of(AuthorizedKeysBlock.PATH), List.of(), Map.of());
        changeOrRollback(run, ex, Step.KEYS, backup, data, () -> {
            must(ex, "mkdir -p /root/.ssh && chmod 700 /root/.ssh", TIMEOUT);
            ex.write(AuthorizedKeysBlock.PATH, m.content().getBytes(StandardCharsets.UTF_8), "600");
            newSession(run);
        });
        return new Outcome(backup, "blok spaas: " + keys.size() + " ključ(a); postojeći ključevi ostaju"
                + (m.kept().isEmpty() ? "" : "; " + m.kept().size() + " redak(a) iz starog bloka premješteno izvan "
                        + "bloka"), data);
    }

    /** Ključ spaas-control i ispravni ključevi iz {@code cluster/ssh-keys/*.pub} (Task 8 ih održava). */
    List<String> clusterKeys() {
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

    Outcome fail2ban(Run run, NodeExecutor ex) {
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
        String backup = backup(run, ex, Step.FAIL2BAN, List.of(JAIL), List.of(JAIL_D), meta);
        changeOrRollback(run, ex, Step.FAIL2BAN, backup, null, () -> {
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

    Outcome firewallAudit(Run run, NodeExecutor ex, HardeningStore.Row previous, StepRequest req) {
        FirewallAudit.Result result = FirewallAudit.discover(ex, run.node.sshPort());
        String data = json(result);
        result.warnings().forEach(w -> run.job.log("upozorenje: " + w));
        String summary = result.ports().size() + " port(ova) u upotrebi: " + String.join(", ", result.keys())
                + (result.warnings().isEmpty() ? "" : "; " + result.warnings().size() + " upozorenje(a)");
        if (previous != null && NodeHardening.DONE.equals(previous.state())) {
            // ponovljena revizija: način bilježenja je već uključen, kopija iz prve revizije ostaje za povratak
            return new Outcome(previous.backup(), summary + "; revizija osvježena", data);
        }
        String backup;
        String mode;
        if ("active".equals(svc(ex, "is-active", "firewalld"))) {
            List<String> diff = FirewalldConsistency.differences(ex);
            if (!diff.isEmpty()) {
                if (req == null || !Boolean.TRUE.equals(req.confirmRuntimeToPermanent())) {
                    throw new IllegalStateException(FirewalldConsistency.message(diff,
                            "Način bilježenja (--set-log-denied)"));
                }
                // zasebno potvrđena radnja s vlastitom kopijom; povratak revizije je ne poništava
                String saved = AdoptBackup.create(ex, "runtime-to-permanent", List.of("/etc/firewalld/direct.xml"),
                        List.of("/etc/firewalld/zones", "/etc/firewalld/policies"), Map.of());
                run.job.log("firewalld: runtime → permanent (potvrđeno; prijašnje permanent datoteke u " + saved
                        + ")");
                must(ex, "firewall-cmd --runtime-to-permanent", TIMEOUT);
                FirewalldConsistency.require(ex, "Način bilježenja (--set-log-denied)");
            }
            String old = ex.exec("firewall-cmd --get-log-denied", TIMEOUT).stdout().strip();
            if (!WORD.matcher(old).matches()) {
                throw new IllegalStateException("firewall-cmd --get-log-denied nije vratio ispravnu vrijednost: "
                        + old);
            }
            backup = backup(run, ex, Step.FIREWALL_AUDIT, List.of(FIREWALLD_CONF), List.of(),
                    Map.of("mode", "firewalld", "logDenied", old));
            changeOrRollback(run, ex, Step.FIREWALL_AUDIT, backup, null,
                    () -> must(ex, "firewall-cmd --set-log-denied=all", TIMEOUT));
            mode = "firewalld bilježi odbijene pakete (LogDenied=all, prije " + old + "); zona nije promijenjena";
        } else if (ex.exec("command -v nft", TIMEOUT).ok()) {
            backup = backup(run, ex, Step.FIREWALL_AUDIT, List.of(AUDIT_NFT), List.of(), Map.of("mode", "nft"));
            changeOrRollback(run, ex, Step.FIREWALL_AUDIT, backup, null, () -> {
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

    /**
     * Deny uz potvrđene portove. Prije ikakve promjene: svježa revizija (novi port u upotrebi od revizije zaustavlja
     * korak), na RHEL-u provjera Dockera i firewalld-a. Skripta nastaje u memoriji, a repo ({@code firewallAllow},
     * {@code firewallPolicy: deny}, skripta) se commita tek nakon uspjele promjene i nove SSH sesije.
     */
    Outcome firewallDeny(Run run, NodeExecutor ex, List<String> allow, StepRequest req, FirewallAudit.Result audited) {
        FirewallAudit.Result fresh = FirewallAudit.discover(ex, run.node.sshPort());
        Set<String> known = new TreeSet<>(audited.keys());
        known.addAll(allow);
        List<String> appeared = fresh.keys().stream().filter(k -> !known.contains(k)).toList();
        if (!appeared.isEmpty()) {
            throw new IllegalStateException("Od revizije su u upotrebi novi portovi: " + String.join(", ", appeared)
                    + "; ponovi reviziju (firewall-audit) pa potvrdi portove. Ništa nije promijenjeno");
        }
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("spaasTable", ex.exec("nft list table inet spaas >/dev/null 2>&1", TIMEOUT).ok() ? "present"
                : "absent");
        meta.put("unitEnabled", svc(ex, "is-enabled", "spaas-firewall.service"));
        List<String> files = new ArrayList<>(FIREWALL_FILES);
        if (run.family == Distro.Family.RHEL) {
            String active = svc(ex, "is-active", "firewalld");
            if ("active".equals(active)) {
                FirewalldConsistency.require(ex, "Korak firewall-deny");
            } else {
                dockerRestartCheck(ex, req);
            }
            meta.put("firewalldActive", active);
            meta.put("firewalldEnabled", svc(ex, "is-enabled", "firewalld"));
            String zone = "active".equals(active)
                    ? ex.exec("firewall-cmd --get-default-zone", TIMEOUT).stdout().strip() : "";
            meta.put("defaultZone", WORD.matcher(zone).matches() ? zone : "unknown");
            files.addAll(FIREWALLD_FILES);
        }
        NodeConfig target = with(run.node, allow, NodeConfig.FIREWALL_DENY, run.discoveredOs);
        List<String> keys = clusterKeys();
        // tek nakon revizije i potvrde: skripta preuzetog servera s portovima postojećih servisa
        String script = RepoLock.run(() -> BootstrapRenderer.forNode(ClusterState.load(git), target, run.family, keys,
                true));
        String backup = backup(run, ex, Step.FIREWALL_DENY, files, List.of(), meta);
        changeOrRollback(run, ex, Step.FIREWALL_DENY, backup, null, () -> {
            upload(ex, script);
            runScript(run, ex, "bash " + ProvisionService.SCRIPT + " --step firewall", SHORT);
            newSession(run);
            commitNode(run, target, script, "nodeovi: vatrozid preuzetog servera " + run.name
                    + " (deny, potvrđeni portovi: " + String.join(", ", allow) + ")");
        });
        run.node = target;
        return new Outcome(backup, "deny; dopušteno: " + String.join(", ", allow) + " i "
                + BootstrapRenderer.WG_PORT + "/udp", json(allow));
    }

    /**
     * RHEL bez pokrenutog firewalld-a: skripta ga pokreće i restarta Docker (zona docker). S kontejnerima bez
     * live-restore restart bi ih zaustavio, pa se korak odbija; inače restart traži izričitu potvrdu.
     */
    private static void dockerRestartCheck(NodeExecutor ex, StepRequest req) {
        if (!"active".equals(svc(ex, "is-active", "docker"))) return;
        ExecResult ps = ex.exec(CONTAINERS_RUNNING, TIMEOUT);
        boolean running = !ps.ok() || !ps.stdout().isBlank();
        String liveRestore = ex.exec(LIVE_RESTORE, TIMEOUT).stdout().strip();
        if (running && !"true".equals(liveRestore)) {
            throw new IllegalStateException("firewalld ne radi, pa ga korak pokreće, a Docker se tada mora restartati "
                    + "da dobije zonu docker. Kontejneri rade bez live-restore (" + (liveRestore.isEmpty() ? "nepoznato"
                    : liveRestore) + "), pa bi ih restart zaustavio. Uključi live-restore (\"live-restore\": true u "
                    + "daemon.json pa systemctl reload docker) i ponovi. Ništa nije promijenjeno");
        }
        if (req == null || !Boolean.TRUE.equals(req.confirmDockerRestart())) {
            throw new IllegalStateException("firewalld ne radi, pa ga korak pokreće i restarta Docker (zona docker; "
                    + "uz live-restore kontejneri rade dalje). Potvrdi restart Dockera s confirmDockerRestart: true. "
                    + "Ništa nije promijenjeno");
        }
    }

    Outcome passwordOff(Run run, NodeExecutor ex) {
        Map<String, String> expected = RepoLock.run(() -> {
            Profile p = ProfileStore.forNode(ClusterState.load(git), run.node);
            return p.sshd() == null ? Map.<String, String>of() : p.sshd();
        });
        String script = stepScript(run, BootstrapStep.SSHD);
        String backup = backup(run, ex, Step.PASSWORD_OFF, List.of(SshdHardening.DROPIN, SshdHardening.LEGACY),
                List.of(), Map.of());
        changeOrRollback(run, ex, Step.PASSWORD_OFF, backup, null, () -> {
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

    /**
     * Skripta profila s {@code --skip-upgrade}. Preskočeni koraci (ključevi, fail2ban, lozinka) se ne izvode, a
     * vatrozid samo uz {@code firewallPolicy: deny} (napravljen korak firewall-deny).
     */
    Outcome profile(Run run, NodeExecutor ex, StepRequest req, Map<String, HardeningStore.Row> rows) {
        Profile p = RepoLock.run(() -> ProfileStore.forNode(ClusterState.load(git), run.node));
        preAudit(run, ex, p, req);
        Set<BootstrapStep> excluded = EnumSet.noneOf(BootstrapStep.class);
        if (NodeHardening.SKIPPED.equals(NodeHardening.state(rows, Step.KEYS))) excluded.add(BootstrapStep.KEYS);
        if (NodeHardening.SKIPPED.equals(NodeHardening.state(rows, Step.FAIL2BAN))) {
            excluded.add(BootstrapStep.FAIL2BAN);
        }
        if (NodeHardening.SKIPPED.equals(NodeHardening.state(rows, Step.PASSWORD_OFF))) {
            excluded.add(BootstrapStep.SSHD);
        }
        NodeConfig target = with(run.node, run.node.firewallAllow(), run.node.firewallPolicy(), run.discoveredOs);
        boolean firewall = NodeConfig.FIREWALL_DENY.equals(target.effectiveFirewallPolicy());
        List<String> keys = clusterKeys();
        String script = RepoLock.run(() -> BootstrapRenderer.forNode(ClusterState.load(git), target, run.family, keys,
                true));
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("docker", svc(ex, "is-active", "docker"));
        meta.put("fail2ban", svc(ex, "is-active", "fail2ban"));
        String backup = backup(run, ex, Step.PROFILE, profileFiles(p), List.of(JAIL_D), meta);
        changeOrRollback(run, ex, Step.PROFILE, backup, null, () -> {
            upload(ex, script);
            String base = "bash " + ProvisionService.SCRIPT + " --skip-upgrade";
            if (excluded.isEmpty()) {
                runScript(run, ex, base, LONG);
            } else {
                run.job.log("preskočeni koraci se ne izvode: " + excluded.stream().map(BootstrapStep::scriptName)
                        .toList());
                for (BootstrapStep s : BootstrapStep.values()) {
                    if (excluded.contains(s) || s == BootstrapStep.FIREWALL && !firewall) continue;
                    runScript(run, ex, base + " --step " + s.scriptName(), LONG);
                }
            }
            newSession(run);
            commitNode(run, target, script, "nodeovi: skripta profila preuzetog servera " + run.name);
        });
        return new Outcome(backup, (excluded.isEmpty() ? "cijela skripta profila" : "skripta profila bez "
                + "preskočenih koraka " + excluded.stream().map(BootstrapStep::scriptName).toList())
                + ", bez ažuriranja OS-a (--skip-upgrade)" + (firewall ? "" : "; vatrozid odgođen"), null);
    }

    /**
     * Revizija prije primjene profila, samo čitanjem: razlike u daemon.json (opasni ključevi uz postojeće kontejnere
     * odbijaju korak) i SELinux (permissive ili nepoznato → enforcing traži {@code confirmSelinux}).
     */
    private void preAudit(Run run, NodeExecutor ex, Profile p, StepRequest req) {
        var s = run.job.step("Revizija prije primjene (Docker, SELinux)");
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
        Map<String, Object> old = ex.read(DAEMON_JSON).map(HardeningSteps::jsonObject).orElse(Map.of());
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
        if (changed.contains("userland-proxy") && Boolean.FALSE.equals(merged.get("userland-proxy"))) {
            notes.add("UPOZORENJE: userland-proxy false (nakon restarta Dockera): objavljeni portovi više ne idu kroz "
                    + "docker-proxy, pa veze s hosta na 127.0.0.1:<port> i hairpin promet prema objavljenim portovima "
                    + "ovise o pravilima Dockera; provjeri servise koji se spajaju na objavljene portove preko "
                    + "localhosta");
        }
        return notes;
    }

    private List<String> selinuxAudit(Run run, NodeExecutor ex, Profile p, StepRequest req) {
        if (run.family != Distro.Family.RHEL || !"enforcing".equals(p.selinux())) return List.of();
        ExecResult g = ex.exec("getenforce", TIMEOUT);
        String mode = g.ok() ? g.stdout().strip() : "";
        if (mode.equalsIgnoreCase("Disabled")) {
            return List.of("SELinux je isključen; skripta ga ne uključuje (traži relabel i ponovno pokretanje)");
        }
        if (mode.equalsIgnoreCase("Enforcing")) return List.of();
        String note;
        if (mode.equalsIgnoreCase("Permissive")) {
            ExecResult avc = ex.exec(AVC, TIMEOUT);
            List<String> lines = avc.stdout().lines().map(String::strip).filter(l -> !l.isEmpty())
                    .map(l -> l.replaceAll("[^A-Za-z0-9 =._-]", "")).toList();
            String list = lines.isEmpty() ? "nema AVC odbijanja od pokretanja" : String.join(", ", lines);
            note = "SELinux je permissive, a profil traži enforcing (vrijedi nakon sljedećeg ponovnog pokretanja); "
                    + "AVC odbijanja od pokretanja (ti procesi bi u enforcing načinu bili blokirani): " + list;
        } else {
            note = "stanje SELinuxa nije pročitano (getenforce: " + (g.ok() ? mode.replaceAll("[^A-Za-z0-9 ]", "")
                    : "greška " + g.exitCode()) + "), a profil traži enforcing (vrijedi nakon ponovnog pokretanja)";
        }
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
        files.add(AuthorizedKeysBlock.PATH);
        for (Profile.FileSpec f : p.files() == null ? List.<Profile.FileSpec>of() : p.files()) {
            if (f != null && f.path() != null) files.add(f.path());
        }
        return List.copyOf(files);
    }

    // ---- repo ----

    /**
     * {@code nodes/<n>.yml} ({@code firewallAllow}, {@code firewallPolicy} i distribucija ako je nije bilo) i
     * {@code bootstrap/<n>.sh} jednim commitom.
     */
    private void commitNode(Run run, NodeConfig target, String script, String message) {
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            ObjectNode yml = yml(run.name);
            if (target.firewallAllow() == null) {
                yml.remove("firewallAllow");
            } else {
                ArrayNode arr = yml.putArray("firewallAllow");
                target.firewallAllow().forEach(arr::add);
            }
            if (target.firewallPolicy() == null) yml.remove("firewallPolicy");
            else yml.put("firewallPolicy", target.firewallPolicy());
            if (!yml.has("os") && target.os() != null) {
                yml.set("os", RepoYaml.read(RepoYaml.write(target.os()), ObjectNode.class));
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.nodeYml(run.name), RepoYaml.write(yml));
            writes.put(RepoPaths.bootstrapScript(run.name), script.getBytes(StandardCharsets.UTF_8));
            CommitPush.run(git, git.head(), writes, Set.of(), message, run.user);
        });
    }

    /**
     * Vatrozid odgođen ({@code firewallPolicy: deferred}, bez {@code firewallAllow}); skripta u repou se iscrtava
     * iznova (bez koraka vatrozida), ili se briše ako se ne može iscrtati (distribucija nije zapisana). Za preskakanje
     * i povratak deny-a: u gitu nikad ne ostaje deny skripta preuzetog servera.
     */
    void commitDeferred(String name, String user, String message) {
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig n = state.nodes().get(name);
            if (n == null) throw new IllegalStateException("Node " + name + " više nije u repou");
            NodeConfig target = with(n, null, NodeConfig.FIREWALL_DEFERRED, null);
            ObjectNode yml = yml(name);
            yml.remove("firewallAllow");
            yml.put("firewallPolicy", NodeConfig.FIREWALL_DEFERRED);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            Set<String> deletes = new java.util.HashSet<>();
            writes.put(RepoPaths.nodeYml(name), RepoYaml.write(yml));
            String path = RepoPaths.bootstrapScript(name);
            if (git.read(path).isPresent()) {
                if (target.os() != null && target.os().family() != null) {
                    String s = BootstrapRenderer.forNode(state, target, Distro.family(target), clusterKeys(), true);
                    writes.put(path, s.getBytes(StandardCharsets.UTF_8));
                } else {
                    deletes.add(path);
                }
            }
            CommitPush.run(git, git.head(), writes, deletes, message, user);
        });
    }

    private ObjectNode yml(String name) {
        return RepoYaml.read(git.read(RepoPaths.nodeYml(name)).orElseThrow(
                () -> new IllegalStateException(RepoPaths.nodeYml(name) + " nije u repou")), ObjectNode.class);
    }

    static NodeConfig with(NodeConfig n, List<String> allow, String policy, NodeConfig.Os discoveredOs) {
        return new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(), n.wgIp(), n.labels(),
                n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(),
                n.os() != null ? n.os() : discoveredOs, n.origin(), allow == null ? null : List.copyOf(allow), n.hw(),
                n.dockerVersion(), n.provisioning(), n.provisioningStep(), policy);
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
    void newSession(Run run) {
        try (NodeExecutor fresh = executors.forNode(run.name)) {
            ExecResult r = fresh.exec("true", TIMEOUT);
            if (!r.ok()) throw new IllegalStateException("naredba u novoj sesiji vratila je " + r.exitCode());
        } catch (RuntimeException e) {
            throw new IllegalStateException("Nova SSH sesija nakon promjene nije uspjela (" + message(e) + ")", e);
        }
        run.job.log("nova SSH sesija radi");
    }

    private static boolean containers(NodeExecutor ex) {
        ExecResult r = ex.exec(CONTAINERS_ALL, TIMEOUT);
        // ne zna se: smatra se da kontejneri postoje (kao skripta)
        return !r.ok() || !r.stdout().isBlank();
    }

    static String svc(NodeExecutor ex, String what, String unit) {
        String s = ex.exec("systemctl " + what + " " + unit, TIMEOUT).stdout().strip();
        return WORD.matcher(s).matches() ? s : "unknown";
    }

    static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static <T> T fromJson(String s, TypeReference<T> type) {
        try {
            return JSON.readValue(s, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Zapis koraka nije ispravan JSON", e);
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

    static void must(NodeExecutor ex, String command, Duration timeout) {
        ExecResult r = ex.exec(command, timeout);
        if (!r.ok()) {
            throw new IllegalStateException("'" + command + "' nije uspjelo: " + r.stderr().strip());
        }
    }

    /** Naredba čiji neuspjeh ne prekida povratak (npr. usluga koja ne postoji). */
    static void quiet(NodeExecutor ex, String command) {
        try {
            ExecResult r = ex.exec(command, TIMEOUT);
            if (!r.ok()) LOG.debugf("'%s' nije uspjelo: %s", command, r.stderr().strip());
        } catch (RuntimeException e) {
            LOG.debugf(e, "'%s' nije uspjelo", command);
        }
    }

    static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
