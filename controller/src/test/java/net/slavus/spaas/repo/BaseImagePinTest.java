package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Base images of the shipped images are pinned by digest (multi-arch index), so a rebuild of the same context gives the
 * same packages and Trivy findings change only with a deliberate bump. The Go binaries the images carry (restic in the
 * native controller image, supercronic in spaas-node) are built from source with one pinned Go toolchain, so a Go
 * security release is a single bump in both Dockerfiles.
 */
class BaseImagePinTest {

    static final Path REPO = Path.of("..");
    static final List<Path> DOCKERFILES = List.of(
            REPO.resolve("images/node/Dockerfile"),
            REPO.resolve("images/caddy/Dockerfile"),
            Path.of("src/main/docker/Dockerfile.native"),
            Path.of("src/main/docker/Dockerfile.jvm"));
    static final Pattern FROM = Pattern.compile("(?m)^FROM (\\S+)(?: AS (\\S+))?$");
    static final Pattern GO_STAGE =
            Pattern.compile("(?m)^FROM (golang:[0-9.]+-alpine[0-9.]+@sha256:[0-9a-f]{64}) AS \\S+$");

    @Test
    void everyBaseImageIsPinnedByDigest() throws Exception {
        for (Path df : DOCKERFILES) {
            List<String> stages = new ArrayList<>();
            int froms = 0;
            Matcher m = FROM.matcher(Files.readString(df));
            while (m.find()) {
                froms++;
                String image = m.group(1);
                if (!stages.contains(image)) {
                    assertTrue(image.matches("[a-z0-9./_-]+:[0-9A-Za-z._-]+@sha256:[0-9a-f]{64}"),
                            df + ": FROM " + image + " is not pinned by digest");
                }
                if (m.group(2) != null) stages.add(m.group(2));
            }
            assertTrue(froms > 0, df + ": no FROM found");
        }
    }

    @Test
    void mandrelBuilderDigestMatchesApplicationProperties() throws Exception {
        Matcher df = Pattern.compile("(?m)^FROM (quay\\.io/quarkus/ubi9-quarkus-mandrel-builder-image:\\S+) AS build$")
                .matcher(Files.readString(Path.of("src/main/docker/Dockerfile.native")));
        assertTrue(df.find(), "Mandrel build stage in Dockerfile.native");
        Matcher props = Pattern.compile("(?m)^quarkus\\.native\\.builder-image=(\\S+)$")
                .matcher(Files.readString(Path.of("src/main/resources/application.properties")));
        assertTrue(props.find(), "quarkus.native.builder-image");
        assertEquals(df.group(1), props.group(1));
    }

    @Test
    void goBinariesAreBuiltWithOnePinnedToolchain() throws Exception {
        String nativeDf = Files.readString(Path.of("src/main/docker/Dockerfile.native"));
        String nodeDf = Files.readString(REPO.resolve("images/node/Dockerfile"));
        Matcher nativeGo = GO_STAGE.matcher(nativeDf);
        Matcher nodeGo = GO_STAGE.matcher(nodeDf);
        assertTrue(nativeGo.find(), "restic built from source in a pinned golang stage (Dockerfile.native)");
        assertTrue(nodeGo.find(), "supercronic built from source in a pinned golang stage (images/node)");
        assertEquals(nativeGo.group(1), nodeGo.group(1), "same Go toolchain for restic and supercronic");
        assertTrue(nativeDf.contains("GOTOOLCHAIN=local") && nodeDf.contains("GOTOOLCHAIN=local"),
                "no toolchain download: the pinned image's Go builds the binary");
        assertTrue(Pattern.compile("(?m)^COPY --from=\\S+ --chmod=0755 /usr/local/bin/restic /usr/local/bin/restic$")
                .matcher(nativeDf).find(), "restic from the build stage");
        assertTrue(Pattern.compile("(?m)^COPY --from=\\S+ /go/bin/supercronic /usr/local/bin/supercronic$")
                .matcher(nodeDf).find(), "supercronic from the build stage");
    }
}
