package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClusterConfigTest {

    private static final String BASE = """
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            edgeNode: edge
            """;

    private static ClusterConfig read(String yaml) {
        return RepoYaml.read(yaml.getBytes(StandardCharsets.UTF_8), ClusterConfig.class);
    }

    @Test
    void adminIpsReadAndOldClusterYmlStillReadable() {
        assertEquals(List.of(), read(BASE).adminIps());
        assertEquals(List.of("192.0.2.10", "2001:db8::/32"),
                read(BASE + "adminIps: [192.0.2.10, \"2001:db8::/32\"]\n").adminIps());
    }

    @Test
    void invalidAdminIpRejected() {
        var e = assertThrows(RuntimeException.class, () -> read(BASE + "adminIps: [example.com]\n"));
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        assertTrue(t.getMessage().contains("adminIps"), t.getMessage());
    }

    @Test
    void unknownDefaultLanguageFallsBackToHr() {
        assertEquals("hr", read(BASE).defaultLanguage());
        assertEquals("ar", read(BASE + "defaultLanguage: ar\n").defaultLanguage());
        // ručno upisana nepoznata vrijednost ne ruši učitavanje klastera
        assertEquals("hr", read(BASE + "defaultLanguage: klingon\n").defaultLanguage());
        assertEquals("hr", read(BASE + "defaultLanguage: EN\n").defaultLanguage());
    }

    @Test
    void emptyAdminIpsNotWritten() {
        String yaml = new String(RepoYaml.write(read(BASE)), StandardCharsets.UTF_8);
        assertTrue(!yaml.contains("adminIps"), yaml);
    }
}
