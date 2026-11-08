package net.slavus.spaas.caddy;

import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/** Izračun upstreama za reverse_proxy: lokalni container ili WireGuard adresa udaljenog nodea. */
public final class Upstreams {

    private Upstreams() {}

    public static String of(ServiceSpec s, ClusterConfig c, NodeConfig node) {
        boolean edge = node.name().equals(c.edgeNode());
        if (edge || c.network() == ClusterConfig.Network.SWARM) {
            return s.name() + "-" + s.expose().container() + "-1:" + s.expose().port();
        }
        return node.wgIp() + ":" + s.hostPort();
    }
}
