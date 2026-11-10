package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ManualCaddyfileTest {

    static final String MANUAL = """
            (common) {
            	reverse_proxy shared-1:80
            }

            a.example.com, demo.example.com {
            	reverse_proxy demo-web:80
            }

            https://demo.example.com:443 {
            	respond "dupli"
            }

            other.example.com {
            	reverse_proxy /api/* http://myapp-api:8080 other:80 {
            		to myapp-web:80
            		lb_policy first
            	}
            	reverse_proxy @x {env.UP}
            }
            """;

    @Test
    void manualPartIsTextAfterMarkerOrWholeFile() {
        byte[] withMarker = ("# spaas\n# --- ručno ---\n" + MANUAL).getBytes(StandardCharsets.UTF_8);
        assertEquals(MANUAL, ManualCaddyfile.manualPart(withMarker));
        assertEquals(MANUAL, ManualCaddyfile.manualPart(MANUAL.getBytes(StandardCharsets.UTF_8)));
        assertEquals("", ManualCaddyfile.manualPart(null));
    }

    @Test
    void removeSiteDropsWholeBlockOrOnlyTheAddress() {
        String out = ManualCaddyfile.removeSite(MANUAL, "demo.example.com");

        assertEquals("""
                (common) {
                	reverse_proxy shared-1:80
                }

                a.example.com {
                	reverse_proxy demo-web:80
                }

                other.example.com {
                	reverse_proxy /api/* http://myapp-api:8080 other:80 {
                		to myapp-web:80
                		lb_policy first
                	}
                	reverse_proxy @x {env.UP}
                }
                """, out);
        assertEquals(MANUAL, ManualCaddyfile.removeSite(MANUAL, "nema.example.com"));
    }

    @Test
    void unparsableManualPartIsNotSilentlyLeftAsIs() {
        String broken = "app.example.com {\n\treverse_proxy old-web-1:80\n";
        IllegalArgumentException remove = assertThrows(IllegalArgumentException.class,
                () -> ManualCaddyfile.removeSite(broken, "app.example.com"));
        assertTrue(remove.getMessage().contains("ne može raščlaniti"), remove.getMessage());
        assertThrows(IllegalArgumentException.class, () -> ManualCaddyfile.upstreams(broken));
        assertThrows(IllegalArgumentException.class,
                () -> ManualCaddyfile.rewriteUpstreams(broken, Map.of("old-web-1", "app-web-1")));
    }

    @Test
    void upstreamsWithSites() {
        List<ManualCaddyfile.Upstream> ups = ManualCaddyfile.upstreams(MANUAL);

        assertEquals(List.of("shared-1", "demo-web", "myapp-api", "other", "myapp-web"),
                ups.stream().map(ManualCaddyfile.Upstream::host).toList());
        assertEquals("a.example.com, demo.example.com", ups.get(1).site());
        assertEquals("other.example.com", ups.get(4).site());
    }

    @Test
    void rewriteUpstreamsKeepsSchemePortAndFormatting() {
        String out = ManualCaddyfile.rewriteUpstreams(MANUAL, Map.of("myapp-api", "app-api-1", "myapp-web",
                "app-web-1"));

        assertEquals(MANUAL.replace("http://myapp-api:8080", "http://app-api-1:8080")
                .replace("to myapp-web:80", "to app-web-1:80"), out);
    }
}
