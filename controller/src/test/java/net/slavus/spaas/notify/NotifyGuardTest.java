package net.slavus.spaas.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.net.PublicAddress;
import org.junit.jupiter.api.Test;

/** SSRF: odredišta obavijesti (webhook, SMTP) samo na javne adrese, osim hostova iz {@code notify.allowHosts}. */
class NotifyGuardTest {

    static final String WG = "10.100.0.0/24";

    /** Lažni DNS: ime → adrese. */
    static NotifyGuard.Resolver dns(Map<String, List<String>> names) {
        return host -> {
            List<String> ips = names.get(host);
            if (ips == null) throw new UnknownHostException(host);
            InetAddress[] out = new InetAddress[ips.size()];
            for (int i = 0; i < ips.size(); i++) out[i] = InetAddress.getByName(ips.get(i));
            return out;
        };
    }

    static String refusedCode(Runnable r) {
        ValidationException e = assertThrows(ValidationException.class, r::run);
        return e.violations().get(0).code();
    }

    @Test
    void metadataAddressRefused() {
        NotifyGuard.Resolver dns = dns(Map.of("meta.example.com", List.of("169.254.169.254")));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("169.254.169.254", 443, "https",
                List.of(), WG, dns(Map.of("169.254.169.254", List.of("169.254.169.254"))))));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("meta.example.com", 443, "https",
                List.of(), WG, dns)));
        // IPv6 oblici iste adrese: mapirana i NAT64
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("m6.example.com", 443, "https",
                List.of(), WG, dns(Map.of("m6.example.com", List.of("64:ff9b::a9fe:a9fe"))))));
        assertFalse(PublicAddress.isPublic(v6("::ffff:169.254.169.254"), null));
        assertFalse(PublicAddress.isPublic(v6("2002:a9fe:a9fe::1"), null)); // 6to4 s metapodacima
        assertFalse(PublicAddress.isPublic(v6("fd00::1"), null)); // ULA
        assertFalse(PublicAddress.isPublic(v6("2001:0:4136:e378::1"), null)); // Teredo
    }

    @Test
    void privateRefusedUnlessAllowed() {
        NotifyGuard.Resolver dns = dns(Map.of("hooks.lan", List.of("192.168.1.10"), "localhost",
                List.of("127.0.0.1"), "relay.lan", List.of("10.0.0.5")));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("hooks.lan", 443, "https", List.of(), WG,
                dns)));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("localhost", 443, "https", List.of(), WG,
                dns)));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("100.64.0.1", 443, "https", List.of(),
                WG, dns(Map.of("100.64.0.1", List.of("100.64.0.1"))))));
        // interni primatelj iz allowHosts prolazi, i preko http-a i na bilo kojem SMTP portu
        InetAddress a = NotifyGuard.check("Hooks.LAN.", 8080, "http", List.of("hooks.lan"), WG, dns);
        assertEquals("192.168.1.10", a.getHostAddress());
        assertEquals("10.0.0.5", NotifyGuard.check("relay.lan", 1025, "smtp", List.of("relay.lan"), WG, dns)
                .getHostAddress());
    }

    @Test
    void allowHostsNeverLoopbackOrMetadata() {
        for (String ip : List.of("127.0.0.1", "0.0.0.0", "0.1.2.3", "169.254.169.254", "169.254.10.1", "::1", "::",
                "fe80::1", "fd00:ec2::254", "64:ff9b::a9fe:a9fe", "64:ff9b::7f00:1")) {
            NotifyGuard.Resolver dns = dns(Map.of("intern.lan", List.of(ip)));
            assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("intern.lan", 443, "https",
                    List.of("intern.lan"), WG, dns)), ip);
            assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("intern.lan", 25, "smtp",
                    List.of("intern.lan"), WG, dns)), ip);
        }
        // privatna adresa iz allowHosts i dalje prolazi
        assertEquals("10.0.0.5", NotifyGuard.check("intern.lan", 443, "https", List.of("intern.lan"), WG,
                dns(Map.of("intern.lan", List.of("10.0.0.5")))).getHostAddress());
        // loopback samo uz izričitu dozvolu (testovi), metapodaci ni tada
        NotifyGuard.Resolver lo = dns(Map.of("intern.lan", List.of("127.0.0.1")));
        assertEquals("127.0.0.1", NotifyGuard.check("intern.lan", 8080, "http", List.of("intern.lan"), WG, lo, true)
                .getHostAddress());
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("intern.lan", 443, "https",
                List.of("intern.lan"), WG, dns(Map.of("intern.lan", List.of("169.254.169.254"))), true)));
    }

    @Test
    void wgSubnetRefused() {
        NotifyGuard.Resolver dns = dns(Map.of("wg.example.com", List.of("10.100.0.7")));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("wg.example.com", 443, "https", List.of(),
                WG, dns)));
        // isto pravilo i za podmrežu koja nije privatna (wg podmreža klastera može biti bilo koja)
        assertFalse(PublicAddress.isPublic(v4("203.0.113.9"), "203.0.113.0/24"));
        assertTrue(PublicAddress.isPublic(v4("203.0.113.9"), WG));
    }

    @Test
    void httpRefusedForPublicWebhook() {
        NotifyGuard.Resolver dns = dns(Map.of("hooks.example.com", List.of("93.184.216.34")));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("hooks.example.com", 80, "http",
                List.of(), WG, dns)));
        InetAddress a = NotifyGuard.check("hooks.example.com", 443, "https", List.of(), WG, dns);
        assertEquals("93.184.216.34", a.getHostAddress());
    }

    @Test
    void smtpPortOutsideListRefused() {
        NotifyGuard.Resolver dns = dns(Map.of("smtp.example.com", List.of("93.184.216.34")));
        for (int port : List.of(25, 465, 587, 2525)) {
            assertEquals("93.184.216.34", NotifyGuard.check("smtp.example.com", port, "smtp", List.of(), WG, dns)
                    .getHostAddress());
        }
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("smtp.example.com", 22, "smtp", List.of(),
                WG, dns)));
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("smtp.example.com", 6379, "smtp",
                List.of(), WG, dns)));
    }

    @Test
    void mixedPublicPrivateResolutionRefused() {
        NotifyGuard.Resolver dns = dns(Map.of("mixed.example.com", List.of("93.184.216.34", "10.0.0.1")));
        ValidationException e = assertThrows(ValidationException.class,
                () -> NotifyGuard.check("mixed.example.com", 443, "https", List.of(), WG, dns));
        assertTrue(e.violations().get(0).message().contains("10.0.0.1"), e.violations().get(0).message());
        assertEquals(NotifyGuard.CODE, refusedCode(() -> NotifyGuard.check("nema.example.com", 443, "https",
                List.of(), WG, dns)));
    }

    private static InetAddress v4(String ip) {
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    /** IPv6 adresa iz bajtova (bez pretvaranja mapiranih u IPv4). */
    private static InetAddress v6(String ip) {
        try {
            byte[] b = InetAddress.getByName(ip).getAddress();
            if (b.length == 4) {
                byte[] m = new byte[16];
                m[10] = (byte) 0xff;
                m[11] = (byte) 0xff;
                System.arraycopy(b, 0, m, 12, 4);
                b = m;
            }
            return java.net.Inet6Address.getByAddress(null, b, -1);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
