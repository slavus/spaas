package net.slavus.spaas.provision;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.HostKeyMismatchException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.provision.ProvisionService.Phase;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.wg.WireguardService;
import org.jboss.logging.Logger;

/**
 * Izvršitelji faza posla pripreme ({@link Phase}); redoslijed, greške i nastavak vodi {@link ProvisionService}. Svaka
 * metoda vraća detalj koraka za GUI ili baca iznimku s porukom na hrvatskom.
 */
final class ProvisionSteps {

    static final String EDGE_NETWORK = networkCommand(net.slavus.spaas.repo.ClusterConfig.LEGACY_GATEWAY_NETWORK);

    /** Stvaranje mreže gatewaya {@code gw} (konstanta ili provjereno ime iz cluster.yml) ako ne postoji. */
    static String networkCommand(String gw) {
        return "docker network inspect " + gw + " >/dev/null 2>&1 || docker network create " + gw;
    }
    static final Duration HANDSHAKE_MAX_AGE = Duration.ofMinutes(3);
    /** Naslov koraka WireGuard kad se uz node prvi put postavlja i edge (mijenja se i edge). */
    static final String WIREGUARD_WITH_EDGE = "WireGuard (mijenja se i gateway: prvo postavljanje WireGuarda na gatewayu)";
    static final String EDGE_WG_TOOL = "command -v wg";
    static final String EDGE_ROUTES = "ip -4 route show";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration SHORT_STEP = Duration.ofMinutes(15);
    private static final Duration LONG_STEP = Duration.ofMinutes(60);
    private static final int LOG_TAIL = 30;
    private static final Logger LOG = Logger.getLogger(ProvisionSteps.class);

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final WireguardService wireguard;
    private final PasswordBootstrap passwords;
    private final Supplier<String> controlKey;
    Duration handshakeTimeout = Duration.ofMinutes(3);
    Duration handshakePoll = Duration.ofSeconds(5);

    ProvisionSteps(GitStore git, NodeExecutors executors, Audit audit, WireguardService wireguard,
            PasswordBootstrap passwords, Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.wireguard = wireguard;
        this.passwords = passwords;
        this.controlKey = controlKey;
    }

    String execute(ProvisionRun run, Phase p) {
        return switch (p) {
            case DISTRO -> distro(run);
            case COMMIT -> commit(run);
            case UPLOAD -> upload(run);
            case HOSTNAME -> hostname(run);
            case SSHD -> sshd(run);
            case FULL_RUN -> script(run, null, LONG_STEP);
            case WIREGUARD -> wireguard(run);
            case EDGE_NETWORK -> edgeNetwork(run);
            case HANDSHAKE -> handshake(run);
            case SWARM -> swarm(run);
            case FINISH -> finish(run);
            default -> {
                if (p.script == null) throw new IllegalStateException("Faza bez izvršitelja: " + p);
                boolean slow = p == Phase.REPOS || p == Phase.UPGRADE || p == Phase.PACKAGES || p == Phase.DOCKER;
                yield script(run, p.script, slow ? LONG_STEP : SHORT_STEP);
            }
        };
    }

    /** Prvi pristup lozinkom (upis ključa spaas-control) ili ključ koji je već na nodeu. */
    String access(ProvisionRun run, char[] password) {
        if (password == null || password.length == 0) {
            return "bez lozinke: ključ spaas-control je već na nodeu";
        }
        run.probe = passwords.installKey(run.node, password, controlKey.get());
        return "ključ spaas-control upisan u authorized_keys; dalje samo ključem";
    }

    /**
     * Samo čitanje, prije commita: spajanje ključem uz strogu provjeru otiska, distribucija i hardver (nepodržana
     * distribucija staje), za novi node i provjera da na njemu ne rade servisi ({@link HostInUseCheck}), te provjera
     * edgea ako se uz ovaj node prvi put postavlja WireGuard na edgeu ({@link #edgePreflight}).
     */
    String distro(ProvisionRun run) {
        DistroProbe.Result probe;
        try (NodeExecutor ex = run.committed ? executors.forNode(run.name) : executors.forConfig(run.node)) {
            probe = DistroProbe.probe(ex, run.node.basePath());
            probe.distro();
            if (!run.committed) HostInUseCheck.require(ex, run.node.sshPort());
        } catch (HostKeyMismatchException e) {
            throw new IllegalStateException("Otisak host ključa ne odgovara: očekivano " + e.expected()
                    + ", dobiveno " + e.actual(), e);
        }
        Distro d = probe.distro();
        run.probe = probe;
        String edge = edgeNeedingWireguard(run);
        String edgeNote = edge == null ? "" : "; " + edgePreflight(edge);
        return "host ključ " + run.node.hostKey() + "; " + d.id() + " " + d.version() + " (" + probe.family() + ")"
                + (probe.cpu() == null ? "" : ", " + probe.cpu() + " jezgri")
                + (probe.memMb() == null ? "" : ", " + probe.memMb() + " MB RAM")
                + (probe.diskGb() == null ? "" : ", disk " + probe.diskGb() + " GB")
                + (probe.dockerVersion() == null ? "" : ", Docker " + probe.dockerVersion()) + edgeNote;
    }

    /** Ime edgea kad mu se uz ovaj node prvi put postavlja WireGuard (edge još nema javni ključ u gitu); inače null. */
    String edgeNeedingWireguard(ProvisionRun run) {
        return RepoLock.run(() -> {
            String edge = ClusterState.load(git).cluster().edgeNode();
            if (edge == null || edge.isBlank() || run.name.equals(edge)) return null;
            return git.read(RepoPaths.wgPeer(edge)).isPresent() ? null : edge;
        });
    }

    /**
     * Prije ikakve promjene: na edgeu mora postojati {@code wg} (wireguard-tools), a WireGuard podmreža
     * ({@code cluster.yml wgSubnet}) ne smije se preklapati s postojećom rutom edgea (lokalne mreže, Docker mreže).
     */
    private String edgePreflight(String edge) {
        String subnet = RepoLock.run(() -> ClusterState.load(git).cluster().wgSubnet());
        try (NodeExecutor ex = executors.forNode(edge)) {
            if (!ex.exec(EDGE_WG_TOOL, TIMEOUT).ok()) {
                throw new IllegalStateException("Na gatewayu " + edge + " nema naredbe wg (paket wireguard-tools). Uz "
                        + "prvi node gateway se postavlja za WireGuard (mijenja se gateway); instaliraj wireguard-tools na "
                        + "gatewayu (dnf ili apt) pa ponovi pripremu");
            }
            ExecResult routes = ex.exec(EDGE_ROUTES, TIMEOUT);
            if (!routes.ok()) {
                throw new IllegalStateException("Rute na gatewayu " + edge + " nisu pročitane: " + routes.stderr().strip());
            }
            for (String line : routes.stdout().split("\n")) {
                String[] t = line.strip().split("\\s+");
                if (t.length == 0 || t[0].isEmpty() || line.contains(" dev wg0")) continue;
                String dest = List.of("unreachable", "blackhole", "prohibit", "throw").contains(t[0]) && t.length > 1
                        ? t[1] : t[0];
                if (dest.equals("default")) continue;
                if (Cidr.overlaps(dest, subnet)) {
                    throw new IllegalStateException("WireGuard podmreža " + subnet + " (cluster.yml wgSubnet) "
                            + "preklapa se s rutom " + dest + " na gatewayu " + edge + " (" + line.strip()
                            + "); promijeni wgSubnet u cluster.yml ili tu mrežu na gatewayu");
                }
            }
        }
        return "gateway " + edge + ": wg postoji, podmreža " + subnet + " je slobodna";
    }

    /** {@code nodes/<n>.yml} ({@code provisioning: running}) i {@code bootstrap/<n>.sh} jednim commitom. */
    String commit(ProvisionRun run) {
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
                yml.remove(StaleScript.FIELD); // skripta se ovdje iscrtava iznova
                writes.put(RepoPaths.nodeYml(run.name), RepoYaml.write(yml));
            }
            // agent način: ključ noda u istom commitu (na node ide u koraku spaas-node, nakon WireGuarda)
            if (node.mode() == NodeConfig.Mode.AGENT && git.read(RepoPaths.agentKey(run.name)).isEmpty()) {
                writes.put(RepoPaths.agentKey(run.name), net.slavus.spaas.agent.AgentKeys.newEncrypted(git));
            }
            byte[] script = BootstrapRenderer.forNode(state, node, ClusterKeys.authorizedKeys(git, controlKey.get()))
                    .getBytes(StandardCharsets.UTF_8);
            if (!git.read(RepoPaths.bootstrapScript(run.name)).map(b -> Arrays.equals(b, script)).orElse(false)) {
                writes.put(RepoPaths.bootstrapScript(run.name), script);
            }
            String commit = CommitPush.run(git, git.head(), writes, Set.of(),
                    "nodeovi: priprema " + run.name + (run.committed ? " (nastavak)" : ""), run.user);
            if (!run.committed) audit.record(run.user, ProvisionService.AUDIT_ADDED, run.name);
            run.committed = true;
            run.node = node;
            return "commit " + abbrev(commit);
        });
    }

    String upload(ProvisionRun run) {
        byte[] script = RepoLock.run(() -> {
            byte[] s = git.read(RepoPaths.bootstrapScript(run.name)).orElseThrow(
                    () -> new IllegalStateException(RepoPaths.bootstrapScript(run.name) + " nije u repou"));
            StaleScript.require(run.name, ClusterState.load(git).nodes().get(run.name), s, ClusterKeys.revoked(git));
            return s;
        });
        try (NodeExecutor ex = executors.forNode(run.name)) {
            must(ex, "mkdir -p /etc/spaas && chmod 700 /etc/spaas", TIMEOUT);
            ex.write(ProvisionService.SCRIPT, script, "700");
        }
        return ProvisionService.SCRIPT + " (" + script.length + " B)";
    }

    /** Hostname samo na posve novom nodeu ({@code origin: spaas}); preuzeti server se nikad ne dira. */
    String hostname(ProvisionRun run) {
        if (!run.node.provisionedBySpaas()) {
            return "preskočeno: preuzeti server";
        }
        String name = run.name; // ServiceName: [a-z0-9-], ispravno ime računala
        try (NodeExecutor ex = executors.forNode(run.name)) {
            must(ex, "[ \"$(hostname)\" = '" + name + "' ] || hostnamectl set-hostname '" + name + "'", TIMEOUT);
        }
        return name;
    }

    String sshd(ProvisionRun run) {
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
        return "bash " + ProvisionService.SCRIPT + (step == null ? "" : " --step " + step.scriptName());
    }

    /** Korak skripte iz datoteke na nodeu; {@code step == null}: cijela skripta (zapisuje sažetak skripte). */
    String script(ProvisionRun run, BootstrapStep step, Duration timeout) {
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
        return step == null ? "svi koraci bez greške" : stepCommand(step);
    }

    /** WireGuard noda; ako edge još nema WireGuard (prvi node uz edge), najprije edge (edge se postavlja prvi). */
    String wireguard(ProvisionRun run) {
        String edge = edgeNeedingWireguard(run);
        if (edge != null) {
            run.job.log("gateway " + edge + " još nema WireGuard; postavlja se prvi (mijenja se gateway)");
            String edgeIp = wireguard.setupNode(edge, null, run.user);
            run.job.log("gateway " + edge + ": wg IP " + edgeIp);
        }
        return "wg IP " + wireguard.setupNode(run.name, null, run.user);
    }

    String edgeNetwork(ProvisionRun run) {
        String gw = RepoLock.run(() -> ClusterState.load(git).cluster().gatewayNetworkName());
        try (NodeExecutor ex = executors.forNode(run.name)) {
            must(ex, networkCommand(gw), TIMEOUT);
        }
        return "mreža " + gw + " postoji";
    }

    String handshake(ProvisionRun run) {
        long deadline = System.nanoTime() + handshakeTimeout.toNanos();
        while (true) {
            Optional<Duration> age = wireguard.handshakeAge(run.name);
            if (age.isPresent() && age.get().compareTo(HANDSHAKE_MAX_AGE) < 0) {
                return "zadnji handshake prije " + age.get().toSeconds() + " s";
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("Nema WireGuard handshakea noda " + run.name + " s gatewayem u "
                        + handshakeTimeout.toMinutes() + " min; provjeri 'wg show' na nodeu i gatewayu i je li UDP "
                        + BootstrapRenderer.WG_PORT + " na gatewayu dostupan");
            }
            try {
                Thread.sleep(handshakePoll.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Čekanje WireGuard handshakea prekinuto", e);
            }
        }
    }

    boolean isEdge(ProvisionRun run) {
        return RepoLock.run(() -> run.name.equals(ClusterState.load(git).cluster().edgeNode()));
    }

    /**
     * Uspjeh: {@code provisioning} i {@code provisioningStep} se brišu, a verzija Dockera osvježava. Greška (npr. commit
     * ili audit) je greška faze FINISH, pa nastavak ponavlja samo ovaj zapis.
     */
    /**
     * Zadnji korak pripreme u Swarm načinu: ne-edge node se pridružuje spaasovom swarmu (join token s edgea, samo u
     * memoriji) i upisuje u {@code swarm.members}; bez toga servis s domenom na njemu nije dostupan preko overlaya.
     * Neuspjeh je neuspjela faza pripreme (nastavak je ponavlja). U WireGuard načinu i na edgeu ništa.
     */
    /** Faza {@link ProvisionService.Phase#SWARM} se izvodi: klaster je u Swarm načinu, a node nije edge. */
    boolean joinsSwarm(ProvisionRun run) {
        ClusterState s = RepoLock.run(() -> ClusterState.load(git));
        return s.cluster().network() == net.slavus.spaas.repo.ClusterConfig.Network.SWARM
                && !run.name.equals(s.cluster().edgeNode());
    }

    String swarm(ProvisionRun run) {
        ClusterState s = RepoLock.run(() -> ClusterState.load(git));
        if (s.cluster().swarmSettings().clusterId() == null) {
            throw new IllegalStateException("Swarm klastera još nije stvoren (prebacivanje mreže nije došlo do gatewaya);"
                    + " nastavi pripremu kad prebacivanje stvori swarm");
        }
        String what = net.slavus.spaas.net.SwarmMembership.join(executors, s, run.name);
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            net.slavus.spaas.net.SwarmMembership.set(root, run.name, true);
            byte[] yml = RepoYaml.write(root);
            if (java.util.Arrays.equals(yml, git.read(RepoPaths.clusterYml()).orElseThrow())) return null;
            return CommitPush.run(git, git.head(), Map.of(RepoPaths.clusterYml(), yml), Set.of(),
                    "nodeovi: " + run.name + " u swarmu", run.user);
        });
        return what;
    }

    String finish(ProvisionRun run) {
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
            audit.record(run.user, ProvisionService.AUDIT_DONE, run.name);
            return c;
        });
        return "commit " + abbrev(commit);
    }

    /**
     * Greška: ako je node već u repou, ostaje s {@code provisioning: failed} i fazom za nastavak. Nikad ne baca.
     */
    void recordFailure(ProvisionRun run, Phase phase) {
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
                audit.record(run.user, ProvisionService.AUDIT_FAILED, run.name + " (" + phase.id() + ")");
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
                dockerVersion, provisioning, provisioningStep, n.firewallPolicy(), n.updates(), n.backupSshKey(),
                n.schedulable(), n.scriptStale(), n.l4Allow(), n.driftAccepted(), n.publicAddress());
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

    private static String abbrev(String commit) {
        return commit == null ? "-" : commit.substring(0, Math.min(8, commit.length()));
    }

    /** IPv4 CIDR (ili adresa = /32) za provjeru preklapanja ruta. */
    static final class Cidr {

        private Cidr() {}

        /** Preklapaju li se dvije IPv4 mreže; neispravan ili IPv6 zapis se ne preklapa. */
        static boolean overlaps(String a, String b) {
            long[] x = parse(a);
            long[] y = parse(b);
            if (x == null || y == null) return false;
            int len = (int) Math.min(x[1], y[1]);
            long mask = len == 0 ? 0 : (0xFFFFFFFFL << (32 - len)) & 0xFFFFFFFFL;
            return (x[0] & mask) == (y[0] & mask);
        }

        private static long[] parse(String cidr) {
            String[] parts = cidr.split("/");
            String[] o = parts[0].split("\\.");
            if (o.length != 4 || parts.length > 2) return null;
            long ip = 0;
            try {
                for (String s : o) {
                    int v = Integer.parseInt(s);
                    if (v < 0 || v > 255) return null;
                    ip = (ip << 8) | v;
                }
                int len = parts.length == 2 ? Integer.parseInt(parts[1]) : 32;
                if (len < 0 || len > 32) return null;
                return new long[] {ip, len};
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
