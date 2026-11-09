package net.slavus.spaas.wg;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import org.jboss.logging.Logger;

/**
 * WireGuard zvijezda prema edge nodeu. Privatni ključ generira se na nodeu ({@value #KEY}, 0600) i nikad ga ne
 * napušta: kontroler čita samo izlaz {@code wg pubkey}. U git idu wg IP ({@code nodes/<n>.yml wgIp}) i javni ključ
 * ({@code wireguard/peers/<n>.pub}). Edge ima peer za svaki node; promjene peerova na edgeu idu isključivo kroz
 * {@code wg syncconf}, a sučelje se podiže ({@code systemctl enable --now}) samo kad ne postoji, nikad se ne
 * restartira ni spušta, da postojeći tuneli ne padnu.
 */
@ApplicationScoped
public class WireguardService {

    static final String AUDIT_SETUP = "WireGuard postavljen";
    static final String DIR = "/etc/wireguard";
    static final String KEY = DIR + "/wg0.key";
    static final String CONF = DIR + "/wg0.conf";
    static final String ENSURE_KEY = "umask 077 && mkdir -p -m 700 " + DIR + " && chmod 700 " + DIR + " && { [ -s " + KEY + " ] || wg genkey > "
            + KEY + "; } && chmod 600 " + KEY + " && wg pubkey < " + KEY;
    static final String INTERFACE_EXISTS = "ip link show dev wg0";
    static final String SYNC = syncCommand(DIR, "wg-quick");
    static final String ENABLE = "systemctl enable --now wg-quick@wg0";
    /** Idempotentno: jedinica se pokreće pri bootu; ne dira sučelje koje radi. */
    static final String ENABLE_BOOT = "systemctl enable wg-quick@wg0";
    static final String HANDSHAKES = "wg show wg0 latest-handshakes";
    /**
     * Naredba za {@code wg syncconf}. {@code wg-quick strip} izbacuje {@code PostUp} koji učitava ključ, a syncconf
     * bez {@code PrivateKey} briše ključ sučelja; zato awk na nodeu odmah iza {@code [Interface]} umeće
     * {@code PrivateKey = } pročitan iz datoteke ključa. Ključ ide samo cjevovodom u {@code wg} na nodeu: nije u
     * argv-u, a izlaz naredbe se ne koristi. {@code ListenPort} ostaje iz strip izlaza. {@code dir} i {@code wgQuick}
     * su parametri samo zbog testa sa stvarnim wg.
     */
    static String syncCommand(String dir, String wgQuick) {
        return "bash -c 'wg syncconf wg0 <(" + wgQuick + " strip " + dir + "/wg0.conf | awk -v f=" + dir
                + "/wg0.key \"{print} /^\\[Interface\\]\\$/{getline k < f; print \\\"PrivateKey = \\\" k}\")'";
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Logger LOG = Logger.getLogger(WireguardService.class);

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    /** Izračun, zapis i syncconf konfiguracije edgea jedan za drugim, da zastarjela ne prepiše noviju. */
    private final ReentrantLock edgeLock = new ReentrantLock();
    Supplier<Instant> now = Instant::now;

    @Inject
    public WireguardService(GitStore git, NodeExecutors executors, Audit audit) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
    }

    /** Ključ na nodeu (postojeći se ne mijenja); vraća samo javni ključ. */
    public String ensureKey(NodeExecutor ex) {
        ExecResult r = ex.exec(ENSURE_KEY, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("WireGuard ključ na nodeu nije dostupan: " + r.stderr().strip());
        }
        String pub = r.stdout().strip();
        if (!WgConfig.isPublicKey(pub)) {
            throw new IllegalStateException("wg pubkey nije vratio ispravan javni ključ");
        }
        return pub;
    }

    /**
     * Ključ i wg IP noda, commit ({@code nodes/<n>.yml wgIp} i {@code wireguard/peers/<n>.pub}), {@code wg0.conf}
     * na nodeu i sinkronizacija edgea. Edge se postavlja prvi (dobiva prvu adresu podmreže); ostali nodeovi zadržavaju
     * IP iz gita ili dobivaju prvi slobodni. Idempotentno: drugo pokretanje ne radi novi commit ni restart.
     *
     * @param step korak posla koji se završava s ok/fail; može biti null
     * @return wg IP noda
     */
    public String setupNode(String node, JobStep step, String author) {
        try {
            String ip = setup(node, author);
            if (step != null) step.ok("wg IP " + ip);
            return ip;
        } catch (RuntimeException e) {
            if (step != null) step.fail(e.getMessage());
            throw e;
        }
    }

    private record Setup(String ip, boolean edge, String config) {}

    private record EdgeConfig(String node, String config) {}

    private record PeerLookup(String edge, String key) {}

    private String setup(String node, String author) {
        ServiceName.validate(node);
        // provjere prije spajanja na node (ponavljaju se uz commit, nakon novog dohvata)
        RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            if (!state.nodes().containsKey(node)) {
                throw new IllegalArgumentException("Node ne postoji u nodes/: " + node);
            }
            requireEdgeReady(state, node);
        });
        String pub;
        try (NodeExecutor ex = executors.forNode(node)) {
            pub = ensureKey(ex);
        }
        Setup s = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState state = ClusterState.load(git);
            NodeConfig n = state.nodes().get(node);
            if (n == null) {
                throw new IllegalArgumentException("Node ne postoji u nodes/: " + node);
            }
            String subnet = state.cluster().wgSubnet();
            String edgeName = edgeName(state);
            boolean isEdge = node.equals(edgeName);
            String ip;
            String config = null;
            if (isEdge) {
                ip = WgAddressing.edgeIp(subnet);
                if (n.wgIp() != null && !n.wgIp().equals(ip)) {
                    throw new IllegalStateException("Edge " + node + " ima wgIp " + n.wgIp()
                            + ", a mora imati prvu adresu podmreže " + ip);
                }
            } else {
                String edgePub = requireEdgeReady(state, node);
                List<String> used = state.nodes().values().stream()
                        .filter(o -> !o.name().equals(node) && o.wgIp() != null).map(NodeConfig::wgIp).toList();
                if (n.wgIp() != null && used.contains(n.wgIp())) {
                    throw new IllegalStateException("wgIp " + n.wgIp() + " noda " + node + " ima i drugi node");
                }
                ip = n.wgIp() != null ? n.wgIp() : WgAddressing.allocate(subnet, used);
                config = WgConfig.node(ip, subnet, edgePub, state.nodes().get(edgeName).address());
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            if (!ip.equals(n.wgIp())) {
                ObjectNode yml = RepoYaml.read(git.read(RepoPaths.nodeYml(node)).orElseThrow(), ObjectNode.class);
                yml.put("wgIp", ip);
                writes.put(RepoPaths.nodeYml(node), RepoYaml.write(yml));
            }
            if (!Optional.of(pub).equals(peerKey(node))) {
                writes.put(RepoPaths.wgPeer(node), (pub + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (!writes.isEmpty()) {
                CommitPush.run(git, git.head(), writes, Set.of(), "nodeovi: " + node + " WireGuard " + ip, author);
                audit.record(author, AUDIT_SETUP, node + " " + ip);
            }
            return new Setup(ip, isEdge, config);
        });
        if (!s.edge()) {
            try (NodeExecutor ex = executors.forNode(node)) {
                apply(ex, s.config());
            }
        }
        syncEdge();
        return s.ip();
    }

    /**
     * {@code wg0.conf} edgea iz svih peerova u gitu pa {@code wg syncconf}; sučelje se podiže samo ako ne postoji.
     * Ne radi ništa dok edge nema WireGuard (nema javnog ključa u gitu).
     */
    public void syncEdge() {
        if (RepoLock.heldByCurrentThread()) {
            // redoslijed brava je edgeLock pa RepoLock
            throw new IllegalStateException("syncEdge se ne smije zvati unutar RepoLocka");
        }
        edgeLock.lock();
        try {
            syncEdgeLocked();
        } finally {
            edgeLock.unlock();
        }
    }

    private void syncEdgeLocked() {
        Optional<EdgeConfig> target = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            String edgeName = edgeName(state);
            if (!state.nodes().containsKey(edgeName)) {
                throw new IllegalStateException("Edge node " + edgeName + " iz cluster.yml ne postoji u nodes/");
            }
            if (peerKey(edgeName).isEmpty()) {
                return Optional.<EdgeConfig>empty();
            }
            String subnet = state.cluster().wgSubnet();
            List<WgConfig.Peer> peers = new ArrayList<>();
            for (NodeConfig n : state.nodes().values()) {
                if (n.name().equals(edgeName) || n.wgIp() == null) continue;
                Optional<String> key = peerKey(n.name());
                if (key.isEmpty()) {
                    LOG.warnf("Node %s ima wgIp, ali nema javnog ključa u gitu; nije peer na edgeu", n.name());
                    continue;
                }
                peers.add(new WgConfig.Peer(n.name(), key.get(), n.wgIp()));
            }
            return Optional.of(new EdgeConfig(edgeName, WgConfig.edge(WgAddressing.edgeIp(subnet), subnet, peers)));
        });
        if (target.isEmpty()) return;
        try (NodeExecutor ex = executors.forNode(target.get().node())) {
            apply(ex, target.get().config());
        }
    }

    /**
     * Starost zadnjeg handshakea noda s edgeom ({@code wg show wg0 latest-handshakes} na edgeu). Prazno ako node
     * nema javni ključ u gitu, nije peer na edgeu ili handshakea još nije bilo.
     */
    public Optional<Duration> handshakeAge(String node) {
        ServiceName.validate(node);
        PeerLookup lookup = RepoLock.run(() -> {
            String edgeName = edgeName(ClusterState.load(git));
            if (node.equals(edgeName)) {
                throw new IllegalArgumentException("Edge nema handshake sa samim sobom");
            }
            return new PeerLookup(edgeName, peerKey(node).orElse(null));
        });
        String key = lookup.key();
        if (key == null) return Optional.empty();
        Optional<Duration> age = edgeHandshakes(lookup.edge()).get(key);
        return age == null ? Optional.empty() : age;
    }

    /**
     * Starost zadnjeg handshakea svih peerova edgea jednom naredbom ({@code wg show wg0 latest-handshakes}): javni
     * ključ peera → starost (prazno ako handshakea još nije bilo).
     */
    public Map<String, Optional<Duration>> handshakeAges() {
        String edge = RepoLock.run(() -> edgeName(ClusterState.load(git)));
        return edgeHandshakes(edge);
    }

    private Map<String, Optional<Duration>> edgeHandshakes(String edge) {
        ExecResult r;
        try (NodeExecutor ex = executors.forNode(edge)) {
            r = ex.exec(HANDSHAKES, TIMEOUT);
        }
        if (!r.ok()) {
            throw new IllegalStateException("wg show na edgeu nije uspio: " + r.stderr().strip());
        }
        Map<String, Optional<Duration>> out = new LinkedHashMap<>();
        for (String line : r.stdout().split("\n")) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length != 2) continue;
            long ts;
            try {
                ts = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) {
                throw new IllegalStateException("Neispravan izlaz wg show latest-handshakes: " + parts[1]);
            }
            if (ts == 0) {
                out.put(parts[0], Optional.empty());
                continue;
            }
            Duration age = Duration.between(Instant.ofEpochSecond(ts), now.get());
            out.put(parts[0], Optional.of(age.isNegative() ? Duration.ZERO : age));
        }
        return out;
    }

    /**
     * Miče peer uklonjenog noda s edgea ({@code syncconf}, bez restarta). Zovi nakon commita koji je obrisao
     * {@code nodes/<n>.yml} i {@code wireguard/peers/<n>.pub} (vidi {@code NodeService.remove}).
     */
    public void removeNode(String node) {
        ServiceName.validate(node);
        if (RepoLock.run(() -> git.read(RepoPaths.wgPeer(node)).isPresent())) {
            throw new IllegalStateException("Javni ključ noda " + node + " je još u gitu");
        }
        syncEdge();
    }

    /**
     * Za node koji nije edge: javni ključ edgea iz gita (edge se postavlja prvi). Za edge null. Zovi unutar
     * {@link RepoLock}.
     */
    private String requireEdgeReady(ClusterState state, String node) {
        String edgeName = edgeName(state);
        if (node.equals(edgeName)) return null;
        String edgePub = !state.nodes().containsKey(edgeName) ? null : peerKey(edgeName).orElse(null);
        if (edgePub == null) {
            throw new IllegalStateException("Edge node " + edgeName + " još nema WireGuard; prvo postavi edge");
        }
        return edgePub;
    }

    private static String edgeName(ClusterState state) {
        String edge = state.cluster().edgeNode();
        if (edge == null || edge.isBlank()) {
            throw new IllegalStateException("cluster.yml nema edgeNode; WireGuard zvijezda treba edge");
        }
        return edge;
    }

    /** Javni ključ noda iz gita. Zovi unutar {@link RepoLock}. */
    private Optional<String> peerKey(String node) {
        return git.read(RepoPaths.wgPeer(node)).map(b -> new String(b, StandardCharsets.UTF_8).strip())
                .filter(WgConfig::isPublicKey);
    }

    /** Zapis konfiguracije (0600); postojeće sučelje dobiva samo {@code syncconf}, nepostojeće se podiže. */
    private static void apply(NodeExecutor ex, String config) {
        must(ex, "mkdir -p -m 700 " + DIR + " && chmod 700 " + DIR);
        ex.write(CONF, config.getBytes(StandardCharsets.UTF_8), "600");
        if (ex.exec(INTERFACE_EXISTS, TIMEOUT).ok()) {
            must(ex, SYNC);
            must(ex, ENABLE_BOOT);
        } else {
            must(ex, ENABLE);
        }
    }

    private static void must(NodeExecutor ex, String command) {
        ExecResult r = ex.exec(command, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Naredba '" + command + "' nije uspjela: " + r.stderr().strip());
        }
    }
}
