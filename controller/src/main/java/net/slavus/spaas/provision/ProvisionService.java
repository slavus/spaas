package net.slavus.spaas.provision;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Čarobnjak za novi node (spec 13): posao pripreme s koracima vidljivim u GUI-ju. HTTP poziv odmah vraća id posla;
 * sve sporo (SSH, skripta, build imagea {@code spaas/node}, WireGuard handshake) su koraci posla. Redoslijed je
 * {@link Phase}.
 *
 * <p>Node dobiva {@code origin: spaas}, a {@code nodes/<n>.yml} i {@code bootstrap/<n>.sh} commitaju se nakon
 * provjere pristupa i distribucije, s {@code provisioning: running}. Kod greške posao staje, a u {@code nodes/<n>.yml}
 * ostaje {@code provisioning: failed} i {@code provisioningStep} (id faze), pa {@link #resume} nastavlja od te faze
 * (skripta je idempotentna, pa je ponavljanje koraka sigurno). Nakon uspjeha oba polja se brišu.
 *
 * <p>Lozinka za prvi pristup vrijedi samo za prvu fazu ({@link PasswordBootstrap}); nikad nije u logu posla, auditu,
 * SQLiteu, gitu ni u porukama iznimaka, a niz se briše odmah nakon prve faze.
 */
@ApplicationScoped
public class ProvisionService {

    static final String AUDIT_ADDED = "node dodan (priprema)";
    static final String AUDIT_DONE = "node pripremljen";
    static final String AUDIT_FAILED = "priprema noda nije uspjela";
    /** Skripta pripreme na nodeu; pokreće se iz datoteke, pa skripta može zapisati svoj sažetak (BASH_SOURCE). */
    public static final String SCRIPT = "/etc/spaas/bootstrap.sh";
    static final String EDGE_NETWORK = "docker network inspect edge >/dev/null 2>&1 || docker network create edge";
    static final Duration HANDSHAKE_MAX_AGE = Duration.ofMinutes(3);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration SHORT_STEP = Duration.ofMinutes(15);
    private static final Duration LONG_STEP = Duration.ofMinutes(60);
    private static final int LOG_TAIL = 30;
    private static final Logger LOG = Logger.getLogger(ProvisionService.class);

    /** Faze posla pripreme, redom (spec 13, koraci 1–13). */
    public enum Phase {
        ACCESS("Pristup"),
        DISTRO("Host ključ i distribucija"),
        COMMIT("Commit nodes/<n>.yml i bootstrap/<n>.sh"),
        UPLOAD("Skripta pripreme na nodeu (" + SCRIPT + ")"),
        KEYS(BootstrapStep.KEYS, "Ključevi (authorized_keys)"),
        HOSTNAME("Hostname"),
        REPOS(BootstrapStep.REPOS, "Repozitoriji"),
        UPGRADE(BootstrapStep.UPGRADE, "Prvo ažuriranje sustava"),
        PACKAGES(BootstrapStep.PACKAGES, "Paketi iz profila"),
        DOCKER(BootstrapStep.DOCKER, "Docker i daemon.json"),
        SSHD("Ojačavanje sshd-a"),
        FAIL2BAN(BootstrapStep.FAIL2BAN, "fail2ban"),
        FIREWALL(BootstrapStep.FIREWALL, "Vatrozid"),
        WIREGUARD_TOOLS(BootstrapStep.WIREGUARD, "WireGuard alati"),
        SYSTEM(BootstrapStep.SYSTEM, "sysctl, journald, vrijeme i automatska ažuriranja"),
        SELINUX(BootstrapStep.SELINUX, "SELinux"),
        SPAAS_DIRS(BootstrapStep.SPAAS_DIRS, "Mape"),
        FULL_RUN("Cijela skripta (provjera i sažetak skripte)"),
        WIREGUARD("WireGuard"),
        EDGE_NETWORK("Mreža edge"),
        BACKUP("spaas-node i backup"),
        HANDSHAKE("WireGuard handshake s edgeom");

        final BootstrapStep script;
        final String title;

        Phase(String title) {
            this(null, title);
        }

        Phase(BootstrapStep script, String title) {
            this.script = script;
            this.title = title;
        }

        /** Id faze u {@code provisioningStep}, npr. {@code sshd}, {@code wireguard-tools}. */
        public String id() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        public String title() {
            return title;
        }

        static Optional<Phase> fromId(String id) {
            for (Phase p : values()) {
                if (p.id().equals(id)) return Optional.of(p);
            }
            return Optional.empty();
        }
    }

    /** Pregled skripte u čarobnjaku ({@code POST /api/nodes/preview}). {@code family}: rhel ili debian. */
    public record PreviewRequest(String name, List<String> profiles, List<String> extraPackages, String hook,
            String family, Integer port, String basePath) {}

    /** Probe uz potvrđen otisak: distribucija i hardver, ili {@code access=false} s razlogom. */
    public record ProbeInfo(boolean access, String accessError, DistroProbe.Result probe) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final Audit audit;
    private final WireguardService wireguard;
    private final BackupInstaller backup;
    private final PasswordBootstrap passwords;
    private final Supplier<String> controlKey;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    Duration handshakeTimeout = Duration.ofMinutes(3);
    Duration handshakePoll = Duration.ofSeconds(5);

    @Inject
    public ProvisionService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit,
            WireguardService wireguard, BackupInstaller backup, PasswordBootstrap passwords,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, audit, wireguard, backup, passwords,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " spaas-control");
    }

    /** {@code controlKey}: redak javnog ključa kontrolera za authorized_keys. */
    public ProvisionService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit,
            WireguardService wireguard, BackupInstaller backup, PasswordBootstrap passwords,
            Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.audit = audit;
        this.wireguard = wireguard;
        this.backup = backup;
        this.passwords = passwords;
        this.controlKey = controlKey;
    }

    // ---- HTTP ulazi (brzi; sve sporo je u poslu) ----

    /**
     * Pokreće pripremu novog noda i odmah vraća id posla. Provjere zahtjeva (ime, adresa, otisak, root, profili) su
     * prije posla i bacaju {@link IllegalArgumentException}; lozinka se tada odmah briše.
     */
    public String start(AddNodeRequest r, String user) {
        if (r == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        boolean claimed = false;
        try {
            NodeConfig candidate = validate(r);
            if (!running.add(candidate.name())) {
                throw new IllegalArgumentException("Priprema noda " + candidate.name() + " već radi");
            }
            claimed = true;
            char[] password = r.password();
            String id = jobs.start("Priprema noda " + candidate.name(), user,
                    job -> runJob(job, candidate, password, null, user));
            claimed = false; // posao oslobađa ime
            return id;
        } catch (RuntimeException e) {
            r.clearPassword();
            if (claimed) running.remove(r.name());
            throw e;
        }
    }

    /** Nastavak neuspjele pripreme ({@code POST /api/nodes/<n>/provision}) od zapisane faze. */
    public String resume(String name, String user) {
        ServiceName.validate(name);
        NodeConfig node = RepoLock.run(() -> {
            git.fetchAndFastForward();
            return ClusterState.load(git).nodes().get(name);
        });
        if (node == null) throw new NotFoundException();
        if (!node.provisionedBySpaas() || node.provisioning() == null) {
            throw new IllegalArgumentException("Node " + name + " nije u pripremi (nema provisioning: failed); "
                    + "nastavak pripreme je samo za node iz čarobnjaka čija priprema nije uspjela");
        }
        if (!running.add(name)) {
            throw new IllegalArgumentException("Priprema noda " + name + " već radi");
        }
        Phase from = Phase.fromId(node.provisioningStep()).orElse(Phase.KEYS);
        try {
            return jobs.start("Nastavak pripreme noda " + name + " (od koraka " + from.title() + ")", user,
                    job -> runJob(job, node, null, from, user));
        } catch (RuntimeException e) {
            running.remove(name);
            throw e;
        }
    }

    /** Generirana skripta za odabrane profile (pregled u čarobnjaku; ništa se ne sprema). */
    public String preview(PreviewRequest r) {
        if (r == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        ServiceName.validate(r.name());
        Distro.Family family = r.family() == null || r.family().isBlank() ? Distro.Family.DEBIAN
                : switch (r.family().toLowerCase(Locale.ROOT)) {
                    case "rhel" -> Distro.Family.RHEL;
                    case "debian" -> Distro.Family.DEBIAN;
                    default -> throw new IllegalArgumentException("family mora biti rhel ili debian");
                };
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        String basePath = basePath(r.basePath(), state);
        NodeConfig node = new NodeConfig(r.name(), "0.0.0.0", port(r.port()), "root", null, null, null,
                nullIfEmpty(r.profiles()), NodeConfig.Mode.SSH, basePath, nullIfEmpty(r.extraPackages()), blank(r.hook()),
                null, NodeConfig.ORIGIN_SPAAS, null);
        try {
            ProfileStore.forNode(state, node); // profili, paketi i hook prije ključa kontrolera
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        return BootstrapRenderer.forNode(state, node, family, List.of(controlKey.get()));
    }

    /**
     * Probe s potvrđenim otiskom: prijava ključem {@code spaas-control} (strogo prema {@code hostKey}) i čitanje
     * distribucije i hardvera. Bez ključa na nodeu (pristup lozinkom) vraća {@code access=false}; tada se
     * distribucija provjerava u prvom koraku posla, prije ikakve promjene.
     */
    public ProbeInfo probe(String address, int port, String hostKey, String basePath) {
        NodeConfig target = new NodeConfig("probe", address, port, "root", hostKey, null, null, null,
                NodeConfig.Mode.SSH, basePath);
        try (NodeExecutor ex = executors.forConfig(target)) {
            return new ProbeInfo(true, null, DistroProbe.probe(ex, basePath));
        } catch (HostKeyMismatchException e) {
            throw new IllegalArgumentException("Otisak host ključa ne odgovara: očekivano " + e.expected()
                    + ", dobiveno " + e.actual(), e);
        } catch (RuntimeException e) {
            return new ProbeInfo(false, "Prijava ključem spaas-control nije uspjela (" + e.getMessage()
                    + "); za novi node upiši lozinku za root", null);
        }
    }

    // ---- provjera zahtjeva ----

    private NodeConfig validate(AddNodeRequest r) {
        ServiceName.validate(r.name());
        require(r.address(), "adresa");
        require(r.hostKey(), "otisak host ključa (potvrđen u probi)");
        if (r.user() != null && !r.user().isBlank() && !r.user().equals("root")) {
            throw new IllegalArgumentException("Priprema noda u ovoj verziji radi samo kao root (zadan je korisnik "
                    + r.user().replaceAll("[^A-Za-z0-9._-]", "") + "); prijavi se kao root lozinkom ili ključem");
        }
        if (r.basePath() != null && !InitCommand.isValidBasePath(r.basePath())) {
            throw new IllegalArgumentException("Osnovna putanja mora biti apsolutna, bez '..' i ne smije biti '/': "
                    + r.basePath());
        }
        if (r.profiles() != null) {
            for (String p : r.profiles()) {
                if (p == null || !ServiceName.isValid(p)) throw new IllegalArgumentException("Neispravno ime profila");
            }
        }
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (state.nodes().containsKey(r.name())) {
                throw new IllegalArgumentException("Node već postoji: " + r.name());
            }
            NodeConfig node = new NodeConfig(r.name(), r.address().strip(), port(r.port()), "root", r.hostKey().strip(),
                    null, r.labels() == null || r.labels().isEmpty() ? null : r.labels(), nullIfEmpty(r.profiles()),
                    NodeConfig.Mode.SSH, basePath(r.basePath(), state), nullIfEmpty(r.extraPackages()),
                    blank(r.hook()), null, NodeConfig.ORIGIN_SPAAS, null);
            try {
                ProfileStore.forNode(state, node); // profili, paketi i hook prije posla
            } catch (IllegalStateException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            return node;
        });
    }

    // ---- posao ----

    /** Stanje jednog posla pripreme. */
    private final class Run {
        final Job job;
        final String name;
        final String user;
        NodeConfig node;
        DistroProbe.Result probe;
        boolean committed;
        Phase current = Phase.ACCESS;

        Run(Job job, NodeConfig node, String user, boolean committed) {
            this.job = job;
            this.name = node.name();
            this.node = node;
            this.user = user;
            this.committed = committed;
        }
    }

    /** Neuspjela faza; poruka je već u koraku posla. */
    private static final class PhaseFailed extends RuntimeException {
        final Phase phase;

        PhaseFailed(Phase phase, String message) {
            super(message, null, false, false);
            this.phase = phase;
        }
    }

    private void runJob(Job job, NodeConfig node, char[] password, Phase resumeFrom, String user) {
        Run run = new Run(job, node, user, resumeFrom != null);
        try {
            List<Phase> phases = phases(resumeFrom);
            if (resumeFrom == null) {
                try {
                    phase(run, Phase.ACCESS, () -> access(run, password));
                } finally {
                    if (password != null) Arrays.fill(password, '\0');
                }
            }
            for (Phase p : phases) {
                if (p == Phase.ACCESS) continue;
                if (p == Phase.EDGE_NETWORK && !isEdge(run)) continue;
                if (p == Phase.HANDSHAKE && isEdge(run)) continue;
                if (p == Phase.BACKUP) {
                    run.current = p;
                    if (!backup.installNode(run.name, job.step(Phase.BACKUP.title()))) {
                        throw new PhaseFailed(Phase.BACKUP, "spaas-node nije pokrenut");
                    }
                    continue;
                }
                phase(run, p, () -> execute(run, p));
            }
            finish(run);
        } catch (PhaseFailed e) {
            failed(run, e.phase, e.getMessage());
        } catch (RuntimeException e) {
            failed(run, run.current, e.getMessage());
            throw e;
        } finally {
            running.remove(run.name);
        }
    }

    /** Faze za novi node, ili za nastavak: provjera, commit i upload, pa od neuspjele faze dalje. */
    static List<Phase> phases(Phase resumeFrom) {
        List<Phase> all = List.of(Phase.values());
        if (resumeFrom == null) return all;
        List<Phase> out = new ArrayList<>(List.of(Phase.DISTRO, Phase.COMMIT, Phase.UPLOAD));
        Phase from = resumeFrom.ordinal() < Phase.KEYS.ordinal() ? Phase.KEYS : resumeFrom;
        out.addAll(all.subList(from.ordinal(), all.size()));
        return out;
    }

    private void phase(Run run, Phase p, Supplier<String> body) {
        run.current = p;
        JobStep step = run.job.step(p.title());
        try {
            step.ok(body.get());
        } catch (PhaseFailed e) {
            step.fail(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.warnf(e, "Priprema noda %s: korak %s nije uspio", run.name, p.id());
            step.fail(msg);
            throw new PhaseFailed(p, msg);
        }
    }

    private String access(Run run, char[] password) {
        if (password == null || password.length == 0) {
            return "bez lozinke: ključ spaas-control je već na nodeu";
        }
        run.probe = passwords.installKey(run.node, password, controlKey.get());
        return "ključ spaas-control upisan u authorized_keys; dalje samo ključem";
    }

    private String execute(Run run, Phase p) {
        return switch (p) {
            case DISTRO -> distro(run);
            case COMMIT -> commit(run);
            case UPLOAD -> upload(run);
            case HOSTNAME -> hostname(run);
            case SSHD -> sshd(run);
            case FULL_RUN -> script(run, null, LONG_STEP);
            case WIREGUARD -> wireguard(run);
            case EDGE_NETWORK -> {
                try (NodeExecutor ex = executors.forNode(run.name)) {
                    must(ex, EDGE_NETWORK, TIMEOUT);
                }
                yield "mreža edge postoji";
            }
            case HANDSHAKE -> handshake(run);
            default -> {
                if (p.script == null) throw new IllegalStateException("Faza bez izvršitelja: " + p);
                boolean slow = p == Phase.REPOS || p == Phase.UPGRADE || p == Phase.PACKAGES || p == Phase.DOCKER;
                yield script(run, p.script, slow ? LONG_STEP : SHORT_STEP);
            }
        };
    }

    /** Spajanje samo ključem uz strogu provjeru otiska; distribucija i hardver; nepodržana distribucija staje. */
    private String distro(Run run) {
        DistroProbe.Result probe;
        try (NodeExecutor ex = run.committed ? executors.forNode(run.name) : executors.forConfig(run.node)) {
            probe = DistroProbe.probe(ex, run.node.basePath());
        } catch (HostKeyMismatchException e) {
            throw new IllegalStateException("Otisak host ključa ne odgovara: očekivano " + e.expected()
                    + ", dobiveno " + e.actual(), e);
        }
        Distro d = probe.distro();
        run.probe = probe;
        return "host ključ " + run.node.hostKey() + "; " + d.id() + " " + d.version() + " (" + probe.family() + ")"
                + (probe.cpu() == null ? "" : ", " + probe.cpu() + " jezgri")
                + (probe.memMb() == null ? "" : ", " + probe.memMb() + " MB RAM")
                + (probe.diskGb() == null ? "" : ", disk " + probe.diskGb() + " GB")
                + (probe.dockerVersion() == null ? "" : ", Docker " + probe.dockerVersion());
    }

    /** {@code nodes/<n>.yml} ({@code provisioning: running}) i {@code bootstrap/<n>.sh} jednim commitom. */
    private String commit(Run run) {
        DistroProbe.Result probe = run.probe;
        NodeConfig.Os os = probe.distro().toOs();
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig current = state.nodes().get(run.name);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            NodeConfig node;
            if (!run.committed) {
                if (current != null) throw new IllegalStateException("Node već postoji: " + run.name);
                node = with(run.node, os, probe.hw(), probe.dockerVersion(), NodeConfig.PROVISIONING_RUNNING, null);
                writes.put(RepoPaths.nodeYml(run.name), RepoYaml.write(node));
            } else {
                if (current == null) throw new IllegalStateException("Node " + run.name + " više nije u repou");
                node = with(current, os, probe.hw(), probe.dockerVersion() == null ? current.dockerVersion()
                        : probe.dockerVersion(), NodeConfig.PROVISIONING_RUNNING, null);
                ObjectNode yml = yml(run.name);
                yml.set("os", RepoYaml.read(RepoYaml.write(os), ObjectNode.class));
                yml.set("hw", RepoYaml.read(RepoYaml.write(node.hw()), ObjectNode.class));
                if (node.dockerVersion() != null) yml.put("dockerVersion", node.dockerVersion());
                yml.put("provisioning", NodeConfig.PROVISIONING_RUNNING);
                yml.remove("provisioningStep");
                writes.put(RepoPaths.nodeYml(run.name), RepoYaml.write(yml));
            }
            byte[] script = BootstrapRenderer.forNode(state, node, List.of(controlKey.get()))
                    .getBytes(StandardCharsets.UTF_8);
            if (!git.read(RepoPaths.bootstrapScript(run.name)).map(b -> Arrays.equals(b, script)).orElse(false)) {
                writes.put(RepoPaths.bootstrapScript(run.name), script);
            }
            String commit = CommitPush.run(git, git.head(), writes, Set.of(),
                    "nodeovi: priprema " + run.name + (run.committed ? " (nastavak)" : ""), run.user);
            if (!run.committed) audit.record(run.user, AUDIT_ADDED, run.name);
            run.committed = true;
            run.node = node;
            return "commit " + abbrev(commit);
        });
    }

    private String upload(Run run) {
        byte[] script = RepoLock.run(() -> git.read(RepoPaths.bootstrapScript(run.name)).orElseThrow(
                () -> new IllegalStateException(RepoPaths.bootstrapScript(run.name) + " nije u repou")));
        try (NodeExecutor ex = executors.forNode(run.name)) {
            must(ex, "mkdir -p /etc/spaas && chmod 700 /etc/spaas", TIMEOUT);
            ex.write(SCRIPT, script, "700");
        }
        return SCRIPT + " (" + script.length + " B)";
    }

    /** Hostname samo na posve novom nodeu ({@code origin: spaas}); preuzeti server se nikad ne dira. */
    private String hostname(Run run) {
        if (!run.node.provisionedBySpaas()) {
            return "preskočeno: preuzeti server";
        }
        String name = run.name; // ServiceName: [a-z0-9-], ispravno ime računala
        try (NodeExecutor ex = executors.forNode(run.name)) {
            must(ex, "[ \"$(hostname)\" = '" + name + "' ] || hostnamectl set-hostname '" + name + "'", TIMEOUT);
        }
        return name;
    }

    private String sshd(Run run) {
        Map<String, String> expected = RepoLock.run(() -> {
            Profile p = ProfileStore.forNode(ClusterState.load(git), run.node);
            return p.sshd() == null ? Map.<String, String>of() : p.sshd();
        });
        try (NodeExecutor old = executors.forNode(run.name)) {
            SshdHardening.apply(old, () -> executors.forNode(run.name), stepCommand(BootstrapStep.SSHD), expected,
                    run.job::log);
        }
        return "drop-in " + SshdHardening.DROPIN + ", reload, nova sesija radi";
    }

    static String stepCommand(BootstrapStep step) {
        return "bash " + SCRIPT + (step == null ? "" : " --step " + step.scriptName());
    }

    /** Korak skripte iz datoteke na nodeu; {@code step == null}: cijela skripta (zapisuje sažetak skripte). */
    private String script(Run run, BootstrapStep step, Duration timeout) {
        ExecResult r;
        try (NodeExecutor ex = executors.forNode(run.name)) {
            r = ex.exec(stepCommand(step), timeout);
        }
        String tail = tail(r);
        if (!tail.isEmpty()) run.job.log(tail);
        if (!r.ok()) {
            throw new IllegalStateException("Skripta pripreme" + (step == null ? "" : " (korak " + step.scriptName()
                    + ")") + " nije uspjela (izlaz " + r.exitCode() + "): " + SshdHardening.tail(r));
        }
        return step == null ? "svi koraci bez greške" : "bash " + SCRIPT + " --step " + step.scriptName();
    }

    /** WireGuard noda; ako edge još nema WireGuard (prvi node uz edge), najprije edge (edge se postavlja prvi). */
    private String wireguard(Run run) {
        String edge = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        boolean edgeReady = edge == null || run.name.equals(edge)
                || RepoLock.run(() -> git.read(RepoPaths.wgPeer(edge)).isPresent());
        if (!edgeReady) {
            run.job.log("edge " + edge + " još nema WireGuard; postavlja se prvi");
            String edgeIp = wireguard.setupNode(edge, null, run.user);
            run.job.log("edge " + edge + ": wg IP " + edgeIp);
        }
        return "wg IP " + wireguard.setupNode(run.name, null, run.user);
    }

    private String handshake(Run run) {
        long deadline = System.nanoTime() + handshakeTimeout.toNanos();
        while (true) {
            Optional<Duration> age = wireguard.handshakeAge(run.name);
            if (age.isPresent() && age.get().compareTo(HANDSHAKE_MAX_AGE) < 0) {
                return "zadnji handshake prije " + age.get().toSeconds() + " s";
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("Nema WireGuard handshakea noda " + run.name + " s edgeom u "
                        + handshakeTimeout.toMinutes() + " min; provjeri 'wg show' na nodeu i edgeu i je li UDP "
                        + BootstrapRenderer.WG_PORT + " na edgeu dostupan");
            }
            try {
                Thread.sleep(handshakePoll.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Čekanje WireGuard handshakea prekinuto", e);
            }
        }
    }

    private boolean isEdge(Run run) {
        return RepoLock.run(() -> run.name.equals(ClusterState.load(git).cluster().edgeNode()));
    }

    /** Uspjeh: {@code provisioning} i {@code provisioningStep} se brišu, a verzija Dockera osvježava. */
    private void finish(Run run) {
        JobStep step = run.job.step("Commit: node pripremljen");
        try {
            String docker = null;
            try (NodeExecutor ex = executors.forNode(run.name)) {
                ExecResult r = ex.exec("docker version --format '{{.Server.Version}}'", TIMEOUT);
                if (r.ok() && r.stdout().strip().matches("[0-9][0-9A-Za-z.+~-]{0,63}")) docker = r.stdout().strip();
            } catch (RuntimeException e) {
                LOG.debugf(e, "Verzija Dockera na %s nije pročitana", run.name);
            }
            String dockerVersion = docker;
            String commit = RepoLock.run(() -> {
                git.fetchAndFastForward();
                ObjectNode yml = yml(run.name);
                yml.remove("provisioning");
                yml.remove("provisioningStep");
                if (dockerVersion != null) yml.put("dockerVersion", dockerVersion);
                String c = CommitPush.run(git, git.head(), Map.of(RepoPaths.nodeYml(run.name), RepoYaml.write(yml)),
                        Set.of(), "nodeovi: " + run.name + " pripremljen", run.user);
                audit.record(run.user, AUDIT_DONE, run.name);
                return c;
            });
            step.ok("commit " + abbrev(commit));
        } catch (RuntimeException e) {
            LOG.warnf(e, "Zapis kraja pripreme noda %s nije uspio", run.name);
            step.fail(e.getMessage());
        }
    }

    /** Greška: posao staje; ako je node već u repou, ostaje s {@code provisioning: failed} i fazom za nastavak. */
    private void failed(Run run, Phase phase, String message) {
        if (!run.committed) {
            run.job.log("Node nije zapisan u repo (greška prije commita); ponovi čarobnjak");
            return;
        }
        try {
            RepoLock.run(() -> {
                git.fetchAndFastForward();
                if (git.read(RepoPaths.nodeYml(run.name)).isEmpty()) return;
                ObjectNode yml = yml(run.name);
                yml.put("provisioning", NodeConfig.PROVISIONING_FAILED);
                yml.put("provisioningStep", phase.id());
                CommitPush.run(git, git.head(), Map.of(RepoPaths.nodeYml(run.name), RepoYaml.write(yml)), Set.of(),
                        "nodeovi: priprema " + run.name + " nije uspjela (" + phase.id() + ")", run.user);
                audit.record(run.user, AUDIT_FAILED, run.name + " (" + phase.id() + ")");
            });
            run.job.log("Priprema se može nastaviti od koraka '" + phase.title() + "' (POST /api/nodes/" + run.name
                    + "/provision)");
        } catch (RuntimeException e) {
            LOG.warnf(e, "Zapis neuspjele pripreme noda %s nije uspio", run.name);
            run.job.log("Zapis stanja provisioning: failed nije uspio: " + e.getMessage());
        }
    }

    // ---- pomoćno ----

    /** {@code nodes/<n>.yml} kao stablo (polja koja ova klasa ne zna ostaju). Zovi unutar RepoLocka. */
    private ObjectNode yml(String name) {
        return RepoYaml.read(git.read(RepoPaths.nodeYml(name)).orElseThrow(
                () -> new IllegalStateException(RepoPaths.nodeYml(name) + " nije u repou")), ObjectNode.class);
    }

    private static NodeConfig with(NodeConfig n, NodeConfig.Os os, NodeConfig.Hw hw, String dockerVersion,
            String provisioning, String provisioningStep) {
        return new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(), n.wgIp(), n.labels(),
                n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(), os, n.origin(), n.firewallAllow(), hw,
                dockerVersion, provisioning, provisioningStep);
    }

    private static void must(NodeExecutor ex, String command, Duration timeout) {
        ExecResult r = ex.exec(command, timeout);
        if (!r.ok()) {
            throw new IllegalStateException("Naredba '" + command + "' nije uspjela: " + r.stderr().strip());
        }
    }

    private static String tail(ExecResult r) {
        String text = (r.stdout() + "\n" + r.stderr()).strip();
        if (text.isEmpty()) return "";
        String[] lines = text.split("\n");
        int from = Math.max(0, lines.length - LOG_TAIL);
        return String.join("\n", Arrays.copyOfRange(lines, from, lines.length));
    }

    private static String basePath(String raw, ClusterState state) {
        String p = raw == null || raw.isBlank() ? state.cluster().basePath() : raw;
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    private static int port(Integer port) {
        int p = port == null ? 22 : port;
        if (p < 1 || p > 65535) throw new IllegalArgumentException("Neispravan SSH port: " + p);
        return p;
    }

    private static <T> List<T> nullIfEmpty(List<T> l) {
        return l == null || l.isEmpty() ? null : l;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String abbrev(String commit) {
        return commit == null ? "-" : commit.substring(0, Math.min(8, commit.length()));
    }

    private static void require(String v, String what) {
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Nedostaje " + what);
    }
}
