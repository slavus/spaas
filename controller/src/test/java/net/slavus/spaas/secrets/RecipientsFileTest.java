package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import org.junit.jupiter.api.Test;

class RecipientsFileTest {

    private static final String A = "age1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "age1bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String C = "age1cccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void recipientsLegacyFormat() {
        // kako ga piše `spaas init`: komentar iznad nije oznaka
        String legacy = "# age primatelji za tajne klastera\n" + A + "\n\n" + B + "\n" + C + "\n";
        assertEquals(List.of(
                new Entry("cluster", A, Kind.CLUSTER),
                new Entry("recovery 1", B, Kind.RECOVERY),
                new Entry("recovery 2", C, Kind.RECOVERY)), RecipientsFile.parse(bytes(legacy)));
    }

    @Test
    void recipientsLabeledFormat() {
        String labeled = "# cluster\n" + A + "\n# recovery: hrvoje (YubiKey)\n" + B + "\n# recovery:\n" + C + "\n";
        assertEquals(List.of(
                new Entry("cluster", A, Kind.CLUSTER),
                new Entry("hrvoje (YubiKey)", B, Kind.RECOVERY),
                new Entry("recovery 2", C, Kind.RECOVERY)), RecipientsFile.parse(bytes(labeled)));
    }

    @Test
    void recipientsRoundTrip() {
        List<Entry> entries = List.of(
                new Entry("cluster", A, Kind.CLUSTER),
                new Entry("hrvoje", B, Kind.RECOVERY),
                new Entry("papir u sefu", C, Kind.RECOVERY));
        byte[] written = RecipientsFile.write(entries);
        assertEquals("# cluster\n" + A + "\n# recovery: hrvoje\n" + B + "\n# recovery: papir u sefu\n" + C + "\n",
                new String(written, StandardCharsets.UTF_8));
        assertEquals(entries, RecipientsFile.parse(written));
        // Recipients.read (svi pozivatelji šifriranja) i dalje vidi samo primatelje
        assertEquals(List.of(A, B, C), RecipientsFile.recipients(written));
    }

    @Test
    void writeRejectsLabelThatBreaksFormat() {
        assertThrows(IllegalArgumentException.class,
                () -> RecipientsFile.write(List.of(new Entry("cluster", A, Kind.CLUSTER),
                        new Entry("a\n" + C, B, Kind.RECOVERY))));
        assertThrows(IllegalArgumentException.class,
                () -> RecipientsFile.write(List.of(new Entry("cluster", A + " x", Kind.CLUSTER))));
    }

    @Test
    void secondClusterEntryRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> RecipientsFile.parse(bytes("# cluster\n" + A + "\n# cluster\n" + B + "\n")));
        assertThrows(IllegalArgumentException.class, () -> RecipientsFile.write(List.of(
                new Entry("cluster", A, Kind.CLUSTER), new Entry("cluster", B, Kind.CLUSTER))));
        assertThrows(IllegalArgumentException.class,
                () -> RecipientsFile.write(List.of(new Entry("x", B, Kind.RECOVERY))));
        // stari format: prvi bez oznake je klaster, ostali recovery
        assertEquals(Kind.RECOVERY, RecipientsFile.parse(bytes(A + "\n" + B + "\n")).get(1).kind());
    }

    @Test
    void fingerprintIgnoresOrderAndLabels() {
        assertEquals(RecipientsFile.fingerprint(List.of(A, B)), RecipientsFile.fingerprint(List.of(B, A)));
        org.junit.jupiter.api.Assertions.assertNotEquals(RecipientsFile.fingerprint(List.of(A, B)),
                RecipientsFile.fingerprint(List.of(A, C)));
        org.junit.jupiter.api.Assertions.assertTrue(RecipientsFile.fingerprint(List.of(A)).startsWith("sha256:"));
    }
}
