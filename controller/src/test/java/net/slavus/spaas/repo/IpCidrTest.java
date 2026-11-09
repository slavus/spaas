package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class IpCidrTest {

    @Test
    void validAddressesAndPrefixes() {
        for (String s : List.of("0.0.0.0", "192.0.2.10", "255.255.255.255", "10.0.0.0/8", "0.0.0.0/0",
                "192.0.2.1/32", "::", "::1", "2001:db8::", "2001:db8::/32", "fe80::1/128", "1:2:3:4:5:6:7:8",
                "1:2:3:4:5:6:7::", "::2:3:4:5:6:7:8", "::ffff:192.0.2.1", "64:ff9b::192.0.2.1/96", "ABCD:ef01::")) {
            assertTrue(IpCidr.isValid(s), s);
        }
    }

    @Test
    void invalidRejected() {
        for (String s : List.of("", "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.2.3.4", "1.2.3.4/33", "1.2.3.4/",
                "1.2.3.4/-1", "1.2.3.4/08", ":::", "1::2::3", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8::",
                "12345::", "g::1", "::1/129", "fe80::1%eth0", "example.com", "1.2.3.4 ", " 1.2.3.4",
                "::ffff:192.0.2.1.5", "1.2.3.4::", ":1::", "1::2:")) {
            assertFalse(IpCidr.isValid(s), s);
        }
        assertFalse(IpCidr.isValid(null));
    }
}
