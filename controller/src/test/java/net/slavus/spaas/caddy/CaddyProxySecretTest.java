package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

/** Tajna proxyja za Caddy na edgeu: izvan conf/ (drift), 0600, upis samo kad se razlikuje. */
class CaddyProxySecretTest {

    private static final String ROOT = "/srv/spaas/caddy";
    private static final String FILE = ROOT + "/_data/data/spaas-proxy.secret";

    @Test
    void writtenOutsideConfWith0600OnlyWhenChanged() {
        byte[] secret = "a".repeat(64).getBytes(StandardCharsets.US_ASCII);
        var ex = new RecordingExecutor();
        assertNull(CaddyApplier.writeProxySecret(ex, ROOT, new StringBuilder(), Optional.of(secret)));
        var w = ex.writes().stream().filter(e -> e.path().equals(FILE)).toList();
        assertEquals(1, w.size());
        assertEquals("0600", w.getFirst().mode());
        assertArrayEquals(secret, w.getFirst().content());
        assertTrue(ex.commands().stream().anyMatch(c -> c.contains("mkdir -p") && c.contains("_data/data")));
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(new String(secret, StandardCharsets.US_ASCII))),
                "tajna nije u naredbi");

        var again = new RecordingExecutor().seed(FILE, secret);
        assertNull(CaddyApplier.writeProxySecret(again, ROOT, new StringBuilder(), Optional.of(secret)));
        assertTrue(again.writes().isEmpty(), "ista tajna se ne zapisuje ponovno");

        var none = new RecordingExecutor();
        assertNull(CaddyApplier.writeProxySecret(none, ROOT, new StringBuilder(), Optional.empty()));
        assertTrue(none.events().isEmpty());
    }
}
