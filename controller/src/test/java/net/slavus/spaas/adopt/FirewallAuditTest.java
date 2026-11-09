package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Revizija vatrozida: parsiranje {@code ss -H -lntup} i {@code docker inspect} svih kontejnera. */
class FirewallAuditTest {

    static Map<String, FirewallAudit.Port> byKey(FirewallAudit.Result r) {
        return r.ports().stream().collect(Collectors.toMap(FirewallAudit.Port::key, p -> p));
    }

    @Test
    void listenersIpv6InterfaceScopedAndUdp() {
        String ss = """
                tcp LISTEN 0 511          [::]:8443        [::]:*  users:(("nginx",pid=1,fd=6),("nginx",pid=2,fd=6))
                udp UNCONN 0 0      0.0.0.0%eth0:68     0.0.0.0:*  users:(("dhclient",pid=3,fd=7))
                udp UNCONN 0 0                *:5353          *:*  users:(("avahi-daemon",pid=4,fd=12))
                udp UNCONN 0 0     127.0.0.53%lo:53     0.0.0.0:*  users:(("systemd-resolve",pid=5,fd=13))
                tcp LISTEN 0 128         [::1]:631         [::]:*  users:(("cupsd",pid=6,fd=7))
                tcp LISTEN 0 128  [::ffff:127.0.0.1]:9000  *:*     users:(("php",pid=7,fd=7))
                tcp LISTEN 0 128       0.0.0.0:53       0.0.0.0:*  users:(("dnsmasq",pid=8,fd=5))
                udp UNCONN 0 0         0.0.0.0:53       0.0.0.0:*  users:(("dnsmasq",pid=8,fd=4))
                """;
        FirewallAudit.Result r = FirewallAudit.parse(ss, "", Set.of(22));
        assertEquals(List.of("22/tcp", "53/tcp", "53/udp", "68/udp", "5353/udp", "8443/tcp"),
                r.ports().stream().map(FirewallAudit.Port::key).toList());
        Map<String, FirewallAudit.Port> p = byKey(r);
        assertEquals(List.of("proces nginx (::)"), p.get("8443/tcp").sources());
        assertTrue(p.get("68/udp").sources().get(0).contains("dhclient"));
        assertTrue(p.get("22/tcp").ssh(), "port sshd-a ulazi i kad ga ss ne pokazuje");
        assertFalse(p.get("53/udp").ssh());
    }

    @Test
    void allContainersIncludingStoppedAndRangesAsOneEntry() {
        StringBuilder big = new StringBuilder("{");
        for (int port = 20000; port <= 30000; port++) {
            if (port > 20000) big.append(',');
            big.append("\"").append(port).append("/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"").append(port)
                    .append("\"}]");
        }
        big.append('}');
        String inspect = String.join("\n",
                "/web\ttrue\t{\"80/tcp\":[{\"HostIp\":\"0.0.0.0\",\"HostPort\":\"8080\"},{\"HostIp\":\"::\","
                        + "\"HostPort\":\"8080\"}],\"81/tcp\":null}\t{\"80/tcp\":[{\"HostIp\":\"\",\"HostPort\":\"8080\"}]}",
                "/db\ttrue\t{\"5432/tcp\":[{\"HostIp\":\"127.0.0.1\",\"HostPort\":\"5432\"}]}\t{}",
                "/rtp\ttrue\t{\"10000/udp\":[{\"HostIp\":\"\",\"HostPort\":\"10000\"}],"
                        + "\"10001/udp\":[{\"HostIp\":\"\",\"HostPort\":\"10001\"}],"
                        + "\"10002/udp\":[{\"HostIp\":\"\",\"HostPort\":\"10002\"}]}\tnull",
                "/media\ttrue\t" + big + "\t{}",
                "/old\tfalse\t{}\t{\"3000/tcp\":[{\"HostIp\":\"\",\"HostPort\":\"3000\"}]}",
                "/rand\tfalse\t{}\t{\"4000/tcp\":[{\"HostIp\":\"\",\"HostPort\":\"\"}]}",
                "");
        FirewallAudit.Result r = FirewallAudit.parse("", inspect, Set.of(22));
        assertEquals(List.of("22/tcp", "3000/tcp", "8080/tcp", "10000-10002/udp", "20000-30000/tcp"),
                r.ports().stream().map(FirewallAudit.Port::key).toList());
        Map<String, FirewallAudit.Port> p = byKey(r);
        assertEquals(List.of("kontejner web"), p.get("8080/tcp").sources());
        assertFalse(p.get("8080/tcp").stopped());
        assertTrue(p.get("3000/tcp").stopped(), "port zaustavljenog kontejnera je označen");
        assertTrue(p.get("3000/tcp").sources().get(0).contains("zaustavljen"));
        assertEquals(20000, p.get("20000-30000/tcp").port());
        assertEquals(30000, p.get("20000-30000/tcp").portEnd());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("rand") && w.contains("4000/tcp")), r.warnings()
                .toString());
    }

    @Test
    void portKeyParsing() {
        assertEquals("443/tcp", new FirewallAudit.Port(443, 443, "tcp", List.of(), false, false).key());
        assertEquals("1-5/udp", new FirewallAudit.Port(1, 5, "udp", List.of(), false, false).key());
    }
}
