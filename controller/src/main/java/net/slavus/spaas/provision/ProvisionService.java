package net.slavus.spaas.provision;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.adopt.NodeModeService;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Čarobnjak za novi node (spec 13): posao pripreme s koracima vidljivim u GUI-ju. HTTP poziv odmah vraća id posla;
 * sve sporo (SSH, skripta, build imagea {@code spaas/node}, WireGuard handshake) su koraci posla. Redoslijed je
 * {@link Phase}, a faze izvodi {@link ProvisionSteps}.
 *
 * <p>Čarobnjak priprema samo novi, prazan server ({@link HostInUseCheck}); server s postojećim servisima ide
 * preuzimanjem. Node dobiva {@code origin: spaas}, a {@code nodes/<n>.yml} i {@code bootstrap/<n>.sh} commitaju se
 * nakon provjere pristupa, distribucije i edgea, s {@code provisioning: running}. Kod greške posao staje, a u
 * {@code nodes/<n>.yml} ostaje {@code provisioning: failed} i {@code provisioningStep} (id faze), pa {@link #resume}
 * nastavlja od te faze (skripta je idempotentna, pa je ponavljanje koraka sigurno). Nakon uspjeha oba polja se brišu.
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
    static final String EDGE_NETWORK = ProvisionSteps.EDGE_NETWORK;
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
        EDGE_NETWORK("Mreža gatewaya"),
        BACKUP("spaas-node i backup"),
        HANDSHAKE("WireGuard handshake s gatewayem"),
        SWARM("Swarm (član overlaya)"),
        FINISH("Commit: node pripremljen");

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
    private final BackupInstaller backup;
    private final Supplier<String> controlKey;
    private final NodeOps ops;
    final ProvisionSteps steps;

    @Inject
    public ProvisionService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit,
            WireguardService wireguard, BackupInstaller backup, PasswordBootstrap passwords, NodeOps ops,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, jobs, audit, wireguard, backup, passwords, ops,
                () -> SshKeys.publicOpenSsh(Path.of(keysDir, "id_ed25519")) + " spaas-control");
    }

    /** Kao glavni konstruktor, s vlastitom bravom nodeova (testovi). */
    public ProvisionService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit,
            WireguardService wireguard, BackupInstaller backup, PasswordBootstrap passwords,
            Supplier<String> controlKey) {
        this(git, executors, jobs, audit, wireguard, backup, passwords, new NodeOps(), controlKey);
    }

    /**
     * {@code ops}: zajednička brava nodeova (priprema, ojačavanje); {@code controlKey}: redak javnog ključa
     * kontrolera za authorized_keys.
     */
    public ProvisionService(GitStore git, NodeExecutors executors, JobService jobs, Audit audit,
            WireguardService wireguard, BackupInstaller backup, PasswordBootstrap passwords, NodeOps ops,
            Supplier<String> controlKey) {
        this.ops = ops;
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.backup = backup;
        this.controlKey = controlKey;
        this.steps = new ProvisionSteps(git, executors, audit, wireguard, passwords, controlKey);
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
            ServiceName.validate(r.name());
            ops.claim(r.name(), "priprema noda");
            claimed = true;
            NodeConfig candidate = validate(r);
            char[] password = r.password();
            String id = jobs.start("Priprema noda " + candidate.name(), user,
                    job -> runJob(job, candidate, password, null, user));
            claimed = false; // posao oslobađa ime
            return id;
        } catch (RuntimeException e) {
            r.clearPassword();
            if (claimed) ops.release(r.name());
            throw e;
        }
    }

    /** Upozorenja čarobnjaka prije pokretanja (agent način: {@code AGENT_PORT_PUBLIC}); prazno za SSH način. */
    public List<NodeModeService.Warning> warnings(AddNodeRequest r) {
        if (r == null || !r.agentMode()) return List.of();
        return NodeModeService.portWarnings(RepoLock.run(() -> ClusterState.load(git)));
    }

    /** Nastavak neuspjele pripreme ({@code POST /api/nodes/<n>/provision}) od zapisane faze. */
    public String resume(String name, String user) {
        ServiceName.validate(name);
        ops.claim(name, "priprema noda");
        try {
            NodeConfig node = RepoLock.run(() -> {
                git.fetchAndFastForward();
                return ClusterState.load(git).nodes().get(name);
            });
            if (node == null) throw new NotFoundException();
            if (!node.provisionedBySpaas() || node.provisioning() == null) {
                throw new IllegalArgumentException("Node " + name + " nije u pripremi (nema provisioning: failed); "
                        + "nastavak pripreme je samo za node iz čarobnjaka čija priprema nije uspjela");
            }
            Phase from = Phase.fromId(node.provisioningStep()).orElse(Phase.KEYS);
            return jobs.start("Nastavak pripreme noda " + name + " (od koraka " + from.title() + ")", user,
                    job -> runJob(job, node, null, from, user));
        } catch (RuntimeException e) {
            ops.release(name);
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
        return BootstrapRenderer.forNode(state, node, family, ClusterKeys.authorizedKeys(git, controlKey.get()));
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
        NodeConfig.Mode mode = r.agentMode() ? NodeConfig.Mode.AGENT : NodeConfig.Mode.SSH;
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (mode == NodeConfig.Mode.AGENT && r.name().equals(state.cluster().edgeNode())) {
                throw NodeModeService.agentNotOnEdge(r.name());
            }
            if (state.nodes().containsKey(r.name())) {
                throw new IllegalArgumentException("Node već postoji: " + r.name());
            }
            NodeConfig node = new NodeConfig(r.name(), r.address().strip(), port(r.port()), "root", r.hostKey().strip(),
                    null, r.labels() == null || r.labels().isEmpty() ? null : r.labels(), nullIfEmpty(r.profiles()),
                    mode, basePath(r.basePath(), state), nullIfEmpty(r.extraPackages()),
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

    /** Neuspjela faza; poruka je već u koraku posla. */
    private static final class PhaseFailed extends RuntimeException {
        final Phase phase;

        PhaseFailed(Phase phase, String message) {
            super(message, null, false, false);
            this.phase = phase;
        }
    }

    private void runJob(Job job, NodeConfig node, char[] password, Phase resumeFrom, String user) {
        ProvisionRun run = new ProvisionRun(job, node, user, resumeFrom != null);
        boolean done = false;
        try {
            if (resumeFrom == null) {
                try {
                    phase(run, Phase.ACCESS, Phase.ACCESS.title(), () -> steps.access(run, password));
                } finally {
                    if (password != null) Arrays.fill(password, '\0');
                }
            }
            for (Phase p : phases(resumeFrom)) {
                if (p == Phase.ACCESS) continue;
                if (p == Phase.EDGE_NETWORK && !steps.isEdge(run)) continue;
                if (p == Phase.HANDSHAKE && steps.isEdge(run)) continue;
                if (p == Phase.SWARM && !steps.joinsSwarm(run)) continue;
                if (p == Phase.BACKUP) {
                    run.current = p;
                    if (!backup.installNode(run.name, job.step(Phase.BACKUP.title()))) {
                        throw new PhaseFailed(Phase.BACKUP, "spaas-node nije pokrenut");
                    }
                    continue;
                }
                String title = p == Phase.WIREGUARD && steps.edgeNeedingWireguard(run) != null
                        ? ProvisionSteps.WIREGUARD_WITH_EDGE : p.title();
                phase(run, p, title, () -> steps.execute(run, p));
            }
            done = true;
        } catch (PhaseFailed e) {
            steps.recordFailure(run, e.phase);
        } catch (RuntimeException e) {
            steps.recordFailure(run, run.current);
            throw e;
        } finally {
            ops.release(run.name);
        }
        // nakon brave noda: upis ključeva korisnika ga ponovno zauzima
        if (done) nodeReady.accept(run.name);
    }

    /** Pripremljen node (ključevi korisnika na nodeovima, {@link UserSshKeys}). */
    java.util.function.Consumer<String> nodeReady = n -> {};

    @Inject
    void setUserKeys(jakarta.enterprise.inject.Instance<UserSshKeys> keys) {
        this.nodeReady = n -> {
            if (keys.isResolvable()) keys.get().scriptRan(n);
        };
    }

    /**
     * Faze za novi node, ili za nastavak: provjera, commit i upload, pa od neuspjele faze dalje. Nastavak nakon
     * neuspjelog završnog zapisa ({@link Phase#FINISH}) ponavlja samo taj zapis.
     */
    static List<Phase> phases(Phase resumeFrom) {
        List<Phase> all = List.of(Phase.values());
        if (resumeFrom == null) return all;
        if (resumeFrom == Phase.FINISH) return List.of(Phase.FINISH);
        List<Phase> out = new ArrayList<>(List.of(Phase.DISTRO, Phase.COMMIT, Phase.UPLOAD));
        Phase from = resumeFrom.ordinal() < Phase.KEYS.ordinal() ? Phase.KEYS : resumeFrom;
        out.addAll(all.subList(from.ordinal(), all.size()));
        return out;
    }

    private void phase(ProvisionRun run, Phase p, String title, Supplier<String> body) {
        run.current = p;
        JobStep step = run.job.step(title);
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

    // ---- pomoćno ----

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

    private static void require(String v, String what) {
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Nedostaje " + what);
    }
}
