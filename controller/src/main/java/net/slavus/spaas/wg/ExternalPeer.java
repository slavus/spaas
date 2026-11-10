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
 */
public record ExternalPeer(String name, String publicKey, String ip, List<String> allowedIps, String endpoint,
        Integer keepalive) {

    /** Najmanji prefiks podmreže iza peera (šire mreže bi na edgeu progutale previše prometa). */
    public static final int MIN_SUBNET_PREFIX = 8;
    private static final Pattern ENDPOINT = Pattern.compile(
            "^(?:\\d{1,3}(?:\\.\\d{1,3}){3}|[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                    + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+):(\\d{1,5})$");

    /** Podmreže iza peera (sve iz {@code allowedIps} osim {@code <ip>/32}). */
    @JsonIgnore
    public List<String> subnets() {
        if (allowedIps == null) return List.of();
        List<String> out = new ArrayList<>(allowedIps);
        out.remove(ip + "/32");
        return out;
    }

    /** {@code host:port} s portom 1–65535 (IPv4 ili ime hosta, bez razmaka i novih redova). */
    public static boolean isValidEndpoint(String endpoint) {
        if (endpoint == null || endpoint.length() > 260) return false;
        var m = ENDPOINT.matcher(endpoint);
        if (!m.matches()) return false;
        int port = Integer.parseInt(m.group(1));
        String host = endpoint.substring(0, endpoint.lastIndexOf(':'));
        if (host.matches("^[0-9.]+$") && !WgAddressing.isIpv4(host)) return false;
        return port >= 1 && port <= 65535;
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
