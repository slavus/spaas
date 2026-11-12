package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class TotpTest {

    /** RFC 6238, dodatak B: SHA1 tajna je ASCII "12345678901234567890". */
    private static final String RFC_SECRET =
            Totp.base32("12345678901234567890".getBytes(StandardCharsets.US_ASCII));

    @Test
    void rfc6238Vectors() {
        assertEquals("287082", Totp.code(RFC_SECRET, 59 / 30));
        assertEquals("081804", Totp.code(RFC_SECRET, 1111111109L / 30));
        assertEquals("005924", Totp.code(RFC_SECRET, 1234567890L / 30));
        assertEquals(OptionalLong.of(1234567890L / 30),
                Totp.verify(RFC_SECRET, "005924", Instant.ofEpochSecond(1234567890L), 0));
    }

    @Test
    void replayRejected() {
        Instant now = Instant.ofEpochSecond(1111111109L);
        OptionalLong first = Totp.verify(RFC_SECRET, "081804", now, 0);
        assertTrue(first.isPresent());
        assertTrue(Totp.verify(RFC_SECRET, "081804", now, first.getAsLong()).isEmpty());
        // ni stariji korak unutar prozora se više ne prihvaća
        String previous = Totp.code(RFC_SECRET, first.getAsLong() - 1);
        assertTrue(Totp.verify(RFC_SECRET, previous, now, first.getAsLong()).isEmpty());
    }

    @Test
    void windowPlusMinusOneStep() {
        long step = 1234567890L / 30;
        Instant now = Instant.ofEpochSecond(step * 30 + 10);
        assertEquals(OptionalLong.of(step - 1), Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, step - 1), now, 0));
        assertEquals(OptionalLong.of(step + 1), Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, step + 1), now, 0));
        assertTrue(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, step - 2), now, 0).isEmpty());
        assertTrue(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, step + 2), now, 0).isEmpty());
    }

    @Test
    void malformedCodesRejected() {
        Instant now = Instant.ofEpochSecond(1234567890L);
        for (String bad : new String[] {null, "", "05924", "0059240", "00592a", " 005924", "٠٠٥٩٢٤"}) {
            assertTrue(Totp.verify(RFC_SECRET, bad, now, 0).isEmpty(), String.valueOf(bad));
        }
        assertTrue(Totp.verify("nije-base32!", "005924", now, 0).isEmpty());
    }

    @Test
    void newSecretIs20BytesBase32WithoutPadding() {
        String s = Totp.newSecret();
        assertEquals(32, s.length());
        assertTrue(s.matches("[A-Z2-7]+"), s);
        assertEquals(20, Totp.base32Decode(s).length);
        assertNotEquals(s, Totp.newSecret());
    }

    @Test
    void uriFormat() {
        String uri = Totp.uri("spaas test", "ana", "ABC");
        assertEquals("otpauth://totp/spaas%20test:ana?secret=ABC&issuer=spaas%20test&algorithm=SHA1&digits=6"
                + "&period=30", uri);
    }
}
