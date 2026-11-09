package net.slavus.spaas.compose;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ComposeEditTest {

    private static ComposeEdit edit(String text) {
        return ComposeEdit.of(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(ComposeEdit e) {
        assertTrue(e.matchesModel(), "tekst i model se razlikuju");
        return new String(e.bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void blockLimitsKeepCommentsAndQuoting() {
        String in = """
                services:
                  app:
                    image: x  # slika
                    deploy:
                      # resursi
                      resources:
                        limits:
                          'cpus': '2'   # dvije
                          memory: 1g
                        reservations: {memory: 64M}
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.setLimits("app", "0.5", "640M"));

        assertEquals(in.replace("'cpus': '2'   # dvije", "'cpus': \"0.5\"   # dvije").replace("memory: 1g", "memory: 640M"),
                text(e));
    }

    @Test
    void missingLimitKeyIsAddedToBlock() {
        String in = """
                services:
                  app:
                    deploy:
                      resources:
                        limits:
                          cpus: "1"
                    restart: unless-stopped
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.setLimits("app", "1", "128M"));

        assertEquals(in.replace("cpus: \"1\"\n", "cpus: \"1\"\n          memory: 128M\n"), text(e));
    }

    @Test
    void networksAsBlockListAndMap() {
        String in = """
                services:
                  a:
                    networks:
                      - internal
                      - edge  # za Caddy
                  b:
                    networks:
                      internal:
                        aliases: [baza]
                    image: y
                networks:
                  internal: {}
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.removeNetwork("a", "edge"));
        assertTrue(e.addNetwork("b", "edge"));
        assertTrue(e.ensureExternalNetwork("edge"));

        assertEquals("""
                services:
                  a:
                    networks:
                      - internal
                  b:
                    networks:
                      internal:
                        aliases: [baza]
                      edge: {}
                    image: y
                networks:
                  internal: {}
                  edge:
                    external: true
                """, text(e));
    }

    @Test
    void existingExternalNetworkIsKept() {
        String in = "services:\n  a:\n    networks: [internal]\nnetworks:\n  edge:\n    external: true\n";
        ComposeEdit e = edit(in);

        assertTrue(e.ensureExternalNetwork("edge"));

        assertEquals(in, text(e));
    }

    @Test
    void unusualLayoutIsRefused() {
        ComposeEdit e = edit("services:\n  a:\n    deploy: {resources: {limits: {cpus: \"1\", memory: 64M}}}\n");

        assertFalse(e.setLimits("a", "2", "128M"));
        assertFalse(e.setLimits("nema", "2", "128M"));
        assertFalse(e.addNetwork("a", "edge"));
    }
}
