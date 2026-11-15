package net.slavus.spaas.caddy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.slavus.spaas.adopt.FirewallAudit;
import net.slavus.spaas.change.HostPorts;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Provjera novih L4 portova na samom edgeu prije commita: port koji compose spaas Caddyja već objavljuje izvan L4
 * bloka (npr. portovi starog Caddyja nakon preuzimanja), port koji sluša drugi proces ili objavljuje drugi kontejner
 * (revizija portova, {@link FirewallAudit}) i stvarni port sshd-a. Docker takav port ne bi mogao objaviti, pa bi
 * rekreacija Caddyja pala.
 */
public final class EdgePortCheck {

    private EdgePortCheck() {}

    /**
     * Kršenja za ključeve {@code keys} ({@code 636/tcp}). {@code caddyContainer} je kontejner spaas Caddyja
     * ({@code <dir>-caddy-1}): njegove objave ne smetaju (to su L4 portovi koje već drži). Baca kad edge ne odgovori.
     */
    public static List<Violation> check(NodeExecutor edge, int sshPort, String composeFile, String caddyContainer,
            Collection<String> keys) {
        List<Violation> v = new ArrayList<>();
        if (keys.isEmpty()) return v;
        String compose = edge.read(composeFile).map(b -> new String(b, StandardCharsets.UTF_8)).orElse("");
        List<String> l4Block = CaddyCompose.l4Ports(compose);
        for (String entry : CaddyCompose.ports(compose)) {
            if (l4Block.contains(entry)) continue;
            String proto = entry.endsWith("/udp") ? "udp" : "tcp";
            for (int p : HostPorts.hostPorts(entry)) {
                String key = p + "/" + proto;
                if (keys.contains(key)) {
                    v.add(new Violation("L4_PORT_IN_USE", null, "Port " + key + " compose spaas Caddyja već "
                            + "objavljuje (" + entry + ", npr. port starog Caddyja nakon preuzimanja)"));
                }
            }
        }
        FirewallAudit.Result audit = FirewallAudit.discover(edge, sshPort);
        for (FirewallAudit.Port p : audit.ports()) {
            for (String key : keys) {
                int port = Integer.parseInt(key.substring(0, key.indexOf('/')));
                String proto = key.substring(key.indexOf('/') + 1);
                if (!p.proto().equals(proto) || port < p.port() || port > p.portEnd()) continue;
                if (p.ssh()) {
                    v.add(new Violation("L4_PORT_RESERVED", null, "Port " + key + " je port sshd-a na gatewayu"));
                } else if (p.sources().stream().noneMatch(s -> s.contains(caddyContainer))) {
                    v.add(new Violation("L4_PORT_IN_USE", null, "Port " + key + " na gatewayu već koristi "
                            + String.join(", ", p.sources()) + "; Caddy ga ne bi mogao objaviti"));
                }
            }
        }
        return v;
    }
}
