package net.slavus.spaas;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class SpaasImagesTest {

    /**
     * Nodeovi grade {@code spaas/node} samo kad tag ne postoji ({@code BackupInstaller}), pa izmjena u
     * {@code images/node} bez novog taga nikad ne stigne na node koji već ima stari image. Kad ovaj test pukne:
     * povećaj {@link SpaasImages#NODE} (i tag u {@code deploy/node}) i upiši novi hash u
     * {@link SpaasImages#NODE_CONTEXT_SHA256}.
     */
    @Test
    void nodeImageContextChangeRequiresNewTag() throws Exception {
        assertEquals(SpaasImages.NODE_CONTEXT_SHA256, contextHash(Path.of("..", "images", "node")),
                "images/node je promijenjen: povećaj SpaasImages.NODE i ažuriraj SpaasImages.NODE_CONTEXT_SHA256");
    }

    @Test
    void deployComposeDefaultsToCurrentTag() throws IOException {
        String compose = Files.readString(Path.of("..", "deploy", "node", "compose.yml"));
        assertEquals(true, compose.contains("${SPAAS_NODE_IMAGE:-" + SpaasImages.NODE + "}"), compose);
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
