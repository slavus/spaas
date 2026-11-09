package net.slavus.spaas.wg;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adresiranje WireGuard podmreže (samo IPv4). Edge je prva adresa podmreže,
 * ostali nodeovi dobivaju najmanju slobodnu. Mrežna i broadcast adresa se ne dodjeljuju.
 */
public final class WgAddressing {

    private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final Pattern CIDR = Pattern.compile("^([0-9.]+)/(\\d{1,2})$");

    private WgAddressing() {}

    /** Podmreža razložena na mrežnu adresu i duljinu prefiksa. */
    record Subnet(int network, int prefix) {
        int broadcast() {
            return network | ~mask();
        }

        int mask() {
            return -1 << (32 - prefix);
        }

        boolean contains(int ip) {
            return (ip & mask()) == network;
        }

        /** Dodjeljiva adresa: unutar podmreže, ne mrežna i ne broadcast. */
        boolean isHost(int ip) {
            return contains(ip) && ip != network && ip != broadcast();
        }
    }

    public static String edgeIp(String subnet) {
        return toString(parseSubnet(subnet).network() + 1);
    }

    public static String allocate(String subnet, Collection<String> used) {
        Subnet s = parseSubnet(subnet);
        java.util.Set<Integer> taken = new java.util.HashSet<>();
        for (String u : used) {
            taken.add(parse(u));
        }
        taken.add(s.network() + 1);
        // long zbog podmreža do /8 (granica petlje ne smije preliti int)
        for (long ip = (long) s.network() + 1; ip < (long) s.broadcast(); ip++) {
            if (!taken.contains((int) ip)) {
                return toString((int) ip);
            }
        }
        throw new IllegalStateException("WireGuard podmreža je puna: " + subnet);
    }

    /** Ispravna WireGuard podmreža ({@link #parseSubnet}): IPv4 mrežna adresa, prefiks 8 do 30. */
    public static boolean isValidSubnet(String cidr) {
        try {
            parseSubnet(cidr);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Strogi parser CIDR-a: mrežna adresa, prefiks 8 do 30. */
    static Subnet parseSubnet(String cidr) {
        Matcher m = cidr == null ? null : CIDR.matcher(cidr);
        if (m == null || !m.matches()) {
            throw new IllegalArgumentException("Neispravna WireGuard podmreža: " + cidr);
        }
        int prefix = Integer.parseInt(m.group(2));
        if (prefix < 8 || prefix > 30) {
            throw new IllegalArgumentException("Prefiks WireGuard podmreže mora biti od 8 do 30: " + cidr);
        }
        int network = parse(m.group(1));
        Subnet s = new Subnet(network, prefix);
        if ((network & s.mask()) != network) {
            throw new IllegalArgumentException("Podmreža mora počinjati mrežnom adresom: " + cidr);
        }
        return s;
    }

    static int parse(String ip) {
        Matcher m = ip == null ? null : IPV4.matcher(ip);
        if (m == null || !m.matches()) {
            throw new IllegalArgumentException("Neispravna IPv4 adresa: " + ip);
        }
        int result = 0;
        for (int i = 1; i <= 4; i++) {
            int octet = Integer.parseInt(m.group(i));
            if (octet > 255) {
                throw new IllegalArgumentException("Neispravna IPv4 adresa: " + ip);
            }
            result = (result << 8) | octet;
        }
        return result;
    }

    static String toString(int ip) {
        return ((ip >>> 24) & 255) + "." + ((ip >>> 16) & 255) + "." + ((ip >>> 8) & 255) + "." + (ip & 255);
    }
}
