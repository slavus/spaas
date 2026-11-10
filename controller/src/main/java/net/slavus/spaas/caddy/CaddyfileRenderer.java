package net.slavus.spaas.caddy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;

/**
 * Generira Caddyfile; dio iza oznake {@value #MARKER} kopira se bajt po bajt iz postojeće datoteke.
 *
 * <p>Sintaksa provjerena prema Caddy dokumentaciji (globalne opcije, {@code metrics { per_host }}):
 * https://caddyserver.com/docs/caddyfile/options ; {@code tls { dns <provider> {env.X} }} prema
 * https://caddyserver.com/docs/caddyfile/directives/tls
 */
public final class CaddyfileRenderer {

    public static final String MARKER = "# --- ručno ---";
    /** Prefiks matchera vanjske rute u wildcard bloku. */
    static final String ROUTE_MATCHER = "route_";

    private CaddyfileRenderer() {}

    /** Bez vanjskih ruta (npr. prvi Caddyfile pri inicijalizaciji). */
    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            Map<String, NodeConfig> nodes,
            byte[] existing) {
        return render(c, services, List.of(), nodes, existing);
    }

    /**
     * {@code routes}: vanjske rute koje su prošle provjere repoa ({@code ChangeChecks#renderableRoutes}); ruta s
     * neispravnim poljima ({@link ExternalRoute#violations}) ili domenom koju već ima servis ili ranija ruta se
     * preskače, da ne ubaci vlastite direktive ni dvostruku stranicu.
     */
    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            List<ExternalRoute> routes,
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
        Set<String> taken = new HashSet<>();
        taken.add(("spaas." + c.baseDomain()).toLowerCase(Locale.ROOT));
        routed.forEach(s -> taken.add(s.domain().toLowerCase(Locale.ROOT)));
        List<ExternalRoute> external = routes.stream()
                .filter(r -> r.violations().isEmpty())
                .sorted(Comparator.comparing(ExternalRoute::name))
                .filter(r -> taken.add(r.domain().toLowerCase(Locale.ROOT)))
                .toList();
        routed.stream().filter(s -> ComposeValidator.isWildcardDomain(s.domain(), c)).forEach(s -> {
            sb.append("\t@").append(s.name()).append(" host ").append(s.domain()).append("\n");
            sb.append("\thandle @").append(s.name()).append(" {\n");
            sb.append(route(s, c, nodes, "\t\t")).append("\t}\n");
        });
        // matcher rute ima prefiks route_: ime servisa ne smije imati podvlaku, pa se ne mogu sudariti
        external.stream().filter(r -> ComposeValidator.isWildcardDomain(r.domain(), c)).forEach(r -> {
            sb.append("\t@").append(ROUTE_MATCHER).append(r.name()).append(" host ").append(r.domain()).append("\n");
            sb.append("\thandle @").append(ROUTE_MATCHER).append(r.name()).append(" {\n");
            sb.append(externalRoute(r, "\t\t")).append("\t}\n");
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
        external.stream().filter(r -> !ComposeValidator.isWildcardDomain(r.domain(), c)).forEach(r -> {
            sb.append(r.domain()).append(" {\n");
            if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
                sb.append("\ttls internal\n");
            }
            sb.append(externalRoute(r, "\t")).append("}\n\n");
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

    /** Isječak Caddyfilea vanjske rute (kao u {@link #render}); null kad ruta ima neispravna polja. */
    public static String routeSnippet(ClusterConfig c, ExternalRoute r) {
        if (!r.violations().isEmpty()) return null;
        if (ComposeValidator.isWildcardDomain(r.domain(), c)) {
            return "@" + ROUTE_MATCHER + r.name() + " host " + r.domain() + "\nhandle @" + ROUTE_MATCHER + r.name()
                    + " {\n" + externalRoute(r, "\t") + "}\n";
        }
        StringBuilder sb = new StringBuilder(r.domain()).append(" {\n");
        if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
            sb.append("\ttls internal\n");
        }
        return sb.append(externalRoute(r, "\t")).append("}\n").toString();
    }

    /**
     * Direktive vanjske rute: {@code basic_auth} (bcrypt hash), {@code reverse_proxy} sa zaglavljima prema upstreamu
     * ({@code header_up}, abecedno) i {@code tls_insecure_skip_verify}. Sintaksa prema
     * https://caddyserver.com/docs/caddyfile/directives/basic_auth i .../reverse_proxy (Caddy 2.11 sam postavlja
     * {@code Host} za https upstream). Polja su već provjerena ({@link ExternalRoute#violations}).
     */
    private static String externalRoute(ExternalRoute r, String indent) {
        StringBuilder sb = new StringBuilder();
        if (r.basicAuth() != null) {
            sb.append(indent).append("basic_auth {\n").append(indent).append('\t').append(r.basicAuth().user())
                    .append(' ').append(r.basicAuth().hash()).append('\n').append(indent).append("}\n");
        }
        Map<String, String> headers = r.headers() == null ? Map.of() : new TreeMap<>(r.headers());
        ExternalRoute.Upstream u = ExternalRoute.parseUpstream(r.upstream());
        // ime hosta: Caddy ide na adresu provjerenu pri spremanju (DNS kasnije ne može preusmjeriti rutu), a ime
        // ostaje u Host i SNI
        boolean pinned = u.hostname();
        sb.append(indent).append("reverse_proxy ").append(pinned ? u.pinnedUrl(r.resolved()) : u.url());
        boolean serverName = pinned && u.https();
        if (headers.isEmpty() && !r.tlsSkipVerify() && !pinned) {
            return sb.append('\n').toString();
        }
        sb.append(" {\n");
        if (pinned) {
            sb.append(indent).append("\theader_up Host ").append(u.hostHeader()).append('\n');
        }
        headers.forEach((k, v) -> sb.append(indent).append("\theader_up ").append(k).append(" \"").append(v)
                .append("\"\n"));
        if (r.tlsSkipVerify() || serverName) {
            sb.append(indent).append("\ttransport http {\n");
            if (serverName) sb.append(indent).append("\t\ttls_server_name ").append(u.host()).append('\n');
            if (r.tlsSkipVerify()) sb.append(indent).append("\t\ttls_insecure_skip_verify\n");
            sb.append(indent).append("\t}\n");
        }
        return sb.append(indent).append("}\n").toString();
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
