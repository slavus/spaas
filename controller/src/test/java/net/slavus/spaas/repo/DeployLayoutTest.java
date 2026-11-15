package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The gateway compose files live in {@code deploy/gateway/} and the controller image ships them at
 * {@code /work/deploy/gateway/...}. Installed {@code install.sh} copies and the self-upgrade helper of older node
 * images still read {@code /work/deploy/edge/...} from the new image, so both Dockerfiles also copy the gateway
 * directory to {@code /work/deploy/edge/}.
 * TODO(compat): remove the deploy/edge copy (and this assertion) one release after the rename.
 */
class DeployLayoutTest {

    static final Path REPO = Path.of("..");

    @Test
    void gatewayDirectoryReplacesEdge() {
        assertTrue(Files.isRegularFile(REPO.resolve("deploy/gateway/spaas/compose.yml")));
        assertTrue(Files.isRegularFile(REPO.resolve("deploy/gateway/caddy/compose.yml")));
        assertFalse(Files.exists(REPO.resolve("deploy/edge")), "deploy/edge renamed to deploy/gateway");
    }

    @Test
    void nativeImageShipsGatewayAndCompatEdgePath() throws Exception {
        String df = Files.readString(Path.of("src/main/docker/Dockerfile.native"));
        assertTrue(Pattern.compile("(?m)^COPY deploy/ /work/deploy/$").matcher(df).find(), "deploy/ -> /work/deploy/");
        assertTrue(Pattern.compile("(?m)^COPY deploy/gateway/ /work/deploy/edge/$").matcher(df).find(),
                "compat copy deploy/gateway -> /work/deploy/edge");
    }

    @Test
    void jvmImageShipsGatewayAndCompatEdgePath() throws Exception {
        String df = Files.readString(Path.of("src/main/docker/Dockerfile.jvm"));
        assertTrue(Pattern.compile("(?m)^COPY --from=deploy \\. /work/deploy/$").matcher(df).find());
        assertTrue(Pattern.compile("(?m)^COPY --from=deploy gateway/ /work/deploy/edge/$").matcher(df).find(),
                "compat copy gateway -> /work/deploy/edge");
    }
}
