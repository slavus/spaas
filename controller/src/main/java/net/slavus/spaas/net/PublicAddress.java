package net.slavus.spaas.net;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import net.slavus.spaas.wg.WgAddressing;

/**
 * Je li adresa javna unicast adresa na koju kontroler smije otvoriti vezu prema cilju koji je upisao korisnik (proba
 * SFTP cilja, webhook, SMTP), zajednička pravila protiv SSRF-a. Nije javno:
 * <ul>
 *   <li>IPv4: {@code 0.0.0.0/8}, loopback, privatne ({@code 10/8}, {@code 172.16/12}, {@code 192.168/16}),
 *       link-local {@code 169.254/16} (i metapodaci {@code 169.254.169.254}), CGNAT {@code 100.64/10},
 *       {@code 192.0.0/24}, {@code 198.18/15}, multicast, rezervirano i broadcast ({@code >= 224}) te wg podmreža
 *       klastera;</li>
 *   <li>IPv6: neodređena i loopback, link-local, site-local, ULA {@code fc00::/7}, multicast, {@code ::/96} (IPv4
 *       kompatibilne) i {@code ::ffff:0:0/96} (mapirane), NAT64 {@code 64:ff9b::/96} i {@code 64:ff9b:1::/48},
 *       Teredo {@code 2001::/32} i 6to4 {@code 2002::/16} s unutarnjom IPv4 adresom.</li>
 * </ul>
 */
public final class PublicAddress {

    private PublicAddress() {}

    /** @param wgSubnet wg podmreža klastera (npr. {@code 10.100.0.0/24}) ili null */
    public static boolean isPublic(InetAddress a, String wgSubnet) {
        if (a == null || a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            return publicV4(b) && !inWg(b, wgSubnet);
        }
        if (a instanceof Inet6Address) {
            int b0 = b[0] & 0xff;
            if ((b0 & 0xfe) == 0xfc) { // jedinstvene lokalne fc00::/7
                return false;
            }
            boolean zero10 = true;
            for (int i = 0; i < 10; i++) {
                zero10 &= b[i] == 0;
            }
            // ::/96 (IPv4 kompatibilne) i ::ffff:0:0/96 (mapirane) mogu skrivati unutarnju IPv4 adresu
            if (zero10 && ((b[10] == 0 && b[11] == 0) || ((b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff))) {
                return false;
            }
            // NAT64 64:ff9b::/96 i lokalni 64:ff9b:1::/48
            if (b[0] == 0 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) {
                return false;
            }
            // Teredo 2001:0::/32
            if (b0 == 0x20 && b[1] == 0x01 && b[2] == 0 && b[3] == 0) {
                return false;
            }
            // 6to4 2002::/16: javna samo s javnom ugrađenom IPv4 adresom
            if (b0 == 0x20 && b[1] == 0x02) {
                byte[] v4 = {b[2], b[3], b[4], b[5]};
                try {
                    InetAddress inner = InetAddress.getByAddress(v4);
                    return isPublic(inner, wgSubnet);
                } catch (UnknownHostException e) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Adresa koja nije dopuštena ni za host s popisa iznimki (npr. {@code notify.allowHosts}): neodređena
     * ({@code 0.0.0.0/8}, {@code ::}), loopback, link-local ({@code 169.254/16} s metapodacima oblaka,
     * {@code fe80::/10}) i AWS IPv6 metapodaci {@code fd00:ec2::254}, i kad su skrivene u IPv4-kompatibilnoj, mapiranoj
     * ili NAT64 IPv6 adresi.
     */
    public static boolean neverAllowed(InetAddress a) {
        if (a == null || a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int b0 = b[0] & 0xff;
            return b0 == 0 || b0 == 127 || (b0 == 169 && (b[1] & 0xff) == 254);
        }
        if (b.length != 16) {
            return true;
        }
        // fd00:ec2::254
        byte[] ec2 = {(byte) 0xfd, 0, 0x0e, (byte) 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54};
        if (java.util.Arrays.equals(b, ec2)) {
            return true;
        }
        boolean zero10 = true;
        for (int i = 0; i < 10; i++) {
            zero10 &= b[i] == 0;
        }
        boolean embedded = (zero10 && ((b[10] == 0 && b[11] == 0) || ((b[10] & 0xff) == 0xff
                && (b[11] & 0xff) == 0xff)))
                || (b[0] == 0 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b);
        if (embedded) {
            try {
                return neverAllowed(InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]}));
            } catch (UnknownHostException e) {
                return true;
            }
        }
        return false;
    }

    private static boolean publicV4(byte[] b) {
        int b0 = b[0] & 0xff;
        int b1 = b[1] & 0xff;
        return b0 != 0 // 0.0.0.0/8
                && b0 != 10 && b0 != 127
                && !(b0 == 172 && (b1 & 0xf0) == 16)
                && !(b0 == 192 && b1 == 168)
                && !(b0 == 169 && b1 == 254)
                && !(b0 == 100 && (b1 & 0xc0) == 64) // CGNAT 100.64/10
                && !(b0 == 192 && b1 == 0 && (b[2] & 0xff) == 0) // 192.0.0/24
                && !(b0 == 198 && (b1 == 18 || b1 == 19)) // 198.18/15
                && b0 < 224; // multicast, rezervirano, broadcast
    }

    private static boolean inWg(byte[] b, String wgSubnet) {
        if (wgSubnet == null || !WgAddressing.isValidSubnet(wgSubnet)) {
            return false;
        }
        int ip = ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
        return WgAddressing.subnet(wgSubnet).contains(ip);
    }
}
