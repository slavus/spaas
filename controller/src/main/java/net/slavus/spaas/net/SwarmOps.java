package net.slavus.spaas.net;

import net.slavus.spaas.Mappers;
import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;

/**
 * Naredbe Docker Swarma na nodeu (spec 8, plan 9: Swarm je samo mreža). Sve adrese su wg IP-ovi, pa promet swarma
 * (2377/tcp, 7946/tcp+udp, 4789/udp) ide kroz wg0; i worker sluša samo na wg IP-u ({@code --listen-addr}). Join
 * token se ne piše u naredbu koju spaas zapisuje (ide kroz stdin), u log, poruku ni iznimku: sve greške prolaze
 * {@link #redact}.
 *
 * <p>Odstupanje od plana: {@code docker swarm join --token "$(cat)" …}. Ljuska na nodeu token ipak umetne u argumente
 * procesa {@code docker} dok join traje (vidljiv u {@code /proc/<pid>/cmdline} korisnicima tog noda), ali ne ostaje u
 * zapisu naredbe, logu kontrolera ni gitu. Nakon prijelaza na Swarm worker token se rotira ({@link #rotateJoinToken}).
 */
public final class SwarmOps {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = Mappers.json();
    /** Join token swarma ({@code SWMTKN-1-…}). */
    private static final Pattern TOKEN = Pattern.compile("SWMTKN-[A-Za-z0-9-]+");
    private static final Pattern WG_IP = Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$");

    /**
     * Stanje swarma na nodeu ({@code docker info --format '{{json .Swarm}}'}): {@code state} je
     * {@code LocalNodeState} ({@code inactive}, {@code pending}, {@code active}, {@code error}, {@code locked}),
     * {@code clusterId} ID swarma (null kad node nije u swarmu ili nije manager: worker ga ne vidi), {@code nodeId} ID
     * noda, {@code manager} je {@code ControlAvailable}.
     */
    public record SwarmInfo(String state, String clusterId, String nodeId, boolean manager) {

        public boolean inactive() {
            return state == null || state.isBlank() || "inactive".equals(state);
        }
    }

    /** Greška naredbe swarma (poruka bez join tokena). */
    public static final class SwarmException extends RuntimeException {
        public SwarmException(String message) {
            super(redact(message));
        }
    }

    private SwarmOps() {}

    /** Tekst bez join tokena swarma. */
    public static String redact(String text) {
        return text == null ? null : TOKEN.matcher(text).replaceAll("SWMTKN-***");
    }

    public static SwarmInfo info(NodeExecutor ex) {
        ExecResult r = ex.exec("docker info --format '{{json .Swarm}}'", TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker info: " + output(r));
        try {
            JsonNode n = JSON.readTree(r.stdout().strip());
            String state = text(n.get("LocalNodeState"));
            JsonNode cluster = n.get("Cluster");
            String clusterId = cluster == null ? null : text(cluster.get("ID"));
            return new SwarmInfo(state, clusterId, text(n.get("NodeID")),
                    n.get("ControlAvailable") != null && n.get("ControlAvailable").asBoolean(false));
        } catch (RuntimeException e) {
            throw new SwarmException("docker info: neočekivan izlaz (" + e.getMessage() + ")");
        }
    }

    /**
     * {@code docker swarm init} na edgeu s adresama wg0 i poolom {@code addrPool} (zadaje se samo ovdje); vraća join
     * token za workere. Izlaz inita (s tokenom) se ne zapisuje nigdje.
     */
    public static String init(NodeExecutor edge, String wgIp, String addrPool) {
        requireIp(wgIp);
        requireCidr(addrPool);
        ExecResult r = edge.exec("docker swarm init --advertise-addr " + wgIp + " --listen-addr " + wgIp + ":2377"
                + " --data-path-addr " + wgIp + " --default-addr-pool " + addrPool + " >/dev/null", TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker swarm init: " + output(r));
        return joinToken(edge);
    }

    /** Join token za workere ({@code docker swarm join-token -q worker}); samo u memoriji. */
    public static String joinToken(NodeExecutor manager) {
        ExecResult r = manager.exec("docker swarm join-token -q worker", TIMEOUT);
        String token = r.stdout().strip();
        if (!r.ok() || !TOKEN.matcher(token).matches()) {
            throw new SwarmException("docker swarm join-token: " + output(r));
        }
        return token;
    }

    /** Pridruživanje workera swarmu; token ide kroz stdin. */
    public static void join(NodeExecutor ex, String token, String managerWgIp, String wgIp) {
        requireIp(managerWgIp);
        requireIp(wgIp);
        if (token == null || !TOKEN.matcher(token).matches()) throw new SwarmException("Neispravan join token");
        ExecResult r = ex.exec("docker swarm join --token \"$(cat)\" --advertise-addr " + wgIp + " --listen-addr " + wgIp
                + ":2377 --data-path-addr " + wgIp + " " + managerWgIp + ":2377", token.getBytes(StandardCharsets.UTF_8),
                TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker swarm join: " + output(r));
    }

    /** Novi worker token (stari prestaje vrijediti); izlaz se ne čita. */
    public static void rotateJoinToken(NodeExecutor manager) {
        ExecResult r = manager.exec("docker swarm join-token --rotate -q worker >/dev/null", TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker swarm join-token --rotate: " + output(r));
    }

    public static void leave(NodeExecutor ex, boolean force) {
        ExecResult r = ex.exec("docker swarm leave" + (force ? " --force" : ""), TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker swarm leave: " + output(r));
    }

    /**
     * Attachable overlay {@code s.overlay()} s podmrežom i MTU-om iz {@code cluster.yml}, ako ga još nema. Postojeća
     * mreža tog imena mora biti {@code overlay}, {@code swarm} i attachable (npr. lokalni bridge istog imena se odbija).
     */
    public static void ensureOverlay(NodeExecutor edge, ClusterConfig.Swarm s) {
        String net = quote(s.overlay());
        ExecResult existing = edge.exec("docker network inspect --format '{{.Driver}} {{.Scope}} {{.Attachable}}' " + net
                + " 2>/dev/null", TIMEOUT);
        if (existing.ok() && !existing.stdout().isBlank()) {
            if (!existing.stdout().strip().equals("overlay swarm true")) {
                throw new SwarmException("Mreža " + s.overlay() + " već postoji, ali nije attachable overlay swarma ("
                        + existing.stdout().strip() + ")");
            }
            return;
        }
        ExecResult r = edge.exec("docker network create -d overlay --attachable --subnet " + s.overlaySubnet()
                + " --opt com.docker.network.driver.mtu=" + s.mtu() + " " + net, TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker network create " + s.overlay() + ": " + output(r));
    }

    /** Briše overlay ako postoji (na njemu ne smije biti kontejnera). */
    public static void removeOverlay(NodeExecutor edge, String overlay) {
        String net = quote(overlay);
        ExecResult r = edge.exec("! docker network inspect " + net + " >/dev/null 2>&1 || docker network rm " + net,
                TIMEOUT);
        if (!r.ok()) throw new SwarmException("docker network rm " + overlay + ": " + output(r));
    }

    private static void requireIp(String ip) {
        if (ip == null || !WG_IP.matcher(ip).matches()) throw new SwarmException("Neispravna wg adresa: " + ip);
    }

    private static void requireCidr(String cidr) {
        if (cidr == null || !cidr.matches("^[0-9.]+/[0-9]{1,2}$")) {
            throw new SwarmException("Neispravan pool adresa: " + cidr);
        }
    }

    private static String text(JsonNode n) {
        return n == null || n.isNull() || n.asString("").isEmpty() ? null : n.asString("");
    }

    static String output(ExecResult r) {
        String out = r.stderr().isBlank() ? r.stdout().strip() : r.stderr().strip();
        if (out.isEmpty()) return "izlaz " + r.exitCode();
        return redact(out.length() <= 500 ? out : out.substring(0, 500) + "…");
    }
}
