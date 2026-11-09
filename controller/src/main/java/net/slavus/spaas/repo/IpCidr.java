package net.slavus.spaas.repo;

/**
 * Stroga provjera IPv4 ili IPv6 adrese s neobaveznim prefiksom ({@code /n}). Samo sintaksa, bez DNS-a i bez
 * {@code InetAddress} (koji bi ime hosta razriješio). Vodeće nule u IPv4 oktetima i u prefiksu nisu dopuštene, kao ni
 * zona ({@code %eth0}).
 */
public final class IpCidr {

    private IpCidr() {}

    public static boolean isValid(String s) {
        if (s == null || s.isEmpty()) return false;
        int slash = s.indexOf('/');
        String addr = slash < 0 ? s : s.substring(0, slash);
        boolean v6 = addr.indexOf(':') >= 0;
        if (!(v6 ? isIpv6(addr) : isIpv4(addr))) return false;
        if (slash < 0) return true;
        int prefix = number(s.substring(slash + 1), 3);
        return prefix >= 0 && prefix <= (v6 ? 128 : 32);
    }

    static boolean isIpv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            int n = number(p, 3);
            if (n < 0 || n > 255) return false;
        }
        return true;
    }

    static boolean isIpv6(String s) {
        int dc = s.indexOf("::");
        if (dc >= 0 && s.indexOf("::", dc + 1) >= 0) return false;
        if (dc >= 0) {
            String head = s.substring(0, dc);
            String tail = s.substring(dc + 2);
            int h = head.isEmpty() ? 0 : groups(head, false);
            int t = tail.isEmpty() ? 0 : groups(tail, true);
            return h >= 0 && t >= 0 && h + t <= 7;
        }
        return groups(s, true) == 8;
    }

    /** Broj 16-bitnih grupa; zadnja smije biti IPv4 (dvije grupe) ako je {@code ipv4Tail}; -1 ako nije ispravno. */
    private static int groups(String s, boolean ipv4Tail) {
        String[] parts = s.split(":", -1);
        int count = 0;
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (ipv4Tail && i == parts.length - 1 && p.indexOf('.') >= 0) {
                if (!isIpv4(p)) return -1;
                count += 2;
            } else if (p.isEmpty() || p.length() > 4 || !p.chars().allMatch(IpCidr::isHex)) {
                return -1;
            } else {
                count++;
            }
        }
        return count;
    }

    private static boolean isHex(int c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    /** Decimalni broj od najviše {@code maxDigits} znamenki bez vodećih nula; -1 ako nije ispravan. */
    private static int number(String s, int maxDigits) {
        if (s.isEmpty() || s.length() > maxDigits || !s.chars().allMatch(c -> c >= '0' && c <= '9')) return -1;
        if (s.length() > 1 && s.charAt(0) == '0') return -1;
        return Integer.parseInt(s);
    }
}
