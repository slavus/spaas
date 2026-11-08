package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EnvFileTest {

    @Test
    void roundTripsTrickyValues() {
        for (String v : List.of("a=b", "x # y", "  razmak ", "", "\"dvostruki\"")) {
            EnvFile f = new EnvFile(List.of()).with("K", v);
            EnvFile back = EnvFile.parse(f.serialize());
            assertEquals(v, back.entries().get(0).value(), "vrijednost: [" + v + "]");
        }
    }

    @Test
    void serializesRawAndQuoted() {
        EnvFile f = new EnvFile(List.of()).with("A", "http://x.y/z:1").with("B", "a b").with("C", "");
        assertEquals("A=http://x.y/z:1\nB='a b'\nC=\n", new String(f.serialize(), StandardCharsets.UTF_8));
    }

    @Test
    void parsesSkippingCommentsAndBlanks() {
        EnvFile f = EnvFile.parse("# komentar\n\nA=1\nB='x # y'\nC=a=b\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(3, f.entries().size());
        assertEquals("1", f.entries().get(0).value());
        assertEquals("x # y", f.entries().get(1).value());
        assertEquals("a=b", f.entries().get(2).value());
    }

    @Test
    void rejectsSingleQuote() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new EnvFile(List.of()).with("K", "it's"));
        assertEquals("vrijednost ne smije sadržavati jednostruki navodnik", e.getMessage());
    }

    @Test
    void secretDetection() {
        assertTrue(EnvFile.isSecretKey("DB_PASSWORD"));
        assertTrue(EnvFile.isSecretKey("api_token"));
        assertTrue(EnvFile.isSecretKey("N8N_ENCRYPTION_KEY"));
        assertTrue(EnvFile.isSecretKey("SECRET"));
        assertTrue(EnvFile.isSecretKey("KEYCLOAK_HOSTNAME"));
        assertFalse(EnvFile.isSecretKey("TZ"));
        assertFalse(EnvFile.isSecretKey("WEBHOOK_URL"));
    }

    @Test
    void withReplacesInPlaceAndWithoutRemoves() {
        EnvFile f = new EnvFile(List.of()).with("A", "1").with("B", "2").with("A", "3");
        assertEquals(List.of("A", "B"), f.entries().stream().map(EnvEntry::key).toList());
        assertEquals("3", f.entries().get(0).value());
        assertTrue(f.entries().get(0).secret() == EnvFile.isSecretKey("A"));
        assertEquals(List.of("B"), f.without("A").entries().stream().map(EnvEntry::key).toList());
        assertEquals(2, f.entries().size());
    }

    @Test
    void changedKeysListsOnlyKeys() {
        EnvFile a = new EnvFile(List.of()).with("A", "1").with("B", "2").with("C", "3");
        EnvFile b = new EnvFile(List.of()).with("A", "1").with("B", "x").with("D", "4");
        assertEquals(Set.of("B", "C", "D"), a.changedKeys(b));
    }
}
