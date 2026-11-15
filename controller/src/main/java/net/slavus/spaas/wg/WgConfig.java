package net.slavus.spaas.wg;

import net.slavus.spaas.repo.ServiceName;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Generira {@code wg0.conf} za edge i za ostale nodeove. Privatni ključ nikad nije u konfiguraciji:
 * učitava se iz {@code /etc/wireguard/wg0.key} kroz {@code PostUp}. Svi ulazi se strogo validiraju
 * jer završavaju u datoteci koju piše root.
 */
public final class WgConfig {

    public static final int PORT = 51820;
    /** Oznaka ({@code ip route ... proto}) ruta koje spaas drži na wg0 edgea za podmreže iza vanjskih peerova. */
    public static final String ROUTE_PROTO = "177";
    private static final Pattern PUBLIC_KEY = Pattern.compile("^[A-Za-z0-9+/]{43}=$");
    private static final Pattern HOST = Pattern.compile(
            "^(?:(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+)$");
    private static final String POST_UP = "PostUp = wg set %i private-key /etc/wireguard/wg0.key";

    private WgConfig() {}

    public record Peer(String node, String publicKey, String ip) {}

    public static String edge(String edgeIp, String subnet, List<Peer> peers) {
        return edge(edgeIp, subnet, peers, List.of());
    }

    /**
     * Edge s peerovima nodeova i vanjskim peerovima ({@link ExternalPeer}): vanjski peer ima {@code AllowedIPs} =
     * svoja adresa i podmreže iza njega, po želji {@code Endpoint} i {@code PersistentKeepalive}.
     */
    public static String edge(String edgeIp, String subnet, List<Peer> peers, List<ExternalPeer> external) {
        return edge(edgeIp, subnet, peers, external, List.of());
    }

    /**
     * {@code routed}: podmreže iza vanjskih peerova koje dobivaju rutu na wg0 (one koje je runtime stvarno postavio). Edge
     * ima {@code Table = off}, pa wg-quick pri podizanju ne dodaje rute sam (ni ne pada na „File exists“), nego ih
     * dodaju {@code PostUp} linije s istom oznakom {@code proto} kao runtime ({@code WireguardService}); boot i runtime
     * tako imaju iste rute. {@code wg-quick strip} izbacuje {@code Table} i {@code PostUp}, pa ih {@code syncconf} ne
     * vidi.
     */
    public static String edge(String edgeIp, String subnet, List<Peer> peers, List<ExternalPeer> external,
            List<String> routed) {
        WgAddressing.Subnet s = WgAddressing.parseSubnet(subnet);
        requireEdgeIp(edgeIp, s);
        Set<String> allowedRoutes = new HashSet<>();
        external.forEach(p -> allowedRoutes.addAll(p.subnets()));
        StringBuilder sb = new StringBuilder();
        sb.append("# Generirao spaas. Ne uređivati ručno.\n");
        sb.append("[Interface]\n");
        sb.append("Address = ").append(edgeIp).append('/').append(s.prefix()).append('\n');
        sb.append("ListenPort = ").append(PORT).append('\n');
        sb.append("Table = off\n");
        sb.append(POST_UP).append('\n');
        for (String r : routed) {
            if (!allowedRoutes.contains(r)) {
                throw new IllegalArgumentException("Ruta " + r + " nije podmreža vanjskog peera");
            }
            WgAddressing.parseCidr(r, ExternalPeer.MIN_SUBNET_PREFIX);
            // add, ne replace: ni pri podizanju se ne preuzima tuđa ruta (postojeća samo ostaje, || true)
            sb.append("PostUp = ip -4 route add ").append(r).append(" dev %i proto ").append(ROUTE_PROTO)
                    .append(" || true\n");
        }
        Set<String> names = new HashSet<>();
        Set<Integer> ips = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (Peer p : peers) {
            ServiceName.validate(p.node());
            requireKey(p.publicKey());
            int ip = WgAddressing.parse(p.ip());
            if (!s.isHost(ip) || ip == s.network() + 1) {
                throw new IllegalArgumentException("Adresa noda " + p.node() + " nije dodjeljiva u podmreži: " + p.ip());
            }
            if (!names.add(p.node()) || !ips.add(ip) || !keys.add(p.publicKey())) {
                throw new IllegalArgumentException("Duplicirani node, adresa ili ključ: " + p.node() + " " + p.ip());
            }
            sb.append("\n# ").append(p.node()).append('\n');
            sb.append("[Peer]\n");
            sb.append("PublicKey = ").append(p.publicKey()).append('\n');
            sb.append("AllowedIPs = ").append(p.ip()).append("/32\n");
        }
        Set<String> externalNames = new HashSet<>();
        List<WgAddressing.Cidr> subnets = new java.util.ArrayList<>();
        for (ExternalPeer p : external) {
            String problem = p.problem(subnet);
            if (problem != null) {
                throw new IllegalArgumentException("Vanjski peer " + p.name() + ": " + problem);
            }
            if (!externalNames.add(p.name()) || !ips.add(WgAddressing.parse(p.ip())) || !keys.add(p.publicKey())) {
                throw new IllegalArgumentException("Duplicirani vanjski peer, adresa ili ključ: " + p.name());
            }
            for (String c : p.subnets()) {
                WgAddressing.Cidr cidr = WgAddressing.parseCidr(c, ExternalPeer.MIN_SUBNET_PREFIX);
                if (subnets.stream().anyMatch(cidr::overlaps)) {
                    throw new IllegalArgumentException("Podmreža " + c + " vanjskog peera " + p.name()
                            + " preklapa se s drugim peerom");
                }
                subnets.add(cidr);
            }
            sb.append("\n# vanjski: ").append(p.name()).append('\n');
            sb.append("[Peer]\n");
            sb.append("PublicKey = ").append(p.publicKey()).append('\n');
            sb.append("AllowedIPs = ").append(String.join(", ", p.allowedIps())).append('\n');
            if (p.endpoint() != null) {
                sb.append("Endpoint = ").append(p.endpoint()).append('\n');
            }
            if (p.keepalive() != null && p.keepalive() > 0) {
                sb.append("PersistentKeepalive = ").append(p.keepalive()).append('\n');
            }
        }
        return sb.toString();
    }

    public static String node(String nodeIp, String subnet, String edgePublicKey, String edgeEndpoint) {
        WgAddressing.Subnet s = WgAddressing.parseSubnet(subnet);
        int ip = WgAddressing.parse(nodeIp);
        int edge = s.network() + 1;
        if (!s.isHost(ip) || ip == edge) {
            throw new IllegalArgumentException("Adresa noda nije dodjeljiva u podmreži: " + nodeIp);
        }
        requireKey(edgePublicKey);
        requireEndpoint(edgeEndpoint);
        return "# Generirao spaas. Ne uređivati ručno.\n"
                + "[Interface]\n"
                + "Address = " + nodeIp + "/" + s.prefix() + "\n"
                // stalan port: syncconf bez ListenPort bi ga promijenio
                + "ListenPort = " + PORT + "\n"
                + POST_UP + "\n"
                + "\n[Peer]\n"
                + "PublicKey = " + edgePublicKey + "\n"
                + "AllowedIPs = " + WgAddressing.toString(edge) + "/32\n"
                + "Endpoint = " + edgeEndpoint + ":" + PORT + "\n"
                + "PersistentKeepalive = 25\n";
    }

    private static void requireEdgeIp(String edgeIp, WgAddressing.Subnet s) {
        if (WgAddressing.parse(edgeIp) != s.network() + 1) {
            throw new IllegalArgumentException("Gateway mora imati prvu adresu podmreže: " + edgeIp);
        }
    }

    /** Ispravan WireGuard javni ključ (base64 od 32 bajta). */
    public static boolean isPublicKey(String key) {
        return key != null && PUBLIC_KEY.matcher(key).matches();
    }

    private static void requireKey(String key) {
        if (!isPublicKey(key)) {
            throw new IllegalArgumentException("Neispravan WireGuard javni ključ");
        }
    }

    /** IPv4 adresa ili ime domene (bez razmaka, novih redova i dvotočke). */
    private static void requireEndpoint(String endpoint) {
        if (endpoint == null) {
            throw new IllegalArgumentException("Nedostaje gateway endpoint");
        }
        boolean ipv4 = endpoint.matches("^\\d{1,3}(\\.\\d{1,3}){3}$");
        if (ipv4) {
            WgAddressing.parse(endpoint);
        } else if (!HOST.matcher(endpoint).matches() || endpoint.length() > 253) {
            throw new IllegalArgumentException("Neispravan gateway endpoint: " + endpoint);
        }
    }
}
