package net.slavus.spaas.caddy;

import java.util.List;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Upstreami za reverse_proxy servisa:
 * <ul>
 *   <li>edge node: kontejner preko mreže {@code edge} ({@code <svc>-<kontejner>-1:<port>});</li>
 *   <li>ne-edge node u WireGuard načinu: objava na wg IP-u noda ({@code <wgIp>:<hostPort>});</li>
 *   <li>ne-edge node u Swarm načinu: kontejner preko overlaya (isto ime kao na mreži edge); servis u usklađivanju
 *       zadržava wg upstream (prepisivanje mreže ga ne dira);</li>
 *   <li>za vrijeme prijelaza na Swarm ({@code networkMigration.to = swarm}) node koji još nije prebačen ima oba:
 *       overlay pa wg ({@code lb_policy first}), da servis ne padne dok se node ne pridruži swarmu.</li>
 * </ul>
 */
public final class Upstreams {

    private Upstreams() {}

    public static List<String> of(ServiceSpec s, ClusterConfig c, NodeConfig node) {
        String container = s.name() + "-" + s.expose().container() + "-1:" + s.expose().port();
        boolean edge = node.name().equals(c.edgeNode());
        if (edge) {
            return List.of(container);
        }
        String wg = node.wgIp() + ":" + s.hostPort();
        boolean converting = s.adoption() != null && s.adoption().state() == ServiceSpec.Adoption.State.CONVERTING;
        if (c.network() != ClusterConfig.Network.SWARM || converting) {
            return List.of(wg);
        }
        ClusterConfig.NetworkMigration m = c.networkMigration();
        if (m != null && m.toSwarm() && !m.isDone(node.name()) && node.wgIp() != null && s.hostPort() != null) {
            return List.of(container, wg);
        }
        return List.of(container);
    }

    /** Upstreami kao jedan tekst (kako stoje u retku {@code reverse_proxy}), za prikaz i usporedbu. */
    public static String text(ServiceSpec s, ClusterConfig c, NodeConfig node) {
        return String.join(" ", of(s, c, node));
    }
}
