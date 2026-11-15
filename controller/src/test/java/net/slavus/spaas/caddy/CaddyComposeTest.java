package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class CaddyComposeTest {

    @Test
    void layer4CapableImagesByTagNotEquality() {
        for (String yes : List.of(net.slavus.spaas.SpaasImages.caddy(), "spaas/caddy:0.5.0", "spaas/caddy:0.5.3",
                "spaas/caddy:0.6.0", "spaas/caddy:1.0", "ghcr.io/x/spaas/caddy:0.7.1", "spaas/caddy:v0.5.0")) {
            assertTrue(CaddyCompose.imageHasL4(yes), yes);
        }
        for (String no : List.of("spaas/caddy", "spaas/caddy:0.4.9", "spaas/caddy:latest",
                "spaas/caddy@sha256:abcd", "caddy:2.8")) {
            assertFalse(CaddyCompose.imageHasL4(no), no);
        }
        assertFalse(CaddyCompose.imageHasL4(null));
        assertTrue(CaddyCompose.hasL4("services:\n  caddy:\n    image: spaas/caddy:0.6.0 # novi\n"));
        assertFalse(CaddyCompose.hasL4("services:\n  caddy:\n    image: spaas/caddy\n"));
    }

    /** Registry ime ({@code <prefiks>/spaas-caddy:<tag>}) i lokalno {@code spaas/caddy} su isti spaas Caddy. */
    @Test
    void registryNameRecognised() {
        String reg = net.slavus.spaas.SpaasImages.caddy();
        assertEquals("ghcr.io/slavus/spaas-caddy:" + net.slavus.spaas.SpaasImages.CADDY_TAG, reg);
        for (String yes : List.of(reg, "ghcr.io/slavus/spaas-caddy:0.5.0", "registry.local:5000/team/spaas-caddy:1.2")) {
            assertTrue(CaddyCompose.imageHasL4(yes), yes);
        }
        for (String no : List.of("ghcr.io/slavus/spaas-caddy", "ghcr.io/slavus/spaas-caddy:0.4.0",
                "ghcr.io/slavus/not-spaas-caddy:1.0", "spaas-caddyx:1.0")) {
            assertFalse(CaddyCompose.imageHasL4(no), no);
        }
        String compose = "services:\n  caddy:\n    image: \"" + reg + "\" # iz registryja\n";
        assertEquals(reg, CaddyCompose.image(compose));
        assertTrue(CaddyCompose.currentImage(compose));
        // isti tag pod lokalnim imenom je samo preimenovanje (isti sha konteksta): nije potrebna nadogradnja
        assertTrue(CaddyCompose.currentImage("services:\n  caddy:\n    image: spaas/caddy:"
                + net.slavus.spaas.SpaasImages.CADDY_TAG + "\n"));
        assertFalse(CaddyCompose.currentImage("services:\n  caddy:\n    image: spaas/caddy:0.5.0\n"));
        // predložak deploy/gateway/caddy: prefiks iz varijable, bez nje zadani (kao docker compose)
        String tpl = "services:\n  caddy:\n    image: ${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}/spaas-caddy:"
                + net.slavus.spaas.SpaasImages.CADDY_TAG + "\n";
        assertEquals(reg, CaddyCompose.image(tpl));
        assertTrue(CaddyCompose.currentImage(tpl));
        assertTrue(net.slavus.spaas.caddy.CaddyApplier.isSpaasCaddy(tpl.getBytes(StandardCharsets.UTF_8)));
        assertEquals("services:\n  caddy:\n    image: " + reg + "\n",
                CaddyCompose.withImage("services:\n  caddy:\n    image: spaas/caddy:0.5.0\n", reg));
        assertEquals("services:\n  caddy:\n    image: x/spaas-caddy:9.9.9\n",
                CaddyCompose.withImage("services:\n  caddy:\n    image: " + reg + "\n", "x/spaas-caddy:9.9.9"));
        assertTrue(net.slavus.spaas.caddy.CaddyApplier.isSpaasCaddy(compose.getBytes(StandardCharsets.UTF_8)));
        assertFalse(net.slavus.spaas.caddy.CaddyApplier.isSpaasCaddy(
                "services:\n  caddy:\n    image: ghcr.io/x/not-spaas-caddy:1\n".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void blockReplacedAndEverythingElseByteForByte() throws Exception {
        String deploy = java.nio.file.Files.readString(java.nio.file.Path.of("../deploy/gateway/caddy/compose.yml"));
        String with = CaddyCompose.withL4Ports(deploy, List.of("636:636/tcp", "53:53/udp"));
        assertEquals(List.of("636:636/tcp", "53:53/udp"), CaddyCompose.l4Ports(with));
        // natrag na prazan blok: isti bajtovi kao izvorna datoteka
        assertEquals(deploy, CaddyCompose.withL4Ports(with, List.of()));
        assertEquals(deploy.replace("      # spaas-l4: početak (portovi L4 ruta, generira kontroler)\n"
                + "      # spaas-l4: kraj\n", ""), strip(with));
    }

    private static String strip(String compose) {
        StringBuilder sb = new StringBuilder();
        boolean in = false;
        for (String l : compose.split("\n", -1)) {
            if (l.strip().equals(CaddyCompose.BEGIN)) in = true;
            else if (l.strip().equals(CaddyCompose.END)) in = false;
            else if (!in) sb.append(l).append('\n');
        }
        return sb.substring(0, sb.length() - 1);
    }

    @Test
    void takeoverComposeWithExtraPortsMountsAndNetworks() {
        // oblik iz CaddyTakeover.caddyCompose: dodatni port, mount i mreža starog Caddyja, blok bez L4 portova
        String text = "name: spaas-caddy\n\nservices:\n  caddy:\n    image: spaas/caddy:0.5.0\n"
                + "    restart: unless-stopped\n    ports:\n      - \"80:80\"\n      - \"443:443\"\n"
                + "      - \"443:443/udp\"\n      - \"8080:8080\"\n      " + CaddyCompose.BEGIN + "\n      "
                + CaddyCompose.END + "\n    env_file: .env\n    volumes:\n      - ./conf:/etc/caddy\n"
                + "      - \"caddy_config:/srv/old:ro\"\n    networks:\n      - edge\n      - \"old_net\"\n\n"
                + "networks:\n  edge:\n    external: true\n  \"old_net\":\n    external: true\n";
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), CaddyCompose.withL4Ports(
                CaddyCompose.withL4Ports(text, List.of("1:1/tcp")), List.of()).getBytes(StandardCharsets.UTF_8));
        String with = CaddyCompose.withL4Ports(text, List.of("2222:2222/tcp"));
        assertEquals(List.of("2222:2222/tcp"), CaddyCompose.l4Ports(with));
        assertTrue(with.contains("      - \"8080:8080\"\n"), with);
        assertTrue(with.contains("\"old_net\""), with);
        assertTrue(with.contains("caddy_config:/srv/old:ro"), with);
        // ostali portovi (bez L4 bloka): portovi starog Caddyja
        assertTrue(CaddyCompose.ports(with).containsAll(List.of("80:80", "443:443", "443:443/udp", "8080:8080",
                "2222:2222/tcp")), CaddyCompose.ports(with).toString());
    }

    @Test
    void composeWithoutBlockGetsItAtEndOfPortsList() {
        String old = "services:\n  caddy:\n    image: spaas/caddy  # stari\n    ports:\n      - \"80:80\"\n"
                + "      # https\n      - \"443:443\"\n    volumes:\n      - ./conf:/etc/caddy\n";
        String with = CaddyCompose.withL4Ports(old, List.of("636:636/tcp"));
        assertEquals("services:\n  caddy:\n    image: spaas/caddy  # stari\n    ports:\n      - \"80:80\"\n"
                + "      # https\n      - \"443:443\"\n      " + CaddyCompose.BEGIN + "\n      - \"636:636/tcp\"\n      "
                + CaddyCompose.END + "\n    volumes:\n      - ./conf:/etc/caddy\n", with);
    }

    @Test
    void sameIndentListItemsKeepTheirIndent() {
        String compact = "services:\n  caddy:\n    image: spaas/caddy:0.5.0\n    ports:\n    - \"80:80\"\n"
                + "    - 443:443\n    networks:\n    - edge\n";
        String with = CaddyCompose.withL4Ports(compact, List.of("636:636/tcp"));
        assertTrue(with.contains("    - 443:443\n    " + CaddyCompose.BEGIN + "\n    - \"636:636/tcp\"\n    "
                + CaddyCompose.END + "\n    networks:\n"), with);
        assertEquals(List.of("80:80", "443:443", "636:636/tcp"), CaddyCompose.ports(with));
    }

    @Test
    void longSyntaxPortsAreReadAndBlockGoesAfterThem() {
        String longSyntax = "services:\n  caddy:\n    image: spaas/caddy:0.5.0\n    ports:\n      - target: 80\n"
                + "        published: \"80\"\n      - target: 53\n        published: 5353\n        protocol: udp\n"
                + "    restart: unless-stopped\n";
        assertEquals(List.of("80:80", "5353:53/udp"), CaddyCompose.ports(longSyntax));
        String with = CaddyCompose.withL4Ports(longSyntax, List.of("636:636/tcp"));
        assertTrue(with.contains("        protocol: udp\n      " + CaddyCompose.BEGIN + "\n"), with);
        assertTrue(with.endsWith("    restart: unless-stopped\n"), with);
    }

    @Test
    void flowStylePortsAreRefused() {
        String flow = "services:\n  caddy:\n    image: spaas/caddy:0.5.0\n    ports: [\"80:80\", \"443:443\"]\n";
        assertThrows(IllegalArgumentException.class, () -> CaddyCompose.withL4Ports(flow, List.of("636:636/tcp")));
        assertThrows(IllegalArgumentException.class, () -> CaddyCompose.withL4Ports(
                "services:\n  caddy:\n    image: spaas/caddy:0.5.0\n    ports:\n      - \"80:80\"\n",
                List.of("636:636/tcp\n- 22:22")));
    }
    /** Swarm: Caddy na edgeu je i na overlayu; uklanjanje vraća iste bajtove. */
    @Test
    void overlayNetworkAddedAndRemovedByteForByte() throws Exception {
        String deploy = java.nio.file.Files.readString(java.nio.file.Path.of("../deploy/gateway/caddy/compose.yml"));
        String on = CaddyCompose.withNetwork(deploy, "spaas-overlay", true);
        assertTrue(on.contains("    networks:\n      - spaas-network\n      - \"spaas-overlay\"\n"), on);
        assertTrue(on.endsWith("  spaas-network:\n    external: true\n  \"spaas-overlay\":\n    external: true\n"), on);
        assertEquals(on, CaddyCompose.withNetwork(on, "spaas-overlay", true));
        assertEquals(deploy, CaddyCompose.withNetwork(on, "spaas-overlay", false));
        assertEquals(deploy, CaddyCompose.withNetwork(deploy, "spaas-overlay", false));
        // compose iz preuzimanja (dodatne mreže starog Caddyja ostaju)
        String takeover = "name: caddy\n\nservices:\n  caddy:\n    image: spaas/caddy:0.6.0\n    ports:\n"
                + "      - \"80:80\"\n    networks:\n      - edge\n      - \"web\"\n\nnetworks:\n  edge:\n"
                + "    external: true\n  \"web\":\n    external: true\n";
        String t = CaddyCompose.withNetwork(takeover, "spaas-overlay", true);
        assertTrue(t.contains("      - edge\n      - \"web\"\n      - \"spaas-overlay\"\n"), t);
        assertEquals(takeover, CaddyCompose.withNetwork(t, "spaas-overlay", false));

        var c = new net.slavus.spaas.repo.ClusterConfig("c", "x.hr", "a@x.hr", null, null,
                net.slavus.spaas.repo.ClusterConfig.Network.WIREGUARD, "edge", null, false, null, null, 0);
        assertFalse(CaddyCompose.onOverlay(c));
        assertTrue(CaddyCompose.onOverlay(new net.slavus.spaas.repo.ClusterConfig("c", "x.hr", "a@x.hr", null, null,
                net.slavus.spaas.repo.ClusterConfig.Network.SWARM, "edge", null, false, null, null, 0)));
    }
}
