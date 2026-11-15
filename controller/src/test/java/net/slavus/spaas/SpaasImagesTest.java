package net.slavus.spaas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class SpaasImagesTest {

    /**
     * Nodeovi grade {@code spaas/node} samo kad tag ne postoji ({@code BackupInstaller}), pa izmjena u
     * {@code images/node} bez novog taga nikad ne stigne na node koji već ima stari image. Kad ovaj test pukne:
     * povećaj {@link SpaasImages#NODE_TAG} (i tag u {@code deploy/node}) i upiši novi hash u
     * {@link SpaasImages#NODE_CONTEXT_SHA256}.
     */
    @Test
    void nodeImageContextChangeRequiresNewTag() throws Exception {
        assertEquals(SpaasImages.NODE_CONTEXT_SHA256, contextHash(Path.of("..", "images", "node")),
                "images/node je promijenjen: povećaj SpaasImages.NODE_TAG i ažuriraj SpaasImages.NODE_CONTEXT_SHA256");
    }

    @Test
    void deployComposeDefaultsToCurrentTag() throws IOException {
        String compose = Files.readString(Path.of("..", "deploy", "node", "compose.yml"));
        assertEquals(true, compose.contains("${SPAAS_NODE_IMAGE:-" + SpaasImages.node() + "}"), compose);
    }

    /** Prefiks registryja iz {@code spaas.images.prefix} (zadano {@code ghcr.io/slavus}); neispravan se odbija. */
    @Test
    void prefixFromConfig() {
        assertEquals("ghcr.io/slavus/spaas-node:" + SpaasImages.NODE_TAG, SpaasImages.node());
        assertEquals("ghcr.io/slavus/spaas-caddy:" + SpaasImages.CADDY_TAG, SpaasImages.caddy());
        assertEquals("ghcr.io/slavus/spaas-controller", SpaasImages.controllerRepo());
        assertEquals("ghcr.io/slavus", SpaasImages.prefix(config(Map.of())));
        assertEquals("registry.local:5000/team", SpaasImages.prefix(
                config(Map.of("spaas.images.prefix", "registry.local:5000/team/"))));
        for (String bad : List.of("Registry.local/x", "ghcr.io/slavus; rm -rf /", "ghcr.io//x", "-x", "a b")) {
            assertThrows(IllegalStateException.class,
                    () -> SpaasImages.prefix(config(Map.of("spaas.images.prefix", bad))), bad);
        }
    }

    /** Neispravan prefiks ruši start kontrolera (ne tek prvu instalaciju na nodeu). */
    @Test
    void invalidPrefixFailsAtStartup() {
        assertThrows(IllegalStateException.class, () -> SpaasImages.validateAtStartup(
                config(Map.of("spaas.images.prefix", "Bad Prefix"))));
        assertEquals("ghcr.io/slavus", SpaasImages.validateAtStartup(config(Map.of())));
    }

    private static org.eclipse.microprofile.config.Config config(Map<String, String> values) {
        return new io.smallrye.config.SmallRyeConfigBuilder()
                .withSources(new io.smallrye.config.PropertiesConfigSource(values, "test", 500)).build();
    }

    /** Skripte izdanja ({@code dev/release/release-images.sh}, {@code release.yml}) čitaju tagove grepom iz izvora. */
    @Test
    void releaseScriptReadsTagConstants() throws IOException {
        String src = Files.readString(Path.of("src/main/java/net/slavus/spaas/SpaasImages.java"));
        assertEquals(true, src.contains("public static final String NODE_TAG = \"" + SpaasImages.NODE_TAG + "\";"));
        assertEquals(true, src.contains("public static final String CADDY_TAG = \"" + SpaasImages.CADDY_TAG + "\";"));
        String script = Files.readString(Path.of("..", "dev", "release", "release-images.sh"));
        assertEquals(true, script.contains("NODE_TAG") && script.contains("CADDY_TAG"), script);
    }

    /**
     * Native image nosi {@code deploy/} (instalacija i nadogradnja uzimaju compose iz imagea koji instaliraju) i
     * zadani prefiks registryja jednak {@link SpaasImages#DEFAULT_PREFIX} (izdanje forka ga mijenja build argumentom).
     */
    @Test
    void nativeDockerfileShipsDeployAndPrefix() throws IOException {
        String df = Files.readString(Path.of("src", "main", "docker", "Dockerfile.native"));
        assertEquals(true, df.contains("\nCOPY deploy/ /work/deploy/\n"), "deploy/ u imageu");
        assertEquals(true, df.contains("\nARG IMAGES_PREFIX=" + SpaasImages.DEFAULT_PREFIX + "\n"), df);
        assertEquals(true, df.contains("\nENV SPAAS_IMAGES_PREFIX=${IMAGES_PREFIX}\n"), df);
    }

    /** Kontroler na edgeu pokreće image iz {@code .env} (instalacija i nadogradnja ga upisuju); bez njega ne kreće. */
    @Test
    void edgeControllerComposeUsesImageFromEnv() throws IOException {
        String compose = Files.readString(Path.of("..", "deploy", "gateway", "spaas", "compose.yml"));
        assertEquals(true, compose.contains("image: ${SPAAS_CONTROLLER_IMAGE:?"), compose);
    }

    /**
     * Edge gradi {@code spaas/caddy} samo kad taga nema (nadogradnja Caddyja), pa izmjena u {@code images/caddy} bez
     * novog taga ne bi stigla na edge. Kad pukne: povećaj {@link SpaasImages#CADDY_TAG} i upiši novi hash.
     */
    @Test
    void caddyImageContextChangeRequiresNewTag() throws Exception {
        assertEquals(SpaasImages.CADDY_CONTEXT_SHA256, contextHash(Path.of("..", "images", "caddy")),
                "images/caddy je promijenjen: povećaj SpaasImages.CADDY_TAG i ažuriraj SpaasImages.CADDY_CONTEXT_SHA256");
    }

    @Test
    void edgeCaddyComposeUsesCurrentTag() throws IOException {
        String compose = Files.readString(Path.of("..", "deploy", "gateway", "caddy", "compose.yml"));
        assertEquals(true, compose.contains("image: ${SPAAS_IMAGES_PREFIX:-" + SpaasImages.DEFAULT_PREFIX + "}/"
                + SpaasImages.CADDY_REPO + ":" + SpaasImages.CADDY_TAG + "\n"), compose);
        assertEquals(SpaasImages.caddy(), net.slavus.spaas.caddy.CaddyCompose.image(compose));
        assertEquals(List.of(), net.slavus.spaas.caddy.CaddyCompose.l4Ports(compose), "prazan blok L4 portova");
        assertEquals(true, compose.contains(net.slavus.spaas.caddy.CaddyCompose.BEGIN), compose);
    }

    /** sha256 nad {@code <relativna putanja>\0<sadržaj>\0} svih datoteka, sortiranih po putanji. */
    static String contextHash(Path dir) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        List<Path> files;
        try (Stream<Path> s = Files.walk(dir)) {
            files = s.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path f : files) {
            md.update(dir.relativize(f).toString().getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(Files.readAllBytes(f));
            md.update((byte) 0);
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
