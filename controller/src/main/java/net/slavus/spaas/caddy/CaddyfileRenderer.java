package net.slavus.spaas.caddy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Generira Caddyfile; dio iza oznake {@value #MARKER} kopira se bajt po bajt iz postojeće datoteke.
 *
 * <p>Sintaksa provjerena prema Caddy dokumentaciji (globalne opcije, {@code metrics { per_host }}):
 * https://caddyserver.com/docs/caddyfile/options ; {@code tls { dns <provider> {env.X} }} prema
 * https://caddyserver.com/docs/caddyfile/directives/tls
 */
public final class CaddyfileRenderer {

    public static final String MARKER = "# --- ručno ---";

    private CaddyfileRenderer() {}

    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            Map<String, NodeConfig> nodes,
            byte[] existing) {
        StringBuilder sb = new StringBuilder();
        sb.append("# spaas: generirano iz gita. Ne uređuj iznad linije \"").append(MARKER).append("\".\n");
        sb.append("{\n\temail ").append(c.acmeEmail()).append("\n");
        sb.append("\tadmin localhost:2019\n\tmetrics {\n\t\tper_host\n\t}\n");
        // spori klijent ne drži vezu otvorenom slanjem zaglavlja (tijela servisa nisu ograničena: uploadi)
        sb.append("\tservers {\n\t\ttimeouts {\n\t\t\tread_header 10s\n\t\t}\n\t}\n}\n\n");
        sb.append("*.").append(c.baseDomain()).append(" {\n");
        if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
            sb.append("\ttls internal\n");
        } else {
            sb.append("\ttls {\n\t\tdns ").append(c.dnsProvider()).append(" {env.DNS_API_TOKEN}\n\t}\n");
        }
        sb.append("\t@spaas host spaas.").append(c.baseDomain()).append("\n");
        // webhook bez sesije: tijelo ograničeno već na Caddyju, kao u kontroleru (WebhookResource.MAX_BODY)
        sb.append("\thandle @spaas {\n\t\trequest_body /api/webhook/* {\n\t\t\tmax_size 1MiB\n\t\t}\n");
        sb.append("\t\treverse_proxy spaas-controller-1:8080\n\t}\n");
        List<ServiceSpec> routed = services.stream()
                .filter(ServiceSpec::isRouted)
                .filter(s -> s.domain() != null)
                // obrana od neispravnog app.yml (npr. push mimo kontrolera): takav servis ne ulazi u Caddyfile,
                // umjesto da sruši generiranje za sve ili ubaci vlastite direktive
                .filter(s -> renderable(s, nodes))
                .sorted(Comparator.comparing(ServiceSpec::name))
                .toList();
        routed.stream().filter(s -> ComposeValidator.isWildcardDomain(s.domain(), c)).forEach(s -> {
            sb.append("\t@").append(s.name()).append(" host ").append(s.domain()).append("\n");
            sb.append("\thandle @").append(s.name()).append(" {\n");
            sb.append(route(s, c, nodes, "\t\t")).append("\t}\n");
        });
        sb.append("\thandle {\n\t\tabort\n\t}\n}\n\n");
        // vlastite domene i više razina ispod bazne (a.b.<bazna>): wildcard *.<bazna> ih ne pokriva, pa imaju svoj
        // blok; certifikat je automatski (HTTP-01/TLS-ALPN), a u internom načinu interni CA
        routed.stream().filter(s -> !ComposeValidator.isWildcardDomain(s.domain(), c)).forEach(s -> {
            sb.append(s.domain()).append(" {\n");
            if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
                sb.append("\ttls internal\n");
            }
            sb.append(route(s, c, nodes, "\t")).append("}\n\n");
        });
        sb.append(MARKER).append("\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.writeBytes(manualPart(existing));
        return out.toByteArray();
    }

    /**
     * Dio Caddyfilea koji pripada servisu: matcher i {@code handle} u wildcard bloku ili vlastiti blok domene (isto
     * kao {@link #render}); null kad servis nema rutu.
     */
    public static String snippet(ClusterConfig c, ServiceSpec s, Map<String, NodeConfig> nodes) {
        if (!s.isRouted() || s.domain() == null || !renderable(s, nodes)) {
            return null;
        }
        if (ComposeValidator.isWildcardDomain(s.domain(), c)) {
            return "@" + s.name() + " host " + s.domain() + "\nhandle @" + s.name() + " {\n"
                    + route(s, c, nodes, "\t") + "}\n";
        }
        StringBuilder sb = new StringBuilder(s.domain()).append(" {\n");
        if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
            sb.append("\ttls internal\n");
        }
        return sb.append(route(s, c, nodes, "\t")).append("}\n").toString();
    }

    /** Direktive rute servisa (iste u wildcard bloku i u vlastitom bloku). */
    private static String route(ServiceSpec s, ClusterConfig c, Map<String, NodeConfig> nodes, String indent) {
        return indent + "reverse_proxy " + Upstreams.of(s, c, nodes.get(s.node())) + "\n";
    }

    private static boolean renderable(ServiceSpec s, Map<String, NodeConfig> nodes) {
        return ServiceName.isValid(s.name())
                && ComposeValidator.isValidDomain(s.domain())
                && s.expose() != null
                && ComposeValidator.isValidContainerName(s.expose().container())
                && s.expose().port() >= 1 && s.expose().port() <= 65535
                && nodes.get(s.node()) != null;
    }

    /** Bajtovi iza prve linije koja je točno oznaka (uz LF ili CRLF); bez oznake je cijeli existing ručni dio. */
    private static byte[] manualPart(byte[] existing) {
        if (existing == null) return new byte[0];
        byte[] marker = MARKER.getBytes(StandardCharsets.UTF_8);
        int lineStart = 0;
        while (lineStart <= existing.length) {
            int end = lineStart;
            while (end < existing.length && existing[end] != '\n') end++;
            // oznaka s CRLF završetkom (datoteka uređena na Windowsima) vrijedi jednako
            int contentEnd = end > lineStart && existing[end - 1] == '\r' ? end - 1 : end;
            if (matches(existing, lineStart, contentEnd, marker)) {
                int from = Math.min(end + 1, existing.length);
                return java.util.Arrays.copyOfRange(existing, from, existing.length);
            }
            if (end >= existing.length) break;
            lineStart = end + 1;
        }
        return existing;
    }

    private static boolean matches(byte[] data, int from, int to, byte[] marker) {
        if (to - from != marker.length) return false;
        for (int i = 0; i < marker.length; i++) if (data[from + i] != marker[i]) return false;
        return true;
    }
}
