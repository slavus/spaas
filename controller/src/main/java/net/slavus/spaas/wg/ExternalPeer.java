package net.slavus.spaas.wg;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.ServiceName;

/**
 * WireGuard peer izvan klastera ({@code wireguard/external/<ime>.yml}): uređaj ili server kojem je edge jedini peer.
 * U gitu su samo javni ključ, adresa iz {@code wgSubnet} i {@code allowedIps} na edgeu (prva je uvijek
 * {@code <ip>/32}, iza nje po želji podmreže iza peera); privatni ključ generira preglednik i nikad ne stiže do
 * kontrolera. {@code endpoint} ({@code host:port}) i {@code keepalive} (sekunde) su po želji.
 *
 * <p>Podmreže iza peera dobivaju rutu na edgeu, pa moraju biti privatne (RFC 1918 ili {@code 100.64.0.0/10}, najviše
 * {@code /16}); javna podmreža (najviše {@code /24}) samo uz izričit {@code allowPublic: true}. Loopback,
 * link-local, multicast i rezervirani rasponi nikad.
 */
public record ExternalPeer(String name, String publicKey, String ip, List<String> allowedIps, String endpoint,
        Integer keepalive, Boolean allowPublic) {

    /** Najmanji prefiks koji parser uopće prihvaća; stvarna granica je {@link #MIN_PRIVATE_PREFIX}/{@link #MIN_PUBLIC_PREFIX}. */
    public static final int MIN_SUBNET_PREFIX = 8;
    public static final int MIN_PRIVATE_PREFIX = 16;
    public static final int MIN_PUBLIC_PREFIX = 24;
    private static final Pattern ENDPOINT = Pattern.compile(
            "^(?:\\d{1,3}(?:\\.\\d{1,3}){3}|[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                    + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+):(\\d{1,5})$");

    /** Nikad ne idu iza peera: 0/8, loopback, link-local (metapodaci), multicast, rezervirano i broadcast. */
    public static final List<WgAddressing.Cidr> NEVER = List.of("0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16",
            "224.0.0.0/4", "240.0.0.0/4").stream().map(c -> WgAddressing.parseCidr(c, 1)).toList();
    /** Privatni rasponi (RFC 1918 i CGNAT). */
    public static final List<WgAddressing.Cidr> PRIVATE = List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
            "100.64.0.0/10").stream().map(c -> WgAddressing.parseCidr(c, 1)).toList();

    /** Problem jedne podmreže: kod kršenja ({@code PEER_SUBNET_*}) i poruka. */
    public record SubnetProblem(String code, String message) {}

    /** Javna podmreža je dopuštena samo izričito. */
    @JsonIgnore
    public boolean publicAllowed() {
        return Boolean.TRUE.equals(allowPublic);
    }

    /** Podmreže iza peera (sve iz {@code allowedIps} osim {@code <ip>/32}). */
    @JsonIgnore
    public List<String> subnets() {
        if (allowedIps == null) return List.of();
        List<String> out = new ArrayList<>(allowedIps);
        out.remove(ip + "/32");
        return out;
    }

    /** Pravila raspona za podmrežu iza peera (bez usporedbe s drugim peerovima i edgeom) ili null. */
    public static SubnetProblem subnetProblem(WgAddressing.Cidr c, boolean allowPublic) {
        if (NEVER.stream().anyMatch(c::overlaps)) {
            return new SubnetProblem("PEER_SUBNET_FORBIDDEN", "Podmreža " + c
                    + " zahvaća loopback, link-local (metapodatke), multicast ili rezervirani raspon");
        }
        boolean priv = PRIVATE.stream().anyMatch(p -> p.contains(c));
        if (priv) {
            return c.prefix() < MIN_PRIVATE_PREFIX ? new SubnetProblem("PEER_SUBNET_INVALID", "Podmreža " + c
                    + " je preširoka: privatna najviše /" + MIN_PRIVATE_PREFIX) : null;
        }
        if (!allowPublic) {
            return new SubnetProblem("PEER_SUBNET_PUBLIC", "Podmreža " + c + " nije privatna (10/8, 172.16/12,"
                    + " 192.168/16, 100.64/10); javnu podmrežu iza peera treba izričito dopustiti");
        }
        return c.prefix() < MIN_PUBLIC_PREFIX ? new SubnetProblem("PEER_SUBNET_INVALID", "Podmreža " + c
                + " je preširoka: javna najviše /" + MIN_PUBLIC_PREFIX) : null;
    }

    /** {@code host:port} s portom 1–65535 (IPv4 ili ime hosta, bez razmaka i novih redova). */
    public static boolean isValidEndpoint(String endpoint) {
        if (endpoint == null || endpoint.length() > 260) return false;
        var m = ENDPOINT.matcher(endpoint);
        if (!m.matches()) return false;
        int port = Integer.parseInt(m.group(1));
        String host = endpointHost(endpoint);
        if (host.matches("^[0-9.]+$") && !WgAddressing.isIpv4(host)) return false;
        return port >= 1 && port <= 65535;
    }

    /** Host iz {@code host:port}. */
    public static String endpointHost(String endpoint) {
        return endpoint.substring(0, endpoint.lastIndexOf(':'));
    }

    /**
     * Greška u samom peeru (bez usporedbe s drugima) ili null. Ista provjera vrijedi pri spremanju i prije pisanja u
     * {@code wg0.conf} edgea, jer konfiguraciju piše root.
     */
    public String problem(String wgSubnet) {
        if (!ServiceName.isValid(name)) return "neispravno ime peera: " + name;
        if (!WgConfig.isPublicKey(publicKey)) return "neispravan javni ključ";
        WgAddressing.Cidr subnet;
        int addr;
        try {
            subnet = WgAddressing.subnet(wgSubnet);
            addr = WgAddressing.address(ip);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        if (!WgAddressing.isIpv4(ip) || !subnet.contains(addr) || addr == subnet.network()
                || addr == subnet.network() + 1 || addr == (subnet.network() | ~WgAddressing.Cidr.mask(subnet.prefix()))) {
            return "adresa " + ip + " nije dodjeljiva u podmreži " + wgSubnet;
        }
        if (allowedIps == null || allowedIps.isEmpty() || !allowedIps.get(0).equals(ip + "/32")) {
            return "allowedIps mora počinjati adresom peera " + ip + "/32";
        }
        List<WgAddressing.Cidr> seen = new ArrayList<>();
        for (String s : subnets()) {
            WgAddressing.Cidr c;
            try {
                c = WgAddressing.parseCidr(s, MIN_SUBNET_PREFIX);
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
            SubnetProblem p = subnetProblem(c, publicAllowed());
            if (p != null) return p.message();
            if (c.overlaps(subnet)) return "podmreža " + s + " preklapa se s WireGuard podmrežom " + wgSubnet;
            for (WgAddressing.Cidr o : seen) {
                if (c.overlaps(o)) return "podmreže " + o + " i " + s + " se preklapaju";
            }
            seen.add(c);
        }
        if (endpoint != null && !isValidEndpoint(endpoint)) return "neispravan endpoint: " + endpoint;
        if (keepalive != null && (keepalive < 0 || keepalive > 65535)) return "keepalive mora biti 0–65535";
        return null;
    }
}
