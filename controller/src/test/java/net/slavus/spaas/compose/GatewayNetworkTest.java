package net.slavus.spaas.compose;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class GatewayNetworkTest {

    static final String NEW = """
            services:
              # komentar ostaje
              app:
                image: x:1
                networks:
                  - internal
                  - spaas-network # izloženi
              spaas-network:
                image: y:1
                networks: [internal, spaas-network]
              db:
                networks:
                  internal:
                  spaas-network:
                    aliases: [db]
            networks:
              internal: {}
              spaas-network:
                external: true
            """;

    static String rename(String compose, String gw) {
        return new String(GatewayNetwork.rename(compose.getBytes(StandardCharsets.UTF_8), gw),
                StandardCharsets.UTF_8);
    }

    @Test
    void legacyClusterGetsEdgeOnlyInNetworkBlocks() {
        String out = rename(NEW, "edge");
        assertEquals(NEW.replace("  - spaas-network # izloženi", "  - edge # izloženi")
                .replace("[internal, spaas-network]", "[internal, edge]")
                .replace("      spaas-network:\n        aliases", "      edge:\n        aliases")
                .replace("  spaas-network:\n    external", "  edge:\n    external"), out);
        // ključ servisa istog imena se ne dira
        assertEquals(true, out.contains("\n  spaas-network:\n    image: y:1"));
    }

    @Test
    void quotedEntriesAndExternalNameAreRenamed() {
        String old = """
                services:
                  app:
                    networks:
                      - "edge"
                  web:
                    networks: ["internal", 'edge']
                networks:
                  gw:
                    name: "edge"
                    external: true
                """;
        assertEquals("""
                services:
                  app:
                    networks:
                      - "spaas-network"
                  web:
                    networks: ["internal", 'spaas-network']
                networks:
                  gw:
                    name: "spaas-network"
                    external: true
                """, rename(old, "spaas-network"));
    }

    @Test
    void oldTemplateMovesToNewNetworkAndSameNameIsUnchanged() {
        String old = rename(NEW, "edge");
        assertEquals(rename(NEW, "edge"), rename(old, "edge"));
        // stari predložak (mreža edge) na novom klasteru dobiva spaas-network; servis 'spaas-network' ostaje isti
        assertEquals(NEW, rename(old, "spaas-network"));
        byte[] same = NEW.getBytes(StandardCharsets.UTF_8);
        assertSame(same, GatewayNetwork.rename(same, "spaas-network"));
    }
}
