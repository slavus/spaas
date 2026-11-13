package net.slavus.spaas.agent;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;

/**
 * Provjera zahtjeva agenta na portu 7080 ({@link AgentListener}). Zahtjev nosi ime noda, timestamp (epoch s, sat noda)
 * i potpis {@code v1=<hex HMAC-SHA256(ključ noda, ts + "." + tijelo)>}; ključ je tekst iz
 * {@code secrets/agent/<node>.age} ({@link AgentKeys}), isti kao u {@code /etc/spaas/agent/key} na nodeu.
 *
 * <p>Redom: node postoji ({@code UNKNOWN_NODE}), u agent je načinu ({@code NOT_AGENT}), izvorna IP adresa je wg IP
 * noda ({@code IP_MISMATCH}), timestamp je unutar ±300 s ({@code STALE}), potpis odgovara ({@code BAD_SIGNATURE},
 * usporedba bajtova u konstantnom vremenu) i potpis nije već viđen ({@code REPLAY}). Tek ispravan potpis ulazi u
 * predmemoriju ponavljanja (zadnjih 10 min, najviše 10 000 zapisa), pa je krivotvoreni zahtjevi ne mogu napuniti.
 *
 * <p>Predmemorija potpisa je u memoriji (više zahtjeva istog noda u istoj sekundi su različiti potpisi i prolaze). Uz
 * nju se zadnji prihvaćeni timestamp po nodeu trajno zapisuje u {@value #LAST_TS_FILE} (stanje kontrolera): nakon
 * restarta zahtjev s timestampom koji nije noviji od zapisanog je {@code REPLAY}, pa snimljen zahtjev ne prolazi ni
 * unutar ±300 s. Preko ~16 zahtjeva u sekundi (cijeli klaster) najstariji potpisi ispadaju iz predmemorije prije
 * isteka; za uzorke je to bezopasno (upis je idempotentan).
 */
@ApplicationScoped
public class AgentAuth {

    public enum Result { OK, UNKNOWN_NODE, NOT_AGENT, IP_MISMATCH, STALE, BAD_SIGNATURE, REPLAY }

    /** Node iz repoa: je li u agent načinu i njegov wg IP. */
    public record NodeInfo(boolean agent, String wgIp) {}

    static final long MAX_SKEW = 300;
    static final long REPLAY_WINDOW = 600;
    static final int REPLAY_MAX = 10_000;
    static final String PREFIX = "v1=";
    private static final int HMAC_BYTES = 32;

    private final Function<String, NodeInfo> nodes;
    private final Function<String, byte[]> keys;
    /** Je li adresa wg IP nekog noda u agent načinu (prihvat veze); null: iz snimke repoa. */
    private final java.util.function.Predicate<String> agentIps;
    /** Potpis → trenutak prijema (s), redom prijema. */
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();
    /** Datoteka zadnjih prihvaćenih timestampova ({@code <node> <ts>} po retku) u direktoriju stanja. */
    static final String LAST_TS_FILE = "agent-last-ts";
    /** Null: bez trajnog zapisa (testovi). */
    private final java.nio.file.Path lastTsFile;
    /** Zadnji timestamp po nodeu iz prethodnog procesa: zahtjev koji nije noviji je ponovljen. */
    private final Map<String, Long> floor;
    /** Najveći prihvaćeni timestamp po nodeu (zapisuje se kad naraste). */
    private final Map<String, Long> accepted;

    @Inject
    public AgentAuth(GitStore git, AgentKeys keys,
            @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(new RepoNodes(git), keys::key, null, java.nio.file.Path.of(stateDir));
    }

    /** Bez filtra adresa pri prihvatu veze (sve adrese prolaze do provjere zahtjeva). */
    public AgentAuth(Function<String, NodeInfo> nodes, Function<String, byte[]> keys) {
        this(nodes, keys, nodes instanceof RepoNodes ? null : ip -> true);
    }

    public AgentAuth(Function<String, NodeInfo> nodes, Function<String, byte[]> keys,
            java.util.function.Predicate<String> agentIps) {
        this(nodes, keys, agentIps, null);
    }

    /** {@code stateDir}: trajni zadnji timestamp po nodeu ({@value #LAST_TS_FILE}); null bez njega. */
    public AgentAuth(Function<String, NodeInfo> nodes, Function<String, byte[]> keys,
            java.util.function.Predicate<String> agentIps, java.nio.file.Path stateDir) {
        this.nodes = nodes;
        this.keys = keys;
        this.agentIps = agentIps;
        this.lastTsFile = stateDir == null ? null : stateDir.resolve(LAST_TS_FILE);
        this.floor = Map.copyOf(readLastTs(lastTsFile));
        this.accepted = new java.util.HashMap<>(floor);
    }

    /** Je li adresa (normalizirana) wg IP nekog noda u agent načinu, po zadnjoj snimci (bez čitanja repoa). */
    public boolean isAgentIp(String ip) {
        String n = normalizeIp(ip);
        if (n == null) return false;
        if (agentIps != null) return agentIps.test(n);
        return nodes instanceof RepoNodes r && r.agentIps().contains(n);
    }

    public Result verify(String node, String ts, String signature, byte[] body, String remoteIp, long now) {
        synchronized (seen) {
            evict(now);
        }
        if (node == null || !ServiceName.isValid(node)) return Result.UNKNOWN_NODE;
        NodeInfo info = nodes.apply(node);
        if (info == null) return Result.UNKNOWN_NODE;
        if (!info.agent()) return Result.NOT_AGENT;
        if (info.wgIp() == null || !info.wgIp().equals(normalizeIp(remoteIp))) return Result.IP_MISMATCH;
        Long t = parseTs(ts);
        if (t == null || Math.abs(now - t) > MAX_SKEW) return Result.STALE;
        byte[] given = parseSignature(signature);
        byte[] key = keys.apply(node);
        if (given == null || key == null || key.length == 0) return Result.BAD_SIGNATURE;
        if (!equal(hmac(key, ts, body), given)) return Result.BAD_SIGNATURE;
        String id = HexFormat.of().formatHex(given);
        synchronized (seen) {
            if (seen.containsKey(id)) return Result.REPLAY;
            Long last = floor.get(node);
            if (last != null && t <= last) return Result.REPLAY; // iz prethodnog procesa (restart)
            seen.put(id, now);
            Long max = accepted.get(node);
            if (max == null || t > max) {
                accepted.put(node, t);
                writeLastTs();
            }
            while (seen.size() > REPLAY_MAX) {
                Iterator<String> it = seen.keySet().iterator();
                it.next();
                it.remove();
            }
        }
        return Result.OK;
    }

    /**
     * Node iz zadnje snimke repoa, bez čitanja repoa (provjera izvora na event loopu, prije tijela); null: nepoznat
     * ili neispravno ime.
     */
    public NodeInfo cached(String node) {
        if (node == null || !ServiceName.isValid(node)) return null;
        return nodes instanceof RepoNodes r ? r.cached(node) : nodes.apply(node);
    }

    /** Osvježava snimku nodeova kad se HEAD promijenio (čita repo; ne na event loopu). */
    public void refresh() {
        if (nodes instanceof RepoNodes r) r.apply("");
    }

    /** Broj potpisa u predmemoriji ponavljanja (testovi). */
    int replaySize() {
        synchronized (seen) {
            return seen.size();
        }
    }

    private void evict(long now) {
        Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > REPLAY_WINDOW) {
                it.remove();
            } else {
                break;
            }
        }
    }

    private static Map<String, Long> readLastTs(java.nio.file.Path f) {
        Map<String, Long> out = new java.util.HashMap<>();
        if (f == null || !java.nio.file.Files.isRegularFile(f)) return out;
        try {
            for (String line : java.nio.file.Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String[] p = line.strip().split(" ");
                Long ts = p.length == 2 && ServiceName.isValid(p[0]) ? parseTs(p[1]) : null;
                if (ts != null) out.put(p[0], ts);
            }
        } catch (java.io.IOException e) {
            org.jboss.logging.Logger.getLogger(AgentAuth.class).warnf("%s nije pročitan: %s", f, e.getMessage());
        }
        return out;
    }

    /** Pod bravom {@code seen}; greška zapisa samo se bilježi (zahtjev je ispravan). */
    private void writeLastTs() {
        if (lastTsFile == null) return;
        StringBuilder b = new StringBuilder();
        new java.util.TreeMap<>(accepted).forEach((n, t) -> b.append(n).append(' ').append(t).append('\n'));
        try {
            java.nio.file.Files.createDirectories(lastTsFile.getParent());
            java.nio.file.Path tmp = lastTsFile.resolveSibling(LAST_TS_FILE + ".tmp");
            java.nio.file.Files.writeString(tmp, b, StandardCharsets.UTF_8);
            java.nio.file.Files.move(tmp, lastTsFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) {
            org.jboss.logging.Logger.getLogger(AgentAuth.class).warnf("%s nije zapisan: %s", lastTsFile,
                    e.getMessage());
        }
    }

    /** Potpis zahtjeva: {@code v1=<hex>}. */
    public static String sign(byte[] key, String ts, byte[] body) {
        return PREFIX + HexFormat.of().formatHex(hmac(key, ts, body));
    }

    /** Usporedba u konstantnom vremenu (ne ovisi o tome gdje se bajtovi razlikuju). */
    static boolean equal(byte[] a, byte[] b) {
        return MessageDigest.isEqual(a, b);
    }

    private static byte[] hmac(byte[] key, String ts, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(ts.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 nije dostupan", e);
        }
    }

    private static byte[] parseSignature(String s) {
        if (s == null || !s.startsWith(PREFIX) || s.length() != PREFIX.length() + 2 * HMAC_BYTES) return null;
        try {
            return HexFormat.of().parseHex(s.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Long parseTs(String ts) {
        if (ts == null || !ts.matches("[0-9]{1,12}")) return null;
        return Long.parseLong(ts);
    }

    /** IPv4 adresa kroz IPv6 utičnicu ({@code ::ffff:10.10.0.2}) je ista adresa. */
    static String normalizeIp(String ip) {
        if (ip == null) return null;
        String s = ip.startsWith("[") && ip.endsWith("]") ? ip.substring(1, ip.length() - 1) : ip;
        if (s.regionMatches(true, 0, "::ffff:", 0, 7) && s.indexOf('.') > 0) s = s.substring(7);
        return s;
    }

    /** Nodeovi iz repoa (način i wg IP), čitani ponovno kad se HEAD promijeni (bez RepoLocka, samo čitanje). */
    static final class RepoNodes implements Function<String, NodeInfo> {
        private final GitStore git;
        private volatile String head;
        private volatile Map<String, NodeInfo> byName = Map.of();
        private volatile java.util.Set<String> agentIps = java.util.Set.of();

        RepoNodes(GitStore git) {
            this.git = git;
        }

        @Override
        public NodeInfo apply(String node) {
            String h = git.head();
            if (!Objects.equals(h, head)) {
                synchronized (this) {
                    if (!Objects.equals(h, head)) {
                        Map<String, NodeInfo> m = new java.util.HashMap<>();
                        ClusterState.load(git).nodes().forEach((n, c) -> m.put(n,
                                new NodeInfo(c.mode() == NodeConfig.Mode.AGENT, c.wgIp())));
                        byName = Map.copyOf(m);
                        java.util.Set<String> ips = new java.util.HashSet<>();
                        m.values().forEach(i -> {
                            if (i.agent() && i.wgIp() != null) ips.add(i.wgIp());
                        });
                        agentIps = java.util.Set.copyOf(ips);
                        head = h;
                    }
                }
            }
            return byName.get(node);
        }

        NodeInfo cached(String node) {
            return byName.get(node);
        }

        java.util.Set<String> agentIps() {
            return agentIps;
        }
    }
}
