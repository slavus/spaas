package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Base images of the shipped images are pinned by their most specific version tag (no digest, no {@code latest} or
 * floating major/minor tags): upstream rebuilds of that tag (OS package fixes) come in with the next build, and a new
 * upstream release is a deliberate bump of the tag. Third-party tools (restic in the native
 * controller image, supercronic in spaas-node, Caddy and its plugins in spaas-caddy) come from their upstream releases
 * as published: release binaries checked against the published checksums, Caddy built by the official builder image
 * without module overrides. Their CVEs are taken with the next upstream release, not patched here.
 */
class BaseImagePinTest {

    static final Path REPO = Path.of("..");
    static final List<Path> DOCKERFILES = List.of(
            REPO.resolve("images/node/Dockerfile"),
            REPO.resolve("images/caddy/Dockerfile"),
            Path.of("src/main/docker/Dockerfile.native"),
            Path.of("src/main/docker/Dockerfile.jvm"));
    static final Pattern FROM = Pattern.compile("(?m)^FROM (\\S+)(?: AS (\\S+))?$");
    /** x.y.z (alpine 3.25.1, caddy 2.11.9-builder) or a dated rebuild (ubi9-quarkus-micro-image 2.0-2026-12-27). */
    static final Pattern EXACT_TAG = Pattern.compile("^\\d+\\.\\d+\\.\\d+|\\d{4}-\\d{2}-\\d{2}$");

    @Test
    void everyBaseImageIsPinnedByExactVersionTag() throws Exception {
        for (Path df : DOCKERFILES) {
            List<String> stages = new ArrayList<>();
            int froms = 0;
            Matcher m = FROM.matcher(Files.readString(df));
            while (m.find()) {
                froms++;
                String image = m.group(1);
                if (!stages.contains(image)) {
                    assertTrue(image.matches("[a-z0-9./_-]+:[0-9A-Za-z._-]+"),
                            df + ": FROM " + image + " needs a version tag and no digest");
                    String tag = image.substring(image.lastIndexOf(':') + 1);
                    assertTrue(EXACT_TAG.matcher(tag).find(),
                            df + ": FROM " + image + " is not an exact version (x.y.z or a dated build tag)");
                }
                if (m.group(2) != null) stages.add(m.group(2));
            }
            assertTrue(froms > 0, df + ": no FROM found");
        }
    }

    @Test
    void mandrelBuilderTagMatchesApplicationProperties() throws Exception {
        Matcher df = Pattern.compile("(?m)^FROM (quay\\.io/quarkus/ubi9-quarkus-mandrel-builder-image:\\S+) AS build$")
                .matcher(Files.readString(Path.of("src/main/docker/Dockerfile.native")));
        assertTrue(df.find(), "Mandrel build stage in Dockerfile.native");
        Matcher props = Pattern.compile("(?m)^quarkus\\.native\\.builder-image=(\\S+)$")
                .matcher(Files.readString(Path.of("src/main/resources/application.properties")));
        assertTrue(props.find(), "quarkus.native.builder-image");
        assertEquals(df.group(1), props.group(1));
    }

    @Test
    void thirdPartyToolsComeFromUpstreamReleases() throws Exception {
        String nativeDf = Files.readString(Path.of("src/main/docker/Dockerfile.native"));
        String nodeDf = Files.readString(REPO.resolve("images/node/Dockerfile"));
        String caddyDf = Files.readString(REPO.resolve("images/caddy/Dockerfile"));
        for (String df : List.of(nativeDf, nodeDf, caddyDf)) {
            String code = df.replaceAll("(?m)^\\s*#.*$", "");
            assertFalse(Pattern.compile("(?m)^FROM golang:").matcher(df).find(), "no Go build stage");
            assertFalse(code.contains("go get") || code.contains("go install") || code.contains("--replace"),
                    "no module overrides of upstream code");
        }
        assertTrue(nativeDf.contains("https://github.com/restic/restic/releases/download/")
                && nativeDf.contains("sha256sum -c"), "restic release binary, checked against SHA256SUMS");
        assertTrue(nodeDf.contains("https://github.com/aptible/supercronic/releases/download/")
                && nodeDf.contains("sha256sum -c"), "supercronic release binary, checked against its sha256");
        assertTrue(Pattern.compile("(?m)^FROM caddy:[0-9.]+-builder AS ").matcher(caddyDf).find()
                && caddyDf.contains("xcaddy build"), "Caddy built by the official builder image");
    }
}
