package net.slavus.spaas.dns;

import static org.junit.jupiter.api.Assertions.*;

import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DnsCheckTest {

    private static DnsCheck check(Map<String, List<String>> zone) {
        return new DnsCheck(host -> {
            List<String> a = zone.get(host);
            if (a == null) throw new UnknownHostException(host);
            return a;
        }, Duration.ofSeconds(1));
    }

    @Test
    void domainPointingToEdgeIsOk() {
        DnsCheck.Result r = check(Map.of("app.drugi.hr", List.of("203.0.113.5")))
                .check("app.drugi.hr", "203.0.113.5");

        assertTrue(r.pointsToEdge());
        assertEquals(List.of("203.0.113.5"), r.addresses());
        assertEquals(List.of("203.0.113.5"), r.edgeAddresses());
        assertNull(r.error());
    }

    @Test
    void edgeGivenByNameIsResolvedAndEveryAddressMustBeEdge() {
        DnsCheck dns = check(Map.of(
                "edge.drugi.hr", List.of("203.0.113.5", "2001:db8::5"),
                "app.drugi.hr", List.of("203.0.113.5", "2001:db8::99")));

        DnsCheck.Result r = dns.check("app.drugi.hr", "edge.drugi.hr");

        assertFalse(r.pointsToEdge(), "AAAA pokazuje drugamo: ACME preko IPv6 ne bi došao do edgea");
        assertEquals(List.of("203.0.113.5", "2001:db8::5"), r.edgeAddresses());
    }

    @Test
    void unknownDomainIsNotOkWithReason() {
        DnsCheck.Result r = check(Map.of()).check("nema.drugi.hr", "203.0.113.5");

        assertFalse(r.pointsToEdge());
        assertEquals(List.of(), r.addresses());
        assertNotNull(r.error());
    }

    @Test
    void slowResolverTimesOut() {
        DnsCheck dns = new DnsCheck(host -> {
            Thread.sleep(5_000);
            return List.of("203.0.113.5");
        }, Duration.ofMillis(100));

        long start = System.nanoTime();
        DnsCheck.Result r = dns.check("spor.drugi.hr", "203.0.113.5");

        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2_000);
        assertFalse(r.pointsToEdge());
        assertTrue(r.error().contains("nije odgovorio"), r.error());
    }
}
